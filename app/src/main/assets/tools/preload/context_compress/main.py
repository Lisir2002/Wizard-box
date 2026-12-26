#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""context_compress：仅在聊天会话中由 ChatViewModel 拦截执行。

容器内 main.py 不可达时只读取 stdin，输出固定占位错误信封；不读取 runtime、
不连接宿主桥。仅 Python 3 标准库。
"""

import json
import sys

OUTPUT = "context_compress 只能在聊天会话中调用。"


def main():
    sys.stdin.read()  # 消费入参；本工具不在容器内执行
    envelope = {
        "ok": False,
        "output": OUTPUT,
        "isError": True,
        "media": [],
        "artifact": "",
        "visionRefused": False,
    }
    sys.stdout.write(json.dumps(envelope, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    main()
