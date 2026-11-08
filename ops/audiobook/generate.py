#!/usr/bin/env python3
"""Build a chaptered M4B audiobook from an EPUB.

Three engines share one pipeline: extract -> segment -> synthesize one WAV per
sentence -> concatenate per chapter -> mux to M4B with chapter markers -> write
alignment.json.

Piper and Edge are name-based voices and run in the lab image. Qwen clones a
speaker from a reference WAV; it needs a GPU, so it runs on the laptop in its
own image (see README.md).

Everything heavy runs one-shot per sentence but loads the voice once per
process: the Piper CLI reloads its ONNX model on every call, and Qwen's 2.4 GB
weights are far too expensive to reload per sentence.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import multiprocessing
import os
import random
import re
import shutil
import subprocess
import sys
import time
import wave
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, NoReturn

import epub_text
import normalize
import segment
import timeline

AUDIO_FILE = "audio.m4b"
# A slice is a chapter range rendered on its own container. It writes this
# manifest instead of audio.m4b/alignment.json so a merge can rebuild the full
# book without re-synthesizing anything.
SLICE_FILE = "slice.json"
DEFAULT_DATA_DIR = "/voices"

# A voice narrating the wrong language is not a wrong accent, it is nonsense:
# an English phonemizer reading Spanish produces mangled syllables. The EPUB
# already says which language it is, so the default comes from there.
LANGUAGE_VOICES = {
    "en": "en_US-lessac-medium",
    # Chosen by ear over es_ES-davefx-medium and es_AR-daniela-high: the
    # high-quality model is the difference between "a voice" and "a narrator".
    "es": "es_MX-claude-high",
}

# Edge needs no model files but does need network access while synthesizing, and
# its voices are named like es-MX-JorgeNeural. It sounds markedly more natural
# than any Piper voice tried, at the cost of an unofficial endpoint that can
# rate-limit or break without notice.
EDGE_LANGUAGE_VOICES = {
    "en": "en-US-AndrewNeural",
    "es": "es-MX-JorgeNeural",
}

# Qwen is not a name-based voice table: it clones whoever is in --qwen-ref, so
# the "voice" is the reference clip itself. The empty table makes argparse
# accept the engine while keeping resolve_voice honest about there being no
# default name.
VOICE_TABLES = {"piper": LANGUAGE_VOICES, "edge": EDGE_LANGUAGE_VOICES, "qwen": {}}

# Edge always answers with 24 kHz mono MP3. Decoding straight to that rate keeps
# the WAV headers, the per-chapter splice and the timeline in agreement without a
# resampling step whose rounding would show up in the alignment.
EDGE_SAMPLE_RATE = 24000
# A long book is thousands of requests against a throttled endpoint: a short
# retry budget dies near the end, which is exactly what happened at 96%
# of a real book. Back off far enough to ride out a throttling window.
EDGE_RETRIES = 6
EDGE_BACKOFF_MAX = 20.0

# Qwen3-TTS Base: Apache 2.0, 0.6B parameters, 12 Hz speech tokens at 24 kHz.
# The sampler stops at roughly 1000 speech tokens (~40 s of audio), which is
# well above a sentence and comfortably below a chapter, so the existing
# per-sentence loop is the chunker and no text splitting is needed.
QWEN_MODEL_DEFAULT = "Qwen/Qwen3-TTS-12Hz-0.6B-Base"
QWEN_SAMPLE_RATE = 24000
# A quiet reference is not a quiet narration: measured on the target machine,
# the -12.6 dBFS clip made the model invent 163 s of dialogue and run to the
# token cap. Lifting the peak to -1 dBFS fixed it. See normalize_reference().
QWEN_REF_PEAK_DBFS = -1.0
# Below this the model is known to invent audio, so an explicit gain that
# leaves the reference this quiet gets a warning even though it is applied.
QWEN_REF_QUIET_WARN_DBFS = -6.0

# Chat-style samplers trade stability for variety. A matrix over one mid-book
# chapter (154 sentences of a Spanish novel, xvec mode, seed 1234) measured
# three things per setting: wall time, how often a sentence degenerated into
# non-speech, and the standard deviation of F0 (pitch movement).
#
#   temperature / subtalker | s/sentence | degenerate | F0 sd
#   0.9 / 0.9 (old)         |      5.403 |          1 | 36.2 Hz
#   0.7 / 0.7               |      5.864 |          6 | 18.2 Hz
#   0.5 / 0.5               |      9.294 |         10 | 32.7 Hz
#   0.7 / 0.5 (chosen)      |      5.356 |          0 | 18.1 Hz
#   0.9 / 0.5               |      6.216 |          2 | 14.9 Hz
#
# 0.7 / 0.5 is the only cell that costs the same wall time as the old pair,
# never produced a degenerate unit, and cut the pitch variance in half. The
# sub-talker is the coarse acoustic decoder, so it wants the low temperature;
# the text-side sampler can stay at 0.7 without the raspy output seen at 0.5.
QWEN_DEFAULT_TEMPERATURE = 0.7
QWEN_DEFAULT_SUBTALKER_TEMPERATURE = 0.5
# Every Qwen render before these flags existed used 0.9 / 0.9. A work
# directory with no recorded values is therefore that configuration, not an
# unknown one, and --resume must refuse it instead of silently mixing samplers.
QWEN_LEGACY_TEMPERATURE = 0.9

# Token accounting. The codec runs at 12 tokens per second of audio, so a
# duration estimate converts to a token count directly. Narration averages
# about 15 characters per second across Spanish and English prose; 14 is used
# here so the estimate errs long rather than short. A sentence that legitimately
# pauses or stretches a word can then use 1.8x its estimated tokens before the
# cap is even considered, which is far cheaper than losing the take.
QWEN_TOKEN_HZ = 12.0
QWEN_CHARS_PER_SECOND = 12.0
QWEN_TOKEN_BUDGET_FACTOR = 2.5
# 128 tokens is 10.7 s. That is generous for a two-word line ("—Al daemon.")
# but small enough that a runaway cannot burn a minute of silence. The old flat
# 1024-token cap let exactly that line produce 81.84 s of non-speech.
QWEN_TOKEN_BUDGET_FLOOR = 128
# 1024 is the model ceiling the checkpoint is documented around and the hard
# bound on every retry, so no sentence can ever request more than ~85 s.
QWEN_MAX_NEW_TOKENS = 1024
# A capped sequence can decode a little under the theoretical frame count
# (81.84 s against 85.33 s on the shipped render), so "reached the cap" means
# 95% of the budget, matching the QA gate's own detector.
QWEN_CAP_DETECTION_RATIO = 0.95

# One seed for every sentence makes a regeneration reproduce the same audio,
# which is what makes a resumed or repeated run comparable.
QWEN_SEED = 1234
QWEN_LANGUAGES = {
    "en": "English",
    "es": "Spanish",
    "zh": "Chinese",
    "fr": "French",
    "de": "German",
    "it": "Italian",
    "ja": "Japanese",
    "ko": "Korean",
    "pt": "Portuguese",
    "ru": "Russian",
}
# Sampling parameters measured on the target machine for both the CustomVoice
# and Base checkpoints; the sub-talker ones only apply to the v2 tokenizer.
# The temperatures are per-run flags; this dict carries the defaults and is the
# base every call is built from.
QWEN_GENERATE = {
    "do_sample": True,
    "top_k": 50,
    "top_p": 1.0,
    "temperature": QWEN_DEFAULT_TEMPERATURE,
    "repetition_penalty": 1.05,
    "subtalker_dosample": True,
    "subtalker_top_k": 50,
    "subtalker_top_p": 1.0,
    "subtalker_temperature": QWEN_DEFAULT_SUBTALKER_TEMPERATURE,
    "max_new_tokens": QWEN_MAX_NEW_TOKENS,
}


@dataclass(frozen=True)
class QwenSampler:
    """The two sampling temperatures that shape one book's voice.

    They travel together through the CLI, the work manifest and the resume
    guard because mixing two samplers inside one book is audible as a change of
    narrator and impossible to spot in the output afterwards.
    """

    temperature: float = QWEN_DEFAULT_TEMPERATURE
    subtalker_temperature: float = QWEN_DEFAULT_SUBTALKER_TEMPERATURE

    def as_manifest(self) -> dict[str, float]:
        return {
            "qwen_temperature": self.temperature,
            "qwen_subtalker_temperature": self.subtalker_temperature,
        }


def qwen_generate_args(
    sampler: QwenSampler, max_new_tokens: int
) -> dict[str, float | int | bool]:
    """Build the generate_voice_clone keyword arguments for one sentence."""
    return {
        **QWEN_GENERATE,
        "temperature": sampler.temperature,
        "subtalker_temperature": sampler.subtalker_temperature,
        "max_new_tokens": max_new_tokens,
    }


def qwen_token_budget(text: str) -> int:
    """How many 12 Hz tokens this sentence may use before the sampler is cut.

    A flat 1024-token cap is ~85 s for every sentence, including a two-word
    line, and a runaway happily uses all of it. Scaling the budget to the text
    makes a long sentence possible without letting a short one burn a minute.

    Predicted duration comes from characters at QWEN_CHARS_PER_SECOND, is
    multiplied by QWEN_TOKEN_HZ to reach tokens, and then by the headroom
    factor so ordinary prosody never trips the cap. The floor keeps very short
    lines legal and the ceiling is the model's documented limit.
    """
    characters = len(text.strip())
    expected_seconds = characters / QWEN_CHARS_PER_SECOND
    expected_tokens = math.ceil(
        expected_seconds * QWEN_TOKEN_HZ * QWEN_TOKEN_BUDGET_FACTOR
    )
    return max(
        QWEN_TOKEN_BUDGET_FLOOR,
        min(QWEN_MAX_NEW_TOKENS, expected_tokens),
    )


def qwen_cap_seconds(max_new_tokens: int) -> float:
    """The audio duration a sequence of max_new_tokens tokens represents."""
    return max_new_tokens / QWEN_TOKEN_HZ


def qwen_reached_cap(frames: int, rate: int, max_new_tokens: int) -> bool:
    """True when the rendered audio is long enough to have hit the token cap.

    The API returns audio, not the generated token count, so duration is the
    observable. A capped decode lands within a few percent of the theoretical
    ceiling; QWEN_CAP_DETECTION_RATIO leaves room for that gap.
    """
    if rate <= 0:
        raise ValueError(f"invalid sample rate: {rate}")
    if frames < 0:
        raise ValueError(f"invalid frame count: {frames}")
    return frames / rate >= (
        qwen_cap_seconds(max_new_tokens) * QWEN_CAP_DETECTION_RATIO
    )

# Anything with a letter or a digit is worth speaking; punctuation alone is not.
_SPEAKABLE = re.compile(r"[^\W_]", re.UNICODE)

# AAC needs a fixed frame size, so the encoder pads the last frame and the
# muxer may keep the priming samples. The decoded file can therefore be a few
# dozen milliseconds longer than the sum of the inputs; we do not compensate,
# because the alignment is derived from the source PCM, not from the muxer.
FFMPEG_AUDIO_ARGS = ["-c:a", "aac", "-b:a", "32k", "-ac", "1"]

_VOICE = None
_VOICE_PATH: str | None = None

_QWEN = None
_QWEN_PATH: str | None = None
_QWEN_PROMPT = None
_QWEN_PROMPT_PATH: str | None = None


def _fail(message: str) -> NoReturn:
    raise SystemExit(f"error: {message}")


def _voice_language(name: str) -> str:
    """Primary language subtag: es_MX-x and es-MX-x both give 'es'."""
    return re.split(r"[-_]", name, maxsplit=1)[0].lower()


def parse_gain(text: str) -> float:
    """argparse type for --qwen-ref-gain, in dB relative to the reference."""
    try:
        value = float(text)
    except (TypeError, ValueError):
        raise argparse.ArgumentTypeError(
            f"invalid gain {text!r}: expected dB such as -3 or 2.5"
        ) from None
    if not math.isfinite(value):
        raise argparse.ArgumentTypeError(f"invalid gain {text!r}: must be finite")
    return value


def parse_temperature(text: str) -> float:
    """argparse type for the Qwen temperature flags.

    Zero is rejected rather than clamped: a greedy decode is a different
    sampler, and the measured matrix never covered it. Values above 1 make the
    categorical distribution meaningless for this model.
    """
    try:
        value = float(text)
    except (TypeError, ValueError):
        raise argparse.ArgumentTypeError(
            f"invalid temperature {text!r}: expected a number in (0, 1]"
        ) from None
    if not math.isfinite(value) or not 0.0 < value <= 1.0:
        raise argparse.ArgumentTypeError(
            f"invalid temperature {text!r}: expected 0 < value <= 1"
        )
    return value


_CHAPTER_RANGE = re.compile(r"^(\d+)(?:-(\d+))?$")


def parse_chapter_ranges(text: str, chapter_count: int) -> list[int]:
    """Parse --chapters into sorted, 0-based chapter indices.

    The CLI is 1-based because that is how a human counts chapters; everything
    downstream (work paths, alignment.json) uses the EPUB's 0-based index, so
    the conversion happens here and nowhere else.

    Overlapping ranges are rejected rather than deduplicated: a range that
    names a chapter twice would make it ambiguous whether the slice rendered it
    once or twice, and the merge relies on every unit index appearing in
    exactly one slice.
    """
    if text is None or not text.strip():
        _fail("--chapters is empty; expected N or A-B, e.g. 1-3 or 1-3,5")

    selected: set[int] = set()
    for part in text.split(","):
        token = part.strip()
        if not token:
            _fail(f"--chapters {text!r}: empty range")
        match = _CHAPTER_RANGE.match(token)
        if match is None:
            _fail(f"--chapters {text!r}: {token!r} is not N or A-B")
        start = int(match.group(1))
        end = int(match.group(2)) if match.group(2) is not None else start
        if start < 1 or end < 1:
            _fail(
                f"--chapters {text!r}: chapter numbers are 1-based, "
                f"got {token!r}"
            )
        if start > end:
            _fail(f"--chapters {text!r}: range {token!r} starts after it ends")
        if end > chapter_count:
            _fail(
                f"--chapters {text!r}: chapter {end} does not exist; "
                f"the book has {chapter_count}"
            )
        for number in range(start, end + 1):
            if number in selected:
                _fail(
                    f"--chapters {text!r}: chapter {number} appears in more "
                    "than one range"
                )
            selected.add(number)

    return sorted(number - 1 for number in selected)


def _compact_ranges(indices: list[int]) -> str:
    """Render 0-based indices back as the 1-based A-B, C form the CLI takes."""
    spans: list[tuple[int, int]] = []
    for index in indices:
        number = index + 1
        if spans and number == spans[-1][1] + 1:
            spans[-1] = (spans[-1][0], number)
        else:
            spans.append((number, number))
    return ",".join(
        str(start) if start == end else f"{start}-{end}"
        for start, end in spans
    )


def qwen_voice_name(reference: Path) -> str:
    """Identity recorded in alignment.json for a cloned voice.

    The clip is the voice, so its file stem is the only name that means
    anything. The reference hash in work/source.json guards --resume against
    two different clips that happen to share a name.
    """
    return reference.stem or "qwen-clone"


def check_engine_args(
    engine: str, voice: str | None, qwen_ref: str | None, jobs: int
) -> None:
    """Reject an argument combination that cannot work before any work starts.

    All of these would otherwise fail after the EPUB was parsed, or much worse,
    after hundreds of sentences had been synthesized.
    """
    if engine == "qwen":
        if qwen_ref is None:
            _fail("--engine qwen needs --qwen-ref PATH: the reference WAV to clone")
        if voice is not None:
            _fail(
                f"--voice {voice!r} does not apply to --engine qwen; the speaker "
                "cloned from --qwen-ref is the voice"
            )
        if jobs != 1:
            _fail(
                f"--engine qwen needs --jobs 1, got {jobs}: every worker loads its "
                "own 2.4 GB copy of the model, which does not fit the target GPU"
            )
        return
    if qwen_ref is not None:
        _fail(f"--qwen-ref only applies to --engine qwen, not {engine}")


def resolve_voice(
    requested: str | None, language: str, engine: str = "piper"
) -> tuple[str | None, str | None]:
    """Pick the voice for a book, returning (voice, warning or None).

    An explicit --voice always wins: only the caller knows if a book is meant to
    be read in a language its metadata does not declare. The engine is part of
    the choice, though: Piper names use '_' and Edge names use '-', and handing
    one engine the other's name fails deep inside the synth step with a useless
    message, so it is rejected here.

    Qwen has no voice names at all: the reference WAV is the voice, so a name
    is a caller mistake rather than an override, and the returned name is None
    (main() uses the reference's stem for alignment.json).
    """
    if engine == "qwen":
        if requested:
            _fail(
                f"{requested!r} is a name-based voice; --engine qwen clones the "
                "speaker in --qwen-ref. Drop --voice and pass a reference WAV."
            )
        return None, None

    table = VOICE_TABLES[engine]

    if requested:
        looks_piper = "_" in requested
        if engine == "piper" and not looks_piper:
            _fail(
                f"{requested!r} looks like an Edge voice (names use '-'); "
                "use --engine edge, or pass a Piper voice such as es_ES-davefx-medium"
            )
        if engine == "edge" and looks_piper:
            _fail(
                f"{requested!r} looks like a Piper voice (names use '_'); "
                "use --engine piper, or pass an Edge voice such as es-MX-JorgeNeural"
            )
        expected = _voice_language(requested)
        if language in table and expected != language:
            return requested, (
                f"book language is {language!r} but voice {requested!r} speaks "
                f"{expected!r}; the narration will mispronounce the text"
            )
        return requested, None

    voice = table.get(language)
    if voice is None:
        known = ", ".join(sorted(table))
        _fail(
            f"book language {language!r} has no default {engine} voice; pass "
            f"--voice. Languages with a default: {known}"
        )
    return voice, None


def _log(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def _load_voice(model_path: str):
    """Load the ONNX voice once per process; workers each get their own copy."""
    global _VOICE, _VOICE_PATH
    if _VOICE is None or _VOICE_PATH != model_path:
        from piper import PiperVoice

        _VOICE = PiperVoice.load(model_path)
        _VOICE_PATH = model_path
    return _VOICE


def _synthesize(job: tuple[str, str, str]) -> str:
    text, wav_path, model_path = job
    voice = _load_voice(model_path)
    target = Path(wav_path)
    # Write to a sibling .part file and rename on success: --resume trusts any
    # existing WAV, so a killed run must never leave a truncated one behind.
    partial = target.with_suffix(target.suffix + ".part")
    try:
        with wave.open(str(partial), "wb") as handle:
            # Piper sets the WAV format from the first audio chunk it produces.
            # A unit that phonemizes to nothing produces no chunk at all, and
            # wave then refuses to close a file whose format was never set
            # ("# channels not specified"). Declaring the format up front turns
            # that into a legal zero-frame WAV, which the timeline already
            # models as start == end. A real book hit this on a separator line.
            handle.setnchannels(1)
            handle.setsampwidth(2)
            handle.setframerate(int(voice.config.sample_rate))
            voice.synthesize_wav(text, handle)
        os.replace(partial, target)
    except BaseException as exc:
        partial.unlink(missing_ok=True)
        raise RuntimeError(f"synthesis failed for {text[:70]!r}: {exc}") from exc
    return wav_path


def _frames(path: Path) -> tuple[int, int]:
    with wave.open(str(path), "rb") as handle:
        return handle.getnframes(), handle.getframerate()


_MAX_VOLUME = re.compile(
    r"max_volume:\s*(-?(?:inf|\d+(?:\.\d+)?))\s*dB", re.IGNORECASE
)


def parse_max_volume(stderr: str) -> float:
    """Peak level from `ffmpeg -af volumedetect` output.

    ffmpeg reports "-inf dB" for digital silence; treating that as a number
    would turn a broken reference into an enormous gain.
    """
    match = _MAX_VOLUME.search(stderr)
    if match is None:
        raise ValueError("ffmpeg volumedetect did not report max_volume")
    raw = match.group(1)
    if raw.lower().endswith("inf"):
        raise ValueError("reference is silent (max_volume -inf dBFS)")
    return float(raw)


def _reference_peak_dbfs(path: Path) -> float:
    if shutil.which("ffmpeg") is None:
        _fail("ffmpeg not found in PATH; the Qwen image installs it")
    command = [
        "ffmpeg", "-hide_banner", "-nostats",
        "-i", str(path), "-af", "volumedetect", "-f", "null", "-",
    ]
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(
            f"ffmpeg could not measure {path}: {result.stderr.strip()[-300:]}"
        )
    return parse_max_volume(result.stderr)


def normalize_reference(
    source: Path, target: Path, gain_db: float | None
) -> float:
    """Write the reference as 24 kHz mono PCM, about -1 dBFS peak.

    Returns the gain actually applied. With gain_db None the peak is measured
    and lifted to QWEN_REF_PEAK_DBFS; an explicit value is applied verbatim
    (0 dB still re-encodes, so the format contract holds).

    The level matters: on the target machine a -12.6 dBFS clip made the model
    invent 163 s of audio and hit the token cap, while the same clip at -1.1
    dBFS produced the sentence it was given.
    """
    peak = _reference_peak_dbfs(source)
    if gain_db is None:
        gain_db = QWEN_REF_PEAK_DBFS - peak
    _log(f"==> reference peak {peak:.1f} dBFS; applying gain {gain_db:+.1f} dB")
    resulting_peak = peak + gain_db
    if resulting_peak < QWEN_REF_QUIET_WARN_DBFS:
        _log(
            f"warning: reference will sit at {resulting_peak:.1f} dBFS peak; "
            "a quiet reference can make Qwen invent audio (use the default gain)"
        )

    partial = target.with_suffix(target.suffix + ".part")
    command = [
        "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
        "-i", str(source),
        "-af", f"volume={gain_db}dB",
        "-ar", str(QWEN_SAMPLE_RATE), "-ac", "1", "-c:a", "pcm_s16le",
        # The .part suffix hides the container from ffmpeg, so name the format.
        "-f", "wav", str(partial),
    ]
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode != 0:
        partial.unlink(missing_ok=True)
        raise RuntimeError(
            f"ffmpeg could not normalize {source} (exit {result.returncode}): "
            f"{result.stderr.strip()[-300:]}"
        )
    if not partial.is_file() or partial.stat().st_size == 0:
        partial.unlink(missing_ok=True)
        raise RuntimeError(f"ffmpeg produced no audio for reference {source}")
    os.replace(partial, target)
    return gain_db


def qwen_language(subtag: str) -> str:
    """Map an EPUB primary subtag to the name Qwen wants ('Spanish')."""
    name = QWEN_LANGUAGES.get(subtag)
    if name is None:
        _log(f"warning: no Qwen language for {subtag!r}; the model will auto-detect")
        return "Auto"
    return name


def _load_qwen(model_path: str):
    """Load the 2.4 GB model once per process and keep it on the GPU."""
    global _QWEN, _QWEN_PATH
    if _QWEN is not None and _QWEN_PATH == model_path:
        return _QWEN

    try:
        import torch
        from qwen_tts import Qwen3TTSModel
    except ImportError as exc:
        _fail(
            "--engine qwen needs torch and qwen-tts in the runtime; the lab image "
            f"has neither ({exc}). Run it on the laptop, with the command in README.md"
        )
    if not torch.cuda.is_available():
        _fail(
            "--engine qwen needs a CUDA device; none is visible in this container "
            "(pass --gpus all, and check the host driver)"
        )

    _log(f"==> loading {model_path} on {torch.cuda.get_device_name(0)}")
    started = time.perf_counter()
    _QWEN = Qwen3TTSModel.from_pretrained(
        model_path, device_map="cuda:0", dtype=torch.bfloat16
    )
    _QWEN_PATH = model_path
    _log(f"==> model loaded in {time.perf_counter() - started:.1f} s")
    return _QWEN


def _qwen_prompt(model, reference: Path):
    """Embed the reference once; every sentence reuses the same speaker vector."""
    global _QWEN_PROMPT, _QWEN_PROMPT_PATH
    path = str(reference)
    if _QWEN_PROMPT is None or _QWEN_PROMPT_PATH != path:
        _log("==> embedding the reference speaker")
        started = time.perf_counter()
        _QWEN_PROMPT = model.create_voice_clone_prompt(
            ref_audio=path,
            # Speaker embedding only. Measured on the target machine with an
            # English reference: ICL mode (with the transcript) drags English
            # phonetics into Spanish and produces wrong words (ASR 0.909 vs
            # 1.000), so x-vector is the mode this engine ships with.
            x_vector_only_mode=True,
        )
        _QWEN_PROMPT_PATH = path
        _log(f"==> reference embedded in {time.perf_counter() - started:.1f} s")
    return _QWEN_PROMPT


def _qwen_render_capped(
    generate: Callable[[int], tuple[object, int]],
    text: str,
    index: int,
    sampler: QwenSampler,
) -> tuple[object, int]:
    """Render one sentence and retry once if the length cap cut it off.

    `generate(max_new_tokens)` is a closure over the model so this decision
    logic stays free of torch and testable with a fake generator.

    The first budget comes from the sentence length. A sequence that reaches it
    may simply be a slow sentence rather than a runaway, so it is regenerated
    once at double the budget, and once more at the model's hard limit if the
    doubled budget is still not enough.

    Past that the line is kept and flagged rather than raising: one degenerate
    sentence must not abort a twenty-hour render. The QA gate reports units
    written at the ceiling, and because the work is resumable per sentence, a
    flagged unit can be re-rendered from its chapter slice afterwards.
    """
    budget = qwen_token_budget(text)
    audio, rate = generate(budget)
    if not qwen_reached_cap(len(audio), rate, budget):
        return audio, rate

    retry_budget = min(budget * 2, QWEN_MAX_NEW_TOKENS)
    _log(
        f"warning: unit {index} reached its {budget}-token cap "
        f"({len(audio) / rate:.1f} s) for {text[:60]!r}; retrying at "
        f"{retry_budget} tokens"
    )
    audio, rate = generate(retry_budget)
    if not qwen_reached_cap(len(audio), rate, retry_budget):
        return audio, rate

    # Still capped. Aborting a twenty-hour render over one sentence is the
    # wrong failure mode: the run is resumable, a single unit is re-renderable
    # from its chapter slice, and the QA gate flags anything written at the
    # ceiling. So take one final attempt at the model's hard limit and keep the
    # result, loudly, rather than refusing to finish the book.
    if retry_budget < QWEN_MAX_NEW_TOKENS:
        _log(
            f"warning: unit {index} still capped at {retry_budget} tokens; "
            f"final attempt at {QWEN_MAX_NEW_TOKENS}"
        )
        audio, rate = generate(QWEN_MAX_NEW_TOKENS)
    _log(
        f"warning: unit {index} written at the {QWEN_MAX_NEW_TOKENS}-token "
        f"ceiling ({len(audio) / rate:.1f} s) for {text[:60]!r}; "
        "the QA gate will flag it for re-rendering"
    )
    return audio, rate


def _qwen_unit(
    text: str,
    wav_path: str,
    model,
    prompt,
    language: str,
    sampler: QwenSampler,
    index: int,
) -> None:
    """One sentence through Qwen, as a 24 kHz mono 16-bit WAV.

    The .part discipline is the same as Piper and Edge. A speakable sentence
    that produces no audio is an error, not a silent unit: silence in the
    middle of a narration is indistinguishable from a bug to the listener.
    """
    import numpy as np
    import torch

    target = Path(wav_path)
    partial = target.with_suffix(target.suffix + ".part")

    if not _SPEAKABLE.search(text):
        with wave.open(str(partial), "wb") as handle:
            handle.setnchannels(1)
            handle.setsampwidth(2)
            handle.setframerate(QWEN_SAMPLE_RATE)
        os.replace(partial, target)
        return

    def generate(max_new_tokens: int) -> tuple[object, int]:
        # A fixed seed per sentence makes a re-run reproduce the same audio;
        # the retry keeps the seed so it continues the same take, not a new one.
        torch.manual_seed(QWEN_SEED)
        wavs, rate = model.generate_voice_clone(
            text=text,
            language=language,
            voice_clone_prompt=prompt,
            **qwen_generate_args(sampler, max_new_tokens),
        )
        if rate != QWEN_SAMPLE_RATE:
            raise RuntimeError(
                f"model returned {rate} Hz, expected {QWEN_SAMPLE_RATE} Hz"
            )
        raw = wavs[0]
        if hasattr(raw, "detach"):
            raw = raw.detach().float().cpu().numpy()
        return np.asarray(raw, dtype=np.float32).reshape(-1), rate

    try:
        audio, _ = _qwen_render_capped(generate, text, index, sampler)
        if audio.size == 0 or not np.any(audio):
            raise RuntimeError("model returned no audio")
        if not np.isfinite(audio).all():
            raise RuntimeError("model returned non-finite samples")
        pcm = (np.clip(audio, -1.0, 1.0) * 32767.0).astype(np.int16)
        with wave.open(str(partial), "wb") as handle:
            handle.setnchannels(1)
            handle.setsampwidth(2)
            handle.setframerate(QWEN_SAMPLE_RATE)
            handle.writeframes(pcm.tobytes())
        os.replace(partial, target)
    except BaseException as exc:
        partial.unlink(missing_ok=True)
        raise RuntimeError(
            f"qwen synthesis failed for unit {index} {text[:70]!r}: {exc}"
        ) from exc


def _qwen_synthesize_all(
    jobs: list[tuple[str, str, int]],
    reference: Path,
    model_path: str,
    language: str,
    sampler: QwenSampler,
) -> None:
    model = _load_qwen(model_path)
    prompt = _qwen_prompt(model, reference)
    total = len(jobs)
    started = time.perf_counter()
    for done, (text, path, index) in enumerate(jobs, 1):
        _qwen_unit(text, path, model, prompt, language, sampler, index)
        if done % 25 == 0 or done == total:
            _log(f"    {done}/{total}")
    elapsed = time.perf_counter() - started
    _log(f"==> qwen synthesized {total} sentences in {elapsed:.1f} s "
         f"({elapsed / total:.2f} s/sentence)")


async def _edge_unit(text: str, wav_path: str, voice: str, semaphore) -> None:
    """One sentence through Edge, then decoded to the canonical WAV.

    Edge answers with MP3, so ffmpeg has to run per sentence; that is the price
    of keeping the timings exact. The .part discipline is the same as the Piper
    path: a half-written file must never be mistaken for a finished one.
    """
    import asyncio

    import edge_tts

    target = Path(wav_path)
    partial = target.with_suffix(target.suffix + ".part")
    mp3 = target.with_suffix(".mp3.part")

    # A unit with no letters or digits (a lone "?", a rule of dashes) has
    # nothing to say. Edge answers with an empty stream and the retry loop would
    # treat that as a transient failure and abort the whole book. Write the legal
    # zero-frame WAV instead: the timeline already models it as start == end and
    # the alignment drops it.
    if not _SPEAKABLE.search(text):
        with wave.open(str(partial), "wb") as handle:
            handle.setnchannels(1)
            handle.setsampwidth(2)
            handle.setframerate(EDGE_SAMPLE_RATE)
        os.replace(partial, target)
        return

    async with semaphore:
        last: BaseException | None = None
        for attempt in range(EDGE_RETRIES):
            try:
                await edge_tts.Communicate(text, voice).save(str(mp3))
                process = await asyncio.create_subprocess_exec(
                    "ffmpeg", "-y", "-loglevel", "error", "-i", str(mp3),
                    "-ar", str(EDGE_SAMPLE_RATE), "-ac", "1", "-c:a", "pcm_s16le",
                    # The .part suffix hides the container from ffmpeg, so name
                    # it explicitly: without this it refuses to open the output.
                    "-f", "wav", str(partial),
                    stdout=asyncio.subprocess.DEVNULL,
                    stderr=asyncio.subprocess.PIPE,
                )
                _, err = await process.communicate()
                if process.returncode != 0:
                    raise RuntimeError(err.decode("utf-8", "replace")[-200:])
                if not partial.is_file() or partial.stat().st_size == 0:
                    raise RuntimeError("ffmpeg produced no audio")
                os.replace(partial, target)
                mp3.unlink(missing_ok=True)
                return
            except BaseException as exc:  # retried, then re-raised by name
                last = exc
                mp3.unlink(missing_ok=True)
                partial.unlink(missing_ok=True)
                if attempt + 1 < EDGE_RETRIES:
                    # Exponential, capped, with jitter so six workers do not
                    # retry in lockstep against the same throttled endpoint.
                    delay = min(EDGE_BACKOFF_MAX, float(2 ** attempt))
                    await asyncio.sleep(delay + random.uniform(0, 1))
        raise RuntimeError(f"edge synthesis failed for {text[:70]!r}: {last}")


def _edge_synthesize_all(jobs: list[tuple[str, str]], voice: str, concurrency: int) -> None:
    import asyncio

    total = len(jobs)
    done = {"n": 0}

    async def run() -> None:
        semaphore = asyncio.Semaphore(max(1, concurrency))

        async def one(text: str, path: str) -> None:
            await _edge_unit(text, path, voice, semaphore)
            done["n"] += 1
            if done["n"] % 25 == 0 or done["n"] == total:
                _log(f"    {done['n']}/{total}")

        await asyncio.gather(*[one(text, path) for text, path in jobs])

    asyncio.run(run())


def _concat_wavs(paths: list[Path], target: Path) -> None:
    if not paths:
        raise ValueError("cannot concatenate an empty list of WAV files")
    with wave.open(str(paths[0]), "rb") as first:
        expected = (first.getnchannels(), first.getsampwidth(), first.getframerate())

    partial = target.with_suffix(target.suffix + ".part")
    try:
        with wave.open(str(partial), "wb") as out:
            out.setnchannels(expected[0])
            out.setsampwidth(expected[1])
            out.setframerate(expected[2])
            for path in paths:
                with wave.open(str(path), "rb") as source:
                    actual = (
                        source.getnchannels(),
                        source.getsampwidth(),
                        source.getframerate(),
                    )
                    if actual != expected:
                        raise RuntimeError(
                            f"{path}: audio format {actual} does not match {expected}; "
                            "refusing to splice incompatible WAVs"
                        )
                    out.writeframes(source.readframes(source.getnframes()))
        os.replace(partial, target)
    except BaseException:
        partial.unlink(missing_ok=True)
        raise


def _ffmetadata_escape(value: str) -> str:
    for char in ("\\", "=", ";", "#", "\n"):
        value = value.replace(char, "\\" + char)
    return value


def _write_m4b(
    chapter_wavs: list[Path],
    chapter_times: list[tuple[str, float, float]],
    target: Path,
    work: Path,
    rate: int,
    title: str,
    author: str,
) -> None:
    concat_file = work / "concat.txt"
    lines = ["ffconcat version 1.0"]
    for path in chapter_wavs:
        escaped = str(path.resolve()).replace("'", "'\\''")
        lines.append(f"file '{escaped}'")
    concat_file.write_text("\n".join(lines) + "\n", encoding="utf-8")

    metadata_file = work / "ffmetadata.txt"
    meta_lines = [";FFMETADATA1", f"title={_ffmetadata_escape(title)}"]
    if author:
        meta_lines.append(f"artist={_ffmetadata_escape(author)}")
    for chapter_title, start, end in chapter_times:
        # 1/1000 timebase is the muxer's practical precision for chapters and
        # keeps the marker times independent of the float sample rate.
        meta_lines.extend(
            [
                "[CHAPTER]",
                "TIMEBASE=1/1000",
                f"START={int(round(start * 1000))}",
                f"END={int(round(end * 1000))}",
                f"title={_ffmetadata_escape(chapter_title)}",
            ]
        )
    metadata_file.write_text("\n".join(meta_lines) + "\n", encoding="utf-8")

    if shutil.which("ffmpeg") is None:
        _fail("ffmpeg not found in PATH; the container image installs it")

    command = [
        "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
        "-f", "concat", "-safe", "0", "-i", str(concat_file),
        "-i", str(metadata_file),
        "-map", "0:a:0",
        "-map_metadata", "1",
        *FFMPEG_AUDIO_ARGS,
        "-ar", str(rate),
        "-movflags", "+faststart",
        str(target),
    ]
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(
            "ffmpeg failed to write "
            f"{target} (exit {result.returncode}):\n{result.stderr.strip()}"
        )
    if not target.is_file() or target.stat().st_size == 0:
        raise RuntimeError(f"ffmpeg reported success but {target} is missing or empty")


def _build_units(chapters: list[dict]) -> list[dict]:
    """Every unit of the whole book, each with a global index.

    Indices are assigned over ALL chapters before any slice filter is applied.
    That is what makes unit_GGGGG.wav collide-free across containers and keeps
    a slice traceable back to the same sentence in the whole-book alignment.
    """
    units: list[dict] = []
    for chapter in chapters:
        for unit in segment.split_chapter(chapter["paragraphs"]):
            unit["chapter"] = chapter["index"]
            unit["index"] = len(units)
            units.append(unit)
    return units


def _build_plan(work: Path, chapters: list[dict], units: list[dict]) -> list[dict]:
    """Group units into the per-chapter plan the synthesis loop consumes.

    Units already carry their global index, so a slice plan uses exactly the
    filenames a whole-book run would use for the same sentences.
    """
    plan: list[dict] = []
    for chapter in chapters:
        index = chapter["index"]
        chapter_dir = work / "units" / f"chapter_{index:04d}"
        chapter_dir.mkdir(parents=True, exist_ok=True)
        chapter_units = [unit for unit in units if unit["chapter"] == index]
        unit_paths = [
            chapter_dir / f"unit_{unit['index']:05d}.wav"
            for unit in chapter_units
        ]
        plan.append(
            {
                "index": index,
                "title": chapter["title"],
                "units": chapter_units,
                "unit_paths": unit_paths,
                "wav": work / "chapters" / f"chapter_{index:04d}.wav",
            }
        )
    (work / "chapters").mkdir(parents=True, exist_ok=True)
    return plan


def _synthesize_plan(
    plan: list[dict],
    *,
    resume: bool,
    engine: str,
    voice: str,
    jobs: int,
    model_path: Path | None,
    qwen_reference: Path | None,
    qwen_model: str,
    qwen_lang: str,
    language: str,
    sampler: QwenSampler,
) -> None:
    """Synthesize every sentence WAV that is missing from a plan.

    --resume treats a chapter as done only when its chapter WAV and all of its
    sentence WAVs are present: the sentence WAVs are what the timings are
    counted from, so reusing only the chapter WAV would leave nothing to count.
    """
    pending: list[tuple[str, str, int]] = []
    for item in plan:
        complete = item["wav"].is_file() and all(
            path.is_file() for path in item["unit_paths"]
        )
        if resume and complete:
            _log(f"[skip] chapter {item['index']}: {item['title']} (cached)")
            continue
        for unit, unit_path in zip(item["units"], item["unit_paths"]):
            if resume and unit_path.is_file():
                continue
            # Normalise for the synthesiser only. unit["text"] is what
            # alignment.json stores and what the app matches Kindle page text
            # against, so it must stay byte-identical to the EPUB: normalising
            # the stored text silently breaks read-along.
            spoken = normalize.normalize(unit["text"], language)
            # The original index travels with the job: it is what names the
            # WAV file and what a cap failure must report, while the alignment
            # renumbers the surviving units later.
            pending.append((spoken, str(unit_path), unit["index"]))

    if not pending:
        return

    _log(f"==> synthesizing {len(pending)} sentences with {jobs} job(s)")
    if engine == "edge":
        _edge_synthesize_all(
            [(text, path) for text, path, _ in pending], voice, jobs
        )
        pending_jobs = []
    elif engine == "qwen":
        assert qwen_reference is not None
        _qwen_synthesize_all(
            pending, qwen_reference, qwen_model, qwen_lang, sampler
        )
        pending_jobs = []
    else:
        assert model_path is not None
        pending_jobs = [
            (text, path, str(model_path)) for text, path, _ in pending
        ]
    if engine == "piper" and jobs > 1 and len(pending_jobs) > 1:
        # spawn, not fork: forking a process that already imported onnxruntime
        # duplicates its thread pool state and hangs or crashes.
        context = multiprocessing.get_context("spawn")
        with ProcessPoolExecutor(max_workers=jobs, mp_context=context) as pool:
            for done, _ in enumerate(
                pool.map(_synthesize, pending_jobs, chunksize=4), 1
            ):
                if done % 25 == 0 or done == len(pending_jobs):
                    _log(f"    {done}/{len(pending_jobs)}")
    elif pending_jobs:
        for done, job in enumerate(pending_jobs, 1):
            _synthesize(job)
            if done % 25 == 0 or done == len(pending_jobs):
                _log(f"    {done}/{len(pending_jobs)}")


def _concat_plan(plan: list[dict], *, force: bool = False) -> None:
    """Splice each chapter's unit WAVs into its chapter WAV.

    Existing chapter WAVs are kept unless forced, which is the historical
    resume behaviour: without --resume, a rerun reuses whatever the previous
    run already concatenated.
    """
    for item in plan:
        missing = [path for path in item["unit_paths"] if not path.is_file()]
        if missing:
            _fail(
                f"chapter {item['index']}: {len(missing)} sentence WAV "
                "missing after synthesis"
            )
        if force or not item["wav"].is_file():
            _concat_wavs(item["unit_paths"], item["wav"])


def _write_silent_wav(target: Path, rate: int) -> None:
    """Write a legal zero-frame WAV for a chapter with no surviving units.

    The whole-book path always concatenates something for every chapter; a
    chapter whose only sentences produced no audio still needs a file in the
    m4b concat list so the chapter markers and the plan stay one-to-one.
    """
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_suffix(target.suffix + ".part")
    with wave.open(str(partial), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
    os.replace(partial, target)


def _measure_plan(plan: list[dict]) -> tuple[int, list[tuple[dict, Path, int]]]:
    """Read every unit WAV once and enforce a single sample rate.

    Returns (sample_rate, [(unit, path, frames), ...]) in plan order, which is
    the reading order the alignment depends on.
    """
    sample_rate: int | None = None
    measured: list[tuple[dict, Path, int]] = []
    for item in plan:
        for unit, unit_path in zip(item["units"], item["unit_paths"]):
            count, rate = _frames(unit_path)
            if sample_rate is None:
                sample_rate = rate
            elif rate != sample_rate:
                _fail(
                    f"{unit_path}: sample rate {rate} Hz differs from "
                    f"{sample_rate} Hz; the voice changed mid-run"
                )
            measured.append((unit, unit_path, count))
    if sample_rate is None:
        _fail("no sentence WAVs to measure; nothing to assemble")
    return sample_rate, measured


def _assemble_book(
    book: dict,
    plan: list[dict],
    *,
    voice: str,
    engine: str,
    source_sha: str,
    out_dir: Path,
    work: Path,
    expected_rate: int | None = None,
) -> dict:
    """frames -> timeline -> chapter entries -> audio.m4b + alignment.json.

    Shared by the whole-book render and the merge so both produce the same
    arithmetic and schema; the read-along client depends on sum(end - start)
    matching the PCM the units actually contain.
    """
    sample_rate, measured = _measure_plan(plan)
    if expected_rate is not None and sample_rate != expected_rate:
        _fail(
            f"unit WAVs are {sample_rate} Hz but the slices declare "
            f"{expected_rate} Hz"
        )

    # A zero-frame WAV carries no audio. Keeping it would give two units the
    # same start time, which breaks the strictly increasing alignment contract.
    aligned_units: list[dict] = []
    aligned_frames: list[int] = []
    dropped = 0
    for unit, _unit_path, count in measured:
        if count > 0:
            aligned_units.append(unit)
            aligned_frames.append(count)
        else:
            dropped += 1
    if dropped:
        _log(
            f"warning: dropped {dropped} sentence(s) that synthesized to "
            "zero frames"
        )
    if not aligned_units:
        _fail(
            "every sentence synthesized to zero frames; check the voice "
            "and data-dir"
        )

    times = timeline.unit_times(aligned_frames, sample_rate)
    chapter_of = [unit["chapter"] for unit in aligned_units]
    bounds = {
        chapter: (start, end)
        for chapter, start, end in timeline.chapter_bounds(times, chapter_of)
    }

    # Chapters with no synthesizable text still get an entry, collapsed onto the
    # end of whatever came before, so chapter indices stay contiguous.
    chapters = book["chapters"]
    chapter_entries: list[dict] = []
    previous_end = 0.0
    for chapter in chapters:
        start, end = bounds.get(chapter["index"], (previous_end, previous_end))
        chapter_entries.append(
            {
                "index": chapter["index"],
                "title": chapter["title"],
                "start": start,
                "end": end,
            }
        )
        previous_end = end

    duration = timeline.total_duration(times)
    audio_path = out_dir / AUDIO_FILE
    _write_m4b(
        chapter_wavs=[item["wav"] for item in plan],
        chapter_times=[
            (entry["title"], entry["start"], entry["end"])
            for entry in chapter_entries
        ],
        target=audio_path,
        work=work,
        rate=sample_rate,
        title=book["title"],
        author=book["author"],
    )

    alignment = {
        "schema": 1,
        "book": {
            "title": book["title"],
            "author": book["author"],
            "language": book["language"],
            "source_sha256": source_sha,
        },
        "voice": {
            "name": voice,
            "engine": engine,
            "sample_rate": sample_rate,
        },
        "audio": {"file": AUDIO_FILE, "duration": duration},
        "chapters": chapter_entries,
        "units": [
            {
                # `index` is positional after zero-frame units are dropped.
                # `source_index` is the pre-drop number that names the WAV
                # (unit_<source_index>.wav), so the app can re-render a unit it
                # reported without guessing the offset; on the shipped Daemon
                # render the two diverge by 6 from chapter 38 onward.
                "index": position,
                "source_index": unit["index"],
                "chapter": unit["chapter"],
                "paragraph": unit["paragraph"],
                "sentence": unit["sentence"],
                "text": unit["text"],
                "start": start,
                "end": end,
            }
            for position, (unit, (start, end)) in enumerate(
                zip(aligned_units, times)
            )
        ],
    }
    (out_dir / "alignment.json").write_text(
        json.dumps(alignment, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )

    _log(
        f"==> wrote {audio_path} ({duration:.3f} s of source audio, "
        f"{len(alignment['units'])} aligned sentences)"
    )
    return alignment


def _write_slice(
    out_dir: Path,
    plan: list[dict],
    *,
    source_sha: str,
    qwen_ref_sha: str | None,
    voice: str,
    engine: str,
    book: dict,
) -> dict:
    """Write slice.json, the contract a merge container consumes.

    It records the source/voice identity so merge can refuse slices from a
    different book or narrator, plus one row per surviving unit with its global
    index, relative path and frame count. Zero-frame units are omitted exactly
    as the whole-book alignment omits them.
    """
    sample_rate, measured = _measure_plan(plan)
    frames_by_chapter: dict[int, int] = {item["index"]: 0 for item in plan}
    for unit, _path, count in measured:
        frames_by_chapter[unit["chapter"]] += count

    aligned = [
        (unit, path, count)
        for unit, path, count in measured
        if count > 0
    ]
    dropped = len(measured) - len(aligned)
    if dropped:
        _log(
            f"warning: dropped {dropped} sentence(s) that synthesized to "
            "zero frames"
        )
    if not aligned:
        _fail(
            "every sentence synthesized to zero frames; check the voice "
            "and data-dir"
        )

    payload = {
        "schema": 1,
        "source_sha256": source_sha,
        "qwen_ref_sha256": qwen_ref_sha,
        "voice": {
            "name": voice,
            "engine": engine,
            "sample_rate": sample_rate,
        },
        "book": {
            "title": book["title"],
            "author": book["author"],
            "language": book["language"],
        },
        "chapters": [
            {
                "index": item["index"],
                "title": item["title"],
                "frame_count": frames_by_chapter[item["index"]],
            }
            for item in plan
        ],
        "units": [
            {
                "index": unit["index"],
                "chapter": unit["chapter"],
                "paragraph": unit["paragraph"],
                "sentence": unit["sentence"],
                "text": unit["text"],
                "path": str(path.relative_to(out_dir)),
                "frames": count,
            }
            for unit, path, count in aligned
        ],
    }
    (out_dir / SLICE_FILE).write_text(
        json.dumps(payload, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    _log(
        f"==> wrote {out_dir / SLICE_FILE} ({len(aligned)} units, "
        f"{sum(frames_by_chapter.values())} frames)"
    )
    return payload


def _load_slices(directories: list[Path]) -> list[tuple[Path, dict]]:
    """Read every slice.json, failing on anything merge cannot trust."""
    loaded: list[tuple[Path, dict]] = []
    for directory in directories:
        path = directory / SLICE_FILE
        if not path.is_file():
            _fail(
                f"{directory}: no {SLICE_FILE}; is that a --chapters slice "
                "output?"
            )
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            _fail(f"{path}: not readable slice metadata ({exc})")
        if data.get("schema") != 1:
            _fail(
                f"{path}: unsupported schema {data.get('schema')!r}; "
                "this merge understands schema 1"
            )
        loaded.append((directory, data))
    return loaded


def _qa_gate(args: argparse.Namespace, out_dir: Path, work: Path) -> bool:
    """Write qa.json and apply --qa-strict to a finished render.

    Called only once alignment.json exists. Slice mode has no alignment, so it
    never reaches this; a merge does, because it rebuilds a full book.

    Returns False when the strict gate rejects the render.
    """
    if not (args.qa or args.qa_strict):
        return True
    # Imported here rather than at module scope so a normal render does not
    # pay for (or depend on) the QA module, which is optional tooling.
    import qa

    _log("==> checking the render for likely defects")
    qa_report = qa.analyse(out_dir / "alignment.json", work / "units")
    qa.write_report(qa_report, out_dir / "qa.json")
    summary = qa_report["summary"]
    _log(
        f"==> qa: {summary['flagged_units']}/{qa_report['units']} units flagged "
        f"({summary['flag_entries']} entries); qa.json written"
    )
    if args.qa_strict and summary["flagged_units"] > 0:
        _log(
            f"error: QA gate flagged {summary['flagged_units']} unit(s); "
            "refusing to publish a render with --qa-strict"
        )
        return False
    return True


def _merge(args: argparse.Namespace, epub_path: Path) -> int:
    """Rebuild full-book artefacts from disjoint chapter slices.

    Every slice was rendered by another container from the same EPUB and voice,
    and records the global unit indices it produced. Merge re-orders those rows
    by index, copies the WAVs into the target's own work tree, and then runs
    the same assemble step as a whole-book render, so the result is structurally
    identical to a single-container run.
    """
    qwen_ref_sha: str | None = None
    if args.qwen_ref is not None:
        qwen_ref = Path(args.qwen_ref)
        if not qwen_ref.is_file():
            _fail(f"reference WAV not found: {qwen_ref}")
        qwen_ref_sha = _sha256(qwen_ref)

    source_sha = _sha256(epub_path)
    try:
        book = epub_text.read_epub(str(epub_path))
    except epub_text.EpubError as exc:
        _fail(str(exc))
    chapters = book["chapters"]

    directories = [
        Path(part.strip()) for part in args.merge.split(",") if part.strip()
    ]
    if not directories:
        _fail("--merge needs at least one slice directory")
    for directory in directories:
        if not directory.is_dir():
            _fail(f"slice directory not found: {directory}")
    slices = _load_slices(directories)

    reference_dir, reference = slices[0]
    voice = reference["voice"]["name"]
    engine = reference["voice"]["engine"]
    sample_rate = int(reference["voice"]["sample_rate"])
    reference_qwen = reference.get("qwen_ref_sha256")

    if args.voice is not None and args.voice != voice:
        _fail(
            f"--voice {args.voice!r} does not match the slices' voice "
            f"{voice!r} ({reference_dir})"
        )

    for directory, data in slices[1:]:
        if data["source_sha256"] != source_sha:
            _fail(
                f"{directory}: slice was built from EPUB sha "
                f"{data['source_sha256'][:12]}, but {epub_path} is "
                f"{source_sha[:12]}"
            )
        if data["voice"]["name"] != voice:
            _fail(
                f"{directory}: voice {data['voice']['name']!r} differs from "
                f"{reference_dir}'s {voice!r}"
            )
        if data["voice"]["engine"] != engine:
            _fail(
                f"{directory}: engine {data['voice']['engine']!r} differs "
                f"from {reference_dir}'s {engine!r}"
            )
        if data.get("qwen_ref_sha256") != reference_qwen:
            _fail(
                f"{directory}: reference hash "
                f"{str(data.get('qwen_ref_sha256'))[:12]} differs from "
                f"{reference_dir}'s {str(reference_qwen)[:12]}"
            )

    # The first slice is not in slices[1:], so check it against the current
    # EPUB separately; the loop above catches the rest.
    if reference["source_sha256"] != source_sha:
        _fail(
            f"{reference_dir}: slice was built from EPUB sha "
            f"{reference['source_sha256'][:12]}, but {epub_path} is "
            f"{source_sha[:12]}"
        )

    if engine == "qwen":
        if qwen_ref_sha is None:
            _fail("merging qwen slices needs --qwen-ref to verify the reference")
        if reference_qwen != qwen_ref_sha:
            _fail(
                f"{reference_dir}: slice was cloned from reference "
                f"{str(reference_qwen)[:12]}, but --qwen-ref is "
                f"{qwen_ref_sha[:12]}"
            )
    elif args.qwen_ref is not None:
        _fail(f"--qwen-ref only applies to qwen slices, not {engine}")
    elif reference_qwen is not None:
        _fail(
            f"{reference_dir}: a {engine} slice must not record a qwen "
            "reference hash"
        )

    covered: dict[int, Path] = {}
    for directory, data in slices:
        for entry in data["chapters"]:
            index = entry["index"]
            if index in covered:
                _fail(
                    f"chapter {index} is covered by both {covered[index]} "
                    f"and {directory}"
                )
            if index < 0 or index >= len(chapters):
                _fail(f"{directory}: chapter {index} is not in {epub_path}")
            covered[index] = directory
    missing = [
        chapter["index"]
        for chapter in chapters
        if chapter["index"] not in covered
    ]
    if missing:
        _fail(
            "slices do not cover every chapter; missing "
            + ", ".join(str(index) for index in missing)
        )

    units_by_index: dict[int, tuple[Path, dict]] = {}
    for directory, data in slices:
        chapter_indices = {entry["index"] for entry in data["chapters"]}
        for unit in data["units"]:
            index = unit["index"]
            if index in units_by_index:
                _fail(
                    f"unit {index} appears in both "
                    f"{units_by_index[index][0]} and {directory}"
                )
            if unit["chapter"] not in chapter_indices:
                _fail(
                    f"{directory}: unit {index} names chapter "
                    f"{unit['chapter']}, which this slice does not cover"
                )
            units_by_index[index] = (directory, unit)
    if not units_by_index:
        _fail("no unit WAVs in the slices; nothing to merge")

    grouped: dict[int, list[tuple[Path, dict]]] = {
        chapter["index"]: [] for chapter in chapters
    }
    for index in sorted(units_by_index):
        directory, unit = units_by_index[index]
        grouped[unit["chapter"]].append((directory, unit))

    out_dir = Path(args.out)
    work = out_dir / "work"
    work.mkdir(parents=True, exist_ok=True)

    # A slice's own work/source.json records the identity it was rendered with
    # (normaliser and sampler included). Carry it into the merged manifest so a
    # later --resume cannot mix two normalisers or two samplers in one book.
    slice_manifests: list[dict] = []
    for directory, _data in slices:
        path = directory / "work" / "source.json"
        if not path.is_file():
            continue
        try:
            slice_manifests.append(json.loads(path.read_text(encoding="utf-8")))
        except json.JSONDecodeError:
            _fail(f"{path}: not readable source metadata")
    if slice_manifests:
        first = slice_manifests[0]
        for entry in slice_manifests[1:]:
            for key in (
                "normalizer",
                "qwen_temperature",
                "qwen_subtalker_temperature",
            ):
                if entry.get(key) != first.get(key):
                    _fail(
                        f"slice manifests disagree on {key}: "
                        f"{entry.get(key)!r} versus {first.get(key)!r}; "
                        "the slices were rendered with different text or "
                        "samplers"
                    )

    sampler = QwenSampler(
        temperature=args.qwen_temperature,
        subtalker_temperature=args.qwen_subtalker_temperature,
    )
    normalizer_version = normalize.VERSION
    if slice_manifests:
        first = slice_manifests[0]
        normalizer_version = int(first.get("normalizer", normalizer_version))
        sampler = QwenSampler(
            temperature=first.get("qwen_temperature", sampler.temperature),
            subtalker_temperature=first.get(
                "qwen_subtalker_temperature", sampler.subtalker_temperature
            ),
        )

    _check_source(
        work,
        source_sha,
        voice,
        engine,
        False,
        qwen_ref_sha,
        normalizer_version,
        sampler,
    )

    plan: list[dict] = []
    for chapter in chapters:
        index = chapter["index"]
        chapter_dir = work / "units" / f"chapter_{index:04d}"
        chapter_dir.mkdir(parents=True, exist_ok=True)
        chapter_units: list[dict] = []
        unit_paths: list[Path] = []
        for directory, unit in grouped[index]:
            source = (directory / unit["path"]).resolve()
            root = directory.resolve()
            if root != source and root not in source.parents:
                _fail(
                    f"{directory}: unit {unit['index']} path "
                    f"{unit['path']!r} escapes the slice directory"
                )
            if not source.is_file():
                _fail(
                    f"{directory}: unit {unit['index']} WAV is missing at "
                    f"{unit['path']}"
                )
            target = chapter_dir / f"unit_{unit['index']:05d}.wav"
            if source != target.resolve():
                shutil.copy2(source, target)
            chapter_units.append(unit)
            unit_paths.append(target)
        plan.append(
            {
                "index": index,
                "title": chapter["title"],
                "units": chapter_units,
                "unit_paths": unit_paths,
                "wav": work / "chapters" / f"chapter_{index:04d}.wav",
            }
        )
    (work / "chapters").mkdir(parents=True, exist_ok=True)

    for item in plan:
        if item["unit_paths"]:
            _concat_wavs(item["unit_paths"], item["wav"])
        else:
            _write_silent_wav(item["wav"], sample_rate)

    _log(
        f"==> merging {len(slices)} slice(s), {len(units_by_index)} units, "
        f"{len(chapters)} chapters"
    )
    _assemble_book(
        book,
        plan,
        voice=voice,
        engine=engine,
        source_sha=source_sha,
        out_dir=out_dir,
        work=work,
        expected_rate=sample_rate,
    )
    if not _qa_gate(args, out_dir, work):
        return 1
    return 0


def _parse_args(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Generate a chaptered M4B audiobook from an EPUB.",
    )
    parser.add_argument("--epub", required=True, help="path to the source EPUB")
    parser.add_argument("--out", required=True, help="output directory")
    parser.add_argument(
        "--voice",
        default=None,
        help="voice name, e.g. en_US-lessac-medium; default is chosen from the EPUB language",
    )
    parser.add_argument(
        "--jobs",
        type=int,
        default=1,
        help="worker processes; each loads its own copy of the voice (default 1)",
    )
    parser.add_argument(
        "--engine",
        choices=sorted(VOICE_TABLES),
        default="piper",
        help=(
            "synthesis engine (default piper; edge needs network access; qwen "
            "clones --qwen-ref and needs a GPU)"
        ),
    )
    parser.add_argument(
        "--qwen-ref",
        default=None,
        metavar="PATH",
        help="reference WAV to clone; required by --engine qwen",
    )
    parser.add_argument(
        "--qwen-ref-gain",
        type=parse_gain,
        default=None,
        metavar="DB",
        help=(
            "gain applied to the reference, in dB; default lifts its peak to "
            f"{QWEN_REF_PEAK_DBFS:g} dBFS (a quiet reference makes Qwen invent audio)"
        ),
    )
    parser.add_argument(
        "--qwen-temperature",
        type=parse_temperature,
        default=QWEN_DEFAULT_TEMPERATURE,
        metavar="T",
        help=(
            "text-side sampling temperature in (0, 1] "
            f"(default {QWEN_DEFAULT_TEMPERATURE:g}; 0.7 measured as stable and "
            "twice as flat as 0.9)"
        ),
    )
    parser.add_argument(
        "--qwen-subtalker-temperature",
        type=parse_temperature,
        default=QWEN_DEFAULT_SUBTALKER_TEMPERATURE,
        metavar="T",
        help=(
            "acoustic sub-talker temperature in (0, 1] "
            f"(default {QWEN_DEFAULT_SUBTALKER_TEMPERATURE:g}; 0.5 measured as the "
            "only value with no degenerate units)"
        ),
    )
    parser.add_argument(
        "--qwen-model",
        default=os.environ.get("QWEN_MODEL", QWEN_MODEL_DEFAULT),
        metavar="PATH_OR_ID",
        help=(
            "Qwen3-TTS Base checkpoint directory or Hugging Face id "
            f"(default {QWEN_MODEL_DEFAULT})"
        ),
    )
    parser.add_argument(
        "--resume",
        action="store_true",
        help="reuse WAVs already in --out from an interrupted run",
    )
    parser.add_argument(
        "--qa",
        action="store_true",
        help="write qa.json ranking likely synthesis defects after the render",
    )
    parser.add_argument(
        "--qa-strict",
        action="store_true",
        help=(
            "run the QA gate (implies --qa) and exit non-zero if any unit is "
            "flagged, so a batch render can refuse to publish"
        ),
    )
    parser.add_argument(
        "--chapters",
        default=None,
        metavar="A-B[,C-D...]",
        help=(
            "render only these 1-based chapter ranges and write slice.json "
            "instead of audio.m4b (e.g. 1-10,21-30)"
        ),
    )
    parser.add_argument(
        "--merge",
        default=None,
        metavar="DIR[,DIR...]",
        help=(
            "merge slice directories into a full audiobook in --out; "
            "--epub is required"
        ),
    )
    parser.add_argument(
        "--data-dir",
        default=DEFAULT_DATA_DIR,
        help=f"directory holding <voice>.onnx (default {DEFAULT_DATA_DIR})",
    )
    return parser.parse_args(argv)


def _check_source(
    work: Path,
    source_sha: str,
    voice: str,
    engine: str,
    resume: bool,
    qwen_ref_sha: str | None = None,
    normalizer_version: int = 0,
    sampler: QwenSampler | None = None,
) -> None:
    """Refuse to resume a work directory that belongs to another book or voice.

    For Qwen the voice is the reference clip, and two clips can share a file
    stem; the reference hash is part of the identity so a swapped reference is
    caught instead of splicing two speakers into one book.

    The normaliser version is part of the identity too: WAVs spoken from raw
    text and WAVs spoken from normalised text are different performances, and
    --resume trusts every existing file. Mixing them would be inaudible in the
    manifest and audible in the book.

    The sampler temperatures are the third such axis. Two temperatures produce
    different voices from the same reference, and only some sentences would be
    re-rendered, so the change would surface mid-chapter as a different
    narrator. A manifest without them predates the flags and is therefore the
    old 0.9 / 0.9 pair, which the current default must reject too.
    """
    sampler = sampler if sampler is not None else QwenSampler()
    manifest_path = work / "source.json"
    if manifest_path.is_file():
        try:
            recorded = json.loads(manifest_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            recorded = {}
        stale_normalizer = recorded.get("normalizer", 0) != normalizer_version
        recorded_temperature = recorded.get(
            "qwen_temperature", QWEN_LEGACY_TEMPERATURE
        )
        recorded_subtalker = recorded.get(
            "qwen_subtalker_temperature", QWEN_LEGACY_TEMPERATURE
        )
        stale_sampler = engine == "qwen" and (
            recorded_temperature != sampler.temperature
            or recorded_subtalker != sampler.subtalker_temperature
        )
        same = (
            recorded.get("source_sha256") == source_sha
            and recorded.get("voice") == voice
            and recorded.get("engine", "piper") == engine
            and recorded.get("qwen_ref_sha256") == qwen_ref_sha
            and not stale_normalizer
            and not stale_sampler
        )
        if not same and resume:
            if stale_normalizer:
                _fail(
                    f"{work} was built with normalizer version "
                    f"{recorded.get('normalizer', 0)}, this run uses "
                    f"{normalizer_version}. --resume would splice sentences spoken "
                    "from different text. Use a fresh --out directory or drop "
                    "--resume."
                )
            if stale_sampler:
                _fail(
                    f"{work} was rendered with qwen "
                    f"temperature/subtalker {recorded_temperature:g} / "
                    f"{recorded_subtalker:g}, this run uses "
                    f"{sampler.temperature:g} / {sampler.subtalker_temperature:g}. "
                    "--resume would mix two samplers inside one book. Use a "
                    "fresh --out directory or drop --resume."
                )
            _fail(
                f"{work} was built from a different source or voice "
                f"(recorded {recorded.get('source_sha256', '?')[:12]} / "
                f"{recorded.get('voice', '?')}/{recorded.get('engine', 'piper')}). "
                "Use a fresh --out directory "
                "or drop --resume."
            )
    work.mkdir(parents=True, exist_ok=True)
    manifest = {
        "source_sha256": source_sha,
        "voice": voice,
        "engine": engine,
        "normalizer": normalizer_version,
        **sampler.as_manifest(),
    }
    if qwen_ref_sha is not None:
        manifest["qwen_ref_sha256"] = qwen_ref_sha
    manifest_path.write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)

    epub_path = Path(args.epub)
    if not epub_path.is_file():
        _fail(f"EPUB not found: {epub_path}")

    if args.merge is not None:
        if args.chapters is not None:
            _fail(
                "--chapters and --merge cannot be combined; merge takes "
                "complete slices"
            )
        return _merge(args, epub_path)

    if args.jobs < 1:
        _fail(f"--jobs must be at least 1, got {args.jobs}")
    check_engine_args(args.engine, args.voice, args.qwen_ref, args.jobs)

    qwen_ref: Path | None = None
    if args.engine == "qwen":
        qwen_ref = Path(args.qwen_ref)
        if not qwen_ref.is_file():
            _fail(f"reference WAV not found: {qwen_ref}")

    try:
        book = epub_text.read_epub(str(epub_path))
    except epub_text.EpubError as exc:
        _fail(str(exc))

    sampler = QwenSampler(
        temperature=args.qwen_temperature,
        subtalker_temperature=args.qwen_subtalker_temperature,
    )
    qwen_lang = ""
    if args.engine == "qwen":
        assert qwen_ref is not None
        voice = qwen_voice_name(qwen_ref)
        voice_warning = None
        qwen_lang = qwen_language(book["language"])
        _log(
            f"==> cloning {voice!r} from {qwen_ref}; narrating as {qwen_lang}; "
            f"temperature {sampler.temperature:g} / subtalker "
            f"{sampler.subtalker_temperature:g}"
        )
    else:
        voice, voice_warning = resolve_voice(args.voice, book["language"], args.engine)
        if voice_warning:
            _log(f"warning: {voice_warning}")
        if args.voice is None:
            _log(f"==> no --voice given; language {book['language']!r} -> {voice}")

    model_path: Path | None = None
    if args.engine == "piper":
        model_path = Path(args.data_dir) / f"{voice}.onnx"
        if not model_path.is_file():
            _fail(
                f"voice {voice!r} not found at {model_path}. "
                "Build the image with the voice baked in, or pass --data-dir."
            )
    elif args.engine == "qwen":
        # A Hugging Face id downloads on first use; an explicit path that does
        # not exist is a typo and should fail now, not after the EPUB parse.
        candidate = Path(args.qwen_model)
        if candidate.is_absolute() and not candidate.is_dir():
            _fail(f"Qwen model directory not found: {candidate}")

    out_dir = Path(args.out)
    work = out_dir / "work"
    work.mkdir(parents=True, exist_ok=True)

    source_sha = _sha256(epub_path)
    qwen_ref_sha = _sha256(qwen_ref) if qwen_ref is not None else None
    _check_source(
        work, source_sha, voice, args.engine, args.resume, qwen_ref_sha,
        normalize.VERSION, sampler,
    )

    qwen_reference: Path | None = None
    if qwen_ref is not None:
        qwen_reference = work / "qwen_ref.wav"
        gain = normalize_reference(qwen_ref, qwen_reference, args.qwen_ref_gain)
        _log(f"==> reference ready: {QWEN_SAMPLE_RATE} Hz mono ({gain:+.1f} dB)")

    chapters = book["chapters"]
    # Global indices first, selection second: a slice must use the same
    # unit_GGGGG.wav name for a sentence as the whole-book render would.
    all_units = _build_units(chapters)
    if not all_units:
        _fail(f"{epub_path}: no sentences extracted; nothing to synthesize")

    selected: list[int] | None = None
    render_chapters = chapters
    units = all_units
    if args.chapters is not None:
        selected = parse_chapter_ranges(args.chapters, len(chapters))
        selected_set = set(selected)
        render_chapters = [
            chapter for chapter in chapters if chapter["index"] in selected_set
        ]
        units = [
            unit for unit in all_units if unit["chapter"] in selected_set
        ]
        if not units:
            _fail(
                f"--chapters {args.chapters!r}: the selected chapters contain no "
                "sentences"
            )

    _log(
        f"==> {book['title']!r}: {len(chapters)} chapters, "
        f"{len(all_units)} sentences, voice {voice} ({args.engine})"
    )
    if selected is not None:
        _log(
            f"==> slice: chapters {_compact_ranges(selected)} of "
            f"{len(chapters)} (units {units[0]['index']}-{units[-1]['index']})"
        )

    plan = _build_plan(work, render_chapters, units)

    _synthesize_plan(
        plan,
        resume=args.resume,
        engine=args.engine,
        voice=voice,
        jobs=args.jobs,
        model_path=model_path,
        qwen_reference=qwen_reference,
        qwen_model=args.qwen_model,
        qwen_lang=qwen_lang,
        language=book["language"],
        sampler=sampler,
    )
    _concat_plan(plan)

    if selected is not None:
        if args.qa or args.qa_strict:
            _log(
                "warning: --qa needs a full-book alignment.json; a slice "
                "skips the QA gate"
            )
        _write_slice(
            out_dir,
            plan,
            source_sha=source_sha,
            qwen_ref_sha=qwen_ref_sha,
            voice=voice,
            engine=args.engine,
            book=book,
        )
        return 0

    _assemble_book(
        book,
        plan,
        voice=voice,
        engine=args.engine,
        source_sha=source_sha,
        out_dir=out_dir,
        work=work,
    )
    if not _qa_gate(args, out_dir, work):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
