#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""attachment_read：按行段读取单个文本/代码附件的归一化副本（经宿主桥 v1）。仅标准库。"""

import json
import sys

from bridge_client import BridgeError, call

MISSING_ID_MESSAGE = (
    "attachment_read 需要提供附件编号，参数名必须是 id"
    "（不是 attachment_id 等其他名称）；可先用 attachment_list 查看附件编号。"
)

# 与宿主侧 TextNormalizer.MAX_LINES 保持一致：end_line 缺省读到副本末尾（800 行上限）。
MAX_LINES = 800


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

    attachment_id = raw_id.strip()
    params = {"id": attachment_id}

    raw_start = args.get("start_line")
    if raw_start is not None:
        params["start_line"] = _coerce_int(raw_start, 0)
    raw_end = args.get("end_line")
    if raw_end is not None:
        params["end_line"] = _coerce_int(raw_end, MAX_LINES)

    try:
        outcome = call("attachment.read", extra=params)
        _emit(outcome["output"], outcome["isError"], outcome["artifact"],
              outcome["media"], outcome["visionRefused"])
    except BridgeError as exc:
        _emit("附件分段读取失败：%s" % exc, True, "")
    except Exception as exc:
        _emit("附件分段读取失败：%s" % exc, True, "")


if __name__ == "__main__":
    main()
