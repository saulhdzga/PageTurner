"""publish.py: the slug must be the one the phone derives from the device.

The app names the served directory after the EPUB **as the Kindle reports it**.
A hand-typed slug that differs by one character produces a book that appears in
the catalogue and plays nothing, without an error. These tests pin the exact
slug rule from PageMatcher.slugFor, the device-name and Kindle derivations, and
the refusal to publish when two names disagree.
"""

import contextlib
import json
import socket
import subprocess
import sys
import time
from pathlib import Path

import pytest

import publish

REAL_NAMES = [
    ("Daniel Suárez - Daemon.epub", "daniel-su-rez-daemon"),
    ("Freedom(r) - Daniel Suarez.epub", "freedom-r-daniel-suarez"),
    ("Hijos de Dune - Frank Herbert.epub", "hijos-de-dune-frank-herbert"),
]


@pytest.mark.parametrize("name,expected", REAL_NAMES)
def test_slug_matches_the_real_device_filenames(name, expected):
    assert publish.slug_for(name) == expected


@pytest.mark.parametrize("name,expected", [
    # Accents are outside [a-z0-9]: the vowel disappears into the separator.
    ("Canción de Hielo y Fuego.epub", "canci-n-de-hielo-y-fuego"),
    # Every non-alphanumeric run becomes one dash, not one per character.
    ("A -- B__C...D.epub", "a-b-c-d"),
    # Leading and trailing punctuation produces no empty edges.
    ("  !!! The Hobbit ??? .epub", "the-hobbit"),
    # A filename that is already a slug stays untouched.
    ("the-hobbit", "the-hobbit"),
    # The EPUB suffix is optional, and its case does not matter.
    ("Book Name", "book-name"),
    ("BOOK NAME.EPUB", "book-name"),
    ("Book Name.Epub", "book-name"),
    # Only the basename is considered, on either separator convention.
    ("/mnt/us/documents/Calibre/Book.epub", "book"),
    ("C:\\documents\\Book.epub", "book"),
    # Underscores, dots and brackets are all separators with no special case.
    ("freedom(r).epub", "freedom-r"),
    ("", ""),
])
def test_slug_rule_edges(name, expected):
    assert publish.slug_for(name) == expected


def test_print_slug_needs_no_out_or_dest(monkeypatch, capsys):
    monkeypatch.setattr(
        "sys.argv", ["publish.py", "--print-slug", "Daniel Suárez - Daemon.epub"]
    )

    assert publish.main() == 0
    assert capsys.readouterr().out == "daniel-su-rez-daemon\n"


def _alignment(title="Daemon"):
    return {
        "schema": 1,
        "book": {
            "title": title,
            "author": "Test Author",
            "language": "es",
            "source_sha256": "e" * 64,
        },
        "voice": {"name": "voice", "engine": "piper"},
        "audio": {"file": "audio.m4b", "duration": 8.0},
        "units": [{"index": 0, "text": "One sentence.", "start": 0.0, "end": 8.0}],
    }


def _pair(tmp_path, alignment=None):
    out = tmp_path / "out"
    out.mkdir(parents=True, exist_ok=True)
    (out / "audio.m4b").write_bytes(b"fake m4b bytes")
    (out / "alignment.json").write_text(
        json.dumps(alignment or _alignment(), indent=2), encoding="utf-8"
    )
    return out


def _run(monkeypatch, *argv):
    monkeypatch.setattr("sys.argv", ["publish.py", *argv])
    return publish.main()


def _failures(monkeypatch, *argv):
    with pytest.raises(SystemExit) as excinfo:
        _run(monkeypatch, *argv)
    return str(excinfo.value)


def test_explicit_slug_that_disagrees_with_device_name_fails(tmp_path, monkeypatch):
    out = _pair(tmp_path)
    message = _failures(
        monkeypatch,
        "--out", str(out), "--dest", str(tmp_path / "served"),
        "--slug", "liberty",
        "--device-name", "Freedom(r) - Daniel Suarez.epub",
    )

    assert "liberty" in message
    assert "freedom-r-daniel-suarez" in message
    assert not (tmp_path / "served").exists()


def test_explicit_slug_that_agrees_with_device_name_publishes(tmp_path, monkeypatch):
    out = _pair(tmp_path)
    dest = tmp_path / "served"

    assert _run(
        monkeypatch,
        "--out", str(out), "--dest", str(dest),
        "--slug", "daniel-su-rez-daemon",
        "--device-name", "Daniel Suárez - Daemon.epub",
        "--render", "piper-1",
    ) == 0

    manifest = json.loads(
        (dest / "daniel-su-rez-daemon" / "manifest.json").read_text(encoding="utf-8")
    )
    assert manifest["source"] == {
        "epub_sha256": "e" * 64,
        "device_name": "Daniel Suárez - Daemon.epub",
    }


def test_device_name_alone_derives_the_slug(tmp_path, monkeypatch, capsys):
    out = _pair(tmp_path)
    dest = tmp_path / "served"

    assert _run(
        monkeypatch,
        "--out", str(out), "--dest", str(dest),
        "--device-name", "/mnt/us/documents/Calibre/Hijos de Dune - Frank Herbert.epub",
        "--render", "piper-1",
    ) == 0

    assert (dest / "hijos-de-dune-frank-herbert" / "audio.m4b").is_file()
    assert "slug: hijos-de-dune-frank-herbert" in capsys.readouterr().out


def _mock_kindle_path():
    candidates = [
        Path(__file__).resolve().parents[2] / "app-dev" / "mock_kindle.py",
        Path("/app/app-dev/mock_kindle.py"),
    ]
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    pytest.skip("mock_kindle.py not staged; run ./run.sh test")


def _free_udp_port():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _wait_for_kindle(port, process, timeout=10.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise AssertionError(
                f"mock Kindle exited: {process.stderr.read().decode('utf-8', 'replace')}"
            )
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.settimeout(0.5)
            try:
                sock.sendto(b"ping", ("127.0.0.1", port))
                if sock.recvfrom(1024)[0] == b"pong":
                    return
            except OSError:
                pass
        time.sleep(0.1)
    raise AssertionError("mock Kindle did not answer ping")


@contextlib.contextmanager
def kindle_serving(documents):
    port = _free_udp_port()
    command = [
        sys.executable,
        str(_mock_kindle_path()),
        "--demo-drift",
        "--bind", "127.0.0.1",
        "--port", str(port),
        "--quiet",
    ]
    for document in documents:
        command += ["--document", document]
    process = subprocess.Popen(
        command, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE
    )
    try:
        _wait_for_kindle(port, process)
        yield port
    finally:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


@pytest.fixture
def fake_kindle():
    with kindle_serving([
        "Daniel Suárez - Daemon.epub",
        "Freedom(r) - Daniel Suarez.epub",
        "Hijos de Dune - Frank Herbert.epub",
    ]) as port:
        yield port


def test_kindle_resolves_the_title_to_one_device_file(tmp_path, monkeypatch, fake_kindle):
    out = _pair(tmp_path, _alignment("Daemon"))
    dest = tmp_path / "served"

    assert _run(
        monkeypatch,
        "--out", str(out), "--dest", str(dest),
        "--kindle", "127.0.0.1", "--kindle-port", str(fake_kindle),
        "--render", "piper-1",
    ) == 0

    assert (dest / "daniel-su-rez-daemon" / "audio.m4b").is_file()
    manifest = json.loads(
        (dest / "daniel-su-rez-daemon" / "manifest.json").read_text(encoding="utf-8")
    )
    assert manifest["source"] == {
        "epub_sha256": "e" * 64,
        "kindle": "127.0.0.1",
        "kindle_file": "Daniel Suárez - Daemon.epub",
    }


def test_kindle_refuses_to_guess_when_several_files_match(tmp_path, monkeypatch):
    # "Dune" appears in two installed files: the tool must list both and stop.
    with kindle_serving([
        "Hijos de Dune - Frank Herbert.epub",
        "Dune - Frank Herbert.epub",
    ]) as port:
        out = _pair(tmp_path, _alignment("Dune"))
        message = _failures(
            monkeypatch,
            "--out", str(out), "--dest", str(tmp_path / "served"),
            "--kindle", "127.0.0.1", "--kindle-port", str(port),
        )

    assert "several files" in message
    assert "Hijos de Dune - Frank Herbert.epub" in message
    assert "Dune - Frank Herbert.epub" in message


def test_kindle_reports_candidates_when_nothing_matches(
        tmp_path, monkeypatch, fake_kindle):
    out = _pair(tmp_path, _alignment("Moby Dick"))

    message = _failures(
        monkeypatch,
        "--out", str(out), "--dest", str(tmp_path / "served"),
        "--kindle", "127.0.0.1", "--kindle-port", str(fake_kindle),
    )

    assert "no file" in message
    assert "Hijos de Dune - Frank Herbert.epub" in message
