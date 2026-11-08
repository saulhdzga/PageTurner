#!/usr/bin/env bash
#
# Compile and run the pure re-anchoring checks.
#
# The project has no JUnit, so this is a plain javac harness: it needs only the
# JDK, no Gradle, no Android SDK and no device. A local javac is used when one
# exists; otherwise the lab's build image (which has the JDK) compiles it, the
# same way tools/build.sh moves the Android build off this ARM64 machine.

set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LAB="${LAB:-lab}"
IMAGE="${IMAGE:-pageturner-build}"

CORE="core/src/main/java/dev/pageturner/core"
SOURCES=(
    "$CORE/PageMatcher.java"
    "$CORE/Reanchor.java"
    "tools/core-check/ReanchorCheck.java"
)

if command -v javac >/dev/null 2>&1; then
    OUT="$(mktemp -d)"
    trap 'rm -rf "$OUT"' EXIT
    javac -d "$OUT" "${SOURCES[@]}"
    java -cp "$OUT" dev.pageturner.core.ReanchorCheck
    exit 0
fi

REMOTE="$(ssh "$LAB" 'mktemp -d /tmp/pageturner-core-check.XXXXXX')"
echo "==> no local javac; compiling on $LAB in $REMOTE"
tar -C "$PROJECT_DIR" -cf - "${SOURCES[@]}" \
    | ssh "$LAB" "tar -xf - -C '$REMOTE'"
ssh "$LAB" "docker run --rm -v '$REMOTE':/src -w /src '$IMAGE' bash -lc '
    rm -rf /tmp/reanchor-out && mkdir -p /tmp/reanchor-out &&
    javac -d /tmp/reanchor-out $CORE/PageMatcher.java $CORE/Reanchor.java tools/core-check/ReanchorCheck.java &&
    java -cp /tmp/reanchor-out dev.pageturner.core.ReanchorCheck'"
