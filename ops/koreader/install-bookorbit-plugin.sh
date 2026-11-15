#!/usr/bin/env bash
# Install the BookOrbit KOReader plugin onto a mounted Kindle.
#
# The plugin is fetched from a pinned commit, not from a branch, so a re-run on
# a later day installs the same bytes. BookOrbit's server can also hand out a
# preconfigured package (Settings > KOReader > Download Plugin) that embeds the
# origin and the KOReader password; this path deliberately does not, because the
# device is configured by us and a package carrying a password is a secret in a
# zip file.
#
# Usage: install-bookorbit-plugin.sh <kindle-root>
#   <kindle-root> is the mounted device root, e.g. /mnt/kindle, and must contain
#   koreader/plugins/. Pass --dry-run to inspect the source without copying.

set -euo pipefail

PIN="c77966cc5294"
REPO="https://github.com/bookorbit/bookorbit.git"
SRC_SUBDIR="koreader-plugin/bookorbit.koplugin"

DRY_RUN=0
if [ "${1:-}" = "--dry-run" ]; then
  DRY_RUN=1
  shift
fi

KINDLE_ROOT="${1:?usage: install-bookorbit-plugin.sh <kindle-root> [--dry-run]}"
PLUGINS_DIR="${KINDLE_ROOT%/}/koreader/plugins"
DEST="${PLUGINS_DIR}/bookorbit.koplugin"

if [ ! -d "$PLUGINS_DIR" ]; then
  echo "error: $PLUGINS_DIR not found — is the device mounted at the expected root?" >&2
  exit 1
fi

if pgrep -x koreader >/dev/null 2>&1 || pgrep -f "kindle" >/dev/null 2>&1; then
  echo "warning: a process matching koreader/kindle is running; exit KOReader on the device first" >&2
fi

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "fetching $REPO at $PIN"
git -C "$WORK" init -q
git -C "$WORK" remote add origin "$REPO"
git -C "$WORK" fetch -q --depth 1 origin "$PIN"
git -C "$WORK" checkout -q FETCH_HEAD

SRC="$WORK/$SRC_SUBDIR"
if [ ! -d "$SRC" ]; then
  echo "error: $SRC_SUBDIR not found at $PIN" >&2
  exit 1
fi

MAIN="$SRC/main.lua"
[ -f "$MAIN" ] || { echo "error: plugin has no main.lua" >&2; exit 1; }

VER="$(grep -oE '"[0-9]+\.[0-9]+\.[0-9]+"' "$SRC/_meta.lua" | head -1 || true)"
echo "plugin version: ${VER:-unknown}   files: $(find "$SRC" -type f | wc -l)"

if [ "$DRY_RUN" = "1" ]; then
  echo "dry run: would copy to $DEST"
  exit 0
fi

if [ -d "$DEST" ]; then
  BACKUP="${DEST}.bak.$(date +%Y%m%d%H%M%S)"
  mv "$DEST" "$BACKUP"
  echo "existing plugin moved to $BACKUP"
fi

# Copy the tree, not an archive: MTP mounts do not preserve symlinks or modes.
cp -r "$SRC" "$DEST"

echo "installed to $DEST"
echo "next: restart KOReader, tap the bookshelf icon, and enter the server URL"
echo "      plus the KOReader sync login created in Settings > KOReader"
