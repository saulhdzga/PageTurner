"""Add a folder-connected collection to KOReader's collection.lua.

Mirrors what the UI's "Connect folders" produces, verified against
frontend/readcollection.lua and filemanagercollection.lua at v2026.07.1:

  return {
      ["Name"] = {
          ["settings"] = {
              ["folders"] = { ["/path"] = { ["scan_on_show"] = true } },
              ["order"] = 1,
          },
      },
  }

_read() iterates each collection, reads collection.settings, and calls
updateCollectionFromFolder() when settings.folders exists - so the books are
added on the next start, exactly as the UI does it. No book entries are written
here; KOReader owns that and rewrites the file itself.

Usage: add_collection.py <collection.lua> <collection-name> <folder> <out>
"""

import re
import sys


def main(path, name, folder, out_path):
    text = open(path, encoding="utf-8").read()

    if '["%s"]' % name in text:
        raise SystemExit("collection %r already exists" % name)

    block = (
        '    ["%s"] = {\n'
        '        ["settings"] = {\n'
        '            ["folders"] = {\n'
        '                ["%s"] = {\n'
        '                    ["scan_on_show"] = true,\n'
        '                },\n'
        '            },\n'
        '            ["order"] = 1,\n'
        '        },\n'
        '    },\n' % (name, folder)
    )

    # Insert before the final closing brace of the returned table.
    idx = text.rstrip().rfind("\n}")
    if idx < 0:
        raise SystemExit("unexpected file shape: no closing brace")
    new_text = text[:idx + 1] + block + text[idx + 1:]

    open(out_path, "w", encoding="utf-8").write(new_text)
    print("wrote %s with collection %r -> %s" % (out_path, name, folder))


if __name__ == "__main__":
    if len(sys.argv) != 5:
        raise SystemExit(__doc__)
    main(sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4])
