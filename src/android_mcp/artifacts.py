"""Screenshot / dump artifacts on disk, referenced by absolute path."""

from __future__ import annotations

import json
import time
import uuid
from pathlib import Path
from typing import Any


class ArtifactStore:
    def __init__(self, root: Path) -> None:
        self.root = root

    def _path(self, prefix: str, suffix: str) -> Path:
        self.root.mkdir(parents=True, exist_ok=True)
        stamp = time.strftime("%Y%m%d-%H%M%S")
        token = uuid.uuid4().hex[:6]
        safe = "".join(ch for ch in prefix if ch.isalnum() or ch in "-_") or "artifact"
        return self.root / f"{stamp}-{safe}-{token}{suffix}"

    def save_bytes(self, data: bytes, prefix: str = "shot", suffix: str = ".png") -> Path:
        path = self._path(prefix, suffix)
        path.write_bytes(data)
        return path.resolve()

    def save_text(self, text: str, prefix: str = "dump", suffix: str = ".txt") -> Path:
        path = self._path(prefix, suffix)
        path.write_text(text, encoding="utf-8")
        return path.resolve()

    def save_json(self, payload: Any, prefix: str = "data") -> Path:
        return self.save_text(json.dumps(payload, ensure_ascii=False, indent=2), prefix, ".json")


def describe_png(data: bytes) -> dict[str, Any]:
    """Report size and whether the capture looks blank/secure."""
    info: dict[str, Any] = {"bytes": len(data)}
    try:
        from io import BytesIO

        from PIL import Image, ImageStat

        with Image.open(BytesIO(data)) as image:
            image = image.convert("RGB")
            info["width"], info["height"] = image.size
            stat = ImageStat.Stat(image)
            mean = [round(value, 1) for value in stat.mean]
            info["mean_rgb"] = mean
            info["blank"] = max(mean) < 6
    except Exception as exc:  # pragma: no cover - diagnostic only
        info["decode_error"] = str(exc)
    return info
