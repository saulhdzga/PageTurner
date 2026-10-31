"""Update the CWA password stored in KOReader's cwasync settings.

KOReader keeps it in `settings.reader.lua` under `["cwasync"]["password"]`.
CWA's KOSync authenticates against the same `user` table as the web UI and
OPDS, so rotating the account password breaks sync until this is updated too.

Usage:
    python3 set-cwasync-password.py <settings.reader.lua> <new-password>

Safety:
  * only edits inside the ["cwasync"] table
  * writes to <file>.new rather than in place, so the caller can validate with
    `luac5.1 -p` before replacing the original
  * never prints the password
"""

import re
import sys


def main(path, password):
    text = open(path, encoding="utf-8").read()
    start = text.find('["cwasync"]')
    if start < 0:
        raise SystemExit("no cwasync block in %s" % path)
    head, tail = text[:start], text[start:]

    pattern = re.compile(r'(\["password"\]\s*=\s*)("[^"]*")')
    match = pattern.search(tail)
    if not match:
        raise SystemExit("no password key inside cwasync")

    # Escape for a Lua double-quoted string.
    escaped = password.replace("\\", "\\\\").replace('"', '\\"')
    new_tail = tail[:match.start()] + match.group(1) + '"%s"' % escaped + tail[match.end():]

    out = path + ".new"
    open(out, "w", encoding="utf-8").write(head + new_tail)
    print("wrote %s (password %d chars)" % (out, len(password)))


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    main(sys.argv[1], sys.argv[2])
