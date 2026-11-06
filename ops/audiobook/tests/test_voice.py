"""Voice selection: the EPUB language decides unless the caller overrides it.

An English phonemizer reading Spanish produces nonsense, not an accent, so the
defaults and the mismatch warning are behaviour worth pinning.
"""

import generate
import pytest


def test_language_picks_the_default_voice():
    assert generate.resolve_voice(None, "es") == ("es_MX-claude-high", None)
    assert generate.resolve_voice(None, "en") == ("en_US-lessac-medium", None)


def test_explicit_voice_is_kept_without_noise_for_the_same_language():
    assert generate.resolve_voice("en_GB-cori-medium", "en") == ("en_GB-cori-medium", None)


def test_explicit_voice_in_another_language_warns_but_is_kept():
    voice, warning = generate.resolve_voice("en_US-lessac-medium", "es")
    assert voice == "en_US-lessac-medium"
    assert warning is not None
    assert "'es'" in warning and "'en'" in warning


def test_unknown_language_without_a_voice_fails_loudly():
    with pytest.raises(SystemExit) as excinfo:
        generate.resolve_voice(None, "und")
    assert "--voice" in str(excinfo.value)


def test_unknown_language_with_an_explicit_voice_is_allowed():
    # A book whose metadata is wrong or missing is the caller's call, not a crash.
    assert generate.resolve_voice("en_US-lessac-medium", "und") == (
        "en_US-lessac-medium",
        None,
    )


def test_edge_engine_uses_edge_defaults():
    assert generate.resolve_voice(None, "es", "edge") == ("es-MX-JorgeNeural", None)


def test_piper_voice_rejected_by_the_edge_engine():
    # The two engines name voices differently; failing here beats failing inside
    # the synth step with a message about a missing file or a websocket.
    with pytest.raises(SystemExit) as excinfo:
        generate.resolve_voice("es_MX-claude-high", "es", "edge")
    assert "--engine piper" in str(excinfo.value)


def test_edge_voice_rejected_by_the_piper_engine():
    with pytest.raises(SystemExit) as excinfo:
        generate.resolve_voice("es-MX-JorgeNeural", "es", "piper")
    assert "--engine edge" in str(excinfo.value)


def test_edge_voice_language_warning():
    voice, warning = generate.resolve_voice("en-US-AndrewNeural", "es", "edge")
    assert voice == "en-US-AndrewNeural"
    assert warning is not None
