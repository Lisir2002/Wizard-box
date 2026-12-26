#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""scratch 预置工具：查看或清理当前任务的临时目录。

按 WMB_TASK_ID（缺失或非法时回退 default）定位 /root/.wizard/scratch/<task>；
status 确保任务目录及 scripts/screenshots/logs 存在，输占用与临时记忆摘要；
clear 仅清理当前任务目录并统计删除文件数与释放字节。读写临时记忆请用 task_memory。
"""

import json
import os
import sys

import task_core as core

OUTPUT_LIMIT = 8000


class UserError(Exception):
    pass


def _dispatch(args):
    action = core.as_string(args.get("action")).strip().lower()
    task_id = core.current_task_id()
    path = core.container_path(task_id)
    if action == "status":
        target = core.ensure_task(task_id)
        usage = core.stats(target)
        saved = core.read_memory(task_id)
        lines = [
            "临时目录：%s（不进入项目文件统计和检查点）" % path,
            "当前占用：%d 个文件，%s" % (usage["files"], core.format_byte_size(usage["bytes"])),
            "目录结构：scripts/ 测试脚本、screenshots/ 临时截图、logs/ 临时日志、memory.md、memory.json",
            "临时记忆：",
        ]
        if saved is None:
            lines.append("尚未记录。多步骤任务可用 task_memory(action=write) 保存目标、已验证结论、下一步和产物。")
        else:
            lines.append(core.format_summary(saved))
        lines.append("清理当前任务临时目录用 scratch(action=clear)，需要用户审批；清理前先把要交付的文件复制到工作区正式目录。")
        return "\n".join(lines)[:OUTPUT_LIMIT]
    if action == "clear":
        result = core.clear_task(task_id)
        if not result["existed"]:
            return "当前任务临时目录已经是空的，无需清理。"
        return (
            "已清理当前任务临时目录 " + path + "：删除 " + str(result["removedFiles"]) +
            " 个文件，释放 " + core.format_byte_size(result["freedBytes"]) +
            "。目录会在后续需要时重新创建；需要交付的产物请确认已经复制到工作区正式目录。"
        )
    raise UserError("action 只能是 status 或 clear；读写临时记忆请用 task_memory。")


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