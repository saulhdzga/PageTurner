"""Pocket TTS backend: streaming WAVs, per-sentence writes and recovery.

The real engine needs a network download and ~0.5 GB of weights, so nothing in
this file starts it. The pieces that must be right for a book to be resumable
are exercised with fake payloads and fake workers: the placeholder WAV sizes the
server streams with, the .part rename, the loud failure on silence, and the
one-restart policy that turns a dead server into a retried sentence instead of a
dead book.
"""

import json
import struct
import wave
from pathlib import Path

import generate
import pytest

RATE = 24000


def streaming_wav(pcm: bytes, *, rate: int = RATE, channels: int = 1, bits: int = 16) -> bytes:
    """A response shaped like `pocket-tts serve`: real fmt, placeholder sizes.

    The server streams for playback, so it writes ~2 GB into both the RIFF and
    data size fields regardless of the clip length. The parser has to ignore
    them, which is exactly what this fixture pins.
    """
    block = channels * bits // 8
    header = bytearray()
    header += b"RIFF" + (2_000_000_000).to_bytes(4, "little") + b"WAVE"
    header += b"fmt " + (16).to_bytes(4, "little")
    header += struct.pack(
        "<HHIIHH", 1, channels, rate, rate * block, block, bits
    )
    header += b"data" + (2_000_000_000).to_bytes(4, "little")
    return bytes(header) + pcm


def pcm(seconds: float = 0.1, rate: int = RATE) -> bytes:
    return b"\x01\x00" * int(seconds * rate)


def frames(path: Path) -> tuple[int, int, int]:
    with wave.open(str(path), "rb") as handle:
        return handle.getnframes(), handle.getframerate(), handle.getnchannels()


# --- payload parsing -------------------------------------------------------


def test_placeholder_sizes_do_not_corrupt_the_frame_count():
    payload = streaming_wav(pcm(0.25))

    data, channels, width, rate = generate._pocket_pcm(payload)

    assert (channels, width, rate) == (1, 2, RATE)
    assert len(data) == int(0.25 * RATE) * 2


def test_the_rate_comes_from_the_fmt_chunk_not_a_constant():
    payload = streaming_wav(pcm(0.1, rate=22050), rate=22050)

    _data, _channels, _width, rate = generate._pocket_pcm(payload)

    assert rate == 22050


def test_a_partial_frame_is_dropped_rather_than_written():
    payload = streaming_wav(pcm(0.1) + b"\x01")

    data, *_ = generate._pocket_pcm(payload)

    assert len(data) % 2 == 0


def test_garbage_is_rejected():
    with pytest.raises(ValueError):
        generate._pocket_pcm(b"<html>not a wav</html>")


def test_missing_data_chunk_is_rejected():
    header = (
        b"RIFF" + (0).to_bytes(4, "little") + b"WAVE"
        + b"fmt " + (16).to_bytes(4, "little")
        + struct.pack("<HHIIHH", 1, 1, RATE, RATE * 2, 2, 16)
    )
    with pytest.raises(ValueError):
        generate._pocket_pcm(header)


# --- one sentence ----------------------------------------------------------


def test_one_sentence_is_written_with_the_part_rename(tmp_path):
    target = tmp_path / "unit_000001.wav"

    generate._pocket_unit(
        "Una frase.", str(target), lambda text: streaming_wav(pcm(0.2)), 1
    )

    count, rate, channels = frames(target)
    assert (count, rate, channels) == (4800, RATE, 1)
    assert not target.with_suffix(target.suffix + ".part").exists()


def test_a_sentence_with_no_audio_fails_loudly_and_leaves_nothing(tmp_path):
    target = tmp_path / "unit_000002.wav"

    with pytest.raises(RuntimeError) as excinfo:
        generate._pocket_unit(
            "Silencio total.", str(target), lambda text: streaming_wav(b""), 2
        )

    message = str(excinfo.value)
    assert "unit 2" in message
    assert "Silencio total." in message
    assert not target.exists()
    assert not target.with_suffix(target.suffix + ".part").exists()


def test_punctuation_only_units_never_reach_the_backend(tmp_path):
    target = tmp_path / "unit_000003.wav"
    calls = []

    def render(text):
        calls.append(text)
        raise AssertionError("the backend must not be called for punctuation")

    generate._pocket_unit("— ... —", str(target), render, 3)

    assert calls == []
    count, rate, channels = frames(target)
    assert (count, rate, channels) == (0, generate.POCKET_SAMPLE_RATE, 1)


# --- crash recovery --------------------------------------------------------


class FakeWorker:
    def __init__(self, render):
        self._render = render
        self.restarts = 0

    def render(self, text):
        return self._render(text)

    def restart(self):
        self.restarts += 1


def test_a_dead_backend_is_restarted_and_the_sentence_retried(tmp_path):
    target = tmp_path / "unit_000004.wav"
    attempts = {"n": 0}

    def render(text):
        attempts["n"] += 1
        if attempts["n"] == 1:
            raise generate._PocketBackendError("connection refused")
        return streaming_wav(pcm(0.05))

    worker = FakeWorker(render)

    generate._pocket_unit_with_restart(worker, "Otra frase.", str(target), 4)

    assert worker.restarts == 1
    assert attempts["n"] == 2
    assert target.is_file()


def test_two_backend_failures_abort_naming_the_unit(tmp_path):
    target = tmp_path / "unit_000005.wav"

    def render(text):
        raise generate._PocketBackendError("still dead")

    worker = FakeWorker(render)

    with pytest.raises(RuntimeError) as excinfo:
        generate._pocket_unit_with_restart(worker, "Frase perdida.", str(target), 5)

    message = str(excinfo.value)
    assert "unit 5" in message
    assert "twice" in message
    assert not target.exists()


def test_a_restart_that_fails_names_the_sentence(tmp_path):
    target = tmp_path / "unit_000006.wav"

    def render(text):
        raise generate._PocketBackendError("dead")

    def restart():
        raise generate._PocketBackendError("cannot start")

    worker = FakeWorker(render)
    worker.restart = restart

    with pytest.raises(RuntimeError) as excinfo:
        generate._pocket_unit_with_restart(worker, "Frase sexta.", str(target), 6)

    message = str(excinfo.value)
    assert "unit 6" in message
    assert "Frase sexta." in message
    assert "restart" in message


# --- the pool --------------------------------------------------------------


class FakePoolWorker(FakeWorker):
    """Counts rendered sentences so the round-robin split is observable."""

    instances: list["FakePoolWorker"] = []

    def __init__(self, config, log_dir, index):
        self.index = index
        self.calls = 0
        self.instances.append(self)
        super().__init__(lambda text: streaming_wav(pcm(0.02)))

    def start(self):
        pass

    def stop(self):
        pass

    def render(self, text):
        self.calls += 1
        return super().render(text)


def test_the_pool_writes_every_sentence_and_uses_every_worker(tmp_path):
    FakePoolWorker.instances = []
    config = generate.PocketConfig(
        binary="pocket-tts",
        voice=tmp_path / "ref.safetensors",
        language="spanish",
        workers=2,
    )
    jobs = [
        (f"Frase {index}.", str(tmp_path / f"unit_{index:05d}.wav"), index)
        for index in range(6)
    ]

    pool = generate._PocketPool(config, tmp_path, worker_factory=FakePoolWorker)
    pool.start()
    try:
        pool.map(jobs)
    finally:
        pool.stop()

    assert all(Path(path).is_file() for _text, path, _index in jobs)
    assert len(FakePoolWorker.instances) == 2
    assert all(worker.calls > 0 for worker in FakePoolWorker.instances)
    assert sum(worker.calls for worker in FakePoolWorker.instances) == 6


# --- resume identity -------------------------------------------------------


def _check(
    work,
    resume,
    *,
    engine="pocket",
    voice="owner",
    voice_sha="voicehash",
    language="spanish",
):
    generate._check_source(
        work,
        "sourcesha",
        voice,
        engine,
        resume,
        None,
        generate.normalize.VERSION,
        generate.QwenSampler(),
        pocket_voice_sha=voice_sha,
        pocket_language=language,
    )


def test_manifest_records_the_pocket_voice_and_language(tmp_path):
    _check(tmp_path, False)

    recorded = json.loads((tmp_path / "source.json").read_text(encoding="utf-8"))
    assert recorded["engine"] == "pocket"
    assert recorded["voice"] == "owner"
    assert recorded["pocket_voice_sha256"] == "voicehash"
    assert recorded["pocket_language"] == "spanish"


def test_resume_accepts_the_same_voice_and_language(tmp_path):
    _check(tmp_path, False)
    _check(tmp_path, True)  # must not raise


def test_resume_refuses_a_different_voice_file(tmp_path):
    _check(tmp_path, False)

    with pytest.raises(SystemExit) as excinfo:
        _check(tmp_path, True, voice_sha="otherhash")

    message = str(excinfo.value)
    assert "two voices" in message
    assert "pocket" in message


def test_resume_refuses_a_different_language(tmp_path):
    _check(tmp_path, False)

    with pytest.raises(SystemExit) as excinfo:
        _check(tmp_path, True, language="english")

    assert "pocket" in str(excinfo.value)


def test_resume_refuses_a_work_directory_from_another_engine(tmp_path):
    _check(tmp_path, False)
    # The voice stem happens to match, so only the engine can catch this.
    with pytest.raises(SystemExit) as excinfo:
        generate._check_source(
            tmp_path,
            "sourcesha",
            "owner",
            "qwen",
            True,
            "refhash",
            generate.normalize.VERSION,
            generate.QwenSampler(),
        )
    assert "different source or voice" in str(excinfo.value)
