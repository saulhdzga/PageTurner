#!/usr/bin/env python3
"""Series cleanup for the CWA library.

Only touches things that are objectively wrong; it does not renumber a series
or fill gaps, because a gap can mean "a book you do not own" and renumbering
would destroy that.

  * imprints recorded as series (Nova, Solaris Ficción) -> series cleared
  * duplicate positions -> moved to a fractional slot derived from pubdate
  * position 0 -> next available fractional slot

Ordering policy, in priority order:

  1. The series' official numbering (publisher / Wikipedia / author's site).
  2. Publication date, when no official numbering exists.

Publication date alone is not good enough: novellas are often numbered by
reading order, so a later-printed prequel belongs before book one.

Run with --dry-run to see the plan.
"""

import json
import subprocess
import sys

CONTAINER = "calibre-web-automated"
LIBRARY = "/calibre-library"

# Publisher collections, not reading series.
IMPRINTS = {"Nova", "Solaris Ficción"}

# Explicit moves: duplicate or zero positions, placed by publication order
# relative to the books that already hold integer slots.
MOVES = {
    # Dune companions, each published between two main novels.
    76: ("5.5", "El camino hacia Dune (1984, between Heretics 5 and Chapterhouse 6)"),
    79: ("7.5", "Tesoro en la arena (2006, between Hunters 7 and Sandworms 8)"),
    62: ("8.5", "Las aguas de Kanly (2016, after Sandworms 8)"),
    77: ("8.6", "Las arenas de Dune (2025, latest collection)"),
    # The Expanse novellas. Official numbering from the series' own list:
    # Drive is 0.1 and The Churn 0.5, because both are prequels. Publication
    # date would have put The Churn at 4.5 and been wrong - novellas are placed
    # by reading order, not by when they were printed.
    25: ("0.1", "Drive (official: 0.1, prequel)"),
    30: ("0.5", "The Churn (official: 0.5, despite 2014 publication)"),
    # Halo: one book claims 1.0 alongside The Fall of Reach, another claims 13.0.
    100: ("30.5", "El protocolo rubicón (2022, newest in the series)"),
    102: ("16.5", "Humo y sombras (2018, between Legacy 16 and Blood 23)"),
}


def calibredb(*args):
    cmd = ["docker", "exec", CONTAINER, "calibredb"] + list(args) + [
        "--library-path", LIBRARY,
    ]
    result = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    if result.returncode != 0:
        raise RuntimeError(result.stderr.strip()[:300] or "calibredb failed")
    return result.stdout


def main():
    dry = "--dry-run" in sys.argv
    books = json.loads(calibredb("list", "--for-machine",
                                 "--fields", "id,title,series,series_index"))

    for book in books:
        series = (book.get("series") or "").strip()
        if series in IMPRINTS:
            label = "%s  [%s]" % (book["title"], series)
            if dry:
                print("would clear series:", label)
            else:
                try:
                    calibredb("set_metadata", str(book["id"]), "--field", "series:")
                    print("cleared series:", label)
                except Exception as exc:  # noqa: BLE001
                    print("failed to clear %s: %s" % (book["id"], exc))

    for book in books:
        move = MOVES.get(book["id"])
        if not move:
            continue
        index, why = move
        if dry:
            print("would set %s -> %s   (%s)" % (book["title"], index, why))
            continue
        try:
            calibredb("set_metadata", str(book["id"]), "--field",
                      "series_index:" + index)
            print("set %s -> %s" % (book["title"], index))
        except Exception as exc:  # noqa: BLE001
            print("failed on %s: %s" % (book["id"], exc))


if __name__ == "__main__":
    main()
