# CWA ↔ KOReader integration contract

Coordination artifact. **Both sessions must read this before mutating anything.**
It exists because two workstreams change the same device state at the same time.

- Owner of this file: session B (KOReader/CWA integration setup).
- If you need a change in a file owned by the other session, record the
  requirement here instead of editing it.

## Ownership

| Area | Owner | Files |
| --- | --- | --- |
| Collision fixes, plugin behaviour, CWA helpers | session A | `kindle/pageturn.koplugin/**`, `ops/cwa/**`, `docs/protocol.md` |
| Integration setup, device config, this contract | session B | `docs/cwa-integration-contract.md`, `ops/koreader/**` |
| Phone app | session A | separate repository |

Neither session edits the other's files. No `git` history rewriting, no
shared working tree rebases.

## DECIDED: CWA is the authority for reading position

Decided by the user, relayed to both sessions. This is the reference decision;
everything below follows from it.

Consequences, binding on session A:

1. **The phone app reads position from `/ingest/meta`.** `progressJson()` /
   `sidecarPercent()` are no longer an authority. They may remain as a local
   on-device detail, but the app must not use them as the resume source.
2. **The app must never compare the sidecar percent with the CWA position.**
   One authority, one number.
3. **Deletion no longer promises a clean restart.** `removeBook()` currently
   says "a re-download starts clean". Under CWA authority that intent is
   wrong: CWA keys progress on a content-derived checksum, so re-downloading
   the same file legitimately restores position. Correct the comment; do not
   add code to invalidate the CWA record.
4. **Sync ordering contract:** KOReader pulls from CWA on open, silently.
   The phone must read `status` only after the pull has settled, otherwise it
   observes the pre-pull page. Any `open` handler should assume position may
   change under it once.

## SUPERSEDED 2026-11-16: BookOrbit is the reading authority

The decision above is no longer in force. Reading position, status, ratings,
highlights and reading time now belong to **BookOrbit**, which runs as a
separate stack beside CWA on the same host and reads the Calibre library
read-only. CWA keeps ownership of the files: ingest, conversion, metadata
write-through and `calibredb`.

This was a user decision, taken once BookOrbit's KOReader plugin was verified
end to end over the public edge. Consequences, binding on both sessions:

1. **The phone app may no longer read `/ingest/meta` as the resume authority.**
   `position` in that payload comes from CWA's `kosync_progress`, which stopped
   being written when KOReader moved to BookOrbit. It is frozen at cutover, not
   slowly going stale. The field may still be used for series and publication
   date, which CWA still owns.
2. **Exactly one sync plugin runs on the device.** CWA's `cwasync` and the stock
   `kosync` are both disabled in `plugins_disabled`; BookOrbit's plugin is the
   only one. Do not re-enable either without disabling the other first.
3. **Progress lives behind BookOrbit's API.** `GET /api/v1/koreader/books/:id/progress`
   answers for a user-scoped API key; the plugin catalog endpoints under
   `/plugin/*` require KOReader credentials instead and are not a substitute.
4. **Delivery naming matters.** The KOReader delivery pattern is
   `{title} - {authors}`, matching Calibre's on-disk `<Title - Author>.epub`.
   Any other pattern breaks the `/documents/Calibre/<server filename>`
   convergence this contract relies on, and therefore `publish.py --kindle`.
5. **CWA's KOReader hash is no longer the identifier that matters.** BookOrbit
   matches on KOReader's partial MD5, but its own hash history and manual links
   take precedence. Files delivered through BookOrbit self-register; files that
   arrived by other means may never match.

Implementation record: `odd/tasks/bookorbit-frontend.md`.
Deployment: `ops/bookorbit/`, device cutover: `ops/koreader/bookorbit-cutover.md`.

## Verified facts (2026-10-31, session B)

Public edge, `books.saulhdz.dev` → Cloudflare tunnel → `cwa-public-proxy`
(caddy, container port 8080) → `calibre-web-automated:8083`:

| Path | Result | Note |
| --- | --- | --- |
| `/` | 404 | caddy `respond "Not found" 404` |
| `/opds` and `/opds/` | 200 `application/atom+xml`, 16 entries | trailing slash not required here |
| `/kosync` | 200 | plugin page |
| `/kosync/users/auth` GET | 401 | KOSync **enabled** (503 = disabled) |
| `/kosync/syncs/progress/<doc>` GET | 400 | enabled; missing auth headers |
| `/ingest` | 403 | Cloudflare Access service token required |

KOSync API shape in this CWA build (`cps/progress_syncing/protocols/kosync.py`):

- `GET /kosync/users/auth`
- `GET /kosync/syncs/progress/<document>`
- `PUT /kosync/syncs/progress`

Note: `POST` to these returns 405. The link to `/static/koplugin.zip` on the
`/kosync` page **404s** in this build, so CWA's bundled plugin cannot be
installed; the stock KOReader `kosync.koplugin` speaks the same protocol and is
what is configured below.

Other topology facts:

- CWA container is bound to the **Tailscale** IP only (`100.116.207.4:8083`).
  `192.168.1.147:8083` is **unreachable**.
- caddy listens on `127.0.0.1:8080` on the host; the public path exists only
  through the Cloudflare tunnel.
- MTP is exclusive: only one process may claim the Kindle. Check for a held
  `jmtpfs` before mounting, or a concurrent session's run will be broken.
- The Kindle is MTP-only. Firmware 5.19.6, Véra jailbreak, KOReader installed.

## Interfaces both sides depend on

**Canonical book path.** PageTurn `fetchBook` writes:

```
/mnt/us/documents/Calibre/<filename>
```

Contract: canonical folder is `/documents/Calibre/` and the canonical filename
is the **server filename** from the CWA OPDS entry. PageTurn's `fetchBook`
takes the filename from its caller, so **the phone app must pass the server
filename** for convergence to hold.

## Session B status

Applied and verified by re-reading from a fresh mount (not the mount cache):

- `koreader/settings/opds.lua`
  - `cwa` catalog gained `raw_names = true` → "Use server filenames"
  - `sync_dir`: `/mnt/us/documents` → `/mnt/us/documents/Calibre`
  - backup: `opds.lua.bak`
- `koreader/settings/kosync.lua` created:
  - `custom_server = https://books.saulhdz.dev/kosync`
  - `auto_sync = true`, `sync_forward = 2` (SILENT), `sync_backward = 3` (DISABLE)
  - `checksum_method = 0` (BINARY, matches CWA's partial-MD5), `send_metadata = false`

Remaining device-side step, requires the user (password entry):

- KOReader → Progress Sync → Register/Login with the CWA account. Until then
  `username`/`userkey` are unset and sync is inert.

Caveat: if KOReader was running when these files were written, it may save its
in-memory settings over them on exit. Fully exit and reopen KOReader, then
confirm `custom_server` and the OPDS download folder survived.

## Open item

**D4 — `/kosync` exposure.** Publicly reachable with only KOSync's own login.
A Cloudflare Access rule is **not viable**: KOReader cannot send Access
service-token headers, so protecting the path that way breaks the client.
Viable mitigations: a dedicated non-admin CWA user for OPDS/KOSync with a
strong unique password, plus rate limiting at caddy.

## Security finding requiring action

`koreader/settings/opds.lua` stores the CWA credential in plaintext, and it is
the `saul` account — apparently the admin identity — used against a
publicly-reachable endpoint. Rotate that password and create a dedicated
non-admin user for OPDS/KOSync.
