# Feature: library refresh and audiobook downloads without the Kindle

## Objective

Make the Library screen usable while the Kindle is unreachable: refresh the
catalogue and audiobook list, download published audiobooks to the phone, and
delete them from the phone. Playback stays Kindle-synced.

Branch: `feat/library-without-kindle`. Delivery strategy: ask-on-risk.
Checks: `tools/build.sh`, lab emulator with `ops/app-dev/mock_library.py` and
`mock_kindle.py`, then the phone.

## Specs

- **S1 — refresh without the Kindle.** User: "i want to be able to download audiobooks and refresh the library without needing to be connected to the kindle". The library refresh (`LibraryActivity.loadInitial`/`reload` → `fetch`) must update the catalogue even when the Kindle is unset, off, or does not answer its UDP probe. The Kindle `ls` stays an independent optional source: its failure or timeout never blocks, fails, or discards the catalogue refresh, and the status line reports Kindle, catalogue, and audiobook state separately. A cold start with no reachable Kindle renders the catalogue; it is not an empty screen.
- **S2 — unknown device presence is never reported as absent.** A row is marked on-device, or "↓ Not on Kindle", only when the Kindle answered in the current refresh. When the Kindle does not answer, cached device entries may remain visible as last-known device data, labelled as not current (status line says the Kindle is offline), and no "Not on Kindle" verdict is derived from that stale list. With no cached device list at all, catalogue rows render with neither on-device nor absent state.
- **S3 — audiobook catalogue alongside the library.** The refresh independently reads `/ingest/audiobooks/index.json` through `AudiobookCatalog.fetch` using the configured `cwa_url` and Cloudflare Access service token (`cf_access_id`, `cf_access_secret`), the same source `ReadAlongActivity` already uses. This is independent of whether the library catalogue backend is CWA or BookOrbit. A missing audiobook catalogue, missing CWA URL/token, or fetch failure must not fail the library refresh: rows simply carry no audiobook state and the status line notes the audiobook catalogue is unavailable. Cached audiobook data still paints first on a cold start.
- **S4 — row audiobook state and matching.** A row whose book has a published audiobook shows it, distinctly in both list and grid, with two states: available (not on this phone) and on phone. Matching is:
  - a row with a Kindle path matches the index by exact slug, `PageMatcher.slugFor(path) == entry.slug` (the same rule `ReadAlongActivity` uses);
  - a catalogue-only row (no Kindle path) matches by Unicode-folded, case- and punctuation-insensitive title and author against the index entry's title and author; no match, an author mismatch, or more than one matching entry means no audiobook state, never a guess.
  On-phone state is read from the filesystem: `getFilesDir()/audiobooks/<slug>/` containing both `audio.m4b` and `alignment.json` (the layout `ReadAlongActivity` already requires). Hash verification stays where it is (at download and at playback), not on every Library render.
- **S5 — download to phone without a Kindle.** Long-press on a row with an available audiobook offers "Download audiobook to phone"; the action is enabled regardless of whether a Kindle is reachable or a book is open on it. Existing Kindle actions ("Open", "Download to Kindle", "Delete from Kindle") stay, but a row with both kinds of action shows a menu instead of directly starting the Kindle download. Downloading uses `AudiobookCatalog.download` for the resolved entry and render, into `getFilesDir()/audiobooks/<slug>/`: the current render by default, with the existing render chooser when the entry has several renders. Progress is shown as whole-percent plus bytes when Content-Length is known and indeterminate otherwise; one download runs at a time, other rows stay usable, and failure reports the error and leaves no partial audiobook behind. On success the row's state updates to on phone without a full library reload.
- **S6 — delete from phone.** A row with an audiobook on the phone offers "Delete audiobook from phone" after confirmation. It removes only the local `audiobooks/<slug>/` folder (audio, alignment, manifest and verification cache), never the Kindle file or the CWA/BookOrbit copy, and updates the row state. It works while the Kindle is offline.
- **S7 — cached audiobook state.** The audiobook index snapshot is stored in `LibraryCache` (with a version bump and a matching `ops/app-dev/mock_library.py` update) so an offline cold start still shows last-known audiobook availability. On-phone presence is always read from disk, so Delete remains available offline even without the index. Audiobook state participates in the library content hash so a newly published audiobook re-renders on the next refresh.
- **S8 — no standalone listening.** User: "yes, its strictly focused on catalog+phone side, no standalon listen". Downloaded audiobooks are only prepared for `ReadAlongActivity`; the Library never plays audio or turns phone pages, and read-along playback keeps its existing requirement of a reachable Kindle with an open book.

Assumptions: no server, publish, or index schema changes; the audiobook index stays served from CWA behind Cloudflare Access. Rows without a Kindle path cannot use the exact-slug rule, so title+author matching is the only catalogue-only path.

## Tasks

| ID | Spec | Route | Task | Evidence |
| --- | --- | --- | --- | --- |
| T1 | S3, S7 | inline | Extend `LibraryCache` and the library fetch to cache and receive the audiobook index | done — `LibraryCache` v2 + `AudiobookCatalog.fetch` cache entries; build passes |
| T2 | S1, S2 | inline | Decouple library refresh and device-presence states from Kindle availability | done — catalogue/audiobook posted before Kindle probe; `deviceAnswered` gates absent chips |
| T3 | S4, S8 | inline | Match rows to audiobook entries and show audiobook state in list and grid | done — slug/title+author matching, list chip and grid badge; no playback added |
| T4 | S5, S6 | inline | Add phone download/delete actions, render chooser, and progress | done — long-press actions, chooser, whole-percent/bytes progress, local-only delete |
| T5 | S1-S8 | inline | Update `mock_library.py` fixture, `ops/app-dev/README.md`, and verify build + emulator + phone | done — fixture/README updated; build + emulator verified (phone not connected) |

Forecast: ~350 authored changed lines across `LibraryActivity.java`,
`LibraryCache.java`, `AudiobookCatalog.java` (if a helper is needed), and the
mock fixture/docs. Actual before commit: 929 added / 95 deleted lines across the
five files; UI action/state code in `LibraryActivity` was larger than forecast.
Work units: one feature commit (code + fixture + app-dev README), then the
feature-document commit. Publishing has not been requested; the branch is on
`ask-on-risk` and the review-slice decision stays pending until publish.

## Log

### L1 — user request

help me define a feature so you can implement it later. i want to be able to download audiobooks and refresh the library without needing to be connected to the kindle

### L2 — scope confirmed

i like it, go. yes, its strictly focused on catalog+phone side, no standalon listen

### L3 — specification drafted (read-only, no implementation)

- 2026-12-28: Verified current behaviour by reading `LibraryActivity.java`,
  `LibraryCache.java`, `AudiobookCatalog.java`, `AudiobookManifest.java`,
  `ReadAlongActivity.java`, `PageMatcher.kt`, `AudiobookCatalog` index schema
  and `publish.py` slug derivation. Confirmed: `fetch()` probes the Kindle
  first and reuses cached `installed` when it fails (so stale device presence
  can mark books "Not on Kindle"); audiobook download exists only inside
  `ReadAlongActivity.load()`, gated on a reachable Kindle with an open book.
- No source files changed; this document is the deliverable.

### L4 — implementation and verification (2026-12-28)

- Implemented `LibraryCache` v2 (`audiobooks`, `device_answered`, signature),
  `AudiobookCatalog.localDir`/`isLocalComplete`, Kindle-independent fetch with
  early catalogue/audiobook outcome, `deviceAnswered`-gated absent verdicts,
  exact-slug and folded title+author matching, list/grid audiobook state,
  long-press phone actions, render chooser, progress, failure cleanup, and
  local-only delete. `mock_library.py` v2 fixture (3 audiobooks, two renders on
  Dune) and `ops/app-dev/README.md` updated.
- Build: `LAB=saul@192.168.1.147 tools/build.sh` -> `BUILD SUCCESSFUL`, APK at
  `build/PageTurner-debug.apk`.
- Emulator (Android 11, 1440x3040) fixture verification:
  - Cached v2 fixture cold start (no Kindle, no CWA): rows paint with audiobook
    badges, no `↓ Not on Kindle` chips; status reports catalogue/audiobooks
    unavailable separately.
  - Local lab-side fixture server (`/opds` + `/ingest/audiobooks/index.json`,
    no Kindle selected): cold refresh renders 4 catalogue rows with `♪
    Audiobook` (including `2666` by `Roberto Bolaño`), status `no Kindle
    selected · no series metadata · 4 in catalogue · 4 audiobooks`; no absent
    verdicts. Long-press on Dune opens the combined Kindle + phone menu; the
    chooser lists `es-MX-JorgeNeural (edge) · 1230 min · current` first; download
    shows `Downloading Dune 43% (3 MB of 6 MB)`; completion shows `Downloaded
    Dune to phone`, row switches to `♪ Audiobook on phone`, and
    `files/audiobooks/dune-frank-herbert/{audio.m4b,alignment.json}` exist.
  - Delete offline (Kindle absent): confirmation removes only the local folder,
    row returns to `♪ Audiobook`, status `Deleted audiobook for Dune`.
  - Failure: Broken Book audio returned HTTP 500 -> status `Download failed:
    audio.m4b HTTP 500`, row unchanged, no local folder left.
  - Mock Kindle answering `ls` with Dune and Children of Dune: status `2 on
    device · no series metadata · 4 in catalogue · 4 audiobooks`; `2666` and
    `Broken Book` show `↓ Not on Kindle` beside `♪ Audiobook`; Dune/Children do
    not. Killing the mock Kindle and refreshing: status `Kindle offline · no
    series metadata · 4 in catalogue · 4 audiobooks`, last-known device rows
    stay, absent chips disappear, audiobook chips stay. Cache file was written
    as version 2 with `device_answered: false`, 4 audiobooks, 2 installed.
- Checklist: S1-S8 verified on emulator except exact early-render timing was
  read from the code path rather than timed on a device; S8 has no playback
  path added. Phone installation/check was NOT run: no phone is connected to
  the lab (`lsusb` finds none, no host adb).
