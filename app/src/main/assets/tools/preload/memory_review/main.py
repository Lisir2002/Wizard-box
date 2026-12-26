#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""memory_review 预置工具：管理待审批全局记忆提升并删除不再需要的记忆。"""

import json
import sys

import memory_core as core


def _dispatch(args):
    action = core._opt_string(args, "action").strip().lower()
    raw_id = core._opt_string(args, "id").strip()
    parsed_id = core._parse_long_or_none(raw_id)
    record_id = parsed_id if parsed_id is not None else -1
    needs_id = action in ("approve", "keep_local", "reject", "delete")
    if needs_id and record_id <= 0:
        return "memory_review(action=%s) 需要提供有效的编号 id（正整数）。" % action, True
    return core.memory_tool(
        action,
        content="",
        query="",
        record_id=record_id,
        limit=core._opt_int(args, "limit", 5),
        kind="",
        min_score=0.0,
        scope="",
    )


def execute(args):
    """返回 (output, is_error)，便于单元测试直接调用。"""
    try:
        if not isinstance(args, dict):
            return "参数必须是 JSON 对象。", True
        return _dispatch(args)
    except Exception as error:  # noqa: BLE001 - 与宿主 ToolOutcome 兜底一致
        return "记忆整理失败：" + (str(error) or "未知原因"), True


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