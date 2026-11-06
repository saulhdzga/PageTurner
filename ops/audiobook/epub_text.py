"""Extract reading order, chapter titles and paragraph text from an EPUB.

Standard library only: the build image installs nothing but piper-tts.

Why hand-rolled instead of an EPUB library: we only need three things - spine
order, TOC titles and paragraph text - and every EPUB library brings a
dependency tree we would have to pin for a container build that runs
occasionally. The format quirks that actually bite are handled explicitly
below, each with a comment.
"""

from __future__ import annotations

import posixpath
import urllib.parse
import zipfile
import xml.etree.ElementTree as ET
from html.parser import HTMLParser

CONTAINER_PATH = "META-INF/container.xml"

# Media types we are willing to read text from. Anything else in the spine
# (audio, images) is not prose and is skipped rather than failing the build.
TEXT_MEDIA_TYPES = {
    "application/xhtml+xml",
    "text/html",
    "application/xml",
    "text/xml",
}

# Elements that start a new paragraph. Flushing on both open and close keeps
# nested containers in reading order: "<div>a<div>b</div></div>" must yield
# "a" then "b", which a close-only flush gets backwards.
BOUNDARY_TAGS = {
    "p", "div", "br", "hr", "li", "blockquote", "section", "article",
    "header", "footer", "aside", "main", "figure", "figcaption", "pre",
    "table", "tr", "td", "th", "dd", "dt", "body",
    "h1", "h2", "h3", "h4", "h5", "h6",
}

# Not prose: never contributes text. "head"/"title" matter because the book
# title would otherwise be prepended to the first paragraph of every file.
SKIP_TAGS = {
    "nav", "script", "style", "head", "title", "template", "svg", "math",
}


class EpubError(Exception):
    """Raised for any EPUB that cannot be read as a book."""


def _local(name: str) -> str:
    """Drop the '{namespace}' prefix from a tag or attribute name."""
    return name.rsplit("}", 1)[-1]


def _strip_namespaces(root: ET.Element) -> None:
    """Flatten namespaces in place.

    EPUB 2 and EPUB 3 disagree on prefixes and some producers omit the
    namespace entirely, so matching on local names is the only stable option.
    """
    for element in root.iter():
        element.tag = _local(element.tag)
        if element.attrib:
            flattened = {_local(k): v for k, v in element.attrib.items()}
            element.attrib.clear()
            element.attrib.update(flattened)


def _text_of(parent: ET.Element | None, tag: str) -> str:
    if parent is None:
        return ""
    found = parent.find(tag)
    if found is None or found.text is None:
        return ""
    return " ".join(found.text.split())


class _TextParser(HTMLParser):
    """Collect collapsed paragraph strings from one XHTML document."""

    def __init__(self) -> None:
        # convert_charrefs decodes &amp; &#8217; and friends into handle_data.
        super().__init__(convert_charrefs=True)
        self.paragraphs: list[str] = []
        self._buffer: list[str] = []
        self._skip_depth = 0

    def _flush(self) -> None:
        text = " ".join("".join(self._buffer).split())
        self._buffer = []
        if text:
            self.paragraphs.append(text)

    def handle_starttag(self, tag: str, attrs) -> None:
        if tag in SKIP_TAGS:
            self._skip_depth += 1
            return
        if tag in BOUNDARY_TAGS:
            self._flush()

    def handle_startendtag(self, tag: str, attrs) -> None:
        # <br/> and <hr/> are real paragraph breaks; self-closed skip tags
        # (e.g. <style/>) must not unbalance the skip counter.
        if tag in BOUNDARY_TAGS:
            self._flush()

    def handle_endtag(self, tag: str) -> None:
        if tag in SKIP_TAGS:
            if self._skip_depth > 0:
                self._skip_depth -= 1
            return
        if tag in BOUNDARY_TAGS:
            self._flush()

    def handle_data(self, data: str) -> None:
        if self._skip_depth == 0:
            self._buffer.append(data)

    def close(self) -> None:
        super().close()
        self._flush()


class _NavParser(HTMLParser):
    """Collect (href, title) pairs from EPUB 3 <nav epub:type="toc"> blocks."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.links: list[dict] = []
        self._nav_depth = 0
        self._toc_depth: int | None = None
        self._current: dict | None = None

    def handle_starttag(self, tag: str, attrs) -> None:
        attributes = dict(attrs)
        if tag == "nav":
            self._nav_depth += 1
            nav_type = attributes.get("epub:type") or attributes.get("type") or ""
            if self._toc_depth is None and "toc" in nav_type.split():
                self._toc_depth = self._nav_depth
        elif tag == "a" and self._nav_depth and self._current is None:
            href = attributes.get("href")
            if href:
                self._current = {
                    "href": href,
                    "title": "",
                    "in_toc": self._toc_depth is not None,
                }

    def handle_data(self, data: str) -> None:
        if self._current is not None:
            self._current["title"] += data

    def handle_endtag(self, tag: str) -> None:
        if tag == "a" and self._current is not None:
            self._current["title"] = " ".join(self._current["title"].split())
            self.links.append(self._current)
            self._current = None
        elif tag == "nav":
            if self._toc_depth is not None and self._nav_depth == self._toc_depth:
                self._toc_depth = None
            if self._nav_depth > 0:
                self._nav_depth -= 1


def _resolve(base_dir: str, href: str) -> str:
    """Turn an OPF/NCX href into an archive path (fragment and %20 removed)."""
    href = urllib.parse.unquote(href.split("#", 1)[0])
    if base_dir:
        href = posixpath.join(base_dir, href)
    return posixpath.normpath(href)


def _nav_titles(data: bytes, nav_path: str) -> dict[str, str]:
    parser = _NavParser()
    parser.feed(data.decode("utf-8", "replace"))
    parser.close()
    base = posixpath.dirname(nav_path)
    toc_links = [link for link in parser.links if link["in_toc"]]
    # Some books ship a nav doc without epub:type. Falling back to every link
    # only matters when no toc nav exists at all, so it cannot shadow real
    # titles in a well-formed book.
    links = toc_links or parser.links
    titles: dict[str, str] = {}
    for link in links:
        if link["title"]:
            titles.setdefault(_resolve(base, link["href"]), link["title"])
    return titles


def _ncx_titles(data: bytes, ncx_path: str) -> dict[str, str]:
    root = ET.fromstring(data)
    _strip_namespaces(root)
    base = posixpath.dirname(ncx_path)
    titles: dict[str, str] = {}
    # navPoints nest, and the order of the walk is the reading order, so a
    # setdefault() keeps the outermost (part) title over a nested (section) one.
    for nav_point in root.iter("navPoint"):
        label = nav_point.find("navLabel/text")
        content = nav_point.find("content")
        if label is None or content is None:
            continue
        title = " ".join((label.text or "").split())
        src = content.get("src")
        if title and src:
            titles.setdefault(_resolve(base, src), title)
    return titles


def _read_paragraphs(data: bytes) -> list[str]:
    parser = _TextParser()
    parser.feed(data.decode("utf-8", "replace"))
    parser.close()
    return parser.paragraphs


def read_epub(path: str) -> dict:
    """Return {'title', 'author', 'chapters': [{'index', 'title', 'paragraphs'}]}."""
    try:
        archive = zipfile.ZipFile(path)
    except (OSError, zipfile.BadZipFile) as exc:
        raise EpubError(f"{path}: not a readable ZIP/EPUB ({exc})") from exc

    with archive:
        names = set(archive.namelist())
        if CONTAINER_PATH not in names:
            raise EpubError(
                f"{path}: missing {CONTAINER_PATH}; not an EPUB 2/3 container"
            )
        container = ET.fromstring(archive.read(CONTAINER_PATH))
        _strip_namespaces(container)
        rootfile = container.find(".//rootfile")
        if rootfile is None or not rootfile.get("full-path"):
            raise EpubError(f"{path}: container.xml has no rootfile")
        opf_path = rootfile.get("full-path")
        if opf_path not in names:
            raise EpubError(f"{path}: OPF package {opf_path!r} is not in the archive")

        opf = ET.fromstring(archive.read(opf_path))
        _strip_namespaces(opf)
        base_dir = posixpath.dirname(opf_path)

        metadata = opf.find(".//metadata")
        title = _text_of(metadata, "title") or posixpath.basename(path)
        creators = []
        if metadata is not None:
            for creator in metadata.findall("creator"):
                name = " ".join((creator.text or "").split())
                if name:
                    creators.append(name)
        author = ", ".join(creators)

        # dc:language is BCP-47 ("es-MX", "en-GB") or bare ("es"). The primary
        # subtag is what selects a voice; a regional variant only picks a
        # different speaker, never a different language.
        raw_language = _text_of(metadata, "language")
        language = raw_language.split("-")[0].lower() if raw_language else "und"

        manifest: dict[str, dict] = {}
        manifest_element = opf.find(".//manifest")
        if manifest_element is None:
            raise EpubError(f"{path}: OPF has no manifest")
        for item in manifest_element.findall("item"):
            item_id = item.get("id")
            href = item.get("href")
            if not item_id or not href:
                continue
            manifest[item_id] = {
                "path": _resolve(base_dir, href),
                "media_type": (item.get("media-type") or "").strip().lower(),
                "properties": (item.get("properties") or "").split(),
            }

        spine_element = opf.find(".//spine")
        if spine_element is None:
            raise EpubError(f"{path}: OPF has no spine")
        spine_ids = [ref.get("idref") for ref in spine_element.findall("itemref")]

        titles: dict[str, str] = {}
        nav_item = next(
            (item for item in manifest.values() if "nav" in item["properties"]),
            None,
        )
        if nav_item and nav_item["path"] in names:
            titles.update(_nav_titles(archive.read(nav_item["path"]), nav_item["path"]))
        ncx_id = spine_element.get("toc")
        ncx_item = manifest.get(ncx_id) if ncx_id else None
        if ncx_item and ncx_item["path"] in names:
            for key, value in _ncx_titles(
                archive.read(ncx_item["path"]), ncx_item["path"]
            ).items():
                titles.setdefault(key, value)

        chapters: list[dict] = []
        for idref in spine_ids:
            item = manifest.get(idref)
            if item is None:
                raise EpubError(f"{path}: spine references unknown manifest id {idref!r}")
            if item["media_type"] not in TEXT_MEDIA_TYPES:
                continue
            # The nav document is often also in the spine; its link list would
            # otherwise become a chapter of stray "Chapter 1 Chapter 2 ..." text.
            if "nav" in item["properties"]:
                continue
            if item["path"] not in names:
                raise EpubError(f"{path}: spine item {item['path']!r} is not in the archive")

            paragraphs = _read_paragraphs(archive.read(item["path"]))
            if not paragraphs:
                continue
            index = len(chapters)
            chapters.append(
                {
                    "index": index,
                    # Fallback numbering is 1-based to match how chapters are
                    # named for humans; chapter 0 is "Chapter 1".
                    "title": titles.get(item["path"]) or f"Chapter {index + 1}",
                    "paragraphs": paragraphs,
                    "path": item["path"],
                }
            )

    if not chapters:
        raise EpubError(f"{path}: no readable chapters in the spine")
    return {"title": title, "author": author, "language": language, "chapters": chapters}
