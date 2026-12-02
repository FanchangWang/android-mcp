"""Data structures shared by both channels."""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, Field


class Bounds(BaseModel):
    x1: int
    y1: int
    x2: int
    y2: int

    @property
    def width(self) -> int:
        return max(0, self.x2 - self.x1)

    @property
    def height(self) -> int:
        return max(0, self.y2 - self.y1)

    @property
    def center(self) -> tuple[int, int]:
        return ((self.x1 + self.x2) // 2, (self.y1 + self.y2) // 2)

    def as_list(self) -> list[int]:
        return [self.x1, self.y1, self.x2, self.y2]


class UiNode(BaseModel):
    ref: str = ""
    text: str = ""
    desc: str = ""
    id: str = ""
    cls: str = ""
    bounds: Bounds
    clickable: bool = False
    long_clickable: bool = False
    enabled: bool = True
    checked: bool = False
    editable: bool = False
    input_type: int = 0
    actions: list[str] = Field(default_factory=list)
    action_ids: list[int] = Field(default_factory=list)
    scrollable: bool = False
    visible: bool = True
    children: list["UiNode"] = Field(default_factory=list)

    def compact(self) -> dict[str, Any]:
        return {
            "ref": self.ref,
            "text": self.text,
            "desc": self.desc,
            "id": self.id.split("/")[-1],
            "cls": self.cls.split(".")[-1],
            "bounds": self.bounds.as_list(),
            "clickable": self.clickable,
            "long_clickable": self.long_clickable,
            "enabled": self.enabled,
            "editable": self.editable,
            "input_type": self.input_type,
            "actions": self.actions,
            "action_ids": self.action_ids,
            "checked": self.checked,
        }


class Dump(BaseModel):
    dump_id: str
    source: Literal["adb", "a11y"]
    nodes: list[UiNode]
    flat_text: list[str] = Field(default_factory=list)
    package: str = ""
    activity: str = ""
    width: int = 0
    height: int = 0
    node_count: int = 0
    truncated: bool = False
    truncation_reason: str = ""
    empty_tree: bool = False
    hint: str = ""

    def text_hint(self, limit: int = 8) -> str:
        return " | ".join(self.flat_text[:limit])


class ScreenInfo(BaseModel):
    width: int = 0
    height: int = 0
    density: int = 0
    rotation: int = 0
    package: str = ""
    activity: str = ""
    screen_on: bool | None = None
    locked: bool | None = None


class BridgeCandidate(BaseModel):
    id: str = ""
    host: str
    port: int = 8765
    alias: str = ""
    source: Literal["mdns", "udp", "adb-forward", "manual"] = "manual"
    a11y: bool = True
    screenshot: bool = True
