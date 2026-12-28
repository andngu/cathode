"""Real MCP SDK, Blood binary and Python sidecar with no physical TV."""
import asyncio
import os
from pathlib import Path
import secrets
import socket

from aiohttp import web
from aiohttp.test_utils import TestServer
import httpx
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client

from cathode_sidecar.remote import RemoteManager
from cathode_sidecar.server import start_server
from inspection.tests.fixtures import STOCK_ARC_MCP_TOOLS, TV_HOME_SCREEN_STATE_TSV
from sidecar.tests.test_remote_manager import FakeRemoteClient


async def test_sdk_to_tv(monkeypatch):
    token, inspection_token = secrets.token_hex(32), secrets.token_hex(32)
    clicks = []

    async def upstream(request):
        assert request.headers.get("Authorization") == f"Bearer {inspection_token}"
        body = await request.json()
        if body["method"] == "tools/list":
            result = {"tools": STOCK_ARC_MCP_TOOLS}
        else:
            params = body["params"]
            if params["name"] == "android_click_node":
                clicks.append(params["arguments"]["node_id"])
                text = "Node clicked"
            else:
                assert params["name"] == "android_get_screen_state"
                text = TV_HOME_SCREEN_STATE_TSV
            result = {"content": [{"type": "text", "text": text}]}
        return web.json_response({"jsonrpc": "2.0", "id": body["id"], "result": result})

    tv = web.Application()
    tv.router.add_post("/mcp", upstream)
    async with TestServer(tv) as fake:
        monkeypatch.setenv("CATHODE_INSPECTION_URL", str(fake.make_url("/")))
        monkeypatch.setenv("CATHODE_INSPECTION_MODE", "mcp")
        monkeypatch.setenv("CATHODE_INSPECTION_TOKEN", inspection_token)
        monkeypatch.delenv("CATHODE_INSPECTION_DEVICE_SLUG", raising=False)
        remote = FakeRemoteClient()
        remote.current_app = "com.google.android.tvlauncher"
        runner, _, _ = await start_server(RemoteManager(remote))
        try:
            await asyncio.wait_for(remote.connected_event.wait(), 2)
            with socket.socket() as sock:
                sock.bind(("127.0.0.1", 0))
                port = sock.getsockname()[1]
            proc = await asyncio.create_subprocess_exec(
                Path(os.getenv("CATHODE_BIN", "build/cathode")).resolve(),
                env={
                    "CATHODE_REMOTE_MODE": "sidecar",
                    "CATHODE_TOKEN": token,
                    "CATHODE_PORT": str(port),
                },
                stderr=asyncio.subprocess.PIPE,
            )
            try:
                assert b"listening" in await asyncio.wait_for(proc.stderr.readline(), 5)
                headers = {"Authorization": f"Bearer {token}"}
                url = f"http://127.0.0.1:{port}/mcp"
                async with httpx.AsyncClient(headers=headers, trust_env=False) as http:
                    async with streamable_http_client(url, http_client=http) as (rx, tx, _):
                        async with ClientSession(rx, tx) as session:
                            await session.initialize()
                            tools = await session.list_tools()
                            assert len(tools.tools) == 3
                            result = await session.call_tool("tv_eval", {"code": """
                                tv.keys({"HOME"})
                                tv.wait_for_app("com.google.android.tvlauncher", 500)
                                for _,node in ipairs(tv.wait_for_text("Search", 1000)) do
                                  if node.label == "Search" then return tv.click(node.ref) end
                                end
                            """})
                            assert not result.isError, result
                            assert result.structuredContent["result"] == {"ok": True}
                            assert clicks == ["node_a1b2c3d4"]
                            assert remote.events == [("key", "KEYCODE_HOME")]
            finally:
                if proc.returncode is None:
                    proc.terminate()
                await asyncio.wait_for(proc.wait(), 5)
        finally:
            await runner.cleanup()
