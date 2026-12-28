"""Unit tests for Pillow-based screenshot ``max_width`` scaling."""

from __future__ import annotations

import base64
import io

import pytest
from PIL import Image

from ..errors import InspectionUpstreamError
from ..imaging import scale_screenshot
from ..models import ScreenshotResult
from .fixtures import make_test_image_b64


def _decode_size(b64: str) -> tuple[int, int]:
    raw = base64.b64decode(b64)
    with Image.open(io.BytesIO(raw)) as img:
        return img.size


def test_scale_screenshot_downscales_proportionally_jpeg() -> None:
    src = ScreenshotResult(data=make_test_image_b64(700, 394, "JPEG"), mime_type="image/jpeg")
    scaled = scale_screenshot(src, max_width=350)
    assert scaled.mime_type == "image/jpeg"
    assert _decode_size(scaled.data) == (350, 197)


def test_scale_screenshot_preserves_png_format() -> None:
    src = ScreenshotResult(data=make_test_image_b64(800, 450, "PNG"), mime_type="image/png")
    scaled = scale_screenshot(src, max_width=400)
    assert scaled.mime_type == "image/png"
    assert _decode_size(scaled.data) == (400, 225)


def test_scale_screenshot_never_upscales_and_avoids_reencode() -> None:
    src = ScreenshotResult(data=make_test_image_b64(700, 394, "JPEG"), mime_type="image/jpeg")
    same = scale_screenshot(src, max_width=1280)
    assert same is src
    assert same.data == src.data


def test_scale_screenshot_none_max_width_passthrough() -> None:
    src = ScreenshotResult(data="not-even-decoded-when-none", mime_type="image/jpeg")
    assert scale_screenshot(src, max_width=None) is src


def test_scale_screenshot_rejects_corrupt_base64_and_bytes() -> None:
    with pytest.raises(InspectionUpstreamError):
        scale_screenshot(ScreenshotResult(data="!!!not-base64!!!", mime_type="image/jpeg"), max_width=200)

    bad_img = base64.b64encode(b"not an image").decode("ascii")
    with pytest.raises(InspectionUpstreamError):
        scale_screenshot(ScreenshotResult(data=bad_img, mime_type="image/jpeg"), max_width=200)
