"""Unit tests for input validation, key normalization, and timeout parsing."""

from __future__ import annotations

import pytest

from cathode_sidecar.config import (
    DEFAULT_DELAY_MS,
    DEFAULT_TIMEOUT_MS,
    MAX_KEY_DELAY_MS,
    MAX_KEYS_PER_REQUEST,
    MAX_TEXT_LENGTH,
    MAX_TIMEOUT_MS,
)
from cathode_sidecar.validation import (
    TimeoutBudgetExhaustedError,
    ValidationError,
    normalize_key_name,
    parse_timeout_ms,
    validate_keys_payload,
    validate_launch_payload,
    validate_pairing_pin,
    validate_text_payload,
)


def test_parse_timeout_ms() -> None:
    assert parse_timeout_ms(None) == DEFAULT_TIMEOUT_MS
    assert parse_timeout_ms("2500") == 2500
    assert parse_timeout_ms(" 999999 ") == MAX_TIMEOUT_MS

    with pytest.raises(TimeoutBudgetExhaustedError):
        parse_timeout_ms("0")

    for bad in ("", "   ", "-1", "-50", "12.5", "abc", "10ms"):
        with pytest.raises(ValidationError):
            parse_timeout_ms(bad)


def test_validate_launch_payload() -> None:
    assert validate_launch_payload({"target": "com.stremio.one"}).target == "com.stremio.one"
    assert (
        validate_launch_payload({"target": "https://www.youtube.com/watch?v=dQw4w9WgXcQ"}).target
        == "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    )
    assert validate_launch_payload({"target": "stremio://detail/movie/tt123"}).target == (
        "stremio://detail/movie/tt123"
    )
    assert validate_launch_payload({"target": "vnd.youtube:abc123"}).target == "vnd.youtube:abc123"

    for invalid in (
        [],
        {},
        {"target": ""},
        {"target": 123},
        {"target": "notapackage"},
        {"target": "com.foo bar"},
        {"target": "com.foo\nbar"},
        {"target": "javascript:alert(1)"},
        {"target": "http://"},
        {"target": "com.stremio.one", "extra": True},
        {"target": "https://example.com/" + "a" * 3000},
    ):
        with pytest.raises(ValidationError):
            validate_launch_payload(invalid)


def test_normalize_and_validate_keys_payload() -> None:
    assert normalize_key_name("dpad_up") == "KEYCODE_DPAD_UP"
    assert normalize_key_name("KEYCODE_HOME") == "KEYCODE_HOME"
    assert normalize_key_name("ok") == "KEYCODE_DPAD_CENTER"
    assert normalize_key_name("play_pause") == "KEYCODE_MEDIA_PLAY_PAUSE"

    req = validate_keys_payload({"keys": ["up", "DPAD_CENTER", "KEYCODE_BACK"]})
    assert req.keys == ("KEYCODE_DPAD_UP", "KEYCODE_DPAD_CENTER", "KEYCODE_BACK")
    assert req.delay_ms == DEFAULT_DELAY_MS

    req_null_delay = validate_keys_payload({"keys": ["HOME"], "delay_ms": None})
    assert req_null_delay.delay_ms == DEFAULT_DELAY_MS

    req_zero_delay = validate_keys_payload({"keys": ["HOME", "BACK"], "delay_ms": 0})
    assert req_zero_delay.delay_ms == 0

    for invalid in (
        "not-an-object",
        {},
        {"keys": []},
        {"keys": ["HOME"] * (MAX_KEYS_PER_REQUEST + 1)},
        {"keys": [123]},
        {"keys": [""]},
        {"keys": ["text:hello"]},
        {"keys": ["KEYCODE_UNKNOWN"]},
        {"keys": ["NOT_A_REAL_KEY"]},
        {"keys": ["HOME"], "delay_ms": -1},
        {"keys": ["HOME"], "delay_ms": True},
        {"keys": ["HOME"], "delay_ms": "40"},
        {"keys": ["HOME"], "delay_ms": MAX_KEY_DELAY_MS + 1},
        # Total batch delay exceeds MAX_TIMEOUT_MS (10 * 3000 = 30000ms > 20000ms)
        {"keys": ["HOME"] * 11, "delay_ms": 3000},
        {"keys": ["HOME"], "extra": 1},
    ):
        with pytest.raises(ValidationError):
            validate_keys_payload(invalid)


def test_validate_text_payload() -> None:
    req = validate_text_payload({"text": "Severance"})
    assert req.text == "Severance"
    assert req.submit is False

    req_submit = validate_text_payload({"text": "Severance S2", "submit": True})
    assert req_submit.submit is True

    req_null_submit = validate_text_payload({"text": "hello", "submit": None})
    assert req_null_submit.submit is False

    for invalid in (
        None,
        {},
        {"text": ""},
        {"text": 42},
        {"text": "a" * (MAX_TEXT_LENGTH + 1)},
        {"text": "line1\nline2"},
        {"text": "null\x00byte"},
        {"text": "ok", "submit": "true"},
        {"text": "ok", "submit": 1},
        {"text": "ok", "extra": 1},
    ):
        with pytest.raises(ValidationError):
            validate_text_payload(invalid)


def test_validate_pairing_pin() -> None:
    assert validate_pairing_pin(" a1b2c3 ") == "A1B2C3"
    for bad in ("", "12345", "1234567", "ZZZZZZ", "12 345"):
        with pytest.raises(ValidationError):
            validate_pairing_pin(bad)
