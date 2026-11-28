#!/usr/bin/env bash
set -u

PUBLISHER="$HOME/.local/avahi-utils/usr/bin/avahi-publish-address"
ADDRESS="192.168.1.147"

while true; do
    "$PUBLISHER" -R -a orbit.local "$ADDRESS" &
    orbit_pid=$!
    "$PUBLISHER" -R -a calibre.local "$ADDRESS" &
    calibre_pid=$!

    wait -n "$orbit_pid" "$calibre_pid" || true
    kill "$orbit_pid" "$calibre_pid" 2>/dev/null || true
    wait "$orbit_pid" "$calibre_pid" 2>/dev/null || true
    sleep 5
done
