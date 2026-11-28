# Local LAN hostnames for BookOrbit and Calibre

## Objective

Give the two web frontends stable LAN names that work without ports and without
the public tunnel.

## Decision

Use the existing Caddy container on the lab for HTTP routing and Avahi/mDNS for
name resolution:

- `http://orbit.local` -> `bookorbit-app:3000`
- `http://calibre.local` -> `calibre-web-automated:8083`

Cloudflare Access still protects the public hostnames. Local LAN access uses the
applications' own logins. Tailscale remains the off-LAN path; MagicDNS provides
one machine name, not per-service names.

## Constraints

- Do not disturb the existing `books.saulhdz.dev` tunnel/device routes.
- Do not expose Caddy's admin API or bind it to `0.0.0.0`.
- Use the lab's existing Avahi daemon; avoid a package install that needs sudo.
- Keep `.local` for LAN only because it is mDNS-resolved and not routed by public
  DNS or Tailscale MagicDNS.

## Tasks

- [x] T1 Add Caddy HTTP site blocks for `orbit.local` and `calibre.local`.
- [x] T2 Publish the LAN port 80 binding for `cwa-public-proxy`.
- [x] T3 Publish mDNS A records for both names with the existing Avahi daemon.
- [x] T4 Verify LAN HTTP routing and name resolution.
- [x] T5 Document the local names and rollback.
- [x] T6 Commit the local changes.
- [ ] T7 Push when separately authorized.

## Verification

Lab resolution:

```text
getent hosts orbit.local   -> 192.168.1.147
getent hosts calibre.local -> 192.168.1.147
```

LAN HTTP through Caddy:

```text
http://orbit.local/   -> 200 (BookOrbit)
http://calibre.local/ -> 302 /login (CWA)
```

Workstation probes with `--resolve` (this workstation lacks `libnss-mdns`):

```text
http://orbit.local/   -> 200
http://calibre.local/ -> 302 http://calibre.local/login?next=%2F
```

Public routes remain unchanged:

```text
books /api/v1/opds -> 401
books /opds        -> 401
books /shots       -> 200
orbit.saulhdz.dev  -> 302 Access
calibre.saulhdz.dev -> 302 Access
```

Linux clients without `libnss-mdns` must install it or use hosts-file entries.
macOS/iOS resolve `.local` through Bonjour.


## Acceptance criteria

- `http://orbit.local` reaches BookOrbit from a LAN client.
- `http://calibre.local` reaches the CWA login from a LAN client.
- `books.saulhdz.dev` device and API routes remain unchanged.
- Public `orbit.saulhdz.dev` and `calibre.saulhdz.dev` remain behind Access.
- The mDNS aliases survive a lab reboot.
