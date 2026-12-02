"""Bridge JSON 解析与节点查找的回归用例。

不需要设备：全部基于 /v1/ui 的真实形状（ref + actionIds 由桥下发）手工构造。
"""

from __future__ import annotations

import unittest

from android_mcp.uimodel import (
    compute_dump_id,
    find_clickable_container,
    find_nodes,
    iter_nodes,
    parse_bridge_json,
    visible_text,
)


def bridge_payload() -> dict:
    return {
        "width": 1080,
        "height": 2400,
        "package": "com.androidmcp.bridge",
        "root": {
            "ref": "n0",
            "cls": "android.widget.FrameLayout",
            "bounds": [0, 0, 1080, 2400],
            "children": [
                {
                    "ref": "n1",
                    "bounds": [0, 2148, 1080, 2358],
                    "children": [
                        {
                            "ref": "n2",
                            "cls": "android.view.View",
                            "bounds": [367, 2148, 713, 2358],
                            "clickable": True,
                            "actionIds": [64, 1, 16],
                            "children": [
                                {
                                    "ref": "n3",
                                    "text": "能力",
                                    "bounds": [507, 2274, 573, 2316],
                                    "visible": True,
                                    "actionIds": [64, 131072, 256, 512],
                                }
                            ],
                        },
                        {
                            "ref": "n4",
                            "text": "设置",
                            "bounds": [0, 0, 0, 0],
                            "visible": True,
                        },
                    ],
                },
            ],
        },
    }


class ParseBridgeJsonTest(unittest.TestCase):
    def setUp(self) -> None:
        self.root = parse_bridge_json(bridge_payload())

    def test_keeps_bridge_refs(self) -> None:
        refs = [node.ref for node in iter_nodes(self.root)]
        self.assertEqual(refs, ["n0", "n1", "n2", "n3", "n4"])

    def test_action_ids_are_parsed(self) -> None:
        label = next(n for n in iter_nodes(self.root) if n.text == "能力")
        self.assertEqual(label.action_ids, [64, 131072, 256, 512])
        self.assertFalse(label.clickable)

    def test_compact_exposes_action_ids(self) -> None:
        container = next(n for n in iter_nodes(self.root) if n.ref == "n2")
        self.assertIn(16, container.compact()["action_ids"])

    def test_children_list_payload(self) -> None:
        payload = {
            "width": 500,
            "height": 900,
            "nodes": [
                {"ref": "n0", "text": "甲", "bounds": [0, 0, 500, 100]},
                {"ref": "n1", "text": "乙", "bounds": [0, 100, 500, 200]},
            ],
        }
        root = parse_bridge_json(payload)
        self.assertEqual([n.text for n in root.children], ["甲", "乙"])


class FindNodesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.root = parse_bridge_json(bridge_payload())

    def test_substring_match(self) -> None:
        self.assertEqual([n.ref for n in find_nodes(self.root, text="能")], ["n3"])

    def test_exact_rejects_partial(self) -> None:
        self.assertEqual(find_nodes(self.root, text="能", exact=True), [])
        self.assertEqual([n.ref for n in find_nodes(self.root, text="能力", exact=True)], ["n3"])

    def test_clickable_only_stays_on_the_container(self) -> None:
        hits = find_nodes(self.root, text="能力", clickable_only=True)
        self.assertEqual(hits, [])
        hits = find_nodes(self.root, clickable_only=True)
        self.assertEqual([n.ref for n in hits], ["n2"])

    def test_zero_size_node_is_still_a_match_but_has_no_tap_area(self) -> None:
        hits = find_nodes(self.root, text="设置")
        self.assertEqual([n.ref for n in hits], ["n4"])
        self.assertIsNone(find_clickable_container(self.root, hits[0]))

    def test_clickable_container_wraps_label(self) -> None:
        label = next(n for n in iter_nodes(self.root) if n.text == "能力")
        bounds = find_clickable_container(self.root, label)
        self.assertIsNotNone(bounds)
        self.assertEqual(bounds.as_list(), [367, 2148, 713, 2358])


class DumpIdentityTest(unittest.TestCase):
    def test_same_tree_same_id(self) -> None:
        first = parse_bridge_json(bridge_payload())
        second = parse_bridge_json(bridge_payload())
        self.assertEqual(compute_dump_id(first), compute_dump_id(second))

    def test_text_change_changes_id(self) -> None:
        payload = bridge_payload()
        payload["root"]["children"][0]["children"][0]["children"][0]["text"] = "设置"
        self.assertNotEqual(compute_dump_id(parse_bridge_json(bridge_payload())), compute_dump_id(parse_bridge_json(payload)))

    def test_visible_text_is_deduped_and_ordered(self) -> None:
        payload = bridge_payload()
        payload["root"]["children"][0]["children"][0]["children"].append(
            {"ref": "n5", "text": "能力", "bounds": [10, 2200, 100, 2240], "visible": True}
        )
        root = parse_bridge_json(payload)
        self.assertEqual(visible_text(root), ["设置", "能力"])


if __name__ == "__main__":
    unittest.main()
