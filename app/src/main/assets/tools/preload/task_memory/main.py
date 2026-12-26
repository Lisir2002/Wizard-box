#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""task_memory 预置工具：读写当前任务的临时记忆。

读写 /root/.wizard/scratch/<task>/memory.md 与 memory.json（task 来自 WMB_TASK_ID，
缺失或非法时回退 default）。完整移植 ScratchWorkspace 的 normalizeMemory/readMemory/
writeMemory/formatSummary：写入字段覆盖旧值、未传或空值/空数组保留旧值，status 仅
in_progress/blocked/done，write 至少一项非空，原子写 0600 文件与 0700 目录。
"""

import json
import os
import sys

import task_core as core


class UserError(Exception):
    pass


def _array_of(args, key):
    raw = args.get(key)
    if not isinstance(raw, list):
        return []
    values = []
    for item in raw:
        text = core.as_string(item).strip()
        if text:
            values.append(text)
    return values


def _dispatch(args):
    action = core.as_string(args.get("action")).strip().lower()
    task_id = core.current_task_id()
    path = core.container_path(task_id)
    if action == "read":
        saved = core.read_memory(task_id)
        if saved is None:
            return "临时记忆尚未记录。多步骤任务可用 task_memory(action=write, goal=...) 保存目标、已验证结论、下一步和产物。"
        return "临时记忆（memory.md / memory.json）：\n" + core.format_summary(saved) + "\n临时目录：" + path
    if action == "write":
        goal = core.as_string(args.get("goal")).strip()
        status_raw = core.as_string(args.get("status")).strip()
        notes = core.as_string(args.get("notes")).strip()
        facts = _array_of(args, "facts")
        next_items = _array_of(args, "next")
        artifacts = _array_of(args, "artifacts")
        if not goal and not notes and not facts and not next_items and not artifacts:
            raise UserError("write 至少需要提供 goal、notes、facts、next、artifacts 中的一项。")
        existing = core.read_memory(task_id)
        merged = core.normalize_memory(
            goal=goal if goal else (existing["goal"] if existing else ""),
            status=status_raw if status_raw else (existing["status"] if existing else core.STATUS_IN_PROGRESS),
            notes=notes if notes else (existing["notes"] if existing else ""),
            facts=facts if facts else (existing["facts"] if existing else []),
            next_items=next_items if next_items else (existing["next"] if existing else []),
            artifacts=artifacts if artifacts else (existing["artifacts"] if existing else []),
            updated_at=core.now_ms(),
        )
        saved = core.write_memory(task_id, merged)
        return "临时记忆已更新（memory.md / memory.json）：\n" + core.format_summary(saved) + "\n临时目录：" + path
    raise UserError("action 只能是 read 或 write。")


def execute(args):
    """返回 (output, is_error)，便于单元测试直接调用。"""
    try:
        if not isinstance(args, dict):
            return "参数必须是 JSON 对象。", True
        return _dispatch(args), False
    except UserError as error:
        return str(error), True
    except Exception as error:  # noqa: BLE001 - 与宿主 ToolOutcome 的兜底一致
        return "临时目录操作失败：" + (str(error) or "未知原因"), True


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