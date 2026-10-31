# PageTurner UDP protocol

Plain text, UDP, default port **9099**. No framing, no auth, LAN only.

| Request | Response | Meaning |
|---|---|---|
| `ping` | `pong` | discovery and liveness check |
| `next` | `ok` | advance one page |
| `prev` | `ok` | go back one page |
| `ok` | `ok` | no-op, connectivity check |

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

## Security

None. Anyone on the LAN can turn pages, and there is no pairing. Acceptable for
a reading device on a home network; do not expose port 9099 to the internet.
