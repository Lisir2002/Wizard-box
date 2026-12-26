#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""memory_save 预置工具：把一条记忆保存到容器 PostgreSQL 向量记忆库。"""

import json
import sys

import memory_core as core


def _dispatch(args):
    content = core._opt_string(args, "content").strip()
    raw_kind = core._opt_string(args, "kind").strip()
    kind = "" if not raw_kind else core.MemoryRanking.normalize_kind(raw_kind, content)
    raw_scope = core._opt_string(args, "scope").strip()
    parsed_scope = core.MemoryScope.parse_or_null(raw_scope)
    error = None
    if not content:
        error = "memory_save 需要提供非空的 content（要记住的内容）。"
    elif raw_kind and not core.MemoryRanking.is_allowed_kind(raw_kind):
        error = "memory_save 的 kind 只能是 preference、fact、task、conclusion、general；当前值「%s」不合法。" % raw_kind
    elif raw_scope and parsed_scope is None:
        error = "memory_save 的 scope 只能是 global、workspace、conversation；当前值「%s」不合法。" % raw_scope
    if error is not None:
        return error, True
    return core.memory_tool(
        "store",
        content=content,
        query="",
        record_id=-1,
        limit=5,
        kind=kind,
        min_score=0.0,
        scope=parsed_scope or "",
    )


def execute(args):
    """返回 (output, is_error)，便于单元测试直接调用。"""
    try:
        if not isinstance(args, dict):
            return "参数必须是 JSON 对象。", True
        return _dispatch(args)
    except Exception as error:  # noqa: BLE001 - 与宿主 ToolOutcome 兜底一致
        return "记忆库操作失败：" + (str(error) or "未知原因"), True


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