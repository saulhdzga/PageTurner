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

## Not yet

Public exposure. The app binds to the Tailscale address only. Adding
`orbit.saulhdz.dev` needs a tunnel ingress rule plus a caddy site block; do that
after the stack is proven, and never on a shared path prefix — BookOrbit serves
covers and downloads under absolute `/api/v1/opds` paths.

## Rollback

```
ssh lab 'cd ~/docker/bookorbit && docker compose down'
```

The CWA stack is untouched by this. `./data` holds the only state BookOrbit
created; deleting it loses reading progress and highlights, nothing else.
