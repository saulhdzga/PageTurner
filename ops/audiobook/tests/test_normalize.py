"""Rules and false-positive guards for the Spanish speech normaliser.

Every case is a sentence fragment a real EPUB produces. The false-positive
group matters as much as the rules: a normaliser that mangles proper nouns is
worse than one that reads a number as digits.
"""

import normalize


def spoken(text, language="es"):
    return normalize.normalize(text, language)


# --------------------------------------------------------------- cardinals

def test_cardinal_units_and_tens():
    assert spoken("25") == "veinticinco"
    assert spoken("31") == "treinta y uno"
    assert spoken("99") == "noventa y nueve"


def test_cardinal_hundreds():
    assert spoken("100") == "cien"
    assert spoken("101") == "ciento uno"
    assert spoken("500") == "quinientos"
    assert spoken("747") == "setecientos cuarenta y siete"


def test_cardinal_scales_apocopate_before_mil_and_millones():
    assert spoken("1.000") == "mil"
    assert spoken("21.000") == "veintiún mil"
    assert spoken("1.000.000") == "un millón"
    assert spoken("2.000.000") == "dos millones"
    assert spoken("2.500.000.000") == "dos mil quinientos millones"


def test_year_is_read_as_a_cardinal():
    assert spoken("Nació en 1984.") == "Nació en mil novecientos ochenta y cuatro."


def test_round_year_is_mil_not_a_decimal():
    # The acceptance names this case: "1.000" is a year and a quantity, and
    # both read as "mil", never as "uno coma cero cero cero".
    assert spoken("El año 1.000 fue duro.") == "El año mil fue duro."


# ---------------------------------------------------------------- ordinals

def test_digit_ordinals():
    assert spoken("el 1.º premio") == "el primer premio"
    assert spoken("la 2.ª vez") == "la segunda vez"
    assert spoken("el 3.er puesto") == "el tercer puesto"
    assert spoken("el 4.º piso") == "el cuarto piso"


def test_ordinal_above_twenty():
    assert spoken("el 21.º") == "el vigésimo primero"


# ------------------------------------------------- decimals and separators

def test_spanish_decimal():
    assert spoken("3,14") == "tres coma catorce"


def test_foreign_decimal():
    assert spoken("3.14") == "tres coma catorce"


def test_decimal_with_leading_zero_in_fraction():
    assert spoken("0,05") == "cero coma cero cinco"


def test_thousands_and_decimal_spanish_order():
    assert spoken("1.000,50") == "mil coma cincuenta"


def test_thousands_and_decimal_foreign_order():
    assert spoken("1,000.50") == "mil coma cincuenta"


def test_multiple_thousands_groups():
    expected = "doce millones trescientos cuarenta y cinco mil seiscientos setenta y ocho"
    assert spoken("12.345.678") == expected


def test_leading_zeros_are_read_digit_by_digit():
    assert spoken("007") == "cero cero siete"


# -------------------------------------------------------- money and percent

def test_currency_before_the_number():
    assert spoken("$1.000") == "mil dólares"


def test_currency_after_the_number():
    assert spoken("15 €") == "quince euros"


def test_one_currency_uses_the_singular():
    assert spoken("1 €") == "un euro"
    assert spoken("1 £") == "una libra"


def test_whole_millions_take_de():
    assert spoken("1.000.000 €") == "un millón de euros"


def test_percentage():
    assert spoken("15 %") == "quince por ciento"
    assert spoken("1%") == "uno por ciento"


# ------------------------------------------------------------------- times

def test_time_with_idiomatic_halves_and_quarters():
    assert spoken("10:30") == "diez y media"
    assert spoken("8:15") == "ocho y cuarto"
    assert spoken("8:00") == "ocho en punto"


def test_time_minutes():
    assert spoken("10:35") == "diez treinta y cinco"
    assert spoken("9:05") == "nueve y cinco"


# ------------------------------------------------------------------- dates

def test_day_month_year():
    assert spoken("12/03/2024") == "doce de marzo de dos mil veinticuatro"


def test_iso_date_keeps_its_order():
    assert spoken("2024-03-12") == "doce de marzo de dos mil veinticuatro"


def test_impossible_date_is_left_alone():
    assert spoken("32/13/2024") == "32/13/2024"


# --------------------------------------------------------- Roman numerals

def test_century_is_an_ordinal():
    assert spoken("el siglo IV") == "el siglo cuarto"
    assert spoken("la escena II") == "la escena segunda"


def test_late_century_is_a_cardinal():
    # Spanish says "siglo veintiuno", not "siglo vigésimo primero".
    assert spoken("el siglo XXI") == "el siglo veintiuno"


def test_regnal_numerals():
    assert spoken("Carlos V") == "Carlos quinto"
    assert spoken("Isabel II") == "Isabel segunda"
    assert spoken("Juan Pablo II") == "Juan Pablo segundo"


def test_ordinal_after_a_determiner():
    assert spoken("la II Guerra Mundial") == "la segunda Guerra Mundial"


def test_bare_roman_numeral_is_not_guessed():
    # No context: better the engine's Latin attempt than an invented ordinal.
    assert spoken("XVII") == "XVII"


def test_roman_numeral_inside_a_word_is_not_touched():
    assert spoken("CLAVIX") == "CLAVIX"


# ------------------------------------------------------------ abbreviations

def test_titles_expand():
    text = "El Sr. García llamó al Dr. Ruiz y a la Dra. Gil."
    assert spoken(text) == "El señor García llamó al doctor Ruiz y a la doctora Gil."


def test_country_abbreviation_expands():
    assert spoken("EE. UU.") == "Estados Unidos"
    assert spoken("EEUU") == "Estados Unidos"


def test_connectives_expand():
    assert spoken("trajo fruta, p. ej. peras, etc.") == "trajo fruta, por ejemplo peras, etcétera"


def test_ordinal_marker_abbreviation_expands():
    assert spoken("el n.º 5") == "el número cinco"
    assert spoken("el nº 5") == "el número cinco"


# ---------------------------------------------------------------- acronyms

def test_acronyms_said_as_words_are_left_alone():
    # "onu" and "otan" are words in Spanish; spacing them out would be wrong.
    assert spoken("la ONU y la OTAN") == "la ONU y la OTAN"
    assert spoken("la NASA") == "la NASA"


def test_acronyms_said_letter_by_letter_are_spaced_out():
    assert spoken("el ADN") == "el A D N"
    assert spoken("la ONG") == "la O N G"
    assert spoken("la UE") == "la U E"
    assert spoken("un PDF") == "un P D F"


def test_shouted_words_are_not_spaced_out():
    assert spoken("ESPAÑA") == "ESPAÑA"
    assert spoken("MÉXICO") == "MÉXICO"


# ------------------------------------------------------- false positives

def test_proper_nouns_survive():
    text = "Los Ángeles y HALO no deben cambiar."
    assert spoken(text) == text


def test_word_with_digits_inside_is_untouched():
    assert spoken("H2O") == "H2O"


def test_urls_are_not_prose():
    text = "https://example.com/2024/03/12 no se toca"
    assert spoken(text) == text


def test_initialisms_with_dots_are_untouched():
    assert spoken("S. A.") == "S. A."


def test_other_languages_are_returned_unchanged():
    text = "Mr. Smith arrived in 1984 with 1,000 dollars."
    assert spoken(text, "en") == text
    assert spoken(text, "en-US") == text


# --------------------------------------------------- alignment constraint

def test_alignment_text_is_byte_identical_after_normalisation():
    """The stored sentence is not the sentence the engine hears.

    alignment.json matches Kindle page text against this string, so it must
    keep the EPUB wording. Only the synthesis call site normalises.
    """
    sentence = "El Sr. García llegó en 1984 con 1.000 euros."
    unit = {"text": sentence}

    heard = normalize.normalize(unit["text"], "es")

    assert heard != sentence
    assert heard == "El señor García llegó en mil novecientos ochenta y cuatro con mil euros."
    assert unit["text"] == sentence
