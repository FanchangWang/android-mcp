"""OpenCV template matching: find one icon/image inside a screenshot.

Callers keep the templates (a task folder, a fixtures dir); this module only
answers "where is this picture, and how sure are we". Coordinates are always
original screenshot pixels — a region is an optimisation, never a coordinate
space change.
"""

from __future__ import annotations

from typing import Any

import cv2
import numpy as np


def _load(path: str) -> np.ndarray:
    image = cv2.imread(path, cv2.IMREAD_COLOR)
    if image is None:
        raise ValueError(f"cannot decode image: {path}")
    return image


def _clamp_region(region: list[int], width: int, height: int) -> tuple[int, int, int, int]:
    left = max(0, int(region[0]))
    top = max(0, int(region[1]))
    right = min(width, int(region[2]))
    bottom = min(height, int(region[3]))
    if right <= left or bottom <= top:
        raise ValueError(f"region {region} is empty after clamping to {width}x{height}")
    return left, top, right, bottom


def match_template(
    image_path: str,
    template_path: str,
    region: list[int] | None = None,
    threshold: float = 0.85,
    scales: list[float] | None = None,
) -> list[dict[str, Any]]:
    image = _load(image_path)
    template = _load(template_path)
    height, width = image.shape[:2]
    offset_x = 0
    offset_y = 0
    if region and len(region) == 4:
        left, top, right, bottom = _clamp_region(region, width, height)
        image = image[top:bottom, left:right]
        offset_x, offset_y = left, top

    limit = max(0.1, min(1.0, float(threshold)))
    candidates: list[dict[str, Any]] = []
    seen: list[tuple[int, int, int]] = []

    for scale in scales or [1.0]:
        factor = float(scale)
        if factor <= 0:
            continue
        scaled = template if abs(factor - 1.0) < 1e-6 else cv2.resize(
            template, None, fx=factor, fy=factor, interpolation=cv2.INTER_AREA
        )
        template_h, template_w = scaled.shape[:2]
        search_h, search_w = image.shape[:2]
        if template_w > search_w or template_h > search_h:
            continue
        response = cv2.matchTemplate(image, scaled, cv2.TM_CCOEFF_NORMED)
        ys, xs = np.where(response >= limit)
        for x, y in zip(xs.tolist(), ys.tolist()):
            score = float(response[y, x])
            center_x = offset_x + x + template_w // 2
            center_y = offset_y + y + template_h // 2
            radius = max(20, int(min(template_w, template_h) * 0.4))
            if any(abs(center_x - cx) < radius and abs(center_y - cy) < radius for cx, cy, _ in seen):
                continue
            seen.append((center_x, center_y, template_w))
            candidates.append(
                {
                    "bbox": [offset_x + x, offset_y + y, offset_x + x + template_w, offset_y + y + template_h],
                    "center": [center_x, center_y],
                    "score": round(score, 4),
                    "scale": factor,
                }
            )

    candidates.sort(key=lambda item: item["score"], reverse=True)
    return candidates[:10]
