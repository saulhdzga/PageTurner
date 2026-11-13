# CWA restore runbook

How to bring the Calibre-Web-Automated instance back after data loss, a bad
upgrade, or a dead machine.

Owner: whoever holds the lab credentials. This document contains no secrets.

## What the backup is

`lab:~/bin/cwa-backup.sh` runs daily at 03:00 via cron and pushes
`~/docker/calibre-web-automated` to Cloudflare R2 with **restic**. A weekly prune
(Sundays 03:30) keeps 7 daily, 4 weekly and 6 monthly snapshots.

The bucket is a **restic repository, not a file store**. Objects in it are
content-addressed, encrypted pack files under `data/`, `index/`, `snapshots/`
and `keys/`. R2 reports them as `application/octet-stream` because restic does
not set a content type. This is normal.

Consequences:

- Do not try to download objects from the R2 dashboard. You cannot reassemble a
  book from them by hand.
- Only `restic`, given the repository password, can read the data.
- The repository password and the R2 credentials are the keys to everything.

## Prerequisites

| Item | Where it lives |
| --- | --- |
| `restic` 0.19.x | any machine; container image `restic/restic` is enough |
| Repository password | `~/.config/restic/password`, mode `600` |
| R2 S3 credentials | `~/.config/restic/r2.env`, mode `600` |
| Repository URL | `REPO=` line in `lab:~/bin/cwa-backup.sh` |
| Docker + compose | the machine that will host CWA |

Both secret files exist in two places, and **must stay that way**:

- `lab:~/.config/restic/`
- the operator workstation: `~/.config/restic/`

They are deliberately outside the backup source, so they are not inside the
repository. Losing both copies makes the offsite data permanently unreadable —
restic cannot recover a forgotten password. Keep a third copy in a password
manager.

Never copy these files into a git repository.

## Snapshot paths

Snapshots are rooted at `/data`, which is the container mount of
`~/docker/calibre-web-automated`. The backup therefore contains the compose
file, `Caddyfile`, `shots.py`, `ingest-api.py`, `.env`, `library/`, `config/`,
`ingest/` and `audiobooks/`.

That means a bare machine can be rebuilt from the repository alone, plus the two
secret files.

## Inspect before restoring

```bash
REPO="s3:https://<account>.r2.cloudflarestorage.com/cwa-backups"

r() {
  docker run --rm \
    --env-file "$HOME/.config/restic/r2.env" \
    -e AWS_DEFAULT_REGION=auto \
    -e RESTIC_REPOSITORY="$REPO" \
    -e RESTIC_PASSWORD_FILE=/secrets/password \
    -v "$HOME/.config/restic:/secrets:ro" \
    restic/restic "$@"
}

r snapshots --compact        # what exists, with sizes
r check --no-lock            # repository integrity
r ls latest | head           # path layout of the newest snapshot
r stats latest --no-lock     # file count and restore size
```

## Full restore

Restore to a staging directory first. Never restore directly over a live tree.

```bash
r restore latest --target /tmp/cwa-restore --no-lock
```

This produces `/tmp/cwa-restore/data/...`.

Stop the stack, swap the directories, fix ownership, start it again:

```bash
cd ~/docker/calibre-web-automated
docker compose down

mv library library.old   && cp -a /tmp/cwa-restore/data/library   ./library
mv config  config.old    && cp -a /tmp/cwa-restore/data/config    ./config
mv ingest  ingest.old    && cp -a /tmp/cwa-restore/data/ingest    ./ingest
mv audiobooks audiobooks.old && cp -a /tmp/cwa-restore/data/audiobooks ./audiobooks

sudo chown -R 1000:1000 library config ingest audiobooks   # PUID/PGID

docker compose up -d
docker compose ps
```

Rules that prevent a corrupted result:

1. **`library` and `config` must come from the same snapshot.** `metadata.db`
   references files on disk; mixing vintages yields a library that lists books
   it cannot open.
2. **CWA must be stopped while `app.db` and `metadata.db` are swapped.** That is
   what `docker compose down` buys you.
3. **Ownership matters.** CWA runs as uid/gid `1000`; a root-owned restore fails
   to write and shows up as empty shelves, not an error.
4. **Keep the `.old` directories** until the library renders correctly.

To restore a specific snapshot instead of the newest:

```bash
r snapshots --compact          # pick the ID
r restore <snapshot-id> --target /tmp/cwa-restore --no-lock
```

## Partial restore

One file, without unpacking everything:

```bash
r dump latest /data/library/metadata.db > /tmp/metadata.db
r restore latest --target /tmp/x --include /data/library/Author/Title.epub --no-lock
```

`dump` writes to stdout and is the cheapest way to recover a single book or the
database.

## Post-restore checks

- `config/processed_books` is excluded from the backup. CWA uses it to remember
  which ingest files it already imported. After a restore, empty `ingest/` or
  CWA may re-import whatever was left there.
- KOSync progress lives in `config/app.db`; confirm a known book still resumes
  where it should.
- OPDS, `/kosync`, `/ingest` and `/shots` all sit behind the caddy container —
  verify the tunnel is up, not just the CWA container.
- The audiobook tree is served read-only by caddy from `./audiobooks`. A missing
  directory silently 404s.

## Bare-metal rebuild after losing the lab

1. Install Docker and `restic` on the new host.
2. Place `password` and `r2.env` in `~/.config/restic/` (mode `600`).
3. Restore the whole snapshot to `~/docker/calibre-web-automated`:
   ```bash
   r restore latest --target /tmp/cwa-restore --no-lock
   mkdir -p ~/docker/calibre-web-automated
   cp -a /tmp/cwa-restore/data/. ~/docker/calibre-web-automated/
   ```
4. The snapshot already contains `docker-compose.yml`, `Caddyfile`, `shots.py`,
   `ingest-api.py`, `.env` and `shots.env`, so no manual reconstruction is
   needed.
5. `chown -R 1000:1000 library config ingest audiobooks`
6. `docker compose up -d`
7. Re-point the Cloudflare tunnel at the new host if its identity changed.

## Known gaps

- **One physical disk.** `nvme0n1` carries both the OS and the library; there is
  no mirror. R2 is the only redundancy.
- **No UPS.** A power cut cannot delete the bind-mounted library, and journaled
  ext4 plus SQLite WAL survive unclean shutdowns, but repeated hard stops risk
  `app.db` corruption mid-write.
- **Snapshots have random hostnames.** The backup runs in a throwaway container
  without `--host`, so every run logs `no parent snapshot found` and re-reads
  the whole tree. Content dedup still holds, so this costs time and history
  noise, not space. Adding `--host cwa-lab` to the `backup` invocation fixes it
  and must be done together with the existing snapshots left as-is.
- **Retention is not disaster-proof for long outages.** Six monthly snapshots
  means a corruption older than six months may already be pruned.
