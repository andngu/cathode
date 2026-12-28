"""Screenshot decoding and proportional ``max_width`` downscaling via Pillow."""

from __future__ import annotations

import base64
import binascii
import io

from PIL import Image, UnidentifiedImageError

from .errors import InspectionUpstreamError
from .models import ScreenshotResult

DEFAULT_JPEG_QUALITY = 80


def scale_screenshot(
    screenshot: ScreenshotResult,
    max_width: int | None,
) -> ScreenshotResult:
    """Proportionally downscale ``screenshot`` so its width is ``<= max_width``.

    - When ``max_width`` is ``None``, returns ``screenshot`` unchanged.
    - Never upscales: if the image is already ``<= max_width`` pixels wide,
      returns the original base64 payload unmodified to avoid re-encoding loss.
    - Preserves aspect ratio using high-quality Lanczos resampling.
    """
    if max_width is None:
        return screenshot

    try:
        raw_bytes = base64.b64decode(screenshot.data, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise InspectionUpstreamError("Upstream screenshot data is not valid base64") from exc

    try:
        with Image.open(io.BytesIO(raw_bytes)) as img:
            width, height = img.size
            if width <= 0 or height <= 0:
                raise InspectionUpstreamError("Upstream screenshot has invalid dimensions")

            if width <= max_width:
                return screenshot

            target_width = max(1, max_width)
            target_height = max(1, round(height * (target_width / width)))

            resized = img.resize((target_width, target_height), Image.Resampling.LANCZOS)

            fmt, mime_type = _select_output_format(screenshot.mime_type, img.format)
            buf = io.BytesIO()
            if fmt == "JPEG":
                if resized.mode not in ("RGB", "L"):
                    resized = resized.convert("RGB")
                resized.save(buf, format="JPEG", quality=DEFAULT_JPEG_QUALITY, optimize=True)
            else:
                resized.save(buf, format=fmt)

            encoded = base64.b64encode(buf.getvalue()).decode("ascii")
            return ScreenshotResult(data=encoded, mime_type=mime_type)
    except InspectionUpstreamError:
        raise
    except (UnidentifiedImageError, OSError, ValueError) as exc:
        raise InspectionUpstreamError(f"Failed to decode or scale screenshot: {exc}") from exc


def _select_output_format(mime_type: str, image_format: str | None) -> tuple[str, str]:
    lowered = (mime_type or "").lower().split(";", 1)[0].strip()
    if lowered == "image/png" or (not lowered and image_format == "PNG"):
        return "PNG", "image/png"
    if lowered == "image/webp" or (not lowered and image_format == "WEBP"):
        return "WEBP", "image/webp"
    return "JPEG", "image/jpeg"
