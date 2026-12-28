# PageTurner UDP protocol

Plain text, UDP, no framing, LAN only. One port, one plugin, one listener for
the whole KOReader session. Commands can be HMAC-authenticated after pairing;
see [Authentication](#authentication-optional).

Default port **9099**.

| Request | Response | Meaning |
|---|---|---|
| `ping` | `pong` | discovery and liveness check |
| `next` | `ok` / `error: no document` | advance one page |
| `prev` | `ok` / `error: no document` | go back one page |
| `ok` | `ok` | no-op, connectivity check |
| `status` | JSON | reading state, battery, frontlight, screen |
| `text` | JSON | the text of the page on screen, for read-along |
| `listen <port>` | `ok: listening` / `error: <reason>` | where selection jumps and playback controls are pushed |
| `list` | JSON | up to 20 recent books (reading history) |
| `ls [path]` | JSON | installed documents under `/mnt/us` |
| `open <path>` | `ok:<api>` / `error: <reason>` | open a book by absolute path |
| `shots` | JSON | screenshots in the screenshot directory |
| `share <name\|last>` | `ok: <name>` / `error: <reason>` | upload one screenshot to the lab |
| `diag` | JSON | which UI APIs exist on this build |
| `help` | command summary | |

Trailing whitespace is stripped, so `echo next | nc -u host 9099` works.

## Discovery

A client sweeps the /24 by sending `ping` to every host on port 9099 and
collecting `pong` replies.

## Authentication (optional)

Pairing gives the phone and the plugin a 32-byte shared key. After that a
request may carry a counter and an HMAC-SHA256 over the command:

```
pt1 <counter> <64 hex chars of MAC> <command>
```

The MAC is computed over the UTF-8 bytes of

```
pt1
<counter>
<command>
```

Version, counter and command are all covered. The counter is inside the MAC so
it cannot be edited to slip past the replay window, and the version is inside
it so a future format cannot be replayed as this one.

The plugin replies `error: auth failed`, `error: auth replay`,
`error: auth required`, `error: not paired` or `error: auth malformed` and does
not execute the payload. The app turns any of those into
**"Kindle rejected the command — re-pair"** and stops its page, re-anchor and
heartbeat loops instead of retrying.

### Pairing

The app generates the key and sends one unauthenticated message:

```
pair pt1 <64 hex chars>
```

This first message cannot be authenticated, because there is no shared key yet.
The plugin accepts it **only while it stores no key**, so it can establish the
first pairing but cannot silently replace an existing one. That leaves a race
during the very first pairing on a shared LAN: an attacker present at that
moment could pair instead of the phone. On a home reading device that is an
acceptable tradeoff; the alternative is typing a 64-character secret on a
Kindle keyboard, which is the friction this flow exists to remove. The app
reports whether the plugin accepted the message.

Re-pairing after a plugin reset works because the reset leaves no key. If the
plugin still has a key, the PageTurn menu entry **"Paired phone (xxxxxxxx) —
tap to forget"** clears it, and the app's **Pair this phone** button sends a new
one. The same screen also has **Forget key on this phone** for the opposite
case.

### Replay window

Counters are decimal and monotonic per source host. The plugin keeps a 64-wide
sliding window: a datagram that overtook a newer one is accepted once, while a
counter already seen or older than the window is `error: auth replay`. Replay
is bounded by counter, not by timestamp, because the Kindle clock drifts and is
often wrong after a suspend.

The high-water mark is written to settings every 32 accepted counters and on
plugin stop. After a plugin crash at most that gap of recent datagrams could be
replayed before the persisted mark is passed again; the window still rejects
anything already seen in the new process. This is a deliberate compromise
between flash writes on the poll loop and reboot protection.

### Strict mode and rollout

Settings in `G_reader_settings`:

| Key | Meaning |
|---|---|
| `pageturn_udp_key` | 64 hex characters, the pairing key |
| `pageturn_udp_strict` | refuse unsigned datagrams when a key exists |
| `pageturn_udp_counter` | persisted high-water mark |
| `pageturn_udp_push_counter` | counter of the last selection or playback push to the phone |

Strict mode is **off by default**, including after pairing. With a key and
strict off, a signed packet is verified and an unsigned one is logged as
`unsigned command honoured (strict off)` and still executed. That is what keeps
a half-upgraded pair working: the new phone signs, an old phone keeps turning
pages, and the log says which is which. Turning **Require signed commands** on
in the PageTurn menu makes the plugin reject unsigned requests with
`error: auth required`.

A packet that starts with `pt1` but does not parse is never treated as a plain
command; it is `error: auth malformed`.

### Replies

Replies stay plain text. They carry no authority: a forged reply can mislead
the phone but cannot turn a page on the Kindle. Signing replies would need a
second direction of state and a second replay window, and would not change what
the device accepts.

The key and counter live in `G_reader_settings`, which is the same trust domain
as the plugin itself: anyone who can read that file already controls KOReader on
the device. The key is not the `pageturn_share_token` used for screenshot
uploads. That token authenticates an HTTPS upload to the lab and has nothing to
do with UDP; the two are deliberately separate secrets.

`diag` reports `"auth":"paired"|"unpaired"`, `"strict":true|false` and
`"auth_counter":<n>` so a device can be checked without a cable.

## `status`

```json
{"in_book":true,"book":"/mnt/us/documents/Calibre/x.epub",
 "title":"The Book","page":42,"pages":310,"percent":13,
 "battery":69,"charging":false,"light":0,"screen":"awake",
 "version":"2026-11-08-udauth1"}
```

`in_book` is false and `book` empty when nothing is open. `battery` and `light`
are `-1` when the device cannot report them. `charging` means external power:
actively charging or already full. `title` is the document metadata title,
falling back to the file name. `version` is the plugin build, so a client can
tell a heartbeat-capable plugin from an older one without a second request.

`screen` is `"awake"` or `"sleeping"`, read from KOReader's
`Device.screen_saver_mode` (the flag `Screensaver:show()`, `Screensaver:close()`
and the Kindle's `intoScreenSaver`/`outofScreenSaver` maintain). It is only
observable in the window between the screensaver appearing and the device
actually suspending — 15 seconds by default on a Kindle. Once the device is
suspended, KOReader and this listener are suspended with it, so a sleeping
Kindle is also a silent Kindle. A client must therefore treat a `status`
timeout as *no information*: it cannot tell sleep from a lost datagram, and
only an explicit `"sleeping"` reply is a sleep signal. An old plugin omits
`screen` entirely, which is neither state.

The battery read is cached for 60 seconds inside KOReader's `BasePowerD`, so a
slow heartbeat does not touch the battery gauge on every request; the page
number is a cheap in-memory read.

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

## Selection jumps and phone playback (`listen`, `seek`, `media`)

Every other command has the phone as the client. These pushes invert that.
While a Read along screen is open, the app binds a UDP listener (port **9190**)
and sends:

```
listen 9190
```

The plugin records the sender's IP and that port. When the reader selects text
on the Kindle and taps **Start audiobook here**, the plugin pushes one datagram
to that address:

```
seek {"page":343,"pos0":"/body/DocFragment[18]/body/p[5]/text().0",
      "pos1":"/body/DocFragment[18]/body/p[5]/text().1",
      "text":"Llámame Barry"}
```

Rules, all of them deliberate:

- The address comes from the datagram itself; only the port is taken from the
  argument and range-checked. One peer, replaced by the next session.
- A selection shorter than roughly 20 characters is widened to its sentence
  with `extendXPointersToSentenceSegment` before it is sent: two words occur too
  often to place, and the sentence is what the reader meant.
- `pos0`/`pos1` are the selection's XPointers. The app uses the page they
  identify as the tie-break when it already holds that page's unit range;
  otherwise it prefers the occurrence nearest the unit being spoken.
- One datagram, no retry and no acknowledgement: a lost seek is one tap away.
- When a key is paired the push is signed with the same `pt1` envelope as a
  command, using its own counter (`pageturn_udp_push_counter`, persisted on
  every push). The phone verifies it and drops unsigned, mis-signed and
  replayed pushes exactly as the plugin does. Unpaired, the push is plain text.
- Every failure is visible: no registered phone, no book open or a send error
  shows an `InfoMessage` on the Kindle and nothing else happens.
- The app accepts a match only at or above the shared 0.70 confidence floor.
  A miss changes no audio and is logged at `PageTurner/media`.

### Phone playback

The plugin registers two actions with KOReader's Dispatcher, so they appear in
the native gesture manager:

- **Play phone audio** sends `media play`.
- **Pause phone audio** sends `media pause`.

They use the learned `listen` peer, the same signed envelope when paired, and
the same no-retry rule as a selection jump. They are explicit actions rather
than a toggle: if a datagram is lost, the next gesture still names the intended
state instead of inverting an unknown one. The phone routes both through the
same transport methods as its on-screen controls, so the asleep-Kindle and
disabled-player guards still apply.

`listen` is an ordinary command, so it is signed when the phone is paired. An
old plugin answers `error: unknown command`; the app logs it and the device
still shows its "not registered" message on a tap.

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

## `shots` and `share`

Screenshots go Kindle -> lab -> phone, with the phone reading an index rather
than guessing URLs. The directory is resolved exactly as KOReader's
`frontend/ui/widget/screenshoter.lua` does:

1. `G_reader_settings:readSetting("screenshot_dir")`, trailing slash trimmed;
2. otherwise `DataStorage:getFullDataDir() .. "/screenshots"`, which is
   `/mnt/us/koreader/screenshots` on a Kindle.

The screenshoter also creates a configured directory when it is missing; a
read-only command does not, so a stale setting lists as empty instead of being
repaired behind the reader's back.

`shots` is a JSON array, newest first:

```json
[{"name":"Screenshot_2026-11-02_213000.png","bytes":3216}]
```

`share <name>` uploads one file from that directory; `share last` picks the
newest. Replies are `ok: <name>` or `error: <reason>`. Names are accepted only
as a single path segment ending in `.png` with the same character set the lab
receiver accepts; anything else (`../x.png`, `a.txt`, a colon) is refused
instead of being renamed, so a typo cannot upload the wrong file. Missing files,
an unset token and an unset host all produce an error reply rather than a raise.

Settings, stored in `G_reader_settings` next to the other PageTurn keys:

| Key | Meaning |
|---|---|
| `pageturn_share_token` | shared token sent as `X-PageTurn-Token` |
| `pageturn_share_url` | optional base, e.g. `https://books.example.dev` |
| `cwasync.server` | fallback base when `pageturn_share_url` is unset |

Both are editable from the plugin menu (PageTurn -> Screenshot upload), so the
device does not need a cable just to set a token.

### Why a shared token, and why reads are public

The plugin has **no Cloudflare Access credentials**. Putting a service token on
the Kindle would give anyone with filesystem access a way into the whole
`/ingest` tree, which is a much larger surface than screenshots. `/shots*` is
therefore a separate route:

- `POST /shots` requires `X-PageTurn-Token`, compared in constant time by the
  lab receiver; a missing or wrong token is `401`.
- `GET /shots/index.json` and `GET /shots/<name>` are public, because the phone
  fetches them through the public host with no Access headers and has no token
  of its own.

The tradeoff stated plainly: anyone who can reach the host can list and
download the screenshots; only writes are gated. The route is published only
through the Cloudflare tunnel, never bound publicly on the lab. Details and
deployment live in `ops/shots/README.md`.

### Upload is synchronous

`share` reads the PNG and sends it in one request from the poll loop, exactly
like `fetch` already downloads a book there. A Kindle screenshot is a few
hundred KB, and a coroutine would hide failures that are easier to see in a
single reply. While the request is in flight, the UDP poll pauses; the reply
arrives when it finishes.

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
`main.lua` loads its sibling `udauth.lua` (the HMAC and replay window), so both
files are part of the plugin; copying only `main.lua` leaves it unable to load.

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

By default there is none on the UDP side: anyone on the LAN can turn pages,
open a book, or list the library, and there is no pairing. Acceptable for a
reading device on a home network; do not expose port 9099 to the internet.

Pairing plus strict mode closes that: every request must then carry a valid
HMAC and a counter newer than the plugin's window, so a second machine cannot
forge a command or replay a captured one. The limits are stated above: the
first pairing message is unauthenticated by nature, replies are not signed, and
the replay high-water mark is persisted in batches.

The screenshot upload is the one command that leaves the LAN. It is HTTPS with
a shared token over the public host, as described under `share` above; the
token is a write-only secret and screenshots are readable by anyone who
reaches that host.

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

