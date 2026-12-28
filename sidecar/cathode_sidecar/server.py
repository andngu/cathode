"""Local-only (127.0.0.1) HTTP server for Cathode Android TV Remote v2 sidecar."""

from __future__ import annotations

import json
import logging
from typing import Any

import inspection
from aiohttp import web

from . import events
from .config import DEFAULT_PORT, LOOPBACK_HOST, MAX_BODY_BYTES, validate_bind_host, validate_port
from .remote import RemoteManager, RemoteUnavailableError
from .validation import (
    TimeoutBudgetExhaustedError,
    ValidationError,
    parse_timeout_ms,
    validate_keys_payload,
    validate_launch_payload,
    validate_text_payload,
)

LOGGER = logging.getLogger("cathode_sidecar.server")

MANAGER_KEY = web.AppKey("remote_manager", RemoteManager)


def _json_error(status: int, message: str) -> web.Response:
    return web.json_response({"error": message}, status=status)


@web.middleware
async def _json_error_middleware(
    request: web.Request,
    handler: web.Handler,
) -> web.StreamResponse:
    if "Origin" in request.headers or request.url.host != "127.0.0.1":
        return _json_error(403, "local gateway requests only")
    try:
        return await handler(request)
    except ValidationError as exc:
        return _json_error(400, str(exc))
    except TimeoutBudgetExhaustedError as exc:
        return _json_error(504, str(exc))
    except RemoteUnavailableError as exc:
        return _json_error(503, str(exc))
    except web.HTTPRequestEntityTooLarge:
        return _json_error(413, f"request body exceeds {MAX_BODY_BYTES} bytes")
    except web.HTTPMethodNotAllowed:
        return _json_error(405, "method not allowed")
    except web.HTTPNotFound:
        return _json_error(404, "not found")
    except web.HTTPException as exc:
        return _json_error(exc.status, exc.reason or "http error")
    except Exception:
        LOGGER.exception("Unhandled error while handling %s %s", request.method, request.path)
        return _json_error(500, "internal server error")


async def _read_json_body(request: web.Request) -> Any:
    raw = await request.read()
    if len(raw) > MAX_BODY_BYTES:
        raise web.HTTPRequestEntityTooLarge(max_size=MAX_BODY_BYTES, actual_size=len(raw))
    if not raw:
        raise ValidationError("request body must be valid JSON")
    try:
        return json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValidationError(f"invalid JSON body: {exc}") from exc


async def handle_get_state(request: web.Request) -> web.Response:
    parse_timeout_ms(request.headers.get("X-Timeout-Ms"))
    manager = request.app[MANAGER_KEY]
    return web.json_response(manager.get_state(), status=200)


async def handle_post_launch(request: web.Request) -> web.Response:
    timeout_ms = parse_timeout_ms(request.headers.get("X-Timeout-Ms"))
    payload = await _read_json_body(request)
    req = validate_launch_payload(payload)
    manager = request.app[MANAGER_KEY]
    await manager.launch(req.target, timeout_ms=timeout_ms)
    return web.json_response({"ok": True}, status=200)


async def handle_post_keys(request: web.Request) -> web.Response:
    timeout_ms = parse_timeout_ms(request.headers.get("X-Timeout-Ms"))
    payload = await _read_json_body(request)
    req = validate_keys_payload(payload)
    manager = request.app[MANAGER_KEY]
    await manager.send_keys(req.keys, req.delay_ms, timeout_ms=timeout_ms)
    return web.json_response({"ok": True}, status=200)


async def handle_post_text(request: web.Request) -> web.Response:
    timeout_ms = parse_timeout_ms(request.headers.get("X-Timeout-Ms"))
    payload = await _read_json_body(request)
    req = validate_text_payload(payload)
    manager = request.app[MANAGER_KEY]
    await manager.send_text(req.text, req.submit, timeout_ms=timeout_ms)
    return web.json_response({"ok": True}, status=200)


def create_app(
    manager: RemoteManager,
    *,
    manage_lifecycle: bool = True,
) -> web.Application:
    """Create the aiohttp Application with Cathode v1 sidecar routes."""
    app = web.Application(
        middlewares=[_json_error_middleware],
        client_max_size=MAX_BODY_BYTES,
    )
    app[MANAGER_KEY] = manager
    client = inspection.setup(app)
    events.setup(app, client.config)
    app.router.add_get("/state", handle_get_state)
    app.router.add_post("/launch", handle_post_launch)
    app.router.add_post("/keys", handle_post_keys)
    app.router.add_post("/text", handle_post_text)

    if manage_lifecycle:
        async def _on_startup(_app: web.Application) -> None:
            await manager.start()

        async def _on_cleanup(_app: web.Application) -> None:
            await manager.stop()

        app.on_startup.append(_on_startup)
        app.on_cleanup.append(_on_cleanup)

    return app


async def start_server(
    manager: RemoteManager,
    *,
    host: str = LOOPBACK_HOST,
    port: int = DEFAULT_PORT,
    manage_lifecycle: bool = True,
) -> tuple[web.AppRunner, web.TCPSite, int]:
    """Start the HTTP server strictly bound to 127.0.0.1 and return (runner, site, bound_port)."""
    validate_bind_host(host)
    validate_port(port, allow_ephemeral=True)
    app = create_app(manager, manage_lifecycle=manage_lifecycle)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    try:
        site = web.TCPSite(runner, host=host, port=port)
        await site.start()
        sockets = site._server.sockets if site._server else []
        bound_port = sockets[0].getsockname()[1] if sockets else port
        return runner, site, bound_port
    except BaseException:
        await runner.cleanup()
        raise
