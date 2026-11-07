# Feature: report this sentence

## Objective

Let the listener mark a sentence that sounds wrong, so a bad unit can be
re-rendered individually instead of forcing a 19-hour redo.

## Why

The current feedback loop is "the voice drifts sometimes". That is not
actionable. A unit index is.

This closes the loop opened by the QA gate: the gate finds defects without a
human, this finds defects only a human notices.

## Design

- A "Report" action in read-along (long-press on the sentence, or a row in the
  existing transport menu) writes the unit index, timestamp, and the alignment
  sentence text to a local JSON file.
- Exports by sharing the file, and optionally POSTs it to CWA beside the
  audiobook so the render host can pull it.
- Deduplicated by unit index; repeated reports bump a count instead of appending
  duplicates.

## Constraints

- The report must not interrupt playback.
- Works offline; the upload is best-effort and never blocks the UI.
- The local file lives with the audiobook, so deleting the audiobook deletes the
  reports too — no orphan state.

## Acceptance

- Emulator: report three sentences, reopen the book, confirm the file persists
  and deduplicates.
- The reported indices map to real units in a real alignment.

## Checks

`tools/build.sh`, emulator.

## Forecast

~200 authored lines, app-side only.
