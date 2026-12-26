#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""memory_search 预置工具：只读检索三级作用域的记忆向量库。"""

import json
import sys

import memory_core as core


def _dispatch(args):
    action = core._opt_string(args, "action").strip().lower() or "search"
    query = core._opt_string(args, "query").strip()
    if action == "search" and not query:
        return "memory_search(action=search) 需要提供非空的 query（要检索的问题或关键词）。", True
    return core.memory_tool(
        action,
        content="",
        query=query,
        record_id=-1,
        limit=core._opt_int(args, "limit", 5),
        kind=core._opt_string(args, "kind"),
        min_score=core._opt_float(args, "min_score", 0.0),
        scope="",
    )


def execute(args):
    """返回 (output, is_error)，便于单元测试直接调用。"""
    try:
        if not isinstance(args, dict):
            return "参数必须是 JSON 对象。", True
        return _dispatch(args)
    except Exception as error:  # noqa: BLE001 - 与宿主 ToolOutcome 兜底一致
        return "记忆检索失败：" + (str(error) or "未知原因"), True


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