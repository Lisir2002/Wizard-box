#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""list_dir：列出目录内容（单层 ls -la 风格或递归树形）。仅标准库。"""

import json
import os
import subprocess
import sys

HOME = os.environ.get("WMB_WORK_HOME") or "/root"
LISTING_CHAR_LIMIT = 12000
SKIP_DIRS = {".git", "node_modules"}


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


def display_path(path):
    if path == HOME:
        return "/root"
    if path.startswith(HOME + "/"):
        return path[len(HOME) + 1:]
    return path


def coerce_int(value, default, low, high):
    if isinstance(value, bool) or not isinstance(value, int):
        return default
    return min(max(value, low), high)


def format_bytes(size):
    if size >= 1024 * 1024:
        return "%.1f MB" % (size / (1024.0 * 1024.0))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % size


def list_non_recursive(guest, cleaned):
    try:
        result = subprocess.run(
            ["ls", "-la", "--", guest],
            capture_output=True, text=True, timeout=20)
    except OSError as exc:
        sys.stderr.write("列出目录失败：%s\n%s\n" % (cleaned, exc))
        sys.exit(1)
    if result.returncode != 0:
        reason = result.stderr.strip() or ("退出码 %d" % result.returncode)
        sys.stderr.write("列出目录失败：%s\n%s\n" % (cleaned, reason[:600]))
        sys.exit(1)
    output = result.stdout.strip()
    if not output:
        sys.stdout.write("目录为空：%s\n" % cleaned)
    else:
        sys.stdout.write(output[:LISTING_CHAR_LIMIT] + "\n")


def list_recursive(guest, depth, max_items):
    entries = []
    for dirpath, dirnames, filenames in os.walk(guest):
        rel_dir = os.path.relpath(dirpath, guest)
        level = 0 if rel_dir == "." else rel_dir.count(os.sep) + 1
        dirnames[:] = [d for d in dirnames
                        if not d.startswith(".") and d not in SKIP_DIRS]
        if level >= depth:
            dirnames[:] = []
        for name in sorted(dirnames + filenames):
            path = os.path.join(dirpath, name)
            rel = name if rel_dir == "." else rel_dir + "/" + name
            entry_level = rel.count("/")
            try:
                is_link = os.path.islink(path)
                is_dir = os.path.isdir(path) and not is_link
                size = os.lstat(path).st_size
            except OSError:
                continue
            entries.append((rel, entry_level, is_dir, is_link, size))

    entries.sort(key=lambda item: item[0])
    shown = entries[:max_items]
    builder = []
    header = "目录：%s（递归深度 %d，共 %d 项" % (
        display_path(guest), depth, len(entries))
    if len(entries) > len(shown):
        header += "，显示前 %d 项" % len(shown)
    header += "）\n"
    builder.append(header)

    truncated = False
    for rel, level, is_dir, is_link, size in shown:
        indent = "  " * level
        name = rel.split("/")[-1]
        if is_dir:
            suffix = "/"
        elif is_link:
            suffix = "  [链接]"
        else:
            suffix = "  (%s)" % format_bytes(size)
        line = indent + name + suffix + "\n"
        if sum(len(x) for x in builder) + len(line) > LISTING_CHAR_LIMIT:
            builder.append("…（输出已截断）\n")
            truncated = True
            break
        builder.append(line)

    if not truncated and len(entries) > len(shown):
        builder.append("…（还有 %d 项未显示，可缩小 path 或调大 limit）"
                       % (len(entries) - len(shown)))
    sys.stdout.write("".join(builder).rstrip() + "\n")


def main():
    args = read_args()
    raw_path = args.get("path")
    cleaned = raw_path.strip() if isinstance(raw_path, str) else ""
    if not cleaned:
        cleaned = "."
    guest = resolve_work_path(cleaned)
    if guest is None:
        sys.stderr.write("路径不合法：%s，目录操作只能位于容器工作目录 /root 内。\n" % cleaned)
        sys.exit(1)
    if not os.path.isdir(guest):
        sys.stderr.write("目录不存在或不是目录：%s\n" % cleaned)
        sys.exit(1)

    recursive = args.get("recursive", False)
    if not isinstance(recursive, bool):
        recursive = False
    max_depth = coerce_int(args.get("max_depth"), 2, 1, 20)
    limit = coerce_int(args.get("limit"), 200, 1, 1000)

    if recursive:
        list_recursive(guest, max_depth, limit)
    else:
        list_non_recursive(guest, cleaned)


if __name__ == "__main__":
    main()
