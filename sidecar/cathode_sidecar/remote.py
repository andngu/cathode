"""Persistent Android TV Remote v2 connection manager, state cache, and serialized controls."""

from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Protocol

from androidtvremote2 import AndroidTVRemote, CannotConnect, ConnectionClosed, InvalidAuth

from .config import (
    DEFAULT_BACKOFF_MULTIPLIER,
    DEFAULT_CONNECT_TIMEOUT_S,
    DEFAULT_DELAY_MS,
    DEFAULT_INITIAL_BACKOFF_S,
    DEFAULT_MAX_BACKOFF_S,
    DEFAULT_SUBMIT_DELAY_MS,
    DEFAULT_TIMEOUT_MS,
    SidecarConfig,
)
from .validation import TimeoutBudgetExhaustedError

if TYPE_CHECKING:
    from collections.abc import Awaitable, Callable

    from androidtvremote2 import VolumeInfo

LOGGER = logging.getLogger("cathode_sidecar.remote")


class RemoteUnavailableError(RuntimeError):
    """Raised when a control operation cannot run because the TV is disconnected."""


@dataclass
class TVState:
    """Cached Android TV state served by GET /state."""

    power: bool | None = None
    active_app: str | None = None
    volume: int | None = None
    muted: bool | None = None
    connected: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {
            "power": self.power,
            "active_app": self.active_app,
            "volume": self.volume,
            "muted": self.muted,
            "connected": self.connected,
        }


class RemoteClient(Protocol):
    """Minimal protocol required from an AndroidTVRemote adapter or test double."""

    @property
    def is_on(self) -> bool | None: ...

    @property
    def current_app(self) -> str | None: ...

    @property
    def volume_info(self) -> VolumeInfo | None: ...

    def add_is_on_updated_callback(self, callback: Callable[[bool], None]) -> None: ...

    def add_current_app_updated_callback(self, callback: Callable[[str], None]) -> None: ...

    def add_volume_info_updated_callback(self, callback: Callable[[VolumeInfo], None]) -> None: ...

    async def connect(self, timeout: float) -> None: ...

    async def wait_disconnected(self) -> Exception | None: ...

    def is_transport_open(self) -> bool: ...

    def disconnect(self) -> None: ...

    def reset_ssl_context(self) -> None: ...

    def send_key_command(self, key_code: str) -> None: ...

    def send_text(self, text: str) -> None: ...

    def send_launch_app_command(self, target: str) -> None: ...


class AndroidTVRemoteAdapter:
    """Thin adapter over pinned androidtvremote2==0.3.3 AndroidTVRemote."""

    def __init__(self, remote: AndroidTVRemote) -> None:
        self._remote = remote

    @classmethod
    def from_config(
        cls,
        config: SidecarConfig,
        loop: asyncio.AbstractEventLoop | None = None,
    ) -> AndroidTVRemoteAdapter:
        remote = AndroidTVRemote(
            client_name=config.client_name,
            certfile=str(config.cert_file),
            keyfile=str(config.key_file),
            host=config.tv_host,
            api_port=config.api_port,
            pair_port=config.pair_port,
            loop=loop,
            enable_ime=config.enable_ime,
            enable_voice=False,
        )
        return cls(remote)

    @property
    def is_on(self) -> bool | None:
        return self._remote.is_on

    @property
    def current_app(self) -> str | None:
        return self._remote.current_app

    @property
    def volume_info(self) -> VolumeInfo | None:
        return self._remote.volume_info

    def add_is_on_updated_callback(self, callback: Callable[[bool], None]) -> None:
        self._remote.add_is_on_updated_callback(callback)

    def add_current_app_updated_callback(self, callback: Callable[[str], None]) -> None:
        self._remote.add_current_app_updated_callback(callback)

    def add_volume_info_updated_callback(self, callback: Callable[[VolumeInfo], None]) -> None:
        self._remote.add_volume_info_updated_callback(callback)

    async def connect(self, timeout: float) -> None:
        try:
            await asyncio.wait_for(self._remote.async_connect(), timeout=timeout)
        except TimeoutError as exc:
            self._remote.disconnect()
            raise CannotConnect(
                f"Timed out connecting to {self._remote.host} after {timeout:.1f}s"
            ) from exc

    async def wait_disconnected(self) -> Exception | None:
        proto = self._remote._remote_message_protocol
        if proto is None:
            return ConnectionClosed("Remote protocol not active")
        return await proto.on_con_lost

    def is_transport_open(self) -> bool:
        proto = self._remote._remote_message_protocol
        if proto is None:
            return False
        transport = proto.transport
        if transport is None or transport.is_closing():
            return False
        return not proto.on_con_lost.done()

    def disconnect(self) -> None:
        self._remote.disconnect()

    def reset_ssl_context(self) -> None:
        self._remote._ssl_context = None

    def _require_open(self) -> None:
        if not self.is_transport_open():
            raise ConnectionClosed("TV remote transport is closed")

    def send_key_command(self, key_code: str) -> None:
        self._require_open()
        self._remote.send_key_command(key_code)

    def send_text(self, text: str) -> None:
        self._require_open()
        self._remote.send_text(text)

    def send_launch_app_command(self, target: str) -> None:
        self._require_open()
        self._remote.send_launch_app_command(target)


class RemoteManager:
    """Manages persistent mTLS remote connection, backoff reconnects, state cache, and controls."""

    def __init__(
        self,
        client: RemoteClient,
        *,
        connect_timeout_s: float = DEFAULT_CONNECT_TIMEOUT_S,
        initial_backoff_s: float = DEFAULT_INITIAL_BACKOFF_S,
        max_backoff_s: float = DEFAULT_MAX_BACKOFF_S,
        backoff_multiplier: float = DEFAULT_BACKOFF_MULTIPLIER,
        submit_delay_ms: int = DEFAULT_SUBMIT_DELAY_MS,
        sleep_fn: Callable[[float], Awaitable[None]] = asyncio.sleep,
        clock_fn: Callable[[], float] = time.monotonic,
    ) -> None:
        self._client = client
        self._connect_timeout_s = connect_timeout_s
        self._initial_backoff_s = initial_backoff_s
        self._max_backoff_s = max_backoff_s
        self._backoff_multiplier = backoff_multiplier
        self._submit_delay_ms = submit_delay_ms
        self._sleep = sleep_fn
        self._clock = clock_fn

        self._state = TVState()
        self._control_lock = asyncio.Lock()
        self._stop_event = asyncio.Event()
        self._supervisor_task: asyncio.Task[None] | None = None
        self._auth_failed = False
        self._last_error: str | None = None

        self._client.add_is_on_updated_callback(self._handle_is_on_updated)
        self._client.add_current_app_updated_callback(self._handle_current_app_updated)
        self._client.add_volume_info_updated_callback(self._handle_volume_info_updated)

    def _handle_is_on_updated(self, is_on: bool) -> None:
        self._state.power = bool(is_on)

    def _handle_current_app_updated(self, current_app: str) -> None:
        self._state.active_app = current_app or None

    def _handle_volume_info_updated(self, volume_info: VolumeInfo) -> None:
        self._state.volume = volume_info.get("level")
        self._state.muted = volume_info.get("muted")

    def _sync_state_from_client(self) -> None:
        if self._client.is_on is not None:
            self._state.power = bool(self._client.is_on)
        if self._client.current_app:
            self._state.active_app = self._client.current_app
        if self._client.volume_info is not None:
            self._state.volume = self._client.volume_info.get("level")
            self._state.muted = self._client.volume_info.get("muted")

    def get_state(self) -> dict[str, Any]:
        """Return zero-latency cached state snapshot."""
        if self._state.connected and not self._client.is_transport_open():
            self._state.connected = False
        return self._state.to_dict()

    @property
    def last_error(self) -> str | None:
        return self._last_error

    @property
    def auth_failed(self) -> bool:
        return self._auth_failed

    async def start(self) -> None:
        """Start the background persistent connection supervisor."""
        if self._supervisor_task is not None and not self._supervisor_task.done():
            return
        self._stop_event.clear()
        self._supervisor_task = asyncio.create_task(
            self._connection_loop(),
            name="cathode-remote-supervisor",
        )

    async def stop(self) -> None:
        """Stop the connection supervisor and close the remote socket."""
        self._stop_event.set()
        task = self._supervisor_task
        self._supervisor_task = None
        if task is not None and not task.done():
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass
        self._state.connected = False
        self._client.disconnect()

    async def _sleep_or_stop(self, delay_s: float) -> None:
        if self._stop_event.is_set():
            return
        sleep_task = asyncio.create_task(self._sleep(delay_s))
        stop_task = asyncio.create_task(self._stop_event.wait())
        try:
            done, pending = await asyncio.wait(
                {sleep_task, stop_task},
                return_when=asyncio.FIRST_COMPLETED,
            )
            for task in pending:
                task.cancel()
            for task in pending:
                try:
                    await task
                except asyncio.CancelledError:
                    pass
            # Propagate unexpected exceptions from sleep_fn
            if sleep_task in done and not sleep_task.cancelled():
                sleep_task.result()
        except BaseException:
            for task in (sleep_task, stop_task):
                if not task.done():
                    task.cancel()
            raise

    async def _connection_loop(self) -> None:
        backoff_s = self._initial_backoff_s
        while not self._stop_event.is_set():
            try:
                await self._client.connect(self._connect_timeout_s)
            except asyncio.CancelledError:
                raise
            except InvalidAuth as exc:
                self._state.connected = False
                self._auth_failed = True
                self._last_error = f"authentication failed; pairing required ({exc})"
                LOGGER.error("Android TV authentication failed; re-pairing may be required: %s", exc)
                self._client.disconnect()
                self._client.reset_ssl_context()
                await self._sleep_or_stop(self._max_backoff_s)
                backoff_s = self._initial_backoff_s
                continue
            except (CannotConnect, ConnectionClosed, TimeoutError, OSError) as exc:
                self._state.connected = False
                self._last_error = str(exc) or exc.__class__.__name__
                LOGGER.warning(
                    "Android TV connect failed (%s); retrying in %.2fs",
                    self._last_error,
                    backoff_s,
                )
                self._client.disconnect()
                await self._sleep_or_stop(backoff_s)
                backoff_s = min(backoff_s * self._backoff_multiplier, self._max_backoff_s)
                continue

            # Connected! Reset backoff for the next sleep/wake disconnect cycle.
            backoff_s = self._initial_backoff_s
            self._auth_failed = False
            self._last_error = None
            self._sync_state_from_client()
            self._state.connected = True
            LOGGER.info("Connected to Android TV remote")

            wait_disc = asyncio.create_task(self._client.wait_disconnected())
            wait_stop = asyncio.create_task(self._stop_event.wait())
            try:
                done, pending = await asyncio.wait(
                    {wait_disc, wait_stop},
                    return_when=asyncio.FIRST_COMPLETED,
                )
                for task in pending:
                    task.cancel()
                for task in pending:
                    try:
                        await task
                    except asyncio.CancelledError:
                        pass
                disc_exc = (
                    wait_disc.result()
                    if wait_disc in done and not wait_disc.cancelled()
                    else None
                )
            except asyncio.CancelledError:
                for task in (wait_disc, wait_stop):
                    if not task.done():
                        task.cancel()
                raise
            finally:
                self._state.connected = False
                self._client.disconnect()

            if self._stop_event.is_set():
                break

            self._last_error = str(disc_exc) if disc_exc else "connection closed"
            LOGGER.info(
                "Android TV connection lost (%s); reconnecting in %.2fs",
                self._last_error,
                backoff_s,
            )
            await self._sleep_or_stop(backoff_s)
            backoff_s = min(backoff_s * self._backoff_multiplier, self._max_backoff_s)

    def _remaining_seconds(self, deadline: float) -> float:
        return deadline - self._clock()

    def _require_connected(self) -> None:
        if not self._state.connected or not self._client.is_transport_open():
            self._state.connected = False
            if self._auth_failed:
                raise RemoteUnavailableError("TV remote authentication failed; pairing required")
            raise RemoteUnavailableError("TV remote is not connected")

    async def _sleep_bounded(self, duration_s: float, deadline: float) -> None:
        if duration_s <= 0:
            return
        remaining = self._remaining_seconds(deadline)
        if remaining <= 0 or duration_s > remaining:
            raise TimeoutBudgetExhaustedError("operation exceeded X-Timeout-Ms budget")
        try:
            async with asyncio.timeout(remaining):
                await self._sleep(duration_s)
        except TimeoutError as exc:
            raise TimeoutBudgetExhaustedError("operation exceeded X-Timeout-Ms budget") from exc

    async def _run_serialized(
        self,
        timeout_ms: int,
        action: Callable[[float], Awaitable[None]],
    ) -> None:
        deadline = self._clock() + (timeout_ms / 1000.0)
        remaining = self._remaining_seconds(deadline)
        if remaining <= 0:
            raise TimeoutBudgetExhaustedError("X-Timeout-Ms remaining budget is exhausted")

        acquired = False
        try:
            async with asyncio.timeout(remaining):
                await self._control_lock.acquire()
                acquired = True
        except TimeoutError as exc:
            raise TimeoutBudgetExhaustedError("timed out waiting for serialized TV control lock") from exc

        try:
            if self._remaining_seconds(deadline) <= 0:
                raise TimeoutBudgetExhaustedError("X-Timeout-Ms remaining budget is exhausted")
            await action(deadline)
        finally:
            if acquired:
                self._control_lock.release()

    async def launch(self, target: str, *, timeout_ms: int = DEFAULT_TIMEOUT_MS) -> None:
        """Launch an Android package ID or deep-link URI."""

        async def _do_launch(deadline: float) -> None:
            if self._remaining_seconds(deadline) <= 0:
                raise TimeoutBudgetExhaustedError("X-Timeout-Ms remaining budget is exhausted")
            self._require_connected()
            try:
                self._client.send_launch_app_command(target)
            except ConnectionClosed as exc:
                self._state.connected = False
                raise RemoteUnavailableError("TV remote connection lost during launch") from exc

        await self._run_serialized(timeout_ms, _do_launch)

    async def send_keys(
        self,
        keys: tuple[str, ...] | list[str],
        delay_ms: int = DEFAULT_DELAY_MS,
        *,
        timeout_ms: int = DEFAULT_TIMEOUT_MS,
    ) -> None:
        """Send a serialized batch of keycodes separated by delay_ms."""

        async def _do_keys(deadline: float) -> None:
            required_s = (len(keys) - 1) * (delay_ms / 1000.0)
            remaining = self._remaining_seconds(deadline)
            if remaining <= 0 or required_s > remaining:
                raise TimeoutBudgetExhaustedError(
                    "key batch duration exceeds remaining X-Timeout-Ms budget"
                )
            self._require_connected()
            for idx, key in enumerate(keys):
                if self._remaining_seconds(deadline) <= 0:
                    raise TimeoutBudgetExhaustedError("X-Timeout-Ms budget exhausted mid-batch")
                self._require_connected()
                try:
                    self._client.send_key_command(key)
                except ConnectionClosed as exc:
                    self._state.connected = False
                    raise RemoteUnavailableError(
                        "TV remote connection lost while sending keys"
                    ) from exc
                if idx < len(keys) - 1 and delay_ms > 0:
                    await self._sleep_bounded(delay_ms / 1000.0, deadline)

        await self._run_serialized(timeout_ms, _do_keys)

    async def send_text(
        self,
        text: str,
        submit: bool = False,
        *,
        timeout_ms: int = DEFAULT_TIMEOUT_MS,
    ) -> None:
        """Inject text into the focused input and optionally press Enter."""

        async def _do_text(deadline: float) -> None:
            submit_delay_s = (self._submit_delay_ms / 1000.0) if submit else 0.0
            remaining = self._remaining_seconds(deadline)
            if remaining <= 0 or (submit and submit_delay_s > remaining):
                raise TimeoutBudgetExhaustedError(
                    "text operation exceeds remaining X-Timeout-Ms budget"
                )
            self._require_connected()
            try:
                self._client.send_text(text)
            except ConnectionClosed as exc:
                self._state.connected = False
                raise RemoteUnavailableError("TV remote connection lost while sending text") from exc

            if submit:
                if submit_delay_s > 0:
                    await self._sleep_bounded(submit_delay_s, deadline)
                if self._remaining_seconds(deadline) <= 0:
                    raise TimeoutBudgetExhaustedError("X-Timeout-Ms budget exhausted before submit")
                self._require_connected()
                try:
                    self._client.send_key_command("KEYCODE_ENTER")
                except ConnectionClosed as exc:
                    self._state.connected = False
                    raise RemoteUnavailableError(
                        "TV remote connection lost while submitting text"
                    ) from exc

        await self._run_serialized(timeout_ms, _do_text)
