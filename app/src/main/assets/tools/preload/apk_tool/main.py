#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""apk_tool：在容器 Alpine Linux 环境里查询/安装 apk 软件包。仅 Python3 标准库。

语义逐字移植宿主 Kotlin AgentToolHost.apkTool 与 ApkProgressParser：
- search / info / list / install / update 五种 action 与对应 argv、超时；
- 输出捕获上限 64KB，超出后置 capture_truncated 并继续读取；
- install/update 经 WMB_PROGRESS_FD 上报结构化进度，search/info/list 不发进度；
- 进度行只写进度通道 fd，绝不进入最终 stdout。
"""

import json
import os
import re
import selectors
import subprocess
import sys
import time

CAPTURE_LIMIT = 64 * 1024
OUTPUT_LIMIT = 8000
VALID_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._+-]*$")
ANSI_PATTERN = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]")
PERCENT_PATTERN = re.compile(r"(\d{1,3})\s*%")
BUFFER_LIMIT = 4096

ACTION_TIMEOUTS = {
    "search": 60,
    "info": 60,
    "list": 60,
    "install": 240,
    "update": 120,
}


# ---------------------------------------------------------------------------
# 进度通道
# ---------------------------------------------------------------------------

class ProgressSink:
    """向 WMB_PROGRESS_FD 写一行 JSON 进度；fd 缺失/不可写时静默丢弃。"""

    def __init__(self, fd):
        self._fd = fd

    def send(self, percent, text):
        if self._fd is None:
            return
        event = {"percent": percent, "text": text}
        try:
            os.write(
                self._fd,
                (json.dumps(event, ensure_ascii=False) + "\n").encode("utf-8"),
            )
        except OSError:
            pass


def open_progress_sink():
    raw = os.environ.get("WMB_PROGRESS_FD")
    if raw is None:
        return ProgressSink(None)
    try:
        fd = int(raw)
    except ValueError:
        return ProgressSink(None)
    return ProgressSink(fd)


# ---------------------------------------------------------------------------
# apk 进度解析器（移植 ApkProgressParser.kt）
# ---------------------------------------------------------------------------

class ApkProgressParser:
    """解析 apk 安装输出里的下载/安装百分比与阶段文案。"""

    def __init__(self):
        self._buffer = ""
        self._last_percent = -1
        self._last_stage = ""

    def feed(self, chunk):
        if not chunk:
            return None
        self._buffer += chunk
        if len(self._buffer) > BUFFER_LIMIT:
            self._buffer = self._buffer[len(self._buffer) - BUFFER_LIMIT:]
        plain = self._strip_control(self._buffer)
        percent = self._percent(plain)
        stage = self._detect_stage(plain)
        if percent is not None and percent != self._last_percent:
            self._last_percent = percent
            self._last_stage = stage
            return {"percent": percent, "text": stage}
        if percent is None and stage and stage != self._last_stage:
            self._last_stage = stage
            return {"percent": None, "text": stage}
        return None

    def finish(self, success):
        if success:
            self._last_percent = 100
            return {"percent": 100, "text": "软件包安装完成"}
        return {
            "percent": self._last_percent if self._last_percent >= 0 else None,
            "text": "软件包安装失败",
        }

    @staticmethod
    def _strip_control(raw):
        return ANSI_PATTERN.sub("", raw).replace("\r", "\n")

    @staticmethod
    def _percent(plain):
        matches = PERCENT_PATTERN.findall(plain)
        if not matches:
            return None
        value = int(matches[-1])
        return min(100, max(0, value))

    @staticmethod
    def _detect_stage(text):
        lower = text.lower()
        if "installing" in lower or ("安装" in text and "download" not in lower):
            return "正在安装软件包"
        if ("downloading" in lower or "fetching" in lower
                or ("fetch" in lower and "ok:" not in lower)):
            return "正在下载软件包"
        if "ok:" in lower:
            return "正在完成安装"
        return "正在下载并安装软件包"


# ---------------------------------------------------------------------------
# 参数与命令装配
# ---------------------------------------------------------------------------

def parse_tokens(packages):
    raw = (packages or "").strip()
    if not raw:
        return []
    return [tok for tok in re.split(r"\s+", raw) if tok]


def build_spec(action_raw, packages):
    """返回 (argv, timeout, error)；error 非空时 argv/timeout 为 None。"""
    verb = (action_raw or "").strip().lower()
    tokens = parse_tokens(packages)

    if verb == "search":
        if not tokens:
            return None, None, "请在 packages 里填写要搜索的关键词，例如 curl 或 postgresql"
        bad = next((t for t in tokens if not VALID_NAME.match(t)), None)
        if bad is not None:
            return None, None, "搜索关键词不合法：" + bad
        return ["apk", "search", "-q", *tokens], ACTION_TIMEOUTS["search"], None

    if verb == "info":
        if not tokens:
            return None, None, "请在 packages 里填写要查看的包名"
        bad = next((t for t in tokens if not VALID_NAME.match(t)), None)
        if bad is not None:
            return None, None, "包名不合法：" + bad
        return ["apk", "info", "-a", *tokens], ACTION_TIMEOUTS["info"], None

    if verb == "list":
        if not tokens:
            return ["apk", "info", "-v"], ACTION_TIMEOUTS["list"], None
        bad = next((t for t in tokens if not VALID_NAME.match(t)), None)
        if bad is not None:
            return None, None, "包名不合法：" + bad
        return ["apk", "info", "-e", *tokens], ACTION_TIMEOUTS["list"], None

    if verb == "install":
        if not tokens:
            return None, None, "请在 packages 里填写要安装的包名，例如 curl 或 git"
        bad = next((t for t in tokens if not VALID_NAME.match(t)), None)
        if bad is not None:
            return None, None, "包名不合法：" + bad
        return ["apk", "--progress", "add", "--no-cache", *tokens], ACTION_TIMEOUTS["install"], None

    if verb == "update":
        return ["apk", "--progress", "update"], ACTION_TIMEOUTS["update"], None

    return None, None, (
        "不支持的 action：" + (action_raw or "")
        + "，可用 search / info / list / install / update"
    )


# ---------------------------------------------------------------------------
# 执行与输出裁剪
# ---------------------------------------------------------------------------

def execute(argv, timeout, parser, sink):
    """运行 apk 命令；返回 (exit_code, captured, truncated)。超时 exit_code=-1。"""
    try:
        proc = subprocess.Popen(
            argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        )
    except OSError as exc:
        return 1, "无法启动命令：%s" % exc, False

    captured = ""
    truncated = False
    exit_code = None
    sel = selectors.DefaultSelector()
    sel.register(proc.stdout.fileno(), selectors.EVENT_READ)
    deadline = time.monotonic() + timeout

    try:
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                proc.kill()
                proc.wait()
                exit_code = -1
                break
            events = sel.select(timeout=remaining)
            if not events:
                proc.kill()
                proc.wait()
                exit_code = -1
                break
            chunk = os.read(proc.stdout.fileno(), 4096)
            if not chunk:
                break
            text = chunk.decode("utf-8", errors="replace")
            if parser is not None:
                update = parser.feed(text)
                if update is not None:
                    sink.send(update["percent"], update["text"])
            if len(captured) >= CAPTURE_LIMIT:
                truncated = True
            else:
                captured += text
                if len(captured) > CAPTURE_LIMIT:
                    captured = captured[:CAPTURE_LIMIT]
                    truncated = True
        if exit_code is None:
            proc.wait()
            exit_code = proc.returncode
    finally:
        sel.close()

    return exit_code, captured, truncated


def clip_tool_body(body, capture_truncated, limit=OUTPUT_LIMIT):
    safe_limit = max(limit, 256)
    if not capture_truncated and len(body) <= safe_limit:
        return body
    cut = body[:safe_limit].rstrip()
    if capture_truncated:
        reason = "输出超过容器捕获上限（64KB），仅返回前 %d 字符" % safe_limit
    else:
        reason = "原始约 %d 字符，仅返回前 %d 字符" % (len(body), safe_limit)
    return cut + "\n\n…（输出已截断：" + reason + "；请查看任务日志或缩小命令输出范围）"


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def run(action, packages, sink=None):
    """执行入口；返回 (exit_code, stdout_text, events)，便于自测复用。"""
    argv, timeout, error = build_spec(action, packages)
    if error is not None:
        return 1, error, []

    verb = (action or "").strip().lower()
    progress_tool = verb in ("install", "update")
    sink = sink if sink is not None else open_progress_sink()
    events = []
    recorder = _RecordingSink(sink, events) if progress_tool else None

    parser = ApkProgressParser() if progress_tool else None
    if progress_tool:
        initial = "正在解析软件包索引…" if verb == "install" else "正在更新软件包索引…"
        recorder.send(None, initial)
    exit_code, captured, truncated = execute(argv, timeout, parser, recorder)
    if progress_tool:
        finish_event = parser.finish(exit_code == 0)
        recorder.send(finish_event["percent"], finish_event["text"])

    body = captured.strip() or "（没有输出）"
    clipped = clip_tool_body(body, truncated)
    prefix = ("安装完成，可以重新执行刚才缺少命令的操作。\n"
              if verb == "install" and exit_code == 0 else "")
    stdout_text = prefix + "退出码 %d\n" % exit_code + clipped
    return exit_code, stdout_text, events


class _RecordingSink:
    """包装进度 sink：转发到宿主通道，同时记录到本地事件列表。"""

    def __init__(self, sink, events):
        self._sink = sink
        self._events = events

    def send(self, percent, text):
        self._events.append({"percent": percent, "text": text})
        self._sink.send(percent, text)


def main():
    args = read_args()
    action = args.get("action")
    action = action if isinstance(action, str) else ""
    packages = args.get("packages")
    packages = packages if isinstance(packages, str) else ""

    exit_code, stdout_text, _events = run(action, packages)
    sys.stdout.write(stdout_text + "\n")
    sys.exit(0 if exit_code == 0 else 1)


if __name__ == "__main__":
    main()
