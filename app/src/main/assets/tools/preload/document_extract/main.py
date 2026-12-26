#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""document_extract：按工作区路径或附件编号读取归一化文档正文（经宿主桥 v1）。仅标准库。"""

import json
import sys

from bridge_client import BridgeError, call

EMPTY_PATH_ID_MESSAGE = (
    "document_extract 需要提供 path 或 id（二选一）；参数名必须是 path 或 id，"
    "不是 attachment_id 或 file_path。"
)
BOTH_PATH_ID_MESSAGE = (
    "document_extract 的 path 与 id 只能二选一：path 用于工作区文件，id 用于收件箱附件。"
)

# 与宿主侧 DocumentExtractView.DEFAULT_LINE_LIMIT 保持一致：limit 缺省 200 行。
DEFAULT_LIMIT = 200


def _read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
    except ValueError:
        return {}
    return value if isinstance(value, dict) else {}


def _str_arg(value):
    return value.strip() if isinstance(value, str) else ""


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
    path = _str_arg(args.get("path"))
    attachment_id = _str_arg(args.get("id"))

    if not path and not attachment_id:
        _emit(EMPTY_PATH_ID_MESSAGE, True, "")
        return
    if path and attachment_id:
        _emit(BOTH_PATH_ID_MESSAGE, True, "")
        return

    file_path = _str_arg(args.get("file"))
    fmt = _str_arg(args.get("format")) or "auto"
    offset = _coerce_int(args.get("offset"), 1)
    limit = _coerce_int(args.get("limit"), DEFAULT_LIMIT)

    params = {
        "path": path,
        "id": attachment_id,
        "file": file_path,
        "format": fmt,
        "offset": offset,
        "limit": limit,
    }

    try:
        outcome = call("document.extract", extra=params)
        _emit(outcome["output"], outcome["isError"], outcome["artifact"],
              outcome["media"], outcome["visionRefused"])
    except BridgeError as exc:
        _emit("文档正文提取失败：%s" % exc, True, "")
    except Exception as exc:
        _emit("文档正文提取失败：%s" % exc, True, "")


if __name__ == "__main__":
    main()
