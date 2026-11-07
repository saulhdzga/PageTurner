# Feature: pronunciation normalisation

## Objective

Normalise Spanish text before it reaches the synthesiser so numbers, dates,
currency, acronyms and abbreviations are read as words instead of as erratic
character sequences.

## Why

`generate.py` sends raw sentence text to the engine. Qwen is a general model,
not a rule-based reader, so `1984`, `EE. UU.`, `Sr.`, `$1.000`, `IV` and `ONU`
are read inconsistently — sometimes spelled out, sometimes digit by digit,
sometimes skipped. This is a quality problem that costs nothing in GPU time,
and it is testable without a model.

It is also the cheapest lever we have: the voice experiments tune sampling,
which costs hours per attempt; text normalisation costs milliseconds.

## Critical constraint

Normalisation applies **only to the text sent to the engine**. `alignment.json`
must keep the original sentence text, because the app matches Kindle page text
against it. Normalising the stored text would silently break read-along.

## Scope

- New `ops/audiobook/normalize.py`, pure functions, no dependencies.
- Applied at the synthesis call site in `generate.py`, after unit splitting.
- The segmenter must not split on abbreviations (`Sr.`, `Dr.`, `EE. UU.`,
  `p. ej.`) — fix there, not by post-merging.
- Spanish-first; leave a documented hook for other languages.

## Rules to cover

Cardinals, ordinals, years and centuries, decimals and thousands separators
(both `1.000,50` and `1,000.50` in quoted foreign text), currency, percentages,
times, dates, Roman numerals, common abbreviations, and acronyms that should be
spelled letter by letter versus read as a word.

## Acceptance

- Unit tests per rule, including false-positive guards (`Los Ángeles` news
  acronyms, `1.000` as a year versus a quantity).
- `alignment.json` text is byte-identical to today for the same EPUB.
- One chapter rendered before/after on the laptop, with the QA gate (feature 2)
  providing the comparison rather than a subjective listen.

## Checks

`cd ops/audiobook && ./run.sh test`; render one chapter with `--chapters` once
that branch is merged.

## Forecast

~250 authored lines plus tests. Single file plus two call sites.
