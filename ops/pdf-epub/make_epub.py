#!/usr/bin/env python3
"""Rebuild a clean EPUB 3 from the Ghostscript text layer of a PDF.

Input is the per-page XML produced by Ghostscript's txtwrite device in
TextFormat=0 mode, which keeps character bounding boxes (needed to tell
paragraph starts from wrapped lines):

    gs -q -sDEVICE=txtwrite -dTextFormat=0 -o pages/p%03d.xml book.pdf

Output is a self-contained EPUB 3: mimetype, container.xml, OPF, nav
document, one stylesheet, the supplied cover image and one XHTML file per
chapter. Only the Python standard library is used.

Layout heuristics (all derived from the PDF geometry, not from guessing):
  * a blank line between visual lines separates paragraphs;
  * a first-line indent (x0 to the right of the body edge) starts one too,
    as does a line that stops well before the right margin;
  * all-caps, isolated, left-aligned blocks are section headings; directly
    after a "CADENA n" heading they are the chapter's speaker/subtitle;
  * "***" is a scene break;
  * end-of-line hyphens are kept, because in this text layer they only
    occur inside real compounds (Erde-Tyrene, Ur-Didacta, Guerrero-Servidor).
"""

from __future__ import annotations

import argparse
import html
import os
import re
import sys
import unicodedata
import uuid
import zipfile
from datetime import datetime, timezone

# A horizontal gap (PDF points) that separates independent runs of text on
# the same baseline, e.g. a right-aligned signature after a paragraph.
SEGMENT_GAP = 30.0
# Extra leading (points) that marks a blank line between visual lines.
# Normal leading in this PDF is 15-16pt; a blank line adds ~7-8pt.
PARAGRAPH_GAP = 18.0
# A line ending this far from the right margin ended a paragraph.
SHORT_LINE = 6.0

SPAN_RE = re.compile(
    r'<span bbox="([0-9.]+) ([0-9.]+) ([0-9.]+) ([0-9.]+)"'
    r' font="([^"]+)" size="([0-9.]+)">(.*?)</span>',
    re.S,
)
CHAR_RE = re.compile(r'c="(.*?)"')
SCENE_RE = re.compile(r"^\*(?:\s*\*){2,}$")
CHAPTER_RE = re.compile(r"^CADENA\s+([0-9]+)$")
PAGE_NUMBER_RE = re.compile(r"^(?:\d{1,4}|[ivxlcdm]{1,7})$", re.I)
TOC_LINE_RE = re.compile(r"\.{5,}\s*\d+\s*$")


class Line:
    __slots__ = ("page", "y", "x0", "x1", "size", "runs", "text")

    def __init__(self, page, y, x0, x1, size, runs):
        self.page = page
        self.y = y
        self.x0 = x0
        self.x1 = x1
        self.size = size
        self.runs = runs
        self.text = "".join(t for t, _ in runs)


class Block:
    __slots__ = ("kind", "text", "runs", "page", "number", "subtitle")

    def __init__(self, kind, text="", runs=None, page=0, number=None, subtitle=None):
        self.kind = kind
        self.text = text
        self.runs = runs or []
        self.page = page
        self.number = number
        self.subtitle = subtitle

    def __repr__(self):
        return f"<{self.kind} p{self.page} {self.text[:40]!r}>"


def clean(text: str) -> str:
    text = unicodedata.normalize("NFC", text)
    return re.sub(r"\s+", " ", text).strip()


# --------------------------------------------------------------------------
# Extraction
# --------------------------------------------------------------------------


def parse_page(path: str, page_no: int):
    """Return the visual lines (with runs) of one txtwrite XML page."""
    with open(path, encoding="utf-8", errors="replace") as fh:
        src = fh.read()

    spans = []
    for x0, _y0, x1, y1, font, size, body in SPAN_RE.findall(src):
        text = "".join(html.unescape(c) for c in CHAR_RE.findall(body))
        if not text:
            continue
        spans.append(
            (
                float(y1),
                float(x0),
                float(x1),
                float(size),
                text,
                "Italic" in font,
            )
        )

    # Group spans by baseline; Ghostscript may drift a few tenths of a point.
    spans.sort(key=lambda s: (s[0], s[1]))
    groups = []
    for span in spans:
        if groups and abs(span[0] - groups[-1][0]) <= 2.0:
            groups[-1][1].append(span)
        else:
            groups.append([span[0], [span]])

    lines = []
    for y, group in groups:
        group.sort(key=lambda s: s[1])
        segments, current, last_x1 = [], [], None
        for span in group:
            if last_x1 is not None and span[1] - last_x1 > SEGMENT_GAP:
                segments.append(current)
                current = []
            current.append(span)
            last_x1 = span[2] if last_x1 is None else max(last_x1, span[2])
        if current:
            segments.append(current)

        for segment in segments:
            runs = []
            prev_x1 = None
            for _y, x0, x1, _size, text, italic in segment:
                if (
                    prev_x1 is not None
                    and x0 - prev_x1 > 2.5
                    and runs
                    and runs[-1][0]
                    and not runs[-1][0][-1].isspace()
                    and text
                    and not text[0].isspace()
                ):
                    # Ghostscript sometimes drops the space before a run
                    # typeset with another font; the gap tells us it was there.
                    runs[-1] = (runs[-1][0] + " ", runs[-1][1])
                if runs and runs[-1][1] == italic:
                    runs[-1] = (runs[-1][0] + text, italic)
                else:
                    runs.append((text, italic))
                prev_x1 = x1
            if not runs:
                continue
            items = []
            for text, italic in runs:
                text = re.sub(r"\s+", " ", unicodedata.normalize("NFC", text))
                if not text:
                    continue
                if items and items[-1][1] == italic:
                    items[-1] = (items[-1][0] + text, italic)
                else:
                    items.append((text, italic))
            if not items:
                continue
            items[0] = (items[0][0].lstrip(), items[0][1])
            items[-1] = (items[-1][0].rstrip(), items[-1][1])
            items = [it for it in items if it[0]]
            text = clean("".join(t for t, _ in items))
            if not text:
                continue
            lines.append(
                Line(
                    page_no,
                    y,
                    min(s[1] for s in segment),
                    max(s[2] for s in segment),
                    max(s[3] for s in segment),
                    items,
                )
            )
    lines.sort(key=lambda l: (l.y, l.x0))
    return lines


# --------------------------------------------------------------------------
# Classification helpers
# --------------------------------------------------------------------------


def is_caps(text: str) -> bool:
    letters = [c for c in text if c.isalpha()]
    if len(letters) < 3:
        return False
    return sum(1 for c in letters if c.isupper()) / len(letters) >= 0.9


def is_heading_candidate(text: str) -> bool:
    """All-caps, no internal sentence punctuation, plausible heading length."""
    if not is_caps(text) or len(text) > 65:
        return False
    if text[0] in "\u00a1\u00bf\"'\u00ab\u2014-":
        return False
    if text[-1] in ",;:(":
        return False
    if re.search(r"[.!?;:]", text[:-1]):
        return False
    return True


def page_metrics(lines):
    """Body left edge and right margin of one page."""
    body = [l for l in lines if len(l.text) >= 15 and l.size < 14] or lines
    # Wrapped lines sit on the text block's left edge; first lines are indented.
    body_x = min(l.x0 for l in body)
    right = max((l.x1 for l in body), default=384.0)
    return body_x, right


# --------------------------------------------------------------------------
# Block building
# --------------------------------------------------------------------------


def build_blocks(page_lines, stats):
    blocks = []
    current = None
    current_page = 0
    last_line = None
    prev_was_heading = True
    expect_subtitle = False

    def flush():
        nonlocal current
        if current:
            text = clean("".join(t for t, _ in current))
            if text:
                blocks.append(Block("p", text, merge_runs(current), current_page))
        current = None

    by_page = {}
    for line in page_lines:
        by_page.setdefault(line.page, []).append(line)

    for page_no in sorted(by_page):
        lines = by_page[page_no]
        body_x, right = page_metrics(lines)
        prev_y = None
        i = 0
        while i < len(lines):
            line = lines[i]
            text = line.text
            gap = None if prev_y is None else line.y - prev_y
            prev_y = line.y
            at_page_top = i == 0
            blank_before = at_page_top or (gap is not None and gap > PARAGRAPH_GAP)

            if SCENE_RE.match(text):
                flush()
                blocks.append(Block("scene", text, page=page_no))
                prev_was_heading = True
                expect_subtitle = False
                i += 1
                continue

            chapter = CHAPTER_RE.match(text)
            if chapter and line.size >= 14:
                flush()
                blocks.append(
                    Block("chapter", text, page=page_no, number=int(chapter.group(1)))
                )
                prev_was_heading = True
                expect_subtitle = True
                last_line = line
                i += 1
                continue

            # Chapter subtitle: the first all-caps block after "CADENA n".
            if (
                expect_subtitle
                and is_caps(text)
                and len(text) <= 80
                and not text.startswith("[")
            ):
                flush()
                subtitle = [text]
                j = i + 1
                while j < len(lines):
                    nxt = lines[j]
                    if nxt.y - lines[j - 1].y > PARAGRAPH_GAP:
                        break
                    if not is_heading_candidate(nxt.text):
                        break
                    subtitle.append(nxt.text)
                    j += 1
                blocks.append(Block("subtitle", " ".join(subtitle), page=page_no))
                expect_subtitle = False
                prev_was_heading = True
                prev_y = lines[j - 1].y
                last_line = lines[j - 1]
                i = j
                continue
            if expect_subtitle:
                expect_subtitle = False

            # Section heading: isolated, left-aligned all-caps block.
            if (
                is_heading_candidate(text)
                and blank_before
                and line.x0 <= body_x + 2.5
                and followed_by_body(lines, i)
            ):
                flush()
                heading = [text]
                j = i + 1
                while j < len(lines):
                    nxt = lines[j]
                    if nxt.y - lines[j - 1].y > PARAGRAPH_GAP:
                        break
                    if not is_heading_candidate(nxt.text):
                        break
                    heading.append(nxt.text)
                    j += 1
                blocks.append(Block("heading", " ".join(heading), page=page_no))
                prev_was_heading = True
                prev_y = lines[j - 1].y
                last_line = lines[j - 1]
                i = j
                continue

            # Ordinary text line.
            new_para = True
            if current is not None and not prev_was_heading:
                centred = last_line is not None and last_line.x0 > body_x + 20
                prev_end = last_line.text.rstrip() if last_line is not None else ""
                if gap is not None and gap > PARAGRAPH_GAP:
                    new_para = True
                elif prev_end.endswith((",", ";")) and gap is not None:
                    # A wrapped line cannot end a paragraph on a comma or
                    # semicolon: the PDF inserted a hard break there.
                    new_para = False
                elif last_line is not None and last_line.page != line.page:
                    if centred:
                        new_para = True
                    else:
                        new_para = (
                            line.x0 > body_x + 1.5
                            or last_line.x1 < right - SHORT_LINE
                        )
                elif centred:
                    # Centred/right-aligned blocks (dedications, signatures)
                    # are short by construction; only blank lines split them.
                    new_para = False
                elif last_line is not None:
                    new_para = (
                        last_line.x1 < right - SHORT_LINE
                        or (
                            line.x0 > last_line.x0 + 1.5
                            and last_line.x0 <= body_x + 1.5
                        )
                    )
                else:
                    new_para = False

            if new_para:
                flush()
                current_page = page_no
                current = list(line.runs)
            else:
                prev_text = current[-1][0].rstrip()
                next_text = line.runs[0][0] if line.runs else ""
                # Keep the hyphen: in this text layer it belongs to a real
                # compound word, never to a line-break hyphenation. Em dashes
                # are set tight on both sides in Spanish.
                if prev_text.endswith("-") and not prev_text.endswith("\u2014-"):
                    stats["hyphen_joins"] = stats.get("hyphen_joins", 0) + 1
                elif prev_text.endswith("\u2014") or next_text.startswith("\u2014"):
                    stats["dash_joins"] = stats.get("dash_joins", 0) + 1
                else:
                    current.append((" ", current[-1][1]))
                current.extend(line.runs)

            prev_was_heading = False
            last_line = line
            i += 1

    flush()
    return blocks


def followed_by_body(lines, idx):
    """True when a heading candidate is followed by body text."""
    if idx + 1 >= len(lines):
        return False
    nxt = lines[idx + 1]
    if CHAPTER_RE.match(nxt.text) or SCENE_RE.match(nxt.text):
        return False
    if is_heading_candidate(nxt.text):
        return True  # part of a multi-line heading
    return len(nxt.text) > 25


def merge_runs(runs):
    out = []
    for text, italic in runs:
        text = re.sub(r"\s+", " ", text)
        if not text:
            continue
        if out and out[-1][1] == italic:
            out[-1] = (out[-1][0] + text, italic)
        else:
            out.append((text, italic))
    if not out:
        return []
    out[0] = (out[0][0].lstrip(), out[0][1])
    out[-1] = (out[-1][0].rstrip(), out[-1][1])
    out = [r for r in out if r[0]]
    # A single stray italic character is extraction noise, not emphasis.
    return [(t, italic and len(t.strip()) > 1) for t, italic in out]


# --------------------------------------------------------------------------
# Documents
# --------------------------------------------------------------------------

FRONT_TITLES = {
    "AGRADECIMIENTOS": ("acknowledgments", "Agradecimientos"),
    "SOBRE EL TRADUCTOR": ("translator", "Sobre el traductor"),
    "CIONI EN TREVELYAN": ("foreword", "CIONI en Trevelyan"),
    "SOBRE EL AUTOR": ("about", "Sobre el autor"),
}


def split_documents(blocks, last_page, stats):
    docs = []
    current = None

    # Pages that are front-matter furniture: the DRM notice and the printed
    # table of contents (recognised by their dot leaders).
    toc_pages = set()
    for block in blocks:
        if TOC_LINE_RE.search(block.text):
            toc_pages.add(block.page)
    legal_pages = {
        block.page
        for block in blocks
        if "proporcionado a usted este libro" in block.text
    }

    def new_doc(doc_id, title, subtitle=None):
        nonlocal current
        current = {"id": doc_id, "title": title, "subtitle": subtitle, "blocks": []}
        docs.append(current)
        return current

    for block in blocks:
        text = block.text

        if block.page in toc_pages or block.page in legal_pages:
            if block.page in toc_pages:
                stats["skipped_toc_chars"] += len(text)
            else:
                stats["skipped_legal_chars"] += len(text)
            continue

        if block.kind == "chapter":
            new_doc(f"chapter-{block.number:02d}", f"CADENA {block.number}")
            continue
        if block.kind == "subtitle" and current and current["id"].startswith("chapter-"):
            current["subtitle"] = text
            continue
        if text in FRONT_TITLES and len(text) < 40:
            doc_id, title = FRONT_TITLES[text]
            new_doc(doc_id, title)
            continue
        if text.startswith("Novelas de la serie Halo"):
            new_doc("backlist", "Otras novelas de Halo")
            current["blocks"].append(block)
            continue
        if text.startswith("Para mi hijo, Erik"):
            new_doc("dedication", "Dedicatoria")
            current["blocks"].append(block)
            continue
        if block.page == last_page and not (
            current and current["id"].startswith("chapter-")
        ):
            if not current or current["id"] != "colophon":
                new_doc("colophon", "Créditos")
            current["blocks"].append(block)
            continue

        if current is None:
            continue  # unmapped front matter (legal page, TOC)
        current["blocks"].append(block)

    clean_docs = []
    for doc in docs:
        body = list(doc["blocks"])
        while body and body[0].kind == "scene":
            body.pop(0)
        while body and body[-1].kind == "scene":
            body.pop()
        doc["blocks"] = body
        if body:
            clean_docs.append(doc)
    return clean_docs


# --------------------------------------------------------------------------
# Rendering
# --------------------------------------------------------------------------

CSS = """\
@charset "utf-8";
html { font-size: 100%; }
body {
  font-family: "Cambria", "Georgia", serif;
  line-height: 1.5;
  margin: 0 5%;
  text-align: justify;
  hyphens: auto;
  -epub-hyphens: auto;
}
h1 {
  font-size: 1.5em;
  font-weight: bold;
  text-align: center;
  margin: 2em 0 0.2em;
  page-break-before: always;
  line-height: 1.3;
}
h1 .kicker { display: block; letter-spacing: 0.12em; font-size: 0.8em; }
h1 .speaker {
  display: block;
  font-weight: normal;
  font-size: 0.85em;
  letter-spacing: 0.05em;
  margin-top: 0.4em;
}
h2 {
  font-size: 1em;
  font-weight: bold;
  text-align: center;
  letter-spacing: 0.08em;
  margin: 2em 0 1em;
  page-break-after: avoid;
}
p { margin: 0; text-indent: 1.2em; orphans: 2; widows: 2; }
p.first, h1 + p, h2 + p { text-indent: 0; }
p.scene { text-align: center; text-indent: 0; margin: 1.2em 0; letter-spacing: 0.4em; }
p.note { font-style: italic; font-size: 0.92em; margin: 1em 0; text-indent: 0; }
p.caps { margin: 1em 0; text-indent: 0; }
p.signature { text-align: right; text-indent: 0; margin: 0.5em 0 1em; }
em { font-style: italic; }
.cover { margin: 0; padding: 0; text-align: center; }
.cover img { max-width: 100%; max-height: 100%; }
.titlepage { text-align: center; margin-top: 25%; }
.titlepage .book { font-size: 2em; font-weight: bold; letter-spacing: 0.08em; }
.titlepage .author { font-size: 1.3em; margin-top: 1.5em; }
.titlepage .series { margin-top: 3em; font-size: 0.95em; font-style: italic; }
"""

XHTML_HEAD = """\
<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="es" lang="es">
<head>
  <meta charset="utf-8"/>
  <title>{title}</title>
  <link rel="stylesheet" type="text/css" href="../styles/style.css"/>
</head>
<body>
"""


def esc(text: str) -> str:
    return html.escape(text, quote=False)


def render_runs(runs) -> str:
    out = []
    for text, italic in runs:
        out.append(f"<em>{esc(text)}</em>" if italic else esc(text))
    return "".join(out)


def render_doc(doc) -> str:
    title = doc["title"]
    if doc["subtitle"]:
        title = f"{title}. {doc['subtitle']}"
    parts = [XHTML_HEAD.format(title=esc(title))]

    if doc["id"].startswith("chapter-"):
        parts.append(f'<h1><span class="kicker">{esc(doc["title"])}</span>')
        if doc["subtitle"]:
            parts.append(f'<span class="speaker">{esc(doc["subtitle"])}</span>')
        parts.append("</h1>\n")
    else:
        parts.append(f"<h1>{esc(doc['title'])}</h1>\n")

    after_heading = True
    for block in doc["blocks"]:
        if block.kind == "scene":
            parts.append('<p class="scene">* * *</p>\n')
            after_heading = True
        elif block.kind == "heading":
            parts.append(f"<h2>{esc(block.text)}</h2>\n")
            after_heading = True
        elif block.kind == "subtitle":
            parts.append(f'<p class="subtitle">{esc(block.text)}</p>\n')
            after_heading = True
        else:
            classes = []
            if after_heading:
                classes.append("first")
            if block.text.startswith("[TT") or block.text.startswith("(TT"):
                classes.append("note")
            elif is_caps(block.text) and block.text == block.text.upper():
                classes.append("caps")
            elif block.text.startswith("\u2014") and len(block.text) < 30:
                classes.append("signature")
            css = f' class="{" ".join(classes)}"' if classes else ""
            parts.append(f"<p{css}>{render_runs(block.runs)}</p>\n")
            after_heading = False

    parts.append("</body>\n</html>\n")
    return "".join(parts)


def render_cover(title) -> str:
    return (
        XHTML_HEAD.format(title="Portada")
        + '<div class="cover" epub:type="cover">'
        + f'<img src="../images/cover.jpg" alt="{esc(title)}"/>'
        + "</div>\n</body>\n</html>\n"
    )


def render_titlepage(meta) -> str:
    return (
        XHTML_HEAD.format(title="Portada interior")
        + '<div class="titlepage">'
        + f'<p class="book">{esc(meta["title"])}</p>'
        + f'<p class="author">{esc(meta["author"])}</p>'
        + f'<p class="series">{esc(meta["series"])} #{meta["index"]}</p>'
        + "</div>\n</body>\n</html>\n"
    )


def render_nav(docs, title) -> str:
    items = []
    for doc in docs:
        label = doc["title"]
        if doc["subtitle"]:
            label = f'{label} \u2014 {doc["subtitle"]}'
        items.append(
            f'      <li><a href="text/{doc["id"]}.xhtml">{esc(label)}</a></li>'
        )
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!DOCTYPE html>\n"
        '<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="es" lang="es">\n'
        '<head><meta charset="utf-8"/><title>Índice</title>'
        '<link rel="stylesheet" type="text/css" href="styles/style.css"/></head>\n'
        "<body>\n<nav epub:type=\"toc\" id=\"toc\">\n"
        f"    <h1>{esc(title)}</h1>\n    <ol>\n"
        + "\n".join(items)
        + "\n    </ol>\n</nav>\n</body>\n</html>\n"
    )


CONTAINER = """\
<?xml version="1.0" encoding="utf-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
"""


def build_opf(rendered, meta, modified) -> str:
    manifest = [
        '    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>',
        '    <item id="css" href="styles/style.css" media-type="text/css"/>',
        '    <item id="cover-image" href="images/cover.jpg" media-type="image/jpeg" properties="cover-image"/>',
    ]
    spine = []
    for doc_id, _body in rendered:
        manifest.append(
            f'    <item id="{doc_id}" href="text/{doc_id}.xhtml" media-type="application/xhtml+xml"/>'
        )
        spine.append(f'    <itemref idref="{doc_id}"/>')

    return f"""\
<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid" xml:lang="es">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="bookid">{meta['uuid']}</dc:identifier>
    <dc:title>{esc(meta['title'])}</dc:title>
    <dc:creator id="author">{esc(meta['author'])}</dc:creator>
    <meta refines="#author" property="role" scheme="marc:relators">aut</meta>
    <dc:language>{meta['language']}</dc:language>
    <dc:source>{esc(meta['source'])}</dc:source>
    <meta property="dcterms:modified">{modified}</meta>
    <meta name="cover" content="cover-image"/>
    <meta property="belongs-to-collection" id="series">{esc(meta['series'])}</meta>
    <meta refines="#series" property="collection-type">series</meta>
    <meta refines="#series" property="group-position">{meta['index']}</meta>
  </metadata>
  <manifest>
{chr(10).join(manifest)}
  </manifest>
  <spine>
{chr(10).join(spine)}
  </spine>
  <guide>
    <reference type="cover" title="Portada" href="text/cover.xhtml"/>
  </guide>
</package>
"""


def write_epub(path, rendered, meta, cover_path, modified):
    nav_docs = [d for d in meta["nav_docs"]]
    with zipfile.ZipFile(path, "w") as zf:
        info = zipfile.ZipInfo("mimetype")
        info.compress_type = zipfile.ZIP_STORED
        info.external_attr = 0o644 << 16
        zf.writestr(info, "application/epub+zip")
        zf.writestr("META-INF/container.xml", CONTAINER, zipfile.ZIP_DEFLATED)
        zf.writestr("OEBPS/content.opf", build_opf(rendered, meta, modified), zipfile.ZIP_DEFLATED)
        zf.writestr("OEBPS/nav.xhtml", render_nav(nav_docs, meta["title"]), zipfile.ZIP_DEFLATED)
        zf.writestr("OEBPS/styles/style.css", CSS, zipfile.ZIP_DEFLATED)
        with open(cover_path, "rb") as fh:
            zf.writestr("OEBPS/images/cover.jpg", fh.read(), zipfile.ZIP_DEFLATED)
        for doc_id, body in rendered:
            zf.writestr(f"OEBPS/text/{doc_id}.xhtml", body, zipfile.ZIP_DEFLATED)


# --------------------------------------------------------------------------
# Main
# --------------------------------------------------------------------------


def main(argv=None):
    ap = argparse.ArgumentParser(description="Build an EPUB 3 from txtwrite XML pages.")
    ap.add_argument("--pages", required=True, help="directory of p%03d.xml files")
    ap.add_argument("--cover", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--title", default="Halo Silentium")
    ap.add_argument("--author", default="Greg Bear")
    ap.add_argument("--series", default="Halo - Forerunner")
    ap.add_argument("--index", default="3")
    ap.add_argument("--language", default="es")
    args = ap.parse_args(argv)

    names = [f for f in os.listdir(args.pages) if re.fullmatch(r"p\d+\.xml", f)]
    names.sort(key=lambda f: int(re.search(r"\d+", f).group()))
    if not names:
        sys.exit(f"no p%03d.xml files in {args.pages}")

    page_lines = []
    for page_no, name in enumerate(names, 1):
        page_lines.extend(parse_page(os.path.join(args.pages, name), page_no))

    stats = {"chapters": 0, "skipped_legal_chars": 0, "skipped_toc_chars": 0,
             "hyphen_joins": 0, "headers_removed": 0, "page_numbers_removed": 0}

    blocks = build_blocks(page_lines, stats)
    blocks, header_chars = strip_running_headers(blocks, stats)
    docs = split_documents(blocks, len(names), stats)

    # Bare page numbers must never reach the book.
    for doc in docs:
        kept = []
        for block in doc["blocks"]:
            if block.kind == "p" and PAGE_NUMBER_RE.match(block.text.strip()):
                stats["page_numbers_removed"] += 1
                continue
            kept.append(block)
        doc["blocks"] = kept

    meta = {
        "uuid": f"urn:uuid:{uuid.uuid5(uuid.NAMESPACE_URL, 'pageturner:halo-silentium')}",
        "title": args.title,
        "author": args.author,
        "language": args.language,
        "series": args.series,
        "index": args.index,
        "source": "PDF text layer rebuilt with Ghostscript txtwrite",
        "nav_docs": docs,
    }

    rendered = []
    rendered.append(("cover", render_cover(args.title)))
    rendered.append(("titlepage", render_titlepage(meta)))
    for doc in docs:
        rendered.append((doc["id"], render_doc(doc)))

    modified = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    write_epub(args.out, rendered, meta, args.cover, modified)

    chapters = [d for d in docs if d["id"].startswith("chapter-")]
    words = sum(len(b.text.split()) for d in docs for b in d["blocks"])
    book_chars = sum(len(b.text) for d in docs for b in d["blocks"])
    total_raw = sum(len(l.text) for l in page_lines)

    print(f"pages parsed          : {len(names)}")
    print(f"chapters found        : {len(chapters)}")
    print(f"documents in spine    : {len(rendered)}")
    print(f"words in book         : {words}")
    print(f"characters in book    : {book_chars}")
    print(f"characters in PDF text: {total_raw}")
    print(f"headers removed       : {stats['headers_removed']} ({header_chars} chars)")
    print(f"page numbers removed  : {stats['page_numbers_removed']}")
    print(f"TOC boilerplate chars : {stats['skipped_toc_chars']}")
    print(f"legal notice chars    : {stats['skipped_legal_chars']}")
    print(f"hyphen line joins     : {stats['hyphen_joins']}")
    print(f"scene breaks          : {sum(1 for d in docs for b in d['blocks'] if b.kind == 'scene')}")
    for doc in docs:
        print(f"  - {doc['id']:<18} {len(doc['blocks']):>4} blocks  {doc['title']}")
    print(f"output                : {args.out} ({os.path.getsize(args.out)} bytes)")


def strip_running_headers(blocks, stats):
    """Drop short lines repeated as the first or last line of 3+ pages.

    Running headers/footers are furniture: the same short string sits at the
    top or bottom of many pages. Prose never repeats like that.
    """
    pages = {}
    for block in blocks:
        pages.setdefault(block.page, []).append(block)

    counts = {}
    for page_blocks in pages.values():
        candidates = set()
        head = page_blocks[0]
        tail = page_blocks[-1]
        if head.kind == "p" and len(head.text) < 60:
            candidates.add(head.text)
        if tail.kind == "p" and len(tail.text) < 60:
            candidates.add(tail.text)
        for text in candidates:
            counts[text] = counts.get(text, 0) + 1

    headers = {text for text, n in counts.items() if n >= 3}
    out, removed_chars = [], 0
    for block in blocks:
        if block.kind == "p" and block.text in headers:
            removed_chars += len(block.text)
            stats["headers_removed"] += 1
            continue
        out.append(block)
    return out, removed_chars


if __name__ == "__main__":
    main()
