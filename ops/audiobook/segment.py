"""Split paragraph text into sentences without rewriting it.

The output of this module is fed to a TTS engine and to the alignment file, so
each unit must be a verbatim slice of the input: trimming is limited to the
surrounding whitespace.

Splitting rule (deliberately conservative): a terminator ends a sentence only
when it is followed by whitespace and then a capital letter or an opening
quote. That single rule kills decimals ("3.14"), fractions of abbreviations
("e.g."), and sentence fragments that continue in lower case. Abbreviations
and initials need an extra check because they do look like "word. Space Cap".
"""

from __future__ import annotations

import re

TERMINATORS = ".!?"
CLOSERS = "\"'\u201d\u2019\u00bb\u203a)]"
OPENERS = "\"'\u201c\u2018\u00ab\u2039(["

# Matched lower-case, with and without the trailing dot. This is not meant to
# be exhaustive: it covers the titles and connectives that actually appear
# mid-sentence in prose. A missing entry only costs a wrong split, never data.
# The Spanish entries are here because the splitter is language-agnostic and
# "Sr. García empezó" or "EE. UU. firmaron" must not become two sentences.
ABBREVIATIONS = {
    "mr", "mrs", "ms", "mx", "dr", "prof", "rev", "hon", "sr", "jr", "st",
    "mt", "ft", "gen", "col", "capt", "lt", "sgt", "gov", "sen", "rep",
    "pres", "supt", "det", "insp", "no", "nos", "vol", "vols", "ch", "chap",
    "fig", "figs", "p", "pp", "cf", "al", "etc", "vs", "inc", "ltd", "co",
    "corp", "dept", "univ", "assn", "bros", "mfg", "ave", "blvd", "rd", "hwy",
    "approx", "est", "min", "max", "sec", "yr", "mo", "wk",
    "srta", "sra", "sres", "sras", "dra", "profa", "ud", "uds", "vd", "vds",
    "ee", "uu", "ej", "n", "núm", "pág", "págs", "art", "aprox",
}

_WORD_BEFORE = re.compile(r"([\w.'\u2019]*)$")


def _is_abbreviation(text: str, index: int) -> bool:
    """True when the dot at `index` closes an abbreviation or an initial."""
    match = _WORD_BEFORE.search(text[:index])
    token = (match.group(1) if match else "").strip("'\u2019")
    if not token:
        return False

    lowered = token.lower()
    if lowered in ABBREVIATIONS:
        return True

    if "." in lowered:
        parts = [part for part in lowered.split(".") if part]
        if len(parts) > 1:
            # Dotted abbreviations and acronyms: e.g, i.e, U.S.A, Ph.D.
            if all(len(part) == 1 for part in parts):
                return True
            if parts[0] in ABBREVIATIONS:
                return True

    # A single letter is an initial ("J. R. R. Tolkien"), not a sentence end.
    if len(token) == 1 and token.isalpha():
        return True
    return False


def split_sentences(paragraph: str) -> list[str]:
    """Split one paragraph into verbatim sentence units.

    A paragraph without a usable terminator is a single unit. Empty or
    whitespace-only input yields an empty list.
    """
    text = paragraph.strip()
    if not text:
        return []

    units: list[str] = []
    start = 0
    index = 0
    length = len(text)

    while index < length:
        char = text[index]
        if char not in TERMINATORS:
            index += 1
            continue

        end = index
        while end < length and text[end] in TERMINATORS:
            end += 1
        run = text[index:end]
        while end < length and text[end] in CLOSERS:
            end += 1

        # "..." and "…" are hesitation, not a sentence boundary; splitting
        # there would cut dialogue in the middle. "…" never reaches this branch
        # because it is not in TERMINATORS.
        if char == "." and len(run) > 1 and set(run) == {"."}:
            index = end
            continue

        if char == "." and _is_abbreviation(text, index):
            index = end
            continue

        following = end
        while following < length and text[following].isspace():
            following += 1
        if following >= length:
            # Terminator at the very end: no following sentence to start.
            index = end
            continue
        next_char = text[following]
        if not (next_char.isupper() or next_char in OPENERS):
            index = end
            continue

        units.append(text[start:end].strip())
        start = end
        index = end

    tail = text[start:].strip()
    if tail:
        units.append(tail)
    return [unit for unit in units if unit]


def split_chapter(paragraphs: list[str]) -> list[dict]:
    """Attach paragraph/sentence coordinates to every unit of a chapter."""
    units: list[dict] = []
    for paragraph_index, paragraph in enumerate(paragraphs):
        for sentence_index, sentence in enumerate(split_sentences(paragraph)):
            units.append(
                {
                    "paragraph": paragraph_index,
                    "sentence": sentence_index,
                    "text": sentence,
                }
            )
    return units
