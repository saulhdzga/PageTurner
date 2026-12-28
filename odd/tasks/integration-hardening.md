# Feature: BookOrbit and Calibre/CWA integration hardening

## Objective

Fix the highest-impact correctness and security leaks found in the BookOrbit
and Calibre/CWA integration assessment, and make both backends explicit,
consistent providers instead of BookOrbit being coerced into CWA assumptions.

Branch: `feat/integration-hardening` (stacked on `feat/library-without-kindle`).
Delivery strategy: ask-on-risk. Checks: `tools/build.sh`, Lua plugin spec,
lab emulator with `ops/app-dev/mock_library.py`, and `tools/test-core.sh`.

## Specs

- **S1 — backend selection and reading authority.** User accepted the
  assessment order with "ok, go". The effective backend is BookOrbit when
  `backend=bookorbit` is selected, or when `backend` is unset and a
  `bookorbit_url` is configured; otherwise CWA (existing CWA-only installs keep
  working). BookOrbit mode reads catalogue and progress from BookOrbit. CWA
  `/ingest/meta` is still used for series and publication date, but its
  `position` is no longer used as a reading position in either backend. Library
  headings, empty states, and download/delete dialogs name the active backend
  or say "library" instead of claiming CWA.
- **S2 — backend-aware covers.** BookOrbit catalogue covers use the BookOrbit
  OPDS credentials when the BookOrbit backend is active; CWA shelf covers keep
  using CWA credentials. The cover disk cache is namespaced by backend/account,
  and the memory cache key includes the requested target size so a list
  thumbnail cannot be reused as a grid cover.
- **S3 — backend cache isolation.** Writing a cache prunes only files for
  accounts that are no longer configured; the configured CWA and BookOrbit
  caches both survive switching backends. `ReadAlongActivity` reads progress
  from the active backend's cache.
- **S4 — BookOrbit parse and progress resilience.** Series indices accept
  integer and decimal values (`#5`, `#5.5`). Progress JSON is parsed with
  `org.json` instead of a regex. A 401/403 progress response is reported as an
  authentication problem instead of looking like "no progress". When no
  per-book progress call succeeds, the last cached progress is kept and the
  error is noted in the status line; a partial walk still shows the positions
  that answered.
- **S5 — Kindle delivery credentials and filename.** The phone's fallback
  filename is `Title - FirstAuthor.epub` instead of `Title.epub`. The Kindle
  plugin selects Basic credentials from the KOReader OPDS catalog whose URL
  prefixes the requested download (so BookOrbit downloads use the BookOrbit
  OPDS account), falling back to `cwasync` credentials for the CWA server, and
  reports a clear error when neither is available.
- **S6 — backup hygiene.** Credentials stored in SharedPreferences are
  excluded from Android backup by disabling application backup.
- **S7 — fixtures and checks.** `ops/app-dev/mock_library.py` can generate a
  BookOrbit-keyed cache + preferences for offline emulator checks;
  `ops/app-dev/README.md` documents it. The decimal series parser has a
  deterministic check in `tools/test-core.sh`.

Assumptions: no server-side or BookOrbit configuration changes; both backends
remain selectable; BookOrbit covers continue to carry their token query.
Existing audiobook, ingest, shelf, and shots endpoints remain CWA-owned.

## Tasks

| ID | Spec | Route | Task | Evidence |
| --- | --- | --- | --- | --- |
| T1 | S1-S3 | inline | Add shared backend resolution, backend-aware covers, cache isolation, active-cache read-along lookup, and backend-neutral labels | done — `909bc13`; `LibraryBackend`, cache keys kept per configured backend, covers scoped/size-keyed |
| T2 | S4 | inline | Fix BookOrbit decimal series parsing, JSON progress parsing, auth error surfacing, and stale progress preservation | done — `909bc13`; core series check + auth/error handling |
| T3 | S5 | inline | Fix Kindle fallback filename/dialog and plugin credential selection from OPDS catalogs | done — `909bc13`; Lua spec covers OPDS/cwasync selection |
| T4 | S6 | inline | Disable application backup | done — `909bc13`; `allowBackup="false"` |
| T5 | S7 | inline | Extend mock fixture/docs and add core series parser check; build and verify | done — `909bc13`; build, core checks, Lua spec, emulator fixture |

Forecast: ~350 authored changed lines across the app providers, Kindle
plugin, and fixture/docs. The per-task 400-line heuristic is advisory.

## Log

### L1 — user request

ok, go

continue

### L2 — assessment context

The preceding read-only assessment recommended this order: (1) cover
credentials, backend cache isolation, Kindle download auth/name, and the
CWA-vs-BookOrbit authority decision; (2) BookOrbit parsing/progress and
fixtures/tests; (3) a provider abstraction; (4) expanded capabilities. This
feature covers items 1-2 plus the small backup and fixture fixes. The provider
abstraction and capability expansion stay follow-up work.

### L3 — implementation and verification (2026-12-28)

- Commit `909bc13` (`feat(integrations): harden BookOrbit and CWA provider
  behavior`). Actual diff: 590 insertions / 121 deletions across 15 files
  (includes the new Lua/core checks and fixture/docs); within the forecast
  scale.
- Implemented:
  - `LibraryBackend` resolves explicit backend, or defaults to BookOrbit when
    `bookorbit_url` is configured and CWA otherwise; `LibraryCache.write` now
    keeps both configured backends' caches; `ReadAlongActivity` reads the
    active backend cache.
  - `CoverLoader` takes a backend/account scope and keys memory entries by
    target size; `LibraryActivity` creates a BookOrbit catalogue loader plus a
    CWA shelf loader, uses backend-neutral labels/dialogs, and ignores CWA
    `/ingest/meta` `position`.
  - `BookOrbitClient` parses decimal series indices through new core
    `SeriesTitle`, parses progress with `org.json`, throws `AuthException` on
    401/403; progress walk reports auth/no-answer errors, keeps cached
    positions for failed books, and notes the error in the status line.
  - Kindle fallback filename is `Title - FirstAuthor.epub`; the plugin now
    reads credentials from the KOReader OPDS catalog whose URL prefixes the
    download (BookOrbit), falling back to `cwasync` for the CWA origin.
  - `AndroidManifest.xml` sets `allowBackup="false"`.
  - `ops/app-dev/mock_library.py` gained `--backend bookorbit`,
    `--bookorbit-url`, and `--bookorbit-user`, with README instructions; the
    fixture cache key matches `LibraryCache.key`.
- Checks:
  - `LAB=saul@192.168.1.147 tools/build.sh` -> `BUILD SUCCESSFUL` (1m 33s),
    APK at `build/PageTurner-debug.apk`.
  - `LAB=saul@192.168.1.147 tools/test-core.sh` -> all harnesses passed,
    including `SeriesTitleCheck` 10/10 checks.
  - Lua plugin spec in disposable Alpine/Lua 5.1 container:
    `kindle/pageturn.koplugin/test/turn_spec.lua` -> all checks passed,
    including the five new OPDS/cwasync credential checks. A local Lua
    interpreter is not installed; the lab container supplied lua5.1.
  - Emulator (Android 11, 1440x3040) with BookOrbit fixture: rows rendered
    from `library-cache-<bookorbit key>.json`; the refresh error named
    `books.example.dev` (the BookOrbit URL), proving `LibraryBackend` selected
    BookOrbit. Re-running with the explicit `backend` preference removed from
    prefs still rendered the same BookOrbit-keyed cache, proving the legacy
    default migration. Emulator container and temp fixtures were cleaned up.
- Test-first note: no app JUnit harness exists and the core harness only runs
  on the lab toolchain, so the `SeriesTitleCheck` check and the Lua credential
  checks were added alongside the implementation rather than capturing a
  separate local RED run. The pure core check compiles and fails on the old
  integer-only parse (decimal expectations), and the Lua checks fail on the old
  cwasync-only credential path.
- Not done in this feature (follow-up from the assessment): typed provider
  abstraction/unified `Book` model, BookOrbit collections/status/ratings/
  highlights, upload streaming/queue, app-wide HTTP retry layer.
