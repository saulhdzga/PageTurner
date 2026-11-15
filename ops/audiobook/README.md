# Audiobook generator

Turns an EPUB into a chaptered M4B audiobook with per-sentence timestamps.
Four engines share the pipeline: Piper (default) and Edge run on the lab in
Docker; Qwen clones a voice from a reference WAV and runs on the laptop, where
the GPU is; Pocket TTS clones the same kind of reference on the CPU and is the
fastest engine measured on that machine. This repository only ships the
sources.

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

Pocket TTS also runs **on the laptop**, but on the CPU and outside Docker: it is
a standalone binary and this module drives it over loopback HTTP. Neither
`run.sh` nor the Qwen image applies; see
[Pocket TTS (cloned voice, CPU)](#pocket-tts-cloned-voice-cpu).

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

### Pocket TTS (cloned voice, CPU)

Pocket TTS (kyutai-labs) ships as a single Linux binary, needs no Python, and
runs on the CPU. Place the 3.3.0 release binary at `~/pocket/pocket-tts` (or put
it on `PATH`); `generate.py` starts it, so the module runs directly on the
laptop, not in a container.

Export the conditioning file once. The reference should be about 20 s of clean
speech in the language the book is read in:

```bash
~/pocket/pocket-tts export-voice --language spanish ~/pocket/ref20.wav ~/pocket/ref.safetensors
```

**Memory caveat:** export is the memory-heavy step, not synthesis. A 30 s
reference OOM-killed the export under a 12 GB WSL cap; a 20 s clip exports
fine. Do not assume a larger clip works because the machine has swap.

Then render:

```bash
python3 ops/audiobook/generate.py \
    --engine pocket \
    --pocket-bin ~/pocket/pocket-tts \
    --pocket-voice ~/pocket/ref.safetensors \
    --epub /home/saulhdz/tts/books/daemon.epub \
    --out /tmp/ab-daemon-pocket
```

Add `--chapters 8-8` for a slice, `--resume` to continue, and `--pocket-jobs N`
to run N server processes. The EPUB's `dc:language` selects the model
(`es` → `spanish`); `--pocket-language` overrides it.

**Why a persistent server:** the binary loads the model and encodes the
conditioning voice at startup. Starting it per sentence would pay that load
thousands of times and erase the engine's speed advantage. `generate.py` starts
`pocket-tts serve` once per worker with `--default-voice`, so a sentence is one
small HTTP POST and the 12 MB voice is never re-uploaded. The server serialises
requests inside one process (measured: four concurrent POSTs took as long as
four sequential ones), so `--pocket-jobs` maps to separate processes, each with
its own model copy. If a server dies, the sentence is retried once on a fresh
process; a second failure aborts and names the sentence, exactly like a
synthesis error.

## CLI

```
generate.py --epub PATH --out DIR [--engine piper|edge|qwen|pocket] [--voice NAME]
            [--jobs N] [--resume] [--data-dir DIR]
            [--chapters A-B[,C-D...]] [--merge DIR[,DIR...]]
            [--qwen-ref PATH] [--qwen-ref-gain DB] [--qwen-model PATH_OR_ID]
            [--qwen-temperature T] [--qwen-subtalker-temperature T]
            [--pocket-bin PATH] [--pocket-voice PATH] [--pocket-language NAME]
            [--pocket-jobs N] [--keep-units]
```

| Option | Meaning |
|---|---|
| `--epub` | Source EPUB (EPUB 2 or 3). |
| `--out` | Output directory. Created if missing. |
| `--engine` | `piper` (default), `edge`, `qwen` or `pocket`. |
| `--voice` | Voice name, e.g. `es_ES-davefx-medium`. Default comes from the EPUB `dc:language`; the image bakes in one voice per supported language. Not valid with `qwen` or `pocket`. |
| `--jobs` | Worker processes. Each worker loads its own copy of the voice. Default `1`; `4` is a good fit for the 8-core lab. Must be `1` with `qwen` and `pocket`. |
| `--resume` | Reuse finished chapters from an earlier run in the same `--out`. Refused on a directory whose units were pruned (see [Disk usage after a render](#disk-usage-after-a-render)). |
| `--chapters` | Render only these 1-based chapter ranges (`11-20`, `7`, `1-10,21-30`) and write `slice.json` instead of `audio.m4b`/`alignment.json`. |
| `--merge` | Merge slice directories into one full audiobook in `--out`. Requires `--epub`; rejects gaps, overlaps and slices from another source/voice/reference. |
| `--data-dir` | Directory holding `<voice>.onnx` and `<voice>.onnx.json`. Default `/voices`. |
| `--qwen-ref` | Reference WAV to clone. Required by `--engine qwen`; its file stem becomes `voice.name` in `alignment.json`. |
| `--qwen-ref-gain` | Gain in dB applied to the reference. Default measures the peak and lifts it to `-1 dBFS`; `0` keeps the level but still re-encodes to 24 kHz mono. |
| `--qwen-temperature` | Text-side sampling temperature in `(0, 1]`. Default `0.7`. |
| `--qwen-subtalker-temperature` | Acoustic sub-talker temperature in `(0, 1]`. Default `0.5`. |
| `--qwen-model` | Qwen3-TTS Base checkpoint directory or Hugging Face id. Default `Qwen/Qwen3-TTS-12Hz-0.6B-Base`, or `$QWEN_MODEL`. |
| `--pocket-bin` | `pocket-tts` binary. Default `pocket-tts` from `PATH`. |
| `--pocket-voice` | Conditioning file to clone: an exported `.safetensors` or a WAV. Its file stem becomes `voice.name` in `alignment.json`. |
| `--pocket-language` | Pocket model language (`spanish`, `es`, ...). Default comes from the EPUB `dc:language`. |
| `--pocket-jobs` | Pocket server processes. Default `1`. Measured: `2` is slightly faster than `1`; `4` is no faster and burns more CPU (see below). |
| `--keep-units` | Keep `work/units/**/unit_*.wav` after a successful render. Without it they are deleted, because they are 3.0 GB of an 18-hour book and the alignment plus the EPUB can re-synthesize any one of them. |

The voice is chosen from the EPUB metadata, not from a fixed default: a
Spanish book narrated by an English phonemizer is not an accent problem, it is
gibberish. `LANGUAGE_VOICES` maps `dc:language` primary subtags to voices (the
image currently carries `en_US-lessac-medium`, `es_MX-claude-high` and
`es_ES-davefx-medium`). Passing `--voice` explicitly always
wins and only logs a warning when the language disagrees; a book whose
metadata has no usable language fails with a message asking for `--voice`.

`--resume` treats a chapter as finished when its chapter WAV and all of its
sentence WAVs are present, because the sentence WAVs are what the timestamps
are counted from. A work directory remembers the source EPUB hash, the engine,
the voice name and — for the cloning engines — the reference file's hash and
language, and refuses to resume against a different book, engine or voice.

### Repairing truncated sentences

The fast Pocket models finish a book quickly but cut some sentences short: the
take ends early, words are missing, and the unit's characters-per-second rate
is impossibly high. `repair.py` re-renders exactly those units with a larger
checkpoint of the same model and writes the take over the old WAV only when it
is longer. It never touches `alignment.json`, `audio.m4b` or `work/source.json`:
the caller re-runs `generate.py --resume` with the original arguments to
rebuild chapters, timings and the mux from the repaired units.

```bash
# What would be repaired? (dry run is the default and needs no server)
python repair.py --out /work/out/hijos-de-dune-pocket \
    --pocket-language spanish_24l \
    --pocket-voice /pocket/ref24.safetensors

# Repair in place, then rebuild the book with the ORIGINAL configuration
python repair.py --out /work/out/hijos-de-dune-pocket --apply \
    --pocket-language spanish_24l --pocket-voice /pocket/ref24.safetensors \
    --pocket-bin /pocket/pocket-tts --pocket-jobs 2
python generate.py --epub book.epub --out /work/out/hijos-de-dune-pocket \
    --engine pocket --pocket-language spanish --pocket-voice /pocket/ref.safetensors \
    --pocket-bin /pocket/pocket-tts --pocket-jobs 2 --keep-units --resume
```

The selection rule is the QA gate's `speech_rate_high` signal, with its
constants in one place (`qa.Thresholds`): units of at least 40 characters whose
rate exceeds `max(22.0, 1.5 * book median)` chars/s. Measured on the 12,463-unit
Spanish render (median 14.05 chars/s, threshold 22.0): 128 units selected, all
128 replaced, 8.1 minutes with two servers, and the repaired set's median rate
moved from 23.0 to 14.6 chars/s — the book's own pace.

A repair that fails on one sentence is logged with its unit index and skipped;
the run continues. A take that comes back at a different sample rate, in more
than one channel, or no longer than the file already on disk is rejected and
the original is kept.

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
    units/chapter_0000/unit_000000.wav   one file per sentence (pruned on success)
    chapters/chapter_0000.wav            per-chapter concatenation (always pruned on success)
    source.json                          resume guard: source hash, voice, sampler, units_pruned
    qwen_ref.wav                         qwen only: normalised reference (24 kHz mono)
    pocket/pocket_server_1.log           pocket only: server stdout/stderr per worker
    ffmetadata.txt, concat.txt           ffmpeg inputs, kept for debugging
```

AAC pads its final frame and the muxer may keep the encoder priming samples, so
`audio.m4b` can decode slightly longer than `audio.duration`. The alignment is
measured on the source PCM and is not adjusted for that.

### Disk usage after a render

A finished render deletes the audio it derived on the way to the m4b; a failed
or interrupted one keeps everything it produced. Measured on the 18-hour
`hijos-de-dune-pocket` render:

| Tree | Size | After a successful render |
|---|---:|---|
| `work/units` | 3.0 GB | gone (one 24 kHz 16-bit mono WAV per sentence) |
| `work/chapters` | 3.0 GB | gone (the same audio concatenated per chapter) |
| `audio.m4b` | 267 MB | kept |

Both trees are derived data, so neither is an input to anything that happens
after the mux:

- `work/chapters/*.wav` exist only as the ffmpeg concat input. A resume (or a
  merge) rebuilds them from the unit WAVs, so they are always deleted once
  `audio.m4b`, `alignment.json` and the QA gate (`--qa`/`--qa-strict`) have all
  succeeded. Nothing that survives reads them.
- `work/units/**/unit_*.wav` are the synthesis output and the files the frame
  counts are measured from, but `alignment.json` already records the result and
  the EPUB can re-synthesize any single unit. They are deleted too unless
  `--keep-units` is passed, which is what you want when inspecting or re-muxing
  a render without paying for synthesis again.

The pruning is recorded in `work/source.json` as `"units_pruned": true` (or
`false` with `--keep-units`). That flag is a guard, not bookkeeping: after a
pruned render the sentence WAVs — the resume unit — no longer exist, so
`--resume` on that directory fails with

```
error: .../work: units were pruned; drop --resume to re-render from scratch.
```

instead of quietly re-synthesizing the whole book. Dropping `--resume` does
re-render from scratch, which is the intended way forward. A `--keep-units`
render stays resumable; a resume of it rebuilds the pruned chapter WAVs and
re-muxes without re-synthesizing a single sentence.

Slice mode (`--chapters`) never prunes: its unit WAVs are the input to
`--merge`, and its per-chapter WAVs are part of the slice it hands over.
`--merge` prunes the copies it made in its own `--out` under the same rules,
recording the flag there, and never touches the slice directories it read.

Verified on a full render of `drive.epub` (8 chapters, 688 sentences, 53 min of
audio) with the pruned path: `du -sh` 149 MB with `--keep-units` (136 MB of
units) and 13 MB after pruning, 0 WAVs left, `alignment.audio.duration`
3179.229751 s against 3179.230023 s from `ffprobe` (the documented AAC padding,
0.27 ms).

## alignment.json schema

```json
{
  "schema": 1,
  "book": {"title": "...", "author": "...", "language": "es", "source_sha256": "..."},
  "voice": {"name": "en_US-lessac-medium", "engine": "piper", "sample_rate": 22050},
  "audio": {"file": "audio.m4b", "duration": 1234.567},
  "chapters": [{"index": 0, "title": "Chapter 1", "start": 0.0, "end": 123.4}],
  "units": [{"index": 0, "source_index": 0, "chapter": 0, "paragraph": 0,
             "sentence": 0, "text": "It was a cold day.",
             "start": 0.0, "end": 3.21}]
}
```

- `units` is flat and in reading order. `index` equals the array position and
  `start` strictly increases: a sentence whose WAV contains no frames is
  dropped (with a warning) rather than given a zero-length span.
- `source_index` is the unit's number **before** zero-frame units were dropped;
  it names the file `work/units/chapter_NNNN/unit_<source_index>.wav`. On a
  render with dropped units it differs from `index` (by 6 from chapter 38 of
  the shipped Daemon render), so re-rendering a sentence reported by the app
  uses `source_index`, not the array position. Playback is unaffected.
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
clones the speaker in `--qwen-ref`. It runs on a GPU and produces the owner's
voice rather than a stock narrator, but it **cannot run on the lab**:
the model needs a CUDA device, and the lab image contains neither torch nor
`qwen-tts`. It runs on the laptop over the `/home/saulhdz/tts` mount; the exact
command is under [Commands](#qwen-cloned-voice-laptop-only).

**Sampler defaults: `0.7 / 0.5`, measured, not guessed.** A matrix over one
mid-book chapter (154 sentences, xvec mode, seed 1234) compared wall time,
degenerate (non-speech) units and pitch variability:

| temperature / subtalker | s/sentence | degenerate units | F0 sd |
|---|---:|---:|---:|
| 0.9 / 0.9 (old) | 5.403 | 1 | 36.2 Hz |
| 0.7 / 0.7 | 5.864 | 6 | 18.2 Hz |
| 0.5 / 0.5 | 9.294 | 10 | 32.7 Hz |
| **0.7 / 0.5** | **5.356** | **0** | **18.1 Hz** |
| 0.9 / 0.5 | 6.216 | 2 | 14.9 Hz |

`0.7 / 0.5` is the only cell that costs the same wall time as the old pair,
produced no degenerate units and halved the pitch variance. The sub-talker is
the coarse acoustic decoder, so it benefits from the low temperature; the
text-side sampler can stay at `0.7` without the instability seen at `0.5`.
Trimmed reference clips were tried separately and made the output worse, so
the reference handling did not change. Both values are recorded in
`work/source.json`; `--resume` refuses a work directory rendered with a
different pair, because only some sentences would be re-rendered and the book
would change narrator mid-chapter.

**Each sentence gets a length-aware token cap.** The codec runs at 12 tokens
per second, so a flat `max_new_tokens = 1024` allowed ~85 s for every sentence,
including a two-word line. At production settings `—Al daemon.` used 81.84 s of
it and produced pure non-speech; a QA scan found six such units in one book.
The budget is now:

```
expected_seconds = characters / 14        # ~15 chars/s narration, rounded long
budget = ceil(expected_seconds * 12 * 1.8)
budget = clamp(budget, 128, 1024)
```

The `1.8` is headroom for ordinary pauses and stretched words; the floor of 128
tokens is 10.7 s, enough for any short dramatic line but not enough for a
runaway; the ceiling is the model's documented limit. If a render still reaches
its budget, that sentence is regenerated **once** with the budget doubled (never
above 1024). If it reaches the cap again the render fails with the sentence's
text and source index instead of writing a minute of invented audio into the
book. The per-sentence loop remains the chunker, so no extra splitting layer
can get out of step with the timeline.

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
its text and source index in the message and no WAV is left behind — silence is
never emitted in place of speech. `alignment.json` records
`"voice": {"name": "<reference stem>", "engine": "qwen", "sample_rate": 24000}`,
and `work/source.json` additionally stores the reference hash and both sampler
temperatures, so `--resume` will not splice two different clips or two samplers
into one book.

### Pocket TTS (cloned reference, CPU)

`--engine pocket` uses the kyutai-labs 3.3.0 binary on the CPU and clones the
conditioning file in `--pocket-voice`. On the 16-core WSL host it is the
fastest engine measured: **9.2-10.2x real-time** on chapter 8 of `daemon.epub`.
The "~30x faster than Qwen" figure was not reproduced here: the measured gap is
about **10x per sentence** (`0.52 s` here versus Qwen's measured `5.356 s`),
which is roughly 10x in real-time factor because both engines produce units of
similar length (Qwen's shipped Daemon render averages 5.0 s of audio per unit).

**Throughput, measured, chapter 8 of `daemon.epub`** (255 units, 1,206-1,219 s
of audio, 24 kHz mono, same exported voice, one run each):

| `--pocket-jobs` | wall clock | s/sentence | sentences/minute | audio / wall | peak RSS per server |
|---:|---:|---:|---:|---:|---:|
| 1 | 132.5 s | 0.52 | 115.7 | 9.2x | 774 MB |
| 2 | 118.9 s | 0.47 | 129.0 | 10.2x | 767 MB |
| 4 | 122.5 s | 0.48 | 125.2 | 9.9x | 782 MB |

The runs were repeated: 1 → 111-116 sentences/min, 2 → 127-132, 4 → 120-127.
A second server is worth ~10%; a third and fourth are not. This contradicts the
expectation that 16 cores would scale, so the explanation was measured: with
`RAYON_NUM_THREADS=2` one server uses 2.9 cores and produces 111 sentences/min,
while four capped servers use 10.1 cores and produce 127 — 3.5x the CPU for 15%
more output. The model is bandwidth-bound once one process is running, and
extra processes mostly fight each other; beyond two they also burn CPU in
thread-pool contention. **Use `--pocket-jobs 2` on this host** unless
measurements on a different machine say otherwise.

Peak RSS is ~770 MB per server (the model plus the conditioning state).
Four servers fit in the 12 GB WSL cap with room for the OS; eight (~6.2 GB)
do not leave enough headroom for the rest of the session, and export is a
separate, heavier peak. `RAYON_NUM_THREADS=2` in the environment per server cuts
the wasted CPU with no measurable loss, but the default (let each server size
its own pool) is what the table above reports.

**The WAV response is repaired.** The server streams for playback, so both the
RIFF and `data` sizes in the header are placeholders of ~2 GB. The backend
reads the format from `fmt ` and treats everything after the `data` header as
PCM; trusting the header would give every unit a frame count of ~1e9 and a
nonsense timeline. The written file is a normal 24 kHz mono 16-bit WAV, so
`_measure_plan`, the chapter splice and the alignment arithmetic are unchanged
and shared with every other engine.

A sentence whose text has no letters or digits (a separator line) gets a legal
zero-frame WAV without a request, exactly as the other engines do. A sentence
that comes back with zero PCM frames, or whose request fails twice, aborts the
run with its text and source index; there is no silent unit.

**A take that lost words is re-requested.** Pocket's sampler now and then ends a
sentence early and drops words instead of reading them faster: ten requests for
one 116-character line of the Spanish book returned 7.56 s down to 6.04 s, and
ASR on the 6.36 s take heard "de los perpiciosos" where the text says "de los
supersticiosos". Nothing in the request prevents it — the 3.3.0 server ignores a
`temperature` form field and seeds its sampler once per process, so every request
is a fresh draw — so the backend judges a take by its duration against the text
at the book's median rate of about 14 characters per second. A take under 0.8 of
that is treated as truncated, re-requested up to three times, and the longest
take is kept; every retry is logged with the unit index, the take's duration and
its ratio. On the twelve worst units of `hijos-de-dune` (those over 22.1
chars/s) the mean moved from 24.4 to 20.7 chars/s with 11 of 12 re-rendered. The
outliers that survive
are sentences the model truncates on *every* draw (measured: ten draws of one of
them stayed between 0.47 and 0.67 of the expected duration), which no number of
retries repairs. The undistilled `spanish_24l` checkpoint read both survivors
measured here in full (0.90-1.19 of the expected duration), so a render that
needs those sentences back should start there — or re-render only them with
`repair.py` (see [Repairing truncated sentences](#repairing-truncated-sentences)).

The gate now has a name for this defect: `speech_rate_high` flags a unit of at
least 40 characters whose rate clears `max(22.0, 1.5 * book median)` chars/s.
On the shipped Spanish render the old `duration_z_low` (-4, which is 78 chars/s)
flagged none of the 118 units above 22.1 chars/s; `speech_rate_high` flags all
of them, plus the handful just under that band.

`work/source.json` records `engine: "pocket"`, the voice stem, the conditioning
file's SHA-256 and the model language. `--resume` refuses a work directory where
any of those differ — two `.safetensors` files can share a stem, and the same
voice read by the English model is a different narrator. Server logs are kept
under `work/pocket/` for debugging.

## Publishing for the phone

`publish.py` copies the two artefacts into the served directory and rewrites
`index.json`; the phone then discovers what exists instead of guessing URLs:

```bash
python3 publish.py --out /tmp/ab-daemon-edge --dest ~/docker/calibre-web-automated/audiobooks \
    --device-name "Daniel Suárez - Daemon.epub" --render jorge-t07 --calibre-id 2
```

### The slug must match the Kindle's filename

The app identifies an audiobook by a slug derived from the EPUB **as the Kindle
reports it** in the open-book path (`PageMatcher.slugFor` in `core/`). The rule
is: basename, one trailing `.epub` removed (case-insensitive), lowercased,
every run of characters outside `[a-z0-9]` replaced by one `-`, then leading and
trailing `-` trimmed. Real examples:

```
Daniel Suárez - Daemon.epub        -> daniel-su-rez-daemon
Freedom(r) - Daniel Suarez.epub    -> freedom-r-daniel-suarez
Hijos de Dune - Frank Herbert.epub -> hijos-de-dune-frank-herbert
```

Publishing under a hand-typed approximation breaks that identity. The book
still appears in `index.json` and downloads, but the phone asks for a directory
and neither `audio.m4b` nor `alignment.json` is there, so it cannot play
anything. The failure is silent, which is why two books shipped unplayable
until they were republished with the right name.

`publish.py` now derives the slug instead of trusting a human to retype it:

| Option | Meaning |
|---|---|
| `--device-name NAME` | Filename or path as it sits on the Kindle; derive the slug from it and print it. |
| `--kindle IP` | Ask the Kindle (`ls /mnt/us/documents/Calibre`) which files exist, match `book.title` from `alignment.json`, and derive the slug from the one match. `--kindle-port` defaults to `9099`. |
| `--print-slug NAME` | Print the derived slug and exit; needs no `--out` or `--dest`, so scripts can use it. |
| `--slug SLUG` | Explicit override. It is still accepted, but if a derived slug is also present and differs, the publish fails naming both values. |

`--kindle` never guesses: if no file or several files match the title, it exits
with the candidate filenames. A title match is token-based, so the title
`Daemon` finds `Daniel Suárez - Daemon.epub` without matching a different book,
and accents are folded (`Suarez` finds `Suárez`). The source used is recorded in
`manifest.json` under `source` (`device_name`, or `kindle` plus `kindle_file`),
so the published identity can be audited later.

Every publish also writes `manifest.json` beside the pair with the SHA-256 and
size of both files, the render id, voice, duration and unit count. The phone
verifies both hashes once at download time and caches the result in
`verified.json`; a pair that does not match is refused with an error naming the
file, never played as if it were fine. A publication without a manifest is an
older render and still plays, unverified.

`--render` names the take (default: a UTC timestamp plus the engine). The latest
render is copied to the slug root so existing clients keep working, and every
render is retained under `<slug>/renders/<id>/` and listed in `index.json`; the
app offers the list when a book has more than one.

`--calibre-id` adds the M4B to an existing Calibre record as a format by running
`calibredb add_format` in the CWA container. Because CWA installs its Calibre
binaries at container start rather than in the image, the file is copied into
the live container, used, and removed. `--calibre-container` (default
`calibre-web-automated`) and `--calibre-library` (default `/calibre-library`)
select the target. Docker or container failures are warnings: the audiobook is
already published.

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
so the two must stay in step. Use `--device-name` or `--kindle` when publishing
instead of retyping it; `--print-slug` shows the value without publishing.

## Failure behaviour

The generator stops with a non-zero exit and a message naming the file when the
EPUB is malformed (no `META-INF/container.xml`, missing OPF or spine item, no
readable chapters), when the voice is not present in `--data-dir`, or when
`ffmpeg` fails. Qwen failures name the sentence (text and source index) and
remove the partial WAV; a sentence that reaches its token cap twice is a
failure, not a very long unit. Pocket failures name the sentence the same way;
a server that dies is restarted and the sentence retried once, and a second
failure aborts the book rather than leaving a gap. Nothing is silently skipped
or replaced with silence. Argument combinations that cannot work (a named voice
with `--engine qwen` or `--engine pocket`, a missing or misplaced reference, a
`--jobs` above 1, a Pocket voice that is not a `.safetensors`/WAV file) fail
before any audio work starts. A failed or interrupted render prunes nothing:
the work tree keeps every WAV it produced, so `--resume` can continue.

## Tests

`./run.sh test` runs pytest inside the built image:

| File | Covers |
|---|---|
| `tests/test_segment.py` | abbreviations, initials, decimals, ellipses, quote closers, missing terminal punctuation, empty input |
| `tests/test_timeline.py` | monotonic starts, `end - start == frames / rate`, chapter bounds, zero-length units |
| `tests/test_epub_text.py` | synthetic EPUB built in a temp dir: spine order, nav/NCX titles, skipped nav document, entities, inline tags |
| `tests/test_voice.py` | language-to-voice defaults, cross-engine name rejection, language mismatch warning |
| `tests/test_qwen_args.py` | Qwen engine validation: named voice, missing `--qwen-ref`, `--jobs`, gain parsing, `volumedetect` peak parsing (no GPU, no network) |
| `tests/test_qwen_sampler.py` | sampler flags and range, `source.json` round-trip, resume refusal on either temperature, token-budget floor/scale/ceiling, cap detection and the single retry with a fake generator |
| `tests/test_pocket_args.py` | Pocket engine validation: required `.safetensors`/WAV voice, `--jobs` versus `--pocket-jobs`, language mapping, flag rejection on the other engines |
| `tests/test_pocket_backend.py` | streaming WAV with placeholder sizes, per-sentence `.part` write, zero-frame separators, loud failure on silence, restart-and-retry recovery, truncated-take retry and longest-take policy, round-robin pool, pocket identity in `source.json` and resume refusal |
| `tests/test_alignment.py` | `source_index` points at the pre-drop WAV name even when a zero-frame unit shifts the positional index |
| `tests/test_prune.py` | pruning after a finished render and after a merge, `--keep-units`, slice mode never pruning, resume refusal on a pruned `source.json`, byte-identical alignment with and without pruning, a failed mux and a rejected `--qa-strict` gate both keeping the work tree |
| `tests/test_qa.py` | every gate signal on a synthetic render: duration outliers both ways, silence arms, near-silence, clipping, repeated text, token cap, the truncation rate (`speech_rate_high`) and its short-text exclusion |
| `tests/test_repair.py` | repair selection against a synthetic alignment (floor, relative threshold, median population, short-text exclusion, `source_index` paths), dry run versus `--apply`, the longer-take-only rule, sample-rate rejection, per-unit failures and backend restart, and derived files left byte-identical |
