#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""attachment_import：把收件箱附件复制导入到工作区（经宿主桥 v1）。仅标准库。"""

import json
import sys

from bridge_client import BridgeError, call

MISSING_ID_MESSAGE = (
    "attachment_import 需要提供附件编号，参数名必须是 id"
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
    raw_target = args.get("target")
    target = raw_target.strip() if isinstance(raw_target, str) else ""

    try:
        outcome = call("attachment.import", extra={"id": attachment_id, "target": target})
        _emit(outcome["output"], outcome["isError"], outcome["artifact"],
              outcome["media"], outcome["visionRefused"])
    except BridgeError as exc:
        _emit("附件导入失败：%s" % exc, True, "")
    except Exception as exc:
        _emit("附件导入失败：%s" % exc, True, "")


if __name__ == "__main__":
    main()
