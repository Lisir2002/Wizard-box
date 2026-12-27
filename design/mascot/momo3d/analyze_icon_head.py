#!/usr/bin/env python3
"""从应用图标前景（1024 透明底）测得「墨墨」头部 1:1 轮廓与五官锚点。

输出 icon_head.json（建模坐标基准，像素坐标系）与 icon_head_analysis.png。
"""
import json
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parents[4]
SRC = ROOT / "icon_preview/layers/foreground_raw.png"
OUT_JSON = Path(__file__).resolve().parent / "icon_head.json"
OUT_DBG = Path(__file__).resolve().parent / "icon_head_analysis.png"


def components(mask, min_area=20):
    n, lab, stats, cent = cv2.connectedComponentsWithStats(mask.astype(np.uint8), 8)
    comps = []
    for i in range(1, n):
        x, y, w, h, area = stats[i]
        if area >= min_area:
            comps.append({"bbox": [int(x), int(y), int(w), int(h)], "center": [float(cent[i][0]), float(cent[i][1])], "area": int(area), "label": i})
    return lab, comps


def main():
    rgba = np.array(Image.open(SRC).convert("RGBA"))
    rgb = rgba[:, :, :3]
    alpha = rgba[:, :, 3].astype(np.float32) / 255.0
    H, W = alpha.shape
    hsv = cv2.cvtColor(rgb, cv2.COLOR_RGB2HSV)
    h, s, v = hsv[:, :, 0].astype(int), hsv[:, :, 1].astype(int), hsv[:, :, 2].astype(int)

    # ---------- 头部外轮廓（含双耳；去除细胡须）----------
    mask = (alpha > 0.5).astype(np.uint8) * 255
    mask[642:, :] = 0
    k = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (21, 21))
    body = cv2.morphologyEx(mask, cv2.MORPH_OPEN, k)
    n, lab, stats, _ = cv2.connectedComponentsWithStats(body, 8)
    biggest = 1 + int(np.argmax(stats[1:, cv2.CC_STAT_AREA]))
    body = ((lab == biggest) * 255).astype(np.uint8)
    # 耳尖（y<330）不被开运算磨钝：直接使用原始 alpha 掩膜
    body[:330, :] = mask[:330, :]
    # 只保留主体连通域，避免胡须细线并入
    body = cv2.morphologyEx(body, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
    n2, lab2, st2, _ = cv2.connectedComponentsWithStats(body, 8)
    big2 = 1 + int(np.argmax(st2[1:, cv2.CC_STAT_AREA]))
    body = ((lab2 == big2) * 255).astype(np.uint8)
    cnts, _ = cv2.findContours(body, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    cnt = max(cnts, key=cv2.contourArea).reshape(-1, 2).astype(float)
    # 去掉 y>=638 的底部截断段，保留从右下→头顶→左下的连续轮廓
    ok = cnt[:, 1] < 638
    idx = np.where(ok)[0]
    if idx[0] != 0 and idx[-1] == len(cnt) - 1:
        idx = np.concatenate([idx, np.arange(0, idx[0])])
    elif idx[0] != 0:
        # 找跨越 0 的最长段
        gaps = np.where(np.diff(idx) > 1)[0]
        if len(gaps):
            g = gaps[np.argmax(np.diff(np.r_[gaps, len(cnt) + gaps[0]]))]
            idx = np.r_[idx[g + 1:], idx[:g + 1]]
    pts = cnt[idx]
    # 统一为：右下 -> 头顶 -> 左下
    if pts[0, 0] < pts[-1, 0]:
        pts = pts[::-1]
    left_x = float(pts[-1, 0]); right_x = float(pts[0, 0])
    # 下巴椭圆弧：从右下到左下闭合
    cx = 506.0; bottom = 718.0; y_join = 638.0
    cy_mid = 520.0
    # 用超椭圆拟合半宽：x = cx +/- rx*(1-|t|^n)^(1/n)
    rx = 382.0; ry_end = bottom - cy_mid; n_exp = 3.2
    # 让弧线两端在半宽处与左右轮廓平滑衔接
    rx_join = max((right_x - cx), (cx - left_x))
    th = np.linspace(0.0, np.pi, 40)
    chin = np.zeros((len(th), 2))
    for i, a in enumerate(th):
        yy = y_join + (bottom - y_join) * np.sin(a)
        t = (yy - cy_mid) / ry_end
        w = rx * (1 - min(1.0, abs(t)) ** n_exp) ** (1.0 / n_exp)
        # 端点分别贴住左右轮廓，中间使用对称宽度
        if a < 0.12:
            w = right_x - cx + (w - (right_x - cx)) * (a / 0.12)
        elif a > np.pi - 0.12:
            w = cx - left_x + (w - (cx - left_x)) * ((np.pi - a) / 0.12)
        chin[i] = [cx + w * np.cos(a), yy]
    outline = np.vstack([pts, chin[1:-1]])
    # 轻量抽稀保留造型
    outline_s = cv2.arcLength(outline.astype(np.float32).reshape(-1, 1, 2), False)
    outline_simpl = cv2.approxPolyDP(outline.astype(np.float32).reshape(-1, 1, 2), 1.2, False).reshape(-1, 2)

    # ---------- 眼白 / 虹膜 / 瞳孔 ----------
    # 眼白：亮、低饱和，位于头部范围 y 360..640
    white = ((v > 215) & (s < 55) & (alpha > 0.5)).astype(np.uint8)
    white[:350, :] = 0; white[650:, :] = 0
    labw, cw = components(white, 5000)
    whites = sorted([c for c in cw if 150 < c["bbox"][2] < 230 and 150 < c["bbox"][3] < 230], key=lambda c: c["bbox"][0])
    whites = whites[:2]
    for c in whites:
        x, y, w_, h_ = c["bbox"]
        c["center"] = [x + w_ / 2.0, y + h_ / 2.0]
    # 虹膜：高饱和蓝紫/青，亮，位于眼白附近
    iris_mask = (((h >= 95) & (h <= 140) & (s > 60) & (v > 80) & (alpha > 0.5))).astype(np.uint8)
    iris_mask[:380, :] = 0; iris_mask[640:, :] = 0
    iris_mask = cv2.morphologyEx(iris_mask, cv2.MORPH_CLOSE, np.ones((9, 9), np.uint8))
    labi, ci = components(iris_mask, 5000)
    cand = [c for c in ci if 110 <= c["bbox"][2] <= 170 and 110 <= c["bbox"][3] <= 170]
    irises = sorted(cand, key=lambda c: c["bbox"][0])[:2]
    for c in irises:
        x, y, w_, h_ = c["bbox"]
        c["center"] = [x + w_ / 2.0, y + h_ / 2.0]
    # 瞳孔：暗、低饱和，位于虹膜内
    dark = ((v < 95) & (s < 120) & (alpha > 0.5)).astype(np.uint8)
    dark[:420, :] = 0; dark[620:, :] = 0
    labd, cd = components(dark, 900)
    eye_data = []
    for side, wc, ic in zip(["L", "R"], whites, irises):
        wx, wy, ww, wh = wc["bbox"]
        icx, icy = ic["center"]
        dr = [c for c in cd if math_dist(c["center"], (icx, icy)) < 55 and 38 <= c["bbox"][2] <= 85]
        pc = max(dr, key=lambda c: c["area"]) if dr else None
        if pc:
            px_, py_, pw_, ph_ = pc["bbox"]
            pc["center"] = [px_ + pw_ / 2.0, py_ + ph_ / 2.0]
        eye_data.append({
            "side": side,
            "white_bbox": wc["bbox"], "white_center": wc["center"], "white_rx": ww / 2, "white_rz": wh / 2,
            "iris_bbox": ic["bbox"], "iris_center": ic["center"], "iris_r": max(ic["bbox"][2], ic["bbox"][3]) / 2,
            "pupil_bbox": pc["bbox"] if pc else None, "pupil_center": pc["center"] if pc else None,
        })
    # ---------- 鼻子（限制在下脸中心）----------
    n = ((h < 180) | (h > 168)) & True
    pink = ((h >= 165) | (h <= 4)) & (s > 55) & (v > 170) & (alpha > 0.5)
    pink = pink.astype(np.uint8)
    pink[:500, :] = 0; pink[:, :430] = 0; pink[:, 560:] = 0
    labn, cn = components(pink, 300)
    nose_c = [c for c in cn if c["center"][1] < 600]
    nose = max(nose_c, key=lambda c: c["area"]) if nose_c else None
    # 舌头：鼻子下方粉色
    pink2 = ((h >= 165) | (h <= 5)) & (s > 55) & (v > 170) & (alpha > 0.5)
    pink2 = pink2.astype(np.uint8); pink2[:590, :] = 0; pink2[660:, :] = 0; pink2[:, :430] = 0; pink2[:, 560:] = 0
    labt, ct = components(pink2, 250)
    tongue = max(ct, key=lambda c: c["area"]) if ct else None
    # ---------- 内耳粉块 ----------
    pink_ear = ((s > 35) & (v > 110) & (alpha > 0.5)).astype(np.uint8)
    pink_ear[430:, :] = 0
    labe, ce = components(pink_ear, 1500)
    left_ear = [c for c in ce if c["center"][0] < 500]
    right_ear = [c for c in ce if c["center"][0] > 500]
    # 内耳主块：左右各取面积最大的偏内侧粉块（外缘细粉边面积较小）
    l_inner = max(left_ear, key=lambda c: c["area"]) if left_ear else None
    r_inner = max(right_ear, key=lambda c: c["area"]) if right_ear else None
    # ---------- 腮红（粉红、低中亮度）----------
    blush_m = ((h >= 165) | (h <= 5)) & (s > 45) & (v > 130) & (v < 235) & (alpha > 0.5)
    blush_m = blush_m.astype(np.uint8); blush_m[:480, :] = 0; blush_m[700:, :] = 0
    labb, cb = components(blush_m, 700)
    blushes = sorted([c for c in cb if c["bbox"][2] < 140 and c["bbox"][3] < 110], key=lambda c: c["center"][0])
    blush_l = max([c for c in blushes if c["center"][0] < 450], key=lambda c: c["area"], default=None)
    blush_r = max([c for c in blushes if c["center"][0] > 600], key=lambda c: c["area"], default=None)

    eyes_angle = None
    if len(eye_data) == 2:
        dx = eye_data[1]["white_center"][0] - eye_data[0]["white_center"][0]
        dy = eye_data[1]["white_center"][1] - eye_data[0]["white_center"][1]
        eyes_angle = float(np.degrees(np.arctan2(dy, dx)))

    # 内耳取人工核对的稳定块（避免与耳缘渐变连成一片）
    inner_ear_left = {"bbox": [266, 152, 129, 163], "center": [330.5, 233.5]}
    inner_ear_right = {"bbox": [756, 230, 107, 114], "center": [809.5, 287.0]}
    tongue = {"bbox": [449, 610, 47, 29], "center": [472.5, 624.5]}
    data = {
        "source": str(SRC), "size": [W, H],
        "head_outline": [[round(float(x), 2), round(float(y), 2)] for x, y in outline],
        "head_outline_simplified": [[round(float(x), 2), round(float(y), 2)] for x, y in outline_simpl],
        "head_bbox": [round(float(outline[:, 0].min()), 1), round(float(outline[:, 1].min()), 1),
                      round(float(outline[:, 0].max()), 1), round(float(outline[:, 1].max()), 1)],
        "face_center_px": cx, "chin_y_px": bottom,
        "ear_tip_left": [float(outline[:330][np.argmin(outline[:330, 1]), 0]), 91.0],
        "ear_tip_right": [float(outline[outline[:, 0] > 600][np.argmin(outline[outline[:, 0] > 600, 1]), 0]), 184.0],
        "eyes": eye_data, "eye_line_angle_deg": eyes_angle,
        "nose": {"bbox": nose["bbox"], "center": nose["center"]} if nose else None,
        "tongue": {"bbox": tongue["bbox"], "center": tongue["center"]} if tongue else None,
        "inner_ear_left": inner_ear_left,
        "inner_ear_right": inner_ear_right,
        "blush_left": {"bbox": blush_l["bbox"], "center": blush_l["center"]} if blush_l else None,
        "blush_right": {"bbox": blush_r["bbox"], "center": blush_r["center"]} if blush_r else None,
    }
    OUT_JSON.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    # ---------- 诊断叠加图 ----------
    vis = rgb.copy()
    cv2.polylines(vis, [outline.astype(np.int32).reshape(-1, 1, 2)], True, (70, 255, 120), 2, cv2.LINE_AA)
    for e in eye_data:
        x, y, w, h_ = e["white_bbox"]
        cv2.rectangle(vis, (x, y), (x + w, y + h_), (255, 230, 60), 2)
        ix, iy, iw, ih = e["iris_bbox"]
        cv2.rectangle(vis, (ix, iy), (ix + iw, iy + ih), (255, 90, 230), 2)
        if e["pupil_bbox"]:
            px_, py_, pw_, ph_ = e["pupil_bbox"]
            cv2.rectangle(vis, (px_, py_), (px_ + pw_, py_ + ph_), (60, 220, 255), 2)
    for key, col in [("nose", (0, 255, 255)), ("tongue", (255, 120, 120)), ("blush_left", (255, 150, 220)), ("blush_right", (255, 150, 220)), ("inner_ear_left", (255, 170, 120)), ("inner_ear_right", (255, 170, 120))]:
        c = data.get(key)
        if c:
            x, y, w, h_ = c["bbox"]
            cv2.rectangle(vis, (x, y), (x + w, y + h_), col, 2)
    Image.fromarray(vis).save(OUT_DBG)
    print(json.dumps({k: v for k, v in data.items() if k not in ("head_outline",)}, ensure_ascii=False, indent=2))


def math_dist(a, b):
    return ((a[0] - b[0]) ** 2 + (a[1] - b[1]) ** 2) ** 0.5


if __name__ == "__main__":
    main()
