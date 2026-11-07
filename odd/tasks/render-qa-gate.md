# Feature: render QA gate

## Objective

After a render, produce a machine-readable report that ranks sentences by how
likely they are to be wrong, so a 19-hour book can be judged in a minute
instead of by listening to it.

## Why

The Daemon render had no way to tell us anything until the owner heard "more
than two voices" by ear. A render that takes 19 hours must not depend on human
sampling to find its own defects.

This also gives features 1 and 5 something to measure against: without a
baseline report, "the normalisation helped" is an opinion.

## Signals

Per unit, all derivable from the existing WAVs and `alignment.json`:

- duration per character, z-scored against the book median (long tail = runaway
  or hallucination, short tail = truncated sentence);
- leading and trailing silence ratio;
- peak and RMS; clipping and near-silent units;
- token-cap hits (a unit at `max_new_tokens` is suspect by construction);
- for repeated identical text, duration divergence.

## Output

`qa.json` beside `alignment.json`:

```json
{"schema": 1, "units": 13571, "flagged": [{"index": 4821, "reason": "duration_z",
  "score": 4.7, "duration": 41.2, "chars": 58}], "summary": {...}}
```

A `--qa` flag enables it; `--qa-strict` exits non-zero above a threshold so a
batch render can refuse to publish.

## Acceptance

- Runs against the **existing** Daemon render (`out/daemon-qwen`) as a real
  dataset, not a fixture.
- Report is stable across runs (no randomness).
- Runtime under a minute for 13.5k units.
- Thresholds documented with the reasoning, not tuned silently.

## Checks

`./run.sh test` plus one run over the existing 13.5k-unit render; report the
flagged count and the top ten with their reasons.

## Forecast

~300 authored lines plus tests. New module, one call site in `generate.py`.
