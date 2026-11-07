# Feature: render manifest and versioned audio

## Objective

Make an audiobook render addressable and self-verifying, so the app never plays
an `alignment.json` that belongs to a different `audio.m4b`.

## Why

Tonight we swapped voice, audio generation, and phone copies by hand. Jorge's
render survived only because a copy happened to still exist in `/tmp`, and at
one point the phone held the Qwen audio while the lab served Jorge. Nothing in
the pipeline could detect that mismatch.

## Design

- `publish.py` writes `manifest.json` beside the pair:

```json
{"schema": 1, "slug": "daniel-su-rez-daemon", "render": "qwen-t07",
 "audio": {"file": "audio.m4b", "bytes": 283900816, "sha256": "..."},
 "alignment": {"file": "alignment.json", "bytes": 3184286, "sha256": "..."},
 "voice": {"name": "...", "engine": "qwen", "sampler": {"temperature": 0.7}},
 "duration": 68336.16, "units": 13571,
 "source": {"epub_sha256": "..."}}
```

- Renders are retained under the same slug with a render id, so two voices can
  coexist and the app can A/B them.
- The app verifies both hashes on download and before playback; a mismatch is a
  visible error naming which file is wrong, never a silent mismatch.
- `--calibre-id` adds the format to the Calibre record in the same command, so
  publishing is one step rather than three.

## Constraints

- Manifest is optional for old renders; absence degrades to today's behaviour.
- Hashing 283 MB on every play would be wrong: verify once at download and
  cache the result.

## Acceptance

- Corrupt one byte of `alignment.json` in a test copy; the app must refuse and
  say so.
- Publish Daemon twice with different render ids; both appear, and the app lets
  the user choose.

## Checks

`./run.sh test`, `tools/build.sh`, emulator with the mock catalog.

## Forecast

~250 authored lines across `publish.py`, `AudiobookCatalog`, and the download
path.
