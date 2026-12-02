"""click_at 的坐标保护：旧图/裁剪图/越界/旋转/换包/比例换算。

不碰设备：_screen_for 与 tap 都被替换成桩，只在内存里验证判定与换算。
"""

from __future__ import annotations

import time
import unittest

from android_mcp.config import SETTINGS
from android_mcp.errors import McpError, Reason
from android_mcp.router import Router


class ClickAtTest(unittest.TestCase):
    def setUp(self) -> None:
        self.router = Router(SETTINGS)
        self.screen = {"width": 1080, "height": 2400, "package": "com.example.app"}
        self.taps: list[tuple[int, int]] = []
        self.durations: list[int] = []
        self.router._screen_for = lambda channel: self.screen  # type: ignore[assignment]
        self.router.tap = self._fake_tap  # type: ignore[assignment]

    def _fake_tap(self, x=None, y=None, **kwargs):  # type: ignore[no-untyped-def]
        self.taps.append((int(x), int(y)))
        self.durations.append(int(kwargs.get("duration_ms") or 0))
        return {"ok": True, "channel": "a11y", "tapped": {"x": int(x), "y": int(y)}}

    def _register(self, **overrides) -> str:  # type: ignore[no-untyped-def]
        shot = {
            "at": time.time(),
            "width": 1080,
            "height": 2400,
            "package": "com.example.app",
            "channel": "a11y",
            "region": None,
        }
        shot.update(overrides)
        self.router._shots["s_1"] = shot
        return "s_1"

    def test_unknown_screenshot(self) -> None:
        with self.assertRaises(McpError) as ctx:
            self.router.click_at(10, 20, "s_missing")
        self.assertEqual(ctx.exception.reason, Reason.UNKNOWN_SCREENSHOT)

    def test_expired_screenshot(self) -> None:
        self._register(at=time.time() - 120)
        with self.assertRaises(McpError) as ctx:
            self.router.click_at(10, 20, "s_1", max_age_s=30)
        self.assertEqual(ctx.exception.reason, Reason.STALE_OBSERVATION)

    def test_cropped_screenshot_is_rejected(self) -> None:
        self._register(region=[0, 0, 540, 1200])
        with self.assertRaises(McpError) as ctx:
            self.router.click_at(10, 20, "s_1")
        self.assertEqual(ctx.exception.reason, Reason.STALE_OBSERVATION)

    def test_out_of_bounds(self) -> None:
        self._register()
        with self.assertRaises(McpError):
            self.router.click_at(1080, 10, "s_1")

    def test_rotation_is_detected(self) -> None:
        self._register()
        self.screen = {"width": 2400, "height": 1080, "package": "com.example.app"}
        with self.assertRaises(McpError) as ctx:
            self.router.click_at(10, 20, "s_1")
        self.assertEqual(ctx.exception.reason, Reason.STALE_OBSERVATION)

    def test_same_size_taps_as_is(self) -> None:
        self._register()
        result = self.router.click_at(540, 1200, "s_1")
        self.assertEqual(self.taps[-1], (540, 1200))
        self.assertNotIn("mapped", result["tapped"])

    def test_scaled_screen_is_mapped_not_rejected(self) -> None:
        # 桥截图常是物理分辨率，input 走兼容分辨率：按比例换算。
        self._register(width=540, height=1200)
        self.screen = {"width": 1080, "height": 2400, "package": "com.example.app"}
        result = self.router.click_at(270, 600, "s_1")
        self.assertEqual(self.taps[-1], (540, 1200))
        self.assertEqual(result["tapped"]["mapped"]["to"], [540, 1200])

    def test_foreground_package_mismatch(self) -> None:
        self._register()
        with self.assertRaises(McpError) as ctx:
            self.router.click_at(10, 20, "s_1", package="com.other.app")
        self.assertEqual(ctx.exception.reason, Reason.STALE_OBSERVATION)

    def test_duration_is_forwarded(self) -> None:
        self._register()
        self.router.click_at(10, 20, "s_1", duration_ms=200)
        self.assertEqual(self.taps[-1], (10, 20))
        self.assertEqual(self.durations[-1], 200)


if __name__ == "__main__":
    unittest.main()
