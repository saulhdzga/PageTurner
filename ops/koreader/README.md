# ops/koreader — device configuration

Everything KOReader-side that makes PageTurn and KOReader agree about where a
book lives. Values below were read off the device on 2026-11-02, not assumed.

## OPDS catalog entry

`Internal Storage/koreader/settings/opds.lua`, catalog titled `cwa`:

```lua
["cwa"] = {
    ["title"]     = "cwa",
    ["url"]       = "https://books.saulhdz.dev/opds",
    ["raw_names"] = true,
    ["username"]  = "saul",
}
```

`raw_names = true` is the "Use server filenames" toggle. In `opdsbrowser.lua`
`getFileName()` returns `nil` when it is set, and `getLocalDownloadPath()` then
falls back to `getServerFileName()` — which reads `Content-Disposition`. So the
device and PageTurn both name the file the way CWA does, which is what stops the
same book landing twice with two sidecars.

Trailing slash on `/opds` matters: without it CWA redirects and, depending on
the client, the redirect is refused.

## Download folders

| Setting | File | Value |
| --- | --- | --- |
| `download_dir` | `settings.reader.lua` | `/mnt/us/documents/Calibre` |
| `settings.sync_dir` | `settings/opds.lua` | `/mnt/us/documents/Calibre` |
| `lastdir` | `settings.reader.lua` | `/mnt/us/documents/Calibre` |

`download_dir` is what interactive downloads use; `sync_dir` is what catalog
sync uses. They must agree with PageTurn's `/documents/Calibre/` destination.

## KOSync

Provided by `cwasync.koplugin`, configured in `settings.reader.lua` under
`["cwasync"]`: server `https://books.saulhdz.dev`, `auto_sync = true`,
`pages_before_update = 3`.

That makes CWA's database the progress authority (decision D1). The sidecar is
device-local only.

**Open risk (D3):** with `auto_sync` on, a pull can happen on open. A phone-issued
`open` followed by a pull moves the document under the app, and the next
`status` reports a page nobody asked for. For phone-driven sessions prefer
sync-on-close or manual.

## Editing safely

KOReader rewrites `settings.reader.lua` on exit, so edit it while KOReader is
not running and verify by reading back:

```
grep -nE '".download_dir."' "Internal Storage/koreader/settings.reader.lua"
```

Validate before trusting the file: `luac5.1 -p settings.reader.lua`.

## Rotating the CWA password

CWA's KOSync authenticates against the same `user` row as the web UI and OPDS,
so one password change affects three consumers:

| Consumer | Where it is stored | How to update |
| --- | --- | --- |
| Web login | `user.password` in CWA's `app.db` (scrypt) | the change itself |
| OPDS basic auth (phone app) | app preferences `cwa_pass` | app → Library → overflow → CWA settings |
| KOSync (cwasync on the Kindle) | `["cwasync"]["password"]` in `settings.reader.lua` | this directory's `set-cwasync-password.py` |

The Kindle's OPDS *catalog* entry stores only a username, so it prompts for the
password on the next download rather than failing silently.

Rotate the hash with the same library CWA verifies with, so the format always
matches:

```
openssl rand -base64 48 | tr -dc 'A-Za-z0-9' | head -c 24 > /tmp/newpass
docker exec -i calibre-web-automated python3 -c '
import sys, sqlite3
from werkzeug.security import generate_password_hash
pw = sys.stdin.readline().strip()
c = sqlite3.connect("/config/app.db")
c.execute("update user set password=? where name=?", (generate_password_hash(pw), "saul"))
c.commit()' < /tmp/newpass
```

Then update the device copy, validating before replacing:

```
python3 set-cwasync-password.py "<...>/settings.reader.lua" "$(cat /tmp/newpass)"
luac5.1 -p "<...>/settings.reader.lua.new" && mv "<...>.new" "<...>"
```
