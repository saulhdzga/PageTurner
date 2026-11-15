# BookOrbit cutover on the Kindle

Moves the device from CWA as its reading authority to BookOrbit, and adds the
BookOrbit catalog without removing the CWA one. CWA keeps serving files; it
stops owning progress.

All device access goes through `kindle-mtp.sh`: the Kindle's USB node carries a
uaccess ACL for gdm only, so `gio`/`jmtpfs` on the host cannot see it as `saul`,
and `sudo` needs a password. Running `jmtpfs` inside a privileged container with
`/dev` mounted sidesteps both, with no host package install. The mount root
inside that container is `Internal Storage`.

Two hard rules from doing this before:

- **jmtpfs cannot overwrite in place.** Every write is remove-then-copy.
  `kindle-mtp.sh put` and `put-dir` do that; a raw `cp` fails or truncates.
- **KOReader must not be running.** It rewrites `settings.reader.lua` on exit
  and will clobber an edit made underneath it.

## 0. Stage and prepare

The device hangs off the lab, so the helpers live there. The repo does not.

```
ssh lab 'mkdir -p ~/bin'
scp ops/koreader/kindle-mtp.sh \
    ops/koreader/install-bookorbit-plugin.sh \
    ops/koreader/add-opds-catalog.py  lab:~/bin/
ssh lab 'bash ~/bin/kindle-mtp.sh image'   # once, ~15s
ssh lab 'bash ~/bin/kindle-mtp.sh ls'      # device awake, MTP mode
```

`ls` printing the device root means the mount works. A `jmtpfs failed` message
means the Kindle is asleep or not in MTP mode.

Every command below runs on the lab, so paths like `/tmp/opds.lua.orig` mean
the lab's `/tmp`, not this machine's.

## 1. Read the device before touching it

Two files in this repo describe the current KOSync setup and disagree:
`docs/cwa-integration-contract.md` says the stock `kosync.koplugin` with
`settings/kosync.lua`; `ops/koreader/README.md` says `cwasync.koplugin` with a
`["cwasync"]` table in `settings.reader.lua`. Trust neither. Read the device:

```
ssh lab 'bash ~/bin/kindle-mtp.sh ls koreader/plugins'
ssh lab 'bash ~/bin/kindle-mtp.sh cat koreader/settings.reader.lua | grep -n "cwasync\|kosync\|auto_sync"'
ssh lab 'bash ~/bin/kindle-mtp.sh cat koreader/settings/opds.lua  | grep -n "sync_dir\|download_dir\|\"cwa\""'
```

Record the output in the task file before changing anything. Exactly one sync
plugin may be active afterwards.

## 2. Add the BookOrbit catalog

Keeps `cwa` in place as a fallback, so browsing still works if BookOrbit is
down.

```
ssh lab 'bash ~/bin/kindle-mtp.sh get koreader/settings/opds.lua /tmp/opds.lua.orig'
ssh lab 'python3 ~/bin/add-opds-catalog.py /tmp/opds.lua.orig bookorbit \
           https://books.saulhdz.dev/api/v1/opds saul /tmp/opds.lua.new'
ssh lab 'diff -u /tmp/opds.lua.orig /tmp/opds.lua.new'
```

The script refuses a duplicate key, so a re-run cannot corrupt the table. There
is no Lua interpreter on the lab, so the diff is the validation: one added
block, nothing else changed.

```
ssh lab 'bash ~/bin/kindle-mtp.sh put /tmp/opds.lua.new koreader/settings/opds.lua'
```

`raw_names = true` matters: BookOrbit's `Content-Disposition` is byte-identical
to Calibre's filename, so `/documents/Calibre/<filename>` keeps agreeing with
PageTurn.

## 3. Install the plugin

```
ssh lab 'bash ~/bin/install-bookorbit-plugin.sh --dry-run'
ssh lab 'bash ~/bin/install-bookorbit-plugin.sh'
```

Pinned to commit `c77966cc529423e993fae8a298aa77048b43bba2`, so a later run installs the same bytes.
`put-dir` removes and replaces `koreader/plugins/bookorbit.koplugin` wholesale;
that is safe because the plugin keeps its state in `settings/`, not in its own
directory.

The plugin needs a KOReader sync account, separate from the OPDS account and the
web login: BookOrbit → Settings > KOReader → create credentials (the user needs
the `koreader_sync` permission). On the device: tap the bookshelf icon before
the main menu, enter `https://books.saulhdz.dev` — no `/api/v1` suffix, the
plugin adds the path — then the KOReader username and password.

## 4. Retire the CWA sync

Do this only after step 5 shows BookOrbit receiving progress, otherwise a failed
cutover leaves the device with no authority at all.

Disable by configuration, not by deleting the plugin: it stays installed and
inert, and rollback is a one-line flip back.

```
ssh lab 'bash ~/bin/kindle-mtp.sh get koreader/settings.reader.lua /tmp/settings.reader.lua.orig'
ssh lab 'sed "s/auto_sync *= *true/auto_sync = false/g" /tmp/settings.reader.lua.orig > /tmp/settings.reader.lua.new'
ssh lab 'diff -u /tmp/settings.reader.lua.orig /tmp/settings.reader.lua.new'
ssh lab 'bash ~/bin/kindle-mtp.sh put /tmp/settings.reader.lua.new koreader/settings.reader.lua'
```

If the active plugin turns out to be the stock `kosync`, the equivalent switch
lives in `settings/kosync.lua` (`custom_server` / `auto_sync`), and the same
get-edit-put cycle applies.

## 5. Verify

On the device: open a book, let it register, close it. Then on the lab:

```
ssh lab 'docker exec bookorbit-db psql -U bookorbit -d bookorbit -A -t -c "
  select (select count(*) from koreader_users),
         (select count(*) from koreader_device_progress),
         (select count(*) from koreader_page_stats)"'
```

All three move off zero. `koreader_page_stats` only populates once the plugin
has uploaded page events, which is what proves the plugin path works and not
just the HTTP login.

Dashboard check: BookOrbit's Continue reading should show the book at the page
the device was on.

## 6. Rollback

Point the device back at CWA:

```
ssh lab 'bash ~/bin/kindle-mtp.sh get koreader/settings.reader.lua /tmp/cur.reader.lua'
ssh lab 'sed "s/auto_sync *= *false/auto_sync = true/g" /tmp/cur.reader.lua > /tmp/back.reader.lua'
ssh lab 'bash ~/bin/kindle-mtp.sh put /tmp/back.reader.lua koreader/settings.reader.lua'
```

and restore the catalog file if needed:

```
ssh lab 'bash ~/bin/kindle-mtp.sh put /tmp/opds.lua.orig koreader/settings/opds.lua'
```

CWA still holds every progress row it ever wrote, so rollback needs no data
migration. BookOrbit keeps whatever it received; rolling back deletes nothing.

## Security note

The Kindle talks to `https://books.saulhdz.dev`, so credentials and downloads
are TLS end to end at the Cloudflare edge. Only two prefixes are reachable on
that host — `/api/v1/opds*` and `/api/v1/koreader*`; `/`, the web UI and
`/api/v1/health` answer 404, so the admin surface and the login page stay on the
LAN and tailnet.

That host also serves CWA's `/opds`, `/kosync`, `/ingest` and `/shots`, so a
single hostname now fronts both apps. BookOrbit's paths are all under
`/api/v1/*`, CWA's are not, so nothing collides — but any future route added to
either app has to be checked against the other.
