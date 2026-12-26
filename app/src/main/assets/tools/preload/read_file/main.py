#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""read_file：按行分页读取容器内文本文件。仅标准库。"""

import json
import os
import sys

HOME = os.environ.get("WMB_WORK_HOME") or "/root"
CHAR_LIMIT = 12000
LINE_CHAR_LIMIT = 2000
MAX_LINES = 500


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def normalize(raw, allow_absolute):
    if any(ch in raw for ch in ("\0", "\n", "\r")):
        return None
    absolute = raw.startswith("/")
    if absolute and not allow_absolute:
        return None
    combined = raw if absolute else HOME + "/" + raw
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
    return "/" + "/".join(parts)


def resolve_read_path(raw):
    trimmed = raw.strip()
    if not trimmed:
        return None
    return normalize(trimmed, allow_absolute=True)


def coerce_int(value, default, low, high):
    if isinstance(value, bool) or not isinstance(value, int):
        return default
    return min(max(value, low), high)


def main():
    args = read_args()
    raw_path = args.get("path")
    if not isinstance(raw_path, str) or not raw_path.strip():
        sys.stderr.write("路径不能为空\n")
        sys.exit(1)
    cleaned = raw_path.strip()

    guest = resolve_read_path(cleaned)
    if guest is None:
        sys.stderr.write(
            "路径不合法：%s。工作目录内的文件请传相对路径（相对容器 /root），"
            "容器系统文件请传以 / 开头的绝对路径。\n" % cleaned)
        sys.exit(1)

    offset = coerce_int(args.get("offset"), 1, 1, 1_000_000_000)
    limit = coerce_int(args.get("limit"), 200, 1, MAX_LINES)

    if os.path.islink(guest):
        sys.stderr.write("拒绝读取符号链接：%s\n" % cleaned)
        sys.exit(1)
    if os.path.isdir(guest):
        sys.stderr.write("路径是目录，不是文件：%s\n" % cleaned)
        sys.exit(1)
    if not os.path.isfile(guest):
        sys.stderr.write("读取失败：%s\n文件不存在或无法访问\n" % cleaned)
        sys.exit(1)

    try:
        with open(guest, "rb") as f:
            data = f.read()
    except OSError as exc:
        sys.stderr.write("读取失败：%s\n%s\n" % (cleaned, exc))
        sys.exit(1)

    if b"\0" in data:
        sys.stderr.write("文件是二进制内容，不能按文本读取：%s\n" % cleaned)
        sys.exit(1)

    if not data:
        sys.stdout.write("文件存在但内容为空：%s\n" % cleaned)
        return

    text = data.decode("utf-8", errors="replace")
    lines = text.split("\n")
    if text.endswith("\n"):
        lines = lines[:-1]
    total = len(lines)

    if offset > total:
        sys.stdout.write(
            "offset=%d 超出文件总行数（共 %d 行），请把 offset 调到 1-%d。\n"
            % (offset, total, total))
        return

    end_line = min(offset + limit - 1, total)
    body = []
    last_line = offset - 1
    returned = 0
    for index, line in enumerate(lines[offset - 1:end_line]):
        line_no = offset + index
        shown = line
        if len(shown) > LINE_CHAR_LIMIT:
            shown = shown[:LINE_CHAR_LIMIT] + " …（本行已截断）"
        row = "%4d| %s\n" % (line_no, shown)
        if returned > 0 and sum(len(r) for r in body) + len(row) > CHAR_LIMIT:
            break
        body.append(row)
        returned += 1
        last_line = line_no

    header = "文件：%s（共 %d 行，显示第 %d-%d 行）\n" % (
        cleaned, total, offset, last_line)
    if last_line < total:
        footer = "\n还有 %d 行未读，继续读取请传 offset=%d，limit=%d" % (
            total - last_line, last_line + 1, limit)
    else:
        footer = "\n已到文件末尾。"
    sys.stdout.write(header + "".join(body) + footer + "\n")


if __name__ == "__main__":
    main()
