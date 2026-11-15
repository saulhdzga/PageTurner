"""A finished render deletes its derived audio; a failed one keeps it.

Measured on a real 18-hour render: `work/units` 3.0 GB and `work/chapters`
3.0 GB against a 267 MB `audio.m4b`. Both trees are derived data: the chapter
WAVs are ffmpeg's concat input and the unit WAVs are one sentence each, which
the EPUB plus alignment.json can rebuild. A successful render therefore deletes
them, records `units_pruned` in `work/source.json`, and `--resume` refuses that
directory because the sentence WAVs are the resume unit.

Every test writes its own tiny EPUB and WAVs; none needs a GPU or network.
"""

import json
import shutil
import wave
import zipfile
from pathlib import Path

import pytest

import epub_text
import generate
import qa

RATE = 24000

CONTAINER = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
"""


def _chapter_xhtml(number: int) -> str:
    return (
        '<?xml version="1.0" encoding="UTF-8"?>'
        '<html xmlns="http://www.w3.org/1999/xhtml"><body>'
        f"<p>Chapter {number} opens here. It continues with a second sentence.</p>"
        "</body></html>"
    )


def _build_epub(path, chapter_count: int = 3):
    items = "\n".join(
        f'    <item id="ch{index}" href="ch{index}.xhtml" '
        'media-type="application/xhtml+xml"/>'
        for index in range(chapter_count)
    )
    refs = "\n".join(
        f'    <itemref idref="ch{index}"/>' for index in range(chapter_count)
    )
    opf = f"""<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>Prune Book</dc:title>
    <dc:creator>Test Author</dc:creator>
    <dc:language>es-MX</dc:language>
  </metadata>
  <manifest>
{items}
  </manifest>
  <spine>
{refs}
  </spine>
</package>
"""
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr("META-INF/container.xml", CONTAINER)
        archive.writestr("OEBPS/content.opf", opf)
        for index in range(chapter_count):
            archive.writestr(
                f"OEBPS/ch{index}.xhtml", _chapter_xhtml(index + 1)
            )
    return path


def _write_wav(path, frames: int, rate: int = RATE) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
        handle.writeframes(b"\x00\x00" * frames)


def _unit_path(root, unit):
    return (
        root
        / "work"
        / "units"
        / f"chapter_{unit['chapter']:04d}"
        / f"unit_{unit['index']:05d}.wav"
    )


def _frames_for(units) -> dict[int, int]:
    return {unit["index"]: 2400 + unit["index"] * 10 for unit in units}


def _make_voices_dir(tmp_path):
    voice, _warning = generate.resolve_voice(None, "es", "piper")
    data_dir = tmp_path / "voices"
    data_dir.mkdir(parents=True, exist_ok=True)
    # --resume skips synthesis, so the "model" only has to exist for the early
    # is_file() check and is never loaded.
    (data_dir / f"{voice}.onnx").write_bytes(b"")
    return voice, data_dir


def _fake_mux(monkeypatch):
    """Stand in for ffmpeg when the host running the tests has none."""
    if shutil.which("ffmpeg") is not None:
        return
    monkeypatch.setattr(
        generate,
        "_write_m4b",
        lambda **kwargs: kwargs["target"].write_bytes(b"fake m4b"),
    )


@pytest.fixture
def epub(tmp_path):
    return _build_epub(tmp_path / "book.epub")


@pytest.fixture
def units(epub):
    book = epub_text.read_epub(str(epub))
    return generate._build_units(book["chapters"])


def _render(tmp_path, epub, units, *extra, out_name="out", precreate=None):
    out = tmp_path / out_name
    _voice, data_dir = _make_voices_dir(tmp_path)
    for unit in units if precreate is None else precreate:
        _write_wav(_unit_path(out, unit), _frames_for(units)[unit["index"]])
    code = generate.main(
        [
            "--epub", str(epub),
            "--out", str(out),
            "--resume",
            "--data-dir", str(data_dir),
            *extra,
        ]
    )
    return code, out


def _wavs(root):
    return sorted(path for path in (root / "work").rglob("*.wav"))


def _unit_wavs(root):
    return sorted((root / "work" / "units").rglob("unit_*.wav"))


def _chapter_wavs(root):
    return sorted((root / "work" / "chapters").glob("*.wav"))


def _source(root):
    return json.loads((root / "work" / "source.json").read_text(encoding="utf-8"))


# --- success prunes --------------------------------------------------------


def test_a_finished_render_deletes_the_chapter_and_unit_wavs(
    tmp_path, epub, units, monkeypatch
):
    _fake_mux(monkeypatch)
    code, out = _render(tmp_path, epub, units)

    assert code == 0
    assert (out / "audio.m4b").is_file()
    assert (out / "alignment.json").is_file()
    assert _chapter_wavs(out) == []
    assert _unit_wavs(out) == []
    # Only the artefacts the app reads are left behind.
    assert _wavs(out) == []
    assert _source(out)["units_pruned"] is True


def test_pruning_does_not_touch_the_alignment(tmp_path, epub, units, monkeypatch):
    """The read-along contract must be byte-identical with or without pruning."""
    _fake_mux(monkeypatch)
    _code, pruned = _render(tmp_path, epub, units, out_name="pruned")
    _code, kept = _render(
        tmp_path, epub, units, "--keep-units", out_name="kept"
    )

    assert (pruned / "alignment.json").read_text(encoding="utf-8") == (
        kept / "alignment.json"
    ).read_text(encoding="utf-8")
    assert _unit_wavs(pruned) == []
    assert len(_unit_wavs(kept)) == len(units)


def test_keep_units_keeps_the_sentence_wavs_but_drops_the_chapter_wavs(
    tmp_path, epub, units, monkeypatch
):
    _fake_mux(monkeypatch)
    code, out = _render(tmp_path, epub, units, "--keep-units")

    assert code == 0
    assert len(_unit_wavs(out)) == len(units)
    # A chapter WAV is only ffmpeg's concat input; it is always rebuilt.
    assert _chapter_wavs(out) == []
    # The directory is still resumable, and the record says so.
    assert _source(out)["units_pruned"] is False


def test_a_pruned_directory_is_not_resumed(tmp_path, epub, units, monkeypatch):
    _fake_mux(monkeypatch)
    _code, out = _render(tmp_path, epub, units)
    data_dir = tmp_path / "voices"

    with pytest.raises(SystemExit) as excinfo:
        generate.main(
            [
                "--epub", str(epub),
                "--out", str(out),
                "--resume",
                "--data-dir", str(data_dir),
            ]
        )

    message = str(excinfo.value)
    assert "units were pruned" in message
    assert "drop --resume" in message


def test_a_pruned_directory_can_be_rerendered_without_resume(
    tmp_path, epub, units, monkeypatch
):
    """Dropping --resume is the documented way out, so it must work."""
    _fake_mux(monkeypatch)
    _code, out = _render(tmp_path, epub, units)

    # Synthesize for real this time: no --resume, no pre-created WAVs.
    def fake_synthesize(job):
        _text, wav_path, _model = job
        _write_wav(Path(wav_path), 100)
        return wav_path

    monkeypatch.setattr(generate, "_synthesize", fake_synthesize)
    code = generate.main(
        [
            "--epub", str(epub),
            "--out", str(out),
            "--data-dir", str(tmp_path / "voices"),
        ]
    )

    assert code == 0
    assert (out / "alignment.json").is_file()
    assert _unit_wavs(out) == []


# --- slice mode never prunes ----------------------------------------------


def test_a_slice_keeps_its_units_and_chapter_wavs(tmp_path, epub, units):
    selected = [unit for unit in units if unit["chapter"] in {1, 2}]
    code, out = _render(
        tmp_path, epub, units, "--chapters", "2-3", precreate=selected
    )

    assert code == 0
    assert (out / "slice.json").is_file()
    assert len(_unit_wavs(out)) == len(selected)
    # --merge concatenates from the slices' units, so neither tree may shrink.
    assert len(_chapter_wavs(out)) == 2
    assert "units_pruned" not in _source(out)


# --- failures keep everything --------------------------------------------


def test_a_failed_mux_keeps_the_work_tree(tmp_path, epub, units, monkeypatch):
    out = tmp_path / "out"
    _voice, data_dir = _make_voices_dir(tmp_path)
    for unit in units:
        _write_wav(_unit_path(out, unit), _frames_for(units)[unit["index"]])

    def broken_mux(**kwargs):
        raise RuntimeError("ffmpeg failed on chapter 2")

    monkeypatch.setattr(generate, "_write_m4b", broken_mux)

    with pytest.raises(RuntimeError, match="ffmpeg failed"):
        generate.main(
            [
                "--epub", str(epub),
                "--out", str(out),
                "--resume",
                "--data-dir", str(data_dir),
            ]
        )

    assert not (out / "alignment.json").exists()
    assert len(_unit_wavs(out)) == len(units)
    assert len(_chapter_wavs(out)) == 3
    assert "units_pruned" not in _source(out)


def test_a_rejected_qa_gate_keeps_the_work_tree(
    tmp_path, epub, units, monkeypatch
):
    """The gate runs before pruning, so a strict rejection must keep the units."""
    _fake_mux(monkeypatch)
    out = tmp_path / "out"
    _voice, data_dir = _make_voices_dir(tmp_path)
    for unit in units:
        _write_wav(_unit_path(out, unit), _frames_for(units)[unit["index"]])

    monkeypatch.setattr(
        qa,
        "analyse",
        lambda *args, **kwargs: {
            "units": 1,
            "summary": {"flagged_units": 1, "flag_entries": 1},
            "flags": [],
        },
    )
    monkeypatch.setattr(qa, "write_report", lambda *args, **kwargs: None)

    code = generate.main(
        [
            "--epub", str(epub),
            "--out", str(out),
            "--resume",
            "--data-dir", str(data_dir),
            "--qa-strict",
        ]
    )

    assert code == 1
    assert (out / "alignment.json").is_file()
    assert len(_unit_wavs(out)) == len(units)
    assert "units_pruned" not in _source(out)


# --- merge output ---------------------------------------------------------


def _make_slice(directory, book, units, chapter_indices, source_sha):
    chapter_set = set(chapter_indices)
    selected = [unit for unit in units if unit["chapter"] in chapter_set]
    frames = _frames_for(units)
    for unit in selected:
        _write_wav(_unit_path(directory, unit), frames[unit["index"]])

    frame_by_chapter = {index: 0 for index in chapter_set}
    for unit in selected:
        frame_by_chapter[unit["chapter"]] += frames[unit["index"]]

    payload = {
        "schema": 1,
        "source_sha256": source_sha,
        "qwen_ref_sha256": None,
        "voice": {"name": "es_MX-claude-high", "engine": "piper",
                  "sample_rate": RATE},
        "book": {
            "title": book["title"],
            "author": book["author"],
            "language": book["language"],
        },
        "chapters": [
            {
                "index": chapter["index"],
                "title": chapter["title"],
                "frame_count": frame_by_chapter[chapter["index"]],
            }
            for chapter in book["chapters"]
            if chapter["index"] in chapter_set
        ],
        "units": [
            {
                "index": unit["index"],
                "chapter": unit["chapter"],
                "paragraph": unit["paragraph"],
                "sentence": unit["sentence"],
                "text": unit["text"],
                "path": str(_unit_path(directory, unit).relative_to(directory)),
                "frames": frames[unit["index"]],
            }
            for unit in selected
        ],
    }
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "slice.json").write_text(
        json.dumps(payload, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    return payload


def _two_slices(tmp_path, epub, units):
    book = epub_text.read_epub(str(epub))
    source_sha = generate._sha256(epub)
    middle = len(book["chapters"]) // 2
    first = tmp_path / "first"
    second = tmp_path / "second"
    _make_slice(first, book, units, range(0, middle), source_sha)
    _make_slice(
        second, book, units, range(middle, len(book["chapters"])), source_sha
    )
    return first, second


def test_merge_prunes_its_own_copies(tmp_path, epub, units, monkeypatch):
    _fake_mux(monkeypatch)
    first, second = _two_slices(tmp_path, epub, units)
    out = tmp_path / "merged"

    code = generate.main(
        ["--merge", f"{first},{second}", "--epub", str(epub), "--out", str(out)]
    )

    assert code == 0
    assert json.loads((out / "alignment.json").read_text(encoding="utf-8"))
    assert _unit_wavs(out) == []
    assert _chapter_wavs(out) == []
    assert _source(out)["units_pruned"] is True
    # The slices are inputs, not derived data: merging never touches them.
    assert _unit_wavs(first)
    assert _unit_wavs(second)


def test_merge_keep_units_keeps_the_copies(tmp_path, epub, units, monkeypatch):
    _fake_mux(monkeypatch)
    first, second = _two_slices(tmp_path, epub, units)
    out = tmp_path / "merged"

    code = generate.main(
        [
            "--merge", f"{first},{second}",
            "--epub", str(epub),
            "--out", str(out),
            "--keep-units",
        ]
    )

    assert code == 0
    assert len(_unit_wavs(out)) == len(units)
    assert _source(out)["units_pruned"] is False


def test_resume_on_a_pruned_merge_fails(tmp_path, epub, units, monkeypatch):
    _fake_mux(monkeypatch)
    first, second = _two_slices(tmp_path, epub, units)
    out = tmp_path / "merged"
    argv = ["--merge", f"{first},{second}", "--epub", str(epub), "--out", str(out)]
    generate.main(argv)

    with pytest.raises(SystemExit, match="units were pruned"):
        generate.main(argv + ["--resume"])
