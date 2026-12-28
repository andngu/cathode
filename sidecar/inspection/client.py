"""Authenticated async InspectionClient for Phase 1 (ARC MCP) and Phase 2 (native REST)."""

from __future__ import annotations

import asyncio
import itertools
import time
from collections.abc import AsyncIterator, Callable
from typing import Any, TypeVar

import aiohttp

from .config import InspectionConfig, InspectionMode
from .errors import (
    ActionUnsupportedError,
    InspectionTimeoutError,
    InspectionUnavailableError,
    InspectionUpstreamError,
    InvalidRequestError,
)
from .imaging import scale_screenshot
from .models import ActionResult, NormalizedNode, ScreenshotResult
from .parser import parse_native_nodes, parse_screen_state_tsv, strip_untrusted_warning

VALID_ACTIONS = frozenset({"focus", "click"})

# Upstream ARC MCP error phrases indicating the inspection backend itself is unavailable.
_UNAVAILABLE_ERROR_MARKERS = (
    "accessibility service not enabled",
    "accessibility service is not enabled",
    "accessibility service is not available",
    "accessibility service not ready",
    "screen capture not available",
    "screenshot capability not available",
    "the mcp server is stopping",
    "privacy mode unavailable",
)

# Transient screenshot/transition errors safe to retry once within timeout budget.
_TRANSIENT_SCREENSHOT_MARKERS = (
    "interval",
    "transitioning",
    "timed out",
    "screenshot capture failed",
)

T = TypeVar("T")


def _tree_fingerprint(nodes: list[NormalizedNode]) -> tuple[NormalizedNode, ...]:
    return tuple(nodes)


class InspectionClient:
    """Async accessibility inspection client for Cathode.

    Supports two backends selected by :class:`InspectionConfig.mode`:

    - **Phase 1 (``mcp``)**: Talks to upstream ``danielealbano/android-remote-control-mcp``
      over stateless Streamable HTTP (``POST /mcp`` with JSON-RPC 2.0 and Bearer auth).
    - **Phase 2 (``native``)**: Talks to a native Cathode REST service on the TV
      exposing ``GET /tree``, ``POST /action``, and ``GET /screenshot`` with Bearer auth.

    Fails closed whenever ``CATHODE_INSPECTION_URL`` or ``CATHODE_INSPECTION_TOKEN``
    is missing or invalid.
    """

    def __init__(
        self,
        config: InspectionConfig,
        *,
        session: aiohttp.ClientSession | None = None,
    ) -> None:
        self._config = config
        self._session = session
        self._owns_session = session is None
        self._rpc_id = itertools.count(1)
        self._focus_tool_supported: bool | None = None
        self._screenshot_lock = asyncio.Lock()
        self._last_screenshot_ended_monotonic: float | None = None

    @classmethod
    def from_env(cls, *, session: aiohttp.ClientSession | None = None) -> InspectionClient:
        """Create a client configured from ``CATHODE_INSPECTION_*`` environment variables."""
        return cls(InspectionConfig.from_env(), session=session)

    @property
    def config(self) -> InspectionConfig:
        return self._config

    @property
    def is_configured(self) -> bool:
        return self._config.is_configured

    async def __aenter__(self) -> InspectionClient:
        return self

    async def __aexit__(self, *_: object) -> None:
        await self.close()

    async def close(self) -> None:
        """Close the underlying ``aiohttp.ClientSession`` if owned by this client."""
        if self._owns_session and self._session is not None and not self._session.closed:
            await self._session.close()
        self._session = None

    def _get_session(self) -> aiohttp.ClientSession:
        if self._session is None or self._session.closed:
            self._session = aiohttp.ClientSession()
            self._owns_session = True
        return self._session

    def _resolve_timeout_s(self, timeout_ms: int | None) -> float:
        ms = self._config.default_timeout_ms if timeout_ms is None else timeout_ms
        if ms <= 0:
            raise InvalidRequestError("Timeout must be a positive number of milliseconds")
        return ms / 1000.0

    # ------------------------------------------------------------------
    # Public Inspection Operations
    # ------------------------------------------------------------------

    async def get_tree(self, *, timeout_ms: int | None = None) -> list[NormalizedNode]:
        """Fetch and normalize the current flat accessibility node list."""
        self._config.require_configured()
        timeout_s = self._resolve_timeout_s(timeout_ms)
        try:
            async with asyncio.timeout(timeout_s):
                if self._config.mode is InspectionMode.NATIVE:
                    return await self._native_get_tree(timeout_ms=int(timeout_s * 1000))
                return await self._mcp_get_tree(timeout_s=timeout_s)
        except TimeoutError as exc:
            raise InspectionTimeoutError(
                f"Timed out fetching accessibility tree after {int(timeout_s * 1000)}ms"
            ) from exc

    async def perform_action(
        self,
        node_id: str,
        action: str,
        *,
        timeout_ms: int | None = None,
    ) -> ActionResult:
        """Perform ``focus`` or ``click`` on the node identified by ``node_id``."""
        if not isinstance(node_id, str) or not node_id.strip():
            raise InvalidRequestError("Field 'id' must be a non-empty string")
        if not isinstance(action, str) or action not in VALID_ACTIONS:
            raise InvalidRequestError("Field 'action' must be 'focus' or 'click'")

        self._config.require_configured()
        timeout_s = self._resolve_timeout_s(timeout_ms)
        try:
            async with asyncio.timeout(timeout_s):
                if self._config.mode is InspectionMode.NATIVE:
                    return await self._native_perform_action(
                        node_id, action, timeout_ms=int(timeout_s * 1000)
                    )
                return await self._mcp_perform_action(node_id, action, timeout_s=timeout_s)
        except TimeoutError as exc:
            raise InspectionTimeoutError(
                f"Timed out performing '{action}' after {int(timeout_s * 1000)}ms"
            ) from exc

    async def get_screenshot(
        self,
        *,
        max_width: int | None = None,
        timeout_ms: int | None = None,
    ) -> ScreenshotResult:
        """Capture a screenshot and proportionally downscale to ``max_width`` if wider."""
        if max_width is not None and (isinstance(max_width, bool) or not isinstance(max_width, int) or max_width <= 0):
            raise InvalidRequestError("Parameter 'max_width' must be a positive integer")

        self._config.require_configured()
        timeout_s = self._resolve_timeout_s(timeout_ms)
        try:
            async with asyncio.timeout(timeout_s):
                if self._config.mode is InspectionMode.NATIVE:
                    raw = await self._native_get_screenshot(
                        max_width=max_width, timeout_ms=int(timeout_s * 1000)
                    )
                else:
                    raw = await self._mcp_get_screenshot(timeout_s=timeout_s)
                return scale_screenshot(raw, max_width)
        except TimeoutError as exc:
            raise InspectionTimeoutError(
                f"Timed out capturing screenshot after {int(timeout_s * 1000)}ms"
            ) from exc

    # ------------------------------------------------------------------
    # Polling Helpers (Mode-agnostic across Phase 1 MCP & Phase 2 Native)
    # ------------------------------------------------------------------

    async def poll_until(
        self,
        predicate: Callable[[list[NormalizedNode]], T | None],
        *,
        timeout_ms: int | None = None,
        interval_ms: int = 250,
        retry_transient: bool = True,
    ) -> tuple[list[NormalizedNode], T]:
        """Poll ``get_tree()`` until ``predicate(nodes)`` returns a truthy result."""
        if interval_ms <= 0:
            raise InvalidRequestError("interval_ms must be positive")
        self._config.require_configured()
        timeout_s = self._resolve_timeout_s(timeout_ms)
        deadline = time.monotonic() + timeout_s
        interval_s = interval_ms / 1000.0

        while True:
            remaining_s = deadline - time.monotonic()
            if remaining_s <= 0:
                raise InspectionTimeoutError(
                    f"Polling condition not met within {int(timeout_s * 1000)}ms"
                )
            try:
                nodes = await self.get_tree(timeout_ms=max(1, int(remaining_s * 1000)))
                matched = predicate(nodes)
                if matched:
                    return nodes, matched
            except InspectionUnavailableError:
                raise
            except (InspectionUpstreamError, InspectionTimeoutError):
                if not retry_transient:
                    raise
                if time.monotonic() >= deadline:
                    raise InspectionTimeoutError(
                        f"Polling condition not met within {int(timeout_s * 1000)}ms"
                    )

            remaining_s = deadline - time.monotonic()
            if remaining_s <= 0:
                raise InspectionTimeoutError(
                    f"Polling condition not met within {int(timeout_s * 1000)}ms"
                )
            await asyncio.sleep(min(interval_s, remaining_s))

    async def wait_for_node(
        self,
        predicate: Callable[[NormalizedNode], bool],
        *,
        timeout_ms: int | None = None,
        interval_ms: int = 250,
    ) -> NormalizedNode:
        """Poll until a normalized node matching ``predicate`` appears."""
        def _find(nodes: list[NormalizedNode]) -> NormalizedNode | None:
            for node in nodes:
                if predicate(node):
                    return node
            return None

        _, matched = await self.poll_until(
            _find,
            timeout_ms=timeout_ms,
            interval_ms=interval_ms,
        )
        return matched

    async def wait_for_idle(
        self,
        *,
        timeout_ms: int | None = None,
        interval_ms: int = 250,
        stable_checks: int = 2,
    ) -> list[NormalizedNode]:
        """Poll until ``stable_checks`` consecutive tree reads match identically."""
        if stable_checks < 2:
            raise InvalidRequestError("stable_checks must be at least 2")
        if interval_ms <= 0:
            raise InvalidRequestError("interval_ms must be positive")

        self._config.require_configured()
        timeout_s = self._resolve_timeout_s(timeout_ms)
        deadline = time.monotonic() + timeout_s
        interval_s = interval_ms / 1000.0

        last_fp: tuple[NormalizedNode, ...] | None = None
        consecutive = 0

        while True:
            remaining_s = deadline - time.monotonic()
            if remaining_s <= 0:
                raise InspectionTimeoutError(
                    f"UI did not settle within {int(timeout_s * 1000)}ms"
                )
            nodes = await self.get_tree(timeout_ms=max(1, int(remaining_s * 1000)))
            fp = _tree_fingerprint(nodes)
            if fp == last_fp:
                consecutive += 1
                if consecutive >= stable_checks:
                    return nodes
            else:
                last_fp = fp
                consecutive = 1

            remaining_s = deadline - time.monotonic()
            if remaining_s <= 0:
                raise InspectionTimeoutError(
                    f"UI did not settle within {int(timeout_s * 1000)}ms"
                )
            await asyncio.sleep(min(interval_s, remaining_s))

    async def poll_changes(
        self,
        *,
        interval_ms: int = 250,
        timeout_ms: int | None = None,
    ) -> AsyncIterator[list[NormalizedNode]]:
        """Yield normalized node lists whenever the UI tree changes."""
        if interval_ms <= 0:
            raise InvalidRequestError("interval_ms must be positive")
        self._config.require_configured()
        interval_s = interval_ms / 1000.0
        deadline = None if timeout_ms is None else time.monotonic() + (timeout_ms / 1000.0)

        last_fp: tuple[NormalizedNode, ...] | None = None
        while True:
            if deadline is not None:
                remaining_s = deadline - time.monotonic()
                if remaining_s <= 0:
                    return
                req_timeout_ms = min(self._config.default_timeout_ms, max(1, int(remaining_s * 1000)))
            else:
                req_timeout_ms = self._config.default_timeout_ms

            nodes = await self.get_tree(timeout_ms=req_timeout_ms)
            fp = _tree_fingerprint(nodes)
            if fp != last_fp:
                last_fp = fp
                yield nodes

            if deadline is not None:
                remaining_s = deadline - time.monotonic()
                if remaining_s <= 0:
                    return
                await asyncio.sleep(min(interval_s, remaining_s))
            else:
                await asyncio.sleep(interval_s)

    # ------------------------------------------------------------------
    # Phase 1: Upstream android-remote-control-mcp Streamable HTTP
    # ------------------------------------------------------------------

    def _mcp_tool_name(self, base_name: str) -> str:
        return f"{self._config.tool_prefix}{base_name}"

    async def _mcp_request(
        self,
        method: str,
        params: dict[str, Any] | None,
        *,
        timeout_s: float,
    ) -> dict[str, Any]:
        _, token = self._config.require_configured()
        endpoint = self._config.mcp_endpoint
        payload: dict[str, Any] = {
            "jsonrpc": "2.0",
            "id": next(self._rpc_id),
            "method": method,
        }
        if params is not None:
            payload["params"] = params

        headers = {
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
            # Required by MCP Streamable HTTP & upstream Ktor StreamableHttpServerTransport.
            "Accept": "application/json, text/event-stream",
        }
        session = self._get_session()
        try:
            async with session.post(
                endpoint,
                json=payload,
                headers=headers,
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=timeout_s),
            ) as resp:
                status = resp.status
                body_text = await resp.text()
        except TimeoutError:
            raise
        except aiohttp.ServerTimeoutError as exc:
            raise InspectionTimeoutError("Upstream MCP request timed out") from exc
        except (aiohttp.ClientConnectorError, aiohttp.ClientOSError, OSError) as exc:
            raise InspectionUnavailableError(
                f"Unable to reach upstream MCP server: {exc}"
            ) from exc
        except aiohttp.ClientError as exc:
            raise InspectionUpstreamError(f"HTTP client error talking to MCP server: {exc}") from exc

        if status in (401, 403):
            raise InspectionUnavailableError(
                f"Upstream MCP server rejected bearer token (HTTP {status})"
            )
        if status == 503:
            raise InspectionUnavailableError("Upstream MCP server returned HTTP 503")
        if status == 504:
            raise InspectionTimeoutError("Upstream MCP server returned HTTP 504")
        if not (200 <= status < 300):
            raise InspectionUpstreamError(
                f"Upstream MCP server returned HTTP {status}"
            )

        try:
            data = await asyncio.to_thread(_loads_json_object, body_text)
        except ValueError as exc:
            raise InspectionUpstreamError(f"Upstream MCP response is not valid JSON: {exc}") from exc

        if "error" in data and data["error"] is not None:
            err = data["error"]
            msg = err.get("message", "Unknown JSON-RPC error") if isinstance(err, dict) else str(err)
            code = err.get("code") if isinstance(err, dict) else None
            raise InspectionUpstreamError(f"Upstream MCP JSON-RPC error ({code}): {msg}")

        result = data.get("result")
        if not isinstance(result, dict):
            raise InspectionUpstreamError("Upstream MCP response missing 'result' object")
        return result

    async def _mcp_call_tool(
        self,
        base_tool_name: str,
        arguments: dict[str, Any],
        *,
        timeout_s: float,
    ) -> dict[str, Any]:
        return await self._mcp_request(
            "tools/call",
            {"name": self._mcp_tool_name(base_tool_name), "arguments": arguments},
            timeout_s=timeout_s,
        )

    @staticmethod
    def _extract_mcp_text(result: dict[str, Any]) -> str:
        content = result.get("content")
        if not isinstance(content, list):
            return ""
        texts: list[str] = []
        for item in content:
            if isinstance(item, dict) and item.get("type") == "text" and isinstance(item.get("text"), str):
                texts.append(item["text"])
        return "\n".join(texts)

    @staticmethod
    def _extract_mcp_image(result: dict[str, Any]) -> ScreenshotResult | None:
        content = result.get("content")
        if not isinstance(content, list):
            return None
        for item in content:
            if (
                isinstance(item, dict)
                and item.get("type") == "image"
                and isinstance(item.get("data"), str)
                and item["data"]
            ):
                mime = item.get("mimeType")
                mime_str = mime if isinstance(mime, str) and mime else "image/jpeg"
                return ScreenshotResult(data=item["data"], mime_type=mime_str)
        return None

    @staticmethod
    def _is_unavailable_tool_error(message: str) -> bool:
        lowered = message.lower()
        return any(marker in lowered for marker in _UNAVAILABLE_ERROR_MARKERS)

    async def _mcp_get_tree(self, *, timeout_s: float) -> list[NormalizedNode]:
        for attempt in range(2):
            nodes: list[NormalizedNode] = []
            seen_ids: set[str] = set()
            cursor: str | None = None
            restarted = False

            for _ in range(self._config.max_pages):
                args: dict[str, Any]
                if cursor is None:
                    args = {
                        "include_screenshot": False,
                        "include_offscreen": True,
                        "include_hierarchy": False,
                    }
                else:
                    args = {"cursor": cursor}

                result = await self._mcp_call_tool("get_screen_state", args, timeout_s=timeout_s)
                text = self._extract_mcp_text(result)

                if result.get("isError") is True:
                    cleaned_err = strip_untrusted_warning(text).strip() or "get_screen_state failed"
                    if self._is_unavailable_tool_error(cleaned_err):
                        raise InspectionUnavailableError(cleaned_err)
                    raise InspectionUpstreamError(cleaned_err)

                page = parse_screen_state_tsv(text)
                if page.snapshot_expired and cursor is not None and attempt == 0:
                    restarted = True
                    break

                for node in page.nodes:
                    if node.id not in seen_ids:
                        seen_ids.add(node.id)
                        nodes.append(node)

                if page.next_cursor and page.page < page.total_pages:
                    cursor = page.next_cursor
                else:
                    return nodes

            if not restarted:
                return nodes

        return []

    async def _mcp_supports_focus_tool(self, *, timeout_s: float) -> bool:
        if self._focus_tool_supported is not None:
            return self._focus_tool_supported

        result = await self._mcp_request("tools/list", {}, timeout_s=timeout_s)
        tools = result.get("tools")
        if not isinstance(tools, list):
            self._focus_tool_supported = False
            return False

        expected = self._mcp_tool_name("focus_node")
        found = any(
            isinstance(tool, dict) and tool.get("name") == expected
            for tool in tools
        )
        self._focus_tool_supported = found
        return found

    async def _mcp_perform_action(
        self,
        node_id: str,
        action: str,
        *,
        timeout_s: float,
    ) -> ActionResult:
        if action == "click":
            tool_name = "click_node"
        elif action == "focus":
            if not await self._mcp_supports_focus_tool(timeout_s=timeout_s):
                raise ActionUnsupportedError(
                    "Upstream android-remote-control-mcp does not expose a standalone "
                    "'focus_node' MCP tool; use 'click', remote D-pad navigation, or "
                    "Phase 2 native mode (CATHODE_INSPECTION_MODE=native)."
                )
            tool_name = "focus_node"
        else:
            raise InvalidRequestError(f"Unsupported action: {action!r}")

        result = await self._mcp_call_tool(tool_name, {"node_id": node_id}, timeout_s=timeout_s)
        if result.get("isError") is True:
            err_text = strip_untrusted_warning(self._extract_mcp_text(result)).strip()
            if self._is_unavailable_tool_error(err_text):
                raise InspectionUnavailableError(err_text)
            return ActionResult(ok=False)
        return ActionResult(ok=True)

    async def _mcp_get_screenshot(self, *, timeout_s: float) -> ScreenshotResult:
        min_interval_s = self._config.screenshot_min_interval_ms / 1000.0
        async with self._screenshot_lock:
            for attempt in range(2):
                if self._last_screenshot_ended_monotonic is not None and min_interval_s > 0:
                    elapsed = time.monotonic() - self._last_screenshot_ended_monotonic
                    wait_s = min_interval_s - elapsed
                    if wait_s > 0:
                        await asyncio.sleep(wait_s)

                try:
                    result = await self._mcp_call_tool(
                        "get_screen_state",
                        {
                            "include_screenshot": True,
                            "annotate": False,
                            "include_offscreen": False,
                            "include_hierarchy": False,
                        },
                        timeout_s=timeout_s,
                    )
                finally:
                    self._last_screenshot_ended_monotonic = time.monotonic()

                if result.get("isError") is True:
                    err_text = strip_untrusted_warning(self._extract_mcp_text(result)).strip()
                    if self._is_unavailable_tool_error(err_text):
                        raise InspectionUnavailableError(err_text)
                    lowered = err_text.lower()
                    if attempt == 0 and any(m in lowered for m in _TRANSIENT_SCREENSHOT_MARKERS):
                        continue
                    raise InspectionUpstreamError(err_text or "Screenshot capture failed")

                image = self._extract_mcp_image(result)
                if image is None:
                    raise InspectionUnavailableError(
                        "Upstream MCP server returned no screenshot image "
                        "(verify include_screenshot parameter is enabled in ARC MCP settings)"
                    )
                return image

        raise InspectionUpstreamError("Screenshot capture failed after retry")

    # ------------------------------------------------------------------
    # Phase 2: Native TV REST Service (CATHODE_INSPECTION_MODE=native)
    # ------------------------------------------------------------------

    async def _native_request_json(
        self,
        method: str,
        path: str,
        *,
        params: dict[str, str] | None = None,
        json_body: dict[str, Any] | None = None,
        timeout_ms: int,
    ) -> Any:
        _, token = self._config.require_configured()
        url = f"{self._config.native_base_url}{path}"
        headers = {
            "Authorization": f"Bearer {token}",
            "Accept": "application/json",
            "X-Timeout-Ms": str(timeout_ms),
        }
        session = self._get_session()
        try:
            async with session.request(
                method,
                url,
                params=params,
                json=json_body,
                headers=headers,
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=timeout_ms / 1000.0),
            ) as resp:
                status = resp.status
                body_text = await resp.text()
        except TimeoutError:
            raise
        except aiohttp.ServerTimeoutError as exc:
            raise InspectionTimeoutError("Native inspection request timed out") from exc
        except (aiohttp.ClientConnectorError, aiohttp.ClientOSError, OSError) as exc:
            raise InspectionUnavailableError(
                f"Unable to reach native inspection server: {exc}"
            ) from exc
        except aiohttp.ClientError as exc:
            raise InspectionUpstreamError(
                f"HTTP client error talking to native inspection server: {exc}"
            ) from exc

        if status in (401, 403):
            raise InspectionUnavailableError(
                f"Native inspection server rejected bearer token (HTTP {status})"
            )

        parsed_body: Any = None
        if body_text:
            try:
                parsed_body = await asyncio.to_thread(_loads_json_any, body_text)
            except ValueError:
                parsed_body = None

        if not (200 <= status < 300):
            detail = _extract_error_detail(parsed_body, status)
            if status == 503:
                raise InspectionUnavailableError(detail)
            if status == 504:
                raise InspectionTimeoutError(detail)
            if status == 501:
                raise ActionUnsupportedError(detail)
            if status in (400, 422):
                raise InvalidRequestError(detail)
            raise InspectionUpstreamError(detail)

        if parsed_body is None:
            raise InspectionUpstreamError("Native inspection server returned invalid JSON")
        return parsed_body

    async def _native_get_tree(self, *, timeout_ms: int) -> list[NormalizedNode]:
        payload = await self._native_request_json("GET", "/tree", timeout_ms=timeout_ms)
        return parse_native_nodes(payload)

    async def _native_perform_action(
        self,
        node_id: str,
        action: str,
        *,
        timeout_ms: int,
    ) -> ActionResult:
        payload = await self._native_request_json(
            "POST",
            "/action",
            json_body={"id": node_id, "action": action},
            timeout_ms=timeout_ms,
        )
        if not isinstance(payload, dict) or not isinstance(payload.get("ok"), bool):
            raise InspectionUpstreamError("Native /action response must be {'ok': bool}")
        return ActionResult(ok=payload["ok"])

    async def _native_get_screenshot(
        self,
        *,
        max_width: int | None,
        timeout_ms: int,
    ) -> ScreenshotResult:
        params = {"max_width": str(max_width)} if max_width is not None else None
        payload = await self._native_request_json(
            "GET",
            "/screenshot",
            params=params,
            timeout_ms=timeout_ms,
        )
        if (
            not isinstance(payload, dict)
            or not isinstance(payload.get("data"), str)
            or not payload["data"]
            or not isinstance(payload.get("mimeType"), str)
            or not payload["mimeType"]
        ):
            raise InspectionUpstreamError(
                "Native /screenshot response must be {'data': base64, 'mimeType': string}"
            )
        return ScreenshotResult(data=payload["data"], mime_type=payload["mimeType"])


def _loads_json_any(text: str) -> Any:
    import json

    return json.loads(text)


def _loads_json_object(text: str) -> dict[str, Any]:
    obj = _loads_json_any(text)
    if not isinstance(obj, dict):
        raise ValueError("Expected JSON object")
    return obj


def _extract_error_detail(parsed_body: Any, status: int) -> str:
    if isinstance(parsed_body, dict):
        for key in ("detail", "message", "error"):
            val = parsed_body.get(key)
            if isinstance(val, str) and val.strip():
                return val.strip()
    return f"Native inspection server returned HTTP {status}"
