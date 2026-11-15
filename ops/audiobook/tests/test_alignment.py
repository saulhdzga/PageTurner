"""alignment.json must say which WAV each unit came from.

`alignment.index` is renumbered after zero-frame units are dropped, while the
WAV files keep the pre-drop number. On the shipped Daemon render the two differ
by 6 from chapter 38 onward, so without `source_index` re-rendering a sentence
reported by the app requires guessing that offset.
"""

import json
import wave
import zipfile

import generate

CONTAINER = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
"""

OPF = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>Three Lines</dc:title>
    <dc:creator>Test Author</dc:creator>
    <dc:language>es</dc:language>
  </metadata>
  <manifest>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="ch1"/>
  </spine>
</package>
"""

# The middle paragraph has nothing to speak: its WAV is dropped from the
# alignment, which is what makes the positional index drift from the file index.
CHAPTER = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
  <body>
    <p>Uno.</p>
    <p>?</p>
    <p>Dos.</p>
  </body>
</html>
"""


def _build_epub(path):
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr("META-INF/container.xml", CONTAINER)
        archive.writestr("OEBPS/content.opf", OPF)
        archive.writestr("OEBPS/ch1.xhtml", CHAPTER)
    return path


def _write_wav(path, frames, rate=22050):
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
        handle.writeframes(b"\x00\x00" * frames)


def test_alignment_records_the_pre_drop_source_index(tmp_path, monkeypatch):
    epub = _build_epub(tmp_path / "book.epub")
    voices = tmp_path / "voices"
    voices.mkdir()
    (voices / "es_MX-claude-high.onnx").write_bytes(b"not a real model")
    out = tmp_path / "out"

    def fake_synthesize(job):
        text, wav_path, _ = job
        _write_wav(wav_path, 0 if text == "?" else 100)
        return wav_path

    monkeypatch.setattr(generate, "_synthesize", fake_synthesize)

    generate.main(
        [
            "--epub", str(epub),
            "--out", str(out),
            "--data-dir", str(voices),
            # The point of the test is the WAV name the alignment records, so
            # keep the sentence WAVs a finished render would otherwise prune.
            "--keep-units",
        ]
    )

    alignment = json.loads((out / "alignment.json").read_text(encoding="utf-8"))
    units = alignment["units"]

    assert [unit["index"] for unit in units] == [0, 1]
    assert [unit["source_index"] for unit in units] == [0, 2]
    assert [unit["text"] for unit in units] == ["Uno.", "Dos."]

    unit_dir = out / "work" / "units" / "chapter_0000"
    for unit in units:
        wav = unit_dir / f"unit_{unit['source_index']:05d}.wav"
        assert wav.is_file(), f"{unit['text']} lost its source WAV name"
