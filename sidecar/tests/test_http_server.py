"""Hardware-free loopback HTTP server tests for Cathode sidecar."""

from __future__ import annotations

import asyncio
from typing import TYPE_CHECKING

import aiohttp
import pytest

from cathode_sidecar.remote import RemoteManager
from cathode_sidecar.server import start_server

from .test_remote_manager import FakeRemoteClient

if TYPE_CHECKING:
    from collections.abc import AsyncIterator


@pytest.fixture
async def running_sidecar() -> AsyncIterator[tuple[str, FakeRemoteClient, RemoteManager]]:
    client = FakeRemoteClient()
    client.is_on = True
    client.current_app = "com.google.android.youtube.tv"
    client.volume_info = {"level": 10, "max": 30, "muted": False}

    manager = RemoteManager(client, submit_delay_ms=10)
    runner, _site, port = await start_server(
        manager,
        host="127.0.0.1",
        port=0,
        manage_lifecycle=True,
    )
    await asyncio.wait_for(client.connected_event.wait(), timeout=1.0)
    await asyncio.sleep(0)
    try:
        yield f"http://127.0.0.1:{port}", client, manager
    finally:
        await runner.cleanup()


async def test_refuses_non_loopback_bind_host() -> None:
    client = FakeRemoteClient()
    manager = RemoteManager(client)
    for forbidden in ("0.0.0.0", "::", "localhost", "192.168.1.50"):
        with pytest.raises(ValueError, match="127.0.0.1"):
            await start_server(manager, host=forbidden, port=0, manage_lifecycle=False)


async def test_get_state_and_control_routes(
    running_sidecar: tuple[str, FakeRemoteClient, RemoteManager],
) -> None:
    base_url, client, _manager = running_sidecar
    async with aiohttp.ClientSession() as session:
        async with session.get(f"{base_url}/state") as resp:
            assert resp.status == 200
            data = await resp.json()
            assert data == {
                "power": True,
                "active_app": "com.google.android.youtube.tv",
                "volume": 10,
                "muted": False,
                "connected": True,
            }

        async with session.post(f"{base_url}/launch", json={"target": "com.stremio.one"}) as resp:
            assert resp.status == 200
            assert await resp.json() == {"ok": True}

        async with session.post(
            f"{base_url}/launch",
            json={"target": "https://www.youtube.com/watch?v=abc123"},
        ) as resp:
            assert resp.status == 200
            assert await resp.json() == {"ok": True}

        async with session.post(
            f"{base_url}/keys",
            json={"keys": ["down", "DPAD_CENTER"], "delay_ms": 5},
        ) as resp:
            assert resp.status == 200
            assert await resp.json() == {"ok": True}

        async with session.post(
            f"{base_url}/text",
            json={"text": "Severance", "submit": True},
        ) as resp:
            assert resp.status == 200
            assert await resp.json() == {"ok": True}

    assert client.events == [
        ("launch", "com.stremio.one"),
        ("launch", "https://www.youtube.com/watch?v=abc123"),
        ("key", "KEYCODE_DPAD_DOWN"),
        ("key", "KEYCODE_DPAD_CENTER"),
        ("text", "Severance"),
        ("key", "KEYCODE_ENTER"),
    ]


async def test_validation_errors_and_http_error_contract(
    running_sidecar: tuple[str, FakeRemoteClient, RemoteManager],
) -> None:
    base_url, _client, _manager = running_sidecar
    async with aiohttp.ClientSession() as session:
        cases = [
            ("POST", "/launch", {"target": "bad target"}, 400),
            ("POST", "/keys", {"keys": []}, 400),
            ("POST", "/keys", {"keys": ["text:sneaky"]}, 400),
            ("POST", "/keys", {"keys": ["HOME"], "delay_ms": True}, 400),
            ("POST", "/text", {"text": ""}, 400),
            ("POST", "/text", {"text": "abc", "submit": "yes"}, 400),
            ("GET", "/unknown", None, 404),
            ("DELETE", "/state", None, 405),
        ]
        for method, path, body, expected_status in cases:
            async with session.request(method, f"{base_url}{path}", json=body) as resp:
                assert resp.status == expected_status, f"{method} {path} got {resp.status}"
                payload = await resp.json()
                assert set(payload.keys()) == {"error"}
                assert isinstance(payload["error"], str) and payload["error"]

        # Malformed JSON
        async with session.post(
            f"{base_url}/launch",
            data="{not-json",
            headers={"Content-Type": "application/json"},
        ) as resp:
            assert resp.status == 400
            payload = await resp.json()
            assert "error" in payload

        # Oversized body (> 64 KiB)
        async with session.post(
            f"{base_url}/text",
            data='{"text":"' + ("a" * 70_000) + '"}',
            headers={"Content-Type": "application/json"},
        ) as resp:
            assert resp.status == 413
            payload = await resp.json()
            assert "error" in payload


async def test_timeout_header_and_disconnected_503(
    running_sidecar: tuple[str, FakeRemoteClient, RemoteManager],
) -> None:
    base_url, client, _manager = running_sidecar
    async with aiohttp.ClientSession() as session:
        # Invalid X-Timeout-Ms -> 400
        async with session.get(f"{base_url}/state", headers={"X-Timeout-Ms": "nope"}) as resp:
            assert resp.status == 400
            assert "error" in await resp.json()

        # Exhausted X-Timeout-Ms: 0 -> 504
        async with session.post(
            f"{base_url}/launch",
            json={"target": "com.stremio.one"},
            headers={"X-Timeout-Ms": "0"},
        ) as resp:
            assert resp.status == 504
            assert "error" in await resp.json()

        # Budget too small for key batch delays -> 504 without sending keys
        async with session.post(
            f"{base_url}/keys",
            json={"keys": ["HOME", "BACK", "DPAD_CENTER"], "delay_ms": 100},
            headers={"X-Timeout-Ms": "50"},
        ) as resp:
            assert resp.status == 504
            assert "error" in await resp.json()
        assert client.events == []

        # Disconnected remote returns 503 on controls, 200 with connected=False on /state
        client.disconnect()
        async with session.post(
            f"{base_url}/launch",
            json={"target": "com.stremio.one"},
        ) as resp:
            assert resp.status == 503
            assert "error" in await resp.json()

        async with session.get(f"{base_url}/state") as resp:
            assert resp.status == 200
            assert (await resp.json())["connected"] is False
