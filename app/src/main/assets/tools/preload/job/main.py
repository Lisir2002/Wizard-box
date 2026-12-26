#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""job：管理容器内长时间运行的后台命令（经宿主桥 v1）。仅标准库。"""

import json
import sys

from bridge_client import BridgeError, call

MISSING_ACTION_MESSAGE = (
    "后台任务需要提供 action（start/status/logs/stop/list）。"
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
    raw_action = args.get("action")
    if not isinstance(raw_action, str) or not raw_action.strip():
        _emit(MISSING_ACTION_MESSAGE, True, "")
        return

    action = raw_action.strip().lower()
    params = {"action": action}

    command = args.get("command")
    if isinstance(command, str):
        params["command"] = command
    else:
        params["command"] = ""

    raw_id = args.get("id")
    if isinstance(raw_id, str):
        params["id"] = raw_id.strip()
    else:
        params["id"] = ""

    raw_offset = args.get("offset")
    if raw_offset is not None:
        params["offset"] = _coerce_int(raw_offset, -1)

    raw_lines = args.get("lines")
    if raw_lines is not None:
        params["lines"] = _coerce_int(raw_lines, 120)

    try:
        outcome = call("job.run", extra=params)
        _emit(outcome["output"], outcome["isError"], outcome["artifact"],
              outcome["media"], outcome["visionRefused"])
    except BridgeError as exc:
        _emit("后台任务失败：%s" % exc, True, "")
    except Exception as exc:
        _emit("后台任务失败：%s" % exc, True, "")


if __name__ == "__main__":
    main()
