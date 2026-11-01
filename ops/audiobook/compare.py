#!/usr/bin/env python3
"""Compare what KOReader renders on a page against the text the generator extracted.

The sync design depends on the EPUB text we index being the text the reader
shows. Crengine can differ from a naive XHTML walk: soft hyphens, ligatures,
hyphenation at line breaks, footnote blocks. This locates the page's text in the
extracted stream and reports how much of it agrees character for character.

Usage: compare.py BOOK.epub PAGE_JSON
  PAGE_JSON is the reply of the plugin's `text` command.
"""

import json
import re
import sys

import epub_text

SOFT_HYPHEN = "\u00ad"
QUOTES = {
    "\u2018": "'", "\u2019": "'", "\u201c": '"', "\u201d": '"',
    "\u2013": "-", "\u2014": "-", "\u2026": "...", "\u00a0": " ",
}


def compact(text):
    """Lowercase, unify punctuation, drop whitespace and soft hyphens.

    Whitespace is dropped rather than collapsed so a different line-break or
    hyphenation decision by the renderer cannot break the match.
    """
    text = text.replace(SOFT_HYPHEN, "")
    for src, dst in QUOTES.items():
        text = text.replace(src, dst)
    return re.sub(r"\s+", "", text.lower())


def main():
    epub_path, page_json = sys.argv[1], sys.argv[2]
    page = json.loads(open(page_json, encoding="utf-8").read())
    rendered = compact(page.get("text", ""))
    if not rendered:
        print("FAIL: the page came back empty")
        return 1

    book = epub_text.read_epub(epub_path)
    stream_parts = []
    paragraph_at = []  # compact offset of each paragraph start
    for chapter in book["chapters"]:
        for p_index, paragraph in enumerate(chapter["paragraphs"]):
            paragraph_at.append((len("".join(stream_parts)), chapter["index"], p_index))
            stream_parts.append(compact(paragraph))
    stream = "".join(stream_parts)

    print(f"rendered page : {len(rendered)} chars (page {page.get('page')}/{page.get('pages')})")
    print(f"extracted text: {len(stream)} chars over {len(paragraph_at)} paragraphs")

    # Locate a distinctive prefix, then measure agreement over the whole page.
    needle = rendered[:150]
    at = stream.find(needle)
    exact = at >= 0
    if not exact:
        best = (-1, 0)
        for size in (120, 80, 60, 40):
            probe = rendered[:size]
            at = stream.find(probe)
            if at >= 0:
                exact = True
                break
        if not exact:
            print("FAIL: no prefix of the rendered page appears in the extracted text")
            print("  rendered:", page.get("text", "")[:300])
            return 1

    window = stream[at:at + len(rendered)]
    same = sum(1 for a, b in zip(window, rendered) if a == b)
    ratio = same / max(len(rendered), 1)

    chapter, paragraph = "?", "?"
    for offset, c_index, p_index in paragraph_at:
        if offset <= at:
            chapter, paragraph = c_index, p_index
        else:
            break

    print(f"found at      : chapter {chapter}, paragraph {paragraph} (offset {at})")
    print(f"agreement     : {ratio * 100:.1f}% over {len(rendered)} chars")

    if ratio >= 0.98:
        print("PASS: the reader and the extractor agree on this page")
        return 0
    print("FAIL: the page text drifts from the extracted text")
    for i, (a, b) in enumerate(zip(window, rendered)):
        if a != b:
            print(f"  first difference at char {i}:")
            print(f"    extracted: ...{window[max(0, i - 40):i + 40]}...")
            print(f"    rendered : ...{rendered[max(0, i - 40):i + 40]}...")
            break
    return 1


if __name__ == "__main__":
    sys.exit(main())
