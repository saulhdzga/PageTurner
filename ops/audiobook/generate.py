#!/usr/bin/env python3
"""Build a chaptered M4B audiobook from an EPUB with a Piper voice.

Pipeline: extract -> segment -> synthesize one WAV per sentence -> concatenate
per chapter -> mux to M4B with chapter markers -> write alignment.json.

Everything heavy runs one-shot per sentence but loads the voice once per
process: the Piper CLI reloads its ONNX model on every call, which is unusable
for a book with thousands of sentences.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import multiprocessing
import os
import random
import re
import shutil
import subprocess
import sys
import wave
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path
from typing import NoReturn

import epub_text
import segment
import timeline

AUDIO_FILE = "audio.m4b"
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

VOICE_TABLES = {"piper": LANGUAGE_VOICES, "edge": EDGE_LANGUAGE_VOICES}

# Edge always answers with 24 kHz mono MP3. Decoding straight to that rate keeps
# the WAV headers, the per-chapter splice and the timeline in agreement without a
# resampling step whose rounding would show up in the alignment.
EDGE_SAMPLE_RATE = 24000
# A long book is thousands of requests against a throttled endpoint: a short
# retry budget dies near the end, which is exactly what happened at 96%
# of a real book. Back off far enough to ride out a throttling window.
EDGE_RETRIES = 6
EDGE_BACKOFF_MAX = 20.0

# Anything with a letter or a digit is worth speaking; punctuation alone is not.
_SPEAKABLE = re.compile(r"[^\W_]", re.UNICODE)

# AAC needs a fixed frame size, so the encoder pads the last frame and the
# muxer may keep the priming samples. The decoded file can therefore be a few
# dozen milliseconds longer than the sum of the inputs; we do not compensate,
# because the alignment is derived from the source PCM, not from the muxer.
FFMPEG_AUDIO_ARGS = ["-c:a", "aac", "-b:a", "32k", "-ac", "1"]

_VOICE = None
_VOICE_PATH: str | None = None


def _fail(message: str) -> NoReturn:
    raise SystemExit(f"error: {message}")


def _voice_language(name: str) -> str:
    """Primary language subtag: es_MX-x and es-MX-x both give 'es'."""
    return re.split(r"[-_]", name, maxsplit=1)[0].lower()


def resolve_voice(
    requested: str | None, language: str, engine: str = "piper"
) -> tuple[str, str | None]:
    """Pick the voice for a book, returning (voice, warning or None).

    An explicit --voice always wins: only the caller knows if a book is meant to
    be read in a language its metadata does not declare. The engine is part of
    the choice, though: Piper names use '_' and Edge names use '-', and handing
    one engine the other's name fails deep inside the synth step with a useless
    message, so it is rejected here.
    """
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
        help="synthesis engine (default piper; edge needs network access)",
    )
    parser.add_argument(
        "--resume",
        action="store_true",
        help="reuse WAVs already in --out from an interrupted run",
    )
    parser.add_argument(
        "--data-dir",
        default=DEFAULT_DATA_DIR,
        help=f"directory holding <voice>.onnx (default {DEFAULT_DATA_DIR})",
    )
    return parser.parse_args(argv)


def _check_source(
    work: Path, source_sha: str, voice: str, engine: str, resume: bool
) -> None:
    """Refuse to resume a work directory that belongs to another book or voice."""
    manifest_path = work / "source.json"
    if manifest_path.is_file():
        try:
            recorded = json.loads(manifest_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            recorded = {}
        same = (
            recorded.get("source_sha256") == source_sha
            and recorded.get("voice") == voice
            and recorded.get("engine", "piper") == engine
        )
        if not same and resume:
            _fail(
                f"{work} was built from a different source or voice "
                f"(recorded {recorded.get('source_sha256', '?')[:12]} / "
                f"{recorded.get('voice', '?')}/{recorded.get('engine', 'piper')}). "
                "Use a fresh --out directory "
                "or drop --resume."
            )
    work.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text(
        json.dumps({"source_sha256": source_sha, "voice": voice, "engine": engine}, indent=2)
        + "\n",
        encoding="utf-8",
    )


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)

    epub_path = Path(args.epub)
    if not epub_path.is_file():
        _fail(f"EPUB not found: {epub_path}")
    if args.jobs < 1:
        _fail(f"--jobs must be at least 1, got {args.jobs}")

    try:
        book = epub_text.read_epub(str(epub_path))
    except epub_text.EpubError as exc:
        _fail(str(exc))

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

    out_dir = Path(args.out)
    work = out_dir / "work"
    work.mkdir(parents=True, exist_ok=True)

    source_sha = _sha256(epub_path)
    _check_source(work, source_sha, voice, args.engine, args.resume)

    chapters = book["chapters"]
    units: list[dict] = []
    for chapter in chapters:
        for unit in segment.split_chapter(chapter["paragraphs"]):
            unit["chapter"] = chapter["index"]
            unit["index"] = len(units)
            units.append(unit)
    if not units:
        _fail(f"{epub_path}: no sentences extracted; nothing to synthesize")

    _log(
        f"==> {book['title']!r}: {len(chapters)} chapters, {len(units)} sentences, "
        f"voice {voice} ({args.engine})"
    )

    # Per-chapter plan: the chapter WAV plus the sentence WAVs it is built from.
    plan: list[dict] = []
    for chapter in chapters:
        index = chapter["index"]
        chapter_dir = work / "units" / f"chapter_{index:04d}"
        chapter_dir.mkdir(parents=True, exist_ok=True)
        chapter_units = [unit for unit in units if unit["chapter"] == index]
        unit_paths = [chapter_dir / f"unit_{unit['index']:05d}.wav" for unit in chapter_units]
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

    # --resume: a chapter with its WAV and all sentence WAVs present is done.
    # The sentence WAVs are the source of the timings, so both are required;
    # reusing a chapter WAV alone would leave nothing to count frames from.
    pending: list[tuple[str, str]] = []
    for item in plan:
        complete = item["wav"].is_file() and all(p.is_file() for p in item["unit_paths"])
        if args.resume and complete:
            _log(f"[skip] chapter {item['index']}: {item['title']} (cached)")
            continue
        for unit, unit_path in zip(item["units"], item["unit_paths"]):
            if args.resume and unit_path.is_file():
                continue
            pending.append((unit["text"], str(unit_path)))

    if pending:
        _log(f"==> synthesizing {len(pending)} sentences with {args.jobs} job(s)")
        if args.engine == "edge":
            _edge_synthesize_all(pending, voice, args.jobs)
            pending_jobs = []
        else:
            pending_jobs = [(text, path, str(model_path)) for text, path in pending]
        if args.engine == "piper" and args.jobs > 1 and len(pending_jobs) > 1:
            # spawn, not fork: forking a process that already imported
            # onnxruntime duplicates its thread pool state and hangs or crashes.
            context = multiprocessing.get_context("spawn")
            with ProcessPoolExecutor(max_workers=args.jobs, mp_context=context) as pool:
                for done, _ in enumerate(pool.map(_synthesize, pending_jobs, chunksize=4), 1):
                    if done % 25 == 0 or done == len(pending_jobs):
                        _log(f"    {done}/{len(pending_jobs)}")
        elif pending_jobs:
            for done, job in enumerate(pending_jobs, 1):
                _synthesize(job)
                if done % 25 == 0 or done == len(pending_jobs):
                    _log(f"    {done}/{len(pending_jobs)}")

    for item in plan:
        missing = [p for p in item["unit_paths"] if not p.is_file()]
        if missing:
            _fail(f"chapter {item['index']}: {len(missing)} sentence WAV missing after synthesis")
        if not item["wav"].is_file():
            _concat_wavs(item["unit_paths"], item["wav"])

    frame_counts: list[int] = []
    sample_rate: int | None = None
    for item in plan:
        for unit_path in item["unit_paths"]:
            count, rate = _frames(unit_path)
            if sample_rate is None:
                sample_rate = rate
            elif rate != sample_rate:
                _fail(
                    f"{unit_path}: sample rate {rate} Hz differs from {sample_rate} Hz; "
                    "the voice changed mid-run"
                )
            frame_counts.append(count)
    assert sample_rate is not None

    # A zero-frame WAV carries no audio. Keeping it would give two units the
    # same start time, which breaks the strictly increasing alignment contract.
    aligned_units: list[dict] = []
    dropped = 0
    for unit, count in zip(units, frame_counts):
        if count > 0:
            aligned_units.append(unit)
        else:
            dropped += 1
    if dropped:
        _log(f"warning: dropped {dropped} sentence(s) that synthesized to zero frames")
    if not aligned_units:
        _fail("every sentence synthesized to zero frames; check the voice and data-dir")

    aligned_frames = [count for count in frame_counts if count > 0]
    times = timeline.unit_times(aligned_frames, sample_rate)
    chapter_of = [unit["chapter"] for unit in aligned_units]
    bounds = {chapter: (start, end) for chapter, start, end in timeline.chapter_bounds(times, chapter_of)}

    # Chapters with no synthesizable text still get an entry, collapsed onto the
    # end of whatever came before, so chapter indices stay contiguous.
    chapter_entries: list[dict] = []
    previous_end = 0.0
    for chapter in chapters:
        start, end = bounds.get(chapter["index"], (previous_end, previous_end))
        chapter_entries.append(
            {"index": chapter["index"], "title": chapter["title"], "start": start, "end": end}
        )
        previous_end = end

    duration = timeline.total_duration(times)
    audio_path = out_dir / AUDIO_FILE
    _write_m4b(
        chapter_wavs=[item["wav"] for item in plan],
        chapter_times=[(entry["title"], entry["start"], entry["end"]) for entry in chapter_entries],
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
        "voice": {"name": voice, "engine": args.engine, "sample_rate": sample_rate},
        "audio": {"file": AUDIO_FILE, "duration": duration},
        "chapters": chapter_entries,
        "units": [
            {
                "index": position,
                "chapter": unit["chapter"],
                "paragraph": unit["paragraph"],
                "sentence": unit["sentence"],
                "text": unit["text"],
                "start": start,
                "end": end,
            }
            for position, (unit, (start, end)) in enumerate(zip(aligned_units, times))
        ],
    }
    (out_dir / "alignment.json").write_text(
        json.dumps(alignment, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )

    _log(
        f"==> wrote {audio_path} ({duration:.3f} s of source audio, "
        f"{len(alignment['units'])} aligned sentences)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
