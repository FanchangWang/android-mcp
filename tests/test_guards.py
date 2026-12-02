"""节点索引越界、batch 白名单、adb state 解析：三处曾经静默出错的判定。

不碰设备：选路、dump 与 adb shell 都换成桩，只验证判定本身。
"""

from __future__ import annotations

import unittest

from android_mcp.channels.adb import AdbChannel
from android_mcp.config import SETTINGS
from android_mcp.errors import McpError, Reason
from android_mcp.models import Bounds, Dump, ScreenInfo, UiNode
from android_mcp.profiles import Profile
from android_mcp.router import Router


def _node(ref: str, text: str, y: int) -> UiNode:
    return UiNode(ref=ref, text=text, clickable=True, bounds=Bounds(x1=0, y1=y, x2=200, y2=y + 100))


def _dump() -> Dump:
    root = UiNode(
        ref="n0",
        bounds=Bounds(x1=0, y1=0, x2=1080, y2=2400),
        children=[_node("n1", "确定", 100), _node("n2", "确定", 300)],
    )
    return Dump(
        dump_id="d123",
        source="a11y",
        nodes=[root],
        flat_text=["确定"],
        package="com.example.app",
        activity=".Main",
        width=1080,
        height=2400,
        node_count=3,
    )


class ResolveTargetIndexTest(unittest.TestCase):
    def setUp(self) -> None:
        self.router = Router(SETTINGS)
        self.router._select = lambda package: ("a11y", Profile(package="com.example.app"))  # type: ignore[assignment]
        self.router._dump_via = lambda channel: _dump()  # type: ignore[assignment]
        self.router.tap = lambda **kwargs: {"ok": True}  # type: ignore[assignment]

    def test_valid_index_picks_that_candidate(self) -> None:
        _chosen, _dump_obj, node, _bounds = self.router._resolve_target(
            "com.example.app", None, "确定", None, None, None, 1, False
        )
        self.assertEqual(node.ref, "n2")

    def test_out_of_range_index_is_not_silently_clamped(self) -> None:
        with self.assertRaises(McpError) as ctx:
            self.router._resolve_target("com.example.app", None, "确定", None, None, None, 5, False)
        self.assertEqual(ctx.exception.reason, Reason.NOT_FOUND)
        self.assertIn("out of range", ctx.exception.detail)

    def test_negative_index_is_rejected(self) -> None:
        with self.assertRaises(McpError) as ctx:
            self.router._resolve_target("com.example.app", None, "确定", None, None, None, -1, False)
        self.assertEqual(ctx.exception.reason, Reason.NOT_FOUND)


class BatchAllowListTest(unittest.TestCase):
    def setUp(self) -> None:
        self.router = Router(SETTINGS)
        self.calls: list[str] = []
        self.router.ui_dump = lambda **kwargs: self.calls.append("ui_dump") or {"ok": True}  # type: ignore[assignment]
        self.router.screen_info = lambda **kwargs: self.calls.append("screen_info") or {"ok": True}  # type: ignore[assignment]
        self.router._dump_via = lambda channel: self.calls.append("_dump_via") or _dump()  # type: ignore[assignment]

    def test_private_helper_cannot_be_chained(self) -> None:
        result = self.router.batch([{"tool": "_dump_via", "args": {"channel": "a11y"}}])
        self.assertTrue(result["failed"])
        self.assertEqual(result["steps"][0]["reason"], "unsupported")
        self.assertNotIn("_dump_via", self.calls)

    def test_batch_cannot_call_itself(self) -> None:
        result = self.router.batch([{"tool": "batch", "args": {"steps": []}}])
        self.assertEqual(result["steps"][0]["reason"], "unsupported")

    def test_public_tool_runs(self) -> None:
        result = self.router.batch([{"tool": "screen_info"}])
        self.assertFalse(result["failed"])
        self.assertEqual(self.calls, ["screen_info"])

    def test_android_prefixed_tool_name_also_runs(self) -> None:
        # 配方里写的是工具名 android_screen_info，路由层方法名是 screen_info。
        result = self.router.batch([{"tool": "android_screen_info"}])
        self.assertFalse(result["failed"])
        self.assertEqual(result["steps"][0]["tool"], "android_screen_info")
        self.assertEqual(self.calls, ["screen_info"])

    def test_android_prefixed_private_helper_is_still_rejected(self) -> None:
        result = self.router.batch([{"tool": "android__dump_via", "args": {"channel": "a11y"}}])
        self.assertEqual(result["steps"][0]["reason"], "unsupported")


class AdbStateParsingTest(unittest.TestCase):
    def _channel(self, raw: str) -> AdbChannel:
        channel = AdbChannel("adb", serial="emulator-5554")
        channel.shell_line = lambda command, timeout=None: raw  # type: ignore[assignment]
        channel.foreground = lambda: ("com.example.app", ".Main")  # type: ignore[assignment]
        channel.getprop = lambda name: ""  # type: ignore[assignment]
        channel.screen_info = lambda: ScreenInfo(  # type: ignore[assignment]
            width=1080, height=2400, package="com.example.app", activity=".Main"
        )
        return channel

    def test_null_adb_enabled_does_not_swallow_dev_options(self) -> None:
        # settings get 在部分 ROM 上返回 null，旧实现会把下一行的 1 当成 adb_enabled。
        raw = "\n".join(
            [
                "ADB=null",
                "DEV=1",
                "WAKE=mWakefulness=Awake",
                "LOCK=mKeyguardShowing=false",
            ]
        )
        state = self._channel(raw).state()
        self.assertIsNone(state["adb_enabled"])
        self.assertTrue(state["development_settings_enabled"])
        self.assertTrue(state["screen_on"])
        self.assertFalse(state["locked"])

    def test_off_values_are_parsed_explicitly(self) -> None:
        raw = "\n".join(
            [
                "ADB=0",
                "DEV=0",
                "WAKE=mWakefulness=Asleep",
                "LOCK=mDreamingLockscreen=true",
            ]
        )
        state = self._channel(raw).state()
        self.assertFalse(state["adb_enabled"])
        self.assertFalse(state["development_settings_enabled"])
        self.assertFalse(state["screen_on"])
        self.assertTrue(state["locked"])


if __name__ == "__main__":
    unittest.main()
