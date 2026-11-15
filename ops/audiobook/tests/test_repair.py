"""Selection, apply and failure policy for the truncation repair pass.

The real repair is exercised against the shipped Spanish render (see the
feature task); these tests pin the arithmetic that decides *which* sentences
are touched and the write rule that decides *whether* a take replaces one.
"""

from __future__ import annotations

import io
import json
import wave
from pathlib import Path

import pytest

import generate
import qa
import repair


RATE = 1000


def _write_unit(path: Path, seconds: float, rate: int = RATE) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    frames = int(round(seconds * rate))
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
        handle.writeframes(b"\x00\x00" * frames)


def _wav_bytes(seconds: float, rate: int = RATE) -> bytes:
    """A complete WAV body, the shape generate._pocket_pcm parses."""
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
        handle.writeframes(b"\x00\x00" * int(round(seconds * rate)))
    return buffer.getvalue()


def _alignment(
    tmp_path: Path, specs: list[dict], *, engine: str = "pocket"
) -> Path:
    """Write alignment.json plus one WAV per spec, in book order."""
    units = []
    for position, spec in enumerate(specs):
        index = spec.get("source_index", position)
        chapter = spec.get("chapter", 0)
        start = spec.get("start", 0.0)
        unit = {
            "index": position,
            "source_index": index,
            "chapter": chapter,
            "paragraph": 0,
            "sentence": position,
            "text": spec["text"],
            "start": start,
            "end": start + spec["seconds"],
        }
        units.append(unit)
        _write_unit(
            tmp_path / "work" / "units" / f"chapter_{chapter:04d}"
            / f"unit_{index:05d}.wav",
            spec["seconds"],
        )
    alignment = {
        "schema": 1,
        "voice": {"engine": engine, "sample_rate": RATE},
        "units": units,
        "chapters": [],
    }
    (tmp_path / "alignment.json").write_text(
        json.dumps(alignment, ensure_ascii=False), encoding="utf-8"
    )
    return tmp_path


def _rate_specs(rates: list[float], chars: int = 100) -> list[dict]:
    """One unit per rate, long enough to clear the short-text exclusion."""
    return [
        {"text": f"Unit {position}.".ljust(chars, "x"), "seconds": chars / rate}
        for position, rate in enumerate(rates)
    ]


def _load(tmp_path: Path) -> list[dict]:
    return json.loads((tmp_path / "alignment.json").read_text(encoding="utf-8"))["units"]


def _candidate(
    path: Path,
    *,
    index: int = 7,
    chapter: int = 3,
    seconds: float = 5.0,
    text: str = "x" * 100,
) -> repair.Candidate:
    return repair.Candidate(
        index=index,
        chapter=chapter,
        text=text,
        path=path,
        chars=len(text),
        seconds=seconds,
        chars_per_second=len(text) / seconds,
    )


def _staging(tmp_path: Path) -> Path:
    path = tmp_path / "work" / "repair"
    path.mkdir(parents=True, exist_ok=True)
    return path


def test_selection_uses_the_floor_for_a_normal_book(tmp_path):
    # Six units at 12 chars/s put the median at 12, so 1.5x is 18 and the
    # absolute floor wins. 22 chars/s is still legal speech; 22.5 is not.
    specs = _rate_specs([12, 12, 12, 12, 12, 12, 21.9, 22.5])
    _alignment(tmp_path, specs)

    selection = repair.select(_load(tmp_path), tmp_path / "work" / "units")

    assert selection.median_chars_per_second == pytest.approx(12.0)
    assert selection.threshold_chars_per_second == pytest.approx(22.0)
    assert [candidate.chars_per_second for candidate in selection.candidates] == [
        pytest.approx(22.5)
    ]


def test_selection_uses_the_factor_for_a_fast_book(tmp_path):
    # A quick narrator: median 20, so 30 is the threshold and 25 is ordinary.
    specs = _rate_specs([20, 20, 20, 20, 20, 20, 25, 32])
    _alignment(tmp_path, specs)

    selection = repair.select(_load(tmp_path), tmp_path / "work" / "units")

    assert selection.median_chars_per_second == pytest.approx(20.0)
    assert selection.threshold_chars_per_second == pytest.approx(30.0)
    assert [candidate.chars_per_second for candidate in selection.candidates] == [
        pytest.approx(32.0)
    ]


def test_selection_excludes_short_text_but_keeps_it_in_the_median(tmp_path):
    specs = _rate_specs([12, 12, 12, 12, 12, 12])
    specs.append({"text": "y" * 39, "seconds": 1.0})  # 39 chars/s but too short
    specs.append({"text": "z" * 40, "seconds": 1.0})  # 40 chars/s, chosen
    _alignment(tmp_path, specs)

    selection = repair.select(_load(tmp_path), tmp_path / "work" / "units")

    # Short lines are included in the book median (which the QA report also
    # publishes) and excluded only from being judged themselves.
    assert selection.median_chars_per_second == pytest.approx(12.0)
    assert [candidate.chars for candidate in selection.candidates] == [40]


def test_selection_builds_the_path_from_source_index(tmp_path):
    specs = [
        {"text": "x" * 100, "seconds": 10.0, "source_index": 7, "chapter": 3},
        {"text": "y" * 100, "seconds": 1.0, "source_index": 9, "chapter": 3},
    ]
    _alignment(tmp_path, specs)

    selection = repair.select(_load(tmp_path), tmp_path / "work" / "units")

    assert selection.measured == 2
    assert selection.candidates[0].path.name == "unit_00009.wav"
    assert selection.candidates[0].path.parent.name == "chapter_0003"
    assert selection.candidates[0].index == 9


def test_repair_replaces_the_wav_when_the_take_is_longer(tmp_path):
    target = tmp_path / "work" / "units" / "chapter_0000" / "unit_00007.wav"
    _write_unit(target, 5.0)
    candidate = _candidate(target, seconds=5.0)

    outcome = repair.repair_one(
        candidate, lambda text: _wav_bytes(8.0), _staging(tmp_path)
    )

    assert outcome.replaced is True
    assert outcome.error is None
    frames, rate = generate._frames(target)
    assert frames / rate == pytest.approx(8.0)


def test_repair_keeps_the_original_when_the_take_is_shorter(tmp_path):
    target = tmp_path / "work" / "units" / "chapter_0000" / "unit_00007.wav"
    _write_unit(target, 8.0)
    candidate = _candidate(target, seconds=8.0)

    outcome = repair.repair_one(
        candidate, lambda text: _wav_bytes(7.0), _staging(tmp_path)
    )

    assert outcome.replaced is False
    assert outcome.error is None
    frames, rate = generate._frames(target)
    assert frames / rate == pytest.approx(8.0)


def test_repair_does_not_treat_an_equal_take_as_a_repair(tmp_path):
    target = tmp_path / "work" / "units" / "chapter_0000" / "unit_00007.wav"
    _write_unit(target, 6.0)
    candidate = _candidate(target, seconds=6.0)

    outcome = repair.repair_one(
        candidate, lambda text: _wav_bytes(6.0), _staging(tmp_path)
    )

    assert outcome.replaced is False
    assert outcome.new_seconds == pytest.approx(6.0)


def test_repair_rejects_a_take_at_a_different_sample_rate(tmp_path):
    target = tmp_path / "work" / "units" / "chapter_0000" / "unit_00007.wav"
    _write_unit(target, 5.0)
    candidate = _candidate(target, seconds=5.0)

    outcome = repair.repair_one(
        candidate, lambda text: _wav_bytes(9.0, rate=RATE * 2), _staging(tmp_path)
    )

    assert outcome.replaced is False
    assert "Hz" in outcome.error
    frames, rate = generate._frames(target)
    assert rate == RATE


def test_repair_reports_a_failing_unit_and_leaves_it_alone(tmp_path):
    target = tmp_path / "work" / "units" / "chapter_0000" / "unit_00007.wav"
    _write_unit(target, 5.0)
    candidate = _candidate(target, seconds=5.0)

    def broken(text: str) -> bytes:
        raise RuntimeError("model exploded")

    outcome = repair.repair_one(candidate, broken, _staging(tmp_path))

    assert outcome.replaced is False
    assert "model exploded" in outcome.error
    frames, rate = generate._frames(target)
    assert frames / rate == pytest.approx(5.0)


def test_repair_reports_a_missing_unit_instead_of_raising(tmp_path):
    candidate = _candidate(
        tmp_path / "work" / "units" / "chapter_0000" / "unit_00007.wav"
    )

    outcome = repair.repair_one(
        candidate, lambda text: _wav_bytes(9.0), _staging(tmp_path)
    )

    assert outcome.replaced is False
    assert "cannot read" in outcome.error


class _FakeWorker:
    """Stands in for generate._PocketWorker: no HTTP, same four methods."""

    def __init__(self, responses, log_dir: Path, index: int) -> None:
        self._responses = list(responses)
        self.started = False
        self.restarts = 0
        self.index = index

    def start(self) -> None:
        self.started = True

    def stop(self) -> None:
        self.started = False

    def restart(self) -> None:
        self.restarts += 1

    def render(self, text: str) -> bytes:
        response = self._responses.pop(0)
        if isinstance(response, BaseException):
            raise response
        return response


def _pool(tmp_path: Path, responses) -> repair._RepairPool:
    config = generate.PocketConfig(
        binary="pocket-tts",
        voice=Path("ref24.safetensors"),
        language="spanish_24l",
        # One worker keeps the response sequence deterministic; the split
        # across servers is generate._PocketPool's arithmetic, already tested.
        workers=1,
    )
    return repair._RepairPool(
        config,
        tmp_path / "work" / "pocket",
        _staging(tmp_path),
        worker_factory=lambda _config, log_dir, index: _FakeWorker(
            responses, log_dir, index
        ),
    )


def test_pool_repairs_around_a_failing_unit(tmp_path):
    paths = []
    candidates = []
    for position in range(3):
        target = (
            tmp_path / "work" / "units" / "chapter_0000"
            / f"unit_{position:05d}.wav"
        )
        _write_unit(target, 5.0)
        paths.append(target)
        candidates.append(_candidate(target, index=position, seconds=5.0))

    pool = _pool(tmp_path, [_wav_bytes(9.0), RuntimeError("bad draw"), _wav_bytes(8.0)])
    outcomes = pool.run(candidates, log=lambda message: None)

    assert [outcome.replaced for outcome in outcomes] == [True, False, True]
    assert "bad draw" in outcomes[1].error
    # The failing unit is untouched; the others grew.
    assert generate._frames(paths[1])[0] / RATE == pytest.approx(5.0)
    assert generate._frames(paths[0])[0] / RATE == pytest.approx(9.0)


def test_pool_restarts_the_server_after_a_backend_error(tmp_path):
    target = tmp_path / "work" / "units" / "chapter_0000" / "unit_00000.wav"
    _write_unit(target, 5.0)
    candidate = _candidate(target, index=0, seconds=5.0)

    pool = _pool(
        tmp_path,
        [generate._PocketBackendError("server died"), _wav_bytes(9.0)],
    )
    outcomes = pool.run([candidate], log=lambda message: None)

    assert outcomes[0].replaced is True
    assert outcomes[0].error is None


class _FakePool:
    """A pool that records the candidates main() selected."""

    calls: list[list[repair.Candidate]] = []

    def __init__(self, *_args, **_kwargs) -> None:
        pass

    def run(self, candidates, *, log=generate._log):
        type(self).calls.append(list(candidates))
        staging = _staging(candidates[0].path.parents[3])
        outcomes = []
        for candidate in candidates:
            outcome = repair.repair_one(
                candidate, lambda text: _wav_bytes(9.0), staging
            )
            outcomes.append(outcome)
            log(f"repaired unit {candidate.index}")
        return outcomes


def test_cli_dry_run_reports_without_touching_audio(tmp_path, capsys):
    specs = _rate_specs([12, 12, 12, 12, 12, 12, 22.5])
    _alignment(tmp_path, specs)
    target = tmp_path / "work" / "units" / "chapter_0000" / "unit_00006.wav"
    before = target.read_bytes()

    code = repair.main(["--out", str(tmp_path), "--preview", "2"])

    assert code == 0
    assert "would repair 1 unit(s)" in capsys.readouterr().out
    assert target.read_bytes() == before


def test_cli_apply_needs_a_replacement_model(tmp_path, capsys):
    _alignment(tmp_path, _rate_specs([12, 12, 12, 12, 12, 12, 22.5]))

    code = repair.main(["--out", str(tmp_path), "--apply"])

    assert code == 2
    assert "pocket-voice" in capsys.readouterr().err


def test_cli_apply_repairs_units_and_leaves_derived_files_alone(
    tmp_path, monkeypatch
):
    _FakePool.calls = []
    specs = _rate_specs([12, 12, 12, 12, 12, 12, 22.5])
    _alignment(tmp_path, specs)
    alignment_before = (tmp_path / "alignment.json").read_bytes()
    (tmp_path / "audio.m4b").write_bytes(b"m4b")
    (tmp_path / "work" / "source.json").write_text('{"engine": "pocket"}')

    monkeypatch.setattr(repair, "_RepairPool", _FakePool)
    code = repair.main(
        [
            "--out", str(tmp_path),
            "--apply",
            "--pocket-language", "spanish_24l",
            "--pocket-voice", "ref24.safetensors",
        ]
    )

    assert code == 0
    assert len(_FakePool.calls[0]) == 1
    assert (tmp_path / "alignment.json").read_bytes() == alignment_before
    assert (tmp_path / "audio.m4b").read_bytes() == b"m4b"
    assert json.loads((tmp_path / "work" / "source.json").read_text()) == {
        "engine": "pocket"
    }
    target = tmp_path / "work" / "units" / "chapter_0000" / "unit_00006.wav"
    assert generate._frames(target)[0] / RATE == pytest.approx(9.0)
    # No staging leftovers: a finished repair leaves one copy of the audio.
    assert not (tmp_path / "work" / "repair").exists()


def test_cli_missing_alignment_exits_with_an_error(tmp_path):
    assert repair.main(["--out", str(tmp_path)]) == 2


def test_repair_and_qa_share_one_threshold():
    """The gate must flag exactly the units the repair pass selects."""
    assert repair.qa.THRESHOLDS is qa.THRESHOLDS
    assert qa.speech_rate_threshold(10.0) == pytest.approx(
        qa.THRESHOLDS.speech_rate_floor
    )
