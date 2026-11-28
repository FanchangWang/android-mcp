"""Per-package capability tags.

The profile is the only place that knows an app refuses ADB or accessibility.
It lives outside the repository (~/.android-mcp/profiles) because real package
lists are private.
"""

from __future__ import annotations

import json
import re
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

CHANNELS = {"auto", "adb", "a11y", "hybrid", "manual"}
POLICIES = {"allowed", "forbidden", "unknown"}
INPUTS = {"auto", "adb_text", "a11y_settext", "ime"}


@dataclass
class Profile:
    package: str
    title: str = ""
    channel: str = "auto"
    adb_policy: str = "unknown"
    a11y_policy: str = "unknown"
    secure_window: bool = False
    input: str = "auto"
    notes: str = ""
    probe: dict[str, Any] = field(default_factory=dict)

    def normalised(self) -> "Profile":
        if self.channel not in CHANNELS:
            self.channel = "auto"
        if self.adb_policy not in POLICIES:
            self.adb_policy = "unknown"
        if self.a11y_policy not in POLICIES:
            self.a11y_policy = "unknown"
        if self.input not in INPUTS:
            self.input = "auto"
        return self

    def as_dict(self) -> dict[str, Any]:
        return asdict(self)


class ProfileStore:
    def __init__(self, root: Path) -> None:
        self.root = root

    def _file(self, package: str) -> Path:
        safe = re.sub(r"[^A-Za-z0-9_.-]", "_", package)
        return self.root / f"{safe}.json"

    def get(self, package: str) -> Profile:
        path = self._file(package)
        if path.exists():
            try:
                payload = json.loads(path.read_text(encoding="utf-8"))
                payload.pop("package", None)
                return Profile(package=package, **payload).normalised()
            except Exception:
                pass
        return Profile(package=package).normalised()

    def save(self, profile: Profile) -> Profile:
        profile = profile.normalised()
        path = self._file(profile.package)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(
            json.dumps(profile.as_dict(), ensure_ascii=False, indent=2), encoding="utf-8"
        )
        return profile

    def update(self, package: str, **fields: Any) -> Profile:
        profile = self.get(package)
        for key, value in fields.items():
            if value is not None and hasattr(profile, key):
                setattr(profile, key, value)
        return self.save(profile)

    def list(self) -> list[Profile]:
        if not self.root.exists():
            return []
        results: list[Profile] = []
        for path in sorted(self.root.glob("*.json")):
            try:
                payload = json.loads(path.read_text(encoding="utf-8"))
                package = payload.pop("package", path.stem)
                results.append(Profile(package=package, **payload).normalised())
            except Exception:
                continue
        return results
