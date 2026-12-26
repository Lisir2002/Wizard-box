#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""shell：在容器内执行一条 shell 命令，返回退出码与合并输出。仅标准库。"""

import datetime
import json
import os
import subprocess
import sys

OUTPUT_LIMIT = 8000
INNER_TIMEOUT = 120
SPILL_DIR = "/root/.cache/wizard-tools"


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def save_spill(body):
    """输出过长时把完整内容落盘；可写则返回路径，否则返回 None。"""
    try:
        os.makedirs(SPILL_DIR, exist_ok=True)
        stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S-%f")
        path = os.path.join(SPILL_DIR, "shell-%s.log" % stamp)
        with open(path, "w", encoding="utf-8") as f:
            f.write(body)
        return path
    except OSError:
        return None


def clip(body, spill_path):
    cut = body[:OUTPUT_LIMIT].rstrip()
    reason = "原始约 %d 字符，仅返回前 %d 字符" % (len(body), OUTPUT_LIMIT)
    if spill_path:
        hint = ("捕获到的内容已自动保存到临时目录 %s；请用 read_file、"
                "search_files 或 extract_data 分页/按字段查看，不要再次直接"
                "打印整段 HTML、JSON 或日志" % spill_path)
    else:
        hint = ("请把完整输出重定向到临时目录 logs/ 下的文件，再用 "
                "extract_data、search_files、grep 或 read_file 分页读取")
    return cut + "\n\n…（输出已截断：%s；%s）" % (reason, hint)


def main():
    args = read_args()
    command = args.get("command")
    if not isinstance(command, str) or not command.strip():
        sys.stderr.write("shell: command 不能为空\n")
        sys.exit(1)

    try:
        proc = subprocess.Popen(
            ["/bin/sh", "-c", command],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    except OSError as exc:
        sys.stderr.write("shell: 无法启动命令：%s\n" % exc)
        sys.exit(1)

    try:
        out, _ = proc.communicate(timeout=INNER_TIMEOUT)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()
        sys.stdout.write("命令超时或被中断（退出码 -1）；耗时或常驻任务请改用 "
                         "job 工具后台运行。\n")
        sys.exit(1)

    body = out.decode("utf-8", errors="replace").strip() or "（没有输出）"
    return_code = proc.returncode
    prefix = "退出码 %d\n" % return_code

    if len(body) > OUTPUT_LIMIT:
        spill_path = save_spill(body)
        body = clip(body, spill_path)

    sys.stdout.write(prefix + body + "\n")
    sys.exit(0 if return_code == 0 else 1)


if __name__ == "__main__":
    main()
