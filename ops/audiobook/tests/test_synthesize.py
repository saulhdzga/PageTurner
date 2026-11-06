"""Synthesis writes a legal WAV even when a unit produces no audio.

Real books contain decorative separators, page furniture and stray glyphs that
phonemize to nothing. Piper then emits no chunk, so the WAV header is never
written, and wave.close() raises "# channels not specified" - which killed a
17-minute run of a real book. The format must be declared before synthesizing.
"""

import wave

import generate


class SilentVoice:
    """Stands in for a PiperVoice whose phonemizer yields no audio."""

    class config:
        sample_rate = 22050

    def synthesize_wav(self, text, handle):
        return None


class BrokenVoice:
    class config:
        sample_rate = 22050

    def synthesize_wav(self, text, handle):
        raise RuntimeError("onnx exploded")


def test_empty_synthesis_yields_a_valid_zero_frame_wav(tmp_path, monkeypatch):
    monkeypatch.setattr(generate, "_load_voice", lambda path: SilentVoice())
    target = tmp_path / "unit.wav"

    generate._synthesize(("...", str(target), "unused.onnx"))

    assert target.is_file()
    with wave.open(str(target), "rb") as handle:
        assert handle.getnchannels() == 1
        assert handle.getsampwidth() == 2
        assert handle.getframerate() == 22050
        assert handle.getnframes() == 0


def test_failure_removes_the_partial_file_and_names_the_text(tmp_path, monkeypatch):
    monkeypatch.setattr(generate, "_load_voice", lambda path: BrokenVoice())
    target = tmp_path / "unit.wav"

    try:
        generate._synthesize(("A doomed sentence.", str(target), "unused.onnx"))
    except RuntimeError as exc:
        assert "A doomed sentence." in str(exc)
    else:
        raise AssertionError("expected the failure to propagate")

    assert not target.exists()
    assert not target.with_suffix(target.suffix + ".part").exists()


def test_edge_punctuation_only_produces_a_silent_unit(tmp_path):
    """Edge returns no audio for "?", which used to abort a whole book.

    The guard runs before any network call, so this test needs none.
    """
    import asyncio

    import generate

    target = tmp_path / "unit.wav"
    asyncio.run(generate._edge_unit("?", str(target), "es-MX-JorgeNeural",
                                   asyncio.Semaphore(1)))

    assert target.is_file()
    with wave.open(str(target), "rb") as handle:
        assert handle.getframerate() == generate.EDGE_SAMPLE_RATE
        assert handle.getnframes() == 0
