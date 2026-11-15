#!/usr/bin/env python3
"""Rank rendered sentences by how likely they are to be wrong.

A 19-hour book cannot be checked by ear. This module reads the WAVs that the
render already produced plus ``alignment.json`` and emits ``qa.json``: a
deterministic, ranked list of units whose duration, rate or level is
statistically unusual for this book.

The signals are deliberately independent of the TTS engine. All of them can be
measured from PCM plus the text, so the same gate works for Piper, Edge and
Qwen, and the report remains comparable after a normalisation change.

Runtime matters: the reference render is 13.5k units and 68k seconds of audio.
Peak, RMS and edge silence are measured per file and the scan is spread over
spawned workers, which keeps it well under a minute on the target laptop.
Loading every WAV into one Python list would not.
"""

from __future__ import annotations

import argparse
import array
import json
import math
import multiprocessing
import os
import re
import statistics
import sys
import time
import warnings
import wave
from concurrent.futures import ProcessPoolExecutor
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

SCHEMA = 1

# Qwen3-TTS emits 12 Hz speech tokens and the render used a 1024-token ceiling.
# The product is the documented longest legal unit; anything within a few
# percent of it has almost certainly been cut off by the sampler rather than
# ended by the sentence.
QWEN_TOKEN_HZ = 12.0
QWEN_MAX_NEW_TOKENS = 1024
QWEN_TOKEN_CAP_SECONDS = QWEN_MAX_NEW_TOKENS / QWEN_TOKEN_HZ

# A digital-silence sample has no finite dBFS value. Reporting -inf would make
# the JSON invalid (and sorting awkward), so levels are clamped here. The
# clamp is below any audible signal and above a 16-bit noise floor.
MIN_DBFS = -120.0

_UNIT_FILE = re.compile(r"unit_(\d+)\.wav$")

# Below this many WAVs, process startup costs more than it saves. The real
# render is 13.5k units; tests are a few dozen and stay serial, which also
# keeps them free of subprocesses.
PARALLEL_MIN_UNITS = 512
# Eight workers saturate the target laptop without competing for the memory
# bandwidth that the WAV reads need. More workers show no gain there.
PARALLEL_MAX_WORKERS = 8


@dataclass(frozen=True)
class Thresholds:
    """Every tunable number in the gate, with the reasoning behind it.

    The values were chosen against the real Daemon render (13,571 units), not
    against a fixture. The distribution of seconds-per-character in that book
    is heavy-tailed: short dramatic lines legitimately run long, so a textbook
    z=4 would flag 826 units and bury the real defects. The thresholds below
    are the smallest set that keeps the review list actionable while still
    catching every known failure mode.

    Keep this as the single source of truth. ``generate.py`` and the CLI both
    read it, and the report records it so a later run can explain why a unit
    was flagged.
    """

    # Seconds per character, robust z-score against the book median. z=20 is
    # about 4.8x the median rate in the reference book; it left 35 units
    # (0.26%), including all six token-cap runaways. A textbook z=4 is useless
    # here: it flags 826 units because the tail is real prosody, not noise.
    duration_z_high: float = 20.0
    # The lower tail is the truncation direction. The reference render's
    # fastest unit sits at z=-1.8, so -4 stays clear of ordinary fast speech
    # while still catching a sentence that was cut to a fraction of its length.
    duration_z_low: float = -4.0

    # Seconds-per-character is only meaningful once speech, rather than the
    # engine's fixed edge padding, dominates the duration. Both reference
    # renders pad every sentence by roughly the same absolute amount (Edge:
    # ~0.2 s head and up to ~1.5 s tail; Qwen: up to ~1.7 s head and ~0.8 s
    # tail on legitimate units), so below this many characters the fixed part
    # swamps the variable part. The Edge render proved it: every flagged
    # duration_z_high unit had 2-5 characters and the worst was a two-character
    # "O…" at z=53. Twelve is also where the Qwen render's per-character rate
    # stops being dominated by padding (the token-cap runaways are 6-11 chars
    # and are caught by token_cap and the absolute bound below instead).
    min_duration_z_chars: int = 12
    # Short texts are judged on absolute duration instead of a rate z-score.
    # Ten seconds is more than twice the longest legitimate short line measured
    # in either reference render (Qwen: 4.2 s at 10 chars; Edge: 3.0 s at
    # 12 chars), while still catching a runaway or a token-cap-length unit on a
    # six-character line.
    short_text_max_seconds: float = 10.0
    # A short unit that is nearly empty has lost its audio. The shortest
    # legitimate short line measured was 0.8 s (Qwen); 0.25 s is below any real
    # word and above a click, so it only fires on a broken unit.
    short_text_min_seconds: float = 0.25

    # Samples at or below this level count as silence. TTS silence is digital
    # or near-digital, and -40 dBFS is below the quietest speech phoneme in
    # the reference render.
    silence_dbfs: float = -40.0
    # A silent edge is a defect only when it is both a large fraction of the
    # unit and long in absolute terms. Padding is a fixed cost, so a ratio
    # alone flags every short line: on the Edge render all 456 trailing
    # silence flags were one-word lines padded to the engine's 1.872 s floor,
    # with at most 1.54 s of real tail. Qwen's short lines carried up to 0.96 s
    # of trailing and 1.66 s of leading silence, and its long units showed
    # 5.5 s tails that the runaway arm below still flags. A 2.0 s floor is
    # above every observed padding case and below silence a listener notices.
    # This is deliberately length-aware rather than engine-aware: padding is a
    # fixed duration for any engine, and the gate is designed to stay
    # independent of which engine produced the audio.
    silence_min_seconds: float = 2.0
    # A tail or head this long is a defect regardless of ratio. It catches a
    # long dead pause on a long sentence, where the ratio stays below 0.5
    # because the sentence itself is long (the Qwen render has 5.5 s tails on
    # 14-16 s units that a ratio-only rule misses).
    silence_runaway_seconds: float = 3.0
    # The ratio thresholds remain the "proportionate" arm of the rule above.
    # In the reference render the 99th percentile is 32% leading and 23%
    # trailing, so 0.5 stays above ordinary pauses.
    leading_silence_ratio: float = 0.5
    trailing_silence_ratio: float = 0.5

    # A unit with text whose peak never reaches -40 dBFS, or whose RMS stays
    # below -50 dBFS, is effectively inaudible even if it has frames.
    near_silent_peak_dbfs: float = -40.0
    near_silent_rms_dbfs: float = -50.0

    # Hard clipping: 0.1% of samples pinned at full scale. A handful of single
    # samples can be a legitimate transient; a sustained run cannot.
    clipping_ratio: float = 0.001

    # The truncation signal. A take that ended early and dropped words is over
    # far too fast: the words are missing, not spoken quickly. `duration_z_low`
    # cannot see it. On the shipped Spanish Pocket render that threshold is
    # -4 sigma, which is 78 chars/s, and it flags none of the 118 units that
    # run above 22.1 chars/s.
    #
    # The absolute floor is the rate above which a reading cannot be complete.
    # The book's median is 14.0 chars/s, so 22.0 is 1.57x it, and it is the
    # measured band where every audited take had lost words: ASR on a 6.36 s
    # take of a 116-character line heard "de los perpiciosos" for "de los
    # supersticiosos", and the 24-layer checkpoint reads the same lines in
    # 1.4-1.9x the duration. Speech that fast is not prosody.
    speech_rate_floor: float = 22.0
    # A faster book can legitimately clear 22 chars/s, so the rule is relative
    # as well: 1.5x the book's median. The two arms are combined with max(),
    # so a normal book uses the floor and a quick narrator still gets a
    # threshold that is 50% above their own pace.
    speech_rate_factor: float = 1.5
    # Below this many characters, fixed edge padding (0.2-1.7 s of head and
    # tail, engine-dependent) dominates the duration and a tiny clipped tail
    # moves the rate by tens of percent. 40 characters is roughly three
    # seconds at the median, and 9,165 of the reference book's 12,463 units
    # clear it, so the signal still covers the book.
    speech_rate_min_chars: int = 40

    # Identical text must not differ by more than 50% in duration. The
    # reference is the median of the *other* occurrences, so a two-occurrence
    # group still compares each performance against the other one.
    repeat_ratio_high: float = 1.5
    repeat_ratio_low: float = 1.0 / 1.5
    # Shorter texts vary naturally because pauses dominate their duration. Only
    # compare repeated text with at least this many non-space characters.
    min_repeat_chars: int = 8

    # Fraction of the documented Qwen ceiling that counts as a cap hit. The
    # sampler can stop a little early, so 95% catches the 81.84 s units in the
    # reference render without waiting for the exact 85.33 s ceiling.
    token_cap_ratio: float = 0.95

    @property
    def token_cap_seconds(self) -> float:
        return QWEN_TOKEN_CAP_SECONDS * self.token_cap_ratio


THRESHOLDS = Thresholds()


def speech_rate(chars: int, duration: float) -> float:
    """Characters per second for one unit, or 0 when nothing was measured."""
    if chars <= 0 or duration <= 0:
        return 0.0
    return chars / duration


def speech_rate_threshold(
    median_chars_per_second: float, thresholds: Thresholds = THRESHOLDS
) -> float:
    """The chars/s above which a reading cannot be complete.

    One function for the gate and for ``repair.py``: the units QA flags are
    exactly the units the repair pass re-renders, and two copies of
    ``max(floor, factor * median)`` would drift apart.
    """
    return max(
        thresholds.speech_rate_floor,
        median_chars_per_second * thresholds.speech_rate_factor,
    )


@dataclass(frozen=True)
class AudioStats:
    """Measurements for one unit WAV, in the units a human can reason about."""

    frames: int
    rate: int
    peak_dbfs: float
    rms_dbfs: float
    clipping_ratio: float
    leading_silence_ratio: float
    trailing_silence_ratio: float


def _samples(raw: bytes, sampwidth: int) -> array.array[int]:
    """Decode PCM bytes into signed integer samples.

    ``wave`` returns 8-bit PCM unsigned and wider widths signed, which is the
    WAV convention. Only the edge-silence and clipping scans need individual
    samples; peak and RMS use ``audioop`` when the interpreter still ships it.
    """
    if sampwidth == 1:
        return array.array("b", (byte - 128 for byte in raw))
    if sampwidth == 2:
        decoded = array.array("h")
        decoded.frombytes(raw)
        if sys.byteorder == "big":
            decoded.byteswap()
        return decoded
    if sampwidth == 4:
        decoded = array.array("i")
        decoded.frombytes(raw)
        if sys.byteorder == "big":
            decoded.byteswap()
        return decoded
    if sampwidth == 3:
        decoded = array.array("i")
        for offset in range(0, len(raw) - 2, 3):
            value = raw[offset] | (raw[offset + 1] << 8) | (raw[offset + 2] << 16)
            if value & 0x800000:
                value -= 1 << 24
            decoded.append(value)
        return decoded
    raise ValueError(f"unsupported sample width: {sampwidth} bytes")


def _dbfs(value: int | float, full_scale: int) -> float:
    """Convert a PCM amplitude to dBFS, clamped for digital silence."""
    if value <= 0 or full_scale <= 0:
        return MIN_DBFS
    level = 20.0 * math.log10(float(value) / float(full_scale))
    return max(MIN_DBFS, level)


def _audio_stats(path: Path, thresholds: Thresholds) -> AudioStats:
    """Measure one unit without keeping its samples alive after return.

    The whole file is read because every signal needs either the peak, the RMS
    or the two edges. The largest unit in the reference render is 82 s and
    4 MB, so this is bounded and still cheaper than reopening the file for each
    signal.
    """
    with wave.open(str(path), "rb") as handle:
        channels = handle.getnchannels()
        sampwidth = handle.getsampwidth()
        rate = handle.getframerate()
        frames = handle.getnframes()
        raw = handle.readframes(frames) if frames else b""

    expected = frames * channels * sampwidth
    if len(raw) != expected:
        raise ValueError(
            f"{path}: header says {frames} frames but read {len(raw)} of "
            f"{expected} bytes"
        )
    if frames == 0:
        return AudioStats(0, rate, MIN_DBFS, MIN_DBFS, 0.0, 0.0, 0.0)
    if channels != 1:
        # The render pipeline is mono. Downmixing here would change the levels
        # that this module exists to measure, so refuse rather than guess.
        raise ValueError(f"{path}: expected mono, got {channels} channels")

    full_scale = 1 << (8 * sampwidth - 1)
    samples = _samples(raw, sampwidth)
    try:
        # audioop is C-level and is what makes a 68k-second scan fit in a
        # minute on Python 3.12. It is deprecated there and removed in 3.13,
        # where the fallback below runs and the process pool carries the load.
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", DeprecationWarning)
            import audioop

        peak = audioop.max(raw, sampwidth)
        rms_value = audioop.rms(raw, sampwidth)
    except ImportError:  # pragma: no cover - Python 3.13+ fallback
        # max/min are C-level; an abs() generator would add a full Python pass.
        peak = max(max(samples), -min(samples))
        rms_value = int(math.sqrt(sum(value * value for value in samples) / len(samples)))
    floor = int(full_scale * 10.0 ** (thresholds.silence_dbfs / 20.0))

    leading = 0
    while leading < frames and abs(samples[leading]) <= floor:
        leading += 1
    trailing = 0
    while trailing < frames and abs(samples[frames - 1 - trailing]) <= floor:
        trailing += 1

    clipped = 0
    if peak >= full_scale - 1:
        clipped = sum(1 for value in samples if abs(value) >= full_scale - 1)

    return AudioStats(
        frames=frames,
        rate=rate,
        peak_dbfs=_dbfs(peak, full_scale),
        rms_dbfs=_dbfs(rms_value, full_scale),
        clipping_ratio=clipped / frames,
        leading_silence_ratio=leading / frames,
        trailing_silence_ratio=trailing / frames,
    )


def _audio_stats_job(job: tuple[Path, Thresholds]) -> AudioStats:
    """Process-pool entry point; must be module-level so spawn can pickle it."""
    path, thresholds = job
    return _audio_stats(path, thresholds)


def _scan_units(units_dir: Path, thresholds: Thresholds) -> dict[int, AudioStats]:
    """Measure every chapter/unit_*.wav once, keyed by the filename number.

    The exact RMS needs a Python pass over every sample on Python 3.13+, where
    ``audioop`` no longer exists. That is ~1.6 billion samples for the
    reference render and takes over a minute serially. Spawned workers avoid
    forking a process that may already hold a CUDA context (the in-render gate
    runs after Qwen has loaded its model), and the order-preserving map keeps
    the report identical to a serial run.
    """
    paths = sorted(
        units_dir.glob("chapter_*/unit_*.wav"),
        key=lambda path: _unit_number(path),
    )
    if not paths:
        raise ValueError(f"no unit WAVs under {units_dir}/chapter_*/unit_*.wav")

    workers = min(PARALLEL_MAX_WORKERS, os.cpu_count() or 1)
    if len(paths) >= PARALLEL_MIN_UNITS and workers > 1:
        context = multiprocessing.get_context("spawn")
        jobs = [(path, thresholds) for path in paths]
        with ProcessPoolExecutor(
            max_workers=workers, mp_context=context
        ) as pool:
            measured = list(pool.map(_audio_stats_job, jobs, chunksize=32))
        return {
            _unit_number(path): stats for path, stats in zip(paths, measured)
        }

    return {_unit_number(path): _audio_stats(path, thresholds) for path in paths}


def _unit_number(path: Path) -> int:
    match = _UNIT_FILE.search(path.name)
    if match is None:
        raise ValueError(f"not a unit WAV: {path}")
    return int(match.group(1))


def _pair_units(
    units: list[dict[str, Any]], stats: dict[int, AudioStats]
) -> list[tuple[dict[str, Any], AudioStats]]:
    """Match alignment entries to WAVs, in order.

    ``generate.py`` numbers the WAV files before dropping zero-frame units, but
    ``alignment.json`` renumbers the surviving units from zero. A render with
    any dropped separator therefore has two different index spaces, and joining
    on the number alone would shift every later unit. Sorting the non-empty
    WAVs and zipping them with the alignment list is exact because both are in
    synthesis order; the duration check below proves the pairing instead of
    trusting it.
    """
    non_empty = [
        (number, value)
        for number, value in sorted(stats.items())
        if value.frames > 0
    ]
    if len(non_empty) != len(units):
        by_index = {
            number: value
            for number, value in non_empty
            if number in {unit["index"] for unit in units}
        }
        if len(by_index) == len(units):
            pairs = [(unit, by_index[unit["index"]]) for unit in units]
        else:
            raise ValueError(
                f"{len(units)} alignment units but {len(non_empty)} non-empty "
                f"WAVs under the units directory; the render looks incomplete"
            )
    else:
        pairs = list(zip(units, (value for _, value in non_empty)))

    for unit, value in pairs:
        duration = float(unit["end"]) - float(unit["start"])
        measured = value.frames / value.rate
        if abs(duration - measured) > 0.01:
            raise ValueError(
                f"unit {unit['index']} at {unit['start']:.3f}-{unit['end']:.3f} s "
                f"does not match its WAV ({measured:.3f} s); alignment and "
                "units are out of order"
            )
    return pairs


def _median_and_sigma(values: list[float]) -> tuple[float, float]:
    """Median and a robust sigma from the median absolute deviation.

    A mean and standard deviation are themselves dragged by the runaway units
    this gate is looking for; MAD ignores them. The 1.4826 factor makes the
    result comparable to a standard deviation for normal data.
    """
    if not values:
        return 0.0, 0.0
    med = statistics.median(values)
    mad = statistics.median(abs(value - med) for value in values)
    sigma = 1.4826 * mad
    if sigma > 0:
        return med, sigma
    # Degenerate fixture or a perfectly uniform render: fall back to the
    # ordinary deviation, then to a neutral scale so every z is zero.
    mean = statistics.fmean(values)
    variance = statistics.fmean((value - mean) ** 2 for value in values)
    return med, math.sqrt(variance) or 1.0


def _percentile(values: list[float], fraction: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    position = min(len(ordered) - 1, max(0, int(round(fraction * (len(ordered) - 1)))))
    return ordered[position]


def _distribution(values: list[float]) -> dict[str, float]:
    return {
        "min": round(min(values), 3) if values else 0.0,
        "p50": round(_percentile(values, 0.50), 3),
        "p99": round(_percentile(values, 0.99), 3),
        "max": round(max(values), 3) if values else 0.0,
    }


def _flag(
    unit: dict[str, Any],
    reason: str,
    score: float,
    severity: float,
    duration: float,
    chars: int,
    **details: float,
) -> dict[str, Any]:
    entry: dict[str, Any] = {
        "index": unit["index"],
        "chapter": unit["chapter"],
        "reason": reason,
        "score": round(score, 3),
        "severity": round(severity, 3),
        "duration": round(duration, 3),
        "chars": chars,
    }
    for key, value in details.items():
        entry[key] = round(value, 3)
    return entry


def analyse(
    alignment_path: str | Path,
    units_dir: str | Path,
    *,
    thresholds: Thresholds = THRESHOLDS,
) -> dict[str, Any]:
    """Build the QA report for an existing render.

    ``alignment_path`` is the JSON written by ``generate.py`` and ``units_dir``
    is its ``work/units`` directory. Nothing is regenerated and nothing in the
    render is modified.
    """
    alignment_file = Path(alignment_path)
    units_path = Path(units_dir)
    if not alignment_file.is_file():
        raise ValueError(f"alignment not found: {alignment_file}")
    if not units_path.is_dir():
        raise ValueError(f"units directory not found: {units_path}")

    alignment = json.loads(alignment_file.read_text(encoding="utf-8"))
    units = alignment.get("units")
    if not isinstance(units, list) or not units:
        raise ValueError(f"{alignment_file}: no units to analyse")
    engine = str(alignment.get("voice", {}).get("engine", ""))

    stats = _scan_units(units_path, thresholds)
    pairs = _pair_units(units, stats)

    durations: list[float] = []
    chars_list: list[int] = []
    duration_per_char: list[float] = []
    speech_rates: list[float] = []
    for unit, value in pairs:
        duration = float(unit["end"]) - float(unit["start"])
        duration = max(0.0, duration)
        chars = len(str(unit.get("text", "")).strip())
        durations.append(duration)
        chars_list.append(chars)
        if chars > 0:
            duration_per_char.append(duration / chars)
            if duration > 0:
                speech_rates.append(speech_rate(chars, duration))

    median_rate, sigma_rate = _median_and_sigma(duration_per_char)
    # The median over every unit with text, including the short lines whose
    # padding slows them down. That is the same population
    # duration_per_char's median uses, so the two rates in the report describe
    # one book, and it does not move when the long-unit subset changes.
    median_speech_rate = statistics.median(speech_rates) if speech_rates else 0.0
    rate_limit = speech_rate_threshold(median_speech_rate, thresholds)

    # Group identical text, ignoring very short lines where pauses dominate.
    groups: dict[str, list[int]] = {}
    for position, unit in enumerate(units):
        text = str(unit.get("text", "")).strip()
        if len(text.replace(" ", "")) >= thresholds.min_repeat_chars:
            groups.setdefault(text, []).append(position)

    flags: list[dict[str, Any]] = []
    for position, (unit, value) in enumerate(pairs):
        duration = durations[position]
        chars = chars_list[position]

        if chars >= thresholds.min_duration_z_chars and sigma_rate > 0:
            rate = duration / chars
            z = (rate - median_rate) / sigma_rate
            if z >= thresholds.duration_z_high:
                flags.append(
                    _flag(
                        unit,
                        "duration_z_high",
                        z,
                        z / thresholds.duration_z_high,
                        duration,
                        chars,
                        duration_per_char=rate,
                        z=z,
                    )
                )
            elif z <= thresholds.duration_z_low:
                flags.append(
                    _flag(
                        unit,
                        "duration_z_low",
                        z,
                        abs(z) / abs(thresholds.duration_z_low),
                        duration,
                        chars,
                        duration_per_char=rate,
                        z=z,
                    )
                )
        elif 0 < chars < thresholds.min_duration_z_chars:
            # Too short for a per-character rate: judge the whole unit against
            # absolute bounds so a runaway or a clipped word is still caught.
            if duration >= thresholds.short_text_max_seconds:
                flags.append(
                    _flag(
                        unit,
                        "duration_short_high",
                        duration,
                        duration / thresholds.short_text_max_seconds,
                        duration,
                        chars,
                        max_seconds=thresholds.short_text_max_seconds,
                    )
                )
            elif duration <= thresholds.short_text_min_seconds:
                flags.append(
                    _flag(
                        unit,
                        "duration_short_low",
                        duration,
                        thresholds.short_text_min_seconds / max(duration, 1e-3),
                        duration,
                        chars,
                        min_seconds=thresholds.short_text_min_seconds,
                    )
                )

        # Independent of the z-score: a truncated take is not a standard
        # deviation away from the book, it is beyond the rate at which Spanish
        # can be spoken at all. See the speech_rate_* fields in Thresholds.
        if chars >= thresholds.speech_rate_min_chars and duration > 0:
            unit_rate = speech_rate(chars, duration)
            if unit_rate > rate_limit:
                flags.append(
                    _flag(
                        unit,
                        "speech_rate_high",
                        unit_rate,
                        unit_rate / rate_limit,
                        duration,
                        chars,
                        chars_per_second=unit_rate,
                        threshold_chars_per_second=rate_limit,
                    )
                )

        for reason, ratio, limit in (
            (
                "leading_silence",
                value.leading_silence_ratio,
                thresholds.leading_silence_ratio,
            ),
            (
                "trailing_silence",
                value.trailing_silence_ratio,
                thresholds.trailing_silence_ratio,
            ),
        ):
            seconds = ratio * duration
            proportionate = ratio >= limit and seconds >= thresholds.silence_min_seconds
            runaway = seconds >= thresholds.silence_runaway_seconds
            if proportionate or runaway:
                flags.append(
                    _flag(
                        unit,
                        reason,
                        max(ratio, seconds / thresholds.silence_runaway_seconds),
                        max(
                            ratio / limit,
                            seconds / thresholds.silence_runaway_seconds,
                        ),
                        duration,
                        chars,
                        silence_ratio=ratio,
                        silence_seconds=seconds,
                    )
                )

        if (
            value.rms_dbfs <= thresholds.near_silent_rms_dbfs
            or value.peak_dbfs <= thresholds.near_silent_peak_dbfs
        ):
            deficit = max(
                thresholds.near_silent_rms_dbfs - value.rms_dbfs,
                thresholds.near_silent_peak_dbfs - value.peak_dbfs,
                0.0,
            )
            flags.append(
                _flag(
                    unit,
                    "near_silent",
                    1.0 + deficit / 10.0,
                    1.0 + deficit / 10.0,
                    duration,
                    chars,
                    rms_dbfs=value.rms_dbfs,
                    peak_dbfs=value.peak_dbfs,
                )
            )

        if value.clipping_ratio >= thresholds.clipping_ratio:
            flags.append(
                _flag(
                    unit,
                    "clipping",
                    value.clipping_ratio,
                    value.clipping_ratio / thresholds.clipping_ratio,
                    duration,
                    chars,
                    clipping_ratio=value.clipping_ratio,
                    peak_dbfs=value.peak_dbfs,
                )
            )

        if engine == "qwen" and duration >= thresholds.token_cap_seconds:
            flags.append(
                _flag(
                    unit,
                    "token_cap",
                    duration,
                    duration / thresholds.token_cap_seconds,
                    duration,
                    chars,
                    cap_seconds=QWEN_TOKEN_CAP_SECONDS,
                )
            )

    for text in groups:
        positions = groups[text]
        if len(positions) < 2:
            continue
        for position in positions:
            others = [durations[other] for other in positions if other != position]
            reference = statistics.median(others)
            if reference <= 0:
                continue
            ratio = durations[position] / reference
            unit = units[position]
            chars = chars_list[position]
            if ratio >= thresholds.repeat_ratio_high:
                flags.append(
                    _flag(
                        unit,
                        "repeat_duration_high",
                        ratio,
                        ratio / thresholds.repeat_ratio_high,
                        durations[position],
                        chars,
                        reference_duration=reference,
                        ratio=ratio,
                    )
                )
            elif ratio <= thresholds.repeat_ratio_low:
                flags.append(
                    _flag(
                        unit,
                        "repeat_duration_low",
                        ratio,
                        thresholds.repeat_ratio_low / ratio,
                        durations[position],
                        chars,
                        reference_duration=reference,
                        ratio=ratio,
                    )
                )

    # A single stable ordering across runs: severity first, then position so
    # equal-severity flags are reproducible and easy to walk in book order.
    flags.sort(key=lambda entry: (-entry["severity"], entry["index"], entry["reason"]))

    by_reason: dict[str, int] = {}
    for entry in flags:
        by_reason[entry["reason"]] = by_reason.get(entry["reason"], 0) + 1

    peak_levels = [value.peak_dbfs for _, value in pairs]
    rms_levels = [value.rms_dbfs for _, value in pairs]
    leading = [value.leading_silence_ratio for _, value in pairs]
    trailing = [value.trailing_silence_ratio for _, value in pairs]
    clipping = [value.clipping_ratio for _, value in pairs]

    return {
        "schema": SCHEMA,
        "units": len(units),
        "flagged": flags,
        "summary": {
            "flagged_units": len({entry["index"] for entry in flags}),
            "flag_entries": len(flags),
            "by_reason": dict(sorted(by_reason.items())),
            "engine": engine,
            "duration_per_char": {
                "median": round(median_rate, 4),
                "sigma": round(sigma_rate, 4),
                "p01": round(_percentile(duration_per_char, 0.01), 4),
                "p99": round(_percentile(duration_per_char, 0.99), 4),
                "min_chars": thresholds.min_duration_z_chars,
                "z_high": thresholds.duration_z_high,
                "z_low": thresholds.duration_z_low,
            },
            "speech_rate": {
                # The truncation rule is stated in chars/s, not seconds/char,
                # so the report publishes the median it was measured against
                # and the threshold that actually applied.
                "median_chars_per_second": round(median_speech_rate, 4),
                "threshold_chars_per_second": round(rate_limit, 4),
                "min_chars": thresholds.speech_rate_min_chars,
            },
            "distributions": {
                "peak_dbfs": _distribution(peak_levels),
                "rms_dbfs": _distribution(rms_levels),
                "leading_silence_ratio": _distribution(leading),
                "trailing_silence_ratio": _distribution(trailing),
                "clipping_ratio": _distribution(clipping),
            },
            "thresholds": asdict(thresholds),
            "token_cap_seconds": round(thresholds.token_cap_seconds, 3),
        },
    }


def _top_lines(report: dict[str, Any], alignment_path: Path, limit: int) -> list[str]:
    """Human-readable top units, with every reason and the text for context.

    A unit can trip several signals (a token-cap runaway is also a duration
    outlier). The JSON keeps one entry per signal so it stays queryable; this
    view groups them so the reviewer sees the whole diagnosis once.
    """
    try:
        alignment = json.loads(alignment_path.read_text(encoding="utf-8"))
        texts = {unit["index"]: unit.get("text", "") for unit in alignment["units"]}
    except (OSError, ValueError, KeyError):
        texts = {}

    summary = report["summary"]
    lines = [
        f"units: {report['units']}  flagged units: {summary['flagged_units']}  "
        f"flag entries: {summary['flag_entries']}",
        "by reason: "
        + (", ".join(f"{key}={value}" for key, value in summary["by_reason"].items()) or "none"),
    ]

    grouped: dict[int, dict[str, Any]] = {}
    order: list[int] = []
    for entry in report["flagged"]:
        index = entry["index"]
        if index not in grouped:
            grouped[index] = {"entry": entry, "reasons": [entry["reason"]]}
            order.append(index)
        else:
            grouped[index]["reasons"].append(entry["reason"])

    for index in order[:limit]:
        entry = grouped[index]["entry"]
        reasons = "+".join(grouped[index]["reasons"])
        text = texts.get(index, "")
        lines.append(
            f"  [{entry['severity']:.2f}] unit {index} "
            f"(chapter {entry['chapter']}) {reasons} "
            f"score={entry['score']} duration={entry['duration']}s "
            f"chars={entry['chars']} {text[:70]!r}"
        )
    return lines


def write_report(report: dict[str, Any], target: str | Path) -> None:
    """Write the report atomically so a killed QA pass leaves no half JSON."""
    path = Path(target)
    partial = path.with_suffix(path.suffix + ".part")
    partial.write_text(
        json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )
    partial.replace(path)


def _parse_args(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Rank rendered sentences by likely synthesis defects."
    )
    parser.add_argument(
        "--out",
        required=True,
        metavar="DIR",
        help="render directory containing alignment.json and work/units",
    )
    parser.add_argument(
        "--units",
        default=None,
        metavar="DIR",
        help="override the units directory (default OUT/work/units)",
    )
    parser.add_argument(
        "--report",
        default=None,
        metavar="PATH",
        help="where to write the JSON (default OUT/qa.json; '-' prints to stdout)",
    )
    parser.add_argument(
        "--strict",
        action="store_true",
        help="exit non-zero when any unit is flagged",
    )
    parser.add_argument(
        "--top",
        type=int,
        default=10,
        help="how many flags to print to stderr (default 10)",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    out_dir = Path(args.out)
    alignment_path = out_dir / "alignment.json"
    units_dir = Path(args.units) if args.units else out_dir / "work" / "units"
    if args.report == "-":
        target = None
    else:
        target = Path(args.report) if args.report else out_dir / "qa.json"

    started = time.perf_counter()
    try:
        report = analyse(alignment_path, units_dir)
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    elapsed = time.perf_counter() - started

    if target is None:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        write_report(report, target)

    for line in _top_lines(report, alignment_path, max(0, args.top)):
        print(line, file=sys.stderr)
    print(f"qa: {elapsed:.1f} s", file=sys.stderr)

    if args.strict and report["summary"]["flagged_units"] > 0:
        print(
            f"error: QA gate flagged {report['summary']['flagged_units']} unit(s)",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
