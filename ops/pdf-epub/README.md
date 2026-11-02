# PDF to EPUB rebuild

`make_epub.py` rebuilds a readable EPUB 3 from a PDF's text layer. It was
written for *Halo: Silentium* (book 128), whose CWA auto-conversion produced
baked-in running text, no chapter structure and a broken cover.

## Why the XML extraction

Ghostscript's plain `txtwrite` output has no page breaks and loses the
horizontal positions needed to tell a paragraph start from a wrapped line.
`txtwrite` with `TextFormat=0` keeps character bounding boxes, so paragraph
indentation, right margins, blank lines and centred blocks can be measured
instead of guessed.

```sh
gs -q -dNODISPLAY -c "(book.pdf) (r) file runpdfbegin pdfpagecount = quit"
gs -q -sDEVICE=txtwrite -dTextFormat=0 -o pages/p%03d.xml book.pdf
```

## Usage

```sh
python3 make_epub.py \
  --pages pages/ \
  --cover "/calibre-library/Greg Bear/Halo Silentium (128)/cover.jpg" \
  --out silentium.epub
```

Defaults match book 128 (title, author, series, index, `es`). Only the Python
standard library is required.

## Heuristics

| Signal | Meaning |
| --- | --- |
| blank line (leading gap > 18 pt) | paragraph break |
| first line indented past body edge | paragraph start |
| line ending short of right margin | paragraph end |
| line ending in `,` or `;` | hard line break inside a sentence, keep joining |
| line ending in `-` | real compound word (`Erde-Tyrene`, `Ur-Didacta`): keep the hyphen |
| line ending/starting with `—` | em dash is set tight, no space |
| isolated all-caps block | section heading, or chapter subtitle after `CADENA n` |
| `***` | scene break |

The PDF's own text layer has no soft hyphenation and no running headers or
page numbers: every hyphen at a line end belongs to a compound word, so no
hyphens are removed. The script still strips repeated first/last page lines
and bare page numbers defensively.

## Output

`mimetype` (stored, first entry), `META-INF/container.xml`, an EPUB 3 OPF with
title/author/language/series, a nav document, one stylesheet, the supplied
cover and one XHTML file per `CADENA` plus front and back matter.

The script prints a summary: chapters, words, characters in the book vs the
PDF text, skipped front matter, hyphen joins and scene breaks.
