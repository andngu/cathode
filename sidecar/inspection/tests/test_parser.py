"""Unit tests for upstream ARC MCP TSV parsing and Phase 2 native JSON normalization."""

from __future__ import annotations

import pytest

from ..errors import InspectionUpstreamError
from ..models import normalize_role
from ..parser import (
    parse_native_nodes,
    parse_screen_state_tsv,
    strip_untrusted_warning,
)
from .fixtures import (
    DEGRADED_SINGLE_WINDOW_TSV,
    NATIVE_TV_TREE_PAYLOAD,
    PAGINATED_PAGE_1_TSV,
    PAGINATED_PAGE_2_TSV,
    SNAPSHOT_EXPIRED_TSV,
    TV_HOME_SCREEN_STATE_TSV,
    UNTRUSTED_WARNING,
)


def test_strip_untrusted_warning() -> None:
    text = f"{UNTRUSTED_WARNING}\nline1\nline2"
    assert strip_untrusted_warning(text) == "line1\nline2"
    assert strip_untrusted_warning("plain text") == "plain text"
    assert strip_untrusted_warning("") == ""


def test_parse_multi_window_tv_home_tsv() -> None:
    page = parse_screen_state_tsv(TV_HOME_SCREEN_STATE_TSV)
    assert page.page == 1
    assert page.total_pages == 1
    assert page.next_cursor is None
    assert page.degraded is False
    assert page.snapshot_expired is False

    # 5 nodes in APPLICATION window + 1 node in SYSTEM volume overlay window
    assert len(page.nodes) == 6

    by_id = {n.id: n for n in page.nodes}

    search = by_id["node_a1b2c3d4"]
    assert search.to_dict() == {
        "id": "node_a1b2c3d4",
        "label": "Search",
        "role": "button",
        "clickable": True,
        "focusable": True,
        "focused": False,
        "visible": True,
        "bounds": [96, 48, 176, 128],
    }

    # Text takes precedence over contentDescription when both are present.
    card = by_id["node_c3d4e5f6"]
    assert card.label == "Blade Runner 2049"
    assert card.role == "card"
    assert card.clickable is True
    assert card.focusable is True
    assert card.visible is True
    assert card.bounds == (96, 260, 480, 476)

    # Offscreen node preserves visible=False so gateway can prune as desired.
    offscreen = by_id["node_e5f6a7b8"]
    assert offscreen.label == "Dune: Part Two"
    assert offscreen.visible is False
    assert offscreen.bounds == (1960, 260, 2344, 476)

    # Multi-window SYSTEM volume slider
    slider = by_id["node_f6a7b8c9"]
    assert slider.label == "Volume 60%"
    assert slider.role == "slider"
    assert slider.clickable is False
    assert slider.focusable is True
    assert slider.visible is True


def test_parse_paginated_pages() -> None:
    p1 = parse_screen_state_tsv(PAGINATED_PAGE_1_TSV)
    assert p1.page == 1
    assert p1.total_pages == 2
    assert p1.snapshot_id == "snap42abc"
    assert p1.next_cursor == "snap42abc.2"
    assert [n.id for n in p1.nodes] == ["node_1111aaaa", "node_2222bbbb"]

    p2 = parse_screen_state_tsv(PAGINATED_PAGE_2_TSV)
    assert p2.page == 2
    assert p2.total_pages == 2
    assert p2.next_cursor is None
    assert len(p2.nodes) == 1
    assert p2.nodes[0].role == "textbox"
    assert p2.nodes[0].label == "Search titles"


def test_parse_degraded_and_expired_notes() -> None:
    degraded = parse_screen_state_tsv(DEGRADED_SINGLE_WINDOW_TSV)
    assert degraded.degraded is True
    assert len(degraded.nodes) == 1
    assert degraded.nodes[0].role == "switch"
    assert degraded.nodes[0].label == "Wi-Fi"

    expired = parse_screen_state_tsv(SNAPSHOT_EXPIRED_TSV)
    assert expired.snapshot_expired is True
    assert expired.nodes == []


def test_parse_forward_compatible_focused_flag() -> None:
    tsv = (
        "--- window:1 type:APPLICATION pkg:com.example title:App layer:0 focused:true ---\n"
        "node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n"
        "node_1\tButton\tOK\t-\t-\t0,0,100,50\ton,clk,foc,fcsd,ena\n"
    )
    page = parse_screen_state_tsv(tsv)
    assert len(page.nodes) == 1
    assert page.nodes[0].focused is True
    assert page.nodes[0].focusable is True


def test_normalize_role_mappings() -> None:
    assert normalize_role("android.widget.Button") == "button"
    assert normalize_role("ImageButton") == "button"
    assert normalize_role("androidx.leanback.widget.HorizontalGridView") == "list"
    assert normalize_role("androidx.leanback.widget.ImageCardView") == "card"
    assert normalize_role("android.widget.EditText") == "textbox"
    assert normalize_role("com.example.CustomPlayerTile") == "customplayertile"
    assert normalize_role("-") == "unknown"
    assert normalize_role(None) == "unknown"


def test_parse_native_nodes_list_and_dict_bounds() -> None:
    nodes = parse_native_nodes(NATIVE_TV_TREE_PAYLOAD)
    assert len(nodes) == 2
    assert nodes[0].to_dict() == {
        "id": "tv_node_1",
        "label": "Continue Watching",
        "role": "text",
        "clickable": False,
        "focusable": False,
        "focused": False,
        "visible": True,
        "bounds": [96, 180, 500, 220],
    }
    assert nodes[1].to_dict() == {
        "id": "tv_node_2",
        "label": "Andor",
        "role": "card",
        "clickable": True,
        "focusable": True,
        "focused": True,
        "visible": True,
        "bounds": [96, 240, 480, 456],
    }


def test_parse_native_nodes_rejects_malformed_payloads() -> None:
    with pytest.raises(InspectionUpstreamError):
        parse_native_nodes({"not": "a list"})

    with pytest.raises(InspectionUpstreamError):
        parse_native_nodes([{"id": "", "bounds": [0, 0, 10, 10]}])

    with pytest.raises(InspectionUpstreamError):
        parse_native_nodes([{"id": "n1", "bounds": [0, 0, 10]}])
