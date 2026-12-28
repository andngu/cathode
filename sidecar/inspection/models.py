"""Normalized data models for Cathode accessibility inspection."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

# Android class simple-name (lowercased) -> normalized accessibility role.
_CLASS_ROLE_MAP: dict[str, str] = {
    # Buttons & clickable TV controls
    "button": "button",
    "imagebutton": "button",
    "materialbutton": "button",
    "appcompatbutton": "button",
    "appcompatimagebutton": "button",
    "floatingactionbutton": "button",
    "extendedfloatingactionbutton": "button",
    "searchorbview": "button",
    "speechorbview": "button",
    "chip": "button",
    # Text inputs
    "edittext": "textbox",
    "appcompatedittext": "textbox",
    "autocompletetextview": "textbox",
    "searchautocomplete": "textbox",
    "textinputedittext": "textbox",
    "guidedactionedittext": "textbox",
    "searchedittext": "textbox",
    # Toggles / selections
    "checkbox": "checkbox",
    "appcompatcheckbox": "checkbox",
    "checkedtextview": "checkbox",
    "materialcheckbox": "checkbox",
    "switch": "switch",
    "switchcompat": "switch",
    "switchmaterial": "switch",
    "materialswitch": "switch",
    "togglebutton": "switch",
    "radiobutton": "radio",
    "appcompatradiobutton": "radio",
    "materialradiobutton": "radio",
    "radiogroup": "radiogroup",
    # Text & media
    "textview": "text",
    "appcompattextview": "text",
    "materialtextview": "text",
    "imageview": "image",
    "appcompatimageview": "image",
    "shapeableimageview": "image",
    "videoview": "video",
    "playerview": "video",
    "styledplayerview": "video",
    "surfaceview": "video",
    "textureview": "video",
    # Ranges / progress / pickers
    "seekbar": "slider",
    "appcompatseekbar": "slider",
    "slider": "slider",
    "progressbar": "progressbar",
    "spinner": "combobox",
    "appcompatspinner": "combobox",
    # Lists / grids / carousels (including Android TV Leanback)
    "recyclerview": "list",
    "listview": "list",
    "abslistview": "list",
    "horizontalgridview": "list",
    "verticalgridview": "list",
    "gridview": "grid",
    "scrollview": "scrollview",
    "horizontalscrollview": "scrollview",
    "nestedscrollview": "scrollview",
    "viewpager": "tablist",
    "viewpager2": "tablist",
    "tablayout": "tablist",
    "tabwidget": "tablist",
    # Cards / dialogs / web
    "cardview": "card",
    "materialcardview": "card",
    "imagecardview": "card",
    "basecardview": "card",
    "dialog": "dialog",
    "alertdialog": "dialog",
    "webview": "webview",
    # Containers / generic views
    "framelayout": "container",
    "linearlayout": "container",
    "relativelayout": "container",
    "constraintlayout": "container",
    "coordinatorlayout": "container",
    "viewgroup": "container",
    "browseframelayout": "container",
    "view": "view",
}


def normalize_role(class_name: str | None) -> str:
    """Map an Android class name (FQCN or simple name) to a normalized role."""
    if not class_name:
        return "unknown"
    cleaned = class_name.strip()
    if not cleaned or cleaned == "-":
        return "unknown"
    simple = cleaned.rsplit(".", 1)[-1]
    lowered = simple.lower()
    return _CLASS_ROLE_MAP.get(lowered, lowered)


@dataclass(frozen=True, slots=True)
class NormalizedNode:
    """Flat, normalized accessibility node returned by ``GET /tree``."""

    id: str
    label: str
    role: str
    clickable: bool
    focusable: bool
    focused: bool
    visible: bool
    bounds: tuple[int, int, int, int]

    def to_dict(self) -> dict[str, Any]:
        left, top, right, bottom = self.bounds
        return {
            "id": self.id,
            "label": self.label,
            "role": self.role,
            "clickable": self.clickable,
            "focusable": self.focusable,
            "focused": self.focused,
            "visible": self.visible,
            "bounds": [left, top, right, bottom],
        }


@dataclass(frozen=True, slots=True)
class ActionResult:
    """Result returned by ``POST /action``."""

    ok: bool

    def to_dict(self) -> dict[str, bool]:
        return {"ok": self.ok}


@dataclass(frozen=True, slots=True)
class ScreenshotResult:
    """Result returned by ``GET /screenshot``."""

    data: str
    mime_type: str

    def to_dict(self) -> dict[str, str]:
        return {"data": self.data, "mimeType": self.mime_type}
