"""Cathode v1 local Android TV Remote v2 sidecar."""

from .config import (
    DEFAULT_API_PORT,
    DEFAULT_CLIENT_NAME,
    DEFAULT_DELAY_MS,
    DEFAULT_PAIR_PORT,
    DEFAULT_PORT,
    LOOPBACK_HOST,
    SidecarConfig,
)
from .remote import RemoteManager, TVState
from .server import create_app, start_server

__all__ = [
    "DEFAULT_API_PORT",
    "DEFAULT_CLIENT_NAME",
    "DEFAULT_DELAY_MS",
    "DEFAULT_PAIR_PORT",
    "DEFAULT_PORT",
    "LOOPBACK_HOST",
    "RemoteManager",
    "SidecarConfig",
    "TVState",
    "create_app",
    "start_server",
]
