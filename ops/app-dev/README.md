# App development helpers

Tooling for driving the Android app in an emulator without the hardware it
normally talks to.

## Mock library cache

The library screen paints itself from a cache file that the last successful
refresh wrote (`LibraryCache.java`). `mock_library.py` writes that same file
from a fixed library, so the screen can be rendered with no CWA, no Kindle and
no network.

The fixture is shaped to hit the cases that keep breaking:

- **43 books**: Dune (12), The Expanse (6), Trilogía de los Tres Cuerpos (2),
  Foundation (7), Earthsea (6), and 10 standalones. Short sections (2 books) and
  full ones (12, which divides evenly by three) are both present because they
  exercise the grouped-grid row padding differently.
- **6 missing books**, two of them inside Dune. When a refresh actually gets a
  Kindle answer (`device_answered: true` in the fixture, or `mock_kindle.py`
  answering `ls`), `↓ Not on Kindle` appears in the series it belongs to
  instead of in an appendix; while the Kindle is offline, no fresh absent
  verdict is derived from the saved device list and those rows carry no chip.
- **Mixed progress**: 0%, six mid-book, three finished, so `✓ Read`, `◐ N%` and
  (with a Kindle answer) `↓ Not on Kindle` all render in the list and tiles.
- **`meta` only for series books**, with `series` and `series_index`; the
  standalones have no entry and group under `Standalone`.
- **Empty `coverUrl`**: no network in the emulator, so the tiles must lay out
  from the letter placeholder alone.
- **3 published audiobooks**: `dune-frank-herbert` matches the device file
  `Dune - Frank Herbert.epub` by exact slug and carries two renders (`v2`
  current, `v1` older) so the voice chooser can be opened; `children-of-dune`
  and `2666` have no device file and match their catalogue-only rows by folded
  title and author (`2666` also exercises the accented `Roberto Bolaño`). All
  three start as available (no local folder), so `♫ Audiobook` appears beside
  the reading state in the list and in the top-right corner of the grid tile.
  Copy an `audiobooks/<slug>/` folder with both `audio.m4b` and
  `alignment.json` under the app's `files/` directory to see the on-phone
  state (`♪ Audiobook on phone`, delete action) and test Delete offline.

### File name

CWA uses `LibraryCache.key(url, user)` as the file identity:

```
library-cache-<sha256(trim(cwa_url) + "\n" + trim(cwa_user))>.json
```

BookOrbit folds the backend into the hash:

```
library-cache-<sha256("bookorbit\n" + trim(bookorbit_url) + "\n" + trim(bookorbit_user))>.json
```

That is a SHA-256 of the identifying values, and nothing secret is hashed (no
password), so pointing the app at another account selects another file. The
script prints the canonical name every run; use `--cwa-url`/`--cwa-user` to
regenerate for a different CWA account.

To generate a BookOrbit fixture and matching preferences:

```sh
python3 ops/app-dev/mock_library.py \
    --backend bookorbit --cwa-url https://books.example.dev --cwa-user saul \
    --bookorbit-url https://books.example.dev --bookorbit-user saul \
    -o /tmp/library-cache-orbit.json
python3 ops/app-dev/mock_library.py \
    --backend bookorbit --cwa-url https://books.example.dev --cwa-user saul \
    --bookorbit-url https://books.example.dev --bookorbit-user saul --prefs-xml
```

`--prefs-xml` writes `backend=bookorbit` plus `bookorbit_url`/`bookorbit_user`
so the app resolves that cache key. A CWA fixture leaves `backend` unset, which
keeps the legacy CWA default.

### Generate

```sh
python3 ops/app-dev/mock_library.py \
    --cwa-url https://books.example.dev --cwa-user saul \
    -o /tmp/library-cache-XXXX.json
```

`-o` takes a path or a directory; without it the file lands in the current
directory under the canonical name. `--prefs-xml` prints the matching
SharedPreferences XML instead of writing a cache.

### Load it into the emulator

The name below must be the one the script printed, and the prefs must carry the
same `cwa_url`/`cwa_user` or the hash will not match the file. `run-as` needs a
debug build, which is what `tools/build.sh` produces.

```sh
python3 ops/app-dev/mock_library.py --cwa-url https://books.example.dev --cwa-user saul -o /tmp/library-cache-XXXX.json
ssh lab "docker exec -i android-container sh -c 'cat > /tmp/mock.json'" < /tmp/library-cache-XXXX.json
ssh lab "docker exec android-container adb push /tmp/mock.json /data/local/tmp/mock.json"
ssh lab "docker exec android-container adb shell \"run-as dev.pageturner.app sh -c 'mkdir -p files; cp /data/local/tmp/mock.json files/<name>.json'\""
```

Write the prefs while the app is stopped, or the process will save its
in-memory copy back over them. Base64 keeps the URL out of every quoting layer:

```sh
PREF_B64=$(python3 ops/app-dev/mock_library.py --cwa-url https://books.example.dev --cwa-user saul --prefs-xml | base64 -w0)
ssh lab "docker exec android-container adb shell am force-stop dev.pageturner.app"
ssh lab "docker exec android-container adb shell \"run-as dev.pageturner.app sh -c 'echo $PREF_B64 | base64 -d > shared_prefs/pageturn.xml'\""
ssh lab "docker exec android-container adb shell monkey -p dev.pageturner.app -c android.intent.category.LAUNCHER 1"
# LibraryActivity is not exported, so it has to be opened from the home
# screen rather than with `am start`. Coordinates below are for 1440x3040.
ssh lab "docker exec android-container adb shell input tap 720 660"
```

`--prefs-xml` also sets `library_sort=3` (series) and `library_grid=true`.
Series sorting is what produces the section headers (`DUNE · 12 books`); title
sorting has none by design, so a fixture edited to sort by title will look
headerless. The file it prints replaces `shared_prefs/pageturn.xml`, so any
other preference on the device (Kindle address, credentials) is reset with it.
`am start -n dev.pageturner.app/.LibraryActivity` does not work: the activity
is `exported="false"` and the shell gets a `Permission Denial`.

### Notes

- The cache format is version 2: `device_answered` says whether the Kindle
  answered the refresh that produced `installed`, and `audiobooks` holds the
  last published audiobook index. On a cold start the cached rows paint first
  with no `↓ Not on Kindle` verdict taken from a saved device list; an old v1
  cache is ignored.
- The refresh after launch will fail (no CWA) on purpose: the screen keeps the
  cached rows and says `Showing saved library · updating…`. If the emulator can
  reach the URL, the refresh replaces the fixture with the real catalogue. With
  no Kindle IP, or a Kindle that does not answer, the catalogue refresh still
  completes and the status line reports Kindle, catalogue, and audiobook state
  separately.
- Changing the URL or user changes the file name. The app deletes caches for
  accounts no longer configured, but keeps both configured backends' files
  (`LibraryActivity` passes `LibraryBackend.configuredKeys` to
  `LibraryCache.write`), so switching backend does not wipe the other offline
  library. Regenerate instead of renaming a fixture.

## Mock Kindle

`mock_kindle.py` answers the UDP protocol from a script, so the read-along
screen can be driven with no Kindle. It is stdlib-only and speaks the same
packets as `pageturn.koplugin`: `ping`, `next`, `prev`, `status`, `text`,
`listen`, plus `diag` for the heartbeat work. `status` also carries the heartbeat fields
`title`, `charging`, `screen` and `version`.

Run it on the machine the emulator can reach. Inside `android-container`,
`0.0.0.0` on port 9099 is reachable from the guest as **`10.0.2.2`** (the
emulator's host alias), which is the address to store as `kindle_ip`.

```sh
# Write a script, the matching alignment.json and a silent audio.wav.
python3 ops/app-dev/mock_kindle.py --write-fixtures /tmp/reanchor

# Serve the built-in drift fixture.
python3 ops/app-dev/mock_kindle.py --demo-drift

# Or serve a file, with a timer that simulates the reader turning pages.
python3 ops/app-dev/mock_kindle.py --script /tmp/reanchor/script.tsv \
    --auto-advance-ms 8000 --transcript /tmp/mock-kindle.log
```

The script is TSV, one page per step:

```
# page<TAB>pages<TAB>text
1	10	The first page on screen.
1	10	The same page number, but text from page three.
```

The page number and the text are separate on purpose. Drift is a page whose
text belongs to another page, and consecutive steps may keep the same page
number while the text moves; that is the case the page-number poll cannot see,
so it exercises the periodic re-anchor rather than the page-turn path.

Two commands are test controls, not part of the device protocol:

- `goto <step>` jumps to a script step, so a host can inject a drift at a
  chosen moment instead of waiting for the timer.
- `drop <command>|none` stops answering one command while the rest keep
  working, which is how a sleeping Kindle looks to a single request.

Pair the mock with a key when exercising UDP auth:

```sh
python3 ops/app-dev/mock_kindle.py --demo-drift \
    --key 000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f --strict
```

The mock then verifies the same `pt1` envelope as the plugin, rejects a wrong
MAC with `error: auth failed` and a reused counter with `error: auth replay`,
and logs each rejection. `--send` sends one datagram and prints the reply, with
`--counter` controlling the signed value:

```sh
KEY=000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f
python3 ops/app-dev/mock_kindle.py --send next --counter 1 --key "$KEY"
python3 ops/app-dev/mock_kindle.py --send next --counter 1 --key "$KEY"   # replay
python3 ops/app-dev/mock_kindle.py --send next --counter 2 --key ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff  # forged
```

Selection jumps are the one push the app receives. The mock accepts
`listen <port>`, and `--push-seek-after-ms MS` sends one `seek` to that listener
after it registers (signed when `--key` is given). The default text is a
sentence from page 7 of the demo fixture, so the jump is visible in logcat and
on the sentence card:

```sh
python3 ops/app-dev/mock_kindle.py --demo-drift --push-seek-after-ms 4000
```

`pushseek [text]` does the same on demand:

```sh
printf 'pushseek\n' | nc -u -w1 127.0.0.1 9099
```

Inside the emulator the app binds port 9190, which is not reachable from the
host container without forwarding. Add the UDP redirect once per emulator boot:

```sh
ssh lab "docker exec android-container adb emu redir add udp:9190:9190"
```

Three more drive the heartbeat:

- `sleep` makes `status` report `"screen":"sleeping"` while still answering.
  This is the pre-suspend window a real Kindle has; a truly suspended Kindle is
  silent, which is what `drop status` models.
- `wake` reports `"screen":"awake"` again.
- `battery <n>` sets the reported percentage (`0..100`) without touching
  playback, for the low-battery case.

With the responder running, drive a session from another shell on the same
container:

```sh
printf 'sleep\n' | nc -u -w1 127.0.0.1 9099
printf 'wake\n'  | nc -u -w1 127.0.0.1 9099
printf 'battery 8\n' | nc -u -w1 127.0.0.1 9099
```

`--transcript FILE` appends every request, reply and drop with a timestamp. A
device session can be reviewed from that file the same way the app's logcat
line (`PageTurner/media`) is reviewed.
