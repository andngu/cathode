"""Configuration and environment variable loading for Cathode inspection."""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from enum import StrEnum
from typing import Mapping
from urllib.parse import urlparse

from .errors import InspectionUnavailableError

ENV_URL = "CATHODE_INSPECTION_URL"
ENV_TOKEN = "CATHODE_INSPECTION_TOKEN"
ENV_MODE = "CATHODE_INSPECTION_MODE"
ENV_DEVICE_SLUG = "CATHODE_INSPECTION_DEVICE_SLUG"
ENV_TIMEOUT_MS = "CATHODE_INSPECTION_TIMEOUT_MS"
ENV_MAX_PAGES = "CATHODE_INSPECTION_MAX_PAGES"

DEFAULT_TIMEOUT_MS = 10_000
DEFAULT_MAX_PAGES = 20
DEFAULT_SCREENSHOT_MIN_INTERVAL_MS = 335


class InspectionMode(StrEnum):
    """Backend protocol mode for the inspection client."""

    MCP = "mcp"
    NATIVE = "native"


@dataclass(frozen=True, slots=True)
class InspectionConfig:
    """Validated runtime configuration for :class:`InspectionClient`.

    Fail-closed design: if ``url`` or ``token`` is missing/empty, or ``mode``
    is unrecognized, ``is_configured`` is ``False`` (and ``config_error``
    explains why). Attempting any inspection call while unconfigured raises
    :class:`InspectionUnavailableError` without opening a socket.
    """

    url: str | None = None
    token: str | None = field(default=None, repr=False)
    mode: InspectionMode = InspectionMode.MCP
    device_slug: str = ""
    default_timeout_ms: int = DEFAULT_TIMEOUT_MS
    max_pages: int = DEFAULT_MAX_PAGES
    screenshot_min_interval_ms: int = DEFAULT_SCREENSHOT_MIN_INTERVAL_MS
    config_error: str | None = None

    @property
    def is_configured(self) -> bool:
        return (
            self.config_error is None
            and bool(self.url)
            and bool(self.token)
        )

    @property
    def tool_prefix(self) -> str:
        """MCP tool name prefix matching upstream ``McpToolUtils.buildToolNamePrefix``."""
        if self.device_slug:
            return f"android_{self.device_slug}_"
        return "android_"

    @property
    def mcp_endpoint(self) -> str:
        """Resolved MCP Streamable HTTP endpoint (``POST /mcp``)."""
        if not self.url:
            raise InspectionUnavailableError("CATHODE_INSPECTION_URL is not configured")
        stripped = self.url.rstrip("/")
        if stripped.endswith("/mcp"):
            return stripped
        return f"{stripped}/mcp"

    @property
    def native_base_url(self) -> str:
        """Resolved base URL for Phase 2 native REST endpoints."""
        if not self.url:
            raise InspectionUnavailableError("CATHODE_INSPECTION_URL is not configured")
        return self.url.rstrip("/")

    def require_configured(self) -> tuple[str, str]:
        """Return ``(url, token)`` or raise :class:`InspectionUnavailableError` (fail closed)."""
        if self.config_error is not None:
            raise InspectionUnavailableError(self.config_error)
        if not self.url:
            raise InspectionUnavailableError(
                f"{ENV_URL} is not set; inspection is disabled (fail-closed)"
            )
        if not self.token:
            raise InspectionUnavailableError(
                f"{ENV_TOKEN} is not set; inspection refuses unauthenticated requests (fail-closed)"
            )
        return self.url, self.token

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> InspectionConfig:
        """Build an :class:`InspectionConfig` from environment variables.

        Never raises on missing/invalid config so mounting ``setup(app)`` on a
        shared sidecar does not prevent unrelated routes (such as remote
        control) from starting. Instead, invalid or incomplete config is stored
        in ``config_error`` and every inspection call fails closed with 503.
        """
        source = os.environ if env is None else env

        raw_url = (source.get(ENV_URL) or "").strip()
        raw_token = (source.get(ENV_TOKEN) or "").strip()
        raw_mode = (source.get(ENV_MODE) or InspectionMode.MCP.value).strip().lower()
        raw_slug = (source.get(ENV_DEVICE_SLUG) or "").strip()

        errors: list[str] = []

        mode = InspectionMode.MCP
        if raw_mode == InspectionMode.MCP.value:
            mode = InspectionMode.MCP
        elif raw_mode == InspectionMode.NATIVE.value:
            mode = InspectionMode.NATIVE
        else:
            errors.append(
                f"Unsupported {ENV_MODE} value {raw_mode!r}; expected 'mcp' or 'native'"
            )

        url: str | None = None
        if not raw_url:
            errors.append(f"{ENV_URL} is not set")
        else:
            try:
                parsed = urlparse(raw_url)
                valid = (
                    parsed.scheme in ("http", "https")
                    and parsed.hostname
                    and parsed.port != 0
                    and parsed.username is None
                    and not parsed.query
                    and not parsed.fragment
                    and not any(c.isspace() for c in raw_url)
                )
            except ValueError:  # malformed IPv6 literal or invalid port
                valid = False
            if valid:
                url = raw_url.rstrip("/")
            else:
                errors.append(f"{ENV_URL} must be a valid http:// or https:// base URL")

        token: str | None = raw_token or None
        if token is None:
            errors.append(f"{ENV_TOKEN} is not set")
        elif not token.isascii() or not token.isprintable() or " " in token:
            errors.append(f"{ENV_TOKEN} must contain only visible ASCII without spaces")

        default_timeout_ms = DEFAULT_TIMEOUT_MS
        raw_timeout = (source.get(ENV_TIMEOUT_MS) or "").strip()
        if raw_timeout:
            try:
                parsed_timeout = int(raw_timeout)
                if parsed_timeout <= 0:
                    raise ValueError
                default_timeout_ms = parsed_timeout
            except ValueError:
                errors.append(f"{ENV_TIMEOUT_MS} must be a positive integer")

        max_pages = DEFAULT_MAX_PAGES
        raw_max_pages = (source.get(ENV_MAX_PAGES) or "").strip()
        if raw_max_pages:
            try:
                parsed_pages = int(raw_max_pages)
                if parsed_pages <= 0:
                    raise ValueError
                max_pages = parsed_pages
            except ValueError:
                errors.append(f"{ENV_MAX_PAGES} must be a positive integer")

        return cls(
            url=url,
            token=token,
            mode=mode,
            device_slug=raw_slug,
            default_timeout_ms=default_timeout_ms,
            max_pages=max_pages,
            config_error="; ".join(errors) if errors else None,
        )
