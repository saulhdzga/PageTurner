# Feature: offline audiobook generator (EPUB -> audio + alignment)

## Objective

Turn any EPUB in the CWA library into a single audiobook file plus a
sentence-level alignment table, entirely on the lab, so a client can play the
audio and know exactly which sentence is being spoken.

## Problem

Listening while reading needs two things the current stack has neither of: an
audio timeline, and a mapping from that timeline back to text positions.
KOReader has no audio and no TTS at all on the Kindle build, and the Paperwhite
cannot synthesize anything on its own. WhisperSync solves this only for books
bought from Amazon; the whole Calibre/CWA library is invisible to it.

## Why

Synthesizing sentence by sentence means the timestamps are a **byproduct** of
generation, not something a forced aligner has to recover afterwards. That is
the expensive half of immersive reading, and here it is free and exact.

A pre-built file also gives instant playback, seeking, resume, speed control and
offline listening, and it is a useful artefact on its own.

## Scope

In scope:

- `ops/audiobook/` generator: EPUB -> sentence list -> per-sentence WAV ->
  concatenated `audio.m4b` (chapters as markers) -> `alignment.json`.
- Piper as the first engine, behind a small interface so Kokoro can be added.
- Pure units (`segment`, `timeline`, `epub_text`) carry tests.
- Docker image so the lab needs no host packages.
- Run instructions for the lab.

Out of scope (deliberately, later slices):

- Phone playback UI and the Kindle `goto` command that consumes the alignment.
- Kokoro engine and voice comparison.
- Writing into CWA/Calibre (needs a storage decision: CWA exposes an
  `audiobook` module but no `/audiobooks` mount is configured yet).
- XPointer computation; the alignment stores spine/paragraph/sentence indices
  plus the extracted text, which is enough to resolve positions later.

## Constraints

- **All processing runs on the lab.** Nothing heavy runs on the developer
  machine or the Kindle.
- Lab: 8 cores, 5 GB RAM, no GPU, 410 GB free, Docker available, PyPI and
  HuggingFace reachable from containers.
- Piper's CLI reloads the model per call; use the Python API and load once.
- Piper output is 22 050 Hz mono 16-bit; timestamps must be derived from sample
  counts, never from estimates.
- Sentence segmentation is the main quality risk: a bad split puts a seam in
  the middle of a sentence. Abbreviation handling is required.
- The generator must be resumable per chapter — a 10-hour book must not lose
  hours of work to one bad chapter.

## Tasks

- [x] T1 — `epub_text.py`: stdlib-only EPUB reader producing ordered chapters
      (spine order) and paragraphs, with TOC titles where available.
- [x] T2 — `segment.py`: abbreviation-aware sentence splitter; tests first.
- [x] T3 — `timeline.py`: sample counts -> `(start, end)` per unit and per
      chapter; tests first.
- [x] T4 — `generate.py`: load the Piper voice once, synthesize each sentence,
      write WAVs, concat per chapter, build `alignment.json`, resume by
      skipping chapters whose outputs already exist.
- [x] T5 — `Dockerfile` + `make`-style run script; the image carries piper-tts,
      ffmpeg and the voice.
- [x] T6 — `alignment.json` schema documented in `ops/audiobook/README.md`.
- [x] T7 — Run end-to-end on a real book from the CWA library on the lab;
      verify duration, sentence count and monotonic timestamps.
- [x] T8 — Choose the voice from the EPUB `dc:language` instead of a fixed
      default, with an explicit `--voice` overriding it and warning on a
      language mismatch. Found during T7: the test book is Spanish and was
      narrated by an English phonemizer.

## Acceptance criteria

- `docker build` and a one-command run on the lab, no host packages.
- One real book produces `audio.m4b` + `alignment.json`.
- `sum(end - start)` equals the real audio duration within 0.1 s.
- Every unit's `start` is strictly increasing and no unit exceeds the
  container duration.
- Extracted text preserves paragraph order and drops no prose.

## Checks

- `pytest` for the three pure modules.
- `ffprobe` on the produced file for the duration cross-check.
- Spot-read `alignment.json`: first/last sentence of a known chapter must match
  the source EPUB.

## Decisions

- **Piper over Kokoro first.** No GPU on the lab; Piper synthesizes several
  times faster than real time on CPU. Kokoro is a later quality upgrade behind
  the same interface.
- **Per-sentence synthesis, not per-paragraph.** It is what makes the timeline
  exact and gives natural sentence pauses.
- **Sample counts as the source of truth.** No duration estimates anywhere.

## Progress

- 2026-11-01: spike on the lab. `pip install piper-tts` + voice download +
  synthesis of 6.36 s of audio in 2.33 s wall including model load. 63 MB
  `en_US-lessac-medium` voice. Feasible.
- 2026-11-01: T1-T6 implemented under `ops/audiobook/`; 32 tests green in the
  image, run independently by the orchestrator.
- 2026-11-01: T7 on `Drive` (James S. A. Corey, 139 KB): 688 sentences,
  3390.4 s (56.5 min) of audio produced in 4m21s with `--jobs 4` (~13x
  real-time). All acceptance checks pass: `sum(end-start)` and ffprobe both
  3390.427 s, 8 chapter markers, starts strictly increasing.
- 2026-11-01: T7 exposed two gaps. The book is Spanish and was narrated in
  English (fixed by T8). `chapters[].index` counts readable spine items only,
  which a future client must reproduce to resolve positions (documented).
- 2026-11-01: T8 done; image carries `en_US-lessac-medium` and
  `es_ES-davefx-medium`; 38 tests green.
- TDD mode: not configured in this repo. Tests are written for the pure units
  and run explicitly; no RED/GREEN enforcement claimed.
