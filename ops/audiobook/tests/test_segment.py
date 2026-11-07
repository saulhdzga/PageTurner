import segment


def sentences(text):
    return segment.split_sentences(text)


def test_splits_on_terminator_followed_by_capital():
    assert sentences("It was a cold day. He stayed inside.") == [
        "It was a cold day.",
        "He stayed inside.",
    ]


def test_splits_on_exclamation_and_question():
    assert sentences("Run! Are you sure? Yes.") == ["Run!", "Are you sure?", "Yes."]


def test_does_not_split_titles():
    text = "Mr. Smith met Dr. Jones the day before."
    assert sentences(text) == [text]


def test_does_not_split_dotted_abbreviations():
    text = "Bring fruit, e.g. apples and pears."
    assert sentences(text) == [text]


def test_does_not_split_initials():
    text = "J. R. R. Tolkien wrote it. It sold well."
    assert sentences(text) == [
        "J. R. R. Tolkien wrote it.",
        "It sold well.",
    ]


def test_does_not_split_decimals():
    text = "Pi is 3.14 and e is 2.71. Both are irrational."
    assert sentences(text) == [
        "Pi is 3.14 and e is 2.71.",
        "Both are irrational.",
    ]


def test_ellipsis_is_not_a_boundary():
    text = "He paused... Then he left."
    assert sentences(text) == [text]


def test_ellipsis_inside_quoted_dialogue():
    text = '"Wait..." she said. Then silence.'
    assert sentences(text) == ['"Wait..." she said.', "Then silence."]


def test_splits_after_quote_closer():
    text = 'He said, "I am done." Then he left.'
    assert sentences(text) == ['He said, "I am done."', "Then he left."]


def test_splits_after_question_with_quote_closer():
    text = '"Are you sure?" He nodded.'
    assert sentences(text) == ['"Are you sure?"', "He nodded."]


def test_no_terminal_punctuation_is_one_unit():
    text = "a paragraph without any terminal punctuation"
    assert sentences(text) == [text]


def test_lowercase_continuation_is_not_a_boundary():
    text = "He counted each thing, e.g. this. and that followed."
    assert sentences(text) == [text]


def test_empty_input():
    assert sentences("") == []
    assert sentences("   \n\t  ") == []


def test_text_is_kept_verbatim():
    text = "  The sign read \u00abSTOP\u00bb. Nobody stopped.  "
    assert sentences(text) == ["The sign read \u00abSTOP\u00bb.", "Nobody stopped."]


def test_does_not_split_spanish_titles():
    text = "El Sr. García llamó al Dr. Ruiz y a la Dra. Gil antes de salir."
    assert sentences(text) == [text]


def test_does_not_split_dotted_country_abbreviation():
    text = "Los EE. UU. firmaron el tratado. Fue histórico."
    assert sentences(text) == [
        "Los EE. UU. firmaron el tratado.",
        "Fue histórico.",
    ]


def test_does_not_split_spanish_connectives():
    text = "Trajo fruta, p. ej. peras. Luego se fue."
    assert sentences(text) == [
        "Trajo fruta, p. ej. peras.",
        "Luego se fue.",
    ]


def test_split_chapter_keeps_coordinates():
    units = segment.split_chapter(["One. Two.", "Three."])
    assert [(u["paragraph"], u["sentence"], u["text"]) for u in units] == [
        (0, 0, "One."),
        (0, 1, "Two."),
        (1, 0, "Three."),
    ]
