# Feature: Kindle heartbeat

## Objective

Know the Kindle's state — page, battery, sleep — instead of inferring it from
timeouts.

## Why

Today an unreachable Kindle looks identical to a sleeping one. The app retries,
the user waits, and the failure is discovered later as a missed page. A periodic
status line turns that into a state machine: pause cleanly, resume on wake.

## Design

- Plugin answers a `status` request with page number, battery percentage,
  charging flag, screen state, document title, and plugin version.
- The app polls it on a slow cadence (tens of seconds), separate from page
  polls, and stops polling entirely while playback is paused.
- On sleep, pause playback and show "Kindle asleep — page turns paused". On wake,
  re-anchor before resuming (feature 3 makes this safe).

## Constraints

- One small UDP round trip; no new port.
- The plugin must answer from cached values where reading them is expensive.
- Old plugin versions return nothing: the app must degrade to today's behaviour
  rather than erroring.

## Acceptance

- Emulator against a scripted plugin: sleep, wake, low battery.
- Phone + Kindle: open and close the cover mid-chapter; playback pauses and
  resumes without a lost page.

## Checks

`tools/build.sh`, emulator, then device.

## Forecast

~150 authored lines across `main.lua` and the app's transport.
