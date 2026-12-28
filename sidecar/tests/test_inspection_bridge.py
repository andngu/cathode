"""Exercise the mounted inspection routes, including native WebSocket wakeups."""
import asyncio

import aiohttp
from aiohttp import web
from aiohttp.test_utils import TestServer

from cathode_sidecar.remote import RemoteManager
from cathode_sidecar.server import create_app

from .test_remote_manager import FakeRemoteClient


async def test_native_event_releases_wait_and_tree_is_authenticated(monkeypatch):
    ready = asyncio.Event()
    send = asyncio.Event()
    headers = []

    async def stream(request):
        headers.append(request.headers.get("Authorization"))
        socket = web.WebSocketResponse()
        await socket.prepare(request)
        ready.set()
        await send.wait()
        await socket.send_json({"type": "TYPE_VIEW_FOCUSED"})
        await socket.receive()
        return socket

    async def tree(request):
        headers.append(request.headers.get("Authorization"))
        return web.json_response([dict(
            id="id", label="Focused", role="button", clickable=True, focusable=True,
            focused=True, visible=True, bounds=[1, 2, 3, 4],
        )])

    tv = web.Application()
    tv.router.add_get("/events", stream)
    tv.router.add_get("/tree", tree)
    async with TestServer(tv) as upstream, aiohttp.ClientSession() as session:
        monkeypatch.setenv("CATHODE_INSPECTION_URL", str(upstream.make_url("/")))
        monkeypatch.setenv("CATHODE_INSPECTION_MODE", "native")
        monkeypatch.setenv("CATHODE_INSPECTION_TOKEN", "test-token")
        app = create_app(RemoteManager(FakeRemoteClient()), manage_lifecycle=False)
        async with TestServer(app) as server:
            await asyncio.wait_for(ready.wait(), 2)
            result = await session.get(server.make_url("/tree"))
            assert (await result.json())[0]["focused"]
            assert headers == ["Bearer test-token"] * 2
            waiting = asyncio.create_task(session.get(server.make_url("/wait")))
            await asyncio.sleep(.15)
            assert not waiting.done()  # Wakes on the WS, not the v1 poll interval.
            send.set()
            reply = await asyncio.wait_for(waiting, .5)
            assert await reply.json() == {"ok": True}
            rejected = await session.get(server.make_url("/tree"), headers={"Origin": "null"})
            assert rejected.status == 403


async def test_unconfigured_inspection_preserves_remote_state(monkeypatch):
    monkeypatch.delenv("CATHODE_INSPECTION_TOKEN", raising=False)
    app = create_app(RemoteManager(FakeRemoteClient()), manage_lifecycle=False)
    async with TestServer(app) as server, aiohttp.ClientSession() as session:
        response = await session.get(server.make_url("/tree"))
        assert response.status == 503
        assert (await response.json())["error"] == "inspection_unavailable"
        assert (await session.get(server.make_url("/state"))).status == 200
