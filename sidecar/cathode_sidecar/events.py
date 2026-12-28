"""Coalesce Android events into a wakeup for the single active evaluation."""
import asyncio
from contextlib import suppress

from aiohttp import ClientError, ClientSession, ClientTimeout, WSMsgType, web

from inspection import InspectionConfig, InspectionMode

from .validation import parse_timeout_ms


def setup(app: web.Application, config: InspectionConfig) -> None:
    changed = asyncio.Event()
    connected = False

    async def listen() -> None:
        nonlocal connected
        _, token = config.require_configured()
        url = config.native_base_url + "/events"
        headers = {"Authorization": f"Bearer {token}"}
        retry = 0.5
        async with ClientSession(timeout=ClientTimeout(total=5)) as session:
            while True:
                try:
                    async with session.ws_connect(
                        url, headers=headers, heartbeat=20, max_msg_size=65536
                    ) as socket:
                        connected = True
                        retry = 0.5
                        async for message in socket:
                            if message.type == WSMsgType.TEXT:
                                # Ignore event contents. A new tree is authoritative.
                                changed.set()
                except (ClientError, TimeoutError, OSError):
                    pass
                finally:
                    if connected:
                        connected = False
                        changed.set()
                await asyncio.sleep(retry)
                retry = min(retry * 2, 30)

    async def lifecycle(_app: web.Application):
        task = asyncio.create_task(listen())
        try:
            yield
        finally:
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task

    async def wait(request: web.Request) -> web.Response:
        # A periodic refresh covers dropped WS frames. Fall back to 100 ms
        # polling for the upstream APK and while reconnecting.
        budget = parse_timeout_ms(request.headers.get("X-Timeout-Ms"))
        seconds = min(max(0, budget - 5) / 1000, 1 if connected else 0.1)
        with suppress(TimeoutError):
            await asyncio.wait_for(changed.wait(), seconds)
        changed.clear()
        return web.json_response({"ok": True})

    app.router.add_get("/wait", wait)
    if config.is_configured and config.mode is InspectionMode.NATIVE:
        app.cleanup_ctx.append(lifecycle)
