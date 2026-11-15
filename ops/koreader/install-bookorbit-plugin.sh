#!/usr/bin/env bash
# Fetch the BookOrbit KOReader plugin at a pinned commit and install it onto the
# Kindle through kindle-mtp.sh.
#
# The plugin is fetched from a commit, not a branch, so a later run installs the
# same bytes. BookOrbit can also hand out a preconfigured package
# (Settings > KOReader > Download Plugin) that embeds the origin and the
# KOReader password; this path deliberately does not, because that turns a
# password into a file in a zip.
#
# Usage: install-bookorbit-plugin.sh [--dry-run]

set -euo pipefail

PIN="c77966cc529423e993fae8a298aa77048b43bba2"
REPO="https://github.com/bookorbit/bookorbit.git"
SRC_SUBDIR="koreader-plugin/bookorbit.koplugin"
DEST="koreader/plugins/bookorbit.koplugin"

HERE="$(cd "$(dirname "$0")" && pwd)"

DRY_RUN=0
if [ "${1:-}" = "--dry-run" ]; then
  DRY_RUN=1
fi

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "fetching $REPO at $PIN"
git -C "$WORK" init -q
git -C "$WORK" remote add origin "$REPO"
git -C "$WORK" fetch -q --depth 1 origin "$PIN"
git -C "$WORK" checkout -q FETCH_HEAD

SRC="$WORK/$SRC_SUBDIR"
[ -d "$SRC" ] || { echo "error: $SRC_SUBDIR not found at $PIN" >&2; exit 1; }
[ -f "$SRC/main.lua" ] || { echo "error: plugin has no main.lua" >&2; exit 1; }

VER="$(grep -oE '"[0-9]+\.[0-9]+\.[0-9]+"' "$SRC/_meta.lua" | head -1 || true)"
echo "plugin version: ${VER:-unknown}   files: $(find "$SRC" -type f | wc -l)"

if [ "$DRY_RUN" = "1" ]; then
  echo "dry run: would install to $DEST through kindle-mtp.sh"
  exit 0
fi

# put-dir removes the target first: jmtpfs cannot overwrite in place.
bash "$HERE/kindle-mtp.sh" put-dir "$SRC" "$DEST"

echo "installed to $DEST"
echo "next: restart KOReader, tap the bookshelf icon, and enter the server URL"
echo "      http://192.168.1.147:3000 plus the KOReader sync login"
