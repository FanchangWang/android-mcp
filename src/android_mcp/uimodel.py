"""Normalise the two UI sources into one node model.

``uiautomator dump`` returns XML with attributes like ``resource-id`` and
``content-desc``; the accessibility bridge returns JSON. Both end up as
:class:`UiNode`, so recipes and callers never care which channel produced the
tree. ``ref`` values are stable only within one dump — always pass ``dump_id``
back when tapping to avoid stale coordinates.
"""

from __future__ import annotations

import hashlib
import re
import xml.etree.ElementTree as ET
from typing import Any, Iterable

from .models import Bounds, UiNode


_BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def parse_bounds(raw: str | None) -> Bounds:
    if not raw:
        return Bounds(x1=0, y1=0, x2=0, y2=0)
    match = _BOUNDS_RE.fullmatch(raw.strip())
    if not match:
        return Bounds(x1=0, y1=0, x2=0, y2=0)
    return Bounds(x1=int(match[1]), y1=int(match[2]), x2=int(match[3]), y2=int(match[4]))


def _truthy(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    return str(value).strip().lower() in {"true", "1", "yes"}


def _from_xml_element(element: ET.Element) -> UiNode:
    return UiNode(
        text=element.get("text") or "",
        desc=element.get("content-desc") or "",
        id=element.get("resource-id") or "",
        cls=element.get("class") or "",
        bounds=parse_bounds(element.get("bounds")),
        clickable=_truthy(element.get("clickable")),
        enabled=_truthy(element.get("enabled", "true")),
        checked=_truthy(element.get("checked")),
        editable=element.get("class", "").endswith("EditText")
        or element.get("class", "").endswith("AutoCompleteTextView"),
        scrollable=_truthy(element.get("scrollable")),
        visible=not element.get("bounds") == "[0,0][0,0]",
        children=[_from_xml_element(child) for child in element],
    )


def parse_uiautomator_xml(xml: str) -> UiNode:
    """Parse the ``<hierarchy>`` XML emitted by uiautomator."""
    start = xml.find("<hierarchy")
    if start < 0:
        raise ValueError("no <hierarchy> element in dump")
    # `uiautomator dump /dev/tty` appends its status line after the document;
    # cut at the closing tag so the parser never sees trailing junk.
    end = xml.rfind("</hierarchy>")
    document = xml[start : end + len("</hierarchy>")] if end > start else xml[start:]
    root_element = ET.fromstring(document)
    nodes = [child for child in root_element if child.tag == "node"]
    if len(nodes) == 1:
        root = _from_xml_element(nodes[0])
    else:
        # Some builds wrap multiple windows; synthesise a container.
        root = UiNode(bounds=parse_bounds(root_element.get("bounds")), cls="hierarchy")
        root.children = [_from_xml_element(node) for node in nodes]
    _assign_refs(root)
    return root


def _from_json_node(payload: dict[str, Any]) -> UiNode:
    bounds = payload.get("bounds") or [0, 0, 0, 0]
    if isinstance(bounds, str):
        box = parse_bounds(bounds)
    else:
        values = list(bounds) + [0, 0, 0, 0]
        box = Bounds(x1=int(values[0]), y1=int(values[1]), x2=int(values[2]), y2=int(values[3]))
    return UiNode(
        ref=str(payload.get("ref") or ""),
        text=str(payload.get("text") or ""),
        desc=str(payload.get("desc") or ""),
        id=str(payload.get("id") or ""),
        cls=str(payload.get("cls") or ""),
        bounds=box,
        clickable=bool(payload.get("clickable")),
        long_clickable=bool(payload.get("longClickable")),
        enabled=bool(payload.get("enabled", True)),
        checked=bool(payload.get("checked")),
        editable=bool(payload.get("editable")),
        input_type=int(payload.get("inputType") or 0),
        actions=[str(item) for item in payload.get("actions") or []],
        action_ids=[int(item) for item in payload.get("actionIds") or [] if isinstance(item, (int, float, str)) and str(item).isdigit()],
        scrollable=bool(payload.get("scrollable")),
        visible=bool(payload.get("visible", True)),
        children=[_from_json_node(child) for child in payload.get("children") or []],
    )


def parse_bridge_json(payload: dict[str, Any]) -> UiNode:
    """Build a tree from the bridge's ``/v1/ui`` payload."""
    nodes = payload.get("nodes")
    if nodes is None:
        root = _from_json_node(payload.get("root") or {})
    elif isinstance(nodes, list) and len(nodes) == 1:
        root = _from_json_node(nodes[0])
    else:
        root = UiNode(bounds=Bounds(x1=0, y1=0, x2=int(payload.get("width") or 0), y2=int(payload.get("height") or 0)))
        root.children = [_from_json_node(node) for node in nodes or []]
    _assign_refs(root)
    return root


def _assign_refs(root: UiNode) -> None:
    # 桥已经把 ref 全量给好（并保证与它自己的路径映射一致）；只有 ADB 的 XML 树需要这里补。
    if root.ref:
        return
    counter = 0
    stack = [root]
    while stack:
        node = stack.pop()
        node.ref = f"n{counter}"
        counter += 1
        stack.extend(reversed(node.children))


def iter_nodes(root: UiNode) -> Iterable[UiNode]:
    stack = [root]
    while stack:
        node = stack.pop()
        yield node
        stack.extend(reversed(node.children))


def visible_text(root: UiNode, limit: int = 60) -> list[str]:
    items = [(node.bounds.y1, node.bounds.x1, node.text.strip()) for node in iter_nodes(root)]
    items = [(y, x, text) for y, x, text in items if text]
    items.sort(key=lambda item: (item[0], item[1]))
    seen: list[str] = []
    for _, _, text in items:
        if text not in seen:
            seen.append(text)
        if len(seen) >= limit:
            break
    return seen


def compute_dump_id(root: UiNode) -> str:
    digest = hashlib.sha1()
    for node in iter_nodes(root):
        digest.update(node.ref.encode())
        digest.update(node.text.encode())
        digest.update(node.id.encode())
        digest.update(str(node.bounds.as_list()).encode())
    return "d" + digest.hexdigest()[:10]


_FOLD = str.maketrans(
    {
        "\u2010": "-",
        "\u2011": "-",
        "\u2012": "-",
        "\u2013": "-",
        "\u2014": "-",
        "\u00a0": " ",
        "\u2007": " ",
        "\u202f": " ",
        "\u200b": "",
    }
)


def fold(value: str) -> str:
    """Normalise typographic hyphens/spaces so labels from different UIs compare equal."""
    return value.translate(_FOLD)


def find_nodes(
    root: UiNode,
    *,
    text: str | None = None,
    desc: str | None = None,
    id: str | None = None,
    cls: str | None = None,
    regex: bool = False,
    exact: bool = False,
    clickable_only: bool = False,
    limit: int = 20,
) -> list[UiNode]:
    if regex:
        pattern = re.compile((text or desc or id or cls or ""), re.IGNORECASE)
    else:
        pattern = None

    def match(value: str, needle: str | None) -> bool:
        if not needle:
            return True
        if pattern is not None:
            return bool(pattern.search(value))
        value = fold(value)
        needle = fold(needle.strip())
        if exact:
            return value.strip().lower() == needle.lower()
        return needle.lower() in value.lower()

    matches: list[UiNode] = []
    for node in iter_nodes(root):
        if clickable_only and not node.clickable:
            continue
        if not match(node.text, text):
            continue
        if not match(node.desc, desc):
            continue
        if not match(node.id, id):
            continue
        if not match(node.cls, cls):
            continue
        if not node.visible:
            continue
        matches.append(node)
        if len(matches) >= limit:
            break
    return matches


def find_clickable_container(root: UiNode, node: UiNode) -> Bounds | None:
    """Bounds that actually respond to a tap for a given (often label-only) node.

    Compose and Material toolbars frequently expose labels with zero-width
    bounds; tapping the raw center would hit the screen corner. Fall back to the
    smallest clickable node that contains the label's anchor point.
    """
    if node.clickable and node.bounds.width > 4 and node.bounds.height > 4:
        return node.bounds
    anchor_x, anchor_y = node.bounds.center
    best: Bounds | None = None
    best_area = 0
    for candidate in iter_nodes(root):
        if not candidate.clickable:
            continue
        box = candidate.bounds
        if box.width <= 4 or box.height <= 4:
            continue
        if box.x1 <= anchor_x <= box.x2 and box.y1 <= anchor_y <= box.y2:
            area = box.width * box.height
            if best is None or area < best_area:
                best, best_area = box, area
    return best
