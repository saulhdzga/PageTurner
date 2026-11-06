"""Qwen engine arguments: rejected before any GPU work starts.

The engine itself cannot run in this image (no torch, no GPU), but every
mistake that would otherwise surface after a 2.4 GB model load must fail on
the command line instead.
"""

import argparse

import generate
import pytest


def test_qwen_engine_is_selectable():
    assert "qwen" in generate.VOICE_TABLES


def test_qwen_has_no_default_voice():
    # The reference clip is the voice; there is no language-to-name table.
    assert generate.resolve_voice(None, "es", "qwen") == (None, None)


def test_named_voice_rejected_by_the_qwen_engine():
    with pytest.raises(SystemExit) as excinfo:
        generate.resolve_voice("es_MX-claude-high", "es", "qwen")
    assert "--qwen-ref" in str(excinfo.value)


def test_qwen_requires_a_reference():
    with pytest.raises(SystemExit) as excinfo:
        generate.check_engine_args("qwen", None, None, 1)
    assert "--qwen-ref" in str(excinfo.value)


def test_qwen_rejects_a_named_voice_in_argument_validation():
    with pytest.raises(SystemExit) as excinfo:
        generate.check_engine_args("qwen", "es_MX-claude-high", "ref.wav", 1)
    assert "--voice" in str(excinfo.value)


def test_qwen_rejects_more_than_one_job():
    # Each worker would load its own 2.4 GB copy of the model.
    with pytest.raises(SystemExit) as excinfo:
        generate.check_engine_args("qwen", None, "ref.wav", 2)
    assert "--jobs 1" in str(excinfo.value)


def test_qwen_reference_is_rejected_by_the_other_engines():
    with pytest.raises(SystemExit) as excinfo:
        generate.check_engine_args("piper", None, "ref.wav", 1)
    assert "--engine qwen" in str(excinfo.value)


def test_qwen_reference_gain_parses_decibels():
    assert generate.parse_gain("-3.5") == -3.5
    assert generate.parse_gain("0") == 0.0
    assert generate.parse_gain("+11.5") == 11.5


@pytest.mark.parametrize("value", ["loud", "", "nan", "inf", "-inf"])
def test_qwen_reference_gain_rejects_junk_or_non_finite_values(value):
    with pytest.raises(argparse.ArgumentTypeError):
        generate.parse_gain(value)


def test_qwen_reference_gain_defaults_to_automatic_normalisation():
    args = generate._parse_args(
        [
            "--epub", "book.epub",
            "--out", "out",
            "--engine", "qwen",
            "--qwen-ref", "ref.wav",
        ]
    )
    assert args.qwen_ref_gain is None


def test_bad_gain_fails_argument_parsing():
    with pytest.raises(SystemExit):
        generate._parse_args(
            [
                "--epub", "book.epub",
                "--out", "out",
                "--engine", "qwen",
                "--qwen-ref", "ref.wav",
                "--qwen-ref-gain", "loud",
            ]
        )


def test_volumedetect_peak_is_read_from_ffmpeg_output():
    stderr = "[Parsed_volumedetect_0 @ 0x1] max_volume: -12.6 dB\n"
    assert generate.parse_max_volume(stderr) == -12.6


def test_volumedetect_rejects_a_silent_reference():
    with pytest.raises(ValueError):
        generate.parse_max_volume("[Parsed_volumedetect_0 @ 0x1] max_volume: -inf dB\n")
