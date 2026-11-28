# ops/bookorbit — reading front end beside CWA

BookOrbit runs as a second stack on the lab and reads the Calibre library
**read-only**. CWA stays the only writer: ingest, conversion, metadata
write-through and `calibredb` all remain there.

The split is deliberate. Calibre is the ecosystem anchor — `metadata.db`,
`calibredb`, format handling, the tooling everyone targets. BookOrbit is a
reading layer: dashboard, reading stats, highlights, three-way sync, OPDS. It
has no ingest pipeline and no converter, so it must not become a second source
of truth for files.

Because CWA writes metadata into the EPUBs, BookOrbit's scan reads clean
embedded metadata instead of guessing from filenames. That is the payoff of the
split, not a coincidence.

| File | Purpose |
|---|---|
| `docker-compose.yml` | Separate compose project (`bookorbit`): app + pgvector Postgres |
| `.env.example` | Template for the real `.env`, which is not committed |

## Deploy

```
ssh lab 'mkdir -p ~/docker/bookorbit'
scp ops/bookorbit/docker-compose.yml ops/bookorbit/.env.example lab:~/docker/bookorbit/
ssh lab 'cd ~/docker/bookorbit && cp .env.example .env && $EDITOR .env'
ssh lab 'cd ~/docker/bookorbit && mkdir -p data/app data/postgres && docker compose up -d'
ssh lab 'cd ~/docker/bookorbit && docker compose ps'
```

Before `up`, fill `.env`: the two secrets, the Postgres password, and
`CALIBRE_LIBRARY_PATH` — the **host** path, not the container path. Confirm it
from the running CWA container rather than assuming:

```
ssh lab 'docker inspect calibre-web-automated \
  --format "{{range .Mounts}}{{.Source}} -> {{.Destination}}{{\"\n\"}}{{end}}"'
```

`PUID`/`PGID` must be able to read that tree, or the scan comes back empty.

## First run

1. Open `APP_URL` and complete setup with the `x-setup-token` header value from
   `SETUP_BOOTSTRAP_TOKEN`.
2. Create a library pointing at `/books`, enable folder watching for rescans.
3. Run the scan and compare the book count against CWA. Series and covers come
   from the embedded EPUB metadata CWA wrote.
4. Settings > OPDS: enable the catalog server, then create an OPDS account
   (username, password, default sort). Give the user the `opds_access`
   permission.

## Read-only guarantee

The library is mounted `:ro`, and that must stay true. Do not enable:

- the upload dialog, or
- Book Dock and auto-finalize, or
- any folder-watching write path.

Two writers over one tree means duplicate books and two scanners fighting. If a
file needs changing, it goes through CWA's ingest.

Spot-check after the first scan that nothing was touched:

```
ssh lab 'find ~/docker/calibre-web-automated/calibre-library -newermt "-2 hours" | head'
```

## Public edge

The device/API host remains `https://books.saulhdz.dev`. It exposes only the
paths the Kindle, the Android app, and the reader plugins use:

```
/api/v1/opds*      → bookorbit-app:3000
/api/v1/koreader*  → bookorbit-app:3000
/opds*             → calibre-web-automated:8083
/kosync*           → calibre-web-automated:8083
/ingest*           → cwa-ingest-api:8081 (Cloudflare Access service token)
/shots*            → cwa-shots-api:8082
```

`/` and every other path on that hostname return 404.

The web frontends use separate hostnames through the same tunnel and Caddy
container:

```
https://orbit.saulhdz.dev    → bookorbit-app:3000       (Cloudflare Access)
https://calibre.saulhdz.dev  → calibre-web-automated:8083 (Cloudflare Access)
```

On the home LAN, Caddy also serves port 80:

```
http://orbit.local    → bookorbit-app:3000
http://calibre.local  → calibre-web-automated:8083
```

The `.local` names are published over mDNS by `ops/local-hostnames/local-mdns.sh`.
macOS, iOS, and most Linux clients resolve them automatically; Linux hosts
without `libnss-mdns` need it installed or a hosts-file fallback. Tailscale
MagicDNS provides one machine name, not per-service names, so it is not used for
these LAN aliases.

Both frontend hostnames require the owner's email through Cloudflare Access.
They use separate hostnames rather than subpaths because both applications
generate root-relative assets and cookies. The stack joins
`calibre-web-automated_default` so Caddy can resolve `bookorbit-app`; without
that network it answers 502.

`APP_URL` deliberately stays on the tailnet address. It drives email links and
Kobo endpoints, and the Kobo endpoints are not published. The public BookOrbit
UI is served at `orbit.saulhdz.dev`; its rendered assets are root-relative.

**Access logging is enabled on the `:8080` site** (backup:
`Caddyfile.bak-20261116-accesslog`). Without it caddy logs only lifecycle
events, which makes "the device is not reaching the edge" unfalsifiable — an
empty log and a log that never existed look identical. With it, `docker logs
cwa-public-proxy` shows `host`, `Cf-Connecting-Ip` and the URI per request,
which is the only way to tell LAN traffic from tunnel traffic.The Kindle uses the public host for both OPDS and the KOReader plugin, which
means it syncs from any network rather than only at home.

## Rollback

```
ssh lab 'cd ~/docker/bookorbit && docker compose down'
```

The CWA stack is untouched by this. `./data` holds the only state BookOrbit
created; deleting it loses reading progress and highlights, nothing else.
