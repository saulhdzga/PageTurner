# Audiobook generator

Turns an EPUB into a chaptered M4B audiobook with per-sentence timestamps.
Three engines share the pipeline: Piper (default) and Edge run on the lab in
Docker; Qwen clones a voice from a reference WAV and runs on the laptop, where
the GPU is. This repository only ships the sources.

```
EPUB -> spine extraction -> sentence split -> one WAV per sentence
     -> per-chapter WAV -> audio.m4b (AAC, chapter markers) + alignment.json
```

Each sentence is synthesized separately so the alignment is exact: timings are
derived from the frame count of the WAV the voice actually produced, never from
an estimate or from `ffprobe`. The voice is loaded once per worker process
instead of once per invocation, which is what makes a full book tractable.

## Requirements

Piper and Edge run on the lab (`ssh lab`): x86_64, Docker, no pip or ffmpeg on
the development machine. `run.sh` tars this directory to
`lab:/tmp/audiobook-build`, builds the image there, and runs it.

Qwen runs **on the laptop**, not the lab: it needs CUDA, the model lives in the
laptop's `/home/saulhdz/tts`, and the lab has no GPU (and its image has neither
torch nor `qwen-tts`). `run.sh` does not apply to this engine; use the `docker
run` command in [Qwen (cloned voice)](#qwen-cloned-voice-laptop-only).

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

### Qwen (cloned voice, laptop only)

The laptop's WSL has the venv at `/home/saulhdz/tts/venv_qwen` and the model at
`/home/saulhdz/tts/qwen/base`; both are mounted at `/work`. The image is a bare
`python:3.12-slim` plus ffmpeg (the venv's shebangs point at
`/usr/local/bin/python3.12`, which exists there and only there). Build it once:

```bash
docker build -t pageturner-qwen -f ops/audiobook/qwen.Dockerfile ops/audiobook
```

Then, from the repo root on the laptop:

```bash
DOCKER_CONFIG=/tmp/dcfg docker run --rm --gpus all \
    -v /home/saulhdz/tts:/work \
    -v "$PWD/ops/audiobook:/app" \
    -w /app pageturner-qwen \
    /work/venv_qwen/bin/python /app/generate.py \
    --engine qwen \
    --qwen-model /work/qwen/base \
    --qwen-ref /work/ref/voiceclone_sample.wav \
    --epub /work/books/<book>.epub \
    --out /work/out/<slug>
```

Add `--resume` to continue an interrupted run; the per-sentence WAVs are the
resume unit, so a killed 13,000-sentence book loses at most the sentence that
was in flight. `--jobs` must stay `1`: the model is 2.4 GB and every worker
would load its own copy. The full book command is the one above with the real
EPUB and output paths — nothing else changes.

## CLI

```
generate.py --epub PATH --out DIR [--engine piper|edge|qwen] [--voice NAME]
            [--jobs N] [--resume] [--data-dir DIR]
            [--chapters A-B[,C-D...]] [--merge DIR[,DIR...]]
            [--qwen-ref PATH] [--qwen-ref-gain DB] [--qwen-model PATH_OR_ID]
```

| Option | Meaning |
|---|---|
| `--epub` | Source EPUB (EPUB 2 or 3). |
| `--out` | Output directory. Created if missing. |
| `--engine` | `piper` (default), `edge` or `qwen`. |
| `--voice` | Voice name, e.g. `es_ES-davefx-medium`. Default comes from the EPUB `dc:language`; the image bakes in one voice per supported language. Not valid with `qwen`. |
| `--jobs` | Worker processes. Each worker loads its own copy of the voice. Default `1`; `4` is a good fit for the 8-core lab. Must be `1` with `qwen`. |
| `--resume` | Reuse finished chapters from an earlier run in the same `--out`. |
| `--chapters` | Render only these 1-based chapter ranges (`11-20`, `7`, `1-10,21-30`) and write `slice.json` instead of `audio.m4b`/`alignment.json`. |
| `--merge` | Merge slice directories into one full audiobook in `--out`. Requires `--epub`; rejects gaps, overlaps and slices from another source/voice/reference. |
| `--data-dir` | Directory holding `<voice>.onnx` and `<voice>.onnx.json`. Default `/voices`. |
| `--qwen-ref` | Reference WAV to clone. Required by `--engine qwen`; its file stem becomes `voice.name` in `alignment.json`. |
| `--qwen-ref-gain` | Gain in dB applied to the reference. Default measures the peak and lifts it to `-1 dBFS`; `0` keeps the level but still re-encodes to 24 kHz mono. |
| `--qwen-model` | Qwen3-TTS Base checkpoint directory or Hugging Face id. Default `Qwen/Qwen3-TTS-12Hz-0.6B-Base`, or `$QWEN_MODEL`. |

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

### Parallel chapter ranges

Rendering is CPU-bound, so several containers can render disjoint chapter
ranges of one book at once:

```bash
generate.py --epub book.epub --out /out/part-a --chapters 1-10
generate.py --epub book.epub --out /out/part-b --chapters 11-20
generate.py --epub book.epub --out /out/full  --merge /out/part-a,/out/part-b
```

A slice assigns unit indices over the whole book before filtering, so
`unit_004821.wav` is the same sentence whether it was rendered alone or as
part of the full book. It writes `slice.json` (source/voice identity, per-unit
frame counts and relative paths) instead of the final artefacts.

`--merge` orders the slices by chapter, refuses gaps, overlaps, duplicate
units, and slices from a different EPUB digest, voice, engine or Qwen reference,
then rebuilds `audio.m4b` and `alignment.json` with the same schema and the same
timeline arithmetic as a whole-book run. It copies the sentence WAVs into the
merge `--out`, so the result is self-contained and a re-run is idempotent.

## Output

```
DIR/
  audio.m4b        AAC mono 32 kbps, chapter markers written from an FFMETADATA file
  alignment.json   sentence-level timings
  slice.json       only with --chapters: the merge contract for this range
  work/
    units/chapter_0000/unit_000000.wav   one file per sentence
    chapters/chapter_0000.wav            per-chapter concatenation
    source.json                          resume guard: source hash and voice
    qwen_ref.wav                         qwen only: normalised reference (24 kHz mono)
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
  "voice": {"name": "en_US-lessac-medium", "engine": "piper", "sample_rate": 22050},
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

### Qwen (cloned reference)

`--engine qwen` uses `Qwen/Qwen3-TTS-12Hz-0.6B-Base` (Apache 2.0, ~2.4 GB) and
clones the speaker in `--qwen-ref`. It is the only engine that produces the
owner's voice rather than a stock narrator, but it **cannot run on the lab**:
the model needs a CUDA device, and the lab image contains neither torch nor
`qwen-tts`. It runs on the laptop over the `/home/saulhdz/tts` mount; the exact
command is under [Commands](#qwen-cloned-voice-laptop-only).

Why one WAV per sentence is enough: the sampler is capped at ~1000 speech
tokens (about 40 s of audio), and a sentence is far below that. The existing
per-sentence loop is the chunker, so no extra splitting layer exists to get out
of step with the timeline.

**x-vector mode, not ICL.** The model is called with
`x_vector_only_mode=True`: Qwen embeds the speaker and ignores the reference
transcript. With the transcript (ICL mode) the English reference drags English
phonetics into Spanish and produces wrong words — measured ASR word ratio 0.909
versus 1.000 for x-vector on the same clip. Cloning therefore needs the timbre
of the reference, not its language.

**The reference is normalised before use.** A quiet clip makes Qwen runaway: the
measured `-12.6 dBFS` reference produced 163 s of invented audio and hit the
token cap, while the same clip lifted to `-1.1 dBFS` read the sentence it was
given. `--qwen-ref-gain` defaults to measuring the peak and lifting it to
`-1 dBFS`; the normalised copy (`work/qwen_ref.wav`, 24 kHz mono) is what the
model actually sees. An explicit dB value is applied verbatim, and `0` keeps
the level while still converting the format.

The model is loaded once per process and the reference embedding is computed
once, before the first sentence; only `--jobs 1` is accepted because each
worker would need its own 2.4 GB copy. A failed sentence aborts the run with
its text in the message and no WAV is left behind — silence is never emitted
in place of speech. `alignment.json` records
`"voice": {"name": "<reference stem>", "engine": "qwen", "sample_rate": 24000}`,
and `work/source.json` additionally stores the reference hash, so `--resume`
will not splice two different clips into one book.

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
`ffmpeg` fails. Qwen failures name the sentence and remove the partial WAV;
nothing is silently skipped or replaced with silence. Argument combinations
that cannot work (a named voice with `--engine qwen`, a missing or misplaced
`--qwen-ref`, `--jobs` above 1) fail before any audio work starts.

## Tests

`./run.sh test` runs pytest inside the built image:

| File | Covers |
|---|---|
| `tests/test_segment.py` | abbreviations, initials, decimals, ellipses, quote closers, missing terminal punctuation, empty input |
| `tests/test_timeline.py` | monotonic starts, `end - start == frames / rate`, chapter bounds, zero-length units |
| `tests/test_epub_text.py` | synthetic EPUB built in a temp dir: spine order, nav/NCX titles, skipped nav document, entities, inline tags |
| `tests/test_voice.py` | language-to-voice defaults, cross-engine name rejection, language mismatch warning |
| `tests/test_qwen_args.py` | Qwen engine validation: named voice, missing `--qwen-ref`, `--jobs`, gain parsing, `volumedetect` peak parsing (no GPU, no network) |
