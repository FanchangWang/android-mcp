"""OCR for WebView screens whose accessibility tree is empty.

RapidOCR (PP-OCR, onnxruntime) ships its own models, so the first call needs no
download — which matters because the bridge phone is often offline. The engine is
built once and reused; it is never built at import time, so a machine without the
optional wheels still runs everything except OCR.
"""

from __future__ import annotations

import threading
from typing import Any

_lock = threading.Lock()
_engine: Any = None


class OcrUnavailable(RuntimeError):
    pass


def engine() -> Any:
    global _engine
    with _lock:
        if _engine is None:
            try:
                from rapidocr_onnxruntime import RapidOCR
            except ImportError as exc:  # pragma: no cover - depends on wheels
                raise OcrUnavailable(
                    "rapidocr-onnxruntime is not installed; run `uv sync` to pull the OCR extras"
                ) from exc
            try:
                _engine = RapidOCR()
            except Exception as exc:  # pragma: no cover - model loading
                raise OcrUnavailable(f"OCR engine failed to start: {exc}") from exc
    return _engine


def warm_up() -> bool:
    """Build the engine without failing the caller; used by health/selftest."""
    try:
        engine()
        return True
    except OcrUnavailable:
        return False


def recognise(
    path: str,
    region: list[int] | None = None,
    min_confidence: float = 0.5,
) -> list[dict[str, Any]]:
    from PIL import Image
    import numpy as np

    with Image.open(path) as image:
        rgb = image.convert("RGB")
        width, height = rgb.size
        box = None
        if region and len(region) == 4:
            left = max(0, int(region[0]))
            top = max(0, int(region[1]))
            right = min(width, int(region[2]))
            bottom = min(height, int(region[3]))
            if right <= left or bottom <= top:
                raise ValueError(f"region {region} is empty after clamping to {width}x{height}")
            rgb = rgb.crop((left, top, right, bottom))
            box = (left, top)
        array = np.array(rgb)[:, :, ::-1]

    ocr = engine()
    result, _elapsed = ocr(array)
    items: list[dict[str, Any]] = []
    limit = max(0.0, min(1.0, float(min_confidence)))
    offset_x, offset_y = box if box else (0, 0)
    for index, entry in enumerate(result or []):
        points, text, score = entry[0], str(entry[1]), float(entry[2])
        if not text.strip() or score < limit:
            continue
        xs = [int(point[0]) + offset_x for point in points]
        ys = [int(point[1]) + offset_y for point in points]
        bbox = [min(xs), min(ys), max(xs), max(ys)]
        items.append(
            {
                "id": f"ocr_{index + 1:03d}",
                "text": text,
                "confidence": round(score, 4),
                "bbox": bbox,
                "center": [(bbox[0] + bbox[2]) // 2, (bbox[1] + bbox[3]) // 2],
            }
        )
    return items
