#!/usr/bin/env python3
"""Re-render the truncated sentences of an existing render, in place.

The fast Pocket checkpoints render a book at roughly 118 sentences per minute
but systematically cut some sentences short: the take ends early and words are
missing, so the unit's characters-per-second rate jumps. The 24-layer variant
reads those same sentences in full at about 5 s each, which is affordable only
for the handful that need it. This tool is that split: the render already
exists, so measure the rate of every unit, select the impossible ones, and
re-render only those with a better checkpoint.

It does not rebuild anything derived. ``alignment.json``, ``audio.m4b`` and
``work/source.json`` stay untouched on purpose, because the caller re-runs
``generate.py --resume`` with the ORIGINAL configuration afterwards: that pass
re-concatenates the chapter WAVs, recomputes every timing and re-muxes the M4B
from the unit WAVs that are now complete. Repairing the book here and there
would put two engines' arithmetic into one alignment.

The engine is Pocket on purpose. The point of a repair is that the replacement
is the same narrator reading the whole sentence, so the larger checkpoint of
the same model family is the only configuration that does not change the voice.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import statistics
import sys
import threading
import time
import wave
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Sequence

import generate
import qa

# Repaired takes are written here first and renamed over the unit only once
# they are known to be longer. Inside work/ because os.replace must stay on one
# filesystem to be atomic, and removed when the run ends so a finished repair
# leaves no second copy of the audio behind.
STAGING_DIR = "repair"

Log = Callable[[str], None]


@dataclass(frozen=True)
class Candidate:
    """One unit selected for repair, with the numbers that selected it."""

    index: int
    chapter: int
    text: str
    path: Path
    chars: int
    seconds: float
    chars_per_second: float


@dataclass(frozen=True)
class Selection:
    """The selected units plus the book numbers behind the threshold."""

    median_chars_per_second: float
    threshold_chars_per_second: float
    units: int
    measured: int
    candidates: list[Candidate]


@dataclass(frozen=True)
class Outcome:
    """What happened to one candidate. ``new_seconds`` is the best take."""

    candidate: Candidate
    new_seconds: float | None
    replaced: bool
    error: str | None = None
    # Duration measured from the WAV, so a second repair pass over a render
    # whose alignment.json is still the old one reports the truth.
    old_seconds: float | None = None

    @property
    def new_chars_per_second(self) -> float | None:
        if not self.new_seconds:
            return None
        return self.candidate.chars / self.new_seconds


def unit_path(units_dir: Path, unit: dict) -> Path:
    """The WAV that belongs to one alignment entry.

    ``alignment.json`` renumbers surviving units from zero, so the filename has
    to be built from ``source_index``: that is the pre-drop index
    ``generate.py`` used to name the file. Renders from before that field
    existed only agree when no zero-frame separator was dropped, which is why
    the fallback is the positional index and not something cleverer.
    """
    index = int(unit.get("source_index", unit["index"]))
    return units_dir / f"chapter_{int(unit['chapter']):04d}" / f"unit_{index:05d}.wav"


def select(
    units: Sequence[dict],
    units_dir: Path,
    *,
    thresholds: qa.Thresholds = qa.THRESHOLDS,
) -> Selection:
    """Pick the units whose rate says words are missing.

    The median is taken over every unit with text, the same population the QA
    report's rate describes, and only units of at least
    ``speech_rate_min_chars`` are judged: below that, fixed edge padding is
    most of the duration and a tenth of a second of clipped tail moves the
    rate by tens of percent.
    """
    measured: list[tuple[dict, int, float, float]] = []
    rates: list[float] = []
    for unit in units:
        text = str(unit.get("text", "")).strip()
        duration = float(unit["end"]) - float(unit["start"])
        if not text or duration <= 0:
            continue
        rate = len(text) / duration
        rates.append(rate)
        measured.append((unit, len(text), duration, rate))

    median = statistics.median(rates) if rates else 0.0
    limit = qa.speech_rate_threshold(median, thresholds)

    candidates = [
        Candidate(
            index=int(unit.get("source_index", unit["index"])),
            chapter=int(unit["chapter"]),
            text=str(unit["text"]).strip(),
            path=unit_path(units_dir, unit),
            chars=chars,
            seconds=duration,
            chars_per_second=rate,
        )
        for unit, chars, duration, rate in measured
        if chars >= thresholds.speech_rate_min_chars and rate > limit
    ]
    candidates.sort(key=lambda candidate: candidate.index)
    return Selection(
        median_chars_per_second=median,
        threshold_chars_per_second=limit,
        units=len(units),
        measured=len(measured),
        candidates=candidates,
    )


def _wav_seconds(path: Path) -> tuple[float, int]:
    """Duration and sample rate straight from the file, not from alignment."""
    frames, rate = generate._frames(path)
    return frames / rate, rate


def repair_one(
    candidate: Candidate,
    render: Callable[[str], bytes],
    staging_dir: Path,
) -> Outcome:
    """Render one unit and replace its WAV only if the take is longer.

    A shorter take is not a repair: the larger checkpoint is slower, so a
    replacement that is not longer means this draw lost even more than the one
    already on disk, and the old file stays. The write goes through
    ``generate._write_pcm_wav`` so the ``.part`` + rename discipline is the
    same one every engine uses: a killed repair must never leave a half-written
    unit where ``--resume`` would trust it.

    ``render`` is the worker's POST method rather than the worker itself, which
    is how the write policy, the length rule and the failure path are testable
    without a server.
    """
    try:
        old_seconds, old_rate = _wav_seconds(candidate.path)
    except (OSError, EOFError, wave.Error) as exc:
        return Outcome(candidate, None, False, f"cannot read {candidate.path}: {exc}")

    staging = staging_dir / candidate.path.name
    try:
        pcm, channels, width, rate = generate._pocket_take(
            candidate.text, render, candidate.index
        )
        if channels != 1:
            raise RuntimeError(f"engine returned {channels} channels, expected mono")
        if rate != old_rate:
            raise RuntimeError(
                f"engine returned {rate} Hz but the render is {old_rate} Hz"
            )
        generate._write_pcm_wav(staging, pcm, channels, width, rate)
        new_seconds, _ = _wav_seconds(staging)
        if new_seconds <= old_seconds:
            staging.unlink(missing_ok=True)
            return Outcome(candidate, new_seconds, False, old_seconds=old_seconds)
        os.replace(staging, candidate.path)
        return Outcome(candidate, new_seconds, True, old_seconds=old_seconds)
    except generate._PocketBackendError:
        # The server died, not the sentence. The pool restarts it and retries,
        # exactly as the book render does; a per-unit failure would lose that.
        staging.unlink(missing_ok=True)
        raise
    except Exception as exc:  # one bad unit must not end the pass
        staging.unlink(missing_ok=True)
        return Outcome(candidate, None, False, str(exc), old_seconds)


class _RepairPool:
    """N Pocket servers, each taking every Nth candidate.

    The worker, its startup handshake and its restart live in ``generate``:
    this class only adds the per-unit failure policy a repair needs. One
    sentence that cannot be re-rendered is reported and skipped, unlike the
    book render where it aborts the run.
    """

    def __init__(
        self,
        config: generate.PocketConfig,
        log_dir: Path,
        staging_dir: Path,
        worker_factory: Callable[[generate.PocketConfig, Path, int], object]
        = generate._PocketWorker,
    ) -> None:
        self._config = config
        self._log_dir = log_dir
        self._staging_dir = staging_dir
        self._factory = worker_factory
        self._workers: list = []
        self._outcomes: dict[int, Outcome] = {}
        self._lock = threading.Lock()

    def run(
        self, candidates: Sequence[Candidate], *, log: Log = generate._log
    ) -> list[Outcome]:
        if not candidates:
            return []
        self._log_dir.mkdir(parents=True, exist_ok=True)
        self._staging_dir.mkdir(parents=True, exist_ok=True)
        count = max(1, min(self._config.workers, len(candidates)))
        self._workers = [
            self._factory(self._config, self._log_dir, index)
            for index in range(count)
        ]
        try:
            for worker in self._workers:
                worker.start()
            jobs = list(enumerate(candidates))
            threads = [
                threading.Thread(
                    target=self._run,
                    args=(self._workers[index], jobs[index::count], log),
                    name=f"repair-{index + 1}",
                    daemon=True,
                )
                for index in range(count)
            ]
            for thread in threads:
                thread.start()
            for thread in threads:
                thread.join()
        finally:
            for worker in self._workers:
                worker.stop()
            self._workers = []
        return [self._outcomes[position] for position in range(len(candidates))]

    def _run(
        self,
        worker,
        jobs: Sequence[tuple[int, Candidate]],
        log: Log,
    ) -> None:
        for position, candidate in jobs:
            try:
                outcome = repair_one(candidate, worker.render, self._staging_dir)
            except generate._PocketBackendError as exc:
                outcome = self._retry_after_restart(worker, candidate, exc, log)
            except Exception as exc:  # defensive: never lose a thread slot
                outcome = Outcome(candidate, None, False, str(exc))
            with self._lock:
                self._outcomes[position] = outcome
            _log_outcome(outcome, log)

    def _retry_after_restart(
        self,
        worker,
        candidate: Candidate,
        error: Exception,
        log: Log,
    ) -> Outcome:
        """A crashed server is transient; restart it and give the unit one try."""
        log(
            f"warning: pocket backend failed on unit {candidate.index} ({error}); "
            "restarting the server and retrying the sentence"
        )
        try:
            worker.restart()
            return repair_one(candidate, worker.render, self._staging_dir)
        except Exception as second:
            return Outcome(candidate, None, False, f"{error}; retry failed: {second}")


def _log_outcome(outcome: Outcome, log: Log) -> None:
    candidate = outcome.candidate
    if outcome.error is not None:
        log(f"failed unit {candidate.index}: {outcome.error}")
        return
    assert outcome.new_seconds is not None
    new_rate = outcome.new_chars_per_second
    assert new_rate is not None
    old_seconds = (
        outcome.old_seconds if outcome.old_seconds is not None else candidate.seconds
    )
    if outcome.replaced:
        log(
            f"repaired unit {candidate.index} (chapter {candidate.chapter}): "
            f"{old_seconds:.2f} s -> {outcome.new_seconds:.2f} s "
            f"({candidate.chars_per_second:.1f} -> {new_rate:.1f} chars/s)"
        )
    else:
        log(
            f"kept unit {candidate.index} (chapter {candidate.chapter}): new take "
            f"{outcome.new_seconds:.2f} s is not longer than "
            f"{old_seconds:.2f} s ({new_rate:.1f} chars/s)"
        )


def _parse_args(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=(
            "Re-render the truncated sentences of an existing Pocket render "
            "with a larger checkpoint. Dry run unless --apply is given."
        )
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
        "--engine",
        default="pocket",
        choices=["pocket"],
        help="replacement engine (only pocket: the repair must keep the voice)",
    )
    parser.add_argument(
        "--pocket-language",
        default=None,
        metavar="NAME",
        help="model to re-render with, e.g. spanish_24l (needed with --apply)",
    )
    parser.add_argument(
        "--pocket-voice",
        default=None,
        metavar="PATH",
        help="conditioning .safetensors for that model (needed with --apply)",
    )
    parser.add_argument(
        "--pocket-bin",
        default=None,
        metavar="PATH",
        help=f"pocket-tts binary (default {generate.POCKET_DEFAULT_BIN})",
    )
    parser.add_argument(
        "--pocket-jobs",
        type=int,
        default=1,
        metavar="N",
        help="server processes to start (default 1)",
    )
    parser.add_argument(
        "--apply",
        action="store_true",
        help="write the repaired WAVs (default is a dry run)",
    )
    parser.add_argument(
        "--preview",
        type=int,
        default=10,
        metavar="N",
        help="how many selected units to print (default 10; 0 for none)",
    )
    return parser.parse_args(argv)


def _summary_line(selection: Selection) -> str:
    return (
        f"units: {selection.units}  measured: {selection.measured}  "
        f"median: {selection.median_chars_per_second:.2f} chars/s  "
        f"threshold: {selection.threshold_chars_per_second:.2f} chars/s  "
        f"selected: {len(selection.candidates)}"
    )


def _preview_lines(candidates: Sequence[Candidate], limit: int) -> list[str]:
    return [
        f"  unit {candidate.index} (chapter {candidate.chapter}): "
        f"{candidate.seconds:.2f} s {candidate.chars_per_second:.1f} chars/s "
        f"{candidate.text[:70]!r}"
        for candidate in candidates[:limit]
    ]


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    if args.apply:
        if not args.pocket_voice or not args.pocket_language:
            print(
                "error: --apply needs --pocket-voice and --pocket-language: "
                "the repair re-renders with a different model",
                file=sys.stderr,
            )
            return 2
        if args.pocket_jobs < 1:
            print("error: --pocket-jobs must be at least 1", file=sys.stderr)
            return 2

    out_dir = Path(args.out)
    units_dir = Path(args.units) if args.units else out_dir / "work" / "units"
    alignment_path = out_dir / "alignment.json"
    if not alignment_path.is_file():
        print(f"error: alignment not found: {alignment_path}", file=sys.stderr)
        return 2
    if not units_dir.is_dir():
        print(f"error: units directory not found: {units_dir}", file=sys.stderr)
        return 2
    try:
        alignment = json.loads(alignment_path.read_text(encoding="utf-8"))
        units = alignment["units"]
        if not isinstance(units, list) or not units:
            raise ValueError("no units to repair")
    except (OSError, ValueError, KeyError, TypeError) as exc:
        print(f"error: {alignment_path}: {exc}", file=sys.stderr)
        return 2

    selection = select(units, units_dir)
    print(_summary_line(selection))
    for line in _preview_lines(selection.candidates, max(0, args.preview)):
        print(line)
    if not selection.candidates:
        print("nothing to repair")
        return 0
    if not args.apply:
        print(
            f"dry run: would repair {len(selection.candidates)} unit(s); "
            "re-run with --apply to write them"
        )
        return 0

    config = generate.PocketConfig(
        binary=args.pocket_bin or generate.POCKET_DEFAULT_BIN,
        voice=Path(args.pocket_voice),
        language=args.pocket_language,
        workers=args.pocket_jobs,
    )
    staging_dir = out_dir / "work" / STAGING_DIR
    generate._log(
        f"==> repairing {len(selection.candidates)} sentence(s) with "
        f"{args.engine}/{args.pocket_language} from {config.voice} "
        f"({config.workers} server(s))"
    )
    started = time.perf_counter()
    pool = _RepairPool(config, out_dir / "work" / "pocket" / "repair", staging_dir)
    try:
        outcomes = pool.run(selection.candidates)
    except Exception as exc:  # startup failure, not a per-unit one
        print(f"error: repair backend failed: {exc}", file=sys.stderr)
        return 2
    finally:
        shutil.rmtree(staging_dir, ignore_errors=True)
    elapsed = time.perf_counter() - started

    replaced = [outcome for outcome in outcomes if outcome.replaced]
    kept = [
        outcome
        for outcome in outcomes
        if outcome.error is None and not outcome.replaced
    ]
    failed = [outcome for outcome in outcomes if outcome.error is not None]
    rates = [
        outcome.new_chars_per_second
        for outcome in replaced
        if outcome.new_chars_per_second is not None
    ]
    print(
        f"repaired {len(replaced)} of {len(outcomes)} selected unit(s) in "
        f"{elapsed:.1f} s ({elapsed / max(1, len(outcomes)):.2f} s/unit): "
        f"{len(kept)} kept the old take, {len(failed)} failed"
    )
    if rates:
        ordered = sorted(rates)
        print(
            f"repaired rates: min {ordered[0]:.1f}  median "
            f"{ordered[len(ordered) // 2]:.1f}  max {ordered[-1]:.1f} chars/s"
        )
    if failed:
        print(
            "failed units (left untouched): "
            + ", ".join(str(outcome.candidate.index) for outcome in failed)
        )
    print(
        "next: re-run generate.py --resume with the ORIGINAL configuration to "
        "rebuild chapters, timings and audio.m4b"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
