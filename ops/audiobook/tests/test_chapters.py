"""Chapter-range slices and slice merging.

Rendering is CPU-bound, so several containers render disjoint chapter ranges
of one book and a final pass rebuilds the single-book artefacts. These tests
cover the contracts that make that safe: globally stable unit indices, the
slice manifest, merge validation, and the frame/timing identity of a merged
book versus a whole-book run.

Every test writes its own tiny EPUB and WAVs; none needs a GPU or network.
"""

import json
import shutil
import subprocess
import wave
import zipfile

import pytest

import epub_text
import generate

# Qwen's rate, so the tests exercise the same AAC geometry as the real engine.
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


def _build_epub(path, chapter_count: int = 4):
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
    <dc:title>Chapter Range Book</dc:title>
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


def _unit_path(root, unit) -> "object":
    return (
        root
        / "work"
        / "units"
        / f"chapter_{unit['chapter']:04d}"
        / f"unit_{unit['index']:05d}.wav"
    )


def _frames_for(units) -> dict[int, int]:
    # Distinct, non-zero counts so a unit reordering cannot accidentally pass.
    return {unit["index"]: 2400 + unit["index"] * 10 for unit in units}


def _precreate_unit_wavs(root, units, frames, data_dir) -> str:
    voice, _warning = generate.resolve_voice(None, "es", "piper")
    data_dir.mkdir(parents=True, exist_ok=True)
    # --resume skips synthesis, so the "model" only has to exist for the
    # early is_file() check and is never loaded.
    (data_dir / f"{voice}.onnx").write_bytes(b"")
    for unit in units:
        _write_wav(_unit_path(root, unit), frames[unit["index"]])
    return voice


def _make_slice(
    directory,
    book,
    units,
    chapter_indices,
    source_sha,
    *,
    frames=None,
    voice="es_MX-claude-high",
    engine="piper",
    qwen_ref_sha=None,
):
    """Write a slice directory exactly like a real --chapters run would."""
    chapter_set = set(chapter_indices)
    selected = [unit for unit in units if unit["chapter"] in chapter_set]
    frames = frames or _frames_for(selected)
    for unit in selected:
        _write_wav(_unit_path(directory, unit), frames[unit["index"]])

    frame_by_chapter = {index: 0 for index in chapter_set}
    for unit in selected:
        frame_by_chapter[unit["chapter"]] += frames[unit["index"]]

    payload = {
        "schema": 1,
        "source_sha256": source_sha,
        "qwen_ref_sha256": qwen_ref_sha,
        "voice": {"name": voice, "engine": engine, "sample_rate": RATE},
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
                "path": str(
                    _unit_path(directory, unit).relative_to(directory)
                ),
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


@pytest.fixture
def epub(tmp_path):
    return _build_epub(tmp_path / "book.epub")


@pytest.fixture
def book(epub):
    return epub_text.read_epub(str(epub))


# --- range parsing ---------------------------------------------------------


@pytest.mark.parametrize(
    ("text", "chapter_count", "expected"),
    [
        ("1-3", 5, [0, 1, 2]),
        ("7", 10, [6]),
        ("1-3,5", 6, [0, 1, 2, 4]),
        ("3,1-2", 3, [0, 1, 2]),
        ("4-4", 4, [3]),
    ],
)
def test_range_parsing(text, chapter_count, expected):
    assert generate.parse_chapter_ranges(text, chapter_count) == expected


@pytest.mark.parametrize(
    "text",
    ["0-2", "5-3", "abc", "1-", "", "   ", "4", "1-3,3-5", "1-3,"],
)
def test_range_rejection(text):
    # "4" and "1-3,3-5" are out of a 3-chapter book or overlap it; both are
    # invalid in the same way as the purely syntactic forms.
    with pytest.raises(SystemExit):
        generate.parse_chapter_ranges(text, 3)


def test_overlapping_ranges_are_rejected_with_a_chapter_name():
    with pytest.raises(SystemExit) as excinfo:
        generate.parse_chapter_ranges("1-3,3-5", 5)
    assert "3" in str(excinfo.value)


def test_compact_ranges_round_trips_the_cli_form():
    assert generate._compact_ranges([0, 1, 2, 4]) == "1-3,5"
    assert generate._compact_ranges([6]) == "7"


# --- slice rendering -------------------------------------------------------


def test_slice_uses_the_global_unit_indices(book):
    all_units = generate._build_units(book["chapters"])
    selected = set(generate.parse_chapter_ranges("2-3", len(book["chapters"])))
    sliced = [unit for unit in all_units if unit["chapter"] in selected]

    expected = [unit for unit in all_units if unit["chapter"] in selected]
    assert [unit["index"] for unit in sliced] == [
        unit["index"] for unit in expected
    ]
    # The first sliced unit is NOT renumbered to zero: chapter 1's sentences
    # own those indices and the merge depends on the gap.
    assert sliced[0]["index"] == len(
        [unit for unit in all_units if unit["chapter"] < min(selected)]
    )
    assert sliced[0]["index"] > 0


def test_slice_run_writes_slice_json_and_no_full_artefacts(
    tmp_path, epub, book, capsys
):
    all_units = generate._build_units(book["chapters"])
    selected = set(generate.parse_chapter_ranges("2-3", len(book["chapters"])))
    out = tmp_path / "slice"
    data_dir = tmp_path / "voices"
    voice = _precreate_unit_wavs(
        out,
        [unit for unit in all_units if unit["chapter"] in selected],
        _frames_for(all_units),
        data_dir,
    )

    assert (
        generate.main(
            [
                "--epub", str(epub),
                "--out", str(out),
                "--chapters", "2-3",
                "--resume",
                "--data-dir", str(data_dir),
            ]
        )
        == 0
    )

    payload = json.loads((out / "slice.json").read_text(encoding="utf-8"))
    expected = [unit for unit in all_units if unit["chapter"] in selected]

    assert [unit["index"] for unit in payload["units"]] == [
        unit["index"] for unit in expected
    ]
    assert [chapter["index"] for chapter in payload["chapters"]] == [1, 2]
    assert payload["schema"] == 1
    assert payload["source_sha256"] == generate._sha256(epub)
    assert payload["qwen_ref_sha256"] is None
    assert payload["voice"] == {
        "name": voice,
        "engine": "piper",
        "sample_rate": RATE,
    }
    assert payload["book"] == {
        "title": "Chapter Range Book",
        "author": "Test Author",
        "language": "es",
    }
    for unit in payload["units"]:
        assert unit["path"] == (
            f"work/units/chapter_{unit['chapter']:04d}/"
            f"unit_{unit['index']:05d}.wav"
        )
    assert not (out / "audio.m4b").exists()
    assert not (out / "alignment.json").exists()
    assert "==> slice: chapters 2-3 of 4" in capsys.readouterr().err


def test_a_full_range_is_still_only_a_slice(tmp_path, epub, book):
    # Selecting every chapter must not silently take the whole-book path: the
    # point of a slice is the manifest, and a merge step is what publishes.
    all_units = generate._build_units(book["chapters"])
    out = tmp_path / "slice"
    data_dir = tmp_path / "voices"
    _precreate_unit_wavs(out, all_units, _frames_for(all_units), data_dir)

    assert (
        generate.main(
            [
                "--epub", str(epub),
                "--out", str(out),
                "--chapters", f"1-{len(book['chapters'])}",
                "--resume",
                "--data-dir", str(data_dir),
            ]
        )
        == 0
    )
    assert (out / "slice.json").is_file()
    assert not (out / "audio.m4b").exists()
    assert not (out / "alignment.json").exists()


def test_chapters_and_merge_cannot_be_combined(tmp_path, epub):
    with pytest.raises(SystemExit, match="cannot be combined"):
        generate.main(
            [
                "--epub", str(epub),
                "--out", str(tmp_path / "out"),
                "--chapters", "1-2",
                "--merge", str(tmp_path / "slice"),
            ]
        )


# --- merge validation ------------------------------------------------------


def test_merge_rejects_a_gap(tmp_path, epub, book):
    units = generate._build_units(book["chapters"])
    source_sha = generate._sha256(epub)
    first = tmp_path / "first"
    second = tmp_path / "second"
    _make_slice(first, book, units, [0, 1], source_sha)
    _make_slice(second, book, units, [2], source_sha)

    with pytest.raises(SystemExit, match="missing 3"):
        generate.main(
            [
                "--merge", f"{first},{second}",
                "--epub", str(epub),
                "--out", str(tmp_path / "out"),
            ]
        )


def test_merge_rejects_an_overlap(tmp_path, epub, book):
    units = generate._build_units(book["chapters"])
    source_sha = generate._sha256(epub)
    first = tmp_path / "first"
    second = tmp_path / "second"
    _make_slice(first, book, units, [0, 1, 2], source_sha)
    _make_slice(second, book, units, [2, 3], source_sha)

    with pytest.raises(SystemExit, match="chapter 2 is covered by both"):
        generate.main(
            [
                "--merge", f"{first},{second}",
                "--epub", str(epub),
                "--out", str(tmp_path / "out"),
            ]
        )


def test_merge_rejects_a_different_voice(tmp_path, epub, book):
    units = generate._build_units(book["chapters"])
    source_sha = generate._sha256(epub)
    first = tmp_path / "first"
    second = tmp_path / "second"
    _make_slice(first, book, units, [0, 1], source_sha)
    _make_slice(
        second,
        book,
        units,
        [2, 3],
        source_sha,
        voice="en_US-lessac-medium",
    )

    with pytest.raises(SystemExit, match="voice"):
        generate.main(
            [
                "--merge", f"{first},{second}",
                "--epub", str(epub),
                "--out", str(tmp_path / "out"),
            ]
        )


def test_merge_rejects_a_different_reference(tmp_path, epub, book):
    units = generate._build_units(book["chapters"])
    source_sha = generate._sha256(epub)
    first = tmp_path / "first"
    second = tmp_path / "second"
    _make_slice(
        first, book, units, [0, 1], source_sha,
        voice="clone", engine="qwen", qwen_ref_sha="a" * 64,
    )
    _make_slice(
        second, book, units, [2, 3], source_sha,
        voice="clone", engine="qwen", qwen_ref_sha="b" * 64,
    )

    with pytest.raises(SystemExit, match="reference"):
        generate.main(
            [
                "--merge", f"{first},{second}",
                "--epub", str(epub),
                "--out", str(tmp_path / "out"),
            ]
        )


def test_merge_rejects_a_different_source_epub(tmp_path, epub, book):
    units = generate._build_units(book["chapters"])
    first = tmp_path / "first"
    second = tmp_path / "second"
    _make_slice(first, book, units, [0, 1], "0" * 64)
    _make_slice(second, book, units, [2, 3], "0" * 64)

    with pytest.raises(SystemExit, match="EPUB sha"):
        generate.main(
            [
                "--merge", f"{first},{second}",
                "--epub", str(epub),
                "--out", str(tmp_path / "out"),
            ]
        )


# --- merge output ----------------------------------------------------------


def _two_slices(tmp_path, epub, book):
    units = generate._build_units(book["chapters"])
    source_sha = generate._sha256(epub)
    frames = _frames_for(units)
    middle = len(book["chapters"]) // 2
    first = tmp_path / "first"
    second = tmp_path / "second"
    _make_slice(first, book, units, range(0, middle), source_sha, frames=frames)
    _make_slice(
        second,
        book,
        units,
        range(middle, len(book["chapters"])),
        source_sha,
        frames=frames,
    )
    return units, frames, first, second


def test_merge_orders_units_and_sums_frames(tmp_path, epub, book, monkeypatch):
    units, frames, first, second = _two_slices(tmp_path, epub, book)
    out = tmp_path / "merged"
    if shutil.which("ffmpeg") is None:
        monkeypatch.setattr(generate, "_write_m4b", lambda **kwargs: None)

    assert (
        generate.main(
            [
                "--merge", f"{first},{second}",
                "--epub", str(epub),
                "--out", str(out),
            ]
        )
        == 0
    )

    alignment = json.loads((out / "alignment.json").read_text(encoding="utf-8"))
    assert [unit["index"] for unit in alignment["units"]] == list(
        range(len(units))
    )
    assert [
        (unit["chapter"], unit["paragraph"], unit["sentence"], unit["text"])
        for unit in alignment["units"]
    ] == [
        (unit["chapter"], unit["paragraph"], unit["sentence"], unit["text"])
        for unit in units
    ]
    expected = sum(frames.values()) / RATE
    assert alignment["audio"]["duration"] == pytest.approx(expected)
    assert sum(
        unit["end"] - unit["start"] for unit in alignment["units"]
    ) == pytest.approx(expected, abs=1e-9)
    assert [chapter["index"] for chapter in alignment["chapters"]] == [
        chapter["index"] for chapter in book["chapters"]
    ]
    # A finished merge prunes the copies it made of the slices' unit WAVs; the
    # alignment above is what the app reads and it is unchanged.
    for unit in units:
        assert not _unit_path(out, unit).exists()


def test_merge_is_idempotent(tmp_path, epub, book, monkeypatch):
    _units, _frames, first, second = _two_slices(tmp_path, epub, book)
    out = tmp_path / "merged"
    if shutil.which("ffmpeg") is None:
        monkeypatch.setattr(generate, "_write_m4b", lambda **kwargs: None)

    argv = [
        "--merge", f"{first},{second}",
        "--epub", str(epub),
        "--out", str(out),
    ]
    generate.main(argv)
    first_run = (out / "alignment.json").read_text(encoding="utf-8")
    generate.main(argv)
    second_run = (out / "alignment.json").read_text(encoding="utf-8")

    assert first_run == second_run


@pytest.mark.skipif(
    shutil.which("ffmpeg") is None, reason="ffmpeg is needed for the m4b"
)
def test_merge_matches_a_whole_book_run(tmp_path, epub, book):
    """The merge must reproduce the single-container artefacts exactly."""
    units = generate._build_units(book["chapters"])
    frames = _frames_for(units)
    source_sha = generate._sha256(epub)

    whole = tmp_path / "whole"
    data_dir = tmp_path / "voices"
    _precreate_unit_wavs(whole, units, frames, data_dir)
    assert (
        generate.main(
            [
                "--epub", str(epub),
                "--out", str(whole),
                "--resume",
                "--data-dir", str(data_dir),
            ]
        )
        == 0
    )

    middle = len(book["chapters"]) // 2
    first = tmp_path / "first"
    second = tmp_path / "second"
    _make_slice(first, book, units, range(0, middle), source_sha, frames=frames)
    _make_slice(
        second,
        book,
        units,
        range(middle, len(book["chapters"])),
        source_sha,
        frames=frames,
    )
    merged = tmp_path / "merged"
    assert (
        generate.main(
            [
                "--merge", f"{first},{second}",
                "--epub", str(epub),
                "--out", str(merged),
            ]
        )
        == 0
    )

    whole_alignment = json.loads(
        (whole / "alignment.json").read_text(encoding="utf-8")
    )
    merged_alignment = json.loads(
        (merged / "alignment.json").read_text(encoding="utf-8")
    )
    assert merged_alignment == whole_alignment
    assert (merged / "audio.m4b").is_file()
    assert not (merged / "slice.json").exists()


@pytest.mark.skipif(
    shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None,
    reason="ffmpeg and ffprobe are needed to measure the m4b",
)
def test_merged_alignment_matches_ffprobe_duration(tmp_path, epub, book):
    units, frames, first, second = _two_slices(tmp_path, epub, book)
    out = tmp_path / "merged"
    assert (
        generate.main(
            [
                "--merge", f"{first},{second}",
                "--epub", str(epub),
                "--out", str(out),
            ]
        )
        == 0
    )

    alignment = json.loads((out / "alignment.json").read_text(encoding="utf-8"))
    probe = subprocess.run(
        [
            "ffprobe", "-v", "error",
            "-show_entries", "format=duration",
            "-of", "default=noprint_wrappers=1:nokey=1",
            str(out / "audio.m4b"),
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    ffprobe_duration = float(probe.stdout.strip())
    source_duration = sum(
        unit["end"] - unit["start"] for unit in alignment["units"]
    )
    assert alignment["audio"]["duration"] == pytest.approx(source_duration)
    # AAC pads the last frame and may keep encoder priming samples; the README
    # documents a few dozen ms of slack. The alignment itself is derived from
    # the source PCM, so this asserts the encoded file is not shorter.
    assert ffprobe_duration >= source_duration - 1e-6
    assert ffprobe_duration - source_duration < 0.1
    assert sum(frames.values()) / RATE == pytest.approx(source_duration)
