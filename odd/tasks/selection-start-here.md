# Feature: start from a selected passage

## Objective

Select text on the Kindle, tap **Start audiobook here**, and have playback jump
to that passage.

## Why

It is the inverse of the hard problem we already solved. Locating a position from
text is exactly what the resume fix and auto re-anchoring do; this just lets the
reader *choose* the anchor instead of inferring it. It also repairs the case
where a résumé guess or a long drift leaves the audio far from the page, without
touching the ±10 drift window.

## Feasibility: verified

KOReader plugins can add an entry to the text-selection dialog:

```lua
self.ui.highlight:addToHighlightDialog("13_start_here", function(this)
    return {
        text = _("Start audiobook here"),
        callback = function()
            this:highlightFromHoldPos()
            -- this.selected_text.pos0, .pos1, .text are available
        end,
    }
end)
```

`plugins/qrclipboard.koplugin/main.lua` uses this exact pattern in upstream
KOReader, so this is a supported extension point rather than a private hack.
Text and XPointers are both available; XPointers disambiguate better than text.

## Design

- **Return channel.** The app is currently only a client. Add a listener socket:
  the app sends `listen <port>` when a session starts, the plugin stores that
  address, and on selection pushes one datagram:
  `seek {"page":343,"pos0":"...","pos1":"...","text":"Llámame Barry"}`.
  Unauthenticated by default, signed when a key exists (feature 9 envelope).
- **Locate.** Reuse the global text search from the resume fix, with the
  XPointer positions as a tie-break when present.
- **Disambiguate.** A two-word selection matches many places. Prefer the match
  nearest the current audio unit, require a minimum of ~20 characters, and
  expand a short selection to its sentence before searching.
- **Act.** Seek to the matched unit and start playing; if already playing, keep
  playing from there. Show what matched, so a wrong jump is visible rather than
  mysterious.
- **Failure is visible.** No match, Kindle not paired, or no phone address known
  produces a message on the Kindle (`InfoMessage`) and no audio change.

## Constraints

- No new dependencies.
- The listener lives only while a read-along session is open; no always-on port.
- One datagram, no retries: a lost seek is a tap away from being repeated.

## Acceptance

- Real device: select a phrase mid-page, tap the entry, audio jumps to that
  sentence and the page stays put.
- Selecting a phrase that appears twice lands on the nearer occurrence.
- With the phone app closed, the Kindle shows a message instead of hanging.

## Checks

Plugin harness, `tools/build.sh`, emulator with `mock_kindle.py`, then device.

## Forecast

~250 authored lines across the plugin, protocol, and the read-along transport.
