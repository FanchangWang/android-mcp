"""模板搜索的回归用例：命中、去重、区域排除、尺寸不足。

图像全部现场合成（带噪点背景 + 内部图案），避免纯色模板退化到"处处 1.0"。
"""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import cv2
import numpy as np

from android_mcp.vision import match_template


def draw_scene(width: int = 400, height: int = 300) -> np.ndarray:
    rng = np.random.default_rng(7)
    image = rng.integers(40, 90, size=(height, width, 3), dtype=np.uint8)
    # 两个明显不同的图案：一个带内部标记的方块 + 一个圆。
    # 内部标记不能省：纯色块做模板时 TM_CCOEFF_NORMED 方差为 0，会退化成处处 1.0。
    cv2.rectangle(image, (40, 40), (100, 100), (30, 180, 220), -1)
    cv2.line(image, (50, 50), (90, 90), (255, 255, 255), 3)
    cv2.circle(image, (300, 200), 30, (220, 90, 30), -1)
    cv2.line(image, (285, 200), (315, 200), (255, 255, 255), 2)
    return image


class MatchTemplateTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.scene = draw_scene()
        self.scene_path = str(self.dir / "scene.png")
        cv2.imwrite(self.scene_path, self.scene)
        # 模板直接从场景里裁，保证像素一致。
        self.rect_template = str(self.dir / "rect.png")
        cv2.imwrite(self.rect_template, self.scene[40:100, 40:100])

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_finds_exact_copy_with_full_score(self) -> None:
        hits = match_template(self.scene_path, self.rect_template, threshold=0.9)
        self.assertTrue(hits, "identical crop must match")
        self.assertAlmostEqual(hits[0]["score"], 1.0, places=3)
        self.assertEqual(hits[0]["center"], [70, 70])
        self.assertEqual(hits[0]["bbox"], [40, 40, 100, 100])

    def test_region_excludes_the_pattern(self) -> None:
        hits = match_template(self.scene_path, self.rect_template, region=[200, 150, 400, 300])
        self.assertEqual(hits, [])

    def test_region_keeps_coordinates_in_scene_space(self) -> None:
        hits = match_template(self.scene_path, self.rect_template, region=[0, 0, 200, 200])
        self.assertTrue(hits)
        self.assertEqual(hits[0]["center"], [70, 70])

    def test_region_is_clamped_and_coordinates_real(self) -> None:
        hits = match_template(self.scene_path, self.rect_template, region=[-50, -50, 200, 200])
        self.assertTrue(hits)
        self.assertEqual(hits[0]["center"], [70, 70])

    def test_large_template_returns_nothing(self) -> None:
        big = str(self.dir / "big.png")
        cv2.imwrite(big, draw_scene(width=500, height=400))
        self.assertEqual(match_template(self.scene_path, big), [])

    def test_scaled_template_needs_scales(self) -> None:
        small = str(self.dir / "half.png")
        cv2.imwrite(small, cv2.resize(self.scene[40:100, 40:100], None, fx=0.5, fy=0.5))
        self.assertEqual(match_template(self.scene_path, small, threshold=0.9), [])
        hits = match_template(self.scene_path, small, threshold=0.8, scales=[2.0])
        self.assertTrue(hits, "scale list must let a half-size template match")

    def test_missing_file_raises(self) -> None:
        with self.assertRaises(ValueError):
            match_template(self.scene_path, str(self.dir / "nope.png"))

    def test_empty_region_raises(self) -> None:
        with self.assertRaises(ValueError):
            match_template(self.scene_path, self.rect_template, region=[10, 10, 10, 10])


if __name__ == "__main__":
    unittest.main()
