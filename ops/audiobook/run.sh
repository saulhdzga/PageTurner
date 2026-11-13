#!/usr/bin/env bash
#
# Build and run the audiobook generator on the lab.
#
# Why the lab: this machine has no pip3 and no ffmpeg, and the image needs
# both (piper-tts pulls onnxruntime, ffmpeg writes the M4B). The build context
# is shipped with tar over ssh, the same way tools/build.sh does it.
#
# Usage:
#   ./run.sh --epub /path/on/lab/book.epub --out /path/on/lab/out [extra args]
#   ./run.sh test      build, then run pytest inside the image
#   ./run.sh build     build only

set -euo pipefail

LAB="${LAB:-lab}"
IMAGE="${IMAGE:-pageturner-audiobook}"
REMOTE_DIR="${REMOTE_DIR:-/tmp/audiobook-build}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

die() { echo "error: $*" >&2; exit 1; }

MODE="run"
if [ $# -gt 0 ]; then
    case "$1" in
        build|test) MODE="$1"; shift ;;
    esac
fi
ARGS=("$@")

# Join an argv array into a single safely-quoted command string for ssh.
quote_cmd() { printf '%q ' "$@"; }

echo "==> syncing $HERE -> $LAB:$REMOTE_DIR"
ssh "$LAB" "rm -rf '$REMOTE_DIR' && mkdir -p '$REMOTE_DIR'"
tar -C "$HERE" -czf - \
    --exclude=./__pycache__ \
    --exclude=./.pytest_cache \
    . | ssh "$LAB" "tar -xzf - -C '$REMOTE_DIR'"

# The publish tests talk to the repository's fake Kindle. It lives outside this
# build context (ops/app-dev), so stage it into the image only for tests; the
# generator image itself does not need a test helper.
if [ "$MODE" = "test" ]; then
    tar -C "$HERE/../app-dev" -czf - mock_kindle.py \
        | ssh "$LAB" "mkdir -p '$REMOTE_DIR/app-dev' && tar -xzf - -C '$REMOTE_DIR/app-dev'"
fi

echo "==> building $IMAGE"
ssh "$LAB" "docker build -t '$IMAGE' '$REMOTE_DIR'"

case "$MODE" in
    build)
        echo "==> image $IMAGE built on $LAB"
        exit 0
        ;;
    test)
        echo "==> pytest in $IMAGE"
        # `python -m pytest` (not the pytest script) puts the working directory
        # on sys.path, which is how the tests import the modules next to them.
        ssh "$LAB" "$(quote_cmd docker run --rm -w /app --entrypoint python "$IMAGE" -m pytest -q tests)"
        exit 0
        ;;
esac

EPUB=""
OUT=""
while [ $# -gt 0 ]; do
    case "$1" in
        --epub) EPUB="${2:-}"; shift 2 ;;
        --out)  OUT="${2:-}"; shift 2 ;;
        *) shift ;;
    esac
done
[ -n "$EPUB" ] || die "--epub is required (path on the lab, not here)"
[ -n "$OUT" ]  || die "--out is required (path on the lab, not here)"

# No default --voice here: generate.py derives it from the EPUB's dc:language,
# and a hardcoded fallback would silently override that for every book.

# The paths are interpreted on the lab, so they must be absolute there. Both
# are mounted at their own path, which lets the arguments pass through verbatim.
ssh "$LAB" "test -f '$EPUB'" || die "no such EPUB on $LAB: $EPUB"
ssh "$LAB" "mkdir -p '$OUT'"

# --merge reads slice directories, so each has to be mounted too. Without this
# the container sees only --out and every merge fails with "slice directory not
# found", which is exactly what it looks like from the outside.
MERGE_DIRS=()
previous=""
for argument in "${ARGS[@]}"; do
    if [ "$previous" = "--merge" ]; then
        IFS=',' read -r -a MERGE_DIRS <<< "$argument"
    fi
    previous="$argument"
done
SLICE_MOUNTS=()
for directory in "${MERGE_DIRS[@]}"; do
    [ -n "$directory" ] || continue
    ssh "$LAB" "test -d '$directory'" || die "no such slice directory on $LAB: $directory"
    SLICE_MOUNTS+=(-v "$directory:$directory:ro")
done

RUN=(docker run --rm -v "$EPUB:$EPUB:ro" -v "$OUT:$OUT" "${SLICE_MOUNTS[@]}" "$IMAGE" "${ARGS[@]}")
echo "==> generating audiobook"
ssh "$LAB" "$(quote_cmd "${RUN[@]}")"

echo
echo "Output on $LAB:$OUT"
echo "  audio.m4b       chaptered AAC"
echo "  alignment.json  per-sentence timings"
# The container runs as root, so the output belongs to root on the lab.
echo "Remove with: ssh $LAB \"docker run --rm -v /tmp:/x alpine rm -rf /x${OUT#/tmp}\""
