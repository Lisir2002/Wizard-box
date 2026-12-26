#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""memory_schema 预置工具：只读查看记忆库两张表的结构、索引、向量列与扩展。"""

import json
import sys

import memory_core as core


def _dispatch(args):
    return core.memory_schema_report()


def execute(args):
    """返回 (output, is_error)，便于单元测试直接调用。"""
    try:
        if not isinstance(args, dict):
            return "参数必须是 JSON 对象。", True
        return _dispatch(args)
    except Exception as error:  # noqa: BLE001 - 与宿主 ToolOutcome 兜底一致
        return "读取记忆表结构失败：" + (str(error) or "未知原因"), True


def main():
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except ValueError as error:
        sys.stderr.write("参数不是合法 JSON：%s\n" % error)
        return 1
    output, is_error = execute(args)
    if is_error:
        sys.stderr.write(output + "\n")
        return 1
    sys.stdout.write(output + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())