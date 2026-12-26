#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""make_dir：在容器内创建文件夹，可一次创建多级目录。仅 Python3 标准库。"""

import json
import os
import sys

HOME = os.environ.get("WMB_WORK_HOME") or "/root"


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def resolve_work_path(raw):
    trimmed = raw.strip()
    if not trimmed or any(ch in trimmed for ch in ("\0", "\n", "\r")):
        return None
    combined = trimmed if trimmed.startswith("/") else HOME + "/" + trimmed
    parts = []
    for segment in combined.split("/"):
        if segment in ("", "."):
            continue
        if segment == "..":
            if parts:
                parts.pop()
            else:
                return None
        else:
            parts.append(segment)
    normalized = "/" + "/".join(parts)
    if normalized != HOME and not normalized.startswith(HOME + "/"):
        return None
    return normalized


def main():
    args = read_args()
    raw_path = args.get("path")
    path = raw_path if isinstance(raw_path, str) else ""
    cleaned = path.strip()

    if not cleaned:
        sys.stderr.write("路径不能为空\n")
        sys.exit(1)

    guest = resolve_work_path(cleaned)
    if guest is None:
        sys.stderr.write(
            "路径不合法：%s，只能创建容器工作目录 /root 下的文件夹。\n" % cleaned)
        sys.exit(1)

    try:
        os.makedirs(guest, exist_ok=True)
    except OSError as exc:
        sys.stderr.write("创建文件夹失败：%s\n%s\n" % (cleaned, str(exc)[:600]))
        sys.exit(1)

    sys.stdout.write("已创建文件夹：%s\n" % cleaned)


if __name__ == "__main__":
    main()
