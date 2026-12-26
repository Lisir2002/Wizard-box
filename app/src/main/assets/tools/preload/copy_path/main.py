#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""copy_path：在容器内复制文件或文件夹。仅 Python3 标准库。"""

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


def _copy_tree(src, target, recursive):
    if os.path.islink(src):
        if os.path.lexists(target):
            os.remove(target)
        os.symlink(os.readlink(src), target)
        return
    if os.path.isdir(src):
        if not recursive:
            raise OSError("omitting directory '%s'" % src)
        shutil.copytree(src, target, symlinks=True, dirs_exist_ok=True)
        return
    shutil.copy2(src, target)


def main():
    args = read_args()
    source = args.get("source")
    source = source if isinstance(source, str) else ""
    destination = args.get("destination")
    destination = destination if isinstance(destination, str) else ""
    recursive = args.get("recursive", False)
    if not isinstance(recursive, bool):
        recursive = False

    src_raw = source.strip()
    dst_raw = destination.strip()
    if not src_raw or not dst_raw:
        sys.stderr.write("源路径和目标路径都不能为空\n")
        sys.exit(1)

    src = resolve_work_path(src_raw)
    if src is None:
        sys.stderr.write(
            "源路径不合法：%s，只能操作容器工作目录 /root 下的路径。\n" % src_raw)
        sys.exit(1)
    dst = resolve_work_path(dst_raw)
    if dst is None:
        sys.stderr.write(
            "目标路径不合法：%s，只能操作容器工作目录 /root 下的路径。\n" % dst_raw)
        sys.exit(1)

    if src == HOME:
        sys.stderr.write(
            "不能直接复制整个工作目录 /root，请指定具体的文件或子目录。\n")
        sys.exit(1)

    if not os.path.exists(src) and not os.path.islink(src):
        sys.stderr.write(
            "复制失败：%s\n源路径不存在：%s（规范化路径）\n" % (src_raw, src))
        sys.exit(1)

    try:
        parent = os.path.dirname(dst)
        if parent:
            os.makedirs(parent, exist_ok=True)
        if os.path.isdir(dst) and not os.path.islink(dst):
            target = os.path.join(dst, os.path.basename(src.rstrip("/") or "/"))
        else:
            target = dst
        _copy_tree(src, target, recursive)
    except OSError as exc:
        sys.stderr.write("复制失败：%s\n%s\n" % (src_raw, str(exc)[:600]))
        sys.exit(1)

    sys.stdout.write("已在容器内复制：%s → %s\n" % (src_raw, dst_raw))


if __name__ == "__main__":
    main()
