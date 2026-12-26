#!/usr/bin/env python3
"""生成墨墨 3D 模型使用的 2D 程序化贴图（眼睛、毛发渐变、耳内渐变、腮红）。"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter
import math, random

OUT = Path(__file__).resolve().parent / "textures"
OUT.mkdir(parents=True, exist_ok=True)


def lerp(a, b, t):
    return tuple(int(round(a[i] + (b[i] - a[i]) * t)) for i in range(len(a)))


def make_eye():
    S = 512
    im = Image.new("RGB", (S, S), (252, 250, 255))
    d = ImageDraw.Draw(im)
    # 眼白边缘轻微冷紫阴影
    for r in range(250, 150, -4):
        t = (r - 150) / 100
        c = lerp((252, 250, 255), (222, 220, 246), t * 0.55)
        d.ellipse((S/2-r, S/2-r, S/2+r, S/2+r), fill=c)
    # 虹膜：上紫下青渐变
    cx, cy, R = 256, 268, 158
    iris = Image.new("RGB", (S, S), (0, 0, 0))
    px = iris.load()
    for y in range(S):
        for x in range(S):
            dx, dy = x - cx, y - cy
            dist = math.hypot(dx, dy) / R
            if dist <= 1.05:
                ty = (dy + R) / (2 * R)
                top = (103, 84, 245)
                mid = (108, 148, 255)
                bot = (178, 238, 255)
                if ty < 0.5:
                    col = lerp(top, mid, ty / 0.5)
                else:
                    col = lerp(mid, bot, (ty - 0.5) / 0.5)
                # 中心更亮、外圈压暗
                k = 1.0 - 0.28 * max(0.0, dist - 0.45) / 0.55
                col = tuple(int(c * k) for c in col)
                # 右下方向柔光
                g = max(0.0, 1.0 - math.hypot(dx - 55, dy - 65) / 150)
                col = (min(255, col[0] + int(55 * g)), min(255, col[1] + int(48 * g)), min(255, col[2] + int(28 * g)))
                px[x, y] = col
    mask = Image.new("L", (S, S), 0)
    dm = ImageDraw.Draw(mask)
    dm.ellipse((cx-R, cy-R, cx+R, cy+R), fill=255)
    im.paste(iris, (0, 0), mask)
    d = ImageDraw.Draw(im)
    # 虹膜外环
    d.ellipse((cx-R, cy-R, cx+R, cy+R), outline=(38, 38, 92), width=10)
    # 虹膜放射纹
    for i in range(36):
        a = i * math.pi * 2 / 36 + 0.1
        r0, r1 = R * 0.48, R * 0.92
        col = (62, 78, 170) if i % 2 else (195, 228, 255)
        d.line((cx + math.cos(a)*r0, cy + math.sin(a)*r0, cx + math.cos(a)*r1, cy + math.sin(a)*r1), fill=col, width=2)
    # 瞳孔
    pr = 76
    d.ellipse((cx-pr, cy-pr+2, cx+pr, cy+pr+2), fill=(10, 11, 32))
    # 瞳孔内微弱蓝紫反光
    d.ellipse((cx-46, cy-44+2, cx+18, cy+26+2), fill=(28, 28, 66))
    # 高光：左上大圆 + 右下小圆 + 星点
    d.ellipse((176, 174, 242, 240), fill=(255, 255, 255))
    d.ellipse((178, 222, 200, 244), fill=(255, 255, 255))
    d.ellipse((310, 316, 342, 348), fill=(255, 255, 255))
    d.ellipse((344, 300, 356, 312), fill=(255, 255, 255))
    # 四芒星高光
    def star4(cx0, cy0, r, r2, fill):
        pts = []
        for i in range(8):
            ang = -math.pi/2 + i*math.pi/4
            rr = r if i % 2 == 0 else r2
            pts.append((cx0 + math.cos(ang)*rr, cy0 + math.sin(ang)*rr))
        d.polygon(pts, fill=fill)
    star4(328, 368, 26, 7, (255, 255, 255))
    star4(216, 320, 16, 4, (255, 255, 255))
    star4(286, 402, 11, 3, (220, 246, 255))
    # 眼白外缘轻描边
    d.ellipse((8, 8, S-9, S-9), outline=(205, 200, 238), width=6)
    im = im.filter(ImageFilter.GaussianBlur(0.35))
    im.save(OUT / "eye.png")


def make_fur():
    S = 512
    im = Image.new("RGB", (S, S))
    px = im.load()
    rnd = random.Random(7)
    for y in range(S):
        t = y / (S - 1)
        top = (46, 42, 92)
        mid = (27, 25, 58)
        bot = (15, 14, 33)
        if t < 0.55:
            col = lerp(top, mid, t / 0.55)
        else:
            col = lerp(mid, bot, (t - 0.55) / 0.45)
        for x in range(S):
            n = rnd.randint(-2, 2)
            px[x, y] = tuple(max(0, min(255, c + n)) for c in col)
    im.save(OUT / "fur.png")


def make_inner_ear():
    S = 256
    im = Image.new("RGB", (S, S))
    px = im.load()
    for y in range(S):
        t = y / (S - 1)
        # v=0 在图像底部? 保持上粉下紫蓝渐变，Blender UV 会自然贴合
        if t < 0.55:
            col = lerp((255, 120, 178), (170, 116, 255), t / 0.55)
        else:
            col = lerp((170, 116, 255), (116, 190, 255), (t - 0.55) / 0.45)
        for x in range(S):
            px[x, y] = col
    im.save(OUT / "inner_ear.png")


def make_blush():
    S = 256
    im = Image.new("RGBA", (S, S), (255, 150, 180, 0))
    px = im.load()
    for y in range(S):
        for x in range(S):
            dx, dy = (x - S/2) / (S/2), (y - S/2) / (S/2)
            dist = math.sqrt(dx*dx * 1.7 + dy*dy * 1.2)
            a = max(0.0, 1.0 - dist)
            a = a * a * 190
            px[x, y] = (255, 150, 178, int(a))
    im.save(OUT / "blush.png")
    print("textures written to", OUT)


if __name__ == "__main__":
    make_eye()
    make_fur()
    make_inner_ear()
    make_blush()
