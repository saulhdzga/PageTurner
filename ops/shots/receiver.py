#!/usr/bin/env python3
"""Screenshot receiver and index for the Kindle -> lab -> phone path.

The Kindle plugin has no Cloudflare Access credentials: the token pair lives in
the app, not on the device, and putting a service token on the Kindle would
give every reader of the filesystem a way into the whole /ingest tree. So this
is a separate route (/shots*) with its own shared token that the device stores
in G_reader_settings under "pageturn_share_token".

Consequences, stated plainly:

  * POST requires X-PageTurn-Token; a wrong or missing token is a 401.
  * GET is public, because the phone reads the index without CF headers and has
    no token of its own. Anyone who reaches the host can list and download the
    screenshots. That is the deliberate tradeoff: the path is only exposed
    through the tunnel, and the token still keeps strangers from writing.
  * There is no directory listing and no path traversal: names are sanitised,
    every read is confined to SHOT_DIR, and only *.png is served.

Environment:
  SHOT_DIR       destination directory (default /shots)
  SHOT_TOKEN     shared write token (required; unset means all writes fail)
  SHOTS_MAX_MB   maximum accepted body size (default 20)

Endpoints (also accepted with the /shots prefix, so the service can sit behind
an unstripped reverse_proxy):

  POST /            header X-PageTurn-Token, Content-Type image/png,
                    X-Filename: <name>.png, raw PNG body
  GET  /index.json  {"schema":1,"shots":[{"name","bytes","at"}]}, newest first
  GET  /<name>.png  the file
  GET  /health      {"ok":true}
"""

from __future__ import annotations

import hmac
import json
import os
import re
import sys
import tempfile
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote

SHOT_DIR = os.environ.get("SHOT_DIR", "/shots")
TOKEN = os.environ.get("SHOT_TOKEN", "")
MAX_BYTES = int(os.environ.get("SHOTS_MAX_MB", "20")) * 1024 * 1024

PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
# Same shape the Android client accepts, so a name that survives one side
# survives the other. Everything outside this set becomes an underscore.
UNSAFE = re.compile(r"[^A-Za-z0-9._ ()\-]")
SAFE_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._ ()\-]{0,179}\.png")


def clean_name(raw: str | None) -> str | None:
    """Returns a safe *.png basename, or None when the name cannot be trusted."""
    if not raw:
        return None
    # Reject separators before sanitising: "../../etc/x.png" must not become a
    # harmless-looking name by accident, it must never be considered at all.
    if "/" in raw or "\\" in raw:
        return None
    name = UNSAFE.sub("_", raw.strip())
    if not SAFE_NAME.fullmatch(name):
        return None
    return name


def safe_path(name: str) -> str | None:
    """Resolves a request path segment inside SHOT_DIR, or None."""
    cleaned = clean_name(name)
    if not cleaned:
        return None
    root = os.path.realpath(SHOT_DIR)
    path = os.path.realpath(os.path.join(root, cleaned))
    # Belt and braces: clean_name already excludes separators, but a symlink
    # inside SHOT_DIR must not escape it either.
    if os.path.dirname(path) != root:
        return None
    return path


def list_shots() -> list[dict]:
    """Every *.png in SHOT_DIR, newest first by mtime."""
    try:
        entries = os.listdir(SHOT_DIR)
    except OSError:
        return []
    shots = []
    for entry in entries:
        if not entry.lower().endswith(".png"):
            continue
        path = safe_path(entry)
        if not path or not os.path.isfile(path):
            continue
        try:
            info = os.stat(path)
        except OSError:
            continue
        shots.append({
            "name": entry,
            "bytes": info.st_size,
            "at": time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime(info.st_mtime)),
            # Not part of the wire format; used for ordering and dropped below.
            "_mtime": info.st_mtime,
        })
    shots.sort(key=lambda shot: shot["_mtime"], reverse=True)
    for shot in shots:
        del shot["_mtime"]
    return shots


class Handler(BaseHTTPRequestHandler):
    server_version = "pageturn-shots"
    sys_version = ""

    # ------------------------------------------------------------- helpers

    def _json(self, code: int, payload: dict) -> None:
        body = json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _route(self) -> str:
        """Request path with an optional leading /shots removed."""
        path = self.path.split("?", 1)[0]
        if path == "/shots":
            return "/"
        if path.startswith("/shots/"):
            return path[len("/shots"):]
        return path

    def _authorised(self) -> bool:
        if not TOKEN:
            return False
        supplied = self.headers.get("X-PageTurn-Token", "")
        return hmac.compare_digest(supplied.encode(), TOKEN.encode())

    def _read_body(self, length: int) -> bytes:
        chunks = []
        remaining = length
        while remaining > 0:
            chunk = self.rfile.read(min(65536, remaining))
            if not chunk:
                break
            chunks.append(chunk)
            remaining -= len(chunk)
        return b"".join(chunks)

    # ----------------------------------------------------------------- GET

    def do_GET(self) -> None:
        route = self._route()
        if route == "/health":
            return self._json(200, {"ok": True})
        if route in ("/index.json", "/index"):
            return self._json(200, {"schema": 1, "shots": list_shots()})

        name = unquote(route.lstrip("/"))
        path = safe_path(name)
        if not path or not os.path.isfile(path):
            return self._json(404, {"error": "not found"})
        try:
            size = os.path.getsize(path)
            self.send_response(200)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(size))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            with open(path, "rb") as handle:
                while True:
                    chunk = handle.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except OSError as exc:  # noqa: BLE001 - report, never crash the worker
            self._json(500, {"error": str(exc)[:120]})

    # ---------------------------------------------------------------- POST

    def do_POST(self) -> None:
        if self._route() not in ("/", ""):
            return self._json(404, {"error": "not found"})
        if not self._authorised():
            return self._json(401, {"error": "bad or missing X-PageTurn-Token"})

        content_type = (self.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
        if content_type != "image/png":
            return self._json(415, {"error": "Content-Type must be image/png"})

        length = self.headers.get("Content-Length")
        if not length or not length.isdigit():
            return self._json(411, {"error": "content-length required"})
        length = int(length)
        if length <= 0 or length > MAX_BYTES:
            return self._json(413, {"error": "bad size"})

        name = clean_name(self.headers.get("X-Filename"))
        if not name:
            return self._json(400, {"error": "bad or missing X-Filename (.png required)"})

        body = self._read_body(length)
        if len(body) != length:
            return self._json(400, {"error": "short body"})
        if not body.startswith(PNG_MAGIC):
            return self._json(415, {"error": "body is not a PNG"})

        try:
            os.makedirs(SHOT_DIR, exist_ok=True)
            # Temp file in the destination directory so the rename is atomic
            # and a client reading the index never sees a partial upload.
            fd, tmp = tempfile.mkstemp(dir=SHOT_DIR, prefix=".upload-", suffix=".part")
            try:
                with os.fdopen(fd, "wb") as out:
                    out.write(body)
                os.replace(tmp, os.path.join(SHOT_DIR, name))
            except Exception:
                try:
                    os.unlink(tmp)
                except OSError:
                    pass
                raise
        except OSError as exc:  # noqa: BLE001 - report, never crash
            return self._json(500, {"error": str(exc)[:120]})

        return self._json(201, {"ok": True, "name": name, "bytes": len(body)})

    def log_message(self, fmt: str, *args) -> None:
        sys.stderr.write("%s - %s\n" % (self.address_string(), fmt % args))


if __name__ == "__main__":
    if not TOKEN:
        sys.stderr.write("warning: SHOT_TOKEN is unset; every upload will be rejected\n")
    port = int(os.environ.get("PORT", "8082"))
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
