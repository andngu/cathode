"""aiohttp.web route handlers and ``setup(app)`` registration for Cathode inspection."""

from __future__ import annotations

import json
import logging
from typing import Any

from aiohttp import web

from .client import InspectionClient
from .errors import InspectionError, InvalidRequestError

logger = logging.getLogger(__name__)

INSPECTION_CLIENT_KEY: web.AppKey[InspectionClient] = web.AppKey(
    "cathode_inspection_client", InspectionClient
)


def _parse_timeout_header(request: web.Request) -> int | None:
    raw = request.headers.get("X-Timeout-Ms")
    if raw is None:
        return None
    cleaned = raw.strip()
    if not cleaned:
        raise InvalidRequestError("Header 'X-Timeout-Ms' must be a positive integer")
    try:
        value = int(cleaned)
    except ValueError as exc:
        raise InvalidRequestError(
            "Header 'X-Timeout-Ms' must be a positive integer"
        ) from exc
    if value <= 0:
        raise InvalidRequestError("Header 'X-Timeout-Ms' must be greater than 0")
    return value


def _parse_max_width_query(request: web.Request) -> int | None:
    raw = request.query.get("max_width")
    if raw is None or raw == "":
        return None
    try:
        value = int(raw)
    except ValueError as exc:
        raise InvalidRequestError(
            "Query parameter 'max_width' must be a positive integer"
        ) from exc
    if value <= 0:
        raise InvalidRequestError("Query parameter 'max_width' must be greater than 0")
    return value


def _error_response(exc: InspectionError) -> web.Response:
    return web.json_response(exc.to_payload(), status=exc.http_status)


async def handle_get_tree(request: web.Request) -> web.Response:
    """``GET /tree`` -> JSON array of normalized accessibility nodes."""
    client = request.app[INSPECTION_CLIENT_KEY]
    try:
        timeout_ms = _parse_timeout_header(request)
        nodes = await client.get_tree(timeout_ms=timeout_ms)
        return web.json_response([node.to_dict() for node in nodes], status=200)
    except InspectionError as exc:
        return _error_response(exc)


async def handle_post_action(request: web.Request) -> web.Response:
    """``POST /action`` with ``{id, action: 'focus'|'click'}`` -> ``{ok: bool}``."""
    client = request.app[INSPECTION_CLIENT_KEY]
    try:
        timeout_ms = _parse_timeout_header(request)
        try:
            body: Any = await request.json()
        except (json.JSONDecodeError, ValueError, UnicodeDecodeError) as exc:
            raise InvalidRequestError("Request body must be valid JSON") from exc

        if not isinstance(body, dict):
            raise InvalidRequestError("Request body must be a JSON object")

        node_id = body.get("id")
        action = body.get("action")
        result = await client.perform_action(node_id, action, timeout_ms=timeout_ms)
        return web.json_response(result.to_dict(), status=200)
    except InspectionError as exc:
        return _error_response(exc)


async def handle_get_screenshot(request: web.Request) -> web.Response:
    """``GET /screenshot?max_width=...`` -> ``{data: base64, mimeType: string}``."""
    client = request.app[INSPECTION_CLIENT_KEY]
    try:
        timeout_ms = _parse_timeout_header(request)
        max_width = _parse_max_width_query(request)
        screenshot = await client.get_screenshot(
            max_width=max_width, timeout_ms=timeout_ms
        )
        return web.json_response(screenshot.to_dict(), status=200)
    except InspectionError as exc:
        return _error_response(exc)


def setup(
    app: web.Application,
    client: InspectionClient | None = None,
) -> InspectionClient:
    """Mount Cathode inspection routes onto an ``aiohttp.web.Application``.

    Routes mounted:
    - ``GET /tree``
    - ``POST /action``
    - ``GET /screenshot``

    When ``client`` is omitted, loads configuration from ``CATHODE_INSPECTION_*``
    environment variables in fail-closed mode.
    """
    owns_client = client is None
    resolved_client = InspectionClient.from_env() if client is None else client
    app[INSPECTION_CLIENT_KEY] = resolved_client

    app.router.add_get("/tree", handle_get_tree)
    app.router.add_post("/action", handle_post_action)
    app.router.add_get("/screenshot", handle_get_screenshot)

    if owns_client:
        async def _cleanup(application: web.Application) -> None:
            await application[INSPECTION_CLIENT_KEY].close()

        app.on_cleanup.append(_cleanup)

    if not resolved_client.is_configured:
        logger.warning(
            "Cathode inspection mounted in fail-closed unavailable state: %s",
            resolved_client.config.config_error,
        )

    return resolved_client
