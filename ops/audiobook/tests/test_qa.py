"""Synthetic-render tests for the QA gate.

Each test builds the smallest WAV set that exercises one signal. The real
render is exercised manually (see the feature task); these tests exist so a
threshold or mapping change fails loudly without waiting for a 19-hour book.
"""

from __future__ import annotations

import array
import json
import sys
import wave
from pathlib import Path

import pytest

import qa


RATE = 1000


def _write_wav(path: Path, samples: list[int], rate: int = RATE) -> None:
    """Write mono 16-bit PCM, the format every engine in this pipeline uses."""
    path.parent.mkdir(parents=True, exist_ok=True)
    pcm = array.array("h", samples)
    if sys.byteorder == "big":
        pcm.byteswap()
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
        handle.writeframes(pcm.tobytes())


def _tone(frames: int, amplitude: int = 12000) -> list[int]:
    """Square wave: peak and RMS both equal `amplitude`, and no silent edge."""
    return [amplitude if index % 2 == 0 else -amplitude for index in range(frames)]


def _build(
    tmp_path: Path,
    specs: list[dict],
    *,
    engine: str = "piper",
    rate: int = RATE,
) -> Path:
    """Write alignment.json plus one WAV per spec, in synthesis order."""
    units: list[dict] = []
    start = 0.0
    for position, spec in enumerate(specs):
        frames = int(spec["frames"])
        duration = frames / rate
        units.append(
            {
                "index": position,
                "chapter": spec.get("chapter", 0),
                "paragraph": 0,
                "sentence": position,
                "text": spec["text"],
                "start": start,
                "end": start + duration,
            }
        )
        start += duration
        file_index = spec.get("file_index", position)
        _write_wav(
            tmp_path / "work" / "units" / "chapter_0000" / f"unit_{file_index:05d}.wav",
            spec["samples"],
            rate,
        )

    alignment = {
        "schema": 1,
        "voice": {"engine": engine, "sample_rate": rate},
        "units": units,
        "chapters": [],
    }
    (tmp_path / "alignment.json").write_text(
        json.dumps(alignment, ensure_ascii=False), encoding="utf-8"
    )
    return tmp_path


def _report(tmp_path: Path, **kwargs) -> dict:
    return qa.analyse(tmp_path / "alignment.json", tmp_path / "work" / "units", **kwargs)


def _reasons(report: dict) -> set[str]:
    return {entry["reason"] for entry in report["flagged"]}


def _normal_specs(count: int = 30) -> list[dict]:
    """Units with a nearly constant rate and healthy levels.

    The tiny variation keeps MAD above zero, which is what a real book has;
    identical values would take the degenerate-sigma fallback and hide the
    maths under test.
    """
    specs = []
    for index in range(count):
        frames = 1000 + (index % 3) * 10
        specs.append(
            {
                "text": f"Unique sentence number {index}.",
                "frames": frames,
                "samples": _tone(frames),
            }
        )
    return specs


def test_clean_render_has_no_flags(tmp_path):
    _build(tmp_path, _normal_specs())
    report = _report(tmp_path)

    assert report["units"] == 30
    assert report["flagged"] == []
    assert report["summary"]["flagged_units"] == 0


def test_runaway_duration_flags_the_long_unit(tmp_path):
    specs = _normal_specs(40)
    specs.append(
        {
            "text": "This sentence runs away from the model.",
            "frames": 20000,
            "samples": _tone(20000),
        }
    )
    _build(tmp_path, specs)
    report = _report(tmp_path)

    entries = [entry for entry in report["flagged"] if entry["reason"] == "duration_z_high"]
    assert len(entries) == 1
    assert entries[0]["index"] == 40
    assert entries[0]["score"] > qa.THRESHOLDS.duration_z_high
    assert entries[0]["chars"] == 39


def test_truncated_duration_flags_the_short_unit(tmp_path):
    specs = _normal_specs(40)
    specs.append(
        {
            "text": "This sentence was cut off before it ended.",
            "frames": 100,
            "samples": _tone(100),
        }
    )
    _build(tmp_path, specs)
    report = _report(tmp_path)

    entries = [entry for entry in report["flagged"] if entry["reason"] == "duration_z_low"]
    assert len(entries) == 1
    assert entries[0]["index"] == 40
    assert entries[0]["score"] < qa.THRESHOLDS.duration_z_low


def test_leading_and_trailing_silence_are_separate_signals(tmp_path):
    # 2.5 s of silence at the edge is above the absolute floor that separates
    # padding from a dead head/tail; 0.5 s no longer is (see the padding tests
    # below), so the fixture has to be long enough to be a real defect.
    leading = [0] * 2500 + _tone(500)
    trailing = _tone(500) + [0] * 2500
    thresholds = qa.Thresholds(
        duration_z_high=1e9,
        duration_z_low=-1e9,
        near_silent_peak_dbfs=-1e9,
        near_silent_rms_dbfs=-1e9,
        clipping_ratio=1e9,
        repeat_ratio_high=1e9,
        repeat_ratio_low=0.0,
    )
    specs = [
        {"text": "A unit with leading silence.", "frames": 3000, "samples": leading},
        {"text": "A unit with trailing silence.", "frames": 3000, "samples": trailing},
    ]
    _build(tmp_path, specs)
    report = _report(tmp_path, thresholds=thresholds)

    assert "leading_silence" in _reasons(report)
    assert "trailing_silence" in _reasons(report)
    assert report["summary"]["by_reason"]["leading_silence"] == 1
    assert report["summary"]["by_reason"]["trailing_silence"] == 1


def test_silence_ratio_exactly_at_threshold_flags(tmp_path):
    # Half the unit silent, and 2.5 s of absolute silence, which clears both
    # arms of the rule.
    samples = [0] * 2500 + _tone(2500)
    thresholds = qa.Thresholds(
        duration_z_high=1e9,
        duration_z_low=-1e9,
        near_silent_peak_dbfs=-1e9,
        near_silent_rms_dbfs=-1e9,
        clipping_ratio=1e9,
    )
    _build(tmp_path, [{"text": "Boundary case.", "frames": 5000, "samples": samples}])
    report = _report(tmp_path, thresholds=thresholds)

    assert report["summary"]["by_reason"].get("leading_silence") == 1


def test_padding_sized_trailing_silence_is_not_flagged(tmp_path):
    """Edge pads short lines with up to ~1.5 s of tail; that is not a defect.

    Every one of the 456 trailing-silence flags on the real Edge render was a
    one-word line padded to the engine's 1.872 s floor, so the ratio alone was
    measuring padding (1.536 s / 1.872 s = 0.82) and not the performance.
    """
    samples = _tone(500) + [0] * 1500
    _build(
        tmp_path,
        [{"text": "—¿Qué?", "frames": 2000, "samples": samples}],
    )
    report = _report(tmp_path)

    assert report["flagged"] == []
    assert report["summary"]["by_reason"] == {}


def test_padding_sized_leading_silence_is_not_flagged(tmp_path):
    """Qwen pads short lines with up to ~0.7 s of head; that is not a defect."""
    samples = [0] * 700 + _tone(500)
    _build(
        tmp_path,
        [{"text": "—¿No?", "frames": 1200, "samples": samples}],
    )
    report = _report(tmp_path)

    assert "leading_silence" not in _reasons(report)


def test_long_silent_tail_is_flagged_by_absolute_runaway(tmp_path):
    """A long dead tail is caught even when the ratio stays under 0.5."""
    samples = _tone(9000) + [0] * 4000
    _build(
        tmp_path,
        [
            {
                "text": "Este silencio final es un defecto de la síntesis.",
                "frames": 13000,
                "samples": samples,
            }
        ],
    )
    report = _report(tmp_path)

    entries = [
        entry for entry in report["flagged"] if entry["reason"] == "trailing_silence"
    ]
    assert len(entries) == 1
    assert entries[0]["silence_seconds"] == pytest.approx(4.0, abs=0.01)
    assert entries[0]["silence_ratio"] < qa.THRESHOLDS.trailing_silence_ratio


def test_short_text_skips_the_per_character_z_score(tmp_path):
    """A two-character line at 2 s must not score z=50 on seconds/character."""
    specs = _normal_specs(20)
    specs.append({"text": "O…", "frames": 2000, "samples": _tone(2000)})
    _build(tmp_path, specs)
    report = _report(tmp_path)

    assert report["flagged"] == []


def test_short_text_runaway_is_caught_by_the_absolute_bound(tmp_path):
    specs = _normal_specs(20)
    specs.append(
        {
            "text": "—Dios…",
            "frames": 12000,  # 12 s: past short_text_max_seconds
            "samples": _tone(12000),
        }
    )
    _build(tmp_path, specs)
    report = _report(tmp_path)

    entries = [
        entry
        for entry in report["flagged"]
        if entry["reason"] == "duration_short_high"
    ]
    assert len(entries) == 1
    assert entries[0]["index"] == 20
    assert entries[0]["duration"] == pytest.approx(12.0)


def test_short_text_truncation_is_caught_by_the_absolute_bound(tmp_path):
    specs = _normal_specs(20)
    specs.append(
        {
            "text": "—Ah.",
            "frames": 100,  # 0.1 s: below short_text_min_seconds
            "samples": _tone(100),
        }
    )
    _build(tmp_path, specs)
    report = _report(tmp_path)

    entries = [
        entry
        for entry in report["flagged"]
        if entry["reason"] == "duration_short_low"
    ]
    assert len(entries) == 1
    assert entries[0]["index"] == 20


def test_near_silent_unit_is_flagged(tmp_path):
    specs = _normal_specs(20)
    specs.append(
        {
            "text": "This one is far too quiet to hear.",
            "frames": 1000,
            "samples": _tone(1000, amplitude=10),
        }
    )
    _build(tmp_path, specs)
    report = _report(tmp_path)

    entries = [entry for entry in report["flagged"] if entry["reason"] == "near_silent"]
    assert len(entries) == 1
    assert entries[0]["index"] == 20
    assert entries[0]["peak_dbfs"] <= qa.THRESHOLDS.near_silent_peak_dbfs


def test_clipping_is_flagged(tmp_path):
    specs = _normal_specs(20)
    specs.append(
        {
            "text": "This sentence is pinned at full scale.",
            "frames": 1000,
            "samples": _tone(1000, amplitude=32767),
        }
    )
    _build(tmp_path, specs)
    report = _report(tmp_path)

    entries = [entry for entry in report["flagged"] if entry["reason"] == "clipping"]
    assert len(entries) == 1
    assert entries[0]["clipping_ratio"] == 1.0


def test_repeated_text_duration_divergence_flags_both_sides(tmp_path):
    text = "The same sentence appears twice."
    specs = _normal_specs(20)
    specs.append({"text": text, "frames": 1000, "samples": _tone(1000)})
    specs.append({"text": text, "frames": 3000, "samples": _tone(3000)})
    _build(tmp_path, specs)
    report = _report(tmp_path)

    reasons = _reasons(report)
    assert "repeat_duration_high" in reasons
    assert "repeat_duration_low" in reasons
    by_reason = report["summary"]["by_reason"]
    assert by_reason["repeat_duration_high"] == 1
    assert by_reason["repeat_duration_low"] == 1


def test_short_repeated_text_is_not_compared(tmp_path):
    """Pauses dominate a two-word line; comparing it would be noise."""
    specs = _normal_specs(20)
    specs.append({"text": "Si.", "frames": 500, "samples": _tone(500)})
    specs.append({"text": "Si.", "frames": 2000, "samples": _tone(2000)})
    _build(tmp_path, specs)
    report = _report(tmp_path)

    assert "repeat_duration_high" not in _reasons(report)
    assert "repeat_duration_low" not in _reasons(report)


def test_token_cap_only_applies_to_qwen(tmp_path):
    specs = _normal_specs(20)
    cap_frames = 8184  # 81.84 s at 100 Hz, the reference render's cap duration
    specs.append(
        {
            "text": "A unit that ran to the token ceiling.",
            "frames": cap_frames,
            "samples": _tone(cap_frames),
        }
    )
    _build(tmp_path, specs, engine="qwen", rate=100)
    report = _report(tmp_path)

    assert "token_cap" in _reasons(report)
    entry = next(entry for entry in report["flagged"] if entry["reason"] == "token_cap")
    assert entry["duration"] == pytest.approx(81.84)


def test_token_cap_is_not_reported_for_other_engines(tmp_path):
    specs = _normal_specs(20)
    cap_frames = 8184
    specs.append(
        {
            "text": "A long unit from a non-Qwen engine.",
            "frames": cap_frames,
            "samples": _tone(cap_frames),
        }
    )
    _build(tmp_path, specs, engine="piper", rate=100)
    report = _report(tmp_path)

    assert "token_cap" not in _reasons(report)


def test_zero_frame_wav_not_in_alignment_is_skipped(tmp_path):
    """generate.py numbers WAVs before dropping empty units, then renumbers."""
    _build(
        tmp_path,
        [
            {"text": "First aligned unit.", "frames": 1000, "samples": _tone(1000)},
            {
                "text": "Third original unit.",
                "frames": 1200,
                "samples": _tone(1200),
                "file_index": 2,
            },
        ],
    )
    _write_wav(
        tmp_path / "work" / "units" / "chapter_0000" / "unit_00001.wav",
        [],
    )

    report = _report(tmp_path)
    assert report["units"] == 2


def test_short_and_empty_text_units_do_not_crash(tmp_path):
    specs = [
        {"text": "", "frames": 1000, "samples": _tone(1000)},
        {"text": "?", "frames": 1000, "samples": _tone(1000)},
        {"text": "OK.", "frames": 1000, "samples": _tone(1000)},
    ]
    _build(tmp_path, specs)
    report = _report(tmp_path)

    assert report["units"] == 3
    assert report["summary"]["duration_per_char"]["median"] > 0


def test_median_and_sigma_are_robust():
    median, sigma = qa._median_and_sigma([1.0, 2.0, 3.0, 4.0, 5.0])

    assert median == 3.0
    assert sigma == pytest.approx(1.4826)


def test_degenerate_sigma_is_neutral():
    median, sigma = qa._median_and_sigma([2.0, 2.0, 2.0])
    assert median == 2.0
    assert sigma > 0


def test_dbfs_clamps_digital_silence():
    assert qa._dbfs(0, 32768) == qa.MIN_DBFS
    assert qa._dbfs(32768, 32768) == pytest.approx(0.0)


def test_report_is_deterministic(tmp_path):
    specs = _normal_specs(20)
    specs.append(
        {
            "text": "A runaway unit for the stable ordering test.",
            "frames": 20000,
            "samples": _tone(20000),
        }
    )
    _build(tmp_path, specs)

    first = _report(tmp_path)
    second = _report(tmp_path)
    assert first == second


def test_flags_are_sorted_by_severity_then_position(tmp_path):
    specs = _normal_specs(20)
    specs.append({"text": "Quiet.", "frames": 1000, "samples": _tone(1000, 10)})
    specs.append({"text": "Clipped.", "frames": 1000, "samples": _tone(1000, 32767)})
    _build(tmp_path, specs)
    report = _report(tmp_path)

    keys = [(-entry["severity"], entry["index"], entry["reason"]) for entry in report["flagged"]]
    assert keys == sorted(keys)


def test_missing_wavs_raise_a_clear_error(tmp_path):
    _build(
        tmp_path,
        [
            {"text": "First unit.", "frames": 1000, "samples": _tone(1000)},
            {"text": "Second unit.", "frames": 1000, "samples": _tone(1000)},
        ],
    )
    (tmp_path / "work" / "units" / "chapter_0000" / "unit_00001.wav").unlink()

    with pytest.raises(ValueError, match="incomplete"):
        _report(tmp_path)


def test_missing_alignment_raises(tmp_path):
    (tmp_path / "work" / "units" / "chapter_0000").mkdir(parents=True)
    _write_wav(tmp_path / "work" / "units" / "chapter_0000" / "unit_00000.wav", _tone(10))

    with pytest.raises(ValueError, match="alignment not found"):
        _report(tmp_path)


def test_cli_writes_report_and_strict_exits_nonzero(tmp_path):
    specs = _normal_specs(10)
    specs.append(
        {
            "text": "Clipped for the strict gate.",
            "frames": 1000,
            "samples": _tone(1000, 32767),
        }
    )
    _build(tmp_path, specs)
    report_path = tmp_path / "custom-qa.json"

    code = qa.main(
        ["--out", str(tmp_path), "--report", str(report_path), "--strict", "--top", "3"]
    )

    assert code == 1
    assert report_path.is_file()
    report = json.loads(report_path.read_text(encoding="utf-8"))
    assert report["summary"]["flagged_units"] >= 1


def test_cli_clean_render_exits_zero(tmp_path):
    _build(tmp_path, _normal_specs(10))

    code = qa.main(["--out", str(tmp_path), "--strict"])

    assert code == 0
    assert (tmp_path / "qa.json").is_file()


def _rate_specs(rate: float, count: int = 6, chars: int = 100) -> list[dict]:
    """Long units at one rate, with healthy levels and distinct text."""
    frames = int(round(chars / rate * RATE))
    return [
        {
            "text": f"Long sentence number {index}.".ljust(chars, "x"),
            "frames": frames,
            "samples": _tone(frames),
        }
        for index in range(count)
    ]


def test_speech_rate_high_flags_a_truncated_long_unit(tmp_path):
    # Six units at 14 chars/s (the shipped book's median) and one that fits
    # the same 100 characters into 3 s: 33 chars/s, so words are missing.
    specs = _rate_specs(14.0)
    truncated_frames = 3000
    specs.append(
        {
            "text": "This sentence lost half its words.".ljust(100, "x"),
            "frames": truncated_frames,
            "samples": _tone(truncated_frames),
        }
    )
    _build(tmp_path, specs)
    report = _report(tmp_path)

    entries = [
        entry for entry in report["flagged"] if entry["reason"] == "speech_rate_high"
    ]
    assert len(entries) == 1
    assert entries[0]["index"] == 6
    assert entries[0]["chars"] >= qa.THRESHOLDS.speech_rate_min_chars
    assert entries[0]["chars_per_second"] > entries[0]["threshold_chars_per_second"]
    assert entries[0]["threshold_chars_per_second"] == pytest.approx(22.0)
    assert report["summary"]["by_reason"]["speech_rate_high"] == 1


def test_speech_rate_high_ignores_normal_and_short_units(tmp_path):
    specs = _rate_specs(14.0)
    # 39 characters in one second is 39 chars/s, but padding and pauses own a
    # line that short, so the signal must not judge it.
    specs.append({"text": "y" * 39, "frames": 1000, "samples": _tone(1000)})
    # 40 characters at 40 chars/s *is* judged, and is the only flag.
    specs.append({"text": "z" * 40, "frames": 1000, "samples": _tone(1000)})
    _build(tmp_path, specs)
    report = _report(tmp_path)

    flagged = {
        entry["index"]
        for entry in report["flagged"]
        if entry["reason"] == "speech_rate_high"
    }
    assert flagged == {7}
    # The median covers every unit with text, including the two short ones.
    assert report["summary"]["speech_rate"]["median_chars_per_second"] > 0
    assert report["summary"]["speech_rate"]["min_chars"] == 40


def test_speech_rate_threshold_is_relative_for_a_fast_book():
    assert qa.speech_rate_threshold(10.0) == pytest.approx(22.0)
    assert qa.speech_rate_threshold(20.0) == pytest.approx(30.0)


def test_speech_rate_high_does_not_replace_the_old_signals(tmp_path):
    """A unit can be both a duration outlier and implausibly fast.

    The reasons are independent on purpose: duration_z_low is the generic
    outlier arm and speech_rate_high names the defect, so the report keeps
    both entries instead of letting one mask the other.
    """
    specs = _normal_specs(40)
    specs.append(
        {
            "text": "This sentence was cut off before it ended.",
            "frames": 100,
            "samples": _tone(100),
        }
    )
    _build(tmp_path, specs)
    report = _report(tmp_path)

    reasons = {entry["reason"] for entry in report["flagged"] if entry["index"] == 40}
    assert "duration_z_low" in reasons
    assert "speech_rate_high" in reasons


def test_generate_qa_flags_are_opt_in():
    """Default renders must not pay for a QA pass or change their exit code."""
    import generate

    base = ["--epub", "book.epub", "--out", "render"]
    default = generate._parse_args(base)
    assert default.qa is False
    assert default.qa_strict is False

    assert generate._parse_args(base + ["--qa"]).qa is True
    strict = generate._parse_args(base + ["--qa-strict"])
    assert strict.qa_strict is True
    assert strict.qa is False  # main() treats it as implied, not as a default
