#!/usr/bin/env bash
# Kindle storage access over MTP, through a throwaway container.
#
# Why a container: the Kindle's /dev/bus/usb node is root:root with a uaccess
# ACL granted only to gdm (the active seat session), so gio/jmtpfs on the host
# cannot see the device as saul, and sudo needs a password. Running jmtpfs
# inside a privileged container with /dev mounted sidesteps both problems with
# no host package install.
#
# Why rm before write: jmtpfs cannot overwrite an existing file in place. A
# plain cp over it fails or leaves a truncated file. Every write path here
# removes the target first, then copies, then verifies.
#
# Usage:
#   kindle-mtp.sh image                    build the helper image (once)
#   kindle-mtp.sh ls [path]                list a device path
#   kindle-mtp.sh cat <path>               print a device file
#   kindle-mtp.sh get <path> <local>       copy a device file out
#   kindle-mtp.sh put <local> <path>       replace one device file
#   kindle-mtp.sh put-dir <local> <path>   replace a device directory tree
#   kindle-mtp.sh exec "<shell>"           run inside the mount
#
# Device paths are relative to $KINDLE_DEV_ROOT (default "Internal Storage").
# The Kindle must be awake and in MTP mode; a sleeping Kindle exposes nothing.

set -euo pipefail

IMAGE="${KINDLE_MTP_IMAGE:-kindle-mtp:local}"
DEV_ROOT="${KINDLE_DEV_ROOT:-Internal Storage}"

die() { echo "error: $*" >&2; exit 1; }

ensure_image() {
  if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
    echo "building $IMAGE (first run only)" >&2
    docker build -q -t "$IMAGE" - >/dev/null <<'DOCKERFILE'
FROM ubuntu:24.04
RUN apt-get update -qq \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq jmtpfs fuse3 \
 && rm -rf /var/lib/apt/lists/*
DOCKERFILE
  fi
}

# Runs a shell body inside the container with the device mounted.
with_device() {
  local body="$1"; shift
  ensure_image
  docker run --rm --privileged -v /dev:/dev -v "$STAGE:/staging" \
    -e DEV_ROOT="$DEV_ROOT" \
    "$IMAGE" bash -c '
      set -e
      mkdir -p /mnt/k
      if ! jmtpfs /mnt/k 2>/tmp/jmtpfs.err; then
        echo "jmtpfs failed — is the Kindle awake and in MTP mode?" >&2
        cat /tmp/jmtpfs.err >&2 || true
        exit 1
      fi
      trap "fusermount -u /mnt/k >/dev/null 2>&1 || true" EXIT
      cd "/mnt/k/$DEV_ROOT"
      '"$body"
}

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

cmd="${1:-}"; shift || true

case "$cmd" in
  image)
    ensure_image
    echo "ready: $IMAGE"
    ;;

  ls)
    with_device "ls -la $(printf "%q" "${1:-.}")"
    ;;

  cat)
    [ $# -ge 1 ] || die "cat needs a path"
    with_device "cat $(printf "%q" "$1")"
    ;;

  get)
    [ $# -eq 2 ] || die "get needs <path> <local>"
    with_device "cp $(printf "%q" "$1") /staging/out"
    cp "$STAGE/out" "$2"
    echo "copied to $2"
    ;;

  put)
    [ $# -eq 2 ] || die "put needs <local> <path>"
    [ -f "$1" ] || die "not a file: $1"
    cp "$1" "$STAGE/payload"
    with_device "rm -rf $(printf "%q" "$2"); cp /staging/payload $(printf "%q" "$2"); md5sum $(printf "%q" "$2")"
    ;;

  put-dir)
    [ $# -eq 2 ] || die "put-dir needs <local> <path>"
    [ -d "$1" ] || die "not a directory: $1"
    cp -r "$1" "$STAGE/payload"
    with_device "rm -rf $(printf "%q" "$2"); cp -r /staging/payload $(printf "%q" "$2"); find $(printf "%q" "$2") -type f | wc -l"
    ;;

  exec)
    [ $# -ge 1 ] || die "exec needs a shell body"
    with_device "$1"
    ;;

  *)
    sed -n '2,28p' "$0" | sed 's/^# \{0,1\}//'
    exit 1
    ;;
esac
