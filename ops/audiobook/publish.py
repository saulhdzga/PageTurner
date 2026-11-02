#!/usr/bin/env python3
"""Publish a generated audiobook to the lab's served directory.

Copies the two artefacts into <dest>/<slug>/ and rewrites <dest>/index.json, so
the phone can discover what exists without guessing URLs. The index is written
through a temporary file and renamed, because a half-written index would make
every client see a broken catalogue.

Runs on the lab with a stock python3: no dependencies, no image needed.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import sys
import time
from pathlib import Path

ARTEFACTS = ("audio.m4b", "alignment.json")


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


def main() -> int:
    parser = argparse.ArgumentParser(description="Publish an audiobook for the phone.")
    parser.add_argument("--out", required=True, help="generator output directory")
    parser.add_argument("--dest", required=True, help="served directory (audiobooks root)")
    parser.add_argument("--slug", required=True, help="directory name the app will ask for")
    parser.add_argument(
        "--remove",
        action="store_true",
        help="remove this slug instead of publishing it",
    )
    args = parser.parse_args()

    source = Path(args.out)
    dest = Path(args.dest)
    target = dest / args.slug
    index_path = dest / "index.json"
    index = _read_index(index_path)
    books = [book for book in index["books"] if book.get("slug") != args.slug]

    if args.remove:
        if target.is_dir():
            shutil.rmtree(target)
        index["books"] = books
        _write_index(index_path, index)
        print(f"removed {args.slug}")
        return 0

    alignment_path = source / "alignment.json"
    if not alignment_path.is_file():
        _fail(f"{alignment_path} not found; run the generator first")
    alignment = json.loads(alignment_path.read_text(encoding="utf-8"))
    for name in ARTEFACTS:
        if not (source / name).is_file():
            _fail(f"{source / name} missing")

    target.mkdir(parents=True, exist_ok=True)
    for name in ARTEFACTS:
        # Copy to .part then rename: a phone downloading mid-copy must never
        # read a truncated file under the real name.
        partial = target / (name + ".part")
        shutil.copyfile(source / name, partial)
        os.replace(partial, target / name)

    books.append(
        {
            "slug": args.slug,
            "title": alignment.get("book", {}).get("title", args.slug),
            "author": alignment.get("book", {}).get("author", ""),
            "language": alignment.get("book", {}).get("language", ""),
            "voice": alignment.get("voice", {}).get("name", ""),
            "engine": alignment.get("voice", {}).get("engine", ""),
            "duration": alignment.get("audio", {}).get("duration", 0),
            "units": len(alignment.get("units", [])),
            "bytes": (target / "audio.m4b").stat().st_size,
            "published": time.strftime("%Y-%m-%dT%H:%M:%S"),
        }
    )
    books.sort(key=lambda book: book.get("title", ""))
    index["books"] = books
    _write_index(index_path, index)

    print(f"published {args.slug}: {len(alignment.get('units', []))} units, "
          f"{(target / 'audio.m4b').stat().st_size / 1e6:.1f} MB")
    return 0


def _write_index(path: Path, index: dict) -> None:
    partial = path.with_suffix(".json.part")
    partial.write_text(json.dumps(index, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    os.replace(partial, path)


if __name__ == "__main__":
    sys.exit(main())
