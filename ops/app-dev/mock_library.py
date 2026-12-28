#!/usr/bin/env python3
"""Write a PageTurner library cache fixture.

The library screen is normally painted from what the Kindle and CWA reported on
the last successful refresh (see LibraryCache.java). This script builds that
same on-disk file from a fixed, hand-written library, so the screen can be
rendered in an emulator with no CWA, no Kindle and no network.

The JSON it writes must match LibraryCache.toJson():

    root      version, hash, saved_at, installed, catalog, missing, progress,
              meta, audiobooks, device_answered
    installed {name, path}
    catalog   {title, author, href, cover, updated}
    progress  {name, path, percent, finished}
    meta      {title, authors, series, pubdate, series_index, position, position_raw}
    audiobooks {slug, title, author, language, voice, engine, duration, units,
                bytes, published, render, renders}
    render    {id, current, voice, engine, duration, units, bytes, published}

    (catalog and missing share one shape; meta is keyed by the normalised title,
    exactly like LibraryActivity.metaByTitle.)

The file name is LibraryCache.key(url, user): sha256 of the trimmed URL, a
newline, and the trimmed user. The app only reads that name, so the prefs must
carry the same two values or the fixture is invisible to the screen.

Usage:
    python3 ops/app-dev/mock_library.py \\
        --cwa-url https://books.example.dev --cwa-user saul \\
        -o /tmp/library-cache.json

    python3 ops/app-dev/mock_library.py \\
        --cwa-url https://books.example.dev --cwa-user saul --prefs-xml
"""

import argparse
import hashlib
import json
import sys
import time
import unicodedata
from pathlib import Path

VERSION = 2
PREFIX = "library-cache-"
SUFFIX = ".json"

# Published audiobook fixture. Dune matches a device file by exact slug and
# carries two renders so the render chooser can be exercised. Children of
# Dune has no device file and matches its catalogue row by folded title and
# author; 2666 likewise, with an accented author name (Roberto Bolaño).
AUDIOBOOKS = [
    {
        "slug": "dune-frank-herbert",
        "title": "Dune",
        "author": "Frank Herbert",
        "language": "en",
        "voice": "es-MX-JorgeNeural",
        "engine": "edge",
        "duration": 73800.0,
        "units": 5120,
        "bytes": 225646596,
        "published": "2026-12-27T20:00:00+00:00",
        "render": "v2",
        "renders": [
            {
                "id": "v2",
                "current": True,
                "voice": "es-MX-JorgeNeural",
                "engine": "edge",
                "duration": 73800.0,
                "units": 5120,
                "bytes": 225646596,
                "published": "2026-12-27T20:00:00+00:00",
            },
            {
                "id": "v1",
                "current": False,
                "voice": "es-MX-DaliaNeural",
                "engine": "edge",
                "duration": 74100.0,
                "units": 5120,
                "bytes": 226100000,
                "published": "2026-12-26T18:00:00+00:00",
            },
        ],
    },
    {
        "slug": "children-of-dune",
        "title": "Children of Dune",
        "author": "Frank Herbert",
        "language": "en",
        "voice": "es-MX-JorgeNeural",
        "engine": "edge",
        "duration": 65400.0,
        "units": 4600,
        "bytes": 198000000,
        "published": "2026-12-27T21:00:00+00:00",
        "render": "r1",
        "renders": [
            {
                "id": "r1",
                "current": True,
                "voice": "es-MX-JorgeNeural",
                "engine": "edge",
                "duration": 65400.0,
                "units": 4600,
                "bytes": 198000000,
                "published": "2026-12-27T21:00:00+00:00",
            },
        ],
    },
    {
        "slug": "2666-roberto-bolano",
        "title": "2666",
        "author": "Roberto Bolaño",
        "language": "es",
        "voice": "es-MX-JorgeNeural",
        "engine": "edge",
        "duration": 130200.0,
        "units": 9000,
        "bytes": 401000000,
        "published": "2026-12-27T22:00:00+00:00",
        "render": "r1",
        "renders": [
            {
                "id": "r1",
                "current": True,
                "voice": "es-MX-JorgeNeural",
                "engine": "edge",
                "duration": 130200.0,
                "units": 9000,
                "bytes": 401000000,
                "published": "2026-12-27T22:00:00+00:00",
            },
        ],
    },
]

# ---------------------------------------------------------------- library
#
# One tuple per book: (series, index, title, author, pubdate, on_device,
# percent, finished). Series is "" for a standalone title. `on_device` false
# means the book is in CWA but not on the Kindle: it becomes a `missing`
# entry and renders the "Not on Kindle" chip.
#
# The composition is deliberate:
#   * a 12-book series (Dune), 6 (The Expanse), 2 (Three-Body), plus Foundation
#     and Earthsea, so section lengths vary (12 fills rows exactly, 2 leaves a
#     short last row, which is what tests the grouped-grid padding);
#   * 10 standalones, which all collapse into one "Standalone" section;
#   * six missing books, two of them inside Dune;
#   * a mix of 0%, mid-book and finished progress.
#
# Dune book 1 is finished and book 2 is mid-book so that one screenful of the
# Dune section shows "✓ Read", "◐ 47%" and "↓ Not on Kindle" together.

SERIES_BOOKS = [
    ("Dune", 1, "Dune", "Frank Herbert", "1965-08-01", True, 100, True),
    ("Dune", 2, "Dune Messiah", "Frank Herbert", "1969-10-15", True, 47, False),
    ("Dune", 3, "Children of Dune", "Frank Herbert", "1976-04-21", False, 0, False),
    ("Dune", 4, "God Emperor of Dune", "Frank Herbert", "1981-05-28", True, 12, False),
    ("Dune", 5, "Heretics of Dune", "Frank Herbert", "1984-04-01", True, 0, False),
    ("Dune", 6, "Chapterhouse: Dune", "Frank Herbert", "1985-07-01", False, 0, False),
    ("Dune", 7, "House Atreides", "Brian Herbert, Kevin J. Anderson", "1999-10-01", True, 0, False),
    ("Dune", 8, "House Harkonnen", "Brian Herbert, Kevin J. Anderson", "2000-10-01", True, 0, False),
    ("Dune", 9, "House Corrino", "Brian Herbert, Kevin J. Anderson", "2001-09-01", True, 0, False),
    ("Dune", 10, "The Butlerian Jihad", "Brian Herbert, Kevin J. Anderson", "2002-09-01", True, 0, False),
    ("Dune", 11, "The Machine Crusade", "Brian Herbert, Kevin J. Anderson", "2003-08-01", True, 0, False),
    ("Dune", 12, "The Battle of Corrin", "Brian Herbert, Kevin J. Anderson", "2004-08-01", True, 0, False),

    ("The Expanse", 1, "Leviathan Wakes", "James S. A. Corey", "2011-06-02", True, 63, False),
    ("The Expanse", 2, "Caliban's War", "James S. A. Corey", "2012-06-26", True, 0, False),
    ("The Expanse", 3, "Abaddon's Gate", "James S. A. Corey", "2013-06-04", True, 100, True),
    ("The Expanse", 4, "Cibola Burn", "James S. A. Corey", "2014-06-17", False, 0, False),
    ("The Expanse", 5, "Nemesis Games", "James S. A. Corey", "2015-06-02", True, 0, False),
    ("The Expanse", 6, "Babylon's Ashes", "James S. A. Corey", "2016-12-06", True, 0, False),

    ("Trilogía de los Tres Cuerpos", 1, "El problema de los tres cuerpos",
     "Liu Cixin", "2008-01-01", True, 0, False),
    ("Trilogía de los Tres Cuerpos", 2, "El bosque oscuro",
     "Liu Cixin", "2008-05-01", False, 0, False),

    ("Foundation", 1, "Foundation", "Isaac Asimov", "1951-06-01", True, 38, False),
    ("Foundation", 2, "Foundation and Empire", "Isaac Asimov", "1952-01-01", True, 0, False),
    ("Foundation", 3, "Second Foundation", "Isaac Asimov", "1953-01-01", True, 0, False),
    ("Foundation", 4, "Foundation's Edge", "Isaac Asimov", "1982-06-01", True, 0, False),
    ("Foundation", 5, "Foundation and Earth", "Isaac Asimov", "1986-09-01", True, 0, False),
    ("Foundation", 6, "Prelude to Foundation", "Isaac Asimov", "1988-11-01", True, 0, False),
    ("Foundation", 7, "Forward the Foundation", "Isaac Asimov", "1993-04-01", True, 0, False),

    ("Earthsea", 1, "A Wizard of Earthsea", "Ursula K. Le Guin", "1968-11-01", True, 91, False),
    ("Earthsea", 2, "The Tombs of Atuan", "Ursula K. Le Guin", "1970-12-01", True, 0, False),
    ("Earthsea", 3, "The Farthest Shore", "Ursula K. Le Guin", "1972-09-01", True, 0, False),
    ("Earthsea", 4, "Tehanu", "Ursula K. Le Guin", "1990-09-01", True, 0, False),
    ("Earthsea", 5, "Tales from Earthsea", "Ursula K. Le Guin", "2001-05-01", True, 0, False),
    ("Earthsea", 6, "The Other Wind", "Ursula K. Le Guin", "2001-09-01", True, 0, False),
]

STANDALONES = [
    ("Cien años de soledad", "Gabriel García Márquez", "1967-05-30", True, 0, False),
    ("La sombra del viento", "Carlos Ruiz Zafón", "2001-04-12", True, 100, True),
    ("El nombre de la rosa", "Umberto Eco", "1980-11-01", True, 0, False),
    ("Rayuela", "Julio Cortázar", "1963-06-28", True, 0, False),
    ("Ficciones", "Jorge Luis Borges", "1944-08-01", True, 0, False),
    ("2666", "Roberto Bolaño", "2004-01-01", False, 0, False),
    ("Project Hail Mary", "Andy Weir", "2021-05-04", True, 0, False),
    ("Piranesi", "Susanna Clarke", "2020-09-15", True, 27, False),
    ("The Left Hand of Darkness", "Ursula K. Le Guin", "1969-03-01", True, 0, False),
    ("Klara and the Sun", "Kazuo Ishiguro", "2021-03-02", False, 0, False),
]


def normalize(value):
    """LibraryActivity.normalize: NFD, drop combining marks, letters+digits.

    Mirrors the Java version so `meta` keys land under the name the app looks
    up ("El problema de los tres cuerpos" and its accented filename both become
    "elproblemadelostrescuerpos").
    """
    decomposed = unicodedata.normalize("NFD", value or "")
    out = []
    for char in decomposed:
        if unicodedata.category(char) == "Mn":
            continue
        if char.isalpha() or char.isdigit():
            out.append(char.lower())
    return "".join(out)


def sha256(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def cache_key(url, user):
    """LibraryCache.key: sha256(trim(url) + "\n" + trim(user))."""
    return sha256((url or "").strip() + "\n" + (user or "").strip())


def cache_key_for(backend, url, user):
    """Match LibraryCache.key(backend, url, user) for the selected backend."""
    name = (backend or "cwa").strip()
    if name.lower() == "bookorbit":
        return sha256(name + "\n" + (url or "").strip() + "\n"
                      + (user or "").strip())
    return cache_key(url, user)


def device_file_name(title, author):
    """A plausible Kindle file name: title - first author.epub.

    The title has to survive normalize() inside the file name, because the
    screen matches a device file to a catalogue title by containment. Keeping
    the title verbatim does that without any fuzzy help.
    """
    first_author = author.split(",")[0].strip()
    return f"{title} - {first_author}.epub"


def build(cwa_url):
    base = (cwa_url or "").strip().rstrip("/")
    if base.endswith("/opds"):
        base = base[:-5]

    catalog = []
    installed = []
    missing = []
    progress = []
    meta = {}

    rows = []
    for series, index, title, author, pubdate, on_device, percent, finished in SERIES_BOOKS:
        rows.append((series, index, title, author, pubdate, on_device, percent, finished))
    for title, author, pubdate, on_device, percent, finished in STANDALONES:
        rows.append(("", 0, title, author, pubdate, on_device, percent, finished))

    for book_id, (series, index, title, author, pubdate,
                  on_device, percent, finished) in enumerate(rows, start=1):
        updated = f"{pubdate}T09:00:00+00:00"
        entry = {
            "title": title,
            "author": author,
            "href": f"{base}/download/{book_id}/epub",
            # No cover URL on purpose: the emulator has no network, and the
            # screen must still lay the tiles out from the letter placeholder.
            "cover": "",
            "updated": updated,
        }
        catalog.append(entry)

        name = device_file_name(title, author)
        if on_device:
            installed.append({"name": name, "path": f"/mnt/us/documents/{name}"})
            if percent > 0 or finished:
                progress.append({
                    "name": name,
                    "path": f"/mnt/us/documents/{name}",
                    "percent": percent,
                    "finished": finished,
                })
        else:
            missing.append(entry)

        if series:
            # Only series books carry metadata; a standalone has no entry and
            # the screen labels it "Standalone" for exactly that reason.
            meta[normalize(title)] = {
                "title": title,
                "authors": author,
                "series": series,
                "pubdate": pubdate,
                "series_index": float(index),
                "position": percent if (percent > 0 or finished) else None,
                "position_raw": round(percent / 100.0, 2) if (percent > 0 or finished) else None,
            }

    return {
        "version": VERSION,
        "hash": content_hash(installed, catalog, missing, progress, meta,
                             AUDIOBOOKS, True),
        "saved_at": int(time.time() * 1000),
        "installed": installed,
        "catalog": catalog,
        "missing": missing,
        "progress": progress,
        "meta": meta,
        "audiobooks": AUDIOBOOKS,
        "device_answered": True,
    }


# -------------------------------------------------------------- signature


def _jdouble(value):
    """Double.toString for the values this fixture uses (indexes, hundredths)."""
    if value is None:
        return "null"
    return repr(float(value))


def _jint_or_null(value):
    return "null" if value is None else str(int(value))


def _jbool(value):
    return "true" if value else "false"


def content_hash(installed, catalog, missing, progress, meta,
                 audiobooks=None, device_answered=False):
    """LibraryCache.signature, so the fixture carries the hash the app would.

    The hash only decides whether a successful refresh re-renders, so a wrong
    one is harmless, but matching it means a regenerated fixture behaves exactly
    like a cache the app wrote itself.
    """
    out = [f"v{VERSION}\n", f"device:{_jbool(device_answered)}\n"]

    if installed is None:
        out.append("books:none\n")
    else:
        for book in sorted(installed, key=lambda item: item["path"]):
            out.append(f"book\t{book['path']}\t{book['name']}\n")

    for label, books in (("catalog", catalog), ("missing", missing)):
        if books is None:
            out.append(f"{label}:none\n")
            continue
        for book in sorted(books, key=lambda item: (item["href"], item["title"])):
            out.append(
                f"{label}\t{book['href']}\t{book['title']}\t{book['author']}"
                f"\t{book['cover']}\t{book['updated']}\n")

    if progress is None:
        out.append("progress:none\n")
    else:
        for entry in sorted(progress, key=lambda item: item["path"]):
            out.append(
                f"progress\t{entry['path']}\t{entry['name']}\t{entry['percent']}"
                f"\t{'true' if entry['finished'] else 'false'}\n")

    if meta is not None:
        for key in sorted(meta):
            value = meta[key]
            out.append("\t".join((
                "meta",
                key,
                value["title"],
                value["authors"],
                value["series"],
                value["pubdate"],
                _jdouble(value["series_index"]),
                _jint_or_null(value["position"]),
                _jdouble(value["position_raw"]),
            )) + "\n")

    if audiobooks is None:
        out.append("audiobooks:none\n")
    else:
        for entry in sorted(audiobooks,
                            key=lambda item: (item["slug"], item["render"],
                                              item["title"])):
            out.append("\t".join((
                "audiobook",
                entry["slug"],
                entry["title"],
                entry["author"],
                entry["language"],
                entry["voice"],
                entry["engine"],
                _jdouble(entry["duration"]),
                str(int(entry["units"])),
                str(int(entry["bytes"])),
                entry["published"],
                entry["render"],
            )) + "\n")
            for render in sorted(entry["renders"], key=lambda item: item["id"]):
                out.append("\t".join((
                    "render",
                    entry["slug"],
                    render["id"],
                    _jbool(render["current"]),
                    render["voice"],
                    render["engine"],
                    _jdouble(render["duration"]),
                    str(int(render["units"])),
                    str(int(render["bytes"])),
                    render["published"],
                )) + "\n")

    return sha256("".join(out))


# ------------------------------------------------------------------- cli


def prefs_xml(url, user, backend="cwa", bookorbit_url="", bookorbit_user=""):
    """A complete SharedPreferences file for the fixture.

    Series sorting is what produces the section headers ("DUNE · 12 books"),
    and the grid flag decides which view the activity opens in, so both are
    part of making the screenshot reproducible. BookOrbit mode writes the
    explicit backend plus its URL/user so the fixture cache key matches.
    """
    escape = (lambda text: text.replace("&", "&amp;")
               .replace("<", "&lt;").replace(">", "&gt;")
               .replace("'", "&apos;").replace('"', "&quot;"))
    lines = [
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>",
        "<map>",
        f"    <string name=\"cwa_url\">{escape(url.strip())}</string>",
        f"    <string name=\"cwa_user\">{escape(user.strip())}</string>",
    ]
    if (backend or "cwa").strip().lower() == "bookorbit":
        lines.append("    <string name=\"backend\">bookorbit</string>")
        lines.append(
            f"    <string name=\"bookorbit_url\">{escape(bookorbit_url.strip())}</string>")
        lines.append(
            f"    <string name=\"bookorbit_user\">{escape(bookorbit_user.strip())}</string>")
    lines.append("    <int name=\"library_sort\" value=\"3\" />")
    lines.append("    <boolean name=\"library_grid\" value=\"true\" />")
    lines.append("</map>\n")
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Write a PageTurner library cache fixture for the emulator.")
    parser.add_argument("--cwa-url", required=True,
                        help="CWA base URL; must match the cwa_url preference")
    parser.add_argument("--cwa-user", default="",
                        help="CWA user; must match the cwa_user preference")
    parser.add_argument("--backend", choices=("cwa", "bookorbit"), default="cwa",
                        help="cache key/preset backend (default: cwa)")
    parser.add_argument("--bookorbit-url", default="",
                        help="BookOrbit base URL; required for --backend bookorbit")
    parser.add_argument("--bookorbit-user", default="",
                        help="BookOrbit OPDS user; must match bookorbit_user")
    parser.add_argument("-o", "--out", default=None,
                        help="output path, or a directory to write the canonical "
                             "file name into (default: current directory)")
    parser.add_argument("--prefs-xml", action="store_true",
                        help="print the matching SharedPreferences XML and exit")
    args = parser.parse_args(argv)

    url = args.cwa_url.strip()
    user = args.cwa_user.strip()
    backend = args.backend
    orbit_url = args.bookorbit_url.strip()
    orbit_user = args.bookorbit_user.strip()
    if backend == "bookorbit" and not orbit_url:
        parser.error("--backend bookorbit requires --bookorbit-url")
    if backend == "bookorbit":
        key = cache_key_for(backend, orbit_url, orbit_user)
    else:
        key = cache_key_for(backend, url, user)
    name = f"{PREFIX}{key}{SUFFIX}"

    if args.prefs_xml:
        sys.stdout.write(prefs_xml(url, user, backend, orbit_url, orbit_user))
        return 0

    state = build(url)
    text = json.dumps(state, ensure_ascii=False, indent=2) + "\n"

    if args.out is None:
        target = Path.cwd() / name
    else:
        target = Path(args.out).expanduser()
        if target.is_dir() or str(args.out).endswith("/"):
            target = target / name

    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(text, encoding="utf-8")

    print(f"wrote {target}")
    print(f"cache key: {key}")
    print(f"cache file name: {name}")
    print(f"{len(state['installed'])} on device, {len(state['catalog'])} in catalogue, "
          f"{len(state['missing'])} missing, {len(state['progress'])} with progress, "
          f"{len(state['audiobooks'])} audiobooks")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
