# Feature: global Kindle control plugin + CWA catalogue bridge

## Objective

Turn the Kindle from a page-turn target into an addressable device: a global
KOReader plugin that answers status queries, lists local books, and opens a
book on request. The phone app then uses Calibre-Web-Automated as the
catalogue and the Kindle as the executor.

## Problem

`pageturn.koplugin` is `is_doc_only = true` and handles four commands
(`ping`, `ok`, `next`, `prev`). It exists only while a document is open, so
nothing outside an open book is reachable, and its one-word replies carry no
state. The phone is a blind remote.

## Why

- Search on the Kindle keyboard is the worst input surface the user owns.
- The Kindle's local library and the CWA catalogue are two different truths;
  nothing joins them.
- CWA already handles delivery (OPDS + cwasync), so the missing piece is
  discovery and control, not transport.

## Scope

In scope:

- New global plugin `kindle/pageturnctl.koplugin` on UDP 9098.
- Commands: `ping`, `status`, `list`, `open <path>`, `diag`, `help`.
- JSON replies, defensive API use, never crash KOReader.
- Protocol documentation.

Out of scope:

- EPUB push over WiFi (CWA owns delivery).
- Phone UI work (separate task; needs the plugin verified first).
- Changing `pageturn.koplugin` (port 9099 stays untouched to avoid regression).

## Constraints

- Cannot read the on-device KOReader source without USB; APIs must be probed
  at runtime and failures reported rather than assumed.
- `pageturn.koplugin` already works and was verified by the user. Zero
  regression tolerance: separate plugin, separate port.
- UDP only; no new dependencies on the device.
- LAN-trusted threat model, same as the existing plugin: anyone on the LAN can
  open a book. Acceptable, documented.

## Tasks

- [x] T1 — Create `pageturnctl.koplugin` (`main.lua`, `_meta.lua`) with the
      UDP loop, menu entry, autostart setting on port 9098.
- [x] T2 — Implement `status` returning JSON: book, page, pages, percent,
      battery, frontlight, in_book.
- [x] T3 — Implement `list` returning up to 20 recent books from KOReader's
      reading history with basename + full path.
- [x] T4 — Implement `open <path>` with an API cascade
      (`switchDocument` → `openFile`) and a truthful error string.
- [x] T5 — Implement `diag` returning which UI APIs are present, so the
      cascade can be corrected from a distance.
- [x] T6 — Document port 9098 and the command set in `docs/protocol.md`.
- [x] T7 — Install on the Kindle, verify each command over UDP from the laptop.

## Verification evidence (on device, 2026-10-31)

```
9098 ping   : pong
9098 help   : ping diag status list open <path> help
9098 diag   : {"ui":"yes","ui_name":"","ui_openFile":true,
               "ui_switchDocument":false,"reader_instance":true,
               "reader_switchDocument":true,"readhistory":true}
9098 status : {"in_book":true,"book":"/mnt/us/documents/Calibre/Daniel Suárez - Daemon.epub",
               "page":43,"pages":806,"percent":5,"battery":62,"light":-1}
9098 list   : 4 entries
9098 open   : ok:switchDocument  -> status confirmed the new book (page 1/920)
9098 bogus  : error: unknown command
9099 ping   : pong                (page-turner unaffected)
```

Open questions found during verification:

- `light` reports `-1`. `getIntensity()` returns nil on this build, so the value
  is honestly unknown rather than wrong. Needs the correct frontlight API.
- History contains a duplicate: `Daniel Suárez - Daemon.epub` exists both in
  `/mnt/us/documents/Calibre/` and `/mnt/us/documents/`. A stray copy outside
  the CWA-synced folder.
- `ui_name` is empty, so the file manager does not set `name`. Harmless.

## Acceptance criteria

- `ping` replies `pong` while the Kindle sits in the file browser.
- `status` returns valid JSON with battery and, when a book is open, page and
  percent.
- `list` returns at least one entry on a device with reading history.
- `open <path>` opens the book and replies `ok`.
- A malformed or unsupported command replies with an error and leaves KOReader
  running.

## Verification

- `python3` UDP client from the laptop to `192.168.1.182:9098`.
- Visual confirmation on the Kindle for `open`.
- `pageturn.koplugin` on 9099 still replies `pong` afterwards (no regression).

## Route

Direct inline: single new plugin file plus docs, tightly coupled to on-device
iteration. No 4-file mapping trigger; no multi-writer need.

## Progress

T1–T6 implemented. `luac5.1 -p` passes on both files (checked in an Alpine
container on the lab, since WSL has no Lua toolchain and Docker Desktop is not
running).

T7 is blocked on the Kindle being attached over USB — the plugin cannot be
installed over the network.

Design notes worth keeping:

- The socket lives at module level because a global plugin is instantiated by
  both the file manager and the reader; the first to start owns the port and
  the second skips binding silently.
- `ReaderUI.instance` is the only source of reading state; when it is absent
  `status` reports `in_book: false` rather than failing.
- `diag` exists because the on-device KOReader source is unreadable without the
  cable. It reports which of `openFile` / `switchDocument` / `readhistory`
  actually exist, so the `open` cascade can be corrected from a reply.

## Next step

Attach the Kindle, install `kindle/pageturnctl.koplugin` into
`koreader/plugins/`, then run the UDP checks for `ping`, `diag`, `status`,
`list`, `open`. Confirm `pageturn.koplugin` still answers on 9099.

## Incident: KOReader closed on every book open

First install crashed the reader. `crash.log`:

```
PageTurnCtl: listening on UDP 9098
PageTurnCtl: stopped
./luajit: plugins/pageturnctl.koplugin/main.lua:154:
attempt to index field 'owner' (a nil value)
  in function 'action'
  frontend/ui/uimanager.lua:1019: in '_checkTasks'
```

Two mistakes, both mine:

1. The scheduled task was a closure over `shared.owner`, dereferenced when the
   task *ran*, not when it was scheduled. Opening a book closes the file
   manager, whose `onCloseWidget` called `stop()` and nilled the owner; the
   already-queued task then indexed nil inside `_checkTasks`, which is fatal.
2. `onCloseWidget` stopping a *global* plugin was wrong regardless. Closing the
   file manager to open a book is normal operation, not a shutdown.

Fix:

- The tick is now a module-level function `pollTick`, with a single scheduling
  point that re-checks state after each run and never touches a closure.
- The whole tick is `pcall`-wrapped; a raise is logged and the loop stops
  cleanly instead of propagating into UIManager.
- `onCloseWidget` removed: the socket dies with the process, and the menu Stop
  entry is the explicit exit.
- `init()` guards `self.ui.menu` being nil during UI construction.

Lesson: anything scheduled on UIManager is effectively top-level code and must
be exception-proof and free of mutable external state.

## Follow-up tasks

- [x] T8 — Do not re-open the book that is already open. Tapping it used to
      call `open` anyway, which made KOReader re-lay-out the document and
      flash the screen for no reason. The status check already knows the
      current path, so it now reports "Already open — page N" instead.
- [x] T9 — Hide books at 0% from the "In progress" section: a book that was
      opened but not advanced is not in progress.
- [x] T10 — Correct CWA's title for the Iain M. Banks book (`Excesión` ->
      `Excession`) so it matches the device file at the source. Done with
      `calibredb set_metadata 46 --field title:Excession`; the app now matches
      it and it left the missing list. The catalogue count stayed at 9 because
      the newly uploaded `Halo: Cryptum` entered it in the same refresh.

## Plugin verification status (2026-11-01)

- `progress`: verified. Returns 10 sidecar rows, and reports `finished` for
  books at 100%.
- `rm`: only the error path has been exercised (missing file -> error).
- `fetch`: failed with "HTTP redirect not supported" (LuaSec does not follow
  redirects). Fixed in cwa5 by resolving the chain with a null sink first,
  then downloading from the final URL. **Not yet installed or run.**

## Library enrichment and cleanup (2026-11-01)

- [x] T11 — Browse by author and series, plus sorting by title / author /
      date added. Authors and series come from CWA's navigation feeds; date
      uses each entry's `<updated>`, which is ISO-8601 and sorts as a string.
      Every section sorts through one comparator so the lists agree.
      Build-verified only: the phone was unavailable.
- [x] T12 — Global title cleanup at the CWA level. `~/bin/cwa-clean-titles.py`
      runs every 15 minutes via cron, reads the library with
      `calibredb list --for-machine`, and rewrites any title still holding the
      marker. Because it works on the database, it is independent of how a book
      arrived. Verified by reintroducing the marker on one book: both the title
      and the folder were renamed back.
- [x] T13 — Visual pass: list rows are rounded cards, grid covers are clipped
      to a rounded outline, and reading progress renders as a thin bar.
      Build-verified only.
- [x] T14 — Ingest-side cleanup in `cwa-ingest-api`: strips the marker from the
      incoming file name and from the EPUB's `<dc:title>` before CWA imports it.
      Names arrive with underscores, so separators are normalised to spaces
      *before* the marker regex runs — "no_oficial" never matches a pattern
      written for "no oficial".
- [x] T15 — Uploaded 25 new EPUBs from the PC. Library went 85 -> 110, no
      marker left in titles or paths, ingest folder drained.

Note: the app's upload path and the cron sweeper overlap on purpose. The app
cleans on the way in for immediate correctness; the sweeper is the safety net
for anything that arrives by another route.

## App fixes after first on-device run (2026-11-01)

- Fixed a launch crash in LibraryActivity: the Paths button was removed from
  the crowded control row but `updatePathsButton()` still called setText on the
  null field. The toggle moved into the header's overflow menu.
- Control row reduced to three buttons; four wrapped their labels onto two
  lines.
- "In progress" is list-only: GridView cannot render section headers, so the
  section silently merged into "On the Kindle" there. Finished books are also
  excluded now — 100% is done, not in progress.
- Progress bars never drew: `Row.percent` was final and assigned before the
  override. Made assignable.
- Author/series browsing needed real drill-down: `/opds/author` is a letter
  index, so the client now walks navigation feeds until it finds books instead
  of descending blindly. Verified: Browse > Authors > A > Kevin J. Anderson
  > 5 books.

## Series data review (2026-11-01)

Audit found real problems, fixed with `ops/cwa/fix-series.py`:

- `Nova` and `Solaris Ficción` were publisher imprints recorded as series, with
  printing numbers (101, 148, 247, 284, 327 / 40, 158) as positions. Series
  cleared on all seven books.
- Dune had four books at position 1.0 and one at 0. Companions now sit at
  fractional slots by publication date: 5.5, 7.5, 8.5, 8.6. The canonical
  novels keep 1-8.
- The Expanse had Drive, Leviathan Wakes and The Churn all at 1.0. Drive is a
  prequel (0.5) and The Churn landed after Cibola Burn (4.5).
- Halo had duplicates at 1.0 and 13.0; moved to 30.5 and 16.5. Gaps were left
  alone deliberately: they most likely represent books not owned yet, so
  renumbering would have destroyed that.

Verified after: 17 series, zero duplicate or zero positions.

Follow-up: the app still sorts by title/author/date. `/ingest/meta` now exposes
series and position, so a series-order sort can be wired without more backend
work.

## Collision matrix — CWA ↔ KOReader (session A, 2026-11-02)

Contract: `docs/cwa-integration-contract.md` (owner: session B, not edited here).

| # | Failure mode | Fix | Touched | Verified |
|---|---|---|---|---|
| 1 | PageTurn and KOReader's OPDS plugin write the same book under different names → two files, two `.sdr` sidecars, two grid entries | `fetchBook` prefers the download's `Content-Disposition` filename (RFC 5987 `filename*=` decoded); caller name is only a fallback; destination pinned to `/documents/Calibre/` | `kindle/pageturn.koplugin/main.lua` (`dispositionFilename`, `safeFilename`, `fetchBook`); `docs/protocol.md` | Syntax-checked (`luac5.1 -p`) and reviewed. **Runtime unverified: Kindle off USB.** |
| 2 | Two progress values (sidecar `percent_finished` vs CWA `position`) can disagree once KOSync is on; the `main.lua:479-480` comment ("OPDS publishes no per-book progress at all") is now false | **BLOCKED on D1.** Nothing implemented. The app must not compare both under any rule. | — | n/a |
| 3 | `removeBook` claimed "a re-download starts clean", but CWA keys progress on a content-derived hash, so the old row reattaches and resumes mid-book | **BLOCKED on D2.** Interim: the misleading comment is corrected to state the ambiguity instead of asserting a guarantee. | `main.lua` (`removeBook` comment) | Comment review only; behaviour unchanged, so no runtime risk. |

### D1 — progress authority (BLOCKING, raised to the user)

Once KOSync is enabled the same book carries two independent positions: the
sidecar `percent_finished` KOReader writes locally, and the CWA DB position that
KOSync pushes and `/ingest/meta` serves. They can disagree, and whichever the
phone displays can be wrong for the reader.

The two coherent options:

- **KOSync on, CWA DB is canonical** — the app reads `/ingest/meta` and stops
  deriving progress from sidecars. Cross-device resume works; the app then
  depends on a network value and shows a stale percentage when offline.
- **KOSync off, sidecar is canonical** — the app keeps `progress`, which is
  accurate on the device but invisible to CWA and to any other device.

Not implemented either way.

### D3 — KOSync auto-pull race (recommendation for session B)

If KOSync pulls on open, a phone-issued `open` can be followed by a position
jump, and the next `status` reports a page the app did not request. For
phone-driven sessions: sync on close, or manual only.

### Needs from session B

- Enable **"Use server filenames"** in KOReader's OPDS plugin settings, and set
  its download folder to `/documents/Calibre/`. Without that, collision 1 stays
  open on the KOReader side no matter what the plugin does.
- Confirm whether KOSync is on/off on the device (decides D1 and D2).
- D3: prefer sync-on-close or manual while the phone drives sessions.

### D1 resolved: CWA DB is canonical (2026-11-02)

User decision: **CWA database canonical, KOSync on.** Implemented.

- `ops/cwa/ingest-api.py` now joins `kosync_progress` (in CWA's `/config/app.db`)
  to books two ways, because the `document` column is not consistent: KOReader
  pushes the partial-MD5 from `book_format_checksums`, while other writers used
  the Calibre book id. Both are tried, checksum first.
- Normalisation: the `percentage` column mixes units — book 2 holds `6.94`
  (a percent, matching its sidecar) while others hold `0.1`/`0.2` (fractions).
  Anything above 1.5 is read as a percent, everything else as a fraction.
  `position_raw` is returned so the raw value stays visible.
- App: the `KindleClient.progress()` call is gone. The reading list is built
  from `/ingest/meta` positions only, matched to device files for tap-to-open.
  The sidecar is never consulted and the two are never compared.
- `docs/protocol.md` records the authority and the `progress` demotion.

Verified: `/ingest/meta` returns positions for 2 books (Daemon 7% from raw 6.94,
Casa Capitular Dune 10% from raw 0.1). The third `kosync_progress` row carries a
hash that matches no recorded checksum, so it resolves to no book.

Not verified end-to-end on the phone: the reading section needs the Kindle
online to match device paths, and it was offline during the check.

One consequence worth knowing: because positions now come from CWA, the
"In progress" list is empty when the Kindle is offline, whereas the sidecar
version could be built from device files alone.

### Taking over session B (2026-11-02)

The user consolidated both workstreams into one session. Device configuration
was verified on the device rather than assumed, and it was further along than
session B's status note claimed:

- The `cwa` OPDS catalog already existed with `raw_names = true` (KOReader's
  "Use server filenames"), which is exactly what collision 1 needs from the
  KOReader side.
- `sync_dir` was already `/mnt/us/documents/Calibre`.
- `download_dir` was the remaining gap: `/mnt/us/documents`. Corrected and
  read back, after checking the edited file with `luac5.1 -p`.
- KOSync comes from `cwasync.koplugin` with `auto_sync = true`, confirming D1
  (CWA canonical) and raising D3 (an auto-pull on open can move the document
  under a phone-driven session).
- `ops/koreader/README.md` now records the configuration with the mechanism:
  `getFileName()` returns nil when `raw_names` is set, so
  `getLocalDownloadPath()` falls back to the server's `Content-Disposition`.

### D2 and D3 resolved (2026-11-02)

**D2 — accept resume.** `rm` deletes the book and its sidecar but leaves CWA's
progress row, so a re-download continues where the reader left off. This follows
from D1: CWA is canonical, so "delete frees space, it does not forget" is the
coherent behaviour, and the plugin does not need a delete-from-CWA capability.
The `removeBook` comment now states this rather than the old false guarantee.

**D3 — auto-pull disabled at the prompt.** Read off the device rather than
assumed: `cwasync.koplugin` gates a pull on `sync_forward` when the server is
newer, and `sync_backward` when older. Defaults were PROMPT / DISABLE, so a jump
was never silent — but a ConfirmBox still blocks the Kindle during a
phone-driven session. Applied `sync_forward` 1 → 3 (DISABLE); `auto_sync` stays
true so pushes keep CWA current. Written only after `luac5.1 -p` passed, then
read back. Cross-device resume is now a manual menu action.

Plugin installed as `2026-11-02-cwa8` (checksums match): server-filename policy
plus the corrected `removeBook` comment.

Still unverified: `fetch` end-to-end. Every syntax and code path is in place but
no download has succeeded on the device, so "Download to Kindle" stays untested.

### fetch verified on device (2026-11-02, plugin cwa10)

```
fetch https://books.saulhdz.dev/opds/download/52/epub/|fallback.epub
-> ok: saved 2001_ Una odisea espacial - Arthur C. Clarke.epub    (1.1s)
```

The saved name is the server's `Content-Disposition`, not the caller's
fallback, so collision 1 is verified end to end rather than reasoned about:
`ls` shows exactly one copy of that book afterwards.

What the server actually does, measured from the lab:

- `/opds/download/<id>/epub/` returns **200 with the EPUB directly** — 593602
  bytes, `Content-Type: application/epub+zip`,
  `Content-Disposition: attachment; filename=...`. There is no 302.
- Therefore the earlier "HTTP redirect not supported" was LuaSec rejecting the
  `redirect=true` *option*, not a redirect in the response. Three builds chased
  a redirect that does not exist.
- With `redirect=false`, LuaSec's string-return mode yielded an empty body; a
  local write sink fixed it. The sink must not close the handle, because
  `ltn12.sink.file` does and the later close raises inside the pcall — which is
  why the first builds answered nothing at all.

Still unverified: the `rm` **success** path. Its error path is verified (missing
file -> truthful error). A safe test needs a throwaway book staged over MTP,
since the server dictates the filename and a fetch cannot create one.

### rm success path verified (2026-11-02, plugin cwa10)

Staged over MTP, then exercised over UDP with KOReader running:

```
1. ls       -> ['__rmtest.epub']
2. progress -> [('__rmtest.epub', 42)]     sidecar readable
3. rm       -> ok: removed with sidecar
4. ls       -> []
5. progress -> []                          sidecar gone as well
```

Step 5 is the one that matters: it proves the `.sdr` was wiped, not just the
book. `removeSidecar` reports "with sidecar" only when `lfs.rmdir` succeeded,
which requires the directory to have been emptied and removed.

This closes the mechanics of D2: deletion frees space and forgets the device's
reading position. CWA's progress row is deliberately left alone, so a
re-download still resumes (accepted behaviour, D2).

With this, every plugin command has been exercised on the device at least
once: ping, next, prev, ok, status, list, ls, progress, fetch, rm, open, diag,
help.

### Loose ends closed (2026-11-02)

**Password rotated.** The CWA password leaked into the session transcript when a
masking pattern failed on the `["password"]` key form.

- New password generated locally (24 alphanumeric chars), passed to the
  container over stdin so it never appeared in a command line or argv.
- Hash created with `werkzeug.security.generate_password_hash` *inside* the CWA
  container, so the format (`scrypt:32768:8:1`) matches what CWA verifies.
- Verified: old password → 401, new password → 200 on `/opds/`, and the username
  is case-insensitive (cwasync stores `Saul`, the account is `saul`).
- App preferences updated; the app now loads 115 in catalogue with the new
  credential, so OPDS auth is proven end to end.
- **Outstanding:** the Kindle's `cwasync` password is still the old one, so
  KOSync will fail until it is updated. `ops/koreader/set-cwasync-password.py`
  does it, and the README documents the three consumers of that one password.

**KOSync percentage units normalised.** The column mixed fractions and percents
(`6.94` beside `0.1`). One row was divided by 100 so every row is a fraction;
the endpoint still reports Daemon 7% and Casa Capitular Dune 10%, now from
consistent data. The endpoint's >1.5 heuristic stays as a safety net.

**Orphan `kosync_progress` row left in place deliberately.** `e885a82a…` matches
no recorded checksum, so it resolves to no book. It is inert, and deleting it
would destroy a position for a book that might be re-imported with that hash
later. Not worth the risk for one unreachable row.

### Device cleanup (2026-11-02)

Inventory first, delete second. `ls` plus the CWA title list showed **zero
orphans inside `documents/Calibre/`** — every file there matches a library
title, so no stale duplicates had accumulated.

Removed, via the plugin's own `rm` so sidecars went with them:

- `Oct_31_*.txt` screenshot logs (3 files, each with a stale `.sdr`)

Kept deliberately:

- `My Clippings.txt` — the reader's own highlights.
- `documents/dictionaries/*.azw` and `documents/Downloads/Items01/*.azw` — Kindle
  system and purchased dictionaries. They are not books, but deleting them would
  remove working device features.
- `JAILBROKEN.txt` — still undecided; see below.

Fixed a false positive the cleanup exposed: those four dictionaries were counted
as books, inflating "on device" by four and polluting title matching. The app now
excludes `/documents/dictionaries/` and `/documents/downloads/`. Count went 80 →
76, which is the honest number.

Not yet checked: `.part` leftovers from failed fetches and orphaned `.sdr`
directories for books deleted before the sidecar wipe existed. `ls` filters to
ebook extensions so it cannot see either; that needs an MTP listing.

### Library collection on the Kindle (2026-11-02)

Problem: browsing the library meant opening `documents/Calibre`, switching to
grid, and scrolling a flat list of 80 files.

KOReader v2026.07.1 has a Collections module with metadata support worth using:
filter by `authors` / `series` / `language` / `keywords` and by status, collate
by `authors` / `title` / `series` / `keywords`, and **connect folders** so
membership stays automatic.

Implemented by writing `koreader/settings/collection.lua` from the verified
schema rather than inventing one:

- `_read()` iterates each collection, takes `collection.settings`, and calls
  `updateCollectionFromFolder()` when `settings.folders` exists.
- `folders` is a map: `[path] = { scan_on_show = bool, subfolders = bool }`.
- Book entries are keyed by file path and written **by KOReader**, so none were
  hand-written here.

```
["Library"] = {
    ["settings"] = {
        ["folders"] = { ["/mnt/us/documents/Calibre"] = { ["scan_on_show"] = true } },
        ["order"] = 1,
    },
}
```

Validated with `luac5.1 -p` before replacing the file, then read back.

Not yet confirmed on the device: that KOReader populates the collection on start
and lists ~76 books. Expect manual ordering until `collate` is set to `series`
inside the collection, which is a two-tap change the user can make.
