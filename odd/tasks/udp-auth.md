# Feature: authenticated page turns

## Objective

Stop anyone on the LAN from driving the Kindle.

## Why

Every command — page turn, text request, screenshot — is a plain UDP datagram
with no authentication. The Kindle accepts whatever arrives. The app and plugin
already share a pairing step, so there is somewhere to put a secret.

## Design

- Pairing establishes a shared key once (the existing setup screen already
  exchanges addresses; it can exchange a random token at the same time).
- Every datagram carries a monotonic counter and an HMAC-SHA256 over the
  payload; the plugin drops anything unsigned or older than a small window.
- Replay protection by counter, not by timestamp, because the Kindle clock drifts.

## Constraints

- No new dependency: `javax.crypto` on the app side, Lua hashing inside the
  plugin, or a plain keyed hash implemented there if the plugin has no HMAC.
- Backward compatible during rollout: a plugin without auth still works until
  the user enables strict mode.
- Failure must be visible ("Kindle rejected the command — re-pair"), never a
  silent no-op.

## Acceptance

- A forged datagram from a second machine is ignored; a legitimate one works.
- Replaying a captured datagram does nothing.
- Re-pairing after a plugin reset reaches a working state in one screen.

## Checks

`tools/build.sh`, emulator with a scripted plugin, then device.

## Forecast

~150 authored lines across `main.lua`, `Protocol`, and the setup flow.
