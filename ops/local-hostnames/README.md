# Local LAN hostnames

The lab serves two frontend names on the home LAN without using the public
tunnel:

```
http://orbit.local    → bookorbit-app:3000
http://calibre.local  → calibre-web-automated:8083
```

Caddy listens on `192.168.1.147:80` for these two hostnames. The existing
`127.0.0.1:8080` listener continues to serve the tunnel-backed
`books.saulhdz.dev`, `orbit.saulhdz.dev`, and `calibre.saulhdz.dev` routes.

The names are published over mDNS by Avahi. They are LAN-only. Use
`https://orbit.saulhdz.dev` and `https://calibre.saulhdz.dev` from outside the
LAN; Tailscale MagicDNS gives the lab one machine name, not per-service names.

## Client requirements

- macOS and iOS resolve `.local` with Bonjour.
- Linux needs `libnss-mdns`; otherwise add `orbit.local` and `calibre.local` to
  `/etc/hosts`, or use the IP and port directly.
- Android browser support for `.local` varies by device.

## Avahi publisher

The lab does not need a root package install. The `avahi-utils` binary is
extracted into the user's home and run from cron:

```bash
cd /tmp
apt-get download avahi-utils
mkdir -p ~/.local/avahi-utils
dpkg-deb -x avahi-utils_*.deb ~/.local/avahi-utils
```

Install `local-mdns.sh` and add this crontab entry:

```cron
@reboot sleep 20 && /home/saul/bin/local-mdns.sh >/home/saul/.cache/local-mdns.log 2>&1
```

The publisher uses `-R` because the reverse pointer for `192.168.1.147` is
already owned by the lab hostname. Publishing two A records without that flag
fails with `Local name collision`.

## Caddy wiring

The live lab configuration is outside Git. The relevant additions are:

```caddyfile
http://orbit.local {
    reverse_proxy bookorbit-app:3000
}

http://calibre.local {
    reverse_proxy calibre-web-automated:8083 {
        header_up Host {host}
        header_up X-Forwarded-Proto http
        header_up X-Forwarded-Host {host}
    }
}

:80 {
    respond "Not found" 404
}
```

Compose publishes only the LAN address:

```yaml
ports:
  - 127.0.0.1:8080:8080
  - 192.168.1.147:80:80
```

## Verify

From the lab:

```bash
getent hosts orbit.local calibre.local
curl -sS -o /dev/null -w '%{http_code}\n' -H 'Host: orbit.local' http://192.168.1.147/
curl -sS -o /dev/null -w '%{http_code}\n' -H 'Host: calibre.local' http://192.168.1.147/
```

From a LAN client that resolves `.local`:

```bash
curl -sS -o /dev/null -w '%{http_code}\n' http://orbit.local/
curl -sS -o /dev/null -w '%{http_code}\n' http://calibre.local/
```

## Rollback

1. Restore `~/docker/calibre-web-automated/Caddyfile.bak-20261128-022219-local-hostnames`.
2. Restore `~/docker/calibre-web-automated/docker-compose.yml.bak-20261128-022219-local-hostnames`.
3. Run `docker compose up -d cwa-public-proxy`.
4. Remove the `@reboot` cron entry and stop `local-mdns.sh`.
