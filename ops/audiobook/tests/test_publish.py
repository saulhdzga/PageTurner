"""publish.py: a render carries its own identity and hash record.

The manifest is the only thing that lets the phone tell an alignment.json from
another render apart from the audio next to it. These tests pin the content of
that record, the render listing the app chooses from, removal, and the promise
that a missing Docker never fails a publish.
"""

import hashlib
import json
import types

import publish


def _alignment(engine="piper", name="es_MX-claude-high", duration=12.5, units=3):
    return {
        "schema": 1,
        "book": {
            "title": "Two Chapters",
            "author": "Test Author",
            "language": "es",
            "source_sha256": "e" * 64,
        },
        "voice": {"name": name, "engine": engine, "sample_rate": 22050},
        "audio": {"file": "audio.m4b", "duration": duration},
        "units": [
            {"index": index, "text": f"Sentence {index}.", "start": index * 4.0,
             "end": index * 4.0 + 4.0}
            for index in range(units)
        ],
    }


def _pair(tmp_path, audio=b"fake m4b bytes", alignment=None):
    out = tmp_path / "out"
    out.mkdir(parents=True, exist_ok=True)
    (out / "audio.m4b").write_bytes(audio)
    (out / "alignment.json").write_text(
        json.dumps(alignment or _alignment(), indent=2), encoding="utf-8"
    )
    return out


def _publish(monkeypatch, out, dest, *extra):
    argv = ["publish.py", "--out", str(out), "--dest", str(dest), "--slug", "book",
            *extra]
    monkeypatch.setattr("sys.argv", argv)
    assert publish.main() == 0


def test_manifest_records_both_hashes_and_the_render_identity(tmp_path, monkeypatch):
    out = _pair(tmp_path)
    dest = tmp_path / "served"
    _publish(monkeypatch, out, dest, "--render", "piper-1")

    manifest = json.loads((dest / "book" / "manifest.json").read_text(encoding="utf-8"))
    audio = (out / "audio.m4b").read_bytes()
    alignment = (out / "alignment.json").read_bytes()

    assert manifest["schema"] == 1
    assert manifest["slug"] == "book"
    assert manifest["render"] == "piper-1"
    assert manifest["published"].endswith("Z")
    assert manifest["audio"] == {
        "file": "audio.m4b",
        "bytes": len(audio),
        "sha256": hashlib.sha256(audio).hexdigest(),
    }
    assert manifest["alignment"] == {
        "file": "alignment.json",
        "bytes": len(alignment),
        "sha256": hashlib.sha256(alignment).hexdigest(),
    }
    assert manifest["voice"]["name"] == "es_MX-claude-high"
    assert manifest["voice"]["engine"] == "piper"
    # sample_rate is not a sampler value; it must not leak into the block.
    assert "sampler" not in manifest["voice"]
    assert manifest["duration"] == 12.5
    assert manifest["units"] == 3
    assert manifest["source"]["epub_sha256"] == "e" * 64


def test_manifest_records_sampler_values_when_the_alignment_has_them(tmp_path):
    alignment = _alignment(engine="qwen")
    alignment["voice"]["temperature"] = 0.7
    alignment["voice"]["subtalker_temperature"] = 0.5
    audio = tmp_path / "audio.m4b"
    audio.write_bytes(b"audio")
    alignment_path = tmp_path / "alignment.json"
    alignment_path.write_text(json.dumps(alignment), encoding="utf-8")

    manifest = publish.build_manifest(
        "book", "qwen-1", "2026-01-01T00:00:00Z", audio, alignment_path, alignment
    )

    assert manifest["voice"]["sampler"] == {
        "temperature": 0.7,
        "subtalker_temperature": 0.5,
    }


def test_manifest_is_deterministic_for_the_same_files(tmp_path):
    out = _pair(tmp_path)
    alignment = _alignment()
    alignment_path = out / "alignment.json"

    first = publish.build_manifest(
        "book", "piper-1", "2026-01-01T00:00:00Z", out / "audio.m4b", alignment_path,
        alignment,
    )
    second = publish.build_manifest(
        "book", "piper-1", "2026-01-01T00:00:00Z", out / "audio.m4b", alignment_path,
        alignment,
    )

    assert first == second
    assert json.dumps(first, sort_keys=True) == json.dumps(second, sort_keys=True)


def test_second_render_is_listed_and_becomes_current(tmp_path, monkeypatch):
    dest = tmp_path / "served"
    _publish(monkeypatch, _pair(tmp_path / "a", audio=b"first voice"), dest,
             "--render", "render-a")
    _publish(monkeypatch, _pair(tmp_path / "b", audio=b"second voice"), dest,
             "--render", "render-b")

    book = json.loads((dest / "index.json").read_text(encoding="utf-8"))["books"][0]
    assert book["render"] == "render-b"
    assert [render["id"] for render in book["renders"]] == ["render-a", "render-b"]
    assert [render["current"] for render in book["renders"]] == [False, True]
    # The slug root is the current render, so old clients keep working.
    assert (dest / "book" / "audio.m4b").read_bytes() == b"second voice"
    assert (dest / "book" / "renders" / "render-a" / "audio.m4b").read_bytes() == b"first voice"
    assert (dest / "book" / "renders" / "render-b" / "manifest.json").is_file()


def test_remove_drops_the_slug_and_the_index_entry(tmp_path, monkeypatch):
    dest = tmp_path / "served"
    _publish(monkeypatch, _pair(tmp_path), dest, "--render", "one")
    assert (dest / "book" / "renders" / "one").is_dir()

    _publish(monkeypatch, tmp_path / "out", dest, "--remove")

    assert not (dest / "book").exists()
    assert json.loads((dest / "index.json").read_text(encoding="utf-8"))["books"] == []


def test_publish_without_docker_skips_calibre_but_still_publishes(
        tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(publish.shutil, "which", lambda name: None)
    dest = tmp_path / "served"

    _publish(monkeypatch, _pair(tmp_path), dest, "--calibre-id", "42")

    assert "skipped" in capsys.readouterr().out
    assert (dest / "book" / "manifest.json").is_file()


def test_calibre_add_format_runs_inside_the_container(tmp_path, monkeypatch):
    calls = []

    def fake_run(command, timeout=120):
        calls.append(command)
        stdout = ""
        if command[1] == "inspect":
            stdout = "true\n"
        elif any("command -v" in part for part in command):
            stdout = "/usr/bin/calibredb\n"
        return types.SimpleNamespace(returncode=0, stdout=stdout, stderr="")

    monkeypatch.setattr(publish, "_run", fake_run)
    monkeypatch.setattr(publish.shutil, "which", lambda name: "/usr/bin/docker")
    audio = tmp_path / "audio.m4b"
    audio.write_bytes(b"audio")

    publish.add_to_calibre(42, audio, "calibre-web-automated", "/calibre-library")

    assert any(command[1] == "cp" for command in calls)
    add = next(command for command in calls if "add_format" in command)
    assert add[:3] == ["docker", "exec", "calibre-web-automated"]
    assert add[3] == "/usr/bin/calibredb"
    assert add[add.index("--library-path") + 1] == "/calibre-library"
    assert add[-2] == "42"
    assert add[-1].startswith("/tmp/pageturner-")
    assert add[-1].endswith("audio.m4b")
    # The temporary copy inside the container must be removed afterwards.
    assert any(command[1] == "exec" and command[-2:] == ["-f", add[-1]]
               for command in calls)


def test_calibre_skips_when_the_container_has_no_calibredb(tmp_path, monkeypatch,
                                                           capsys):
    def fake_run(command, timeout=120):
        if command[1] == "inspect":
            return types.SimpleNamespace(returncode=0, stdout="true\n", stderr="")
        # CWA installs its Calibre binaries at container start, not in the image.
        return types.SimpleNamespace(returncode=1, stdout="", stderr="")

    monkeypatch.setattr(publish, "_run", fake_run)
    monkeypatch.setattr(publish.shutil, "which", lambda name: "/usr/bin/docker")
    audio = tmp_path / "audio.m4b"
    audio.write_bytes(b"audio")

    publish.add_to_calibre(42, audio, "calibre-web-automated", "/calibre-library")

    assert "calibredb is not available" in capsys.readouterr().out
