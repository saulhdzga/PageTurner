"""Add an OPDS catalog entry to KOReader's opds.lua.

Mirrors what the UI's "Add catalog" produces, verified against
frontend/opdsbrowser.lua at v2026.07.1:

  return {
      ["bookorbit"] = {
          ["title"]     = "bookorbit",
          ["url"]       = "http://192.168.1.147:3000/api/v1/opds",
          ["username"]  = "saul",
          ["raw_names"] = true,
      },
  }

`raw_names = true` is the "Use server filenames" toggle. With it set,
getFileName() returns nil and getLocalDownloadPath() falls back to
getServerFileName(), which reads Content-Disposition. BookOrbit names a
download from title + first author, which for this library is byte-identical
to Calibre's on-disk filename, so the /documents/Calibre/<filename> contract
and PageTurn's fetchBook destination keep agreeing.

Refuses to write when the entry already exists, so a re-run is a no-op rather
than a duplicate key.

Usage: add-opds-catalog.py <opds.lua> <name> <url> <username> <out>
"""

import sys


def main(path, name, url, username, out_path):
    text = open(path, encoding="utf-8").read()

    if '["%s"]' % name in text:
        raise SystemExit("catalog %r already exists" % name)

    block = (
        '    ["%s"] = {\n'
        '        ["title"] = "%s",\n'
        '        ["url"] = "%s",\n'
        '        ["username"] = "%s",\n'
        '        ["raw_names"] = true,\n'
        '    },\n' % (name, name, url, username)
    )

    # Insert before the final closing brace of the returned table.
    idx = text.rstrip().rfind("\n}")
    if idx < 0:
        raise SystemExit("unexpected file shape: no closing brace")
    new_text = text[:idx + 1] + block + text[idx + 1:]

    open(out_path, "w", encoding="utf-8").write(new_text)
    print("wrote %s with catalog %r -> %s" % (out_path, name, url))


if __name__ == "__main__":
    if len(sys.argv) != 6:
        raise SystemExit(__doc__)
    main(sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5])
