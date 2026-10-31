#!/usr/bin/env bash
#
# Build the APK on the lab.
#
# Why not locally: this machine is Snapdragon/ARM64, and Google ships Android
# build-tools only as x86_64 binaries. The lab is x86_64 with Docker.
#
# Usage: tools/build.sh [assembleDebug|assembleRelease|clean]

set -euo pipefail

LAB="${LAB:-lab}"
IMAGE="${IMAGE:-pageturner-build}"
REMOTE_DIR="${REMOTE_DIR:-/tmp/PageTurner-build}"
TASK="${1:-assembleDebug}"

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

echo "==> syncing $PROJECT_DIR -> $LAB:$REMOTE_DIR"
# Build artefacts on the lab are root-owned (the build container runs as root),
# so the cleanup has to happen inside a container too.
ssh "$LAB" "docker run --rm -v /tmp:/x alpine sh -c 'rm -rf /x/PageTurner-build' >/dev/null 2>&1; mkdir -p '$REMOTE_DIR'"
tar -C "$PROJECT_DIR" -czf - \
    --exclude=./build \
    --exclude=./.gradle \
    --exclude=./.git \
    --exclude='*/build' \
    . | ssh "$LAB" "tar -xzf - -C '$REMOTE_DIR'"

echo "==> building ($TASK) in $IMAGE"
ssh "$LAB" "docker run --rm -v '$REMOTE_DIR':/project -w /project '$IMAGE' \
    bash -lc 'gradle --no-daemon $TASK'"

echo "==> fetching APK"
mkdir -p "$PROJECT_DIR/build"
scp "$LAB:$REMOTE_DIR/app/build/outputs/apk/debug/app-debug.apk" \
    "$PROJECT_DIR/build/PageTurner-debug.apk"

echo
echo "APK: $PROJECT_DIR/build/PageTurner-debug.apk"
echo "Install: adb install -r build/PageTurner-debug.apk"
