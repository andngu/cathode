"""Hardware-free integration tests for InspectionClient (Phase 1 MCP & Phase 2 Native)."""

from __future__ import annotations

import asyncio
import base64
import io
import time
from typing import Any

import pytest
from aiohttp import web
from aiohttp.test_utils import TestServer
from PIL import Image

from .. import (
    ActionUnsupportedError,
    InspectionClient,
    InspectionConfig,
    InspectionMode,
    InspectionTimeoutError,
    InspectionUnavailableError,
)
from .fixtures import (
    NATIVE_TV_TREE_PAYLOAD,
    PAGINATED_PAGE_1_TSV,
    PAGINATED_PAGE_2_TSV,
    PATCHED_ARC_MCP_TOOLS_WITH_FOCUS,
    SNAPSHOT_EXPIRED_TSV,
    STOCK_ARC_MCP_TOOLS,
    TV_HOME_SCREEN_STATE_TSV,
    make_test_image_b64,
)

TEST_TOKEN = "cathode-test-secret-token-123"


def _mcp_result(rpc_id: Any, *, content: list[dict[str, Any]], is_error: bool = False) -> dict[str, Any]:
    res: dict[str, Any] = {"content": content}
    if is_error:
        res["isError"] = True
    return {"jsonrpc": "2.0", "id": rpc_id, "result": res}


async def _start_mock_server(handler: Any, path: str = "/mcp", method: str = "POST") -> TestServer:
    app = web.Application()
    if method == "POST":
        app.router.add_post(path, handler)
    else:
        app.router.add_get(path, handler)
    server = TestServer(app)
    await server.start_server()
    return server


@pytest.mark.asyncio
async def test_fail_closed_when_missing_url_or_token() -> None:
    cfg_empty = InspectionConfig.from_env({})
    assert cfg_empty.is_configured is False
    async with InspectionClient(cfg_empty) as client:
        with pytest.raises(InspectionUnavailableError):
            await client.get_tree()
        with pytest.raises(InspectionUnavailableError):
            await client.perform_action("node_1", "click")
        with pytest.raises(InspectionUnavailableError):
            await client.get_screenshot()

    cfg_no_token = InspectionConfig.from_env({"CATHODE_INSPECTION_URL": "http://127.0.0.1:8080"})
    assert cfg_no_token.is_configured is False
    async with InspectionClient(cfg_no_token) as client:
        with pytest.raises(InspectionUnavailableError):
            await client.get_tree()

    cfg_bad_mode = InspectionConfig.from_env(
        {
            "CATHODE_INSPECTION_URL": "http://127.0.0.1:8080",
            "CATHODE_INSPECTION_TOKEN": TEST_TOKEN,
            "CATHODE_INSPECTION_MODE": "bogus",
        }
    )
    assert cfg_bad_mode.is_configured is False
    assert TEST_TOKEN not in repr(cfg_bad_mode)
    async with InspectionClient(cfg_bad_mode) as client:
        with pytest.raises(InspectionUnavailableError):
            await client.get_tree()


@pytest.mark.asyncio
async def test_mcp_tree_auth_headers_and_pagination() -> None:
    seen_calls: list[dict[str, Any]] = []

    async def mcp_handler(request: web.Request) -> web.Response:
        assert request.headers.get("Authorization") == f"Bearer {TEST_TOKEN}"
        accept = request.headers.get("Accept", "")
        assert "application/json" in accept and "text/event-stream" in accept

        body = await request.json()
        seen_calls.append(body)
        rpc_id = body["id"]
        params = body["params"]
        assert params["name"] == "android_get_screen_state"
        args = params["arguments"]
        if "cursor" not in args:
            return web.json_response(
                _mcp_result(rpc_id, content=[{"type": "text", "text": PAGINATED_PAGE_1_TSV}])
            )
        assert args["cursor"] == "snap42abc.2"
        return web.json_response(
            _mcp_result(rpc_id, content=[{"type": "text", "text": PAGINATED_PAGE_2_TSV}])
        )

    server = await _start_mock_server(mcp_handler)
    try:
        cfg = InspectionConfig(url=str(server.make_url("")), token=TEST_TOKEN)
        async with InspectionClient(cfg) as client:
            nodes = await client.get_tree()
            assert [n.id for n in nodes] == ["node_1111aaaa", "node_2222bbbb", "node_3333cccc"]
            assert len(seen_calls) == 2
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_mcp_pagination_restarts_once_on_expired_snapshot() -> None:
    call_count = 0

    async def mcp_handler(request: web.Request) -> web.Response:
        nonlocal call_count
        call_count += 1
        body = await request.json()
        rpc_id = body["id"]
        args = body["params"]["arguments"]
        if call_count == 1:
            return web.json_response(
                _mcp_result(rpc_id, content=[{"type": "text", "text": PAGINATED_PAGE_1_TSV}])
            )
        if call_count == 2:
            assert args["cursor"] == "snap42abc.2"
            return web.json_response(
                _mcp_result(rpc_id, content=[{"type": "text", "text": SNAPSHOT_EXPIRED_TSV}])
            )
        # Restarted fresh fetch succeeds in single page
        assert "cursor" not in args
        return web.json_response(
            _mcp_result(rpc_id, content=[{"type": "text", "text": TV_HOME_SCREEN_STATE_TSV}])
        )

    server = await _start_mock_server(mcp_handler)
    try:
        cfg = InspectionConfig(url=str(server.make_url("")), token=TEST_TOKEN)
        async with InspectionClient(cfg) as client:
            nodes = await client.get_tree()
            assert len(nodes) == 6
            assert call_count == 3
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_mcp_401_and_accessibility_disabled_fail_closed() -> None:
    async def reject_auth(request: web.Request) -> web.Response:
        return web.json_response({"error": "unauthorized"}, status=401)

    server = await _start_mock_server(reject_auth)
    try:
        cfg = InspectionConfig(url=str(server.make_url("")), token="wrong-token")
        async with InspectionClient(cfg) as client:
            with pytest.raises(InspectionUnavailableError) as exc_info:
                await client.get_tree()
            assert "wrong-token" not in str(exc_info.value)
    finally:
        await server.close()

    async def a11y_disabled(request: web.Request) -> web.Response:
        body = await request.json()
        return web.json_response(
            _mcp_result(
                body["id"],
                content=[{"type": "text", "text": "Accessibility service not enabled or not ready."}],
                is_error=True,
            )
        )

    server2 = await _start_mock_server(a11y_disabled)
    try:
        cfg = InspectionConfig(url=str(server2.make_url("")), token=TEST_TOKEN)
        async with InspectionClient(cfg) as client:
            with pytest.raises(InspectionUnavailableError):
                await client.get_tree()
    finally:
        await server2.close()


@pytest.mark.asyncio
async def test_mcp_click_and_focus_actions() -> None:
    async def stock_handler(request: web.Request) -> web.Response:
        body = await request.json()
        rpc_id = body["id"]
        if body["method"] == "tools/list":
            return web.json_response({"jsonrpc": "2.0", "id": rpc_id, "result": {"tools": STOCK_ARC_MCP_TOOLS}})

        name = body["params"]["name"]
        args = body["params"]["arguments"]
        if name == "android_click_node":
            if args["node_id"] == "node_ok":
                return web.json_response(
                    _mcp_result(rpc_id, content=[{"type": "text", "text": "Click performed on node 'node_ok'"}])
                )
            return web.json_response(
                _mcp_result(
                    rpc_id,
                    content=[{"type": "text", "text": "Node 'node_missing' not found"}],
                    is_error=True,
                )
            )
        raise AssertionError(f"Unexpected tool call: {name}")

    server = await _start_mock_server(stock_handler)
    try:
        cfg = InspectionConfig(url=str(server.make_url("")), token=TEST_TOKEN)
        async with InspectionClient(cfg) as client:
            assert (await client.perform_action("node_ok", "click")).ok is True
            assert (await client.perform_action("node_missing", "click")).ok is False
            # Stock upstream ARC MCP lacks android_focus_node -> ActionUnsupportedError
            with pytest.raises(ActionUnsupportedError):
                await client.perform_action("node_ok", "focus")
    finally:
        await server.close()

    # Patched / future upstream that exposes android_focus_node succeeds cleanly
    async def patched_handler(request: web.Request) -> web.Response:
        body = await request.json()
        rpc_id = body["id"]
        if body["method"] == "tools/list":
            return web.json_response(
                {"jsonrpc": "2.0", "id": rpc_id, "result": {"tools": PATCHED_ARC_MCP_TOOLS_WITH_FOCUS}}
            )
        assert body["params"]["name"] == "android_focus_node"
        return web.json_response(
            _mcp_result(rpc_id, content=[{"type": "text", "text": "Focus performed"}])
        )

    server2 = await _start_mock_server(patched_handler)
    try:
        cfg = InspectionConfig(url=str(server2.make_url("")), token=TEST_TOKEN)
        async with InspectionClient(cfg) as client:
            assert (await client.perform_action("node_ok", "focus")).ok is True
    finally:
        await server2.close()


@pytest.mark.asyncio
async def test_mcp_screenshot_scaling_and_pacing() -> None:
    timestamps: list[float] = []
    img_b64 = make_test_image_b64(700, 394, "JPEG")

    async def screenshot_handler(request: web.Request) -> web.Response:
        timestamps.append(time.monotonic())
        body = await request.json()
        args = body["params"]["arguments"]
        assert args["include_screenshot"] is True
        assert args["annotate"] is False
        return web.json_response(
            _mcp_result(
                body["id"],
                content=[
                    {"type": "text", "text": TV_HOME_SCREEN_STATE_TSV},
                    {"type": "image", "data": img_b64, "mimeType": "image/jpeg"},
                ],
            )
        )

    server = await _start_mock_server(screenshot_handler)
    try:
        cfg = InspectionConfig(
            url=str(server.make_url("")),
            token=TEST_TOKEN,
            screenshot_min_interval_ms=80,
        )
        async with InspectionClient(cfg) as client:
            s1 = await client.get_screenshot(max_width=320)
            s2 = await client.get_screenshot(max_width=1024)

            assert s1.mime_type == "image/jpeg"
            with Image.open(io.BytesIO(base64.b64decode(s1.data))) as im1:
                assert im1.size == (320, 180)
            # s2 requested max_width > 700 -> not upscaled
            with Image.open(io.BytesIO(base64.b64decode(s2.data))) as im2:
                assert im2.size == (700, 394)
            # Pacer spaced the two calls apart by at least ~75ms
            assert len(timestamps) == 2
            assert (timestamps[1] - timestamps[0]) >= 0.070
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_polling_wait_for_node_and_wait_for_idle() -> None:
    calls = 0

    async def polling_handler(request: web.Request) -> web.Response:
        nonlocal calls
        calls += 1
        body = await request.json()
        # First read: TV home without "Play" button; calls 2+ show Netflix with "Play"
        tsv = TV_HOME_SCREEN_STATE_TSV if calls == 1 else PAGINATED_PAGE_2_TSV
        if calls >= 2:
            # Single-page fixture with Play button so wait_for_idle stabilizes
            tsv = (
                "--- window:10 type:APPLICATION pkg:com.netflix.ninja title:Netflix layer:0 focused:true ---\n"
                "node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n"
                "node_play\tButton\tPlay\t-\tcom.netflix.ninja:id/play\t100,500,300,580\ton,clk,foc,ena\n"
            )
        return web.json_response(_mcp_result(body["id"], content=[{"type": "text", "text": tsv}]))

    server = await _start_mock_server(polling_handler)
    try:
        cfg = InspectionConfig(url=str(server.make_url("")), token=TEST_TOKEN)
        async with InspectionClient(cfg) as client:
            node = await client.wait_for_node(
                lambda n: n.label == "Play",
                timeout_ms=2000,
                interval_ms=20,
            )
            assert node.id == "node_play"
            assert calls == 2

            settled = await client.wait_for_idle(timeout_ms=2000, interval_ms=20, stable_checks=2)
            assert len(settled) == 1
            assert settled[0].id == "node_play"
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_phase2_native_mode_bearer_auth_and_endpoints() -> None:
    app = web.Application()
    raw_png = make_test_image_b64(1280, 720, "PNG")

    def _check_auth(request: web.Request) -> None:
        if request.headers.get("Authorization") != f"Bearer {TEST_TOKEN}":
            raise web.HTTPUnauthorized(text='{"error":"unauthorized"}', content_type="application/json")

    async def native_tree(request: web.Request) -> web.Response:
        _check_auth(request)
        assert request.headers.get("X-Timeout-Ms") is not None
        return web.json_response(NATIVE_TV_TREE_PAYLOAD)

    async def native_action(request: web.Request) -> web.Response:
        _check_auth(request)
        body = await request.json()
        assert body["id"] == "tv_node_2"
        assert body["action"] in ("focus", "click")
        return web.json_response({"ok": True})

    async def native_screenshot(request: web.Request) -> web.Response:
        _check_auth(request)
        assert request.query.get("max_width") == "640"
        # Simulate a native TV service returning full 1280x720; client defensively scales to 640x360.
        return web.json_response({"data": raw_png, "mimeType": "image/png"})

    app.router.add_get("/tree", native_tree)
    app.router.add_post("/action", native_action)
    app.router.add_get("/screenshot", native_screenshot)

    server = TestServer(app)
    await server.start_server()
    try:
        cfg = InspectionConfig(
            url=str(server.make_url("")),
            token=TEST_TOKEN,
            mode=InspectionMode.NATIVE,
        )
        async with InspectionClient(cfg) as client:
            nodes = await client.get_tree(timeout_ms=3000)
            assert len(nodes) == 2
            assert nodes[1].focused is True

            assert (await client.perform_action("tv_node_2", "focus")).ok is True
            assert (await client.perform_action("tv_node_2", "click")).ok is True

            shot = await client.get_screenshot(max_width=640)
            assert shot.mime_type == "image/png"
            with Image.open(io.BytesIO(base64.b64decode(shot.data))) as im:
                assert im.size == (640, 360)
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_timeout_enforced_raises_inspection_timeout() -> None:
    async def slow_handler(request: web.Request) -> web.Response:
        await asyncio.sleep(0.5)
        return web.json_response({})

    server = await _start_mock_server(slow_handler)
    try:
        cfg = InspectionConfig(url=str(server.make_url("")), token=TEST_TOKEN)
        async with InspectionClient(cfg) as client:
            with pytest.raises(InspectionTimeoutError):
                await client.get_tree(timeout_ms=50)
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_mcp_device_slug_prefix_and_poll_changes() -> None:
    call_idx = 0

    async def slug_handler(request: web.Request) -> web.Response:
        nonlocal call_idx
        call_idx += 1
        body = await request.json()
        assert body["params"]["name"] == "android_livingroom_tv_get_screen_state"
        label = "First" if call_idx == 1 else "Second"
        tsv = (
            "--- window:1 type:APPLICATION pkg:com.example title:App layer:0 focused:true ---\n"
            "node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n"
            f"node_{call_idx}\tButton\t{label}\t-\t-\t0,0,100,50\ton,clk,foc,ena\n"
        )
        return web.json_response(_mcp_result(body["id"], content=[{"type": "text", "text": tsv}]))

    server = await _start_mock_server(slug_handler)
    try:
        cfg = InspectionConfig(
            url=str(server.make_url("")),
            token=TEST_TOKEN,
            device_slug="livingroom_tv",
        )
        async with InspectionClient(cfg) as client:
            snapshots = []
            async for nodes in client.poll_changes(interval_ms=10, timeout_ms=500):
                snapshots.append([n.label for n in nodes])
                if len(snapshots) == 2:
                    break
            assert snapshots == [["First"], ["Second"]]
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_native_error_mapping_401_503_504() -> None:
    app = web.Application()
    status_to_return = 401

    async def tree(request: web.Request) -> web.Response:
        return web.json_response({"error": "upstream_err", "detail": f"status {status_to_return}"}, status=status_to_return)

    app.router.add_get("/tree", tree)
    server = TestServer(app)
    await server.start_server()
    try:
        cfg = InspectionConfig(
            url=str(server.make_url("")),
            token=TEST_TOKEN,
            mode=InspectionMode.NATIVE,
        )
        async with InspectionClient(cfg) as client:
            status_to_return = 401
            with pytest.raises(InspectionUnavailableError):
                await client.get_tree()

            status_to_return = 503
            with pytest.raises(InspectionUnavailableError):
                await client.get_tree()

            status_to_return = 504
            with pytest.raises(InspectionTimeoutError):
                await client.get_tree()
    finally:
        await server.close()


@pytest.mark.parametrize("url", ["http://[", "http://tv:bad", "https://user:secret@tv/"])
def test_invalid_inspection_address_fails_closed_without_crashing_sidecar(url):
    config = InspectionConfig.from_env({
        "CATHODE_INSPECTION_URL": url,
        "CATHODE_INSPECTION_TOKEN": TEST_TOKEN,
    })
    assert not config.is_configured
    assert TEST_TOKEN not in repr(config)
    assert "secret@" not in repr(config)
