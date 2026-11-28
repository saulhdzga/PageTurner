# ops/cwa — Calibre-Web-Automated helpers

Scripts that run against the lab's CWA instance. They are here so the library
maintenance is reproducible rather than a series of one-off shell commands.

Backup and disaster recovery live in `docs/cwa-restore-runbook.md`.

| File | Runs where | Purpose |
|---|---|---|
| `ingest-api.py` | container `cwa-ingest-api` | Write-only drop point: cleans the marker from names and EPUB titles, writes into `/cwa-book-ingest`, and serves `/ingest/meta` (series + position) from a read-only mount of the Calibre DB. |
| `clean-titles.py` | lab host, cron `*/15` | Library-wide title cleanup. Independent of how a book arrived, because it works on the database. |
| `fix-series.py` | lab host, manual | Fixes objectively wrong series data: imprints recorded as series, duplicate positions, position 0. Never renumbers a series or fills gaps — a gap can mean "a book you do not own". |

## Deployment

```
cp ops/cwa/ingest-api.py  lab:~/docker/calibre-web-automated/ingest-api.py
cp ops/cwa/clean-titles.py lab:~/bin/cwa-clean-titles.py
cp ops/cwa/fix-series.py   lab:~/bin/cwa-fix-series.py
ssh lab 'cd ~/docker/calibre-web-automated && docker compose up -d cwa-ingest-api'
```

The ingest route is authenticated by a Cloudflare Access service token scoped to
`books.saulhdz.dev/ingest`. The CWA web UI is published separately at
`https://calibre.saulhdz.dev`, protected by Cloudflare Access with the owner's
email; it is not served from the device/API host. On the home LAN, Caddy serves
the same UI at `http://calibre.local`; see `ops/local-hostnames/README.md`.
