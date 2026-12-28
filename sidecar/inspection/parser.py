"""Parsers for upstream ARC MCP screen-state TSV and Phase 2 native JSON nodes."""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any

from .errors import InspectionUpstreamError
from .models import NormalizedNode, normalize_role

# Exact header line emitted by upstream CompactTreeFormatter.HEADER.
TSV_HEADER = "node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags"

# Exact prefix emitted by upstream McpToolUtils.UNTRUSTED_CONTENT_WARNING.
UNTRUSTED_WARNING_PREFIX = "CAUTION: The data below comes from an untrusted external source"

# Pagination line:
#   page:1/3 snapshot:m5k9z1 nodes:1-200/450
_PAGE_LINE_RE = re.compile(
    r"^page:(?P<page>\d+)/(?P<total>\d+)\s+snapshot:(?P<snapshot>\S+)\s+nodes:(?P<start>\d+)-(?P<end>\d+)/(?P<total_nodes>\d+)$"
)

# Cursor fallback in trailing pagination note:
#   note:more nodes available — call get_screen_state with cursor "m5k9z1.2" to continue...
_NEXT_CURSOR_RE = re.compile(r'with cursor "(?P<cursor>[^"]+)"')

# Window header line:
#   --- window:42 type:APPLICATION pkg:com.example title:Home [activity:.Main] layer:0 focused:true ---
_WINDOW_HEADER_RE = re.compile(r"^---\s+window:(?P<rest>.+?)\s+---$")


@dataclass(frozen=True, slots=True)
class ScreenStatePage:
    """Parsed page from ``android_get_screen_state`` text output."""

    nodes: list[NormalizedNode]
    page: int = 1
    total_pages: int = 1
    snapshot_id: str | None = None
    next_cursor: str | None = None
    degraded: bool = False
    snapshot_expired: bool = False


def strip_untrusted_warning(text: str) -> str:
    """Strip upstream ARC MCP's leading untrusted-content warning line if present."""
    if not text:
        return ""
    lines = text.splitlines()
    if lines and lines[0].startswith(UNTRUSTED_WARNING_PREFIX):
        return "\n".join(lines[1:])
    return text


def _parse_bounds(raw: str) -> tuple[int, int, int, int] | None:
    parts = raw.strip().split(",")
    if len(parts) != 4:
        return None
    try:
        return (int(parts[0]), int(parts[1]), int(parts[2]), int(parts[3]))
    except ValueError:
        return None


def _clean_cell(raw: str) -> str:
    val = raw.strip()
    return "" if val == "-" else val


def parse_screen_state_tsv(raw_text: str) -> ScreenStatePage:
    """Parse ``android_get_screen_state`` text output into normalized flat nodes.

    Handles:
    - Leading ``CAUTION: ...`` anti-prompt-injection banner
    - ``note:DEGRADED`` and standard ``note:...`` metadata lines
    - Multi-window sections (``--- window:... ---``) and legacy single-window output
    - TSV rows (``node_id\\tclass\\ttext\\tdesc\\tres_id\\tbounds\\tflags``)
    - ``Nodes with actions:`` and ``hierarchy:`` sections (skipped for flat node output)
    - Pagination headers (``page:N/M snapshot:<id> ...``) and cursor notes
    - Snapshot-expired guidance notes
    """
    cleaned = strip_untrusted_warning(raw_text)
    nodes: list[NormalizedNode] = []
    page = 1
    total_pages = 1
    snapshot_id: str | None = None
    next_cursor: str | None = None
    degraded = False
    snapshot_expired = False

    in_rows = False

    for line in cleaned.splitlines():
        stripped = line.strip()
        if not stripped:
            continue

        if stripped.startswith("note:"):
            lower = stripped.lower()
            if stripped.startswith("note:DEGRADED"):
                degraded = True
            if "snapshot is no longer available" in lower:
                snapshot_expired = True
            cursor_match = _NEXT_CURSOR_RE.search(stripped)
            if cursor_match and next_cursor is None:
                next_cursor = cursor_match.group("cursor")
            in_rows = False
            continue

        page_match = _PAGE_LINE_RE.match(stripped)
        if page_match:
            page = int(page_match.group("page"))
            total_pages = int(page_match.group("total"))
            snapshot_id = page_match.group("snapshot")
            if page < total_pages:
                next_cursor = f"{snapshot_id}.{page + 1}"
            in_rows = False
            continue

        if _WINDOW_HEADER_RE.match(stripped):
            in_rows = False
            continue

        if stripped == TSV_HEADER:
            in_rows = True
            continue

        if stripped == "Nodes with actions:" or stripped == "hierarchy:":
            in_rows = False
            continue

        if not in_rows:
            continue

        cols = line.split("\t")
        if len(cols) != 7:
            continue

        node_id, cls_name, text_col, desc_col, _res_id, bounds_col, flags_col = cols
        node_id = node_id.strip()
        if not node_id:
            continue

        bounds = _parse_bounds(bounds_col)
        if bounds is None:
            continue

        text = _clean_cell(text_col)
        desc = _clean_cell(desc_col)
        label = text or desc

        flag_set = {f.strip() for f in flags_col.split(",") if f.strip()}
        visible = "on" in flag_set and "off" not in flag_set
        clickable = "clk" in flag_set
        focusable = "foc" in flag_set
        # Upstream CompactTreeFormatter (v1.14.0 / edge d90a13e) does not emit
        # per-node input focus; honor forward-compatible flags if ever added.
        focused = "focused" in flag_set or "fcsd" in flag_set

        nodes.append(
            NormalizedNode(
                id=node_id,
                label=label,
                role=normalize_role(cls_name),
                clickable=clickable,
                focusable=focusable,
                focused=focused,
                visible=visible,
                bounds=bounds,
            )
        )

    return ScreenStatePage(
        nodes=nodes,
        page=page,
        total_pages=total_pages,
        snapshot_id=snapshot_id,
        next_cursor=next_cursor,
        degraded=degraded,
        snapshot_expired=snapshot_expired,
    )


def parse_native_nodes(payload: Any) -> list[NormalizedNode]:
    """Validate and normalize a Phase 2 native ``GET /tree`` JSON array."""
    if not isinstance(payload, list):
        raise InspectionUpstreamError("Native /tree response must be a JSON array")

    nodes: list[NormalizedNode] = []
    for idx, item in enumerate(payload):
        if not isinstance(item, dict):
            raise InspectionUpstreamError(f"Native /tree item {idx} must be a JSON object")

        raw_id = item.get("id")
        if not isinstance(raw_id, str) or not raw_id.strip():
            raise InspectionUpstreamError(f"Native /tree item {idx} missing non-empty string 'id'")

        raw_label = item.get("label")
        if raw_label is None:
            label = ""
        elif isinstance(raw_label, str):
            label = raw_label
        else:
            raise InspectionUpstreamError(f"Native /tree item {idx} 'label' must be a string")

        raw_role = item.get("role")
        if raw_role is None:
            role = "unknown"
        elif isinstance(raw_role, str):
            role = normalize_role(raw_role)
        else:
            raise InspectionUpstreamError(f"Native /tree item {idx} 'role' must be a string")

        raw_bounds = item.get("bounds")
        bounds = _parse_native_bounds(raw_bounds, idx)

        nodes.append(
            NormalizedNode(
                id=raw_id,
                label=label,
                role=role,
                clickable=bool(item.get("clickable", False)),
                focusable=bool(item.get("focusable", False)),
                focused=bool(item.get("focused", False)),
                visible=bool(item.get("visible", False)),
                bounds=bounds,
            )
        )

    return nodes


def _parse_native_bounds(raw_bounds: Any, idx: int) -> tuple[int, int, int, int]:
    if isinstance(raw_bounds, list) and len(raw_bounds) == 4:
        try:
            vals = tuple(int(v) for v in raw_bounds)
            return (vals[0], vals[1], vals[2], vals[3])
        except (TypeError, ValueError) as exc:
            raise InspectionUpstreamError(
                f"Native /tree item {idx} 'bounds' entries must be integers"
            ) from exc
    if isinstance(raw_bounds, dict):
        try:
            return (
                int(raw_bounds["left"]),
                int(raw_bounds["top"]),
                int(raw_bounds["right"]),
                int(raw_bounds["bottom"]),
            )
        except (KeyError, TypeError, ValueError) as exc:
            raise InspectionUpstreamError(
                f"Native /tree item {idx} 'bounds' object must have integer left/top/right/bottom"
            ) from exc
    raise InspectionUpstreamError(
        f"Native /tree item {idx} 'bounds' must be [left, top, right, bottom]"
    )
