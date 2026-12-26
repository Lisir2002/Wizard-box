#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""delete_path：删除 /root 下的文件或目录。仅标准库。"""

import json
import os
import shutil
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
    if not isinstance(raw_path, str) or not raw_path.strip():
        sys.stderr.write("路径不能为空\n")
        sys.exit(1)
    cleaned = raw_path.strip()
    recursive = args.get("recursive", False)
    if not isinstance(recursive, bool):
        recursive = False

    guest = resolve_work_path(cleaned)
    if guest is None:
        sys.stderr.write("路径不合法：%s，只能删除容器工作目录 /root 下的路径。\n" % cleaned)
        sys.exit(1)
    if guest == HOME:
        sys.stderr.write("不能删除容器工作目录 /root 本身。\n")
        sys.exit(1)
    if not os.path.exists(guest) and not os.path.islink(guest):
        sys.stderr.write("删除失败：%s\n路径不存在\n" % cleaned)
        sys.exit(1)

    if os.path.isdir(guest) and not os.path.islink(guest):
        if not recursive:
            try:
                has_entries = any(os.scandir(guest))
            except OSError as exc:
                sys.stderr.write("删除失败：%s\n%s\n" % (cleaned, exc))
                sys.exit(1)
            if has_entries:
                sys.stderr.write(
                    "删除失败：%s\n目录非空，删除非空目录必须把 recursive 设为 true。\n"
                    % cleaned)
                sys.exit(1)
        try:
            shutil.rmtree(guest)
        except OSError as exc:
            sys.stderr.write("删除失败：%s\n%s\n" % (cleaned, exc))
            sys.exit(1)
    else:
        try:
            os.remove(guest)
        except OSError as exc:
            sys.stderr.write("删除失败：%s\n%s\n" % (cleaned, exc))
            sys.exit(1)

    sys.stdout.write("已在容器内删除：%s\n" % cleaned)


if __name__ == "__main__":
    main()
