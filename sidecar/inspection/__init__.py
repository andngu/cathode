"""Cathode accessibility inspection sidecar module (Phase 1 ARC MCP + Phase 2 Native REST)."""

from .client import InspectionClient
from .config import (
    ENV_DEVICE_SLUG,
    ENV_MAX_PAGES,
    ENV_MODE,
    ENV_TIMEOUT_MS,
    ENV_TOKEN,
    ENV_URL,
    InspectionConfig,
    InspectionMode,
)
from .errors import (
    ActionUnsupportedError,
    InspectionError,
    InspectionTimeoutError,
    InspectionUnavailableError,
    InspectionUpstreamError,
    InvalidRequestError,
)
from .models import ActionResult, NormalizedNode, ScreenshotResult, normalize_role
from .routes import INSPECTION_CLIENT_KEY, setup

__all__ = [
    "ActionResult",
    "ActionUnsupportedError",
    "ENV_DEVICE_SLUG",
    "ENV_MAX_PAGES",
    "ENV_MODE",
    "ENV_TIMEOUT_MS",
    "ENV_TOKEN",
    "ENV_URL",
    "INSPECTION_CLIENT_KEY",
    "InspectionClient",
    "InspectionConfig",
    "InspectionError",
    "InspectionMode",
    "InspectionTimeoutError",
    "InspectionUnavailableError",
    "InspectionUpstreamError",
    "InvalidRequestError",
    "NormalizedNode",
    "ScreenshotResult",
    "normalize_role",
    "setup",
]
