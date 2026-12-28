"""Configuration and constants for Cathode sidecar."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

LOOPBACK_HOST = "127.0.0.1"
DEFAULT_PORT = 8788
DEFAULT_API_PORT = 6466
DEFAULT_PAIR_PORT = 6467
DEFAULT_CLIENT_NAME = "Cathode"

# Operation and request bounds
DEFAULT_DELAY_MS = 40
MAX_KEY_DELAY_MS = 5_000
MAX_KEYS_PER_REQUEST = 100
MAX_TEXT_LENGTH = 512
MAX_TARGET_LENGTH = 2048
MAX_BODY_BYTES = 64 * 1024  # 64 KiB

DEFAULT_TIMEOUT_MS = 10_000
MAX_TIMEOUT_MS = 20_000
DEFAULT_SUBMIT_DELAY_MS = 40

# Connection & backoff defaults
DEFAULT_CONNECT_TIMEOUT_S = 10.0
DEFAULT_INITIAL_BACKOFF_S = 0.5
DEFAULT_MAX_BACKOFF_S = 30.0
DEFAULT_BACKOFF_MULTIPLIER = 2.0


def default_cert_dir() -> Path:
    """Return the default private certificate directory."""
    xdg_config = os.environ.get("XDG_CONFIG_HOME")
    if xdg_config:
        return Path(xdg_config).expanduser() / "cathode" / "certs"
    return Path.home() / ".config" / "cathode" / "certs"


def resolve_cert_paths(
    cert_dir: str | Path | None = None,
    cert_file: str | Path | None = None,
    key_file: str | Path | None = None,
) -> tuple[Path, Path]:
    """Resolve client certificate and private key paths."""
    base_dir = Path(cert_dir).expanduser() if cert_dir else default_cert_dir()
    resolved_cert = Path(cert_file).expanduser() if cert_file else base_dir / "client.crt"
    resolved_key = Path(key_file).expanduser() if key_file else base_dir / "client.key"
    return resolved_cert, resolved_key


def validate_bind_host(host: str) -> str:
    """Ensure the HTTP server only ever binds to 127.0.0.1."""
    if host != LOOPBACK_HOST:
        raise ValueError(
            f"HTTP bind host must be {LOOPBACK_HOST!r}; refusing to bind to {host!r}"
        )
    return host


def validate_port(port: int, *, allow_ephemeral: bool = False) -> int:
    """Validate a TCP port number."""
    if isinstance(port, bool) or not isinstance(port, int):
        raise ValueError("port must be an integer")
    min_port = 0 if allow_ephemeral else 1
    if port < min_port or port > 65535:
        raise ValueError(f"port must be between {min_port} and 65535")
    return port


@dataclass(frozen=True)
class SidecarConfig:
    """Runtime configuration for the Cathode sidecar."""

    tv_host: str
    cert_file: Path
    key_file: Path
    bind_host: str = LOOPBACK_HOST
    port: int = DEFAULT_PORT
    api_port: int = DEFAULT_API_PORT
    pair_port: int = DEFAULT_PAIR_PORT
    client_name: str = DEFAULT_CLIENT_NAME
    enable_ime: bool = True
    connect_timeout_s: float = DEFAULT_CONNECT_TIMEOUT_S
    initial_backoff_s: float = DEFAULT_INITIAL_BACKOFF_S
    max_backoff_s: float = DEFAULT_MAX_BACKOFF_S
    backoff_multiplier: float = DEFAULT_BACKOFF_MULTIPLIER
    submit_delay_ms: int = DEFAULT_SUBMIT_DELAY_MS

    def __post_init__(self) -> None:
        if not self.tv_host or not self.tv_host.strip():
            raise ValueError("tv_host must be non-empty")
        validate_bind_host(self.bind_host)
        validate_port(self.port, allow_ephemeral=True)
        validate_port(self.api_port)
        validate_port(self.pair_port)
        if self.connect_timeout_s <= 0:
            raise ValueError("connect_timeout_s must be positive")
        if self.initial_backoff_s <= 0 or self.max_backoff_s < self.initial_backoff_s:
            raise ValueError("backoff bounds must be positive and max_backoff_s >= initial_backoff_s")
        if self.backoff_multiplier < 1.0:
            raise ValueError("backoff_multiplier must be >= 1.0")
        if self.submit_delay_ms < 0 or self.submit_delay_ms > MAX_KEY_DELAY_MS:
            raise ValueError(f"submit_delay_ms must be between 0 and {MAX_KEY_DELAY_MS}")
