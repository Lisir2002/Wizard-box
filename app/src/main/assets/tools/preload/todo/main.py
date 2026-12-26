#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""todo 预置工具：读取或整表写入容器 /root/.wizard/todo.json。

完整移植 TodoList 的校验、编码、解码与渲染语义：
items 最多 20 项、content 单行且最多 200 字、status 仅 pending/in_progress/completed/cancelled、
同一时间最多一项 in_progress，explanation 截断到 400 字并记录 updatedAt。
"""

import json
import os
import sys
import time
import uuid

STATUSES = ("pending", "in_progress", "completed", "cancelled")
MAX_ITEMS = 20
MAX_CONTENT_CHARS = 200
MAX_EXPLANATION_CHARS = 400
EMPTY_MARKER = "__WIZARD_TODO_EMPTY__"


class UserError(Exception):
    pass


def _home():
    value = os.environ.get("WMB_WORK_HOME") or "/root"
    return value.rstrip("/") or "/"


def todo_path():
    return os.path.join(_home(), ".wizard", "todo.json")


def _opt_string(value):
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return str(value)
    try:
        return json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    except (TypeError, ValueError):
        return str(value)


def _opt_long(value, default=0):
    if isinstance(value, bool):
        return default
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value)
    if isinstance(value, str):
        try:
            return int(value.strip())
        except ValueError:
            return default
    return default


def parse_items(raw):
    """返回 items（[{'content':..., 'status':...}]）；校验失败抛 UserError。"""
    if not isinstance(raw, list):
        raise UserError("items 必须是数组")
    if len(raw) > MAX_ITEMS:
        raise UserError("任务清单最多 %d 项，请合并或精简" % MAX_ITEMS)
    items = []
    for index, obj in enumerate(raw):
        number = index + 1
        if not isinstance(obj, dict):
            raise UserError("第 %d 项必须是包含 content 和 status 的对象" % number)
        content = _opt_string(obj.get("content")).strip().replace("\n", " ").replace("\r", " ")
        if not content:
            raise UserError("第 %d 项缺少 content" % number)
        if len(content) > MAX_CONTENT_CHARS:
            raise UserError("第 %d 项内容过长（%d 字），最多 %d 字" % (number, len(content), MAX_CONTENT_CHARS))
        status = _opt_string(obj.get("status")).strip().lower()
        if status not in STATUSES:
            raise UserError(
                "第 %d 项状态不合法：%s，只能是 %s" % (number, status, "、".join(STATUSES))
            )
        items.append({"content": content, "status": status})
    active = sum(1 for item in items if item["status"] == "in_progress")
    if active > 1:
        raise UserError("同一时间最多只能有一个 in_progress 任务，请先把其他任务改回 pending")
    return items


def encode(items, explanation, updated_at):
    payload = {
        "version": 1,
        "updatedAt": int(updated_at),
        "explanation": _opt_string(explanation)[:MAX_EXPLANATION_CHARS],
        "items": [{"content": item["content"], "status": item["status"]} for item in items],
    }
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def decode(raw):
    """返回 state（含 items/explanation/updatedAt）；内容损坏或校验失败抛 UserError。"""
    text = raw.strip()
    if not text:
        return {"items": [], "explanation": "", "updatedAt": 0}
    try:
        root = json.loads(text)
    except (TypeError, ValueError):
        raise UserError("任务清单文件内容损坏，请用 action=write 重新写入清单")
    if not isinstance(root, dict):
        raise UserError("任务清单文件内容损坏，请用 action=write 重新写入清单")
    raw_items = root.get("items")
    if not isinstance(raw_items, list):
        raw_items = []
    items = parse_items(raw_items)
    explanation = _opt_string(root.get("explanation")).strip()
    updated_at = _opt_long(root.get("updatedAt"), 0)
    return {"items": items, "explanation": explanation, "updatedAt": updated_at}


def progress(items):
    effective = [item for item in items if item["status"] != "cancelled"]
    return {
        "completed": sum(1 for item in effective if item["status"] == "completed"),
        "total": len(effective),
        "active": sum(1 for item in effective if item["status"] == "in_progress"),
        "cancelled": len(items) - len(effective),
    }


def render(items, explanation=""):
    if not items:
        return "当前任务清单为空。"
    state_progress = progress(items)
    builder = []
    builder.append("任务清单（%d/%d 已完成）\n" % (state_progress["completed"], state_progress["total"]))
    for index, item in enumerate(items):
        builder.append("%d. [%s] %s\n" % (index + 1, item["status"], item["content"]))
    text = "".join(builder)
    if _opt_string(explanation).strip():
        text += "说明：" + _opt_string(explanation)[:MAX_EXPLANATION_CHARS]
    return text.rstrip()


def _atomic_write(path, content):
    parent = os.path.dirname(path)
    os.makedirs(parent, mode=0o700, exist_ok=True)
    try:
        os.chmod(parent, 0o700)
    except OSError:
        pass
    temp_path = os.path.join(parent, "." + os.path.basename(path) + "." + uuid.uuid4().hex[:8] + ".tmp")
    fd = None
    try:
        fd = os.open(temp_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as stream:
            fd = None
            stream.write(content.encode("utf-8"))
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temp_path, 0o600)
        os.replace(temp_path, path)
    finally:
        if fd is not None:
            try:
                os.close(fd)
            except OSError:
                pass
        if os.path.exists(temp_path):
            try:
                os.remove(temp_path)
            except OSError:
                pass


def dispatch(args):
    action = _opt_string(args.get("action")).strip().lower()
    path = todo_path()
    if action == "read":
        if not os.path.isfile(path):
            return "当前没有任务清单。可以用 action=write 写入清单。"
        try:
            with open(path, "rb") as stream:
                text = stream.read().decode("utf-8", errors="replace").strip()
        except OSError as error:
            raise UserError("读取任务清单失败：" + (str(error) or "未知原因")[:600])
        if not text or text == EMPTY_MARKER:
            return "当前没有任务清单。可以用 action=write 写入清单。"
        state = decode(text)
        return render(state["items"], state["explanation"])
    if action == "write":
        items = parse_items(args.get("items"))
        explanation = _opt_string(args.get("explanation")).strip()[:MAX_EXPLANATION_CHARS]
        serialized = encode(items, explanation, int(time.time() * 1000))
        try:
            _atomic_write(path, serialized)
        except OSError as error:
            raise UserError("写入任务清单失败：" + (str(error) or "未知原因")[:600])
        if not items:
            return "任务清单已清空。"
        return "任务清单已更新。\n" + render(items, explanation)
    raise UserError("action 只能是 read 或 write。")


def execute(args):
    """返回 (output, is_error)，便于单元测试直接调用。"""
    try:
        if not isinstance(args, dict):
            return "参数必须是 JSON 对象。", True
        return dispatch(args), False
    except UserError as error:
        return str(error), True
    except Exception as error:  # noqa: BLE001 - 工具边界统一转成可读错误
        return "任务清单操作失败：" + (str(error) or "未知原因"), True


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