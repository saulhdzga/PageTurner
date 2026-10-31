# band/ — Mi Band bridge

Goal: turn a Xiaomi Smart Band 10 into the physical page-turner, with the phone
as the relay.

## Why the phone has to be in the middle

The Kindle has no Bluetooth radio and cannot be a USB host, so the band cannot
talk to it directly. Something on the phone receives the band event and forwards
it as a UDP packet.

## What does NOT work

- **Gadgetbridge** — verified against `DeviceType.java` in master: the enum stops
  at `MIBAND9PRO`. There is no `MIBAND10`.
- **Custom firmware / apps on the band** — Xiaomi publishes no SDK for the Smart
  Band line and the firmware is signed. Watch faces (`.bin`) are display
  resources, not programs: they cannot run logic or emit events.
- **Zepp OS** — that is Amazfit (Zepp Health), a different product line.

## What DOES work

**Notify for Xiaomi** (`com.mc.xiaomi1`, OneZeroBit) explicitly supports
Mi Band 10 and offers *"Smartwatch button custom actions: … tasker, IFTTT,
selfie, voice assistant, Alexa, HTTP request"*.

That means the band button can fire an HTTP request, which is enough:

```
Mi Band 10 button
   └─▶ Notify for Xiaomi (HTTP request action)
         └─▶ lab relay  http://<lab>:8090/cmd?ip=<kindle>&cmd=next
               └─▶ UDP :9099 ─▶ KOReader pageturn.koplugin
```

The relay is `apps/web/pageturn-web.py`, already running on the lab.

### Configuration

Two actions, one per direction:

| Button action | URL |
|---|---|
| next | `http://<lab-ip>:8090/cmd?ip=<kindle-ip>&cmd=next` |
| prev | `http://<lab-ip>:8090/cmd?ip=<kindle-ip>&cmd=prev` |

### Caveats

- The relay is a dependency: if the lab is down, the band stops working. Moving
  the HTTP endpoint into the KOReader plugin would remove it.
- The Kindle IP is embedded in the URL, so a DHCP lease change breaks it. Set a
  reservation.
- The Kindle only listens while a document is open and the plugin is started
  (enable autostart).

## Status

Not implemented as a module — the working path needs no Android code at all,
just configuration inside Notify for Xiaomi.
