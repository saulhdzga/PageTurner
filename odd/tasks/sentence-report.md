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

## Report file

`files/audiobooks/<slug>/reports.json`, written beside `alignment.json` and
deleted with the audiobook folder. Atomic replace: the JSON is written to
`reports.json.part`, fsynced, then renamed over the old file, so a crash leaves
one complete version. Entries are keyed by `unit`; a repeat report bumps
`count` and `lastReported` instead of appending a copy. `sentence` is the
0-based ordinal inside the paragraph, derived from the alignment's
`chapter`/`paragraph` pair; the pair and the ordinal are `-1` when the
alignment carries no paragraph coordinates.

```json
{
  "schema": 1,
  "book": "Read-along drift test",
  "reports": [
    {
      "unit": 13,
      "chapter": 0,
      "paragraph": 4,
      "sentence": 1,
      "text": "Page 5 sentence 1 belongs to this page and to no other page in the demonstration book.",
      "count": 2,
      "firstReported": "2026-11-08T01:22:51Z",
      "lastReported": "2026-11-08T01:26:33Z"
    }
  ]
}
```

Timestamps are UTC, second precision, ISO-8601. The file is exported with the
system share sheet through the app's `FileProvider`
(`content://dev.pageturner.app.files/audiobooks/<slug>/reports.json`); there
is no upload, so export works offline.

## Known gaps (found during emulator testing)

- No automated check covers `SentenceReport`; the storage path is verified on
  the emulator only. The project has no JUnit, and the existing
  `tools/core-check` harness does not compile app code.
- Deleting an audiobook removes its reports because the delete already removes
  the whole folder (`deleteTree`); that path was not re-tested on the device.
- The share sheet was verified to list `reports.json` and offer Gmail/Drive;
  no receiving app was driven to confirm it reads the granted URI.

## Forecast

~200 authored lines, app-side only.
