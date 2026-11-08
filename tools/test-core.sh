#!/usr/bin/env bash
#
# Compile and run the pure read-along checks.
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
    "$CORE/Protocol.java"
    "$CORE/UdpAuth.java"
    "$CORE/Reanchor.java"
    "$CORE/Resume.java"
    "$CORE/ResumeLocator.java"
    "$CORE/PassageLocator.java"
    "tools/core-check/ReanchorCheck.java"
    "tools/core-check/ResumeCheck.java"
    "tools/core-check/ResumeLocatorCheck.java"
    "tools/core-check/PassageCheck.java"
    "tools/core-check/UdpAuthCheck.java"
)

if command -v javac >/dev/null 2>&1; then
    OUT="$(mktemp -d)"
    trap 'rm -rf "$OUT"' EXIT
    javac -d "$OUT" "${SOURCES[@]}"
    java -cp "$OUT" dev.pageturner.core.ReanchorCheck
    java -cp "$OUT" dev.pageturner.core.ResumeCheck
    java -cp "$OUT" dev.pageturner.core.ResumeLocatorCheck
    java -cp "$OUT" dev.pageturner.core.PassageCheck
    java -cp "$OUT" dev.pageturner.core.UdpAuthCheck
    exit 0
fi

REMOTE="$(ssh "$LAB" 'mktemp -d /tmp/pageturner-core-check.XXXXXX')"
echo "==> no local javac; compiling on $LAB in $REMOTE"
tar -C "$PROJECT_DIR" -cf - "${SOURCES[@]}" \
    | ssh "$LAB" "tar -xf - -C '$REMOTE'"
ssh "$LAB" "docker run --rm -v '$REMOTE':/src -w /src '$IMAGE' bash -lc '
    rm -rf /tmp/core-check-out && mkdir -p /tmp/core-check-out &&
    javac -d /tmp/core-check-out $CORE/PageMatcher.java $CORE/Protocol.java $CORE/UdpAuth.java $CORE/Reanchor.java $CORE/Resume.java $CORE/ResumeLocator.java $CORE/PassageLocator.java tools/core-check/ReanchorCheck.java tools/core-check/ResumeCheck.java tools/core-check/ResumeLocatorCheck.java tools/core-check/PassageCheck.java tools/core-check/UdpAuthCheck.java &&
    java -cp /tmp/core-check-out dev.pageturner.core.ReanchorCheck &&
    java -cp /tmp/core-check-out dev.pageturner.core.ResumeCheck &&
    java -cp /tmp/core-check-out dev.pageturner.core.ResumeLocatorCheck &&
    java -cp /tmp/core-check-out dev.pageturner.core.PassageCheck &&
    java -cp /tmp/core-check-out dev.pageturner.core.UdpAuthCheck'"
