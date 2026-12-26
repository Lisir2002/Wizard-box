#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""list_tools：扫描容器内可用的可执行命令。仅依赖 Python3 标准库。"""

import json
import os
import subprocess
import sys

SCAN_DIRS = ["/bin", "/sbin", "/usr/bin", "/usr/sbin",
             "/usr/local/bin", "/usr/local/sbin"]
OUTPUT_LIMIT = 8000


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def collect_names():
    names = set()
    # busybox 自带 applet
    try:
        result = subprocess.run(
            ["busybox", "--list"], capture_output=True, text=True, timeout=10)
        if result.returncode == 0:
            for line in result.stdout.splitlines():
                line = line.strip()
                if line:
                    names.add(line)
    except (OSError, subprocess.TimeoutExpired):
        pass

    # 常见 PATH 目录下的可执行普通文件
    for directory in SCAN_DIRS:
        if not os.path.isdir(directory):
            continue
        try:
            entries = os.listdir(directory)
        except OSError:
            continue
        for entry in entries:
            path = os.path.join(directory, entry)
            try:
                if os.path.isfile(path) and os.access(path, os.X_OK) \
                        and not os.path.isdir(path):
                    names.add(entry)
            except OSError:
                continue

    return sorted(n for n in names
                  if n and " " not in n and not n.startswith('"'))


def main():
    read_args()
    names = collect_names()
    if not names:
        sys.stderr.write("获取容器工具列表失败：未扫描到可执行命令\n")
        sys.exit(1)

    header = (
        "容器内可用工具（%d 个）。提示：列表已获取，同一对话中不要再次调用 "
        "list_tools，直接从已有工具开始任务；默认未安装 python3、node、git，"
        "也没有 httpd，需要时用 apk_tool 安装；确认单个命令是否存在可在 "
        "shell 里执行 command -v 名称。\n" % len(names)
    )
    body = header + "  ".join(names)
    sys.stdout.write(body[:OUTPUT_LIMIT] + "\n")


if __name__ == "__main__":
    main()
