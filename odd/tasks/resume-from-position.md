# Feature: resume from reading position

## Objective

Open the audiobook where you were reading, not at the start of the book.

## Why

The app already reads CWA progress entries (`ProgressEntry` in
`LibraryActivity`) and KOReader already syncs text quote plus percentage to CWA
— the log shows `Saved kosync progress: user=1, document=2, progress=41.27%`.
The two halves exist and are not connected.

Starting at a percentage is the cheap version; starting at the paragraph you
were reading is the useful one.

## Design

- Resolve the CWA/kosync position to an EPUB location, then to a unit index.
- When the alignment has no exact anchor, fall back to the nearest unit whose
  text matches, then to percentage-of-duration.
- Show the reason on the play button ("Continue from page 214") so the user
  knows why it starts mid-book, and offer "Start over".

## Constraints

- Must not start mid-sentence when a paragraph boundary exists.
- If progress is older than the audio render, still resume: progress is about
  the text, not the audio.
- No new dependency; reuse `PageMatcher` and the existing progress loader.

## Acceptance

- Emulator with `ops/app-dev/mock_library.py` returning progress entries at 0%,
  41%, and 99%; the app opens at a sensible unit each time.
- Phone: resume Daemon at the known 41% position and confirm the spoken text
  matches the Kindle page on screen.

## Checks

`tools/build.sh` plus emulator.

## Known gap (found during emulator testing)

`Start over` cues unit 0 but does not move the Kindle back to page 1. If
playback continues while the Kindle stays on a later page, automatic
re-anchoring can pull the audio forward again. Full start-over semantics —
either telling the plugin to return to the beginning, or suspending
re-anchoring until the page matches — is a follow-up, not part of this feature.

## Forecast

~200 authored lines, mostly `ReadAlongActivity` and a small `core` helper.
