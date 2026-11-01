import zipfile

import pytest

import epub_text

CONTAINER = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
"""

OPF = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>A Very Short Book</dc:title>
    <dc:creator>Test Author</dc:creator>
    <dc:language>es-MX</dc:language>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine toc="ncx">
    <itemref idref="nav"/>
    <itemref idref="ch1"/>
    <itemref idref="ch2"/>
  </spine>
</package>
"""

# The nav document is deliberately listed in the spine as well: real books do
# this, and its link text must not leak in as a chapter.
NAV = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
  <head><title>Contents</title></head>
  <body>
    <nav epub:type="toc">
      <ol>
        <li><a href="ch1.xhtml">The Beginning</a></li>
        <li><a href="ch2.xhtml#start">The End</a></li>
      </ol>
    </nav>
  </body>
</html>
"""

# Titles here disagree with the nav on purpose: EPUB 3 nav is authoritative.
NCX = """<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
  <navMap>
    <navPoint id="p1" playOrder="1">
      <navLabel><text>Wrong Title One</text></navLabel>
      <content src="ch1.xhtml"/>
    </navPoint>
    <navPoint id="p2" playOrder="2">
      <navLabel><text>Wrong Title Two</text></navLabel>
      <content src="ch2.xhtml"/>
    </navPoint>
  </navMap>
</ncx>
"""

CH1 = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
  <head>
    <title>Ignored Heading</title>
    <style>p { color: red; }</style>
  </head>
  <body>
    <h1>Chapter One</h1>
    <p>Tom &amp; Jerry <em>were</em> here.</p>
    <script>var notText = "script body must not appear";</script>
    <p>   spaced
       out   </p>
    <p>   </p>
  </body>
</html>
"""

CH2 = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
  <body><p>Last line.</p></body>
</html>
"""


def build_epub(path):
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr("META-INF/container.xml", CONTAINER)
        archive.writestr("OEBPS/content.opf", OPF)
        archive.writestr("OEBPS/nav.xhtml", NAV)
        archive.writestr("OEBPS/toc.ncx", NCX)
        archive.writestr("OEBPS/ch1.xhtml", CH1)
        archive.writestr("OEBPS/ch2.xhtml", CH2)
    return path


@pytest.fixture
def book(tmp_path):
    return epub_text.read_epub(str(build_epub(tmp_path / "book.epub")))


def test_metadata(book):
    assert book["title"] == "A Very Short Book"
    assert book["author"] == "Test Author"


def test_language_keeps_only_the_primary_subtag(book):
    # dc:language is BCP-47; "es-MX" must select a Spanish voice, not a region.
    assert book["language"] == "es"


def test_spine_order_and_titles(book):
    assert [chapter["index"] for chapter in book["chapters"]] == [0, 1]
    assert [chapter["title"] for chapter in book["chapters"]] == [
        "The Beginning",
        "The End",
    ]


def test_nav_document_is_skipped(book):
    texts = [p for chapter in book["chapters"] for p in chapter["paragraphs"]]
    assert "Contents" not in texts
    joined = " ".join(texts)
    assert "The Beginning" not in joined


def test_paragraphs_are_clean_and_ordered(book):
    assert book["chapters"][0]["paragraphs"] == [
        "Chapter One",
        "Tom & Jerry were here.",
        "spaced out",
    ]
    assert book["chapters"][1]["paragraphs"] == ["Last line."]


def test_script_and_style_bodies_are_not_text(book):
    joined = " ".join(p for chapter in book["chapters"] for p in chapter["paragraphs"])
    assert "script body must not appear" not in joined
    assert "color: red" not in joined


def test_title_falls_back_to_chapter_number(tmp_path):
    # Same book with the nav document removed from the manifest and the spine,
    # which leaves no TOC to resolve titles from.
    with zipfile.ZipFile(tmp_path / "untitled.epub", "w") as archive:
        archive.writestr("META-INF/container.xml", CONTAINER)
        archive.writestr(
            "OEBPS/content.opf",
            OPF.replace('toc="ncx"', "")
            .replace(
                '    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>\n',
                "",
            )
            .replace('    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>\n', "")
            .replace('    <itemref idref="nav"/>\n', ""),
        )
        archive.writestr("OEBPS/ch1.xhtml", CH1)
        archive.writestr("OEBPS/ch2.xhtml", CH2)
    result = epub_text.read_epub(str(tmp_path / "untitled.epub"))
    assert [chapter["title"] for chapter in result["chapters"]] == [
        "Chapter 1",
        "Chapter 2",
    ]


def test_missing_container_fails_loudly(tmp_path):
    bad = tmp_path / "broken.epub"
    with zipfile.ZipFile(bad, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
    with pytest.raises(epub_text.EpubError, match="container.xml"):
        epub_text.read_epub(str(bad))


def test_not_a_zip_fails_loudly(tmp_path):
    bad = tmp_path / "not-a-book.epub"
    bad.write_bytes(b"plain text, not a zip")
    with pytest.raises(epub_text.EpubError, match="not a readable ZIP"):
        epub_text.read_epub(str(bad))
