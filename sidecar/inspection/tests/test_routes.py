"""End-to-end aiohttp.web route tests for ``sidecar.inspection.setup(app)``."""

from __future__ import annotations

import asyncio
import base64
import io
from typing import Any

import pytest
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
from PIL import Image

from .. import InspectionClient, InspectionConfig, InspectionMode, setup
from .fixtures import (
    NATIVE_TV_TREE_PAYLOAD,
    STOCK_ARC_MCP_TOOLS,
    TV_HOME_SCREEN_STATE_TSV,
    make_test_image_b64,
)

TEST_TOKEN = "route-test-bearer-token"


@pytest.mark.asyncio
async def test_setup_unconfigured_fails_closed_with_503(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("CATHODE_INSPECTION_URL", raising=False)
    monkeypatch.delenv("CATHODE_INSPECTION_TOKEN", raising=False)
    monkeypatch.delenv("CATHODE_INSPECTION_MODE", raising=False)

    app = web.Application()
    setup(app)

    async with TestClient(TestServer(app)) as client:
        r_tree = await client.get("/tree")
        assert r_tree.status == 503
        assert (await r_tree.json())["error"] == "inspection_unavailable"

        r_act = await client.post("/action", json={"id": "node_1", "action": "click"})
        assert r_act.status == 503
        assert (await r_act.json())["error"] == "inspection_unavailable"

        r_shot = await client.get("/screenshot")
        assert r_shot.status == 503
        assert (await r_shot.json())["error"] == "inspection_unavailable"


@pytest.mark.asyncio
async def test_phase1_routes_tree_action_screenshot_and_validation(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    img_b64 = make_test_image_b64(700, 394, "JPEG")
    delay_s = 0.0

    async def upstream_mcp(request: web.Request) -> web.Response:
        if delay_s > 0:
            await asyncio.sleep(delay_s)
        assert request.headers.get("Authorization") == f"Bearer {TEST_TOKEN}"
        body: dict[str, Any] = await request.json()
        rpc_id = body["id"]
        if body["method"] == "tools/list":
            return web.json_response({"jsonrpc": "2.0", "id": rpc_id, "result": {"tools": STOCK_ARC_MCP_TOOLS}})

        name = body["params"]["name"]
        args = body["params"]["arguments"]
        if name == "android_get_screen_state":
            if args.get("include_screenshot"):
                return web.json_response(
                    {
                        "jsonrpc": "2.0",
                        "id": rpc_id,
                        "result": {
                            "content": [
                                {"type": "text", "text": TV_HOME_SCREEN_STATE_TSV},
                                {"type": "image", "data": img_b64, "mimeType": "image/jpeg"},
                            ]
                        },
                    }
                )
            return web.json_response(
                {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "result": {"content": [{"type": "text", "text": TV_HOME_SCREEN_STATE_TSV}]},
                }
            )
        if name == "android_click_node":
            ok = args["node_id"] == "node_c3d4e5f6"
            return web.json_response(
                {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "result": {
                        "content": [{"type": "text", "text": "Click performed" if ok else "Node not found"}],
                        "isError": not ok,
                    },
                }
            )
        raise AssertionError(f"Unexpected tool: {name}")

    upstream_app = web.Application()
    upstream_app.router.add_post("/mcp", upstream_mcp)
    upstream_server = TestServer(upstream_app)
    await upstream_server.start_server()

    try:
        monkeypatch.setenv("CATHODE_INSPECTION_URL", str(upstream_server.make_url("")))
        monkeypatch.setenv("CATHODE_INSPECTION_TOKEN", TEST_TOKEN)
        monkeypatch.setenv("CATHODE_INSPECTION_MODE", "mcp")

        sidecar_app = web.Application()
        setup(sidecar_app)

        async with TestClient(TestServer(sidecar_app)) as client:
            # GET /tree returns flat JSON array with exact normalized keys
            resp = await client.get("/tree", headers={"X-Timeout-Ms": "2000"})
            assert resp.status == 200
            nodes = await resp.json()
            assert isinstance(nodes, list) and len(nodes) == 6
            expected_keys = {"id", "label", "role", "clickable", "focusable", "focused", "visible", "bounds"}
            assert set(nodes[0].keys()) == expected_keys
            assert isinstance(nodes[0]["id"], str)
            assert isinstance(nodes[0]["bounds"], list) and len(nodes[0]["bounds"]) == 4

            # POST /action click success & failure
            r_click = await client.post("/action", json={"id": "node_c3d4e5f6", "action": "click"})
            assert r_click.status == 200
            assert await r_click.json() == {"ok": True}

            r_miss = await client.post("/action", json={"id": "node_unknown", "action": "click"})
            assert r_miss.status == 200
            assert await r_miss.json() == {"ok": False}

            # POST /action focus unsupported on stock ARC MCP -> 501
            r_focus = await client.post("/action", json={"id": "node_c3d4e5f6", "action": "focus"})
            assert r_focus.status == 501
            focus_body = await r_focus.json()
            assert focus_body["error"] == "action_unsupported"
            assert focus_body["ok"] is False

            # GET /screenshot with max_width downscaling
            r_shot = await client.get("/screenshot?max_width=350")
            assert r_shot.status == 200
            shot_body = await r_shot.json()
            assert shot_body["mimeType"] == "image/jpeg"
            with Image.open(io.BytesIO(base64.b64decode(shot_body["data"]))) as im:
                assert im.size == (350, 197)

            # Input & header validation -> 400 invalid_request
            assert (await client.get("/tree", headers={"X-Timeout-Ms": "0"})).status == 400
            assert (await client.get("/tree", headers={"X-Timeout-Ms": "abc"})).status == 400
            assert (await client.get("/screenshot?max_width=-5")).status == 400
            assert (await client.get("/screenshot?max_width=wide")).status == 400
            assert (await client.post("/action", data="not json")).status == 400
            assert (await client.post("/action", json={"id": "node_1", "action": "swipe"})).status == 400
            assert (await client.post("/action", json={"id": "", "action": "click"})).status == 400

            # X-Timeout-Ms timeout -> 504 inspection_timeout
            delay_s = 0.3
            r_timeout = await client.get("/tree", headers={"X-Timeout-Ms": "50"})
            assert r_timeout.status == 504
            assert (await r_timeout.json())["error"] == "inspection_timeout"
    finally:
        await upstream_server.close()


@pytest.mark.asyncio
async def test_phase2_native_routes_via_setup(monkeypatch: pytest.MonkeyPatch) -> None:
    native_app = web.Application()
    shot_b64 = make_test_image_b64(1920, 1080, "JPEG")

    async def tv_tree(request: web.Request) -> web.Response:
        assert request.headers.get("Authorization") == f"Bearer {TEST_TOKEN}"
        return web.json_response(NATIVE_TV_TREE_PAYLOAD)

    async def tv_action(request: web.Request) -> web.Response:
        assert request.headers.get("Authorization") == f"Bearer {TEST_TOKEN}"
        body = await request.json()
        return web.json_response({"ok": body["id"] == "tv_node_2" and body["action"] == "focus"})

    async def tv_screenshot(request: web.Request) -> web.Response:
        assert request.headers.get("Authorization") == f"Bearer {TEST_TOKEN}"
        return web.json_response({"data": shot_b64, "mimeType": "image/jpeg"})

    native_app.router.add_get("/tree", tv_tree)
    native_app.router.add_post("/action", tv_action)
    native_app.router.add_get("/screenshot", tv_screenshot)

    tv_server = TestServer(native_app)
    await tv_server.start_server()

    try:
        monkeypatch.setenv("CATHODE_INSPECTION_URL", str(tv_server.make_url("")))
        monkeypatch.setenv("CATHODE_INSPECTION_TOKEN", TEST_TOKEN)
        monkeypatch.setenv("CATHODE_INSPECTION_MODE", "native")

        sidecar_app = web.Application()
        setup(sidecar_app)

        async with TestClient(TestServer(sidecar_app)) as client:
            r_tree = await client.get("/tree")
            assert r_tree.status == 200
            tree = await r_tree.json()
            assert len(tree) == 2
            assert tree[1]["focused"] is True
            assert tree[1]["bounds"] == [96, 240, 480, 456]

            r_focus = await client.post("/action", json={"id": "tv_node_2", "action": "focus"})
            assert r_focus.status == 200
            assert await r_focus.json() == {"ok": True}

            r_shot = await client.get("/screenshot?max_width=480")
            assert r_shot.status == 200
            shot = await r_shot.json()
            with Image.open(io.BytesIO(base64.b64decode(shot["data"]))) as im:
                assert im.size == (480, 270)
    finally:
        await tv_server.close()


@pytest.mark.asyncio
async def test_unreachable_upstream_returns_503_inspection_unavailable() -> None:
    # Bind and immediately close an ephemeral port so connection is refused cleanly.
    temp_server = TestServer(web.Application())
    await temp_server.start_server()
    dead_url = str(temp_server.make_url(""))
    await temp_server.close()

    cfg = InspectionConfig(url=dead_url, token=TEST_TOKEN, mode=InspectionMode.MCP)
    sidecar_app = web.Application()
    injected = InspectionClient(cfg)
    setup(sidecar_app, client=injected)
    try:
        async with TestClient(TestServer(sidecar_app)) as client:
            r = await client.get("/tree", headers={"X-Timeout-Ms": "2000"})
            assert r.status == 503
            body = await r.json()
            assert body["error"] == "inspection_unavailable"
    finally:
        await injected.close()
