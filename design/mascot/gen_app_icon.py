#!/usr/bin/env python3
"""从 1024 栅格源稿生成 Android 应用图标（自适应图标 + 旧式图标 + 单色主题层）。

源稿（design/mascot/icon-raster/）：
  background.png  1024x1024 满幅深紫蓝渐变背景
  foreground.png  1024x1024 透明底前景（墨墨 + 盒子 + 星芒，已收在安全区内）
"""
from __future__ import annotations

import math
from pathlib import Path

from PIL import Image, ImageDraw

HERE = Path(__file__).resolve().parent
SRC = HERE / "icon-raster"
RES = HERE.parent.parent / "app/src/main/res"

BUCKETS = {
    "mdpi": (48, 108),
    "hdpi": (72, 162),
    "xhdpi": (96, 216),
    "xxhdpi": (144, 324),
    "xxxhdpi": (192, 432),
}

# 自适应图标的 108dp 图层中，系统实际可见区域约为中央 72dp。
VISIBLE_CROP = 683  # 1024 * 72 / 108


def rounded_mask(size: int, kind: str) -> Image.Image:
    scale = 4
    big = size * scale
    mask = Image.new("L", (big, big), 0)
    draw = ImageDraw.Draw(mask)
    if kind == "circle":
        draw.ellipse((0, 0, big - 1, big - 1), fill=255)
    else:
        radius = int(big * 0.24)
        draw.rounded_rectangle((0, 0, big - 1, big - 1), radius=radius, fill=255)
    return mask.resize((size, size), Image.LANCZOS)


def make_monochrome(fg: Image.Image) -> Image.Image:
    """以透明前景的轮廓生成白色单色层，并镂空眼睛与胸口星芒。"""
    w, h = fg.size
    alpha = fg.getchannel("A")
    hole = Image.new("L", (w, h), 255)
    draw = ImageDraw.Draw(hole)
    # 眼窝（从前景 1024 画布坐标换算：主体缩放 0.68、偏移 (222,194)）
    for cx, cy, rx, ry in ((389, 471, 60, 63), (621, 491, 61, 63)):
        draw.ellipse((cx - rx, cy - ry, cx + rx, cy + ry), fill=0)
    # 胸口四角星芒镂空
    cx, cy, r_out, r_in = 509, 644, 72, 21
    pts = []
    for i in range(8):
        angle = -math.pi / 2 + i * math.pi / 4
        r = r_out if i % 2 == 0 else r_in
        pts.append((cx + math.cos(angle) * r, cy + math.sin(angle) * r))
    draw.polygon(pts, fill=0)
    # 只允许在主体轮廓内镂空，避免前景外出现噪点
    alpha = Image.composite(alpha, Image.new("L", (w, h), 0), hole)
    white = Image.new("RGBA", (w, h), (255, 255, 255, 0))
    white.putalpha(alpha)
    return white


def main() -> None:
    bg = Image.open(SRC / "background.png").convert("RGB")
    fg = Image.open(SRC / "foreground.png").convert("RGBA")
    if bg.size != (1024, 1024) or fg.size != (1024, 1024):
        raise SystemExit("icon-raster 源稿必须是 1024x1024")

    composed = bg.convert("RGBA")
    composed.alpha_composite(fg)
    mono = make_monochrome(fg)

    # 旧式图标：取系统实际可见的中央 72dp 区域，放大到图标画布，再套圆角/圆形遮罩
    off = (1024 - VISIBLE_CROP) // 2
    visible = composed.crop((off, off, off + VISIBLE_CROP, off + VISIBLE_CROP))

    for bucket, (legacy, adaptive) in BUCKETS.items():
        out = RES / f"mipmap-{bucket}"
        out.mkdir(parents=True, exist_ok=True)

        bg.resize((adaptive, adaptive), Image.LANCZOS).save(out / "ic_launcher_background.png", optimize=True)
        fg.resize((adaptive, adaptive), Image.LANCZOS).save(out / "ic_launcher_foreground.png", optimize=True)
        mono.resize((adaptive, adaptive), Image.LANCZOS).save(out / "ic_launcher_monochrome.png", optimize=True)

        base = visible.resize((legacy, legacy), Image.LANCZOS).convert("RGBA")
        square = base.copy()
        square.putalpha(rounded_mask(legacy, "square"))
        square.save(out / "ic_launcher.png", optimize=True)

        round_icon = base.copy()
        round_icon.putalpha(rounded_mask(legacy, "circle"))
        round_icon.save(out / "ic_launcher_round.png", optimize=True)

    print(f"已从 {SRC} 生成 {len(BUCKETS)} 个密度的应用图标到 {RES / 'mipmap-*'}")


if __name__ == "__main__":
    main()
