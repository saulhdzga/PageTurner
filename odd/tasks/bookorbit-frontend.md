# BookOrbit as reading front end

## Objective

Run BookOrbit alongside CWA on the lab. CWA keeps ownership of files, ingest,
conversion and `calibredb`; BookOrbit becomes the reading front end (catalog,
OPDS, dashboard, KOReader progress and highlights).

## Problem

CWA's OPDS and web UI are functional but dated, and they expose no reading
layer: no dashboard, no per-device reading stats, no cross-reader highlights.
BookOrbit provides those, but it is not a library manager — it scans folders
into its own database and has no calibredb, no format conversion and no ingest
pipeline.

## Why this shape

Calibre is the ecosystem anchor: `metadata.db`, `calibredb`, format handling
and the tooling everyone writes against. BookOrbit is a reading layer. Splitting
on that seam keeps the library authoritative and gains the reading experience.

CWA writes metadata into the EPUBs, so BookOrbit's scan reads clean embedded
metadata instead of guessing from filenames. The split compounds rather than
conflicts.

## Decision change (user, 2026-11-15)

Reading progress moves from CWA to BookOrbit. This reverses the "DECIDED: CWA
is the authority for reading position" block in
`docs/cwa-integration-contract.md` (owned by session B — amendment to be
recorded there, not edited blindly).

Consequences that must not be lost:

- The Android app's resume source is `/ingest/meta` (CWA KOSync state). Under
  BookOrbit authority that becomes stale and must be re-sourced (B7).
- CWA's chain KOReader -> CWA -> Kobo no longer carries device progress.
- Exactly one KOReader sync owner. CWA's kosync config and BookOrbit's plugin
  must never run together on the same device.

## Scope

In scope:

- A separate compose stack on the lab, reading the Calibre library read-only.
- OPDS access through BookOrbit for the phone app and for KOReader.
- Moving KOReader progress to BookOrbit.
- Recording the authority change for the app.

Out of scope (deliberately, until the split proves out):

- BookOrbit upload dialog, Book Dock, auto-finalize or folder watching writes.
- CWA -> BookOrbit migration import.
- `publish.py` audiobook attachment changes.
- Any change to `/ingest`, `/ingest/meta`, `/ingest/audiobooks` or `/shots`.

## Constraints

- BookOrbit must never write into the Calibre library: mount `:ro`. CWA remains
  the only writer.
- BookOrbit wants a local disk. The lab library is local; no SMB/NFS.
- No public exposure in the first increment. Bind to the Tailscale address and
  verify before adding a tunnel ingress and caddy site block.
- Two credential systems after the split: CWA basic auth for ingest, BookOrbit
  OPDS accounts (Basic, separate credentials) for catalog access.

## Tasks

| ID | Task | Route | Evidence |
| --- | --- | --- | --- |
| B1 | Compose stack `ops/bookorbit/`, read-only library mount, loopback/Tailscale publication | inline | mechanical adaptation of the upstream template; no design decision |
| B2 | `.env.example` with secrets, paths and bind address | inline | same work unit as B1 |
| B3 | Deploy on lab, confirm both containers healthy and app reachable over Tailscale | delegated (remote) | requires host access |
| B4 | Create BookOrbit library pointing at `/books`, run the scan, confirm series and covers import | delegated (remote) | requires host access |
| B5 | Enable OPDS, create an `opds_access` account, verify `/api/v1/opds` with Basic auth | delegated (remote) | requires host access |
| B6 | KOReader: add a second `opds.lua` catalog entry; install the BookOrbit plugin; retire the CWA kosync config | device, user-assisted | password entry is user-only |
| B7 | App: server profile for BookOrbit OPDS with capability detection; re-source resume away from `/ingest/meta` | delegated (writer) | 2+ non-trivial files || B8 | Amend the integration contract's authority block and record the new owner | inline | doc correction, no code |

## Acceptance criteria

- `bookorbit-app` and `bookorbit-db` healthy; app answers on the Tailscale
  address; no port published publicly.
- The library scan produces the same book count CWA reports, with series data
  populated.
- `/api/v1/opds` returns Atom with Basic auth and the expected browse sections
  (All Books, Recent, Libraries, Collections, SmartScopes, Authors, Series).
- KOReader syncs progress to BookOrbit and the dashboard shows it; CWA kosync is
  no longer configured.
- No file in the Calibre library has been modified by BookOrbit (`:ro` enforced,
  and a post-run mtime spot check).

## Checks

Resolved mode: none configured for this repository. Validation for this feature
is deployment-level: container health, HTTP probes against OPDS, a read-only
mount assertion, and a library-integrity spot check.

## Progress

- 2026-11-15: B1, B2 committed (`d860c54`).
- 2026-11-15: B3 verified. On `saul-lenovo-lab`, project `~/docker/bookorbit`:
  `bookorbit-app` healthy (v3.8.0), `bookorbit-db` healthy. App bound to
  `100.116.207.4:3000` only. Library
  `/home/saul/docker/calibre-web-automated/library` mounted at `/books` with
  `ro=true`; `/data` remains writable for app state.
  `/` returns 200, `/api/v1/health` 200, `/api/v1/opds` 401 (expected: OPDS
  server not enabled yet).
- Book Dock watches `/data/book-dock`, inside the writable `/data` mount, so the
  stage-then-finalize path cannot write into the Calibre library.
- 2026-11-15: `TZ` set to `Europe/Madrid` (was `UTC`) before any library exists,
  so daily stats, heatmaps and streaks bucket on local time.
- 2026-11-15: B4 verified. Library `biblioteca saul` (id 1) at `/books`.
  Parity with CWA: 141 books / 141 EPUB, 122 with series (CWA: 122),
  122/122 with a `series_index`, 141/141 with covers, 47 authors.
  The 3 M4B files attached to their existing EPUB records (`Daemon`, `Freedom®`,
  `Hijos de Dune`) instead of becoming separate books.
  Indexed files: 141 `epub` + 141 `cover.jpg` + 141 `metadata.opf` + 3 `m4b`.
  Zero duplicate groups, one completed scan job, zero books without an EPUB.
  No file in the Calibre tree modified (0 files touched in the last 3h).

  Two earlier concerns resolved by measurement: `cover.jpg` in each Calibre
  folder is indexed with `role=cover`, so cover coverage is 100% even though
  Calibre keeps covers in `metadata.db`; and the `.azw` gap is moot because
  every book in this library is EPUB.
- 2026-11-16: B5 verified. OPDS enabled (`/api/v1/opds` 401 unauthenticated,
  200 with the account). Root feed exposes 8 sections, all `rel=subsection`:
  All Books, Recent, Random, Libraries, Collections, SmartScopes, Authors,
  Series; plus `opensearch` search. Book feeds paginate with `rel=next` and
  `rel=last` at `size=50`.

  Entry shape: `title`, `id` (`urn:bookorbit:book:<n>`), `updated`, `author`
  (name as a child element), `content` description, `dc:language`,
  `opds:image` + `opds:image/thumbnail`, and one `opds:acquisition` link with
  `type=application/epub+zip`, `title="EPUB (text only)"`, and
  `variant=audioless_epub`.

  Series is not a `dc:` field: it rides on a link
  `rel="http://opds-spec.org/sort/series"` whose `title` attribute is
  `"Odisea espacial #1"`, with `href=?seriesId=11` for the series listing.

  Filename contract survives. `Content-Disposition` returns
  `2001_ Una odisea espacial - Arthur C. Clarke.epub`, byte-identical to the
  on-disk Calibre filename, because both derive from title + first author with
  the same `:` -> `_` sanitisation. Sampled on a single-author book; multi-author
  titles are the case to re-check before trusting it library-wide.

  Gaps for the app (B7): no `shelfindex`/`magicshelfindex` (Collections and
  SmartScopes replace them), series index reachable only through the link
  `title`, no `dc:issued`/publisher/categories per entry, and `CwaClient`'s
  `MAX_PAGES=20` caps at 1000 entries at `size=50`.
- 2026-11-16: LAN binding added. The Kindle has no Tailscale, so the stack now
  also publishes on `192.168.1.147:3000` (not forwarded at the router; the
  public edge is untouched). Both addresses answer `401` unauthenticated.
- 2026-11-16: B6 prepared, device not yet attached:
  `ops/koreader/bookorbit-cutover.md` (runbook), `ops/koreader/add-opds-catalog.py`
  (adds the catalog, refuses duplicates), `ops/koreader/install-bookorbit-plugin.sh`
  (pinned to `c77966cc529423e993fae8a298aa77048b43bba2`).

  Device access is the container workaround already used in this project, not a
  host MTP package: the Kindle's USB node carries a uaccess ACL for gdm only, so
  host `gio`/`jmtpfs` cannot see it as `saul` and `sudo` needs a password.
  `ops/koreader/kindle-mtp.sh` runs `jmtpfs` inside a `--privileged` container
  with `/dev` mounted; mount root is `Internal Storage`.

  Two constraints that came out of doing it before and are now encoded in the
  helpers: jmtpfs cannot overwrite in place (every write is remove-then-copy),
  and KOReader must be closed or it rewrites `settings.reader.lua` on exit.
- 2026-11-16: read the device. The real `opds.lua` is an **array** of catalogs
  (`["servers"] = { [1] = ..., [7] = cwa }`), not a name-keyed table. A key
  inserted at the top level of the returned table is valid Lua that KOReader
  ignores — it would have failed silently. `add-opds-catalog.py` was rewritten
  to append `[8]` inside `["servers"]`, and the result was syntax-checked with
  `luac5.1 -p` in a throwaway container before touching the device.
- 2026-11-16: device state, measured rather than assumed. `cwasync.koplugin` is
  installed with `auto_sync = false`; the stock `kosync` plugin is disabled in
  `plugins_disabled`; `settings/kosync.lua` still points at
  `https://books.saulhdz.dev/kosync` with `auto_sync = false`. Nothing is
  syncing today, so the cutover is additive rather than a swap.
- 2026-11-16: catalog `bookorbit` written as `[8]` (read back, `luac5.1` clean)
  and `bookorbit.koplugin` installed (100 files, matching the pinned source).
- 2026-11-16: pinned fetch needs the full 40-character SHA. `git fetch --depth 1
  origin <abbrev>` fails with "couldn't find remote ref"; the pin is now
  `c77966cc529423e993fae8a298aa77048b43bba2`.
- 2026-11-16: public edge added without new DNS or a second certificate.
  `bookorbit-app` joined `calibre-web-automated_default` so caddy resolves it,
  and the existing caddy site block gained two path routes on
  `books.saulhdz.dev`: `/api/v1/opds*` and `/api/v1/koreader*`. Everything else
  still hits the 404 fallback, so the web UI and `/api/v1/health` stay private.

  Verified through the edge: OPDS feed 200 (92 KB), a signed acquisition
  download 200 `application/epub+zip` (594 KB), `/api/v1/opds`,
  `/api/v1/koreader/*` 401 unauthenticated, `/` and `/api/v1/health` 404, and
  CWA's `/kosync` still 200 — the two apps coexist on one hostname.

  `APP_URL` stays on the tailnet address on purpose: it feeds email links and
  Kobo endpoints, and the Kobo endpoints are not published.

- 2026-11-16: device URL flip to the public host is **done**. `opds.lua` now
  carries `https://books.saulhdz.dev/api/v1/opds` for the `bookorbit` catalog
  (validated with `luac5.1 -p` before the write, read back after). The
  `pageturn.koplugin` and `cwasync.koplugin` entries are untouched.

- 2026-11-16: sync verified through the edge, not just on the LAN. Caddy's
  access log shows `host: books.saulhdz.dev`, `Cf-Connecting-Ip` and 201s for
  `plugin/progress`, `plugin/book-states`, `plugin/annotations/exchange`,
  `plugin/bookmarks/exchange`, plus 200s for catalog thumbnails.

  Server state after two syncs: 1 KOReader user, 4 `koreader_device_progress`
  rows, 8 `koreader_page_stats`, 1 `book_file_hash_history`. Device id
  `7BE75AC4DD0D4681895DB6D7A149305F` matches the device's own
  `settings.reader.lua`, so the rows are attributed to the right reader.

  Unit note for future queries: `koreader_device_progress.percentage` is a
  **fraction** (0..1) while `reading_progress.percentage` is **0..100**. They
  agree — `0.011764706` vs `1.18` is the same position. A `reading_progress` of
  `0.09` means 0.09%, not 9%: these rows are all "book opened at the cover",
  which is expected for a first sync test.

- 2026-11-16: matched-book coverage explained and partially repaired. The sweep
  enumerates **KOReader's statistics database and history**, not the filesystem:
  80 EPUBs sit on the device, 13 have statistics, ~12 were candidates, 6 matched.

  **Correction, same day:** an earlier note here claimed the device copies
  differ from the library files because CWA rewrites metadata into the EPUBs,
  and cited Artemisa as "identical size, different hash". That was wrong, and
  the error was ours: the partial-MD5 reimplementation used the wrong offset for
  the first sample. KOReader's `util.partialMD5` calls `lshift(1024, 2*i)` for
  `i = -1`, which in LuaJIT wraps to **0**, so the sampled offsets are
  `0, 1024, 4096, 16384, …` — not starting at 256. With the corrected order the
  computation reproduces KOReader's own stored value for the Quickstart file
  (`f57f1d89…`), which is the check that should have been run first.

  The real cause is a **stale cached hash in the `.sdr` sidecar**. Artemisa's
  file hashes to `7b2ee0de…`, exactly the server's library hash — the bytes
  are identical. Its sidecar was still claiming `e885a82a…`, which is also the
  hash of a deleted Oct-31 log file, and `bookorbit_sweep.lua:482-491` trusts
  `partial_md5_checksum` and only recomputes when the key is absent.

  Fix applied: the `partial_md5_checksum` line was removed from the 8 sidecars
  that carried one (Artemisa, Juego de tronos, Freedom®, Casa Capitular, Hijos
  de Dune, Dune, Daemon + one repeat pass), each validated with `luac5.1 -p`
  after the edit. Five other sidecars had no cached value already. The next
  sweep recomputes true digests and should match without manual links.

  Consequence for the three manual links: Artemisa's link pointed at
  `e885a82a…`, a stale and now-dead hash. It is harmless but meaningless once
  the sweep sees `7b2ee0de…`.

- 2026-11-16: B6 sync retirement done. `["cwasync"] = true` added to
  `plugins_disabled` beside the existing `["kosync"] = true`, so both legacy
  sync paths are off at the plugin level rather than merely configured inert.
  Validated with `luac5.1 -p` before writing and read back after. Both settings
  blocks stay in place as the rollback path; `["cwasync"]` still holds the CWA
  admin password in plaintext, which is now inert but should be rotated.

- 2026-11-16: seeding outcome. The statistics database kept all 86 rows through
  a KOReader start (73 zero-read-time), and the next sweep reported
  "77 books, 0 reading events… 3 books need to be opened and synced once" — so
  the on-device view finally reflects the real library instead of 4-7 books.

  Remaining unmatched: `2001`, `Choque de reyes`, `Tormenta de espadas`,
  `Festín de cuervos`, `Halo Silentium`. The first four exist in the library but
  are byte-different, so they can never match by hash. They also **cannot be
  linked through the API** while discovered from statistics:
  `isLinkableUnmatchedBook` requires `source === 'file' | 'current_file'` and
  `metadataAmbiguous === false`, and seeded candidates carry
  `source = 'statistics'`. Opening each once converts the source to `file` and
  makes them linkable. `Halo Silentium` is not in the library at all.

  `KOReader Quickstart Guide` and the `Summary of logs/ccdb …html` entry were
  dismissed (200, both removed).

- 2026-11-16: the four byte-different, never-opened books were removed from the
  device rather than opened and linked: `2001`, `Choque de reyes`,
  `Tormenta de espadas`, `Festín de cuervos`. All four had no `.sdr` sidecar and
  zero read time, so there was no position or highlight to orphan, and removal
  lets them be re-downloaded from BookOrbit with the library's exact bytes —
  which buys full position sync instead of the percentage-only deal a manual
  link gives.

  Their seeded statistics rows were deleted with them (86 → 82 rows,
  `integrity_check` ok) so the old hashes cannot linger as permanent unmatched
  entries. Their review entries were dismissed (200 each). Device count went
  80 → 76 EPUBs. `Halo Silentium` was deliberately kept: 131s and 4 pages of
  real reading, no sidecar, and no library counterpart to re-download from.

  Rule recorded: no `.sdr` → remove and re-download; `.sdr` present → never
  remove, open-and-link instead.

- 2026-11-16: on-device paths fixed without opening a single book. The state
  file already held a `["books"]` entry per matched hash with `bookId`/`fileId`
  but no `file`, and `matchedFileMaps()` filters on exactly that field. Injected
  `["file"]` for every matched hash whose path we had measured: **69 added, 8
  already present, 0 unknown**, taking the file count from 8 to 77 of 80 matched
  entries. Validated with `luac5.1 -p`, written with KOReader closed, read back.

  Rejected the alternative for good reason: seeding ReadHistory plus the file
  map only attaches a path when a match-check runs, and those hashes carried
  fresh stamps so they would have been skipped — it needed a forced recheck as
  well, and it would have pushed books to *Reading*. Injecting a path into the
  plugin's own cache states a measured fact and touches nothing else.

  The 3 entries without a path are the stale-hash links from earlier
  (`e885a82a`, `c2f8c370`, `cbc4c6af`). Artemisa's true hash `7b2ee0de` is
  present and matched separately, so those links are now dead weight.

- 2026-11-16: loose ends closed.
  `statistics.sqlite3`: Artemisa's stale row 5 was re-pointed to the real hash
  `7b2ee0de` (keeping its 188 min and its `page_stat_data` ids), the empty
  duplicate row 20 was deleted, and the three junk rows (Quickstart, both
  `Summary of logs` dumps) were deleted with their 7 page events. 84 -> 80 rows,
  1119 -> 1112 events, `integrity_check` ok, written with KOReader closed and
  read back.

  Hash links: only `c2f8c370` (Juego de tronos) and `cbc4c6af` (Daemon) remain.
  Both are **load-bearing**, not leftovers — their device bytes match no library
  file, so the link is the only binding they have. `e885a82a` (Artemisa) was
  deleted, and its stale block removed from the plugin state, because the real
  hash now carries the identity.

  Unmatched queue is empty; `Halo Silentium` dismissed (its file is gone and the
  book is not in the library, so its 131 min has nowhere to go).

  Still outstanding, deliberately: `1a7ea9e5f1` is shared by a Freedom® row and
  Hijos de Dune, and `4e74ce0c9a` appears twice for Freedom. The first can
  misattribute Freedom's reading time to Hijos and needs a per-row merge
  decision.

- 2026-11-16: duplicates resolved. `1a7ea9e5f1` was Hijos de Dune's real hash
  sitting on a Freedom® row (111s queued to land on Hijos); `4e74ce0c9a` was
  Freedom's real hash with an empty duplicate beside it; `5a7e256313` was two
  Herederos rows, one empty — the user's test open, working as intended rather
  than a second book.

  Fix: Freedom's stale-row events were re-pointed to its real-hash row
  (`update page_stat_data set id_book = 87 where id_book = 13`) before deleting
  the stale row and the two empty ones, so no seconds were lost. Result 80 → 77
  rows, events unchanged at 1112, no duplicate md5 left, `integrity_check` ok,
  written with KOReader closed and read back.

- 2026-11-16: `Halo Silentium` was never "not in the library" — it is book 52,
  titled **Silentium** (Greg Bear, series `Halo - Forerunner` #3). The earlier
  title search only looked for "Halo" in `book_metadata.title`, where it appears
  only in the series name. Corrected.

  The device orphan (hash `8aa582c4`, 131s from a pre-conversion test copy) was
  deleted with its 5 page events: 77 rows, 1108 events, integrity ok. Silentium
  was then downloaded through the catalog, which registered `e905f83f` for file
  157 in `book_file_hash_history` and wrote the plugin state entry with a path.

  Note for later: the plugin's delivery honours its series naming pattern, so
  the file landed at
  `/mnt/us/documents/Calibre/Series/Halo - Forerunner/03.00 - Silentium.epub`,
  not beside the library's `Silentium - Greg Bear.epub`. Hashing still matches,
  but the `/documents/Calibre/<server filename>` convergence used by
  `publish.py --kindle` does not hold for plugin deliveries with that pattern
  enabled.

  The five leftover unmatched rows (the four removed books plus Halo) refused
  the API's dismiss-all, which returned `count: 0` for them, so they were
  deleted straight from `koreader_unmatched_books` after the plugin's own
  `unmatched` state was cleared. Queue now empty.

- 2026-11-16: delivery naming pattern fixed. It was
  `<Series/{series}/|Standalone/{authors:first} - |Standalone/><{seriesIndex:fixed2} - >{title}`,
  i.e. every download lands in `Series/<series>/` or `Standalone/`, which breaks
  the flat `<Title - Author>.epub` convention the other 76 files use and that
  `publish.py --kindle` and the KOReader OPDS catalog both depend on. Set to
  `{title} - {authors}` at user level via
  `PUT /api/v1/koreader/file-naming-pattern`.

  The mis-placed `Series/Halo - Forerunner/03.00 - Silentium.epub` was deleted
  along with the empty `Series` tree, and the book is to be re-downloaded so the
  plugin records the flat path itself. Device back to 76 files until then.

- 2026-11-16: B7 implemented. New `BookOrbitClient` (OPDS catalogue + per-book
  `canonicalPercentage`) is additive and unused until configured; the app gained
  a `backend` preference (`cwa` default, `bookorbit`) with its own URL, OPDS
  credentials and API key, and `LibraryActivity` maps BookOrbit books onto
  `CwaBook` so every downstream consumer is untouched. Series comes from the
  catalogue's sort-link title instead of `/ingest/meta`, and progress is fetched
  per device book with 6 threads, a 200-book cap and a 60 s budget, failures
  degrading to "no position".

  `LibraryCache.key()` folds the backend into the hash only for BookOrbit, so
  existing CWA caches and `ReadAlongActivity` keep resolving unchanged.

  Caveat carried forward: `ProgressEntry.percent` is an Integer, so 0.09 %
  renders as 0 % — the same lossiness the CWA path already had, not a
  regression, but the shelf hides anything under 0.5 %.

  Build: `tools/build.sh assembleDebug` green, APK at `build/PageTurner-debug.apk`.

  Re-delivering the library was rejected as the fix: KOReader's
  `statistics.sqlite3` keys books by `md5`, so replacing a file orphans that
  book's reading history — destroying the data the sync exists to move.

  Three manual links were created through the API (`POST
  /api/v1/koreader/unmatched-books/:hash/link`, body `{bookId}`):
  Artemisa -> 9/file 25, Juego de tronos -> 37/file 111, Daemon -> 26/file 77.
  Two entries remain unmatched and are not books: `KOReader Quickstart Guide`
  and a log dump (`Summary of logs/ccdb ...html`). `Halo Silentium` cannot be
  linked — it is not in the library.

  A linked copy with different bytes is `positionCompatible: false`: status,
  rating, reading time and progress-as-percentage sync; highlights and exact
  positions do not.

- 2026-11-16: first sweep after the links: 9 books matched, 1085 reading events
  uploaded (`koreader_page_stats` 8 -> 1091, mostly Daemon at 1079). Artemisa's
  status reached the server as `read`, which is the part that worked.

  The position did not, and the data says why: `koreader_device_progress` for
  Artemisa (file 25) holds `percentage = 0.002079`, `progress = ''` and
  `sync_timestamp` from late October — a stale value with no locator, not a
  100% finish. Books whose bytes match (Hijos de Dune, file 151) carry a real
  xpointer and `chapter_index = 6`. So a linked different-bytes copy moves
  status but not place, exactly as documented.

  "On device" is narrower than "matched": `matchedFileMaps()` needs a stored
  local path, and a match resolved from a link rather than from a scan candidate
  has no `file`, so it never appears in that list. Matched-book count and
  on-device count are therefore different numbers by design.

- 2026-11-16: device-side ceiling confirmed. 80 EPUBs on the device, 80 `.sdr`
  sidecars (28 directories), but KOReader's own message is "4 books need to be
  opened and synced once", and the sweep's candidate list comes only from
  `statistics.sqlite3` (13 rows) and read history. There is no filesystem walk,
  so books never opened by KOReader cannot appear as on-device regardless of
  what is physically there.

  Mechanism confirmed in the plugin source: `CatalogUtil` bounds the not-on-device
  walk to `NOT_ON_DEVICE_SCAN_PAGES = 5` pages of 100 and caps ids at 200, and
  the filter itself is `self:isOnDevice(book)`, which resolves through
  `matchedFileMaps()` — matched books with a stored local path. Nothing in the
  catalog path lists the filesystem, so adding files to the device cannot move
  that number; only fingerprinting them can.

  Verified independently: KOReader's partial MD5 can be reproduced from inside
  the MTP container with `dd` at offsets `0, 1024, 4096, 16384, …` (1024-byte
  reads). The Quickstart file reproduces `f57f1d89…` and Artemisa reproduces
  `7b2ee0de…`, the server's library hash — so true digests are obtainable
  without transferring whole books.

## Next step

B6: add a second KOReader catalog entry, install the BookOrbit plugin, retire
the CWA kosync config. Device-side, user-assisted.
