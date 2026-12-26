#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""stat_path：查看容器内路径的类型、大小、权限、修改时间与软链接目标。仅标准库。"""

import json
import os
import stat
import sys
import time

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


def resolve_read_path(raw):
    trimmed = raw.strip()
    if not trimmed:
        return None
    if any(ch in trimmed for ch in ("\0", "\n", "\r")):
        return None
    absolute = trimmed.startswith("/")
    combined = trimmed if absolute else HOME + "/" + trimmed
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
    if not absolute and normalized != HOME and not normalized.startswith(HOME + "/"):
        return None
    return normalized


def format_bytes(size):
    if size >= 1024 * 1024:
        return "%.1f MB" % (size / (1024.0 * 1024.0))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % size


def format_time(epoch):
    if epoch <= 0:
        return "未知"
    try:
        return time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(epoch)) + "（%d）" % epoch
    except (OSError, ValueError):
        return str(epoch)


def original_type(st_mode):
    if stat.S_ISDIR(st_mode):
        return "directory"
    if stat.S_ISLNK(st_mode):
        return "symbolic link"
    if stat.S_ISREG(st_mode):
        return "regular file"
    if stat.S_ISFIFO(st_mode):
        return "fifo"
    if stat.S_ISSOCK(st_mode):
        return "socket"
    if stat.S_ISCHR(st_mode):
        return "character special file"
    if stat.S_ISBLK(st_mode):
        return "block special file"
    return "original"


def translate_type(type_text):
    lower = type_text.lower()
    if "directory" in lower:
        return "目录"
    if "symbolic" in lower or "link" in lower:
        return "符号链接"
    if "regular" in lower or lower == "file":
        return "普通文件"
    if "character" in lower:
        return "字符设备"
    if "block" in lower:
        return "块设备"
    if "fifo" in lower or "pipe" in lower:
        return "管道"
    if "socket" in lower:
        return "套接字"
    return type_text


def main():
    args = read_args()
    raw_path = args.get("path")
    if not isinstance(raw_path, str) or not raw_path.strip():
        sys.stderr.write("路径不能为空\n")
        sys.exit(1)
    cleaned = raw_path.strip()

    guest = resolve_read_path(cleaned)
    if guest is None:
        sys.stderr.write("路径不合法：%s，请传容器 /root 内路径或以 / 开头的系统路径。\n" % cleaned)
        sys.exit(1)

    if not os.path.lexists(guest):
        sys.stderr.write("查看路径信息失败：%s\n路径不存在：%s\n" % (cleaned, guest))
        sys.exit(1)

    try:
        st = os.lstat(guest)
    except OSError as exc:
        reason = str(exc).strip() or "退出码 1"
        sys.stderr.write("查看路径信息失败：%s\n%s\n" % (cleaned, reason[:600]))
        sys.exit(1)

    type_text = original_type(st.st_mode)
    type_label = translate_type(type_text)
    size = st.st_size
    mtime = int(st.st_mtime)
    mode = format(st.st_mode & 0o7777, "o")

    lines = [
        "路径：" + cleaned,
        "类型：" + type_label,
        "大小：%d 字节（%s）" % (size, format_bytes(size)),
        "权限：" + mode,
        "修改时间：" + format_time(mtime),
    ]
    if stat.S_ISLNK(st.st_mode):
        try:
            target = os.readlink(guest)
        except OSError:
            target = ""
        lines.append("软链接：'%s' -> '%s'" % (guest, target))

    sys.stdout.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
