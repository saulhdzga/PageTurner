# PageTurner

Remote page turning for KOReader on a Kindle, driven from an Android phone and
(eventually) a Xiaomi Smart Band.

## Why this shape

The Kindle cannot act as a USB host and has no Bluetooth radio, so a phone
cannot present itself as an HID keyboard and a band cannot pair with it.
Everything therefore travels over **UDP on the local network**, consumed by a
small KOReader plugin running on the device.

```
Mi Band 10 ──BLE──▶ phone (bridge) ──UDP──▶ Kindle (KOReader plugin)
                        │
                   manual buttons ──UDP──▶
```

## Modules

| Module | What it is |
|---|---|
| `core/` | UDP protocol, discovery sweep, shared constants. No Android UI. |
| `app/` | Phone remote: scan for the Kindle, next/prev buttons. |
| `band/` | Placeholder: BLE bridge for the Mi Band. Not implemented. |
| `ops/audiobook/` | EPUB -> audiobook generator (Piper / Edge) with per-sentence timings, and the publisher the phone downloads from. |
| `tools/` | Build helpers. |

## Protocol

See [`docs/protocol.md`](docs/protocol.md). Short version — plain-text UDP on
port **9099**:

| Packet | Response | Effect |
|---|---|---|
| `ping` | `pong` | discovery / liveness |
| `next` | `ok` | next page |
| `prev` | `ok` | previous page |

The Kindle plugin (`pageturn.koplugin`) is the server side. It lives in
`kindle/` here for reference; the copy that actually runs is installed on the
device at `koreader/plugins/pageturn.koplugin`.

## Build

Building requires x86_64 — Google's Android build-tools have no ARM64 Linux
binaries, and the development machine here is Snapdragon/ARM64. The build
therefore runs in a container on the lab:

```bash
tools/build.sh          # rsync to lab, build in Docker, pull APK back
```

Output lands in `build/PageTurner-debug.apk`.

## Install

```bash
adb install -r build/PageTurner-debug.apk
```

## Status

- [x] KOReader plugin: `next` / `prev` / `ping`, verified on device
- [x] Web remote (lab relay) — `apps/web/` prototype, works
- [x] Android remote app: page turns, CWA library, download-on-demand
      audiobooks, and read-along playback synced to the page on screen
- [x] Screenshot sharing: Kindle -> lab (`/shots`) -> phone
- [ ] Mi Band bridge
