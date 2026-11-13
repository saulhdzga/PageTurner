# CWA restore runbook

How to bring the Calibre-Web-Automated instance back after data loss, a bad
upgrade, or a dead machine.

Owner: whoever holds the lab credentials. This document contains no secrets.

## What the backup is

`lab:~/bin/cwa-backup.sh` runs daily at 03:00 via cron and pushes
`~/docker/calibre-web-automated` to Cloudflare R2 with **restic**. A weekly prune
(Sundays 03:30) keeps 7 daily, 4 weekly and 6 monthly snapshots. A weekly
`check --read-data` runs Sundays at 04:00.

The script takes `backup`, `prune` or `check` as its only argument and logs to
`~/.local/share/cwa-backup.log`. Backups pass `--host cwa-lab`, so restic finds
the previous snapshot and only uploads what changed.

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

Both secret files exist in three places, and **must stay that way**:

- `lab:~/.config/restic/`
- the operator workstation: `~/.config/restic/`
- offsite, synced: `C:\Users\saulo\OneDrive\DocumentosSaul\cwa-backup-keys\`

They are deliberately outside the backup source, so they are not inside the
repository. Losing every copy makes the offsite data permanently unreadable —
restic cannot recover a forgotten password. The OneDrive folder is the copy that
survives losing the house; a password manager entry would be stronger still,
because the OneDrive account itself becomes the security boundary.

Never copy these files into a git repository.

## Monitoring

A backup nobody watches fails silently: a week of errors looks identical to a
week of successes. The script pings an external dead-man's switch after every
successful run and hits its `/fail` endpoint on any error. The switch is inert
until a ping URL exists.

```bash
# healthchecks.io (or any URL that expects a periodic GET)
printf 'HC_URL="https://hc-ping.com/<uuid>"\n' > ~/.config/restic/healthcheck.env
chmod 600 ~/.config/restic/healthcheck.env
```

Configure the check for a 1-day period with a 6-hour grace. A missed ping then
means the backup did not run — the signal the log cannot give you. Because the
URL is a bearer secret of sorts, it lives beside the other credentials, not in
this repository.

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

## Running restic from the Windows workstation (ARM)

Docker Desktop on the Windows side runs the arm64 `restic/restic` image natively
at the same version as the lab (0.19.1), and reaches the repository directly. No
WSL integration is needed: PowerShell can read the secret files through
`\\wsl.localhost\Ubuntu\home\<user>\.config\restic` and pass them to the
container as environment variables, so nothing sensitive ever appears in the
container's argument list.

```powershell
$src = '\\wsl.localhost\Ubuntu\home\saul\.config\restic'
$env:RESTIC_PASSWORD = (Get-Content -Raw "$src\password").Trim()
Get-Content "$src\r2.env" | Where-Object { $_ -match '^([A-Za-z_][A-Za-z0-9_]*)=(.*)$' } | ForEach-Object {
  Set-Item -Path "Env:$($Matches[1])" -Value $Matches[2].Trim().Trim('"')
}
$env:AWS_DEFAULT_REGION  = 'auto'
$env:RESTIC_REPOSITORY   = 's3:https://<account>.r2.cloudflarestorage.com/cwa-backups'

docker run --rm -e RESTIC_REPOSITORY -e RESTIC_PASSWORD `
  -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY -e AWS_DEFAULT_REGION `
  restic/restic snapshots --compact --no-lock
```

To pull a single file out, redirect through `cmd.exe`. PowerShell's own `>`
writes UTF-16 and corrupts binary output:

```powershell
$out = Join-Path $env:TEMP 'metadata.db'
cmd.exe /c "docker run --rm -e RESTIC_REPOSITORY -e RESTIC_PASSWORD -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY -e AWS_DEFAULT_REGION restic/restic dump latest /data/library/metadata.db > `"$out`""
```

Then copy the file into WSL and inspect it with `python3`'s `sqlite3` module
(the workstation has no `sqlite3` CLI).

## Restore drill

Exercised on 2026-11-13 from the Windows workstation, against snapshot
`24bba2d7` (the newest at the time):

| Check | Result |
| --- | --- |
| `restic snapshots` | 15 snapshots listed |
| `restic check --no-lock` | no errors found |
| `restic dump .../library/metadata.db` | 720 896 bytes recovered |
| `PRAGMA integrity_check` | `ok` |
| books / covers | 141 / 141 |
| authors | 47 |
| series rows | 33, none orphaned |

The live database at the same moment held 141 books, 141 covers, 47 authors and
31 series. The two extra series rows and one extra series link in the snapshot
are post-snapshot edits, not divergence: the snapshot is a faithful
point-in-time copy, and anything changed after 02:00 is by definition absent.

### Full-tree drill

Same day, full restore of the same snapshot into `/tmp/cwa-restore-drill` on the
lab, then compared against the live tree. The live CWA containers were never
stopped or touched.

| Check | Result |
| --- | --- |
| restore | 1558 files, 1.722 GiB in 19 s |
| `library/` files | 427 live, 427 restored, **427 byte-identical** |
| `library/` differences | 0 only-live, 0 only-snapshot (`metadata.db` excluded: live is newer) |
| `docker-compose.yml`, `Caddyfile`, `shots.py`, `ingest-api.py` | identical to live |
| restored `config/app.db` | `integrity_check` ok, 3 users, 8 KOSync rows |
| `audiobooks/` | 15 files each side; m4b and manifest content identical, but directory names were renamed after the snapshot (`daniel-su-rez-freedom` → `freedom-r-daniel-suarez`), so paths differ by design |

Two things this drill made concrete:

- **Restored files come back owned by `0:0`.** restic runs as root inside the
  container, so the `chown -R 1000:1000` step is mandatory — CWA as uid 1000
  cannot write into a root-owned library. Deleting the drill tree afterwards
  also needed a root container, because `sudo` on the lab prompts for a
  password.
- **`config` restores at 47 MiB against 577 MiB live.** The gap is
  `config/processed_books` (530 MiB), which the backup excludes. CWA rebuilds it
  as it processes ingest, so with `ingest/` empty nothing is re-imported. If you
  ever restore with a full ingest folder, expect duplicate imports.

This is the only evidence that the backup is usable. Repeat the drill after any
change to `cwa-backup.sh`, to the bucket, or to restic's version, and always
restore `library` and `config` from the same snapshot.

## Known gaps

- **One physical disk.** `nvme0n1` carries both the OS and the library; there is
  no mirror. R2 is the only redundancy.
- **No UPS.** A power cut cannot delete the bind-mounted library, and journaled
  ext4 plus SQLite WAL survive unclean shutdowns, but repeated hard stops risk
  `app.db` corruption mid-write.
- **The health check is installed but unarmed.** Until `healthcheck.env` holds a
  ping URL, nothing reports a failed or skipped night.
- **The database is copied while CWA is running.** restic reads `metadata.db`
  without a SQLite lock, so a snapshot taken mid-write could in principle
  capture a torn file. The drill restored a valid database, and the nightly run
  is at 03:00 when the library is idle; a `sqlite3 .backup` before restic would
  make it airtight.
- **Retention is not disaster-proof for long outages.** Six monthly snapshots
  means a corruption older than six months may already be pruned.
