#!/usr/bin/env python3
"""Build a chaptered M4B audiobook from an EPUB.

Four engines share one pipeline: extract -> segment -> synthesize one WAV per
sentence -> concatenate per chapter -> mux to M4B with chapter markers -> write
alignment.json.

Piper and Edge are name-based voices and run in the lab image. Qwen clones a
speaker from a reference WAV; it needs a GPU, so it runs on the laptop in its
own image (see README.md). Pocket TTS also clones a reference, runs on the CPU
and ships as a standalone binary; it is driven through its HTTP server so the
model is loaded once per worker instead of once per sentence.

Everything heavy runs one-shot per sentence but loads the voice once per
process: the Piper CLI reloads its ONNX model on every call, and Qwen's 2.4 GB
weights are far too expensive to reload per sentence.
"""

from __future__ import annotations

import argparse
import hashlib
import http.client
import json
import math
import multiprocessing
import os
import random
import re
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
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

# Qwen and Pocket are not name-based voice tables: they clone whoever is in
# --qwen-ref / --pocket-voice, so the "voice" is the reference clip itself. The
# empty tables make argparse accept the engines while keeping resolve_voice
# honest about there being no default name.
VOICE_TABLES = {
    "piper": LANGUAGE_VOICES,
    "edge": EDGE_LANGUAGE_VOICES,
    "qwen": {},
    "pocket": {},
}

# Edge always answers with 24 kHz mono MP3. Decoding straight to that rate keeps
# the WAV headers, the per-chapter splice and the timeline in agreement without a
# resampling step whose rounding would show up in the alignment.
EDGE_SAMPLE_RATE = 24000
# A long book is thousands of requests against a throttled endpoint: a short
# retry budget dies near the end, which is exactly what happened at 96%
# of a real book. Back off far enough to ride out a throttling window.
EDGE_RETRIES = 6
EDGE_BACKOFF_MAX = 20.0
# Edge can go quiet without ever failing: the socket stays open, no bytes
# arrive, and the coroutine waits forever at 0.00% CPU (observed at 9,919 of
# 9,922 sentences on a real render). edge-tts's receive_timeout only bounds a
# single socket read, not DNS resolution, TLS setup, a blocked write or the
# close handshake, so the whole request is bounded here. A sentence is a few
# seconds of audio and Edge returns it far faster than real time; the slowest
# unit in the reference render was 28 s of audio, so 60 s is an order of
# magnitude of headroom. A timeout is a transient failure and goes through the
# same retry path as a network error.
EDGE_SENTENCE_TIMEOUT = 60.0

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

# Pocket TTS (kyutai-labs) is a distilled CPU model that clones a reference
# voice from an exported .safetensors file. It is not name-based either: the
# conditioning file is the voice, so its table is empty like Qwen's.
#
# The binary speaks the language names the checkpoint is published under, not
# ISO subtags. Only the base languages are accepted: the *_24l variants are
# unreleased previews that need a bigger model, and the dated english_* ids are
# training snapshots, not a contract worth exposing through the CLI.
POCKET_LANGUAGES = {
    "en": "english",
    "es": "spanish",
    "fr": "french",
    "de": "german",
    "it": "italian",
    "pt": "portuguese",
    "nl": "dutch",
}
# The server answers with 24 kHz mono 16-bit PCM. It is read from the response
# header instead of assumed, but a punctuation-only unit never reaches the
# server, so its zero-frame WAV has to be declared at the engine's rate.
POCKET_SAMPLE_RATE = 24000
# Pocket publishes larger, higher-quality variants of the same language models
# (for example spanish_24l). They share the language name as a prefix, so a
# variant is accepted wherever a language name is.

POCKET_DEFAULT_BIN = "pocket-tts"
# Exporting a voice from a longer clip OOM-killed a 12 GB WSL container, so the
# README insists on ~20 s of reference audio and this only guards the format.
POCKET_VOICE_SUFFIXES = {".safetensors", ".wav"}
# The first start of a language downloads its weights; a warm start measured
# 0.3-0.5 s on the target machine. A cold, rate-limited download can take
# minutes, and a too-short budget would look like a crash.
POCKET_SERVER_START_TIMEOUT = 600.0
# One sentence is a few seconds of audio; the budget is for a loaded machine,
# not for a runaway, because the server never streams more than the text asks.
POCKET_REQUEST_TIMEOUT = 600.0
# The server serialises requests inside one process, so --pocket-jobs maps to
# separate server processes, one per worker, each with its own model copy.
POCKET_DEFAULT_JOBS = 1

# Pocket sometimes ends a sentence early instead of reading it. Ten requests for
# one 116-character sentence returned 7.56, 6.36, 6.76, 7.08, 6.52, 6.60, 6.52,
# 6.20, 6.04 and 6.84 s, and ASR on the 6.36 s take heard "de los perpiciosos y
# los corruptos" for "de los supersticiosos y los corruptos": words disappear
# rather than being spoken faster. Nothing in the request makes one draw safe —
# the 3.3.0 server ignores temperature (see POCKET_TEMPERATURE) and seeds its
# sampler once per process, so every request is a fresh draw — which leaves
# duration as the only observable a client can judge a take by.
# The shipped Spanish book measures a median of 14.0 characters per second (p50
# over its 12,463 units). 14.3 is the nominal figure the ratio below was
# calibrated with, and being 2% higher it is the slightly lenient end: a take
# has to be a touch shorter to trip the guard than at the measured median.
POCKET_CHARS_PER_SECOND = 14.3
# Very short units ("—Al daemon.") are a word or two, where a tenth of a second
# of clipped tail moves the ratio by tens of percent. The floor keeps them from
# being re-rendered for no reason: 0.5 s already exceeds a complete reading of 7
# characters at the median rate.
POCKET_MIN_EXPECTED_SECONDS = 0.5
# A take under 0.8 of the expected duration is re-requested. The complete take
# of the sentence above was 0.93 of its 8.11 s estimate, and the take ASR caught
# dropping words was 0.78, so 0.8 separates the verified bad take from ordinary
# prosodic variation. Lower would miss it; higher would re-render on no evidence
# ("0.8" is 17.9 chars/s, which is 8.8% of the book's units already). A retry
# costs ~0.4 s of CPU for ~7 s of audio and only the longest take is kept, so
# the guard is cheap on both sides.
POCKET_RETRY_RATIO = 0.8
# Three attempts: one re-request already replaces the worst of the ten takes
# above, and each one is an independent draw, so the chance of three
# consecutive degenerate takes is small. The cap also bounds the cost of a
# sentence that is legitimately terse and simply keeps tripping the ratio. A
# unit that is still short after three takes does not clean up: those are the
# ones the model truncates on every draw (measured: ten draws of one unit under
# test stayed at 0.47-0.67 of expected), and the undistilled spanish_24l
# checkpoint reads the same sentences in full. That is a model change, not
# something a retry can reach.
POCKET_MAX_ATTEMPTS = 3
# Sent on every request for the record, not because the field works: 3.3.0's
# serve handler parses only `text`, `voice_url` and `voice_wav`, and
# temperature=100.0 — or a non-numeric value, which a parsed float would reject
# — reproduces the same ten durations in the same order. So the server runs the
# model config's own 0.3, the same value the `generate` CLI uses, and the
# sampler is what it is. The field stays because it is the obvious place for a
# server to honour it, and it documents the intent next to the duration guard
# that is what actually removes the bad takes.
POCKET_TEMPERATURE = 0.3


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


@dataclass(frozen=True)
class PocketConfig:
    """Everything one Pocket run needs to talk to its server processes.

    It travels as one object because the binary, the conditioning file and the
    language must agree: a server started for the wrong language reads Spanish
    text with an English phonemizer, and the resume guard has to see the same
    triple that the audio was produced with.
    """

    binary: str
    voice: Path
    language: str
    workers: int = POCKET_DEFAULT_JOBS


def pocket_language(subtag: str) -> str:
    """Map an EPUB primary subtag to the name Pocket publishes the model under."""
    name = POCKET_LANGUAGES.get(subtag)
    if name is None:
        known = ", ".join(sorted(POCKET_LANGUAGES.values()))
        _fail(
            f"book language {subtag!r} has no Pocket TTS model; pass "
            f"--pocket-language. Supported languages: {known}"
        )
    return name


def _is_pocket_variant(value: str) -> bool:
    """True for a variant of a known model, such as 'spanish_24l'.

    Pocket names the larger versions with the language name plus a suffix, so
    the prefix is what has to match. The suffix is left to the binary, which is
    the only thing that knows which variants exist.
    """
    base = value.split("_", 1)[0]
    return base in POCKET_LANGUAGES.values() and "_" in value


def parse_pocket_language(text: str) -> str:
    """argparse type for --pocket-language.

    Both the model name ('spanish') and the ISO subtag ('es') are accepted and
    normalised to the model name, so a run can be reproduced from either form.
    Anything else is rejected here rather than after a 20 s model load.
    """
    value = text.strip().lower()
    mapped = POCKET_LANGUAGES.get(value)
    if mapped is not None:
        return mapped
    if value in POCKET_LANGUAGES.values():
        return value
    if _is_pocket_variant(value):
        return value
    known = ", ".join(
        f"{subtag}={name}" for subtag, name in sorted(POCKET_LANGUAGES.items())
    )
    raise argparse.ArgumentTypeError(
        f"invalid Pocket language {text!r}: expected one of {known}"
    )


def pocket_voice_name(voice: Path) -> str:
    """Identity recorded in alignment.json for a cloned voice.

    The conditioning file is the voice, so its stem is the only name that means
    anything. The hash in work/source.json guards --resume against two files
    that happen to share a name.
    """
    return voice.stem or "pocket-clone"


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
    engine: str,
    voice: str | None,
    qwen_ref: str | None,
    jobs: int,
    *,
    pocket_voice: str | None = None,
    pocket_bin: str | None = None,
    pocket_language: str | None = None,
    pocket_jobs: int | None = None,
) -> None:
    """Reject an argument combination that cannot work before any work starts.

    All of these would otherwise fail after the EPUB was parsed, or much worse,
    after hundreds of sentences had been synthesized.

    Pocket has two kinds of worker count and they are not interchangeable:
    --jobs would be parallel generate.py processes, while the backend it drives
    is a pool of server processes inside this one. Only --pocket-jobs is
    meaningful, so --jobs above 1 is rejected rather than silently ignored.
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
        _reject_non_qwen_flags(engine, pocket_voice, pocket_bin, pocket_language,
                               pocket_jobs)
        return

    if engine == "pocket":
        if pocket_voice is None:
            _fail(
                "--engine pocket needs --pocket-voice PATH: a .safetensors "
                "conditioning file (or a WAV to clone)"
            )
        if Path(pocket_voice).suffix.lower() not in POCKET_VOICE_SUFFIXES:
            known = ", ".join(sorted(POCKET_VOICE_SUFFIXES))
            _fail(
                f"--pocket-voice {pocket_voice} must be a {known} file; "
                "export a reference with `pocket-tts export-voice`"
            )
        if voice is not None:
            _fail(
                f"--voice {voice!r} does not apply to --engine pocket; the "
                "conditioning file in --pocket-voice is the voice"
            )
        if jobs != 1:
            _fail(
                f"--engine pocket needs --jobs 1, got {jobs}: use --pocket-jobs "
                "to choose how many Pocket servers to run"
            )
        if pocket_jobs is not None and pocket_jobs < 1:
            _fail(f"--pocket-jobs must be at least 1, got {pocket_jobs}")
        if pocket_language is not None:
            # parse_pocket_language already normalised the CLI value; this keeps
            # the function honest for direct callers (tests, future call sites).
            if (
                pocket_language not in POCKET_LANGUAGES.values()
                and not _is_pocket_variant(pocket_language)
            ):
                known = ", ".join(sorted(POCKET_LANGUAGES.values()))
                _fail(
                    f"invalid --pocket-language {pocket_language!r}; expected "
                    f"one of {known}"
                )
        if qwen_ref is not None:
            _fail("--qwen-ref only applies to --engine qwen, not pocket")
        return

    if qwen_ref is not None:
        _fail(f"--qwen-ref only applies to --engine qwen, not {engine}")
    _reject_non_qwen_flags(engine, pocket_voice, pocket_bin, pocket_language,
                           pocket_jobs)


def _reject_non_qwen_flags(
    engine: str,
    pocket_voice: str | None,
    pocket_bin: str | None,
    pocket_language: str | None,
    pocket_jobs: int | None,
) -> None:
    """Reject --pocket-* on an engine that has no Pocket backend."""
    if engine == "pocket":
        return
    if pocket_voice is not None:
        _fail(f"--pocket-voice only applies to --engine pocket, not {engine}")
    if pocket_bin is not None:
        _fail(f"--pocket-bin only applies to --engine pocket, not {engine}")
    if pocket_language is not None:
        _fail(f"--pocket-language only applies to --engine pocket, not {engine}")
    if pocket_jobs is not None:
        _fail(f"--pocket-jobs only applies to --engine pocket, not {engine}")


def resolve_voice(
    requested: str | None, language: str, engine: str = "piper"
) -> tuple[str | None, str | None]:
    """Pick the voice for a book, returning (voice, warning or None).

    An explicit --voice always wins: only the caller knows if a book is meant to
    be read in a language its metadata does not declare. The engine is part of
    the choice, though: Piper names use '_' and Edge names use '-', and handing
    one engine the other's name fails deep inside the synth step with a useless
    message, so it is rejected here.

    Qwen and Pocket have no voice names at all: the reference clip is the voice,
    so a name is a caller mistake rather than an override, and the returned name
    is None (main() uses the reference's stem for alignment.json).
    """
    if engine in ("qwen", "pocket"):
        if requested:
            flag = "--qwen-ref" if engine == "qwen" else "--pocket-voice"
            _fail(
                f"{requested!r} is a name-based voice; --engine {engine} clones "
                f"the speaker in {flag}. Drop --voice and pass a reference clip."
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


class _PocketBackendError(RuntimeError):
    """A per-sentence request failed in a way a fresh server process can fix.

    Kept distinct from an ordinary synthesis failure so one crashed server does
    not abort a book: the worker is restarted and the sentence is retried once.
    A second failure is a real defect and propagates.
    """


def _pocket_pcm(payload: bytes) -> tuple[bytes, int, int, int]:
    """Extract (PCM, channels, sample width, rate) from a Pocket WAV response.

    The server streams playback, so it writes placeholder sizes in the RIFF and
    data headers (measured: data size 2 GB on a 4 s clip). Trusting the header
    yields a WAV whose frame count is nonsense, so the PCM is everything after
    the data chunk header and the format comes from the fmt chunk.
    """
    if len(payload) < 12 or payload[:4] != b"RIFF" or payload[8:12] != b"WAVE":
        raise ValueError("response is not a RIFF/WAVE file")
    offset = 12
    fmt: tuple[int, int, int] | None = None
    while offset + 8 <= len(payload):
        chunk_id = payload[offset:offset + 4]
        size = int.from_bytes(payload[offset + 4:offset + 8], "little")
        body = offset + 8
        if chunk_id == b"fmt ":
            if size < 16 or body + 16 > len(payload):
                raise ValueError(f"truncated fmt chunk ({size} bytes)")
            audio_format, channels, rate, _byte_rate, _align, bits = (
                struct.unpack("<HHIIHH", payload[body:body + 16])
            )
            if audio_format != 1:
                raise ValueError(
                    f"unsupported audio format {audio_format}; expected PCM"
                )
            if channels < 1 or bits % 8 or bits == 0:
                raise ValueError(f"invalid PCM layout: {channels} ch, {bits} bits")
            if rate < 1:
                raise ValueError(f"invalid sample rate: {rate} Hz")
            fmt = (channels, bits // 8, rate)
        elif chunk_id == b"data":
            if fmt is None:
                raise ValueError("data chunk before fmt chunk")
            pcm = payload[body:]
            block = fmt[0] * fmt[1]
            # A partial frame cannot be written to a WAV; drop it rather than
            # let wave pad the file with a stray byte pair.
            return pcm[: len(pcm) - len(pcm) % block], fmt[0], fmt[1], fmt[2]
        # Chunks are word-aligned, so an odd size is followed by a pad byte.
        offset = body + size + (size & 1)
    raise ValueError("no data chunk in the response")


def _write_pcm_wav(
    target: Path, pcm: bytes, channels: int, sample_width: int, rate: int
) -> None:
    """Write PCM as a WAV under the .part discipline every engine follows.

    --resume trusts any existing WAV, so a killed run must never leave a
    truncated one behind: the partial name hides it until the rename.
    """
    partial = target.with_suffix(target.suffix + ".part")
    try:
        with wave.open(str(partial), "wb") as handle:
            handle.setnchannels(channels)
            handle.setsampwidth(sample_width)
            handle.setframerate(rate)
            handle.writeframes(pcm)
        os.replace(partial, target)
    except BaseException:
        partial.unlink(missing_ok=True)
        raise


def _pocket_multipart(text: str, boundary: str) -> bytes:
    """Encode the `text` and `temperature` fields the way the web page does.

    The conditioning voice is started as --default-voice, so the request never
    uploads 12 MB of reference audio per sentence; only the text changes.
    `temperature` is carried along even though 3.3.0 ignores it (see
    POCKET_TEMPERATURE): the server tolerates unknown fields, and the value is
    the one that produced every accepted take in this book.
    """
    fields = (("text", text), ("temperature", f"{POCKET_TEMPERATURE:g}"))
    body = b""
    for name, value in fields:
        body += (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{name}"\r\n'
            "Content-Type: text/plain; charset=utf-8\r\n\r\n"
        ).encode("ascii")
        body += value.encode("utf-8") + b"\r\n"
    return body + f"--{boundary}--\r\n".encode("ascii")


class _PocketWorker:
    """One long-lived `pocket-tts serve` process and the port it answered on.

    The binary loads the model and encodes the conditioning voice once at
    startup, which a warm cache keeps under a second but a cold first run turns
    into a weight download. Paying that per sentence would erase the engine's
    ~9x real-time advantage, so a worker lives for the whole run and every
    sentence is one HTTP request to it.
    """

    def __init__(self, config: PocketConfig, log_dir: Path, index: int) -> None:
        self._config = config
        self._index = index
        self._log_path = log_dir / f"pocket_server_{index + 1}.log"
        self._process: subprocess.Popen | None = None
        self._log_handle = None
        self._url = ""
        self._port = 0

    def _free_port(self) -> int:
        # Bind to port 0 and hand the number to the server. Closing the socket
        # before the child binds leaves a tiny race, but the host is loopback
        # inside one machine and a collision surfaces immediately as an exited
        # server, which start() reports with the server's own log.
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.bind(("127.0.0.1", 0))
            return int(sock.getsockname()[1])

    def start(self) -> None:
        self._port = self._free_port()
        self._url = f"http://127.0.0.1:{self._port}"
        self._log_handle = self._log_path.open("ab", buffering=0)
        command = [
            self._config.binary,
            "serve",
            "--host", "127.0.0.1",
            "--port", str(self._port),
            "--language", self._config.language,
            "--default-voice", str(self._config.voice),
        ]
        started = time.perf_counter()
        try:
            self._process = subprocess.Popen(
                command,
                stdout=self._log_handle,
                stderr=subprocess.STDOUT,
                stdin=subprocess.DEVNULL,
            )
            self._wait_ready(started)
        except BaseException:
            self.stop()
            raise
        _log(
            f"==> pocket server {self._index + 1} ready in "
            f"{time.perf_counter() - started:.1f} s on port {self._port}"
        )

    def _wait_ready(self, started: float) -> None:
        deadline = started + POCKET_SERVER_START_TIMEOUT
        while time.perf_counter() < deadline:
            assert self._process is not None
            if self._process.poll() is not None:
                raise _PocketBackendError(
                    f"pocket server {self._index + 1} exited with code "
                    f"{self._process.returncode} during startup:\n{self._tail()}"
                )
            try:
                with urllib.request.urlopen(f"{self._url}/", timeout=2):
                    return
            except (urllib.error.URLError, OSError):
                time.sleep(0.25)
        raise _PocketBackendError(
            f"pocket server {self._index + 1} did not answer within "
            f"{POCKET_SERVER_START_TIMEOUT:.0f} s:\n{self._tail()}"
        )

    def _tail(self, limit: int = 1200) -> str:
        try:
            text = self._log_path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            return "(no server log)"
        return text[-limit:].strip() or "(server log is empty)"

    def render(self, text: str) -> bytes:
        """POST one sentence and return the raw WAV body.

        Every transport failure becomes _PocketBackendError so the caller can
        decide between restarting and aborting.
        """
        boundary = f"----pocket{uuid.uuid4().hex}"
        request = urllib.request.Request(
            f"{self._url}/tts",
            data=_pocket_multipart(text, boundary),
            headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(
                request, timeout=POCKET_REQUEST_TIMEOUT
            ) as response:
                return response.read()
        except (urllib.error.URLError, OSError, http.client.HTTPException) as exc:
            # IncompleteRead means the process died mid-response; that is the
            # same class of failure as a refused connection and is retried on a
            # fresh server.
            raise _PocketBackendError(
                f"pocket server {self._index + 1} did not answer: {exc}"
            ) from exc

    def restart(self) -> None:
        _log(f"==> restarting pocket server {self._index + 1}")
        self.stop()
        self.start()

    def stop(self) -> None:
        process = self._process
        self._process = None
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
        if self._log_handle is not None:
            self._log_handle.close()
            self._log_handle = None


def pocket_expected_seconds(text: str) -> float:
    """How long a complete reading of `text` should take at the book's median.

    The floor keeps the ratio usable for a two-word line, where a single frame
    of trailing silence moves it by tens of percent.
    """
    return max(
        POCKET_MIN_EXPECTED_SECONDS,
        len(text.strip()) / POCKET_CHARS_PER_SECOND,
    )


def pocket_audio_seconds(
    pcm: bytes, channels: int, sample_width: int, rate: int
) -> float:
    """Seconds of audio in a PCM buffer, using the format the server declared."""
    if channels < 1 or sample_width < 1 or rate < 1:
        raise ValueError(
            f"invalid PCM format: {channels} ch, {sample_width} bytes, {rate} Hz"
        )
    return len(pcm) // (channels * sample_width) / rate


def _pocket_take(
    text: str,
    render: Callable[[str], bytes],
    index: int,
) -> tuple[bytes, int, int, int]:
    """Render one sentence, keeping the longest take until one looks complete.

    Pocket's sampler can end a sentence early and drop words (the measurement
    behind POCKET_CHARS_PER_SECOND), and every request is an independent draw,
    so the only defence a client has is to ask again and keep the longest
    result. Duration is compared against the text at the book's median rate;
    the punctuation-only units never get here, so a zero-frame response is a
    real failure rather than a separator.
    """
    expected = pocket_expected_seconds(text)
    characters = len(text.strip())
    best: tuple[bytes, int, int, int] | None = None
    best_seconds = 0.0
    for attempt in range(1, POCKET_MAX_ATTEMPTS + 1):
        pcm, channels, sample_width, rate = _pocket_pcm(render(text))
        if not pcm:
            raise RuntimeError("model returned no audio")
        seconds = pocket_audio_seconds(pcm, channels, sample_width, rate)
        if best is None or seconds > best_seconds:
            best = (pcm, channels, sample_width, rate)
            best_seconds = seconds
        if best_seconds / expected >= POCKET_RETRY_RATIO:
            return best
        if attempt < POCKET_MAX_ATTEMPTS:
            _log(
                f"warning: pocket unit {index}: take {attempt} is "
                f"{seconds:.2f} s for {characters} chars "
                f"({seconds / expected:.2f} of {expected:.2f} s expected, "
                f"{characters / seconds:.1f} chars/s); retrying"
            )
    assert best is not None, "the take loop always runs at least once"
    _log(
        f"warning: pocket unit {index}: longest of {POCKET_MAX_ATTEMPTS} takes "
        f"is {best_seconds:.2f} s for {characters} chars "
        f"({best_seconds / expected:.2f} of {expected:.2f} s expected, "
        f"{characters / best_seconds:.1f} chars/s); keeping it"
    )
    return best


def _pocket_unit(
    text: str,
    wav_path: str,
    render: Callable[[str], bytes],
    index: int,
) -> None:
    """One sentence: one HTTP round trip, one WAV, the usual .part rename.

    `render` is a callable rather than a worker so the write discipline and the
    failure policy are testable without a server. A punctuation-only unit never
    reaches the backend: it gets the legal zero-frame WAV the timeline already
    models, exactly as Piper and Edge do.
    """
    target = Path(wav_path)
    if not _SPEAKABLE.search(text):
        _write_pcm_wav(target, b"", 1, 2, POCKET_SAMPLE_RATE)
        return

    try:
        pcm, channels, sample_width, rate = _pocket_take(text, render, index)
        _write_pcm_wav(target, pcm, channels, sample_width, rate)
    except _PocketBackendError:
        raise
    except BaseException as exc:
        raise RuntimeError(
            f"pocket synthesis failed for unit {index} {text[:70]!r}: {exc}"
        ) from exc


def _pocket_unit_with_restart(
    worker: _PocketWorker, text: str, wav_path: str, index: int
) -> None:
    """Render one sentence, restarting a dead server instead of losing the book.

    A killed or crashed backend process is transient from the book's point of
    view: the sentence is retried once on a fresh server. A second failure
    means the engine is broken, and that must abort loudly rather than write a
    silent or missing unit.
    """
    try:
        _pocket_unit(text, wav_path, worker.render, index)
    except _PocketBackendError as exc:
        _log(
            f"warning: pocket backend failed on unit {index} ({exc}); "
            "restarting the server and retrying the sentence"
        )
        try:
            worker.restart()
        except _PocketBackendError as restart_exc:
            raise RuntimeError(
                f"pocket backend could not restart after unit {index} "
                f"{text[:70]!r}: {restart_exc}"
            ) from restart_exc
        try:
            _pocket_unit(text, wav_path, worker.render, index)
        except _PocketBackendError as second:
            raise RuntimeError(
                f"pocket backend failed twice on unit {index} {text[:70]!r}: "
                f"{second}"
            ) from second


class _PocketPool:
    """N server processes, each rendering every Nth sentence.

    Measured on the target machine, one server serialises concurrent requests:
    four parallel POSTs took as long as four sequential ones while the process
    still used ~2 cores. So the only way --pocket-jobs speeds anything up is
    more processes, and the split is round-robin so every worker gets a mix of
    short and long sentences instead of one contiguous chapter.
    """

    def __init__(
        self,
        config: PocketConfig,
        log_dir: Path,
        worker_factory: Callable[[PocketConfig, Path, int], object] = _PocketWorker,
    ) -> None:
        self._config = config
        self._log_dir = log_dir
        self._factory = worker_factory
        self._workers: list = []
        self._abort = threading.Event()
        self._lock = threading.Lock()
        self._error: BaseException | None = None
        self._done = 0

    def start(self) -> None:
        if self._config.workers < 1:
            raise ValueError(
                f"pocket needs at least 1 server, got {self._config.workers}"
            )
        self._log_dir.mkdir(parents=True, exist_ok=True)
        self._workers = [
            self._factory(self._config, self._log_dir, index)
            for index in range(self._config.workers)
        ]
        try:
            for worker in self._workers:
                worker.start()
        except BaseException:
            self.stop()
            raise

    def map(self, jobs: list[tuple[str, str, int]]) -> None:
        total = len(jobs)
        if not total:
            return
        count = len(self._workers)
        threads = [
            threading.Thread(
                target=self._run,
                args=(self._workers[index], jobs[index::count], total),
                name=f"pocket-{index + 1}",
                daemon=True,
            )
            for index in range(count)
        ]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        if self._error is not None:
            raise self._error

    def _run(self, worker, jobs: list[tuple[str, str, int]], total: int) -> None:
        for text, path, index in jobs:
            if self._abort.is_set():
                return
            try:
                _pocket_unit_with_restart(worker, text, path, index)
            except BaseException as exc:
                with self._lock:
                    if self._error is None:
                        self._error = exc
                self._abort.set()
                return
            with self._lock:
                self._done += 1
                done = self._done
            if done % 25 == 0 or done == total:
                _log(f"    {done}/{total}")

    def stop(self) -> None:
        workers, self._workers = self._workers, []
        for worker in workers:
            worker.stop()


def _pocket_synthesize_all(
    jobs: list[tuple[str, str, int]],
    config: PocketConfig,
    log_dir: Path,
) -> None:
    total = len(jobs)
    if not total:
        return
    started = time.perf_counter()
    pool = _PocketPool(config, log_dir)
    try:
        pool.start()
        pool.map(jobs)
    finally:
        pool.stop()
    elapsed = time.perf_counter() - started
    _log(
        f"==> pocket synthesized {total} sentences in {elapsed:.1f} s with "
        f"{config.workers} server(s) ({elapsed / total:.2f} s/sentence, "
        f"{60.0 * total / elapsed:.1f} sentences/minute)"
    )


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
                # asyncio.wait_for, not edge-tts's receive_timeout: the latter
                # is aiohttp's sock_read and only bounds a read that is already
                # in progress. A request that stalls in DNS, TLS, a write or
                # the websocket close has no deadline there and can sit at
                # 0.00% CPU forever. Bounding the whole sentence turns that
                # silence into a TimeoutError, which the except below retries.
                try:
                    await asyncio.wait_for(
                        edge_tts.Communicate(text, voice).save(str(mp3)),
                        timeout=EDGE_SENTENCE_TIMEOUT,
                    )
                except asyncio.TimeoutError as exc:
                    raise TimeoutError(
                        f"edge request timed out after "
                        f"{EDGE_SENTENCE_TIMEOUT:g} s"
                    ) from exc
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
    pocket: PocketConfig | None = None,
    work: Path | None = None,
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

    if engine == "pocket" and pocket is not None:
        # Report the server count, not the generic --jobs, which is pinned to 1.
        _log(
            f"==> synthesizing {len(pending)} sentences with "
            f"{pocket.workers} pocket server(s)"
        )
    else:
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
    elif engine == "pocket":
        assert pocket is not None
        assert work is not None
        _pocket_synthesize_all(pending, pocket, work / "pocket")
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
    pocket_voice_sha: str | None = None,
    pocket_language: str | None = None,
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
        "pocket_voice_sha256": pocket_voice_sha,
        "pocket_language": pocket_language,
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


def _set_units_pruned(work: Path, *, pruned: bool) -> None:
    """Record the prune state of a finished render in work/source.json.

    --resume reads it: a pruned directory has no sentence WAVs, so a resume
    would re-synthesize the entire book and look like a hang instead of an
    error. A render with --keep-units writes `false`, because that directory
    can still be resumed.
    """
    path = work / "source.json"
    try:
        manifest = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        manifest = {}
    manifest["units_pruned"] = pruned
    path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")


def _prune_work(work: Path, *, keep_units: bool) -> None:
    """Delete the derived audio a finished render no longer needs.

    Measured on a real render of an 18-hour book: work/units 3.0 GB,
    work/chapters 3.0 GB, audio.m4b 267 MB. The chapter WAVs exist only as
    ffmpeg's concat input and are rebuilt from the unit WAVs, so they always go.
    The unit WAVs are the synthesis output, one file per sentence; the alignment
    plus the EPUB is enough to re-synthesize any single one later, so they go
    too unless --keep-units asks to inspect them.

    Called only after audio.m4b, alignment.json and the QA gate exist: a failed
    or interrupted render keeps everything it produced.
    """
    doomed = sorted((work / "chapters").glob("*.wav"))
    unit_wavs: list[Path] = []
    if not keep_units:
        unit_wavs = sorted((work / "units").glob("chapter_*/unit_*.wav"))
    freed = 0
    for path in doomed + unit_wavs:
        try:
            freed += path.stat().st_size
            path.unlink()
        except FileNotFoundError:
            continue
    _set_units_pruned(work, pruned=not keep_units)
    kept = (
        "unit WAVs kept (--keep-units)"
        if keep_units
        else "audio.m4b, alignment.json and source.json stay"
    )
    _log(
        f"==> pruned {len(doomed)} chapter WAV(s) and {len(unit_wavs)} unit "
        f"WAV(s), freeing {freed / 1024**3:.2f} GiB; {kept}"
    )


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
    reference_pocket = reference.get("pocket_voice_sha256")
    reference_pocket_language = reference.get("pocket_language")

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
        if data.get("pocket_voice_sha256") != reference_pocket:
            _fail(
                f"{directory}: pocket voice hash "
                f"{str(data.get('pocket_voice_sha256'))[:12]} differs from "
                f"{reference_dir}'s {str(reference_pocket)[:12]}"
            )
        if data.get("pocket_language") != reference_pocket_language:
            _fail(
                f"{directory}: pocket language "
                f"{data.get('pocket_language')!r} differs from "
                f"{reference_dir}'s {reference_pocket_language!r}"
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
        args.resume,
        qwen_ref_sha,
        normalizer_version,
        sampler,
        pocket_voice_sha=reference_pocket,
        pocket_language=reference_pocket_language,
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
    _prune_work(work, keep_units=args.keep_units)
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
            "clones --qwen-ref and needs a GPU; pocket clones --pocket-voice on "
            "the CPU through the pocket-tts server)"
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
        "--pocket-bin",
        default=None,
        metavar="PATH",
        help=(
            "pocket-tts binary used with --engine pocket "
            f"(default {POCKET_DEFAULT_BIN} from PATH)"
        ),
    )
    parser.add_argument(
        "--pocket-voice",
        default=None,
        metavar="PATH",
        help=(
            "Pocket conditioning file to clone: an exported .safetensors or a "
            "WAV; required by --engine pocket"
        ),
    )
    parser.add_argument(
        "--pocket-language",
        type=parse_pocket_language,
        default=None,
        metavar="NAME",
        help=(
            "Pocket model language ('spanish', 'es', ...); default comes from "
            "the EPUB language"
        ),
    )
    parser.add_argument(
        "--pocket-jobs",
        type=int,
        default=None,
        metavar="N",
        help=(
            "Pocket server processes (default 1). One process serialises "
            "requests and uses ~2 cores, so N is the throughput knob"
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
        "--keep-units",
        action="store_true",
        help=(
            "keep work/units/**/unit_*.wav after a successful render; they are "
            "the synthesis output (3.0 GB for an 18 h book) and the alignment "
            "plus the EPUB is enough to re-synthesize one"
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
    pocket_voice_sha: str | None = None,
    pocket_language: str | None = None,
) -> None:
    """Refuse to resume a work directory that belongs to another book or voice.

    For Qwen the voice is the reference clip, and two clips can share a file
    stem; the reference hash is part of the identity so a swapped reference is
    caught instead of splicing two speakers into one book.

    Pocket works the same way, with two axes: the conditioning file's hash and
    the language model it was read with. Two .safetensors files can share a
    stem, and the same voice spoken through the English model is not the same
    narrator as through the Spanish one, so both are recorded and compared.

    The normaliser version is part of the identity too: WAVs spoken from raw
    text and WAVs spoken from normalised text are different performances, and
    --resume trusts every existing file. Mixing them would be inaudible in the
    manifest and audible in the book.

    The sampler temperatures are the third such axis. Two temperatures produce
    different voices from the same reference, and only some sentences would be
    re-rendered, so the change would surface mid-chapter as a different
    narrator. A manifest without them predates the flags and is therefore the
    old 0.9 / 0.9 pair, which the current default must reject too.

    A finished render also deletes its sentence WAVs (`units_pruned`), and that
    is fatal to --resume: the resume unit is gone, so the run would look like a
    hang while it re-synthesized the whole book. It fails here instead, before
    any work starts.
    """
    sampler = sampler if sampler is not None else QwenSampler()
    manifest_path = work / "source.json"
    recorded: dict = {}
    if manifest_path.is_file():
        try:
            recorded = json.loads(manifest_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            recorded = {}
        if resume and recorded.get("units_pruned"):
            _fail(
                f"{work}: units were pruned; drop --resume to re-render from "
                "scratch. The sentence WAVs are the resume unit and this "
                "render deleted them (pass --keep-units to keep them), so "
                "--resume would silently re-synthesize the entire book."
            )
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
        stale_pocket = engine == "pocket" and (
            recorded.get("pocket_voice_sha256") != pocket_voice_sha
            or recorded.get("pocket_language") != pocket_language
        )
        same = (
            recorded.get("source_sha256") == source_sha
            and recorded.get("voice") == voice
            and recorded.get("engine", "piper") == engine
            and recorded.get("qwen_ref_sha256") == qwen_ref_sha
            and not stale_normalizer
            and not stale_sampler
            and not stale_pocket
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
            if stale_pocket:
                _fail(
                    f"{work} was rendered with pocket voice "
                    f"{str(recorded.get('pocket_voice_sha256'))[:12]} in "
                    f"{recorded.get('pocket_language')!r}, this run uses "
                    f"{str(pocket_voice_sha)[:12]} in {pocket_language!r}. "
                    "--resume would splice two voices into one book. Use a "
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
    if pocket_voice_sha is not None:
        manifest["pocket_voice_sha256"] = pocket_voice_sha
    if pocket_language is not None:
        manifest["pocket_language"] = pocket_language
    if recorded.get("units_pruned"):
        # Re-rendering a pruned directory without --resume starts here, and the
        # units do not exist yet. Keep the flag until this run either succeeds
        # (then it is rewritten with the truth) or fails (then --resume must
        # still refuse instead of pretending the missing units are cached).
        manifest["units_pruned"] = True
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
    check_engine_args(
        args.engine,
        args.voice,
        args.qwen_ref,
        args.jobs,
        pocket_voice=args.pocket_voice,
        pocket_bin=args.pocket_bin,
        pocket_language=args.pocket_language,
        pocket_jobs=args.pocket_jobs,
    )

    qwen_ref: Path | None = None
    if args.engine == "qwen":
        qwen_ref = Path(args.qwen_ref)
        if not qwen_ref.is_file():
            _fail(f"reference WAV not found: {qwen_ref}")

    pocket_voice: Path | None = None
    if args.engine == "pocket":
        pocket_voice = Path(args.pocket_voice)
        if not pocket_voice.is_file():
            _fail(f"Pocket voice not found: {pocket_voice}")
        binary = args.pocket_bin or POCKET_DEFAULT_BIN
        if shutil.which(binary) is None and not Path(binary).is_file():
            _fail(
                f"pocket-tts binary not found: {binary!r}. Pass --pocket-bin "
                "with the path to the release binary, or put it on PATH."
            )

    try:
        book = epub_text.read_epub(str(epub_path))
    except epub_text.EpubError as exc:
        _fail(str(exc))

    sampler = QwenSampler(
        temperature=args.qwen_temperature,
        subtalker_temperature=args.qwen_subtalker_temperature,
    )
    qwen_lang = ""
    pocket: PocketConfig | None = None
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
    elif args.engine == "pocket":
        assert pocket_voice is not None
        voice = pocket_voice_name(pocket_voice)
        voice_warning = None
        # The explicit flag has already been normalised by argparse; otherwise
        # the EPUB's dc:language picks the model, exactly like the other engines.
        pocket_lang = args.pocket_language or pocket_language(book["language"])
        pocket = PocketConfig(
            binary=args.pocket_bin or POCKET_DEFAULT_BIN,
            voice=pocket_voice,
            language=pocket_lang,
            workers=args.pocket_jobs or POCKET_DEFAULT_JOBS,
        )
        _log(
            f"==> cloning {voice!r} from {pocket_voice}; narrating as "
            f"{pocket.language} with {pocket.workers} server(s)"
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
    pocket_voice_sha = _sha256(pocket_voice) if pocket_voice is not None else None
    _check_source(
        work, source_sha, voice, args.engine, args.resume, qwen_ref_sha,
        normalize.VERSION, sampler,
        pocket_voice_sha=pocket_voice_sha,
        pocket_language=pocket.language if pocket is not None else None,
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
        pocket=pocket,
        work=work,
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
            pocket_voice_sha=pocket_voice_sha,
            pocket_language=pocket.language if pocket is not None else None,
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
    # Only a finished render prunes, and never in slice mode: a slice's units
    # are the input to --merge, so the early return above keeps them.
    _prune_work(work, keep_units=args.keep_units)
    return 0


if __name__ == "__main__":
    sys.exit(main())
