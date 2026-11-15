# BookOrbit cutover on the Kindle

Moves the device from CWA as its reading authority to BookOrbit, and adds the
BookOrbit catalog without removing the CWA one. CWA keeps serving files; it
stops owning progress.

Everything below assumes the device is mounted and KOReader is **not** running.
KOReader rewrites `settings.reader.lua` on exit, so editing it while it runs
loses the edit.

## 0. Preflight

| Check | Command | Expect |
|---|---|---|
| Device mounted | `test -d "$KINDLE_ROOT/koreader/plugins"` | exit 0 |
| No competing MTP claim | `pgrep -a -f 'mtp\|jmtpfs'` | no other session holding it |
| Server reachable from LAN | `curl -s -o /dev/null -w '%{http_code}\n' http://192.168.1.147:3000/api/v1/opds` | `401` |

The lab has no MTP helper installed (`jmtpfs`, `simple-mtpfs`, `go-mtpfs` are
all missing), so the mount is a prerequisite, not part of this runbook. Once the
device is visible, capture the mount root:

```
export KINDLE_ROOT=/mnt/kindle      # adjust to the real mount
```

`401` is the correct answer to the reachability probe: the catalog exists and
wants credentials. `000` means the LAN binding is missing — the stack publishes
on the Tailscale address by default and the Kindle has no Tailscale.

## 1. Read the device before touching it

Two files in this repo describe the current KOSync setup and disagree:
`docs/cwa-integration-contract.md` says the stock `kosync.koplugin` with
`settings/kosync.lua`; `ops/koreader/README.md` says `cwasync.koplugin` with a
`["cwasync"]` table in `settings.reader.lua`. Trust neither. Read the device:

```
ls -1 "$KINDLE_ROOT/koreader/plugins"
grep -n "cwasync\|kosync\|custom_server\|auto_sync" \
  "$KINDLE_ROOT/koreader/settings.reader.lua" \
  "$KINDLE_ROOT/koreader/settings/kosync.lua" 2>/dev/null
grep -n "sync_dir\|download_dir" \
  "$KINDLE_ROOT/koreader/settings/opds.lua" \
  "$KINDLE_ROOT/koreader/settings.reader.lua"
```

Record the output in the task file before changing anything. Exactly one sync
plugin may be active afterwards.

## 2. Add the BookOrbit catalog

Keeps `cwa` in place as a fallback, so browsing still works if BookOrbit is
down.

```
cp "$KINDLE_ROOT/koreader/settings/opds.lua" /tmp/opds.lua.orig
python3 ops/koreader/add-opds-catalog.py \
  /tmp/opds.lua.orig bookorbit \
  http://192.168.1.147:3000/api/v1/opds saul \
  /tmp/opds.lua.new
```

The script refuses a duplicate key, so a re-run cannot corrupt the table. There
is no Lua interpreter on the lab, so validate by reading the result back — the
shape should match the `cwa` entry, with `["raw_names"] = true`:

```
diff -u /tmp/opds.lua.orig /tmp/opds.lua.new
```

Copy back only after that diff shows one added block and nothing else:

```
cp /tmp/opds.lua.new "$KINDLE_ROOT/koreader/settings/opds.lua"
```

`raw_names = true` matters: BookOrbit's `Content-Disposition` is byte-identical
to Calibre's filename, so the `/documents/Calibre/<filename>` contract holds and
KOReader and PageTurn keep naming the book the same way.

## 3. Install the plugin

```
bash ops/koreader/install-bookorbit-plugin.sh "$KINDLE_ROOT" --dry-run
bash ops/koreader/install-bookorbit-plugin.sh "$KINDLE_ROOT"
```

Pinned to commit `c77966cc5294`, so re-running installs the same bytes. An
existing `bookorbit.koplugin` is moved aside, never overwritten.

The plugin needs a KOReader sync account, which is separate from the OPDS
account and from the web login: BookOrbit → Settings > KOReader → create
credentials (the user needs the `koreader_sync` permission). On the device:
tap the bookshelf icon before the main menu, enter the server address
`http://192.168.1.147:3000` — no `/api/v1` suffix, the plugin adds the path —
then the KOReader username and password.

## 4. Retire the CWA sync

Do this only after step 5 shows BookOrbit receiving progress, otherwise a failed
cutover leaves the device with no authority at all.

Whichever plugin step 1 found, disable it by moving it aside — do not delete:

```
# cwasync
mv "$KINDLE_ROOT/koreader/plugins/cwasync.koplugin" \
   "$KINDLE_ROOT/koreader/plugins/cwasync.koplugin.disabled"

# or the stock one
mv "$KINDLE_ROOT/koreader/plugins/kosync.koplugin" \
   "$KINDLE_ROOT/koreader/plugins/kosync.koplugin.disabled"
```

If the config lives in `settings.reader.lua`, also set `auto_sync = false` there
rather than deleting the table, so the credentials survive a rollback.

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

```
mv "$KINDLE_ROOT/koreader/plugins/cwasync.koplugin.disabled" \
   "$KINDLE_ROOT/koreader/plugins/cwasync.koplugin"
cp /tmp/opds.lua.orig "$KINDLE_ROOT/koreader/settings/opds.lua"
```

CWA still holds every progress row it ever wrote, so rollback is complete
without a data migration. BookOrbit keeps whatever it received; nothing is
deleted by rolling back.

## Security note

The Kindle talks to `http://192.168.1.147:3000`, so its OPDS and KOReader
credentials cross the LAN in cleartext. Acceptable on a trusted home network,
not on a shared one. Moving this to HTTPS means a caddy site block plus a
tunnel ingress rule, which is a separate increment.
