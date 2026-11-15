"""Add an OPDS catalog entry to KOReader's opds.lua.

The real file is not a name-keyed table. It is an array of catalogs plus a
settings block, and the array index is what KOReader keys on:

  return {
      ["downloads"] = {},
      ["pending_syncs"] = {},
      ["servers"] = {
          [1] = { ["title"] = "Project Gutenberg", ["url"] = "..." },
          ...
          [7] = { ["title"] = "cwa", ["url"] = "...", ["raw_names"] = true },
      },
      ["settings"] = { ["sync_dir"] = "/mnt/us/documents/Calibre" },
  }

A key inserted at the top level of the returned table would parse as valid Lua
and do nothing — no error, no catalog. So this appends inside ["servers"] with
the next free numeric index, and refuses when a catalog with the same title is
already there.

`raw_names = true` is the "Use server filenames" toggle: getFileName() returns
nil and getLocalDownloadPath() falls back to getServerFileName(), which reads
Content-Disposition. BookOrbit names a download from title + first author,
byte-identical to Calibre's on-disk name here, so /documents/Calibre/<filename>
keeps agreeing with PageTurn's fetchBook destination.

The entry carries no password on purpose: KOReader prompts once and stores it,
and a password copied into a repo artifact is a password in a repo artifact.

Usage: add-opds-catalog.py <opds.lua> <name> <url> <username> <out>
"""

import re
import sys


def _skip_string(text, i):
    """Return the index just past the string literal starting at text[i]."""
    quote = text[i]
    i += 1
    while i < len(text):
        ch = text[i]
        if ch == "\\":
            i += 2
            continue
        if ch == quote:
            return i + 1
        i += 1
    raise SystemExit("unterminated string literal")


def find_table(text, key):
    """Return (open_index, close_index) of the table assigned to ["key"]."""
    m = re.search(r'\["%s"\]\s*=\s*\{' % re.escape(key), text)
    if not m:
        raise SystemExit('no ["%s"] table found' % key)

    start = m.end() - 1
    depth = 0
    i = start
    while i < len(text):
        ch = text[i]
        if ch in "\"'":
            i = _skip_string(text, i)
            continue
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return start, i
        i += 1
    raise SystemExit('unbalanced braces in ["%s"]' % key)


def main(path, name, url, username, out_path):
    text = open(path, encoding="utf-8").read()

    start, close = find_table(text, "servers")
    block = text[start:close]

    if re.search(r'\["title"\]\s*=\s*"%s"' % re.escape(name), block):
        raise SystemExit("catalog %r already exists" % name)

    indices = [int(n) for n in re.findall(r"\[(\d+)\]\s*=\s*\{", block)]
    next_index = (max(indices) + 1) if indices else 1

    entry = (
        '        [%d] = {\n'
        '            ["title"] = "%s",\n'
        '            ["url"] = "%s",\n'
        '            ["username"] = "%s",\n'
        '            ["raw_names"] = true,\n'
        '        },\n' % (next_index, name, url, username)
    )

    # Insert at the start of the line holding the closing brace, so the entry
    # lands inside ["servers"] and keeps the file's indentation.
    line_start = text.rfind("\n", 0, close) + 1
    indent = text[line_start:close]
    if indent.strip():
        raise SystemExit("unexpected layout: closing brace shares a line")

    new_text = text[:line_start] + entry + text[line_start:]
    open(out_path, "w", encoding="utf-8").write(new_text)
    print("wrote %s with catalog %r as [%d] -> %s"
          % (out_path, name, next_index, url))


if __name__ == "__main__":
    if len(sys.argv) != 6:
        raise SystemExit(__doc__)
    main(sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5])
