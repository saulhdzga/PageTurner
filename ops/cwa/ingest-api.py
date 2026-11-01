#!/usr/bin/env python3
"""Write-only book drop for Calibre-Web-Automated, with name/metadata cleanup.

Accepts POST /ingest with the file as the raw body and its name in X-Filename,
cleans the "no oficial" marker out of both the file name and the EPUB title,
then writes it into CWA's ingest folder, which imports it automatically.

Authentication happens at the Cloudflare edge (Access service token); the checks
here are about never writing something unexpected into the library.

Environment:
  INGEST_DIR     destination directory (default /ingest)
  INGEST_MAX_MB  maximum accepted body size (default 120)
"""

import io
import json
import os
import sqlite3
import re
import sys
import tempfile
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

INGEST_DIR = os.environ.get("INGEST_DIR", "/ingest")
# Calibre's database, mounted read-only. Used for /ingest/meta only.
LIBRARY_DB = os.environ.get("LIBRARY_DB", "/library/metadata.db")
# KOSync progress lives in CWA's own database, not Calibre's library DB.
KOSYNC_DB = os.environ.get("KOSYNC_DB", "/config/app.db")
MAX_BYTES = int(os.environ.get("INGEST_MAX_MB", "120")) * 1024 * 1024
ALLOWED = {".epub", ".pdf", ".mobi", ".azw3", ".azw", ".kepub", ".fb2", ".cbz", ".cbr"}
SAFE_NAME = re.compile(r"[^A-Za-z0-9._ ()\-\[\]]")

# "no oficial" in the usual shapes, with optional brackets/separators.
NO_OFICIAL = re.compile(
    r"\s*[\(\[\{]\s*no\s+oficial\s*[\)\]\}]\s*"      # (no oficial)
    r"|\s*[-–—_]\s*no\s+oficial\b\s*"                  # - no oficial
    r"|\s*\bno\s+oficial\b\s*",                        # bare words
    re.IGNORECASE,
)
SEPARATORS = re.compile(r"\s*[-–—_]\s*$|^\s*[-–—_]\s*")


def clean_text(value):
    """Removes the marker and tidies leftover separators/whitespace."""
    if not value:
        return value
    cleaned = NO_OFICIAL.sub(" ", value)
    cleaned = re.sub(r"\s{2,}", " ", cleaned)
    cleaned = re.sub(r"\s+([.,:;])", r"\1", cleaned)
    cleaned = SEPARATORS.sub("", cleaned).strip(" ._-–—")
    return cleaned or value


def clean_filename(raw):
    if not raw:
        return None
    name = os.path.basename(raw.replace("\\", "/"))
    stem, ext = os.path.splitext(name)
    if ext.lower() not in ALLOWED:
        return None
    # Underscores are the usual separator in downloaded names, so they must
    # become spaces BEFORE the marker regex runs: "no_oficial" never matches a
    # pattern written for "no oficial".
    stem = clean_text(stem.replace("_", " "))
    stem = re.sub(r"\s{2,}", " ", stem).strip(" .")
    if not stem:
        return None
    name = SAFE_NAME.sub("_", (stem + ext))
    if len(name) > 180:
        stem = stem[:170]
        name = SAFE_NAME.sub("_", stem + ext)
    return name


def clean_epub_metadata(data):
    """Strips the marker out of <dc:title> inside the EPUB, if present."""
    try:
        source = zipfile.ZipFile(io.BytesIO(data))
    except Exception:
        return data, False
    opfs = [n for n in source.namelist() if n.lower().endswith(".opf")]
    if not opfs:
        return data, False

    changed = False
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as target:
        for item in source.infolist():
            payload = source.read(item.filename)
            if item.filename in opfs:
                try:
                    text = payload.decode("utf-8")
                except UnicodeDecodeError:
                    text = payload.decode("utf-8", "replace")
                new = re.sub(
                    r"(<dc:title[^>]*>)(.*?)(</dc:title>)",
                    lambda m: m.group(1) + clean_text(m.group(2)) + m.group(3),
                    text,
                    flags=re.IGNORECASE | re.DOTALL,
                )
                if new != text:
                    changed = True
                    payload = new.encode("utf-8")
            target.writestr(item, payload)
    return (out.getvalue(), True) if changed else (data, False)


class Handler(BaseHTTPRequestHandler):
    server_version = "cwa-ingest"
    sys_version = ""

    def _json(self, code, payload):
        body = json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            return self._json(200, {"ok": True})
        # Series metadata for the app: OPDS does not expose series or position,
        # so this is the only way to sort by position in a series.
        if self.path in ("/ingest/meta", "/ingest/meta/"):
            return self._meta()
        self._json(404, {"error": "not found"})

    def _meta(self):
        """Books plus their KOSync position.

        Position is joined two ways because the progress table is not consistent
        about what `document` holds: KOReader pushes the partial-MD5 checksum,
        while other writers have used the Calibre book id. Both are tried.
        """
        try:
            lib = sqlite3.connect("file:%s?mode=ro" % LIBRARY_DB, uri=True)
            books = lib.execute(
                """
                SELECT b.id, b.title, b.series_index, s.name, b.pubdate,
                       (SELECT group_concat(a.name, ' & ')
                          FROM authors a
                          JOIN books_authors_link l ON l.author = a.id
                         WHERE l.book = b.id) AS authors
                  FROM books b
                  LEFT JOIN books_series_link sl ON sl.book = b.id
                  LEFT JOIN series s ON s.id = sl.series
                 ORDER BY b.id
                """
            ).fetchall()
            checksums = {}
            for book_id, checksum in lib.execute(
                    "SELECT book, checksum FROM book_format_checksums "
                    "WHERE checksum IS NOT NULL"):
                checksums.setdefault(book_id, []).append(checksum)
            lib.close()

            progress = {}
            try:
                app = sqlite3.connect("file:%s?mode=ro" % KOSYNC_DB, uri=True)
                for document, percentage, stamp in app.execute(
                        "SELECT document, percentage, timestamp FROM kosync_progress"):
                    if document is None:
                        continue
                    progress[str(document)] = (percentage, stamp)
                app.close()
            except Exception:
                # No KOSync database is not an error: positions are optional.
                pass
        except Exception as exc:  # noqa: BLE001 - report, never crash
            return self._json(500, {"error": str(exc)[:160]})

        payload = []
        for r in books:
            book_id, title, series_index, series, pubdate, authors = r
            raw = None
            stamp = None
            for key in [str(book_id)] + [str(c) for c in checksums.get(book_id, [])]:
                if key in progress:
                    raw, stamp = progress[key]
                    break
            # The column mixes units: KOReader pushes a 0..1 fraction, but at
            # least one writer stored a percentage (6.94). Anything above 1.5 is
            # read as a percentage, everything else as a fraction.
            percent = None
            if isinstance(raw, (int, float)):
                percent = int(round(raw if raw > 1.5 else raw * 100))
                percent = max(0, min(100, percent))
            payload.append({
                "id": book_id, "title": title, "series_index": series_index,
                "series": series or "", "pubdate": (pubdate or "")[:10],
                "authors": authors or "",
                "position": percent,
                "position_raw": raw,
                "position_updated": stamp,
            })
        self._json(200, {"books": payload, "count": len(payload),
                         "position_source": "kosync"})

    def do_POST(self):
        if self.path not in ("/ingest", "/ingest/"):
            return self._json(404, {"error": "not found"})

        length = self.headers.get("Content-Length")
        if not length or not length.isdigit():
            return self._json(411, {"error": "content-length required"})
        length = int(length)
        if length <= 0 or length > MAX_BYTES:
            return self._json(413, {"error": "bad size"})

        original = self.headers.get("X-Filename")
        name = clean_filename(original)
        if not name:
            return self._json(400, {"error": "bad or missing X-Filename"})

        body = b""
        while len(body) < length:
            chunk = self.rfile.read(min(65536, length - len(body)))
            if not chunk:
                break
            body += chunk
        if len(body) != length:
            return self._json(400, {"error": "short body"})

        metadata_cleaned = False
        if name.lower().endswith(".epub"):
            body, metadata_cleaned = clean_epub_metadata(body)

        os.makedirs(INGEST_DIR, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=INGEST_DIR, prefix=".upload-", suffix=".part")
        try:
            with os.fdopen(fd, "wb") as out:
                out.write(body)
            # Atomic publish: CWA must never see a half-written book.
            os.replace(tmp, os.path.join(INGEST_DIR, name))
            os.chmod(os.path.join(INGEST_DIR, name), 0o664)
        except Exception as exc:  # noqa: BLE001 - report, never crash the worker
            try:
                os.unlink(tmp)
            except OSError:
                pass
            return self._json(500, {"error": str(exc)[:120]})

        self._json(200, {
            "ok": True,
            "file": name,
            "renamed": bool(original) and original != name,
            "metadata_cleaned": metadata_cleaned,
            "bytes": len(body),
        })

    def log_message(self, fmt, *args):
        sys.stderr.write("%s - %s\n" % (self.address_string(), fmt % args))


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8081"))
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
