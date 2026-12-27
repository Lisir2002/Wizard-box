#!/usr/bin/env python3
"""把正交渲染的 3D 头部按图标坐标精确叠到应用图标前景上，校验 1:1 轮廓与五官锚点。

输入：_head_ortho.png（build_momo.py 生成，正交相机 ortho_scale=1.64、中心 (0,-6,1.48)、1024）
输出：preview_head_compare.png（左图标 / 右 3D）、preview_head_overlay.png（55% 叠加）、控制台 IoU。
"""
import json
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
SRC = ROOT / "icon_preview/layers/foreground_raw.png"
ORTHO = HERE / "_head_ortho.png"

S = 1.26 / 760.0
Z0 = 1.075
CX, CHIN = 506.0, 718.0
ORTHO_SCALE, ORTHO_CX_Z = 1.64, 1.48


def main():
    fg = Image.open(SRC).convert("RGBA")
    ren = Image.open(ORTHO).convert("RGBA")
    scale = (ORTHO_SCALE / 1024.0) / S
    rw = int(round(1024 * scale))
    ren_s = ren.resize((rw, rw), Image.LANCZOS)
    cy = CHIN - (ORTHO_CX_Z - Z0) / S
    canvas = Image.new("RGBA", (1024, 1024), (0, 0, 0, 0))
    canvas.alpha_composite(ren_s, (int(round(CX - rw / 2)), int(round(cy - rw / 2))))

    bg_icon = Image.new("RGBA", (1024, 1024), (238, 238, 244, 255)); bg_icon.alpha_composite(fg)
    bg_ren = Image.new("RGBA", (1024, 1024), (238, 238, 244, 255)); bg_ren.alpha_composite(canvas)
    crop = (90, 50, 950, 750)
    side = Image.new("RGB", (1536, 700), (16, 15, 32))
    side.paste(bg_icon.crop(crop).resize((768, 700), Image.LANCZOS), (0, 0))
    side.paste(bg_ren.crop(crop).resize((768, 700), Image.LANCZOS), (768, 0))
    side.save(HERE / "preview_head_compare.png")

    ov = Image.blend(bg_icon, bg_ren, 0.5).crop(crop).resize((860, 700), Image.LANCZOS)
    ov.save(HERE / "preview_head_overlay.png")

    a = np.array(fg)[:, :, 3] > 128
    b = np.array(canvas)[:, :, 3] > 128
    # 图标在 y>=642 被盒沿/爪遮挡，只比较可见头部
    a[642:] = False; b[642:] = False
    iou = float((a & b).sum() / (a | b).sum())
    # 五官锚点：在渲染图中提取眼白/鼻/舌颜色块作对照
    rgb = np.array(canvas)[:, :, :3].astype(int); al = np.array(canvas)[:, :, 3]
    white = (al > 200) & (rgb[:, :, 0] > 190) & (rgb[:, :, 1] > 185) & (rgb[:, :, 2] > 190)
    eye_boxes = {}
    for name, (x0, x1, y0, y1) in {"eyeL": (180, 480, 340, 650), "eyeR": (540, 820, 380, 680)}.items():
        ys, xs = np.where(white[y0:y1, x0:x1])
        eye_boxes[name] = [int(xs.min() + x0), int(ys.min() + y0), int(xs.max() + x0), int(ys.max() + y0)] if len(xs) else None
    metrics = {
        "silhouette_iou_visible_head": round(iou, 4),
        "icon_eyeL_bbox": [233, 379, 423, 574], "render_eyeL_bbox": eye_boxes["eyeL"],
        "icon_eyeR_bbox": [567, 424, 769, 626], "render_eyeR_bbox": eye_boxes["eyeR"],
        "icon_nose_center": [476.4, 551.6], "icon_tongue_center": [472.5, 624.5],
    }
    (HERE / "head_verify.json").write_text(json.dumps(metrics, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(metrics, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
