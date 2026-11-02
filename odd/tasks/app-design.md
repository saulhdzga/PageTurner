# Feature: app design pass

## Objective

Replace the accidental visual language ("every control is the same flat grey
rectangle") with a small, explicit one, without adding a dependency: the app is
plain Java with zero third-party libraries and stays that way.

## What was wrong

A screenshot of the remote screen showed four identical grey buttons with no
hierarchy, an address floating far from the title, a debug-looking "Media
session" line, and a swipe pad that was one large empty rectangle with a faint
line of text in the middle. Nothing was rounded, bordered or spaced with intent.

## Decisions

- **Tokens in `Ui.java`**, not XML themes: palette, an 8 dp spacing rhythm, a
  type scale, and factories. The app has no AndroidX and no Material
  Components, so `GradientDrawable` + `StateListDrawable` + `RippleDrawable` are
  the whole toolkit.
- **One accent, one primary action per screen.** Warm amber (`#E8A33D`) is
  reserved for the action that matters: `Read along` on the remote, `Play` in
  read-along. Everything else is a secondary surface.
- **Ripple with a rounded mask.** A `StateListDrawable` has no outline, so a
  ripple with a null mask paints square corners over rounded buttons.
- **Sentence as the hero** in read-along: 19 sp, 1.35 line spacing, inside a card
  that owns the vertical space; page and pace collapse into one micro line.
- **The speed control stays visible**, as a chip beside `Play`. It had been
  folded into the meta line as underlined text; hiding a per-session control
  behind typography is not polish. This was reverted the same night.

## Known gaps

- **`ReadAlongActivity` does not rebuild on rotation.** It declares
  `configChanges` but never overrides `onConfigurationChanged`, so landscape
  metrics only apply if the screen was created in landscape. Fixing it properly
  means rebuilding the view tree while keeping the `MediaPlayer` and the sync
  state alive — not something to do without a device to test on, because the
  failure mode is losing playback position.
- **Nothing here has been seen on a screen.** The redesign was reviewed as code
  and compiled; spacing, contrast, ripple edges and text truncation on the
  tablet are unverified.

## Verification the next person must run (needs the phone)

1. `adb install -r build/PageTurner-debug.apk`.
2. Screenshot both screens (`adb exec-out screencap -p`, binary-safe: call
   `adb.exe` directly from WSL, not through PowerShell's `>`).
3. Check on the wide tablet in **both** orientations: three-up button row
   truncation, pill width, swipe-pad caption centring, disabled contrast when no
   device is selected.
4. Read-along: the rate chip cycles and the micro line's wpm follows it; the
   sentence card fills the space between header and controls at 1x, 1.25x, 1.5x
   and 2x.
5. Download path: button, determinate bar, error text in the error colour, and
   the Delete action returning to the download state.

## Progress

- 2026-11-02: `Ui.java` added; `MainActivity` and `ReadAlongActivity` restyled;
  rate chip restored; build green (155 KB APK); committed. `LibraryActivity` was
  left alone — it is a long list screen and the risk/benefit of a blind
  restyle is worse.

## Second pass (after seeing it in the emulator and on the phone)

- **Settings screen.** The remote was carrying an address pill, a Scan button and
  an axis toggle. Everything that configures the device now lives in Settings,
  including the CWA credentials that were hidden in the library overflow. The
  remote shows a badge instead: connected / disconnected / no Kindle set.
- **The pad is a fixed band**, not a weighted row. A weighted child inside the
  scroll container measured against unbounded height, swallowed the screen and
  pushed the status line out of reach.
- **Media session is plumbing, not UI.** Its label was removed from the screen,
  and the session itself was the cause of a real bug: the remote claimed to be
  playing (to win media-button routing) and mapped `pause` to a previous-page
  command, so pausing on a Bluetooth speaker turned the Kindle back and the
  audio restarted the page. The remote now advertises only skip-next/previous;
  read-along owns a session whose state is the real player state.
- Read-along in landscape still collapses the sentence card to a strip: the
  fixed chrome plus the pad eats the height. Unfixed.
