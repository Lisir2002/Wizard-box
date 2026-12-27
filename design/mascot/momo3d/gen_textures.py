#!/usr/bin/env python3
"""生成新版 3D 墨墨贴图：复刻图标眼睛（大虹膜蓝紫→青渐变+星高光）、深靛毛色、耳内渐变、腮红。"""
import math, random
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter

OUT = Path(__file__).resolve().parent / "textures"
OUT.mkdir(parents=True, exist_ok=True)


def lerp(a, b, t):
    t = max(0.0, min(1.0, t))
    return tuple(a[i] + (b[i] - a[i]) * t for i in range(len(a)))


def mix3(a, b, c, t):
    return lerp(a, b, t / 0.5) if t < 0.5 else lerp(b, c, (t - 0.5) / 0.5)


def make_eye(side):
    """512 贴图，外接椭圆即眼白边界；比例严格按图标测量。"""
    S = 512
    SS = 2
    N = S * SS
    img = Image.new("RGB", (N, N), (255, 255, 252))
    px = img.load()
    cx = cy = N / 2.0
    R = N / 2.0 - 2 * SS
    if side == "L":
        ir_dx, ir_dy, ir_r = 0.105 * R, 0.0, 0.660 * R
        pu_dx, pu_dy, pu_r = 0.105 * R, 0.055 * R, 0.340 * R
    else:
        ir_dx, ir_dy, ir_r = -0.100 * R, -0.015 * R, 0.675 * R
        pu_dx, pu_dy, pu_r = -0.115 * R, 0.040 * R, 0.335 * R
    ix, iy = cx + ir_dx, cy + ir_dy
    px_, py_ = cx + pu_dx, cy + pu_dy
    for y in range(N):
        for x in range(N):
            dx, dy = x - cx, y - cy
            r = math.hypot(dx, dy) / R
            if r > 1.03:
                continue
            # 眼白：底色近白，边缘轻冷紫阴影，上半略暗
            shade = 0.0
            if r > 0.72:
                shade = ((r - 0.78) / 0.22) ** 2 * 0.10
            top_sh = max(0.0, -dy / R) * 0.03
            col = lerp((255, 255, 252), (232, 230, 250), shade + top_sh)
            # 眼白底部一点冷蓝反光
            if dy > 0 and r > 0.5:
                col = lerp(col, (225, 229, 250), max(0.0, dy / R - 0.45) * 0.35)
            # 虹膜
            ddx, ddy = x - ix, y - iy
            dr = math.hypot(ddx, ddy) / ir_r
            if dr <= 1.0:
                t = (ddy / ir_r + 1.0) / 2.0  # 0 top -> 1 bottom
                # 图标采样：顶部 (84,72,170)，中部亮紫 (133,115,214)，下缘青 (141,215,248)
                if t < 0.45:
                    ic = lerp((44, 38, 120), (68, 58, 150), t / 0.45)
                elif t < 0.72:
                    ic = lerp((68, 58, 150), (100, 84, 186), (t - 0.45) / 0.27)
                else:
                    ic = lerp((100, 84, 186), (118, 194, 238), (t - 0.72) / 0.28)
                # 中心围绕瞳孔的紫色晕
                core = max(0.0, 1.0 - math.hypot(ddx, ddy) / (ir_r * 0.85))
                ic = lerp(ic, (66, 52, 145), core * 0.42)
                # 左上区域更亮，右侧略深
                left_glow = max(0.0, 1.0 - math.hypot(ddx + ir_r * 0.35, ddy + ir_r * 0.1) / (ir_r * 1.1))
                ic = (min(255, ic[0] + left_glow * 34), min(255, ic[1] + left_glow * 24), min(255, ic[2] + left_glow * 28))
                # 外圈深蓝边
                if dr > 0.90:
                    k = (dr - 0.90) / 0.10
                    ic = lerp(ic, (32, 29, 82), k * 0.9)
                # 放射纹
                ang = math.atan2(ddy, ddx)
                streak = (math.sin(ang * 34.0 + 0.7) * 0.5 + 0.5) ** 3 * 0.09
                ic = lerp(ic, (255, 255, 255), streak * (0.35 + 0.55 * t))
                # 下缘高光弧
                if dr > 0.68 and dr < 0.93 and t > 0.68:
                    arc = math.sin((t - 0.68) / 0.25 * math.pi)
                    ic = lerp(ic, (196, 240, 255), arc * 0.35)
                col = ic
                # 瞳孔
                pdr = math.hypot(x - px_, y - py_) / pu_r
                if pdr <= 1.0:
                    pk = lerp((43, 40, 84), (27, 25, 52), min(1.0, pdr * 1.05))
                    col = pk
                    if pdr > 0.82:
                        col = lerp(col, (34, 31, 72), (pdr - 0.82) / 0.18)
                elif pdr < 1.22:
                    # 瞳孔外一圈深紫晕
                    col = lerp(col, (45, 40, 105), (1.22 - pdr) / 0.22 * 0.55)
            px[x, y] = tuple(int(max(0, min(255, c))) for c in col)

    # 外圈柔边
    d = ImageDraw.Draw(img, "RGBA")
    d.ellipse((3 * SS, 3 * SS, N - 3 * SS, N - 3 * SS), outline=(222, 218, 244, 180), width=4 * SS)
    # 高光：大椭圆（左上）+ 小椭圆 + 白色四角星
    def ellipse_blur(bbox, fill, blur=1.2):
        layer = Image.new("RGBA", (N, N), (0, 0, 0, 0))
        dl = ImageDraw.Draw(layer)
        dl.ellipse(tuple(int(v * SS) for v in bbox), fill=fill)
        layer = layer.filter(ImageFilter.GaussianBlur(blur * SS))
        img.paste(Image.alpha_composite(img.convert("RGBA"), layer).convert("RGB"))

    def star4(cxy, r, r2, fill, rot=-math.pi / 2):
        layer = Image.new("RGBA", (N, N), (0, 0, 0, 0))
        dl = ImageDraw.Draw(layer)
        pts = []
        for i in range(8):
            a = rot + i * math.pi / 4
            rr = (r if i % 2 == 0 else r2) * SS
            pts.append((cxy[0] * SS + math.cos(a) * rr, cxy[1] * SS + math.sin(a) * rr))
        dl.polygon(pts, fill=fill)
        layer = layer.filter(ImageFilter.GaussianBlur(0.55 * SS))
        img.paste(Image.alpha_composite(img.convert("RGBA"), layer).convert("RGB"))

    if side == "L":
        ellipse_blur([205, 182, 275, 262], (255, 255, 255, 255), 1.1)
        ellipse_blur([212, 254, 238, 282], (255, 255, 255, 255), 0.8)
        ellipse_blur([338, 368, 372, 402], (255, 255, 255, 255), 1.4)
        star4((352, 262), 31, 7.0, (255, 255, 255, 255), -1.2)
        star4((206, 326), 18, 4.4, (242, 252, 255, 245), -1.0)
        star4((296, 412), 16, 4.0, (232, 250, 255, 240), -1.2)
        star4((392, 346), 9, 2.6, (255, 255, 255, 235))
    else:
        ellipse_blur([215, 168, 283, 248], (255, 255, 255, 255), 1.1)
        ellipse_blur([222, 240, 246, 266], (255, 255, 255, 255), 0.8)
        ellipse_blur([348, 360, 380, 392], (255, 255, 255, 255), 1.4)
        star4((360, 258), 31, 7.0, (255, 255, 255, 255), -1.2)
        star4((222, 316), 18, 4.4, (242, 252, 255, 245), -1.0)
        star4((312, 404), 16, 4.0, (232, 250, 255, 240), -1.2)
        star4((180, 356), 11, 3.0, (255, 255, 255, 235))
    img = img.resize((S, S), Image.LANCZOS)
    img.save(OUT / f"eye_{side.lower()}.png")
    if side == "L":
        img.save(OUT / "eye.png")


def noise_grid(S, seed=7, amp=2.0):
    rnd = random.Random(seed)
    return [[rnd.uniform(-amp, amp) for _ in range(S)] for _ in range(S)]


def make_fur():
    # 头部：深靛 #332F49，左缘偏粉紫、右缘偏蓝、顶部略亮（对齐图标受光）
    S = 512
    nr = noise_grid(S, 11, 2.2)
    im = Image.new("RGB", (S, S))
    px = im.load()
    for y in range(S):
        v = 1.0 - y / (S - 1)  # 顶部为 1
        for x in range(S):
            u = x / (S - 1)
            base = mix3((38, 34, 58), (48, 44, 68), (42, 38, 62), v)
            # 顶部中央微亮
            top = max(0.0, v - 0.55) / 0.45
            base = lerp(base, (62, 56, 90), top * (0.18 + 0.20 * (1 - abs(u - 0.5) * 2)))
            # 左粉右蓝边缘染色
            # 两端渐隐到基础色，避免头部背面 UV 接缝出现异色竖线
            left = math.sin(math.pi * max(0.0, min(1.0, (0.32 - u) / 0.32)))
            right = math.sin(math.pi * max(0.0, min(1.0, (u - 0.68) / 0.32)))
            base = (base[0] + left * 13 - right * 5, base[1] + left * 6 + right * 3, base[2] + left * 4 + right * 15)
            n = nr[y][x]
            px[x, y] = tuple(int(max(0, min(255, c + n))) for c in base)
    im.save(OUT / "fur_head.png")
    # 身体：前中（u=0.5）同色系浅肚皮，两侧深靛
    im = Image.new("RGB", (S, S))
    px = im.load()
    nr = noise_grid(S, 13, 2.0)
    for y in range(S):
        v = 1.0 - y / (S - 1)
        for x in range(S):
            u = x / (S - 1)
            base = mix3((42, 38, 63), (50, 45, 74), (44, 40, 67), v)
            belly_u = max(0.0, 1.0 - abs(u - 0.5) / 0.34)
            belly_v = max(0.0, min(1.0, (v - 0.08) / 0.2)) * max(0.0, min(1.0, (0.74 - v) / 0.2))
            k = (belly_u ** 1.4) * (0.35 + 0.65 * belly_v) * 0.62
            base = lerp(base, (90, 82, 138), k)
            n = nr[y][x]
            px[x, y] = tuple(int(max(0, min(255, c + n))) for c in base)
    im.save(OUT / "fur_body.png")
    # 四肢/尾巴：简洁渐变
    S2 = 256
    im = Image.new("RGB", (S2, S2))
    px = im.load()
    nr = noise_grid(S2, 17, 1.8)
    for y in range(S2):
        t = 1.0 - y / (S2 - 1)
        for x in range(S2):
            base = lerp((41, 37, 61), (55, 50, 82), t)
            # 中央轻微高光
            c = 1 - abs(x / (S2 - 1) - 0.5) * 2
            base = lerp(base, (68, 62, 102), max(0, c - 0.45) * 0.6)
            px[x, y] = tuple(int(max(0, min(255, v + nr[y][x]))) for v in base)
    im.save(OUT / "fur.png")


def make_inner_ears():
    S = 256
    # 左：明亮粉
    im = Image.new("RGB", (S, S)); px = im.load()
    for y in range(S):
        t = y / (S - 1)  # 顶 0 → 底 1
        col = mix3((252, 166, 198), (242, 126, 166), (212, 102, 148), t)
        for x in range(S):
            u = x / (S - 1)
            c2 = lerp(col, (255, 206, 224), max(0.0, 0.5 - abs(u - 0.42)) * 0.7)
            px[x, y] = tuple(int(c2[i]) for i in range(3))
    im.save(OUT / "inner_ear_left.png")
    # 右：粉→紫→青（对齐图标右耳渐变）
    im = Image.new("RGB", (S, S)); px = im.load()
    for y in range(S):
        t = y / (S - 1)
        if t < 0.42:
            col = lerp((240, 132, 175), (190, 134, 204), t / 0.42)
        else:
            col = lerp((190, 134, 204), (118, 188, 238), (t - 0.42) / 0.58)
        for x in range(S):
            u = x / (S - 1)
            col2 = lerp(col, (255, 196, 216), max(0.0, 0.55 - t) * max(0.0, 0.4 - abs(u - 0.55)) * 0.8)
            px[x, y] = tuple(int(col2[i]) for i in range(3))
    im.save(OUT / "inner_ear_right.png")
    im.save(OUT / "inner_ear.png")


def make_blush():
    S = 256
    im = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    px = im.load()
    for y in range(S):
        for x in range(S):
            dx, dy = (x - S / 2) / (S / 2), (y - S / 2) / (S / 2)
            r = math.hypot(dx, dy)
            a = max(0.0, 1.0 - r) ** 1.25
            # 中心柔和亮粉
            col = lerp((255, 156, 176), (236, 112, 142), min(1.0, r))
            px[x, y] = (int(col[0]), int(col[1]), int(col[2]), int(118 * a))
    im.save(OUT / "blush.png")


if __name__ == "__main__":
    make_eye("L"); make_eye("R")
    make_fur(); make_inner_ears(); make_blush()
    print("textures ->", OUT)
