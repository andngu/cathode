"""Input validation and bounded request parsing for Cathode sidecar."""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any
from urllib.parse import urlparse

from androidtvremote2.remotemessage_pb2 import RemoteKeyCode

from .config import (
    DEFAULT_DELAY_MS,
    DEFAULT_TIMEOUT_MS,
    MAX_KEY_DELAY_MS,
    MAX_KEYS_PER_REQUEST,
    MAX_TARGET_LENGTH,
    MAX_TEXT_LENGTH,
    MAX_TIMEOUT_MS,
)

# Friendly shorthand aliases that do not collide with any KEYCODE_* name.
KEY_ALIASES: dict[str, str] = {
    "UP": "KEYCODE_DPAD_UP",
    "DOWN": "KEYCODE_DPAD_DOWN",
    "LEFT": "KEYCODE_DPAD_LEFT",
    "RIGHT": "KEYCODE_DPAD_RIGHT",
    "CENTER": "KEYCODE_DPAD_CENTER",
    "OK": "KEYCODE_DPAD_CENTER",
    "SELECT": "KEYCODE_DPAD_CENTER",
    "PLAY_PAUSE": "KEYCODE_MEDIA_PLAY_PAUSE",
    "PLAY": "KEYCODE_MEDIA_PLAY",
    "PAUSE": "KEYCODE_MEDIA_PAUSE",
    "STOP": "KEYCODE_MEDIA_STOP",
    "REWIND": "KEYCODE_MEDIA_REWIND",
    "FAST_FORWARD": "KEYCODE_MEDIA_FAST_FORWARD",
    "NEXT": "KEYCODE_MEDIA_NEXT",
    "PREVIOUS": "KEYCODE_MEDIA_PREVIOUS",
    "VOL_UP": "KEYCODE_VOLUME_UP",
    "VOL_DOWN": "KEYCODE_VOLUME_DOWN",
}

_VALID_KEYCODES: frozenset[str] = frozenset(
    name for name in RemoteKeyCode.keys() if name != "KEYCODE_UNKNOWN"
)
_PACKAGE_ID_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$")
_URI_SCHEME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9+.-]*$")
_DISALLOWED_SCHEMES = frozenset({"javascript", "data", "vbscript"})
_HEX_PIN_RE = re.compile(r"^[0-9A-Fa-f]{6}$")


class ValidationError(ValueError):
    """Raised when an HTTP request body or header fails validation."""


class TimeoutBudgetExhaustedError(TimeoutError):
    """Raised when X-Timeout-Ms remaining budget is already 0 or expires."""


@dataclass(frozen=True)
class LaunchRequest:
    target: str


@dataclass(frozen=True)
class KeysRequest:
    keys: tuple[str, ...]
    delay_ms: int = DEFAULT_DELAY_MS


@dataclass(frozen=True)
class TextRequest:
    text: str
    submit: bool = False


def _has_control_or_whitespace(value: str) -> bool:
    return any(ord(ch) < 0x21 or ord(ch) == 0x7F for ch in value)


def _has_control_chars(value: str) -> bool:
    return any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in value)


def parse_timeout_ms(raw_header: str | None) -> int:
    """Parse optional X-Timeout-Ms header into a bounded timeout in milliseconds.

    Raises:
        ValidationError: if the header is malformed or negative.
        TimeoutBudgetExhaustedError: if the header is explicitly 0.
    """
    if raw_header is None:
        return DEFAULT_TIMEOUT_MS
    stripped = raw_header.strip()
    if not stripped or not re.fullmatch(r"[+-]?[0-9]+", stripped):
        raise ValidationError("X-Timeout-Ms must be a non-negative integer")
    value = int(stripped)
    if value < 0:
        raise ValidationError("X-Timeout-Ms must be a non-negative integer")
    if value == 0:
        raise TimeoutBudgetExhaustedError("X-Timeout-Ms remaining budget is exhausted")
    return min(value, MAX_TIMEOUT_MS)


def normalize_key_name(raw_key: Any) -> str:
    """Validate and normalize a key string to a canonical KEYCODE_* enum name."""
    if not isinstance(raw_key, str):
        raise ValidationError("each key must be a non-empty string")
    key = raw_key.strip()
    if not key or len(key) > 64:
        raise ValidationError("each key must be a non-empty string up to 64 characters")
    if key.lower().startswith("text:"):
        raise ValidationError("text: prefix is not allowed in /keys; use POST /text")
    upper = key.upper()
    if upper in KEY_ALIASES:
        return KEY_ALIASES[upper]
    canonical = upper if upper.startswith("KEYCODE_") else f"KEYCODE_{upper}"
    if canonical not in _VALID_KEYCODES:
        raise ValidationError(f"unknown Android TV keycode: {raw_key!r}")
    return canonical


def validate_launch_payload(payload: Any) -> LaunchRequest:
    """Validate POST /launch JSON body."""
    if not isinstance(payload, dict):
        raise ValidationError("request body must be a JSON object")
    extra = set(payload.keys()) - {"target"}
    if extra:
        raise ValidationError(f"unexpected field(s): {', '.join(sorted(extra))}")
    if "target" not in payload or not isinstance(payload["target"], str):
        raise ValidationError("target must be a non-empty string")
    target = payload["target"]
    if not target or len(target) > MAX_TARGET_LENGTH:
        raise ValidationError(f"target must be 1..{MAX_TARGET_LENGTH} characters")
    if _has_control_or_whitespace(target):
        raise ValidationError("target must not contain whitespace or control characters")

    if _PACKAGE_ID_RE.fullmatch(target):
        return LaunchRequest(target=target)

    parsed = urlparse(target)
    if (
        parsed.scheme
        and _URI_SCHEME_RE.fullmatch(parsed.scheme)
        and parsed.scheme.lower() not in _DISALLOWED_SCHEMES
        and (parsed.netloc or parsed.path or parsed.query)
    ):
        return LaunchRequest(target=target)

    raise ValidationError(
        "target must be a valid Android package ID (e.g. com.stremio.one) or deep-link URI"
    )


def validate_keys_payload(payload: Any) -> KeysRequest:
    """Validate POST /keys JSON body."""
    if not isinstance(payload, dict):
        raise ValidationError("request body must be a JSON object")
    extra = set(payload.keys()) - {"keys", "delay_ms"}
    if extra:
        raise ValidationError(f"unexpected field(s): {', '.join(sorted(extra))}")
    raw_keys = payload.get("keys")
    if not isinstance(raw_keys, list) or len(raw_keys) == 0:
        raise ValidationError("keys must be a non-empty list of strings")
    if len(raw_keys) > MAX_KEYS_PER_REQUEST:
        raise ValidationError(f"keys cannot exceed {MAX_KEYS_PER_REQUEST} items per request")

    normalized = tuple(normalize_key_name(k) for k in raw_keys)

    raw_delay = payload.get("delay_ms", DEFAULT_DELAY_MS)
    if raw_delay is None:
        delay_ms = DEFAULT_DELAY_MS
    else:
        if isinstance(raw_delay, bool) or not isinstance(raw_delay, int):
            raise ValidationError("delay_ms must be an integer")
        if raw_delay < 0 or raw_delay > MAX_KEY_DELAY_MS:
            raise ValidationError(f"delay_ms must be between 0 and {MAX_KEY_DELAY_MS}")
        delay_ms = raw_delay

    total_delay_ms = (len(normalized) - 1) * delay_ms
    if total_delay_ms > MAX_TIMEOUT_MS:
        raise ValidationError(
            f"total key batch delay ({total_delay_ms}ms) exceeds maximum allowed ({MAX_TIMEOUT_MS}ms)"
        )

    return KeysRequest(keys=normalized, delay_ms=delay_ms)


def validate_text_payload(payload: Any) -> TextRequest:
    """Validate POST /text JSON body."""
    if not isinstance(payload, dict):
        raise ValidationError("request body must be a JSON object")
    extra = set(payload.keys()) - {"text", "submit"}
    if extra:
        raise ValidationError(f"unexpected field(s): {', '.join(sorted(extra))}")
    text = payload.get("text")
    if not isinstance(text, str) or len(text) == 0:
        raise ValidationError("text must be a non-empty string")
    if len(text) > MAX_TEXT_LENGTH:
        raise ValidationError(f"text cannot exceed {MAX_TEXT_LENGTH} characters")
    if _has_control_chars(text):
        raise ValidationError("text must not contain ASCII control characters; use submit=true for Enter")

    raw_submit = payload.get("submit", False)
    if raw_submit is None:
        submit = False
    elif isinstance(raw_submit, bool):
        submit = raw_submit
    else:
        raise ValidationError("submit must be a boolean")

    return TextRequest(text=text, submit=submit)


def validate_pairing_pin(pin: str) -> str:
    """Validate a 6-character hexadecimal pairing PIN."""
    cleaned = pin.strip()
    if not _HEX_PIN_RE.fullmatch(cleaned):
        raise ValidationError("pairing PIN must be exactly 6 hexadecimal characters")
    return cleaned.upper()
