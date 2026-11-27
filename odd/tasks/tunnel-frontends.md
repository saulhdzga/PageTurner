# Expose BookOrbit and Calibre frontends through the tunnel

## Objective

Expose the BookOrbit and Calibre-Web-Automated web frontends through the existing
Cloudflare Tunnel without changing the public device/API host.

## Problem

`books.saulhdz.dev` currently exposes only the paths used by reading devices:

- `/api/v1/opds*` and `/api/v1/koreader*` -> BookOrbit
- `/opds*` and `/kosync*` -> CWA
- `/ingest*` -> CWA ingest, protected by a Cloudflare Access service token
- `/shots*` -> screenshot sharing
- all other paths -> 404

The BookOrbit and CWA web UIs are reachable only on the LAN and tailnet. Opening
them under the existing host would either overwrite those device routes or
require brittle subpath hosting for two applications that generate root-relative
assets and cookies.

## Decision

Keep `books.saulhdz.dev` as the device/API host. Add two hostnames that both
point to the existing Caddy container:

- `orbit.saulhdz.dev` -> BookOrbit frontend
- `calibre.saulhdz.dev` -> CWA frontend

Both new hostnames are protected by Cloudflare Access using an owner-email allow
policy. The existing `books.saulhdz.dev/ingest` Access application remains
unchanged, and the other device paths remain public as before.

## Scope

In:

- Cloudflare Access reusable policy and two self-hosted applications
- Tunnel ingress routes for the two new hostnames
- Proxied DNS CNAME records for the two new hostnames
- Caddy host-specific site blocks and reverse proxies
- Operator documentation and rollback notes

Out:

- Changes to `books.saulhdz.dev` routing or its Access policy
- BookOrbit `APP_URL` changes
- CWA application configuration
- Changes to the Android app or device clients

## Tasks

- [x] T1 Create a reusable Cloudflare Access policy for the owner.
- [x] T2 Create Access applications for `orbit.saulhdz.dev` and `calibre.saulhdz.dev`.
- [x] T3 Add both hostnames to the `homelab` tunnel ingress.
- [x] T4 Create proxied CNAME records for both hostnames.
- [x] T5 Add Caddy host-specific routes while preserving the existing `books` routes.
- [x] T6 Verify origin and public responses.
- [x] T7 Update `ops/bookorbit/README.md`, its Compose comments, and `ops/cwa/README.md`.
- [x] T8 Commit the documentation and task record.
- [ ] T9 Complete the browser sign-in check after the owner authenticates through Access.

Engram mirror: pending. `mem_save` refused the authoritative OpenCode session
(`gentle-engram could not resolve an authoritative OpenCode runtime session`);
the local task record is intact.


## Acceptance criteria

- `books.saulhdz.dev` continues to serve OPDS, KOReader, ingest, and snapshot routes.
- `orbit.saulhdz.dev` redirects unauthenticated browsers to Cloudflare Access and
  reaches BookOrbit after authentication.
- `calibre.saulhdz.dev` redirects unauthenticated browsers to Cloudflare Access and
  reaches CWA after authentication.
- No CWA login or management path is exposed without Access.
- The tunnel still has its catch-all 404 and the CWA connection remains healthy.

## Verification evidence

Origin probes through Caddy with explicit Host headers:

```text
books.saulhdz.dev /                         -> 404
orbit.saulhdz.dev /                         -> 200 (BookOrbit)
calibre.saulhdz.dev /                       -> 302 /login (CWA)
books.saulhdz.dev/api/v1/opds               -> 401 (BookOrbit auth challenge)
books.saulhdz.dev/opds                      -> 401 (CWA auth challenge)
books.saulhdz.dev/shots/index.json          -> 200
```

Public probes:

```text
https://books.saulhdz.dev/api/v1/opds       -> 401
https://books.saulhdz.dev/opds              -> 401
https://books.saulhdz.dev/shots/index.json  -> 200
https://orbit.saulhdz.dev/                  -> 302 to Cloudflare Access
https://calibre.saulhdz.dev/                -> 302 to Cloudflare Access
```

BookOrbit's rendered HTML uses root-relative assets, so it does not need a
subpath base URL.

## Rollback

Lab Caddy backup:

```text
~/docker/calibre-web-automated/Caddyfile.bak-20261127-202956-tunnel-ui
```

To roll back the edge:

1. Restore that Caddyfile backup and reload Caddy.
2. Delete the two DNS CNAME records for `orbit` and `calibre`.
3. Remove both hostnames from the tunnel ingress and leave `books` plus the
   catch-all rule.
4. Delete the two Access applications, then the reusable owner policy.
