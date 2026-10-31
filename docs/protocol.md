# PageTurner UDP protocol

Plain text, UDP, no framing, no auth, LAN only. Two ports, two plugins, two
lifecycles.

## Port 9099 — page turning (document scope)

Handled by `kindle/pageturn.koplugin/`. Only listens while a document is open.

| Request | Response | Meaning |
|---|---|---|
| `ping` | `pong` | discovery and liveness check |
| `next` | `ok` | advance one page |
| `prev` | `ok` | go back one page |
| `ok` | `ok` | no-op, connectivity check |

## Port 9098 — library control (global scope)

Handled by `kindle/pageturnctl.koplugin/`. Lives in the file browser too, so it
answers with no book open.

| Request | Response | Meaning |
|---|---|---|
| `ping` | `pong` | liveness check |
| `diag` | JSON | which UI APIs are present on this build |
| `status` | JSON | reading state, battery, frontlight |
| `list` | JSON | up to 20 recent books |
| `open <path>` | `ok:<api>` / `error: <reason>` | open a book by absolute path |
| `help` | command summary | |

`status`:

```json
{"in_book":true,"book":"/mnt/us/documents/Calibre/x.epub",
 "page":42,"pages":310,"percent":13,"battery":69,"light":0}
```

`in_book` is false and `book` empty when nothing is open; `battery` and `light`
are `-1` when the device cannot report them.

`list`:

```json
[{"name":"x.epub","file":"/mnt/us/documents/Calibre/x.epub"}]
```

`open` replies `ok:<api>` naming the API that worked (`switchDocument` or
`openFile`) so a failure can be diagnosed without a cable.

Every handler is `pcall`-wrapped: a probe that fails returns a value, it does
not take KOReader down.

Trailing whitespace is stripped by the server, so `echo next | nc -u host 9099`
works without trimming.

## Discovery

A client sweeps the /24 by sending `ping` to every host on port 9099 and
collecting `pong` replies. A Kindle that is asleep, or whose book has been
closed, will not answer — the plugin only listens while a document is open and
autostart is enabled.

## Server side

`kindle/pageturn.koplugin/` — a KOReader document-only plugin. It binds the UDP
port on plugin start and releases it on document close. Turning a page is
`Event:new("GotoViewRel", ±1)`, the same event the autoturn plugin uses.

`kindle/pageturnctl.koplugin/` — a global plugin (`is_doc_only = false`). The
file manager and the reader each instantiate it, but only one may hold the
socket, so the binding is module-level and the first instance to start owns it.
Reading state comes from `ReaderUI.instance`, which only exists while a book is
open.

## Security

None. Anyone on the LAN can turn pages or open a book, and there is no pairing.
Acceptable for a reading device on a home network; do not expose ports 9098 or
9099 to the internet.
