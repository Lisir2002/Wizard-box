#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""image_slice：长图按块高分页切分或按 ROI 矩形裁剪局部（经宿主桥 v1）。仅标准库。"""

import json
import sys

from bridge_client import BridgeError, call

MISSING_ID_MESSAGE = (
    "image_slice 需要提供附件编号，参数名必须是 id"
    "（不是 attachment_id 等其他名称）；可先用 attachment_list 查看附件编号。"
)


def _read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
    except ValueError:
        return {}
    return value if isinstance(value, dict) else {}


def _coerce_int(value, default):
    if isinstance(value, bool) or not isinstance(value, int):
        return default
    return value


def _emit(output, is_error, artifact="", media=None, vision_refused=False):
    envelope = {
        "ok": not is_error,
        "output": output,
        "isError": bool(is_error),
        "media": list(media) if media else [],
        "artifact": artifact,
        "visionRefused": bool(vision_refused),
    }
    sys.stdout.write(json.dumps(envelope, ensure_ascii=False) + "\n")


def main():
    args = _read_args()
    raw_id = args.get("id")
    if not isinstance(raw_id, str) or not raw_id.strip():
        _emit(MISSING_ID_MESSAGE, True, "")
        return

    params = {"id": raw_id.strip()}

    region = args.get("region")
    if isinstance(region, dict):
        params["region"] = region

    for key in ("block_height", "overlap", "cursor", "limit"):
        value = args.get(key)
        if value is not None:
            params[key] = _coerce_int(value, 0)

    try:
        outcome = call("image.slice", extra=params)
        _emit(outcome["output"], outcome["isError"], outcome["artifact"],
              outcome["media"], outcome["visionRefused"])
    except BridgeError as exc:
        _emit("图片切片失败：%s" % exc, True, "")
    except Exception as exc:
        _emit("图片切片失败：%s" % exc, True, "")


if __name__ == "__main__":
    main()
