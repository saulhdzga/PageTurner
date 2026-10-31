#!/usr/bin/env python3
"""Removes the "(no oficial)" marker from CWA titles, whatever route a book took.

Runs against the library itself via calibredb, so it is independent of how a
book arrived: the app's ingest endpoint, a file dropped into the ingest folder,
an OPDS download, or a manual import.

Calibre rewrites the book folder and file name from the metadata, so fixing the
title fixes the file name too.

Safe to run on a schedule: it only touches titles that still contain the marker
and reports what it changed. Run with --dry-run to see the plan.
"""

import json
import re
import subprocess
import sys

CONTAINER = "calibre-web-automated"
LIBRARY = "/calibre-library"

# "no oficial" in the shapes that actually appear, with optional brackets or a
# separating dash/underscore.
MARKER = re.compile(
    r"\s*[\(\[\{]\s*no\s+oficial\s*[\)\]\}]\s*"
    r"|\s*[-–—_]\s*no\s+oficial\b\s*"
    r"|\s*\bno\s+oficial\b\s*",
    re.IGNORECASE,
)
EDGE_SEPARATORS = re.compile(r"\s*[-–—_]\s*$|^\s*[-–—_]\s*")


def clean(title):
    cleaned = MARKER.sub(" ", title)
    cleaned = re.sub(r"\s{2,}", " ", cleaned)
    cleaned = re.sub(r"\s+([.,:;])", r"\1", cleaned)
    cleaned = EDGE_SEPARATORS.sub("", cleaned).strip(" ._-–—")
    return cleaned


def calibredb(*args):
    cmd = ["docker", "exec", CONTAINER, "calibredb"] + list(args) + [
        "--library-path", LIBRARY,
    ]
    result = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    if result.returncode != 0:
        raise RuntimeError(result.stderr.strip()[:300] or "calibredb failed")
    return result.stdout


def main():
    dry_run = "--dry-run" in sys.argv
    books = json.loads(calibredb("list", "--for-machine", "--fields", "id,title"))

    changed = 0
    for book in books:
        title = (book.get("title") or "").strip()
        if not title or not MARKER.search(title):
            continue
        new_title = clean(title)
        if not new_title or new_title == title:
            continue
        if dry_run:
            print("would rename: %r -> %r" % (title, new_title))
            changed += 1
            continue
        try:
            calibredb("set_metadata", str(book["id"]), "--field", "title:" + new_title)
            print("renamed: %r -> %r" % (title, new_title))
            changed += 1
        except Exception as exc:  # noqa: BLE001 - keep going, report at the end
            print("failed on id %s (%r): %s" % (book["id"], title, exc))

    print("done: %d book(s) %s" % (changed, "would change" if dry_run else "changed"))


if __name__ == "__main__":
    main()
