# PageTurner UDP protocol

Plain text, UDP, no framing, no auth, LAN only. One port, one plugin, one
listener for the whole KOReader session.

Default port **9099**.

| Request | Response | Meaning |
|---|---|---|
| `ping` | `pong` | discovery and liveness check |
| `next` | `ok` / `error: no document` | advance one page |
| `prev` | `ok` / `error: no document` | go back one page |
| `ok` | `ok` | no-op, connectivity check |
| `status` | JSON | reading state, battery, frontlight |
| `text` | JSON | the text of the page on screen, for read-along |
| `list` | JSON | up to 20 recent books (reading history) |
| `ls [path]` | JSON | installed documents under `/mnt/us` |
| `open <path>` | `ok:<api>` / `error: <reason>` | open a book by absolute path |
| `diag` | JSON | which UI APIs exist on this build |
| `help` | command summary | |

Trailing whitespace is stripped, so `echo next | nc -u host 9099` works.

## Discovery

A client sweeps the /24 by sending `ping` to every host on port 9099 and
collecting `pong` replies.

## `status`

```json
{"in_book":true,"book":"/mnt/us/documents/Calibre/x.epub",
 "page":42,"pages":310,"percent":13,"battery":69,"light":0}
```

`in_book` is false and `book` empty when nothing is open. `battery` and `light`
are `-1` when the device cannot report them.

## `text`

```json
{"page":138,"pages":773,"chars":1109,
 "pos0":"/body/DocFragment[18]/body/h2/text().0",
 "pos1":"/body/DocFragment[18]/body/p[5]/text().0",
 "text":"Capítulo 11: La voz ..."}
```

The words the reader is looking at, for audio that follows the page. Two
details matter and both were measured on the device, not assumed:

- `Document:getPageText(pageno)` is the PDF/DjVu path; it opens a page tile and
  returns nothing for a crengine EPUB. A rolling document is read through its
  page xpointers instead: the span from `getPageXPointer(page)` to
  `getPageXPointer(page + 1)`.
- The last page has no next-page xpointer, so it falls back to a screen-space
  selection over the view's `dimen`. Note the opposite polarity of the two APIs:
  `getTextFromPositions(..., true)` means *do not* draw the selection, while
  `getTextFromXPointers(..., true)` means *do* draw it.

Control characters are replaced with spaces, so the reply is single-line JSON.

## Progress authority (decision D1)

CWA's database is canonical for reading position, because KOSync writes KOReader
positions into it. `/ingest/meta` serves that value as `position` (percent).

Consequences, and they are deliberate:

- The sidecar-derived `progress` command is **device-local and advisory**. It is
  not the resume authority and the app must not use it for that.
- The app reads `/ingest/meta` and does **not** compare the two values. One
  authority, one number.
- `position_raw` is exposed because CWA's `percentage` column is not
  consistently scaled: KOReader pushes a 0..1 fraction, while at least one
  writer stored a percentage (6.94). The service normalises anything above 1.5
  as a percentage and everything else as a fraction.

## `list` vs `ls`

These answer different questions and are not interchangeable:

- `list` is **reading history** — what was opened, most recent first.
- `ls` is **what is installed** — a filesystem walk of `/mnt/us/documents`,
  filtered to ebook extensions, capped at 250 entries.

A client asking "is this book on the device?" wants `ls`. Asking "what was I
reading?" wants `list`.

## `fetch` and the canonical filename

`fetch <url>|<fallback-name>` asks the Kindle to download a book from CWA.

Naming rule, which both writers must follow or the same book lands twice:

- destination folder is always `/mnt/us/documents/Calibre/`
- the filename is the **server filename** from the download's
  `Content-Disposition` header (RFC 5987 `filename*=` form is decoded)
- the caller-supplied name is only a fallback, used when the server sends no
  disposition header

KOReader's own OPDS plugin writes into the same folder, so it must be
configured with "Use server filenames" on; otherwise it derives a name from the
title and the two writers disagree.

The request follows CWA's 302 with LuaSocket's own redirect handling in a single
pass and buffers the body in memory: an EPUB is a few megabytes, and the earlier
streaming version failed silently because the sink closed the file handle.

## `open`

Replies `ok:<api>` naming the API that worked (`switchDocument` or `openFile`),
so a failure can be diagnosed from the reply without a cable. Paths are
absolute and must already exist on the device; delivery is CWA's job.

## Idle and sleep

A page turn arrives on a UDP socket, so KOReader's idle timers never see it.
`next` and `prev` therefore fire `InputEvent` on `UIManager.event_hook` after a
successful turn. That is the same signal `UIManager:handleInput` dispatches
before every real input batch, and what its own `httpinspector` returns for the
same reason ("reset any standby/suspend timer"), so `AutoSuspend` — and
`AutoDim` / `AutoTurn` when installed — treat the turn as user activity and
restart their timers. Without it the device suspends mid-book on the configured
timeout, 15 minutes by default.

Deliberately not covered: `status`, `list`, `ls`, `ping` and friends. Those are
telemetry, and a phone polling them must not hold the device awake all night.
Only a command that means someone is actually reading resets the timer, and only
when it succeeded: a `next` with no document open is not evidence of a reader.

The hook is probed, not assumed. `diag` reports `"input_hook":true|false`, so a
KOReader build without it degrades to the old behaviour instead of raising. It
also reports the state `AutoSuspend` consults before it suspends — `charging`,
`can_suspend`, `suspend_timeout`, `pause_auto_suspend`, `keepalive` and the
number of `InputEvent` subscribers — because every one of those produces the
same symptom ("it did not sleep when it should have") and none is visible from
the protocol otherwise.

A charging device never auto-suspends: `AutoSuspend:_schedule` re-arms the full
timeout on every check while `isCharging() and not isCharged()`, so a Kindle on
USB proves nothing about sleep behavior in either direction.

Once the screensaver is up nothing can be done from the plugin: KOReader is
suspended and the listener with it. The fix is to never get there.

## Server side

`kindle/pageturn.koplugin/` — a single global plugin (`is_doc_only = false`).

It was previously two plugins: a document-scoped page turner on 9099 and a
global controller on 9098. They were merged because the document-scoped one
bound and released its socket on every document open, which races
"address already in use", and because two sockets meant two lifecycles to
reason about for one device.

Consequences of being global:

- The socket binds once at startup. It does not follow document lifecycle.
- Page turns must resolve the reader explicitly (`ReaderUI.instance`) instead
  of relying on `self.ui`, which is the file manager when no book is open.
- The file manager and the reader each instantiate the plugin, so the socket
  binding is module-level; the first instance to start owns it.

Anything scheduled on `UIManager` is top-level code: the poll tick is
`pcall`-wrapped and holds no closure over mutable state. An uncaught error
there terminates KOReader (this happened; see the task doc).

## Security

None. Anyone on the LAN can turn pages, open a book, or list the library, and
there is no pairing. Acceptable for a reading device on a home network; do not
expose port 9099 to the internet.

## Datagram size (important when testing)

`ls` over a full library is ~10 KB, which fragments into roughly eight UDP
packets. Fragmented UDP is dropped by some paths — notably Windows' NAT for
WSL — so a client behind one of those will see the request time out while the
plugin is perfectly healthy.

This cost several debugging cycles: small replies (a one-file directory) went
through and library-sized ones did not, which looked exactly like a slow
filesystem walk. Two variables were moving together.

Rules of thumb:

- Test the plugin from a host on the same LAN as the Kindle, not through WSL.
- If a large reply times out while `ping` still answers, suspect the path, not
  the plugin: `ping` afterwards proves the poll loop never blocked.
- The plugin answers `ping` immediately even when a reply is being lost, so
  responsiveness alone is not proof that a large command worked.

