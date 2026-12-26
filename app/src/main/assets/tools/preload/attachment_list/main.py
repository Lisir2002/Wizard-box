#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""attachment_list：列出会话收件箱内的附件（经宿主桥 v1）。仅标准库。"""

import json
import sys

from bridge_client import BridgeError, call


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
        "media": list(media or []),
        "artifact": artifact,
        "visionRefused": bool(vision_refused),
    }
    sys.stdout.write(json.dumps(envelope, ensure_ascii=False) + "\n")


def main():
    _read_args()  # 消费 stdin；本工具无入参
    try:
        outcome = call("attachment.list", extra={})
        _emit(
            outcome["output"], outcome["isError"], outcome["artifact"],
            outcome.get("media", []), outcome.get("visionRefused", False),
        )
    except BridgeError as exc:
        _emit("附件清单查看失败：%s" % exc, True, "")
    except Exception as exc:
        _emit("附件清单查看失败：%s" % exc, True, "")


if __name__ == "__main__":
    main()
