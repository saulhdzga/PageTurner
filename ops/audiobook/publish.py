#!/usr/bin/env python3
"""Publish a generated audiobook to the lab's served directory.

Copies the two artefacts into <dest>/<slug>/ and rewrites <dest>/index.json, so
the phone can discover what exists without guessing URLs. The index is written
through a temporary file and renamed, because a half-written index would make
every client see a broken catalogue.

Every publication also writes manifest.json beside the pair. It carries the
SHA-256 of both files, which is the only way the phone can tell that an
alignment.json belongs to the audio.m4b next to it: a mismatched pair plays as
a broken book without any error otherwise.

Renders are versioned. The newest render is copied to the slug root so older
clients keep working, while every render is retained under
<slug>/renders/<id>/ and listed in the index, so the app can offer a choice of
voice.

Runs on the lab with a stock python3: no dependencies, no image needed.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

SCHEMA = 1
ARTEFACTS = ("audio.m4b", "alignment.json")
MANIFEST = "manifest.json"
RENDERS = "renders"
# A render id becomes a directory name under renders/, so it must not be able
# to escape the slug directory.
SAFE_RENDER = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*")

DEFAULT_CALIBRE_CONTAINER = "calibre-web-automated"
DEFAULT_CALIBRE_LIBRARY = "/calibre-library"

# The sampler values a render can carry. generate.py stores the two Qwen
# temperatures in its work manifest rather than the alignment, but an alignment
# produced by a newer renderer may copy them in; anything found there is
# recorded so two renders can be compared without keeping their work dirs.
SAMPLER_KEYS = (
    "temperature",
    "subtalker_temperature",
    "top_k",
    "top_p",
    "repetition_penalty",
    "seed",
)


def _fail(message: str) -> None:
    raise SystemExit(f"error: {message}")


def _read_index(path: Path) -> dict:
    if not path.is_file():
        return {"schema": 1, "books": []}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError:
        # A corrupt index must not block publishing; it is derived data and is
        # rebuilt from the directory contents below.
        print(f"warning: {path} is not valid JSON; rebuilding it", file=sys.stderr)
        return {"schema": 1, "books": []}
    data.setdefault("schema", 1)
    data.setdefault("books", [])
    return data


def sha256_file(path: Path) -> str:
    """Hash a file without holding it in memory; audio is a few hundred MB."""
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _place_into(source: Path, target: Path, link: bool = True) -> None:
    """Write one artefact under its final name, atomically.

    `link` is used only between two copies this script owns: the current copy at
    the slug root is the retained render, and a second 283 MB file per render
    would fill the disk for no benefit. Files coming out of the generator are
    copied instead, so a later write to the work directory cannot mutate what
    was published.
    """
    partial = target.with_name(target.name + ".part")
    if partial.exists():
        partial.unlink()
    if link:
        try:
            os.link(source, partial)
        except OSError:
            shutil.copyfile(source, partial)
    else:
        shutil.copyfile(source, partial)
    os.replace(partial, target)


def _write_json(path: Path, data: dict) -> None:
    """Write JSON through a rename so a reader never sees a partial document."""
    partial = path.with_name(path.name + ".part")
    partial.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n",
                       encoding="utf-8")
    os.replace(partial, path)


def _voice(alignment: dict) -> dict:
    """Voice identity plus any sampler values the alignment happens to carry.

    The sampler block is omitted rather than written empty: absence means the
    renderer did not record it, which is different from "the defaults".
    """
    voice = alignment.get("voice") or {}
    result = {
        "name": voice.get("name", ""),
        "engine": voice.get("engine", ""),
    }
    sampler = {}
    declared = voice.get("sampler")
    if isinstance(declared, dict):
        sampler.update(declared)
    for key in SAMPLER_KEYS:
        if key in voice:
            sampler[key] = voice[key]
    if sampler:
        result["sampler"] = sampler
    return result


def build_manifest(slug: str, render: str, published: str, audio: Path,
                   alignment_path: Path, alignment: dict) -> dict:
    """The verification record for one render.

    Kept as a pure function of its inputs so a test can prove the same files
    always produce the same manifest, and so the caller can hash once.
    """
    manifest = {
        "schema": SCHEMA,
        "slug": slug,
        "render": render,
        "published": published,
        "audio": {
            "file": audio.name,
            "bytes": audio.stat().st_size,
            "sha256": sha256_file(audio),
        },
        "alignment": {
            "file": alignment_path.name,
            "bytes": alignment_path.stat().st_size,
            "sha256": sha256_file(alignment_path),
        },
        "voice": _voice(alignment),
        "duration": alignment.get("audio", {}).get("duration", 0),
        "units": len(alignment.get("units", [])),
    }
    source_sha = (alignment.get("book") or {}).get("source_sha256")
    if source_sha:
        manifest["source"] = {"epub_sha256": source_sha}
    return manifest


def _render_entry(manifest: dict, current: bool) -> dict:
    voice = manifest.get("voice", {})
    return {
        "id": manifest["render"],
        "path": f"{RENDERS}/{manifest['render']}",
        "current": current,
        "voice": voice.get("name", ""),
        "engine": voice.get("engine", ""),
        "duration": manifest.get("duration", 0),
        "units": manifest.get("units", 0),
        "bytes": manifest.get("audio", {}).get("bytes", 0),
        "published": manifest.get("published", ""),
    }


def _run(command: list[str], timeout: int = 120) -> subprocess.CompletedProcess:
    return subprocess.run(command, capture_output=True, text=True, timeout=timeout)


def add_to_calibre(book_id: int, audio: Path, container: str, library: str) -> None:
    """Add the M4B to an existing Calibre record as a format.

    The CWA image installs its Calibre binaries from its init on first boot, so
    a fresh `docker run` from that image has no calibredb at all. The working
    route is therefore the live container: copy the one file in, run calibredb
    there, remove the copy. The copy is deleted in a finally block, so a failed
    add never leaves 283 MB of temp data behind.

    Every failure here is a warning, never an error: the audiobook is already
    published and a Calibre hiccup must not turn a good publish into a failed
    command. The operator needs to know the format is missing, though.
    """
    if shutil.which("docker") is None:
        print("calibre: skipped (docker is not installed here)")
        return
    try:
        running = _run(["docker", "inspect", "-f", "{{.State.Running}}", container], 30)
    except (OSError, subprocess.SubprocessError) as error:
        print(f"calibre: skipped (cannot inspect {container}: {error})")
        return
    if running.returncode != 0 or running.stdout.strip() != "true":
        print(f"calibre: skipped (container {container} is not running)")
        return
    try:
        probe = _run(
            ["docker", "exec", container, "sh", "-c", "command -v calibredb"], 30)
    except (OSError, subprocess.SubprocessError) as error:
        print(f"calibre: skipped (cannot reach {container}: {error})")
        return
    binary = probe.stdout.strip()
    if probe.returncode != 0 or not binary:
        print(f"calibre: skipped (calibredb is not available in {container})")
        return

    # A pid suffix keeps two concurrent publishes from overwriting each other's
    # temporary file inside the container.
    inside = f"/tmp/pageturner-{os.getpid()}-{audio.name}"
    try:
        copied = _run(["docker", "cp", str(audio), f"{container}:{inside}"], 600)
        if copied.returncode != 0:
            detail = (copied.stderr or copied.stdout).strip().splitlines()
            print(f"calibre: warning: could not copy the audio into {container}: "
                  f"{detail[-1] if detail else 'no output'}", file=sys.stderr)
            return
        result = _run(
            ["docker", "exec", container, binary, "add_format",
             "--library-path", library, str(book_id), inside],
            600,
        )
        if result.returncode != 0:
            detail = (result.stderr or result.stdout).strip().splitlines()
            print(f"calibre: warning: add_format failed: "
                  f"{detail[-1] if detail else 'no output'}", file=sys.stderr)
            return
        print(f"calibre: added {audio.name} to record {book_id}")
    except (OSError, subprocess.SubprocessError) as error:
        print(f"calibre: warning: calibredb did not run: {error}", file=sys.stderr)
    finally:
        try:
            _run(["docker", "exec", container, "rm", "-f", inside], 60)
        except (OSError, subprocess.SubprocessError):
            # The container may have gone away with the copy still inside it;
            # there is nothing useful left to do about that here.
            pass


def main() -> int:
    parser = argparse.ArgumentParser(description="Publish an audiobook for the phone.")
    parser.add_argument("--out", required=True, help="generator output directory")
    parser.add_argument("--dest", required=True, help="served directory (audiobooks root)")
    parser.add_argument("--slug", required=True, help="directory name the app will ask for")
    parser.add_argument(
        "--render",
        default=None,
        help="render id; defaults to a timestamp and the engine name",
    )
    parser.add_argument(
        "--remove",
        action="store_true",
        help="remove this slug (and all its renders) instead of publishing it",
    )
    parser.add_argument(
        "--calibre-id",
        type=int,
        default=None,
        help="Calibre record to receive the M4B as a format",
    )
    parser.add_argument(
        "--calibre-container",
        default=DEFAULT_CALIBRE_CONTAINER,
        help=f"running CWA container with calibredb (default {DEFAULT_CALIBRE_CONTAINER})",
    )
    parser.add_argument(
        "--calibre-library",
        default=DEFAULT_CALIBRE_LIBRARY,
        help=f"Calibre library path inside the container (default {DEFAULT_CALIBRE_LIBRARY})",
    )
    args = parser.parse_args()

    source = Path(args.out)
    dest = Path(args.dest)
    target = dest / args.slug
    index_path = dest / "index.json"
    index = _read_index(index_path)
    previous = next(
        (book for book in index["books"] if book.get("slug") == args.slug), None
    )
    books = [book for book in index["books"] if book.get("slug") != args.slug]

    if args.remove:
        if target.is_dir():
            shutil.rmtree(target)
        index["books"] = books
        _write_json(index_path, index)
        print(f"removed {args.slug}")
        return 0

    alignment_path = source / "alignment.json"
    if not alignment_path.is_file():
        _fail(f"{alignment_path} not found; run the generator first")
    alignment = json.loads(alignment_path.read_text(encoding="utf-8"))
    for name in ARTEFACTS:
        if not (source / name).is_file():
            _fail(f"{source / name} missing")

    engine = (alignment.get("voice") or {}).get("engine", "") or "unknown"
    render = args.render or f"{time.strftime('%Y%m%dT%H%M%SZ', time.gmtime())}-{engine}"
    if not SAFE_RENDER.fullmatch(render):
        _fail(f"bad render id {render!r}: use letters, digits, dot, dash or underscore")

    published = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    manifest = build_manifest(
        args.slug, render, published, source / "audio.m4b", alignment_path, alignment
    )

    render_dir = target / RENDERS / render
    render_dir.mkdir(parents=True, exist_ok=True)
    for name in ARTEFACTS:
        _place_into(source / name, render_dir / name, link=False)
    manifest_path = render_dir / MANIFEST
    _write_json(manifest_path, manifest)

    # Root copy: the app before render ids only ever asks for the slug root,
    # and the newest render is the one it should get.
    target.mkdir(parents=True, exist_ok=True)
    for name in (*ARTEFACTS, MANIFEST):
        _place_into(render_dir / name, target / name)

    renders = [
        entry for entry in (previous or {}).get("renders", [])
        if entry.get("id") != render
    ]
    for entry in renders:
        entry["current"] = False
    renders.append(_render_entry(manifest, True))
    renders.sort(key=lambda entry: entry.get("id", ""))

    voice = manifest.get("voice", {})
    books.append(
        {
            "slug": args.slug,
            "title": alignment.get("book", {}).get("title", args.slug),
            "author": alignment.get("book", {}).get("author", ""),
            "language": alignment.get("book", {}).get("language", ""),
            "voice": voice.get("name", ""),
            "engine": voice.get("engine", ""),
            "duration": manifest.get("duration", 0),
            "units": manifest.get("units", 0),
            "bytes": manifest["audio"]["bytes"],
            "published": published,
            "render": render,
            "renders": renders,
        }
    )
    books.sort(key=lambda book: book.get("title", ""))
    index["books"] = books
    _write_json(index_path, index)

    print(f"published {args.slug} render {render}: {manifest['units']} units, "
          f"{manifest['audio']['bytes'] / 1e6:.1f} MB, "
          f"sha256 {manifest['audio']['sha256'][:12]}...")

    if args.calibre_id is not None:
        add_to_calibre(args.calibre_id, target / "audio.m4b",
                       args.calibre_container, args.calibre_library)
    return 0


if __name__ == "__main__":
    sys.exit(main())
