"""Qwen sampler configuration, run identity and length-aware token caps.

The measured choice is 0.7 / 0.5: same wall time as the old 0.9 / 0.9, no
degenerate units and half the pitch variance. These tests pin the flags, the
resume guard that keeps one book on one sampler, the per-sentence token budget
and the single retry that stops a runaway from becoming 80 s of silence.
"""

import argparse
import json

import generate
import pytest

RATE = generate.QWEN_SAMPLE_RATE


def _parse(*extra):
    return generate._parse_args(
        [
            "--epub", "book.epub",
            "--out", "out",
            "--engine", "qwen",
            "--qwen-ref", "ref.wav",
            *extra,
        ]
    )


class FakeAudio:
    """Only what the cap detector needs: a frame count."""

    def __init__(self, frames):
        self.frames = frames

    def __len__(self):
        return self.frames


def _manifest(work, sampler=None, **overrides):
    """Write the identity a previous run would have left behind."""
    data = {
        "source_sha256": "sha",
        "voice": "voice",
        "engine": "qwen",
        "qwen_ref_sha256": "refsha",
        "normalizer": 1,
    }
    if sampler is not None:
        data.update(sampler.as_manifest())
    data.update(overrides)
    (work / "source.json").write_text(json.dumps(data), encoding="utf-8")


def _check(work, resume, sampler):
    generate._check_source(
        work, "sha", "voice", "qwen", resume, "refsha", 1, sampler
    )


# --- flags and validation -------------------------------------------------


def test_sampler_flags_default_to_the_measured_pair():
    args = _parse()
    assert args.qwen_temperature == 0.7
    assert args.qwen_subtalker_temperature == 0.5
    assert generate.QWEN_GENERATE["temperature"] == 0.7
    assert generate.QWEN_GENERATE["subtalker_temperature"] == 0.5


def test_sampler_flags_accept_explicit_values():
    args = _parse(
        "--qwen-temperature", "0.6",
        "--qwen-subtalker-temperature", "0.4",
    )
    assert args.qwen_temperature == 0.6
    assert args.qwen_subtalker_temperature == 0.4


def test_upper_bound_of_the_range_is_allowed():
    assert generate.parse_temperature("1") == 1.0


@pytest.mark.parametrize(
    "value", ["0", "-0.1", "1.01", "nan", "inf", "-inf", "warm", ""]
)
def test_temperatures_outside_the_range_are_rejected(value):
    with pytest.raises(argparse.ArgumentTypeError):
        generate.parse_temperature(value)


def test_bad_temperature_fails_argument_parsing():
    with pytest.raises(SystemExit):
        _parse("--qwen-temperature", "hot")


# --- source.json identity and --resume ------------------------------------


def test_manifest_records_both_temperatures(tmp_path):
    sampler = generate.QwenSampler(temperature=0.65, subtalker_temperature=0.45)
    _check(tmp_path, False, sampler)

    recorded = json.loads((tmp_path / "source.json").read_text(encoding="utf-8"))
    assert recorded["qwen_temperature"] == 0.65
    assert recorded["qwen_subtalker_temperature"] == 0.45


def test_resume_accepts_the_same_sampler(tmp_path):
    sampler = generate.QwenSampler(0.7, 0.5)
    _manifest(tmp_path, sampler)
    _check(tmp_path, True, sampler)  # must not raise


def test_resume_refuses_a_temperature_mismatch(tmp_path):
    _manifest(tmp_path, generate.QwenSampler(0.7, 0.5))

    with pytest.raises(SystemExit) as excinfo:
        _check(tmp_path, True, generate.QwenSampler(0.9, 0.5))

    message = str(excinfo.value)
    assert "0.7 / 0.5" in message
    assert "0.9 / 0.5" in message
    assert "temperature" in message


def test_resume_refuses_a_subtalker_mismatch(tmp_path):
    _manifest(tmp_path, generate.QwenSampler(0.7, 0.5))

    with pytest.raises(SystemExit) as excinfo:
        _check(tmp_path, True, generate.QwenSampler(0.7, 0.9))

    message = str(excinfo.value)
    assert "0.7 / 0.5" in message
    assert "0.7 / 0.9" in message
    assert "subtalker" in message


def test_resume_refuses_a_manifest_from_before_the_flags(tmp_path):
    # The old hardcoded pair was 0.9 / 0.9; a missing value means that run,
    # not an unknown sampler, so the new default cannot resume into it.
    _manifest(tmp_path)

    with pytest.raises(SystemExit) as excinfo:
        _check(tmp_path, True, generate.QwenSampler(0.7, 0.5))

    message = str(excinfo.value)
    assert "0.9 / 0.9" in message
    assert "0.7 / 0.5" in message


def test_piper_resume_ignores_sampler_values(tmp_path):
    # The flag only shapes Qwen; a Piper work directory must still resume.
    _manifest(
        tmp_path,
        voice="es_MX-claude-high",
        engine="piper",
        qwen_ref_sha256=None,
        qwen_temperature=0.1,
        qwen_subtalker_temperature=0.1,
    )
    generate._check_source(
        tmp_path, "sha", "es_MX-claude-high", "piper", True, None, 1,
        generate.QwenSampler(0.7, 0.5),
    )


# --- length-aware token budget --------------------------------------------


def test_short_line_uses_the_floor():
    assert generate.qwen_token_budget("—Al daemon.") == generate.QWEN_TOKEN_BUDGET_FLOOR


def test_budget_scales_with_sentence_length():
    short = generate.qwen_token_budget("Una frase corta.")
    medium = generate.qwen_token_budget("palabra " * 40)
    long = generate.qwen_token_budget("palabra " * 120)
    assert short < medium < long


def test_budget_is_the_headroom_multiple_of_the_estimate():
    # 140 characters at 12 chars/s = 11.67 s = 140 tokens; headroom x2.5 = 350.
    assert generate.qwen_token_budget("x" * 140) == 350


def test_budget_never_exceeds_the_model_ceiling():
    assert generate.qwen_token_budget("palabra " * 10_000) == 1024


def test_budget_ceiling_is_the_model_constant():
    assert generate.QWEN_MAX_NEW_TOKENS == 1024
    assert generate.qwen_token_budget("x" * 2000) == generate.QWEN_MAX_NEW_TOKENS


# --- cap detection and the single retry -----------------------------------


def test_a_sequence_near_the_budget_counts_as_capped():
    cap = int(generate.qwen_cap_seconds(128) * RATE * 0.96)
    assert generate.qwen_reached_cap(cap, RATE, 128)


def test_ordinary_audio_is_not_capped():
    ordinary = int(generate.qwen_cap_seconds(128) * RATE * 0.5)
    assert not generate.qwen_reached_cap(ordinary, RATE, 128)


def test_cap_detection_rejects_a_bad_rate():
    with pytest.raises(ValueError):
        generate.qwen_reached_cap(1, 0, 128)


def test_a_capped_sentence_is_retried_once_at_double_the_budget():
    budgets = []
    text = "A short line."  # below the floor, so the first budget is 128

    def fake_generate(max_new_tokens):
        budgets.append(max_new_tokens)
        if max_new_tokens == generate.QWEN_TOKEN_BUDGET_FLOOR:
            frames = int(generate.qwen_cap_seconds(max_new_tokens) * RATE * 0.99)
        else:
            frames = 100
        return FakeAudio(frames), RATE

    audio, rate = generate._qwen_render_capped(
        fake_generate, text, 7, generate.QwenSampler()
    )

    assert budgets == [128, 256]
    assert len(audio) == 100
    assert rate == RATE


def test_hitting_the_cap_twice_falls_back_to_the_hard_limit_instead_of_aborting():
    """One degenerate sentence must not kill a twenty-hour render.

    It is retried at double the budget, then at the model ceiling; the result
    is kept and the QA gate is what reports it afterwards.
    """
    budgets = []

    def fake_generate(max_new_tokens):
        budgets.append(max_new_tokens)
        frames = int(generate.qwen_cap_seconds(max_new_tokens) * RATE * 0.99)
        return FakeAudio(frames), RATE

    audio, rate = generate._qwen_render_capped(
        fake_generate, "—Al daemon.", 9840, generate.QwenSampler()
    )

    assert budgets == [128, 256, generate.QWEN_MAX_NEW_TOKENS]
    assert rate == RATE
    assert len(audio) == int(generate.qwen_cap_seconds(generate.QWEN_MAX_NEW_TOKENS) * RATE * 0.99)


def test_audio_below_the_cap_is_used_without_a_retry():
    budgets = []

    def fake_generate(max_new_tokens):
        budgets.append(max_new_tokens)
        return FakeAudio(100), RATE

    audio, _ = generate._qwen_render_capped(
        fake_generate, "A short line.", 0, generate.QwenSampler()
    )

    assert budgets == [generate.QWEN_TOKEN_BUDGET_FLOOR]
    assert len(audio) == 100
