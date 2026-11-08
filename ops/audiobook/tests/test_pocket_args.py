"""Pocket TTS arguments: every mistake dies before a model is loaded.

Pocket runs a server that takes ~20 s to load 0.5 GB of weights, so an argument
combination that cannot work must be rejected on the command line, not after the
first sentence of a book.
"""

import argparse
from pathlib import Path

import generate
import pytest


def _check(*args, **kwargs):
    generate.check_engine_args(*args, **kwargs)


def test_pocket_engine_is_selectable():
    assert "pocket" in generate.VOICE_TABLES


def test_pocket_has_no_default_voice():
    # The conditioning file is the voice; there is no language-to-name table.
    assert generate.resolve_voice(None, "es", "pocket") == (None, None)


def test_named_voice_rejected_by_the_pocket_engine():
    with pytest.raises(SystemExit) as excinfo:
        generate.resolve_voice("es_MX-claude-high", "es", "pocket")
    assert "--pocket-voice" in str(excinfo.value)


def test_pocket_requires_a_conditioning_file():
    with pytest.raises(SystemExit) as excinfo:
        _check("pocket", None, None, 1)
    assert "--pocket-voice" in str(excinfo.value)


def test_pocket_accepts_safetensors_and_wav():
    _check("pocket", None, None, 1, pocket_voice="ref.safetensors")
    _check("pocket", None, None, 1, pocket_voice="ref.wav")


@pytest.mark.parametrize("suffix", ["mp3", "flac", "onnx", ""])
def test_pocket_rejects_other_voice_formats(suffix):
    with pytest.raises(SystemExit) as excinfo:
        _check("pocket", None, None, 1, pocket_voice=f"ref.{suffix}")
    assert "safetensors" in str(excinfo.value)


def test_pocket_rejects_a_named_voice_in_argument_validation():
    with pytest.raises(SystemExit) as excinfo:
        _check("pocket", "es_MX-claude-high", None, 1, pocket_voice="ref.wav")
    assert "--voice" in str(excinfo.value)


def test_pocket_points_at_pocket_jobs_instead_of_the_generic_worker_flag():
    # --jobs would mean parallel generate.py processes; the pool lives inside
    # one, so the two knobs must not silently alias.
    with pytest.raises(SystemExit) as excinfo:
        _check("pocket", None, None, 4, pocket_voice="ref.wav")
    assert "--pocket-jobs" in str(excinfo.value)


def test_pocket_jobs_must_be_positive():
    with pytest.raises(SystemExit) as excinfo:
        _check("pocket", None, None, 1, pocket_voice="ref.wav", pocket_jobs=0)
    assert "--pocket-jobs" in str(excinfo.value)


def test_pocket_rejects_the_qwen_reference():
    with pytest.raises(SystemExit) as excinfo:
        _check("pocket", None, "ref.wav", 1, pocket_voice="voice.wav")
    assert "--qwen-ref" in str(excinfo.value)


@pytest.mark.parametrize(
    "kwargs",
    [
        {"pocket_voice": "ref.wav"},
        {"pocket_bin": "/opt/pocket-tts"},
        {"pocket_language": "spanish"},
        {"pocket_jobs": 2},
    ],
)
def test_pocket_flags_are_rejected_by_the_other_engines(kwargs):
    with pytest.raises(SystemExit) as excinfo:
        _check("piper", None, None, 1, **kwargs)
    assert "--engine pocket" in str(excinfo.value)


def test_pocket_language_maps_iso_subtags_to_model_names():
    assert generate.pocket_language("es") == "spanish"
    assert generate.pocket_language("en") == "english"
    assert generate.pocket_language("pt") == "portuguese"


def test_unknown_epub_language_asks_for_the_flag():
    with pytest.raises(SystemExit) as excinfo:
        generate.pocket_language("und")
    assert "--pocket-language" in str(excinfo.value)


def test_pocket_language_flag_accepts_both_spellings():
    assert generate.parse_pocket_language("spanish") == "spanish"
    assert generate.parse_pocket_language("Spanish") == "spanish"
    assert generate.parse_pocket_language("es") == "spanish"


def test_pocket_language_flag_rejects_an_unknown_model():
    with pytest.raises(argparse.ArgumentTypeError) as excinfo:
        generate.parse_pocket_language("klingon")
    assert "spanish" in str(excinfo.value)


def test_pocket_voice_name_is_the_file_stem():
    assert generate.pocket_voice_name(Path("/voices/owner.safetensors")) == "owner"
    assert generate.pocket_voice_name(Path("/voices/owner.wav")) == "owner"


def test_pocket_flags_default_to_none_so_they_can_be_detected():
    args = generate._parse_args(
        [
            "--epub", "book.epub",
            "--out", "out",
            "--engine", "pocket",
            "--pocket-voice", "ref.safetensors",
        ]
    )
    assert args.pocket_bin is None
    assert args.pocket_language is None
    assert args.pocket_jobs is None
    assert args.pocket_voice == "ref.safetensors"


def test_pocket_language_flag_is_normalised_at_parse_time():
    args = generate._parse_args(
        [
            "--epub", "book.epub",
            "--out", "out",
            "--engine", "pocket",
            "--pocket-voice", "ref.safetensors",
            "--pocket-language", "es",
            "--pocket-jobs", "3",
        ]
    )
    assert args.pocket_language == "spanish"
    assert args.pocket_jobs == 3
