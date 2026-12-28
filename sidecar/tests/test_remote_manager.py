"""Hardware-free tests for RemoteManager lifecycle, backoff, sleep/wake, state, and serialization."""

from __future__ import annotations

import asyncio
from typing import TYPE_CHECKING, Any

import pytest
from androidtvremote2 import CannotConnect, ConnectionClosed, InvalidAuth

from cathode_sidecar.remote import RemoteManager, RemoteUnavailableError
from cathode_sidecar.validation import TimeoutBudgetExhaustedError

if TYPE_CHECKING:
    from collections.abc import Callable


class FakeRemoteClient:
    """Deterministic fake AndroidTVRemote adapter for hardware-free tests."""

    def __init__(self, connect_outcomes: list[Exception | None] | None = None) -> None:
        self.connect_outcomes: list[Exception | None] = list(connect_outcomes or [])
        self.connect_calls = 0
        self.disconnect_calls = 0
        self.reset_ssl_calls = 0
        self.events: list[tuple[str, Any]] = []

        self.is_on: bool | None = None
        self.current_app: str | None = None
        self.volume_info: dict[str, Any] | None = None

        self._is_on_cbs: list[Callable[[bool], None]] = []
        self._app_cbs: list[Callable[[str], None]] = []
        self._vol_cbs: list[Callable[[dict[str, Any]], None]] = []

        self._open = False
        self._disconnect_future: asyncio.Future[Exception | None] | None = None
        self.connected_event = asyncio.Event()
        self.fail_next_send: Exception | None = None

    def add_is_on_updated_callback(self, callback: Callable[[bool], None]) -> None:
        self._is_on_cbs.append(callback)

    def add_current_app_updated_callback(self, callback: Callable[[str], None]) -> None:
        self._app_cbs.append(callback)

    def add_volume_info_updated_callback(self, callback: Callable[[dict[str, Any]], None]) -> None:
        self._vol_cbs.append(callback)

    def emit_is_on(self, value: bool) -> None:
        self.is_on = value
        for cb in self._is_on_cbs:
            cb(value)

    def emit_current_app(self, app: str) -> None:
        self.current_app = app
        for cb in self._app_cbs:
            cb(app)

    def emit_volume_info(self, level: int, max_vol: int, muted: bool) -> None:
        self.volume_info = {"level": level, "max": max_vol, "muted": muted}
        for cb in self._vol_cbs:
            cb(self.volume_info)

    async def connect(self, timeout: float) -> None:
        self.connect_calls += 1
        outcome = self.connect_outcomes.pop(0) if self.connect_outcomes else None
        if outcome is not None:
            self._open = False
            raise outcome
        self._open = True
        self._disconnect_future = asyncio.get_running_loop().create_future()
        self.connected_event.set()

    async def wait_disconnected(self) -> Exception | None:
        assert self._disconnect_future is not None
        return await self._disconnect_future

    def trigger_disconnect(self, exc: Exception | None = None) -> None:
        self._open = False
        self.connected_event.clear()
        if self._disconnect_future is not None and not self._disconnect_future.done():
            self._disconnect_future.set_result(exc)

    def is_transport_open(self) -> bool:
        return self._open

    def disconnect(self) -> None:
        self.disconnect_calls += 1
        self._open = False
        self.connected_event.clear()

    def reset_ssl_context(self) -> None:
        self.reset_ssl_calls += 1

    def _check_send(self) -> None:
        if self.fail_next_send is not None:
            exc = self.fail_next_send
            self.fail_next_send = None
            self._open = False
            raise exc
        if not self._open:
            raise ConnectionClosed("transport closed")

    def send_key_command(self, key_code: str) -> None:
        self._check_send()
        self.events.append(("key", key_code))

    def send_text(self, text: str) -> None:
        self._check_send()
        self.events.append(("text", text))

    def send_launch_app_command(self, target: str) -> None:
        self._check_send()
        self.events.append(("launch", target))


async def test_cached_state_updates_and_initial_sync() -> None:
    client = FakeRemoteClient()
    client.is_on = True
    client.current_app = "com.google.android.tvlauncher"
    client.volume_info = {"level": 14, "max": 25, "muted": False}

    manager = RemoteManager(client)
    assert manager.get_state() == {
        "power": None,
        "active_app": None,
        "volume": None,
        "muted": None,
        "connected": False,
    }

    await manager.start()
    await asyncio.wait_for(client.connected_event.wait(), timeout=1.0)
    await asyncio.sleep(0)

    assert manager.get_state() == {
        "power": True,
        "active_app": "com.google.android.tvlauncher",
        "volume": 14,
        "muted": False,
        "connected": True,
    }

    client.emit_is_on(False)
    client.emit_current_app("com.stremio.one")
    client.emit_volume_info(0, 25, True)
    assert manager.get_state() == {
        "power": False,
        "active_app": "com.stremio.one",
        "volume": 0,
        "muted": True,
        "connected": True,
    }

    await manager.stop()
    assert manager.get_state()["connected"] is False


async def test_exponential_backoff_startup_and_sleep_wake_cycle() -> None:
    recorded_sleeps: list[float] = []

    async def fast_sleep(delay: float) -> None:
        recorded_sleeps.append(delay)
        await asyncio.sleep(0)

    # 3 failures on startup -> connect -> TV sleeps (disconnect) -> 2 failures -> TV wakes (connect)
    client = FakeRemoteClient(
        connect_outcomes=[
            CannotConnect("asleep 1"),
            CannotConnect("asleep 2"),
            ConnectionClosed("asleep 3"),
            None,  # first successful connect
            CannotConnect("still sleeping 1"),
            CannotConnect("still sleeping 2"),
            None,  # woke up and reconnected
        ]
    )
    manager = RemoteManager(
        client,
        initial_backoff_s=0.5,
        max_backoff_s=2.0,
        backoff_multiplier=2.0,
        sleep_fn=fast_sleep,
    )

    await manager.start()
    await asyncio.wait_for(client.connected_event.wait(), timeout=1.0)
    await asyncio.sleep(0)

    assert manager.get_state()["connected"] is True
    # Startup backoff progression: 0.5 -> 1.0 -> 2.0 (capped)
    assert recorded_sleeps == [0.5, 1.0, 2.0]

    # Simulate TV entering sleep / idle disconnect
    client.trigger_disconnect(ConnectionClosed("TV went to sleep"))
    assert manager.get_state()["connected"] is False
    with pytest.raises(RemoteUnavailableError):
        await manager.launch("com.stremio.one")

    # Wait for wake reconnect
    await asyncio.wait_for(client.connected_event.wait(), timeout=1.0)
    await asyncio.sleep(0)
    assert manager.get_state()["connected"] is True

    # Backoff reset to 0.5 after successful connect, then doubled on sleep failures: 0.5 -> 1.0 -> 2.0
    assert recorded_sleeps == [0.5, 1.0, 2.0, 0.5, 1.0, 2.0]

    # Controls work immediately after wake reconnect
    await manager.launch("com.stremio.one")
    assert client.events == [("launch", "com.stremio.one")]

    await manager.stop()


async def test_invalid_auth_resets_ssl_and_recovers() -> None:
    recorded_sleeps: list[float] = []

    async def fast_sleep(delay: float) -> None:
        recorded_sleeps.append(delay)
        await asyncio.sleep(0)

    client = FakeRemoteClient(connect_outcomes=[InvalidAuth("unpaired"), None])
    manager = RemoteManager(
        client,
        initial_backoff_s=0.5,
        max_backoff_s=30.0,
        sleep_fn=fast_sleep,
    )

    await manager.start()
    await asyncio.wait_for(client.connected_event.wait(), timeout=1.0)
    await asyncio.sleep(0)

    assert client.reset_ssl_calls == 1
    assert recorded_sleeps == [30.0]
    assert manager.auth_failed is False
    assert manager.get_state()["connected"] is True

    await manager.stop()


async def test_controls_are_serialized_and_state_does_not_block() -> None:
    gate = asyncio.Event()
    entered_sleep = asyncio.Event()

    async def controlled_sleep(_delay: float) -> None:
        entered_sleep.set()
        await gate.wait()

    client = FakeRemoteClient()
    manager = RemoteManager(client, sleep_fn=controlled_sleep)
    await manager.start()
    await asyncio.wait_for(client.connected_event.wait(), timeout=1.0)
    await asyncio.sleep(0)

    batch_task = asyncio.create_task(
        manager.send_keys(("KEYCODE_DPAD_DOWN", "KEYCODE_DPAD_CENTER"), delay_ms=40)
    )
    await asyncio.wait_for(entered_sleep.wait(), timeout=1.0)

    # Start concurrent launch while key batch is mid-flight
    launch_task = asyncio.create_task(manager.launch("com.stremio.one"))
    await asyncio.sleep(0)

    # State read stays instant and non-blocking even while control lock is held
    assert manager.get_state()["connected"] is True
    # Launch must not have interleaved before batch completes
    assert client.events == [("key", "KEYCODE_DPAD_DOWN")]

    gate.set()
    await asyncio.gather(batch_task, launch_task)
    assert client.events == [
        ("key", "KEYCODE_DPAD_DOWN"),
        ("key", "KEYCODE_DPAD_CENTER"),
        ("launch", "com.stremio.one"),
    ]

    await manager.stop()


async def test_timeout_budget_preflight_and_lock_contention() -> None:
    client = FakeRemoteClient()
    manager = RemoteManager(client, submit_delay_ms=50)
    await manager.start()
    await asyncio.wait_for(client.connected_event.wait(), timeout=1.0)
    await asyncio.sleep(0)

    # Preflight rejects before sending partial keys when required delay > budget
    with pytest.raises(TimeoutBudgetExhaustedError):
        await manager.send_keys(
            ("KEYCODE_DPAD_UP", "KEYCODE_DPAD_DOWN", "KEYCODE_DPAD_CENTER"),
            delay_ms=100,
            timeout_ms=150,  # needs 200ms of delays
        )
    assert client.events == []

    # Text with submit=True rejects before sending text when submit_delay_ms > budget
    with pytest.raises(TimeoutBudgetExhaustedError):
        await manager.send_text("Severance", submit=True, timeout_ms=20)
    assert client.events == []

    # Lock contention respects caller's X-Timeout-Ms budget
    hold_task = asyncio.create_task(
        manager.send_keys(("KEYCODE_DPAD_UP", "KEYCODE_DPAD_DOWN"), delay_ms=200, timeout_ms=2000)
    )
    await asyncio.sleep(0.02)
    with pytest.raises(TimeoutBudgetExhaustedError):
        await manager.launch("com.stremio.one", timeout_ms=30)
    await hold_task

    await manager.stop()


async def test_send_text_with_and_without_submit_and_mid_batch_disconnect() -> None:
    client = FakeRemoteClient()
    manager = RemoteManager(client, submit_delay_ms=10)
    await manager.start()
    await asyncio.wait_for(client.connected_event.wait(), timeout=1.0)
    await asyncio.sleep(0)

    await manager.send_text("hello", submit=False)
    await manager.send_text("world", submit=True)
    assert client.events == [
        ("text", "hello"),
        ("text", "world"),
        ("key", "KEYCODE_ENTER"),
    ]

    # Disconnect mid-operation raises RemoteUnavailableError and flips connected=False
    client.fail_next_send = ConnectionClosed("socket dropped")
    with pytest.raises(RemoteUnavailableError):
        await manager.launch("com.stremio.one")
    assert manager.get_state()["connected"] is False

    await manager.stop()
