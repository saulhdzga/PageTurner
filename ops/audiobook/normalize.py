"""Rewrite Spanish prose into the words a speech synthesiser should say.

The pipeline hands raw EPUB sentences to the engine, and a general TTS model is
not a rule-based reader: it says "1984" digit by digit, reads "EE. UU." as two
stray letters and turns "IV" into English "four". Converting those tokens into
Spanish words here is cheap (milliseconds, no GPU) and deterministic, which is
exactly what the voice experiments are not.

The output is for the synthesiser only. alignment.json keeps the original
sentence because the app matches Kindle page text against it byte for byte;
normalising the stored text would silently break read-along.

Spanish first. normalize() takes a language subtag and returns the text
unchanged for anything but "es": applying Spanish rules to an English book
would be worse than not normalising it at all. A new language gets its own
branch and its own tables in this module, not a flag on these rules.
"""

from __future__ import annotations

import re

# Recorded in work/source.json so --resume cannot splice WAVs made from raw
# text into a book rendered with these rules. Bump it whenever a rule changes
# the words it produces.
VERSION = 1

# ---------------------------------------------------------------- cardinals

_DIGITS = (
    "cero", "uno", "dos", "tres", "cuatro",
    "cinco", "seis", "siete", "ocho", "nueve",
)

_TEENS = {
    10: "diez", 11: "once", 12: "doce", 13: "trece", 14: "catorce",
    15: "quince", 16: "dieciséis", 17: "diecisiete", 18: "dieciocho",
    19: "diecinueve",
}

# 21-29 are one word, and four of them carry a written accent.
_TWENTIES = {
    20: "veinte", 21: "veintiuno", 22: "veintidós", 23: "veintitrés",
    24: "veinticuatro", 25: "veinticinco", 26: "veintiséis",
    27: "veintisiete", 28: "veintiocho", 29: "veintinueve",
}

_TENS = {
    30: "treinta", 40: "cuarenta", 50: "cincuenta",
    60: "sesenta", 70: "setenta", 80: "ochenta", 90: "noventa",
}

_HUNDREDS = {
    200: "doscientos", 300: "trescientos", 400: "cuatrocientos",
    500: "quinientos", 600: "seiscientos", 700: "setecientos",
    800: "ochocientos", 900: "novecientos",
}


def _under_thousand(value: int) -> str:
    """Cardinal for 0-999. The tables above are irregular, not derived."""
    if value < 10:
        return _DIGITS[value]
    if value < 30:
        return _TEENS[value] if value < 20 else _TWENTIES[value]
    if value < 100:
        tens, unit = divmod(value, 10)
        head = _TENS[tens * 10]
        return head if unit == 0 else f"{head} y {_DIGITS[unit]}"
    if value == 100:
        return "cien"
    hundreds, rest = divmod(value, 100)
    head = "ciento" if hundreds == 1 else _HUNDREDS[hundreds * 100]
    return head if rest == 0 else f"{head} {_under_thousand(rest)}"


def _apocopate(word: str) -> str:
    """Drop the final -o before "mil" and "millones": veintiuno -> veintiún.

    "veintiuno mil" is a common mistake in number normalisers; Spanish shortens
    the numeral when it is followed by a scale word.
    """
    if word.endswith("veintiuno"):
        return word[: -len("veintiuno")] + "veintiún"
    if word.endswith(" uno"):
        return word[:-len(" uno")] + " un"
    return "un" if word == "uno" else word


def _cardinal(value: int) -> str:
    """Spanish cardinal up to 999,999,999,999 (a "billón" is out of scope)."""
    if value < 0:
        return "menos " + _cardinal(-value)
    if value < 1000:
        return _under_thousand(value)
    if value < 1_000_000:
        thousands, rest = divmod(value, 1000)
        head = "mil" if thousands == 1 else _apocopate(_cardinal(thousands)) + " mil"
        return head if rest == 0 else f"{head} {_cardinal(rest)}"
    if value < 1_000_000_000_000:
        millions, rest = divmod(value, 1_000_000)
        if millions == 1:
            head = "un millón"
        else:
            head = _apocopate(_cardinal(millions)) + " millones"
        return head if rest == 0 else f"{head} {_cardinal(rest)}"
    raise ValueError("cardinal out of range")


# ----------------------------------------------------------------- ordinals

_ORDINAL_UNITS = (
    "", "primero", "segundo", "tercero", "cuarto", "quinto",
    "sexto", "séptimo", "octavo", "noveno",
)

_ORDINAL_TEENS = {
    10: "décimo", 11: "undécimo", 12: "duodécimo",
    13: "decimotercero", 14: "decimocuarto", 15: "decimoquinto",
    16: "decimosexto", 17: "decimoséptimo", 18: "decimoctavo",
    19: "decimonoveno",
}

_ORDINAL_TENS = {
    20: "vigésimo", 30: "trigésimo", 40: "cuadragésimo",
    50: "quincuagésimo", 60: "sexagésimo", 70: "septuagésimo",
    80: "octogésimo", 90: "nonagésimo",
}


def _ordinal(value: int, feminine: bool = False) -> str | None:
    """Spanish ordinal 1-99, or None when there is no common form.

    Above 99 Spanish falls back to the cardinal in ordinary prose ("el ciento
    uno"), so it is not worth inventing "centésimo primero".
    """
    if value < 1 or value > 99:
        return None
    if value < 10:
        word = _ORDINAL_UNITS[value]
    elif value < 20:
        word = _ORDINAL_TEENS[value]
    elif value in _ORDINAL_TENS:
        word = _ORDINAL_TENS[value]
    elif value < 30:
        # 21-29 are "vigésimo primero", two words; 21-29 as one word do not exist.
        word = f"vigésimo {_ORDINAL_UNITS[value - 20]}"
    else:
        tens, unit = divmod(value, 10)
        word = _ORDINAL_TENS[tens * 10]
        if unit:
            word += " " + _ORDINAL_UNITS[unit]
    if feminine:
        # Every ordinal here ends in -o in the masculine, so the -a form is
        # mechanical. The masculine apocope ("primer", "tercer") is applied by
        # the callers that know a noun follows, not here.
        word = re.sub(r"o$", "a", word)
    return word


# ------------------------------------------------------------ abbreviations

# Longest first: "Sra." must be tried before "Sr.", "EE. UU." before anything
# that could match "EE". Titles and connectives only; this is not a dictionary.
_ABBREVIATIONS: tuple[tuple[str, str], ...] = (
    (r"EE\.\s?UU\.?", "Estados Unidos"),
    (r"EEUU(?!\w)", "Estados Unidos"),
    (r"p\.\s?ej\.", "por ejemplo"),
    (r"a\.\s?C\.", "antes de Cristo"),
    (r"d\.\s?C\.", "después de Cristo"),
    (r"Srta\.", "señorita"),
    (r"Sras\.", "señoras"),
    (r"Sres\.", "señores"),
    (r"Sra\.", "señora"),
    (r"Sr\.", "señor"),
    (r"Dra\.", "doctora"),
    (r"Dr\.", "doctor"),
    (r"Profa\.", "profesora"),
    (r"Prof\.", "profesor"),
    (r"Uds\.", "ustedes"),
    (r"Ud\.", "usted"),
    (r"Vds\.", "ustedes"),
    (r"Vd\.", "usted"),
    (r"etc\.", "etcétera"),
    (r"págs\.", "páginas"),
    (r"pág\.", "página"),
    (r"núm\.", "número"),
    (r"n\.?\s?[º°]", "número"),
    (r"aprox\.", "aproximadamente"),
    (r"art\.", "artículo"),
)

_ABBREVIATION_RE = re.compile(
    r"(?<!\w)(?:" + "|".join(pattern for pattern, _ in _ABBREVIATIONS) + r")",
    re.IGNORECASE,
)


def _expand_abbreviations(text: str) -> str:
    """Replace a title or connective with the word it stands for.

    The negative lookbehind is what keeps this from rewriting the middle of a
    word; no lookahead is needed because every pattern ends in a dot or the
    ordinal marker that a word cannot continue after.
    """

    def replace(match: re.Match[str]) -> str:
        for pattern, words in _ABBREVIATIONS:
            if re.fullmatch(pattern, match.group(0), re.IGNORECASE):
                return words
        return match.group(0)  # pragma: no cover - every match is a pattern

    return _ABBREVIATION_RE.sub(replace, text)


# -------------------------------------------------------------------- dates

_MONTHS = (
    "", "enero", "febrero", "marzo", "abril", "mayo", "junio",
    "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre",
)

# ISO first: "2024-03-12" would otherwise be read as a day-month-year.
_ISO_DATE = re.compile(r"(?<!\d)(\d{4})[-/](\d{1,2})[-/](\d{1,2})(?!\d)")
_DMY_DATE = re.compile(r"(?<!\d)(\d{1,2})[/-](\d{1,2})[/-](\d{2,4})(?!\d)")
_DMY_DOTTED = re.compile(r"(?<!\d)(\d{1,2})\.(\d{1,2})\.(\d{4})(?!\d)")


def _date_words(day: int, month: int, year: int) -> str | None:
    if not (1 <= day <= 31 and 1 <= month <= 12):
        return None
    try:
        day_word = _cardinal(day)
        year_word = _cardinal(year)
    except ValueError:
        return None
    return f"{day_word} de {_MONTHS[month]} de {year_word}"


def _expand_dates(text: str) -> str:
    """Turn a numeric date into "doce de marzo de dos mil veinticuatro".

    Day and month are fixed to the Spanish dd/mm order; the dotted form is only
    accepted with a four-digit year because "2.3" is far more likely a decimal.
    """

    def iso(match: re.Match[str]) -> str:
        year, month, day = (int(part) for part in match.groups())
        return _date_words(day, month, year) or match.group(0)

    def dmy(match: re.Match[str]) -> str:
        day, month, year = (int(part) for part in match.groups())
        return _date_words(day, month, year) or match.group(0)

    text = _ISO_DATE.sub(iso, text)
    text = _DMY_DATE.sub(dmy, text)
    return _DMY_DOTTED.sub(dmy, text)


# -------------------------------------------------------------------- times

_TIME = re.compile(r"(?<![\d:])([01]?\d|2[0-3]):([0-5]\d)(?![\d:])")


def _expand_times(text: str) -> str:
    """Read "10:30" as "diez y media" and "10:35" as "diez treinta y cinco".

    :15 and :30 have idiomatic forms; everything else is hour plus minutes,
    which is how Spanish reads a timetable out loud.
    """

    def replace(match: re.Match[str]) -> str:
        hour = int(match.group(1))
        minutes = int(match.group(2))
        hour_word = _cardinal(hour)
        if minutes == 0:
            return f"{hour_word} en punto"
        if minutes == 15:
            return f"{hour_word} y cuarto"
        if minutes == 30:
            return f"{hour_word} y media"
        if minutes < 10:
            # "nueve y cinco", not "nueve cinco": a bare minute under ten
            # sounds like a code rather than a time.
            return f"{hour_word} y {_cardinal(minutes)}"
        return f"{hour_word} {_cardinal(minutes)}"

    return _TIME.sub(replace, text)


# ------------------------------------------------------------ ordinal marks

# "1.º", "1º", "2.ª", "3.er": the marker, not a sentence dot, is what makes
# this an ordinal. The lookahead keeps "1.er" from leaving a stray "r".
_DIGIT_ORDINAL = re.compile(r"(?<!\w)(\d{1,3})\s*\.?\s*(º|ª|°|er)(?!\w)", re.IGNORECASE)


def _expand_digit_ordinals(text: str) -> str:
    """Read "1.º" as "primero" and "3.er" as "tercer".

    A digit ordinal is attributive in practice ("el 1.º premio"), so the two
    Spanish ordinals that apocopate before a masculine noun are shortened;
    keeping "primero premio" would be the more visible mistake.
    """

    def replace(match: re.Match[str]) -> str:
        feminine = match.group(2) == "ª"
        word = _ordinal(int(match.group(1)), feminine)
        if word is None:
            return match.group(0)
        if not feminine:
            word = {"primero": "primer", "tercero": "tercer"}.get(word, word)
        return word

    return _DIGIT_ORDINAL.sub(replace, text)


# ------------------------------------------------------- percentages, money

_PERCENT = re.compile(r"(?<![\w.,])(\d[\d.,]*)\s*%")


def _expand_percentages(text: str) -> str:
    def replace(match: re.Match[str]) -> str:
        words = _number_to_words(match.group(1))
        return match.group(0) if words is None else f"{words} por ciento"

    return _PERCENT.sub(replace, text)


# The currency of a Spanish book is not knowable from the symbol alone, so the
# generic reading is used: $ is "dólares" (the neutral form in Spain) and a
# Latin-American edition should not be read as pesos by accident.
_CURRENCIES = {
    "$": ("dólar", "dólares"),
    "US$": ("dólar", "dólares"),
    "€": ("euro", "euros"),
    "£": ("libra", "libras"),
}
_CURRENCY_BEFORE = re.compile(r"(US\$|\$|€|£)\s?(\d[\d.,]*)")
_CURRENCY_AFTER = re.compile(r"(?<![\w.,])(\d[\d.,]*)\s?(US\$|\$|€|£)")


def _currency_words(amount: str, symbol: str) -> str | None:
    words = _number_to_words(amount)
    if words is None:
        return None
    singular, plural = _CURRENCIES[symbol]
    value = _numeric_value(amount)
    one = value == 1
    # "un euro" / "una libra": the article agrees with the currency, and the
    # apocope is the same one "mil" triggers.
    if one:
        article = "una" if symbol == "£" else "un"
        return f"{article} {singular}"
    # "un millón de euros": a whole million needs the preposition, unlike
    # "mil euros" or "quinientos euros".
    if value is not None and value >= 1_000_000 and value % 1_000_000 == 0:
        return f"{words} de {plural}"
    return f"{words} {plural}"


def _expand_currency(text: str) -> str:
    def before(match: re.Match[str]) -> str:
        return _currency_words(match.group(2), match.group(1)) or match.group(0)

    def after(match: re.Match[str]) -> str:
        return _currency_words(match.group(1), match.group(2)) or match.group(0)

    text = _CURRENCY_BEFORE.sub(before, text)
    return _CURRENCY_AFTER.sub(after, text)


# ------------------------------------------------------------------ numbers

# A thousands separator written as a non-breaking space (common in Spanish
# typesetting) is turned into a dot so the single number scanner sees "1.000".
_NBSP_THOUSANDS = re.compile(r"(?<=[0-9])[\u00a0\u202f](?=[0-9]{3}(?!\d))")

_NUMBER = re.compile(
    # Slashes and colons are boundaries the rules above already own (dates,
    # times, fractions). A number still touching one is a leftover, and reading
    # its parts as words ("treinta y dos/trece") helps nobody.
    r"(?<![\w.,/:])(?:\d{1,3}(?:[.,]\d{3})+(?:[.,]\d+)?|\d+(?:[.,]\d+)?)(?![\w/:])"
)


def _split_number(token: str) -> tuple[str, str | None] | None:
    """Split a numeric token into (integer digits, fraction digits or None).

    Both conventions are accepted because Spanish books quote foreign text:
    "1.000,50" and "1,000.50" must both read as one thousand and a half. When
    one separator is present, three trailing digits mean thousands and
    anything else means a decimal, which is the Spanish-first reading.
    """
    if "," in token and "." in token:
        decimal = "," if token.rfind(",") > token.rfind(".") else "."
        thousands = "." if decimal == "," else ","
        if token.count(decimal) != 1:
            return None
        integer, fraction = token.rsplit(decimal, 1)
        groups = integer.split(thousands)
        if not groups or any(not group.isdigit() for group in groups):
            return None
        if not (1 <= len(groups[0]) <= 3) or any(
            len(group) != 3 for group in groups[1:]
        ):
            return None
        return integer.replace(thousands, ""), fraction

    for separator in (",", "."):
        if separator not in token:
            continue
        groups = token.split(separator)
        if any(not group.isdigit() for group in groups):
            return None
        if len(groups) > 2:
            if any(len(group) != 3 for group in groups[1:]):
                return None
            return "".join(groups), None
        integer, fraction = groups
        if len(fraction) == 3 and 1 <= len(integer) <= 3 and integer != "0":
            return integer + fraction, None
        return integer, fraction
    return token, None


def _numeric_value(token: str) -> int | None:
    split = _split_number(token)
    if split is None:
        return None
    try:
        return int(split[0])
    except ValueError:
        return None


def _digits_one_by_one(digits: str) -> str:
    return " ".join(_DIGITS[int(char)] for char in digits)


def _number_to_words(token: str) -> str | None:
    """Translate one numeric token, or None when it must be left alone.

    Leading zeros are read one digit at a time ("007") and numbers too large
    for the cardinal table are left as digits instead of being guessed at.
    """
    if token.isdigit() and len(token) > 1 and token.startswith("0"):
        return _digits_one_by_one(token)

    split = _split_number(token)
    if split is None:
        return None
    integer, fraction = split
    if len(integer) > 12:
        return None
    try:
        words = _cardinal(int(integer))
    except ValueError:
        return None

    if fraction is not None and set(fraction) == {"0"}:
        # "1.000.000,00 €" is a round million; the cents are noise.
        fraction = None
    if fraction is not None:
        if len(fraction) > 1 and fraction.startswith("0"):
            # "3,05" is "tres coma cero cinco", not "tres coma cinco".
            words += " coma " + _digits_one_by_one(fraction)
        elif len(fraction) <= 3:
            words += " coma " + _cardinal(int(fraction))
        else:
            words += " coma " + _digits_one_by_one(fraction)
    return words


def _expand_numbers(text: str) -> str:
    def replace(match: re.Match[str]) -> str:
        return _number_to_words(match.group(0)) or match.group(0)

    return _NUMBER.sub(replace, text)


# ----------------------------------------------------------- Roman numerals

_ROMAN_VALUES = {"I": 1, "V": 5, "X": 10, "L": 50, "C": 100, "D": 500, "M": 1000}
_ROMAN_FORM = re.compile(
    r"^M{0,3}(?:CM|CD|D?C{0,3})(?:XC|XL|L?X{0,3})(?:IX|IV|V?I{0,3})$"
)
_ROMAN = r"[IVXLCDM]{1,10}"
# Up to this value the ordinal is the idiomatic reading; above it Spanish says
# the cardinal ("siglo IV" but "siglo XXI").
_ROMAN_ORDINAL_LIMIT = 10

# A Roman numeral is only an ordinal after these words. "libro IV" and
# "capítulo IV" are the same construction as "siglo IV".
_ORDINAL_HEADS = {
    "siglo": False, "siglos": False, "capítulo": False, "capítulos": False,
    "tomo": False, "tomos": False, "volumen": False, "volúmenes": False,
    "acto": False, "actos": False, "escena": True, "escenas": True,
    "libro": False, "libros": False, "parte": True, "partes": True,
    "papa": False,
}
_ROMAN_AFTER_HEAD = re.compile(
    r"(?<!\w)(" + "|".join(_ORDINAL_HEADS) + r")\s+(" + _ROMAN + r")(?!\w)",
    re.IGNORECASE,
)

# A name followed by a numeral is a regnal number: "Carlos V", "Isabel II",
# "Juan Pablo II". Names are at most two words, which covers the two-name
# popes without swallowing a whole noun phrase.
_REGNAL_NAME = re.compile(
    r"(?<!\w)([A-ZÁÉÍÓÚÜÑ][a-záéíóúüñ]+(?:\s+[A-ZÁÉÍÓÚÜÑ][a-záéíóúüñ]+)?)"
    r"\s+(" + _ROMAN + r")(?!\w)"
)
# "la II Guerra Mundial" is the same ordinal construction with the noun after
# the numeral, and the determiner supplies the gender ("la segunda").
_DETERMINER_ROMAN = re.compile(
    r"(?<!\w)([Ll]a|[Ee]l)\s+(" + _ROMAN + r")\s+([A-ZÁÉÍÓÚÜÑ][a-záéíóúüñ]+)(?!\w)"
)
# Only these names take a regnal numeral in Spanish prose, mapped to whether
# they are feminine. "Opción I" or "Fase II" is textually identical to "Carlos
# V", and inventing "Opción primero" is exactly the false positive this module
# must not produce. A name missing from the list is left alone: the engine's
# attempt at "IV" is a smaller error than the wrong word.
_REGNAL_NAMES = {
    # Monarchs and consorts.
    "Carlos": False, "Felipe": False, "Juan": False, "Fernando": False,
    "Alfonso": False, "Pedro": False, "Enrique": False, "Sancho": False,
    "Jaime": False, "Luis": False, "Francisco": False, "José": False,
    "Amadeo": False, "Ramiro": False, "Ordoño": False, "Fruela": False,
    "Bermudo": False, "García": False, "Rodrigo": False, "Ramón": False,
    "Isabel": True, "Juana": True, "María": True, "Urraca": True,
    "Berenguela": True, "Sancha": True, "Blanca": True, "Constanza": True,
    "Teresa": True, "Leonor": True, "Margarita": True, "Beatriz": True,
    "Victoria": True, "Cristina": True, "Luisa": True, "Ana": True,
    "Catalina": True, "Petronila": True, "Mafalda": True, "Inés": True,
    "Elvira": True, "Aldonza": True, "Estefanía": True,
    # Popes.
    "Pablo": False, "Benedicto": False, "Pío": False, "León": False,
    "Gregorio": False, "Inocencio": False, "Clemente": False,
    "Alejandro": False, "Julio": False, "Sixto": False, "Urbano": False,
    "Bonifacio": False, "Nicolás": False, "Adriano": False, "Marcelo": False,
    "Esteban": False, "Félix": False, "Víctor": False, "Calixto": False,
    "Honorio": False, "Sergio": False, "Zacarías": False, "Anastasio": False,
    "Gelasio": False, "Hilario": False, "Silverio": False, "Vigilio": False,
    "Pelagio": False, "Martín": False, "Agatón": False, "Vitaliano": False,
    "Adeodato": False, "Dámaso": False,
}


def roman_to_int(token: str) -> int | None:
    """Value of a well-formed Roman numeral, or None for "IIII" and friends."""
    if not _ROMAN_FORM.match(token):
        return None
    total = 0
    previous = 0
    for char in reversed(token):
        value = _ROMAN_VALUES[char]
        total = total - value if value < previous else total + value
        previous = max(previous, value)
    return total


def _expand_roman_numerals(text: str) -> str:
    """Turn a Roman numeral into an ordinal only where Spanish reads it as one.

    A bare "IV" is ambiguous (a regnal number, an abbreviation, a product
    name), and spelling it letter by letter is worse than leaving it: the
    engine at least tries the Latin reading. Context decides here, and the
    acronym rule later deliberately skips anything that is a valid numeral.
    """

    def after_head(match: re.Match[str]) -> str:
        head = match.group(1)
        numeral = match.group(2)
        value = roman_to_int(numeral)
        if value is None:
            return match.group(0)
        # Spanish says "siglo cuarto" but "siglo veintiuno": the ordinal
        # reading stops being idiomatic past the tenth century, and later
        # centuries are read as cardinals. The rule is shared with "capítulo"
        # and "libro" with the same reading.
        if value <= _ROMAN_ORDINAL_LIMIT:
            word = _ordinal(value, _ORDINAL_HEADS[head.lower()])
        else:
            word = _cardinal(value) if value <= 99 else None
        return match.group(0) if word is None else f"{head} {word}"

    def determiner(match: re.Match[str]) -> str:
        determiner_word, numeral, noun = match.groups()
        value = roman_to_int(numeral)
        if value is None or value > 99:
            return match.group(0)
        feminine = determiner_word.lower() == "la"
        word = _ordinal(value, feminine)
        if word is None:
            return match.group(0)
        if not feminine:
            word = {"primero": "primer", "tercero": "tercer"}.get(word, word)
        return f"{determiner_word} {word} {noun}"

    def name(match: re.Match[str]) -> str:
        person = match.group(1)
        numeral = match.group(2)
        value = roman_to_int(numeral)
        # Regnal numbers are small. A "name MCMXC" is a list or a typo, not a
        # king, and the ordinal table would fail on it anyway.
        if value is None or value > 30:
            return match.group(0)
        feminine = _REGNAL_NAMES.get(person.split()[-1])
        if feminine is None:
            return match.group(0)
        word = _ordinal(value, feminine)
        return match.group(0) if word is None else f"{person} {word}"

    text = _ROMAN_AFTER_HEAD.sub(after_head, text)
    text = _DETERMINER_ROMAN.sub(determiner, text)
    return _REGNAL_NAME.sub(name, text)


# ---------------------------------------------------------------- acronyms

# Acronyms Spanish pronounces as words are left alone: the engine already says
# "onu" and "otan". ADN, DNI, ISBN, ONG and UE are said letter by letter, so
# they are expanded into spaced capitals, which every engine reads as letters.
# The lists are the settled cases; the heuristic below covers the rest.
_WORD_READ = {
    "ONU", "OTAN", "UNESCO", "UNICEF", "ACNUR", "INTERPOL", "FIFA", "UEFA",
    "OVNI", "SIDA", "LASER", "PYME", "PSOE", "RENFE", "AVE", "IVA", "PIB",
    "UCI", "MIR", "ESO", "NASA",
}
_LETTER_READ = {
    "ADN", "DNI", "ISBN", "ONG", "UE", "FBI", "IBM", "IP", "RAE", "CEO",
    "DVD", "PDF", "CD", "TV",
}

_ACRONYM = re.compile(r"(?<![\wÁÉÍÓÚÜÑáéíóúüñ])([A-ZÁÉÍÓÚÜÑ]{2,7})(?![\w])")
_VOWELS = set("AEIOUÁÉÍÓÚÜY")
# Spanish allows only consonant + liquid at the start of a syllable.
_LEGAL_ONSETS = {
    "BL", "BR", "CL", "CR", "DR", "FL", "FR", "GL", "GR", "PL", "PR",
    "TR", "TL", "CH", "LL", "RR",
}
# A two-consonant coda only survives in loans and a few plurals.
_LEGAL_CODAS = {
    "NS", "BS", "RS", "LS", "DS", "TS", "GS", "CS", "PS", "ST", "SP", "SC",
    "XT", "NZ",
}


def _reads_as_word(token: str) -> bool:
    """True when the letters can be pronounced as Spanish syllables.

    This is a readability test, not a dictionary: it rejects clusters Spanish
    cannot pronounce (ADN, ONG, IBM) and accepts anything that scans (HALO,
    UNESCO, MIX). Being wrong towards "leave it alone" is the safe direction:
    the engine reads an unknown word far better than it reads invented
    syllable soup.
    """
    if len(token) < 2 or not any(char in _VOWELS for char in token):
        return False
    if all(char in _VOWELS for char in token):
        # OEA and UE are said letter by letter in Spanish, not as a diphthong.
        return False
    runs = [
        (match.start(), match.group())
        for match in re.finditer(r"[^AEIOUÁÉÍÓÚÜY]+", token)
    ]
    for start, run in runs:
        if len(run) >= 3:
            return False
        if len(run) == 2:
            at_start = start == 0
            at_end = start + len(run) == len(token)
            if at_start and run not in _LEGAL_ONSETS:
                return False
            if at_end and run not in _LEGAL_CODAS:
                return False
    return True


def _expand_acronyms(text: str) -> str:
    """Space out the acronyms Spanish says letter by letter.

    Only fully upper-case tokens are candidates, so "Los Ángeles" and any
    ordinary proper noun are untouched by construction. A valid Roman numeral
    is skipped here: _expand_roman_numerals had its chance and chose not to
    read it as an ordinal, and "I V" is not an improvement over "IV".
    """

    def replace(match: re.Match[str]) -> str:
        token = match.group(1)
        if token in _WORD_READ:
            return token
        if token in _LETTER_READ:
            return " ".join(token)
        # The heuristic only applies to short tokens: a six- or seven-letter
        # all-caps word is usually a shouted Spanish word ("ESPAÑA"), not an
        # acronym, and spacing it out would destroy it.
        if len(token) > 5 or roman_to_int(token) is not None:
            return token
        return token if _reads_as_word(token) else " ".join(token)

    return _ACRONYM.sub(replace, text)


# ------------------------------------------------------------------- public

_URL = re.compile(r"(?:https?://|www\.)\S+", re.IGNORECASE)


def _normalize_span(text: str) -> str:
    """Apply every rule in an order that keeps the later ones honest.

    Abbreviations and dates go first because they consume dots and slashes the
    number scanner would otherwise break apart; ordinals go before plain
    numbers because the ordinal marker is part of the token; acronyms go last
    so nothing expanded by an earlier rule can be re-read as an acronym.
    """
    text = _NBSP_THOUSANDS.sub(".", text)
    text = _expand_abbreviations(text)
    text = _expand_dates(text)
    text = _expand_times(text)
    text = _expand_digit_ordinals(text)
    text = _expand_percentages(text)
    text = _expand_currency(text)
    text = _expand_numbers(text)
    text = _expand_roman_numerals(text)
    return _expand_acronyms(text)


def normalize(text: str, language: str = "es") -> str:
    """Return `text` as words for the synthesiser, in Spanish.

    Anything other than Spanish is returned untouched: the rule tables and the
    number grammar are Spanish, and a half-applied English normalisation is
    worse than showing the engine the original text. Callers must keep the
    original for storage.
    """
    primary = re.split(r"[-_]", language or "", maxsplit=1)[0].lower()
    if primary != "es":
        return text

    # A URL is not prose: "ejemplo.com/2024/03" must survive intact.
    pieces: list[str] = []
    last = 0
    for match in _URL.finditer(text):
        pieces.append(_normalize_span(text[last:match.start()]))
        pieces.append(match.group(0))
        last = match.end()
    pieces.append(_normalize_span(text[last:]))
    return "".join(pieces)
