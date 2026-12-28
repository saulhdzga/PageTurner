#!/usr/bin/env bash
#
# Compile and run the pure read-along checks.
#
# The core module is Kotlin. A local kotlinc/kotlin pair is used when available;
# otherwise the lab's build image compiles the module through Gradle and then
# compiles the unchanged Java harnesses against the resulting classes jar.
# Kotlin's stdlib is supplied from the Gradle distribution for the remote path.

set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_DIR"
LAB="${LAB:-lab}"
IMAGE="${IMAGE:-pageturner-build}"

MAINS=(
    ReanchorCheck
    ResumeCheck
    ResumeLocatorCheck
    PassageCheck
    UdpAuthCheck
    KotlinCoreInteropCheck
    SeriesTitleCheck
)

cleanup_local() {
    if [ -n "${LOCAL_OUT:-}" ] && [ -d "$LOCAL_OUT" ]; then
        rm -rf "$LOCAL_OUT"
    fi
}

cleanup_remote() {
    if [ -n "${REMOTE_WORK:-}" ]; then
        ssh "$LAB" "rm -rf '$REMOTE_WORK'" >/dev/null 2>&1 || true
    fi
}

if command -v kotlinc >/dev/null 2>&1 \
    && command -v kotlin >/dev/null 2>&1 \
    && command -v javac >/dev/null 2>&1; then
    LOCAL_OUT="$(mktemp -d)"
    trap cleanup_local EXIT
    mapfile -t SOURCES < <(find core/src/main/kotlin -type f -name '*.kt' -print)
    kotlinc -jvm-target 17 "${SOURCES[@]}" -d "$LOCAL_OUT"
    javac -cp "$LOCAL_OUT" -d "$LOCAL_OUT" tools/core-check/*.java
    for main in "${MAINS[@]}"; do
        kotlin -classpath "$LOCAL_OUT" "dev.pageturner.core.$main"
    done
    exit 0
fi

REMOTE_WORK="$(ssh "$LAB" 'mktemp -d /tmp/pageturner-core-check.XXXXXX')"
trap cleanup_remote EXIT

echo "==> no local Kotlin toolchain; compiling on $LAB in $REMOTE_WORK"
SYNC_PATHS=(
    settings.gradle.kts
    build.gradle.kts
    gradle.properties
    core/build.gradle.kts
    core/src/main
    tools/core-check
)
tar -C "$PROJECT_DIR" -czf - "${SYNC_PATHS[@]}" \
    | ssh "$LAB" "tar -xzf - -C '$REMOTE_WORK'"

ssh "$LAB" "docker run --rm -v '$REMOTE_WORK':/project -w /project '$IMAGE' bash -lc '
    set -euo pipefail
    gradle --no-daemon :core:bundleLibCompileToJarDebug

    CORE=core/build/intermediates/compile_library_classes_jar/debug/bundleLibCompileToJarDebug/classes.jar
    STDLIB=\$(find /opt/gradle-*/lib -maxdepth 1 -name \"kotlin-stdlib-*.jar\" | head -1)
    OUT=/tmp/core-check-out
    rm -rf \"\$OUT\" && mkdir -p \"\$OUT\"

    javac -cp \"\$CORE\" -d \"\$OUT\" tools/core-check/*.java
    for main in ReanchorCheck ResumeCheck ResumeLocatorCheck PassageCheck UdpAuthCheck KotlinCoreInteropCheck SeriesTitleCheck; do
        java -cp \"\$OUT:\$CORE:\$STDLIB\" dev.pageturner.core.\$main
    done
'"
