# Feature: render orchestration

## Objective

One command from EPUB to published, validated audiobook, using parallel
containers.

## Why

The manual sequence has been repeated three times: split ranges, launch
containers, wait, merge, validate, publish, add to Calibre, push to the phone.
Each step is a place to forget something, and we already shipped a mismatched
pair once.

## Measured outcome: not worth building

Two independent runs on the target laptop (RTX 5060 Laptop, 16 cores, 8 GB):

| configuration | per-sentence (each) | aggregate |
|---|---:|---:|
| 1 process | 4.96 s | 4.96 s/sentence |
| 2 processes | 17.23 s | 8.6 s/sentence-equivalent |
| 2 processes, 4 threads each | 17.88 s | 8.9 s/sentence-equivalent |

Two processes make the book **1.7x slower**, not faster. Capping CPU threads per
process changed nothing, so the contention is not thread oversubscription: the
GPU serialises the decode, and each process's CUDA context adds overhead on top.
Two processes do fit in VRAM (5.8 of 8.1 GB), which rules out the usual
"8 GB can't hold two" explanation — the limit is throughput, not capacity.

Conclusion: do not build multi-container orchestration for this hardware. Keep
`--chapters` (it is already useful for resuming and re-rendering a range) and
render serially. Revisit only on a machine with a faster GPU or a model that
batches per sentence without losing per-sentence boundaries.

## Original scope (kept for the record, not to be built)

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
