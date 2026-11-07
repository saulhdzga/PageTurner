# Feature: render orchestration

## Objective

One command from EPUB to published, validated audiobook, using parallel
containers.

## Why

The manual sequence has been repeated three times: split ranges, launch
containers, wait, merge, validate, publish, add to Calibre, push to the phone.
Each step is a place to forget something, and we already shipped a mismatched
pair once.

## Blocked by

`feat/audiobook-chapters` must be verified with a real whole-book Piper run and
merged. Do not build this on an unverified slicing implementation.

## Design

- `render.py --epub book.epub --slices 3 --engine qwen --parallel` splits chapter
  ranges, runs N containers with disjoint `--out`, waits, merges, runs the QA
  gate, and publishes only if the gate is clean.
- Workers are ordinary `docker run` invocations with a per-slice log; a failed
  slice is retried alone, not the whole book.
- `--resume` continues a partial book by finding slices already complete.
- Reports wall time per slice so the parallel speed-up is measured, not claimed.

## Constraints

- Never write two workers into the same output directory.
- One GPU, N processes: default N=2, measured before raising it.
- Publishing is the last step and is atomic per the manifest feature.

## Acceptance

- Freedom, end to end, with real measured speed-up versus the 11.7
  sentences/min baseline.
- A killed worker resumes without re-rendering completed sentences.

## Checks

`./run.sh test`, one full Freedom render, comparison numbers.

## Forecast

~250 authored lines plus tests.
