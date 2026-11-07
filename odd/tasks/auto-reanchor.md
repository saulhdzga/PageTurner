# Feature: automatic re-anchoring

## Objective

Keep audio and page in sync without the user pressing Skip or Re-sync.

## Why

`ReadAlongActivity` already recovers from a page it cannot match, but recovery
is a button. The sync is therefore only correct while nobody touches the device,
and a drift discovered ten pages late costs ten pages of manual repair.

The plugin already exposes the visible text (the `text` command). That is enough
to re-anchor continuously instead of guessing from page numbers alone.

## Design

- On a mismatch, or every N page placements, request the visible text.
- Search a window of the upcoming units (about ±10) for the best match using
  the existing `PageMatcher`.
- One threshold decides: seek forward, seek backward within a small bound, or
  leave playback alone. Backward seeks are capped so a bad match cannot loop
  audio.
- Every correction is logged with unit index, page, and confidence, so the
  device test can be reviewed afterwards rather than eyeballed.

## Constraints

- No new dependency; `PageMatcher` stays in `core`.
- Polling must not become a hammer: page polls are already throttled, text
  requests cost far more and are on a separate, slower cadence.
- A sleeping or unreachable Kindle must not stall playback.

## Acceptance

- Emulator: a scripted fake Kindle (reuse `ops/app-dev`) that reports pages
  drifting in both directions; the app converges without a button press.
- Phone + Kindle: one real reading session, log reviewed.
- No regression in the manual Skip/Re-sync path; the buttons stay as an escape
  hatch.

## Checks

`tools/build.sh`, emulator run, then device session.

## Forecast

~350 authored lines across `ReadAlongActivity` and `core/PageMatcher`.
