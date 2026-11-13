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
import socket
import subprocess
import sys
import time
import unicodedata
from pathlib import Path

SCHEMA = 1
ARTEFACTS = ("audio.m4b", "alignment.json")
MANIFEST = "manifest.json"
RENDERS = "renders"
KINDLE_PORT = 9099
KINDLE_FOLDER = "/mnt/us/documents/Calibre"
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


def slug_for(name: str) -> str:
    """The slug the app derives from a filename, byte for byte.

    This is a port of ``PageMatcher.slugFor`` in core/, which is the authority:
    the phone computes the directory name from the path the Kindle plugin
    reports for the open book. If this copy drifts, the phone asks for a
    directory that does not exist and the book fails to play with no error.
    Change both together.

    Basename, strip one trailing ``.epub`` (case-insensitive), lowercase, fold
    every run outside ``[a-z0-9]`` to a single ``-``, trim the ends.
    """
    if not name:
        return ""
    basename = re.split(r"[/\\]", str(name))[-1]
    if basename.lower().endswith(".epub"):
        basename = basename[: -len(".epub")]
    return re.sub(r"[^a-z0-9]+", "-", basename.lower()).strip("-")


def _fold_tokens(text: str) -> list[str]:
    """Lowercase alphanumeric tokens, with accents folded for comparison.

    The slug rule deliberately keeps ``á`` out of the slug, but a title in
    alignment.json may or may not carry the accent the filename has. Folding
    both sides to ASCII before matching lets ``Suarez`` find ``Suárez``.
    """
    if not isinstance(text, str):
        return []
    decomposed = unicodedata.normalize("NFKD", text)
    folded = "".join(char for char in decomposed if not unicodedata.combining(char))
    return [token for token in re.split(r"[^a-z0-9]+", folded.lower()) if token]


def title_matches_filename(title: str, filename: str) -> bool:
    """True when the title is a contiguous run of tokens in the filename.

    Token containment, not string containment: ``Dune`` must not match
    ``Dunedin``, and punctuation or the author suffix must not hide a match.
    A filename can hold more than the title (``Daniel Suárez - Daemon.epub``
    for the book ``Daemon``), so equality is too strict.
    """
    wanted = _fold_tokens(title)
    if not wanted:
        return False
    basename = re.split(r"[/\\]", str(filename))[-1]
    available = _fold_tokens(basename)
    width = len(wanted)
    return any(
        available[start:start + width] == wanted
        for start in range(len(available) - width + 1)
    )


def list_kindle_documents(host: str, port: int = KINDLE_PORT,
                          timeout: float = 5.0) -> list[str]:
    """Ask the Kindle plugin for installed documents and return their paths.

    The plugin answers ``ls <folder>`` with a JSON array of
    ``{"name": <basename>, "file": <path>}``. The reply can be a large
    fragmented datagram on a full library, so a timeout is reported as a
    failure rather than treated as an empty device.
    """
    command = f"ls {KINDLE_FOLDER}"
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.settimeout(timeout)
        try:
            sock.sendto(command.encode("utf-8"), (host, port))
            payload, _ = sock.recvfrom(65535)
        except OSError as error:
            _fail(f"cannot query the Kindle at {host}:{port}: {error}")
    text = payload.decode("utf-8", "replace").strip()
    if text.startswith("error:"):
        _fail(f"the Kindle at {host}:{port} refused {command!r}: {text}")
    try:
        entries = json.loads(text)
    except json.JSONDecodeError:
        _fail(f"the Kindle at {host}:{port} did not return JSON for {command!r}")
    if not isinstance(entries, list):
        _fail(f"the Kindle at {host}:{port} did not return a list for {command!r}")
    documents = []
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        path = entry.get("file") or entry.get("name")
        if isinstance(path, str) and path:
            documents.append(path)
    return documents


def resolve_device_name(alignment: dict, host: str,
                        port: int = KINDLE_PORT) -> str:
    """Pick the one device file whose name contains the alignment's title.

    Zero or several matches are fatal and list the candidates: publishing under
    a guessed slug is exactly the silent mismatch this exists to prevent.
    """
    title = ((alignment.get("book") or {}).get("title") or "").strip()
    if not title:
        _fail("alignment.json has no book.title; pass --device-name instead of --kindle")
    documents = list_kindle_documents(host, port)
    matches = [path for path in documents if title_matches_filename(title, path)]
    names = [re.split(r"[/\\]", path)[-1] for path in documents]
    if len(matches) == 1:
        return matches[0]
    candidates = ", ".join(names) if names else "(none)"
    if not matches:
        _fail(f"no file on the Kindle matches title {title!r}; "
              f"candidates: {candidates}")
    matched = ", ".join(re.split(r"[/\\]", path)[-1] for path in matches)
    _fail(f"several files on the Kindle match title {title!r}: {matched}; "
          f"pass --device-name with the intended one")


def resolve_slug(args: argparse.Namespace, alignment: dict | None) -> tuple[str, dict]:
    """Reconcile every slug source and return one slug plus its provenance.

    Explicit ``--slug`` is still allowed, but it must agree with anything
    derived from the device. Two disagreeing names are a failure, never a
    preference: preferring one silently is how a published book becomes
    unplayable while looking fine in the index.
    """
    derivations = []
    source = {}
    if args.device_name is not None:
        source["device_name"] = args.device_name
        derivations.append(("--device-name", args.device_name,
                            slug_for(args.device_name)))
    if args.kindle:
        if alignment is None:
            _fail("--kindle needs --out with alignment.json to read the book title")
        device_file = resolve_device_name(alignment, args.kindle, args.kindle_port)
        print(f"kindle: {args.kindle} -> {device_file}")
        source["kindle"] = args.kindle
        source["kindle_file"] = re.split(r"[/\\]", device_file)[-1]
        derivations.append(("--kindle", device_file, slug_for(device_file)))

    for label, name, derived in derivations:
        if not derived:
            _fail(f"{label} {name!r} produces an empty slug")

    if len({derived for _, _, derived in derivations}) > 1:
        detail = "; ".join(
            f"{label} {name!r} -> {derived!r}"
            for label, name, derived in derivations
        )
        _fail(f"device names disagree: {detail}; refusing to publish")

    derived_slug = derivations[0][2] if derivations else None
    if args.slug and derived_slug is not None and args.slug != derived_slug:
        label, name, _ = derivations[0]
        _fail(f"--slug {args.slug!r} disagrees with {label} {name!r}, "
              f"which derives {derived_slug!r}; refusing to publish")

    slug = args.slug if args.slug is not None else derived_slug
    if not slug:
        _fail("one of --slug, --device-name or --kindle is required")
    print(f"slug: {slug}")
    return slug, source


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
                   alignment_path: Path, alignment: dict,
                   extra_source: dict | None = None) -> dict:
    """The verification record for one render.

    Kept as a pure function of its inputs so a test can prove the same files
    always produce the same manifest, and so the caller can hash once.
    ``extra_source`` records how the slug was derived (a device filename or a
    Kindle lookup), so a published identity can be audited after the fact.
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
    source = {}
    source_sha = (alignment.get("book") or {}).get("source_sha256")
    if source_sha:
        source["epub_sha256"] = source_sha
    if extra_source:
        source.update({key: value for key, value in extra_source.items() if value})
    if source:
        manifest["source"] = source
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
    parser.add_argument("--out", help="generator output directory")
    parser.add_argument("--dest", help="served directory (audiobooks root)")
    parser.add_argument(
        "--slug",
        default=None,
        help="explicit directory name; must agree with any derived slug",
    )
    parser.add_argument(
        "--device-name",
        default=None,
        metavar="NAME",
        help="EPUB filename or path as it sits on the Kindle; derives the slug",
    )
    parser.add_argument(
        "--kindle",
        default=None,
        metavar="IP",
        help="ask this Kindle for its filenames and derive the slug from the title",
    )
    parser.add_argument(
        "--kindle-port",
        type=int,
        default=KINDLE_PORT,
        help=f"UDP port for --kindle (default {KINDLE_PORT})",
    )
    parser.add_argument(
        "--print-slug",
        default=None,
        metavar="NAME",
        help="print the slug derived from this filename and exit",
    )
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

    if args.print_slug is not None:
        slug = slug_for(args.print_slug)
        if not slug:
            _fail(f"--print-slug {args.print_slug!r} produces an empty slug")
        print(slug)
        return 0

    if not args.dest:
        _fail("--dest is required")
    dest = Path(args.dest)
    source = Path(args.out) if args.out else None

    # The alignment is needed to publish and to resolve --kindle's title. Read
    # it before resolving so a missing title fails before any lookup; removal
    # does not need it unless a slug is being derived.
    alignment_path = source / "alignment.json" if source else None
    alignment = None
    if alignment_path is not None and alignment_path.is_file():
        alignment = json.loads(alignment_path.read_text(encoding="utf-8"))

    slug, provenance = resolve_slug(args, alignment)

    target = dest / slug
    index_path = dest / "index.json"
    index = _read_index(index_path)
    previous = next(
        (book for book in index["books"] if book.get("slug") == slug), None
    )
    books = [book for book in index["books"] if book.get("slug") != slug]

    if args.remove:
        if target.is_dir():
            shutil.rmtree(target)
        index["books"] = books
        _write_json(index_path, index)
        print(f"removed {slug}")
        return 0

    if source is None:
        _fail("--out is required")
    if alignment is None:
        _fail(f"{alignment_path} not found; run the generator first")
    for name in ARTEFACTS:
        if not (source / name).is_file():
            _fail(f"{source / name} missing")

    engine = (alignment.get("voice") or {}).get("engine", "") or "unknown"
    render = args.render or f"{time.strftime('%Y%m%dT%H%M%SZ', time.gmtime())}-{engine}"
    if not SAFE_RENDER.fullmatch(render):
        _fail(f"bad render id {render!r}: use letters, digits, dot, dash or underscore")

    published = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    manifest = build_manifest(
        slug, render, published, source / "audio.m4b", alignment_path, alignment,
        extra_source=provenance,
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
            "slug": slug,
            "title": alignment.get("book", {}).get("title", slug),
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

    print(f"published {slug} render {render}: {manifest['units']} units, "
          f"{manifest['audio']['bytes'] / 1e6:.1f} MB, "
          f"sha256 {manifest['audio']['sha256'][:12]}...")

    if args.calibre_id is not None:
        add_to_calibre(args.calibre_id, target / "audio.m4b",
                       args.calibre_container, args.calibre_library)
    return 0


if __name__ == "__main__":
    sys.exit(main())
