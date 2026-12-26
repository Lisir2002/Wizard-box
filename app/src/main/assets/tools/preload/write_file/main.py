#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""write_file：把文本写入工作目录（/root）下的文件。仅标准库。"""

import json
import os
import sys

HOME = os.environ.get("WMB_WORK_HOME") or "/root"
WRITE_MAX_BYTES = 2 * 1024 * 1024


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
    content = args.get("content")
    append = args.get("append", False)

    if not isinstance(raw_path, str) or not raw_path.strip():
        sys.stderr.write("路径不能为空\n")
        sys.exit(1)
    cleaned = raw_path.strip()
    if not isinstance(content, str):
        sys.stderr.write("content 必须是字符串\n")
        sys.exit(1)
    if not isinstance(append, bool):
        append = False

    guest = resolve_work_path(cleaned)
    if guest is None:
        sys.stderr.write("路径不合法：%s，写入只能操作容器工作目录 /root 下的路径。\n" % cleaned)
        sys.exit(1)

    payload = content.encode("utf-8")
    if len(payload) > WRITE_MAX_BYTES:
        sys.stderr.write(
            "写入内容过大（%d 字节），单次最多 %d 字节；请分批写入或用 shell 处理。\n"
            % (len(payload), WRITE_MAX_BYTES))
        sys.exit(1)

    try:
        parent = os.path.dirname(guest)
        if parent:
            os.makedirs(parent, exist_ok=True)
        mode = "ab" if append else "wb"
        with open(guest, mode) as f:
            f.write(payload)
    except OSError as exc:
        sys.stderr.write("写入失败：%s\n%s\n" % (cleaned, exc))
        sys.exit(1)

    mode_text = "追加" if append else "写入"
    sys.stdout.write("已在容器内%s %s（容器内路径 %s，%d 字符）\n" % (
        mode_text, cleaned, guest, len(content)))


if __name__ == "__main__":
    main()
