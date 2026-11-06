# Audiobook generator

Turns an EPUB into a chaptered M4B audiobook with per-sentence timestamps,
using a Piper neural voice. Runs entirely on the lab in Docker; this repository
only ships the sources.

```
EPUB -> spine extraction -> sentence split -> one WAV per sentence
     -> per-chapter WAV -> audio.m4b (AAC, chapter markers) + alignment.json
```

Each sentence is synthesized separately so the alignment is exact: timings are
derived from the frame count of the WAV the voice actually produced, never from
an estimate or from `ffprobe`. The voice is loaded once per worker process
instead of once per invocation, which is what makes a full book tractable.

## Requirements

Everything runs on the lab (`ssh lab`): x86_64, Docker, no pip or ffmpeg on the
development machine. `run.sh` tars this directory to
`lab:/tmp/audiobook-build`, builds the image there, and runs it.

## Commands

Build the image:

```bash
./run.sh build
```

Run the test suite inside the image:

```bash
./run.sh test
```

Generate an audiobook. The paths are read on the lab, not locally, and each is
bind-mounted at the same path inside the container:

```bash
./run.sh --epub /data/books/dune.epub --out /tmp/audiobook-out
```

Extra arguments are passed straight through to `generate.py`:

```bash
./run.sh --epub /data/books/dune.epub --out /tmp/audiobook-out \
    --voice en_US-lessac-medium --jobs 4 --resume
```

Run the container by hand (already built image):

```bash
ssh lab docker run --rm -v /data/books/dune.epub:/data/books/dune.epub:ro \
    -v /tmp/audiobook-out:/tmp/audiobook-out pageturner-audiobook \
    --epub /data/books/dune.epub --out /tmp/audiobook-out --jobs 2
```

The container runs as root, so the output on the lab belongs to root. Remove it
with:

```bash
ssh lab docker run --rm -v /tmp:/x alpine rm -rf /x/audiobook-out
```

## CLI

```
generate.py --epub PATH --out DIR --voice NAME [--jobs N] [--resume] [--data-dir DIR]
```

| Option | Meaning |
|---|---|
| `--epub` | Source EPUB (EPUB 2 or 3). |
| `--out` | Output directory. Created if missing. |
| `--voice` | Voice name, e.g. `es_ES-davefx-medium`. Default comes from the EPUB `dc:language`; the image bakes in one voice per supported language. |
| `--jobs` | Worker processes. Each worker loads its own copy of the voice. Default `1`; `4` is a good fit for the 8-core lab. |
| `--resume` | Reuse finished chapters from an earlier run in the same `--out`. |
| `--data-dir` | Directory holding `<voice>.onnx` and `<voice>.onnx.json`. Default `/voices`. |

The voice is chosen from the EPUB metadata, not from a fixed default: a
Spanish book narrated by an English phonemizer is not an accent problem, it is
gibberish. `LANGUAGE_VOICES` maps `dc:language` primary subtags to voices (the
image currently carries `en_US-lessac-medium`, `es_MX-claude-high` and
`es_ES-davefx-medium`). Passing `--voice` explicitly always
wins and only logs a warning when the language disagrees; a book whose
metadata has no usable language fails with a message asking for `--voice`.

`--resume` treats a chapter as finished when its chapter WAV and all of its
sentence WAVs are present, because the sentence WAVs are what the timestamps
are counted from. A work directory remembers the source EPUB hash and voice
name and refuses to resume against a different book or voice.

## Output

```
DIR/
  audio.m4b        AAC mono 32 kbps, chapter markers written from an FFMETADATA file
  alignment.json   sentence-level timings
  work/
    units/chapter_0000/unit_000000.wav   one file per sentence
    chapters/chapter_0000.wav            per-chapter concatenation
    source.json                          resume guard: source hash and voice
    ffmetadata.txt, concat.txt           ffmpeg inputs, kept for debugging
```

AAC pads its final frame and the muxer may keep the encoder priming samples, so
`audio.m4b` can decode slightly longer than `audio.duration`. The alignment is
measured on the source PCM and is not adjusted for that.

## alignment.json schema

```json
{
  "schema": 1,
  "book": {"title": "...", "author": "...", "language": "es", "source_sha256": "..."},
  "voice": {"name": "en_US-lessac-medium", "sample_rate": 22050},
  "audio": {"file": "audio.m4b", "duration": 1234.567},
  "chapters": [{"index": 0, "title": "Chapter 1", "start": 0.0, "end": 123.4}],
  "units": [{"index": 0, "chapter": 0, "paragraph": 0, "sentence": 0,
             "text": "It was a cold day.", "start": 0.0, "end": 3.21}]
}
```

- `units` is flat and in reading order. `index` equals the array position and
  `start` strictly increases: a sentence whose WAV contains no frames is
  dropped (with a warning) rather than given a zero-length span.
- `chapter`, `paragraph` and `sentence` are positions inside the book, so a unit
  can be mapped back to its paragraph even after units were dropped.
- `chapter` indexes the **readable** chapters only: spine items that carry text,
  in reading order, after the nav document and non-text items are removed. A
  client resolving a position on the device must apply the same filter, or the
  indices will not line up.
- `audio.duration` is the sum of the sentence durations, in seconds.
- `book.source_sha256` is the SHA-256 of the EPUB file that produced the run.
- `book.language` is the primary subtag of the EPUB `dc:language`, and is what
  selected `voice.name` when `--voice` was not given.

## Engines

`--engine piper` (default) synthesizes locally from an ONNX voice baked into the
image. `--engine edge` uses Microsoft's neural voices through the unofficial
`edge-tts` endpoint: no model files, clearly more natural narration, but it
needs outbound network while synthesizing, can rate-limit, and is not covered by
any contract. Failures are retried six times with capped exponential backoff
and jitter (a short budget dies near the end of a long book, which is exactly
what happened at 96% of one), and then abort
naming the sentence; they are never replaced with silence. `--jobs` also bounds
concurrent Edge requests.

Voice names differ per engine and are validated accordingly: Piper uses
`es_ES-davefx-medium` (underscore), Edge uses `es-MX-JorgeNeural` (hyphen).
Passing one engine's name to the other is rejected before any work starts.
`alignment.json` records which engine produced a book, and `--resume` refuses a
work directory built by a different one.

## Publishing for the phone

`publish.py` copies the two artefacts into the served directory and rewrites
`index.json`; the phone then discovers what exists instead of guessing URLs:

```bash
python3 publish.py --out /tmp/ab-daemon-edge --dest ~/docker/calibre-web-automated/audiobooks \
    --slug daniel-su-rez-daemon
```

On the lab that directory is mounted read-only into the public Caddy container
and served at `/ingest/audiobooks/*` via `handle_path`, deliberately under
`/ingest` so the existing Cloudflare Access policy protects it too. The app
fetches `index.json` with the same service-token headers it already uses for
`/ingest/meta`, downloads on demand into its own directory, and offers a Delete
action to reclaim space.

Range requests work through Caddy, so streaming could be added later without
changing the layout — the app currently downloads and plays a local file.

## Getting artefacts onto the phone

The read-along player reads both files from the app's own directory, so nothing
on the lab has to be reachable from the phone (the lab's firewall blocks
inbound anyway):

```
DIR=/sdcard/Android/data/dev.pageturner.app/files/audiobooks/<slug>
adb push audio.m4b "$DIR/audio.m4b"
adb push alignment.json "$DIR/alignment.json"
```

`<slug>` is derived from the name of the EPUB **as it sits on the Kindle**:
basename without `.epub`, lowercased, every run of non-alphanumeric characters
collapsed to one `-`, ends trimmed. `Daniel Suárez - Daemon.epub` becomes
`daniel-su-rez-daemon` (the `á` is not `[a-z0-9]`, hence the two hyphens). The
app computes the same slug from the path the plugin reports for the open book,
so the two must stay in step.

## Failure behaviour

The generator stops with a non-zero exit and a message naming the file when the
EPUB is malformed (no `META-INF/container.xml`, missing OPF or spine item, no
readable chapters), when the voice is not present in `--data-dir`, or when
`ffmpeg` fails. Nothing is silently skipped or replaced with silence.

## Tests

`./run.sh test` runs pytest inside the built image:

| File | Covers |
|---|---|
| `tests/test_segment.py` | abbreviations, initials, decimals, ellipses, quote closers, missing terminal punctuation, empty input |
| `tests/test_timeline.py` | monotonic starts, `end - start == frames / rate`, chapter bounds, zero-length units |
| `tests/test_epub_text.py` | synthetic EPUB built in a temp dir: spine order, nav/NCX titles, skipped nav document, entities, inline tags |
