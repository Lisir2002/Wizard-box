#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""chmod_path：修改 /root 下文件或目录的权限。仅标准库。"""

import json
import os
import re
import subprocess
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


def display_path(path):
    if path == HOME:
        return "/root"
    if path.startswith(HOME + "/"):
        return path[len(HOME) + 1:]
    return path


def is_valid_chmod_mode(mode):
    if any(ch in mode for ch in ("\n", "\r", "\0")):
        return False
    value = mode.strip()
    if not value:
        return False
    if re.fullmatch(r"[0-7]{3,4}", value):
        return True
    return re.fullmatch(r"[ugoa]*[+=-][rwxXst]+(,[ugoa]*[+=-][rwxXt]+)*", value) is not None


def main():
    args = read_args()
    raw_path = args.get("path")
    if not isinstance(raw_path, str) or not raw_path.strip():
        sys.stderr.write("路径不能为空\n")
        sys.exit(1)
    cleaned = raw_path.strip()

    guest = resolve_work_path(cleaned)
    if guest is None:
        sys.stderr.write("路径不合法：%s，只能操作容器工作目录 /root 下的路径。\n" % cleaned)
        sys.exit(1)
    if guest == HOME:
        sys.stderr.write("不能修改 /root 本身的权限\n")
        sys.exit(1)

    raw_mode = args.get("mode")
    if not isinstance(raw_mode, str):
        raw_mode = ""
    clean_mode = raw_mode.strip()
    if not is_valid_chmod_mode(raw_mode):
        sys.stderr.write("权限模式不合法：%s，请填写 755、644 或 u+x 这类模式。\n" % raw_mode)
        sys.exit(1)

    recursive = args.get("recursive", False)
    if not isinstance(recursive, bool):
        recursive = False

    if not os.path.lexists(guest):
        sys.stderr.write("修改权限失败：%s\n路径不存在：%s\n" % (display_path(guest), guest))
        sys.exit(1)

    argv = ["/bin/chmod"]
    if recursive:
        argv.append("-R")
    argv.extend([clean_mode, guest])

    try:
        proc = subprocess.run(argv, stdin=subprocess.DEVNULL,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    except OSError as exc:
        sys.stderr.write("修改权限失败：%s\n%s\n" % (display_path(guest), str(exc).strip()[:600]))
        sys.exit(1)

    if proc.returncode != 0:
        reason = (proc.stdout.decode("utf-8", "replace").strip()
                  or proc.stderr.decode("utf-8", "replace").strip()
                  or "退出码 %d" % proc.returncode)
        sys.stderr.write("修改权限失败：%s\n%s\n" % (display_path(guest), reason[:600]))
        sys.exit(1)

    extra = "（递归）" if recursive else ""
    sys.stdout.write("已在容器内修改权限：%s → %s%s\n"
                     % (display_path(guest), clean_mode, extra))


if __name__ == "__main__":
    main()
