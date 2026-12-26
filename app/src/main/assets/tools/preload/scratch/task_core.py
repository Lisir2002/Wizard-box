#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""任务临时目录与临时记忆的共享实现（ScratchWorkspace 的 Python 移植）。

scratch 与 task_memory 两个预置包各自携带一份完全相同的本模块，保证两个工具
安装、校验和单独升级时都不依赖另一个包。路径默认落在容器的 /root，测试可通过
WMB_WORK_HOME 指向隔离目录（与文件类预置工具一致）。
"""

import json
import os
import re
import shutil
import time
import uuid
from datetime import datetime

DEFAULT_TASK_ID = "default"
ROOT_RELATIVE = ".wizard/scratch"
SCRIPTS_DIR = "scripts"
SCREENSHOTS_DIR = "screenshots"
LOGS_DIR = "logs"
MEMORY_MD = "memory.md"
MEMORY_JSON = "memory.json"

MAX_RETAINED_TASKS = 5
MAX_TOTAL_BYTES = 100 * 1024 * 1024
MAX_GOAL_CHARS = 300
MAX_NOTES_CHARS = 4000
MAX_ITEM_CHARS = 240
MAX_FACTS = 20
MAX_NEXT = 10
MAX_ARTIFACTS = 20

STATUS_IN_PROGRESS = "in_progress"
STATUS_BLOCKED = "blocked"
STATUS_DONE = "done"
STATUSES = (STATUS_IN_PROGRESS, STATUS_BLOCKED, STATUS_DONE)

SAFE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")


def home_dir():
    value = os.environ.get("WMB_WORK_HOME") or "/root"
    return value.rstrip("/") or "/"


def wizard_root():
    return os.path.join(home_dir(), ".wizard")


def scratch_root():
    return os.path.join(wizard_root(), "scratch")


def container_path(task_id):
    """当前任务在容器里的展示路径；默认 WMB_WORK_HOME=/root 时为 /root/.wizard/scratch/<task>。"""
    return os.path.join(scratch_root(), safe_task_id(task_id))


def safe_task_id(raw):
    """把任意任务标识收敛成安全的单级目录名，规则与 ScratchWorkspace.safeTaskId 一致。"""
    text = as_string(raw)
    trimmed = text.strip()
    if SAFE_ID_RE.fullmatch(trimmed):
        return trimmed
    if ".." in trimmed or "/" in trimmed or "\\" in trimmed:
        return DEFAULT_TASK_ID
    cleaned = "".join(ch for ch in trimmed if ch.isalnum() or ch in "_-")[:64]
    return cleaned or DEFAULT_TASK_ID


def current_task_id():
    raw = os.environ.get("WMB_TASK_ID")
    if raw is None or not raw.strip():
        return DEFAULT_TASK_ID
    return safe_task_id(raw)


def task_dir(task_id):
    return os.path.join(scratch_root(), safe_task_id(task_id))


def now_ms():
    return int(time.time() * 1000)


def as_string(value):
    """近似 org.json 的 optString 取值：None/缺失归一为空串，其它标量转字符串。"""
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
        text = value.strip()
        try:
            return int(text)
        except ValueError:
            try:
                return int(float(text))
            except ValueError:
                return default
    return default


def _ensure_dir(path):
    os.makedirs(path, mode=0o700, exist_ok=True)
    try:
        os.chmod(path, 0o700)
    except OSError:
        pass


def ensure_task(task_id, at_ms=None):
    """确保任务目录与 scripts/screenshots/logs 子目录存在，并回收过期任务目录。"""
    stamp = now_ms() if at_ms is None else int(at_ms)
    safe_id = safe_task_id(task_id)
    _ensure_dir(wizard_root())
    _ensure_dir(scratch_root())
    target = task_dir(safe_id)
    if os.path.islink(target):
        raise OSError("临时目录是符号链接，拒绝清理")
    _ensure_dir(target)
    for sub in (SCRIPTS_DIR, SCREENSHOTS_DIR, LOGS_DIR):
        _ensure_dir(os.path.join(target, sub))
    try:
        os.utime(target, (stamp / 1000.0, stamp / 1000.0))
    except OSError:
        pass
    try:
        prune_old_tasks(safe_id)
    except OSError:
        pass
    return target


def stats(target):
    files = 0
    total = 0
    if not os.path.exists(target) and not os.path.islink(target):
        return {"files": 0, "bytes": 0}
    try:
        for dirpath, dirnames, filenames in os.walk(target, followlinks=False):
            for name in list(dirnames):
                child = os.path.join(dirpath, name)
                if os.path.islink(child):
                    dirnames.remove(name)
                    try:
                        st = os.lstat(child)
                        files += 1
                        total += st.st_size
                    except OSError:
                        pass
            for name in filenames:
                child = os.path.join(dirpath, name)
                try:
                    st = os.lstat(child)
                    files += 1
                    total += st.st_size
                except OSError:
                    pass
    except OSError:
        pass
    return {"files": files, "bytes": total}


def _delete_task_dir_safely(target):
    root = scratch_root()
    root_real = os.path.realpath(root)
    if os.path.islink(target):
        raise OSError("临时目录是符号链接，拒绝清理")
    target_real = os.path.realpath(target)
    if target_real == root_real or os.path.dirname(target_real) != root_real:
        raise OSError("临时目录不在允许的清理范围内")
    if os.path.isdir(target_real):
        shutil.rmtree(target_real)
    elif os.path.exists(target_real):
        os.remove(target_real)


def clear_task(task_id):
    root = scratch_root()
    target = task_dir(task_id)
    if not os.path.exists(root) or not os.path.exists(target):
        return {"existed": False, "removedFiles": 0, "freedBytes": 0}
    before = stats(target)
    _delete_task_dir_safely(target)
    return {"existed": True, "removedFiles": before["files"], "freedBytes": before["bytes"]}


def prune_old_tasks(keep_task_id):
    """按最近使用时间保留最近若干任务目录，并控制总占用；当前任务永不回收。"""
    root = scratch_root()
    if not os.path.isdir(root):
        return 0
    keep_name = safe_task_id(keep_task_id)
    children = []
    try:
        names = os.listdir(root)
    except OSError:
        return 0
    for name in names:
        if name == keep_name:
            continue
        child = os.path.join(root, name)
        if os.path.isdir(child) and not os.path.islink(child):
            try:
                children.append((child, os.path.getmtime(child)))
            except OSError:
                pass
    if not children:
        return 0
    children.sort(key=lambda item: item[1], reverse=True)
    removed = 0
    keep_others = max(MAX_RETAINED_TASKS - 1, 0)
    for child, _ in children[keep_others:]:
        try:
            _delete_task_dir_safely(child)
            removed += 1
        except OSError:
            pass
    remaining = [item for item in children[:keep_others] if os.path.exists(item[0])]
    remaining.sort(key=lambda item: item[1])
    total = sum(stats(child)["bytes"] for child, _ in remaining) + stats(task_dir(keep_name))["bytes"]
    if total > MAX_TOTAL_BYTES:
        for child, _ in remaining:
            if total <= MAX_TOTAL_BYTES:
                break
            size = stats(child)["bytes"]
            try:
                _delete_task_dir_safely(child)
                removed += 1
                total -= size
            except OSError:
                pass
    return removed


def format_byte_size(size):
    size = int(size)
    if size >= 1024 * 1024:
        return "%.1f MB" % (size / (1024.0 * 1024.0))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % size


def status_label(status):
    if status == STATUS_DONE:
        return "已完成"
    if status == STATUS_BLOCKED:
        return "阻塞"
    return "进行中"


def normalize_status(status):
    text = as_string(status).strip().lower()
    if text in ("done", "finished", "completed", "完成", "已完成"):
        return STATUS_DONE
    if text in ("blocked", "block", "阻塞", "卡住"):
        return STATUS_BLOCKED
    return STATUS_IN_PROGRESS


def _clean_items(values, max_items):
    result = []
    if not isinstance(values, list):
        return result
    for raw in values:
        text = as_string(raw).strip().lstrip("-•*").strip()
        if not text:
            continue
        text = text[:MAX_ITEM_CHARS]
        if text not in result:
            result.append(text)
        if len(result) >= max_items:
            break
    return result


def normalize_memory(goal, status, notes, facts, next_items, artifacts, updated_at):
    return {
        "goal": as_string(goal).strip()[:MAX_GOAL_CHARS],
        "status": normalize_status(status),
        "notes": as_string(notes).strip()[:MAX_NOTES_CHARS],
        "facts": _clean_items(facts, MAX_FACTS),
        "next": _clean_items(next_items, MAX_NEXT),
        "artifacts": _clean_items(artifacts, MAX_ARTIFACTS),
        "updatedAt": int(updated_at),
    }


def format_time(timestamp_ms):
    try:
        return datetime.fromtimestamp(int(timestamp_ms) / 1000.0).strftime("%Y-%m-%d %H:%M")
    except (OverflowError, OSError, ValueError):
        return datetime.fromtimestamp(0).strftime("%Y-%m-%d %H:%M")


def render_markdown(memory):
    parts = []
    parts.append("# 当前任务临时记忆\n\n")
    parts.append("- 目标：" + (memory["goal"] if memory["goal"].strip() else "（未填写）") + "\n")
    parts.append("- 状态：" + status_label(memory["status"]) + "\n")
    parts.append("- 更新时间：" + format_time(memory["updatedAt"]) + "\n\n")
    if memory["facts"]:
        parts.append("## 已验证结论\n\n")
        for item in memory["facts"]:
            parts.append("- " + item + "\n")
        parts.append("\n")
    if memory["notes"].strip():
        parts.append("## 工作笔记\n\n")
        parts.append(memory["notes"] + "\n\n")
    if memory["next"]:
        parts.append("## 下一步\n\n")
        for item in memory["next"]:
            parts.append("- " + item + "\n")
        parts.append("\n")
    if memory["artifacts"]:
        parts.append("## 产物\n\n")
        for item in memory["artifacts"]:
            parts.append("- " + item + "\n")
        parts.append("\n")
    return "".join(parts).rstrip() + "\n"


def encode_json(memory):
    payload = {
        "version": 1,
        "goal": memory["goal"],
        "status": memory["status"],
        "notes": memory["notes"],
        "facts": list(memory["facts"]),
        "next": list(memory["next"]),
        "artifacts": list(memory["artifacts"]),
        "updatedAt": int(memory["updatedAt"]),
    }
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def _decode_string_list(root, key):
    raw = root.get(key)
    if not isinstance(raw, list):
        return []
    values = []
    for item in raw:
        text = as_string(item).strip()
        if text:
            values.append(text)
    return values


def decode_json(raw):
    if raw is None or not str(raw).strip():
        return None
    try:
        root = json.loads(raw)
    except (TypeError, ValueError):
        return None
    if not isinstance(root, dict):
        return None
    goal = as_string(root.get("goal")).strip()
    notes = as_string(root.get("notes")).strip()
    facts = _decode_string_list(root, "facts")
    next_items = _decode_string_list(root, "next")
    artifacts = _decode_string_list(root, "artifacts")
    if not goal and not notes and not facts and not next_items and not artifacts:
        return None
    raw_status = as_string(root.get("status"))
    if raw_status == STATUS_DONE:
        status = STATUS_DONE
    elif raw_status == STATUS_BLOCKED:
        status = STATUS_BLOCKED
    else:
        status = STATUS_IN_PROGRESS
    return {
        "goal": goal[:MAX_GOAL_CHARS],
        "status": status,
        "notes": notes[:MAX_NOTES_CHARS],
        "facts": facts[:MAX_FACTS],
        "next": next_items[:MAX_NEXT],
        "artifacts": artifacts[:MAX_ARTIFACTS],
        "updatedAt": _opt_long(root.get("updatedAt"), 0),
    }


def _atomic_write_text(path, content):
    parent = os.path.dirname(path)
    if parent and not os.path.exists(parent):
        _ensure_dir(parent)
    temp_name = "." + os.path.basename(path) + "." + uuid.uuid4().hex[:8] + ".tmp"
    temp_path = os.path.join(parent, temp_name)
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


def write_memory(task_id, memory):
    stamp = memory["updatedAt"] if memory["updatedAt"] > 0 else now_ms()
    target_dir = ensure_task(task_id, stamp)
    _atomic_write_text(os.path.join(target_dir, MEMORY_MD), render_markdown(memory))
    _atomic_write_text(os.path.join(target_dir, MEMORY_JSON), encode_json(memory))
    return memory


def _read_text_limited(path, max_bytes):
    try:
        with open(path, "rb") as stream:
            data = stream.read(max_bytes)
        return data.decode("utf-8", errors="replace")
    except OSError:
        return ""


def read_memory(task_id):
    target_dir = task_dir(task_id)
    if not os.path.isdir(target_dir):
        return None
    json_path = os.path.join(target_dir, MEMORY_JSON)
    if os.path.isfile(json_path):
        decoded = decode_json(_read_text_limited(json_path, 64 * 1024))
        if decoded is not None:
            return decoded
    md_path = os.path.join(target_dir, MEMORY_MD)
    if not os.path.isfile(md_path):
        return None
    markdown = _read_text_limited(md_path, 8 * 1024).strip()
    if not markdown:
        return None
    match = re.search(r"(?m)^- 目标：(.*)$", markdown)
    goal = match.group(1).strip() if match else ""
    try:
        updated = int(os.path.getmtime(md_path) * 1000)
    except OSError:
        updated = 0
    return {
        "goal": goal[:MAX_GOAL_CHARS],
        "status": STATUS_IN_PROGRESS,
        "notes": markdown[:MAX_NOTES_CHARS],
        "facts": [],
        "next": [],
        "artifacts": [],
        "updatedAt": updated,
    }


def format_summary(memory):
    lines = []
    lines.append("目标：" + (memory["goal"] if memory["goal"].strip() else "（未填写）"))
    lines.append("状态：" + status_label(memory["status"]) + "（更新于 " + format_time(memory["updatedAt"]) + "）")
    if memory["facts"]:
        lines.append("已验证结论：")
        for item in memory["facts"][:6]:
            lines.append("- " + item[:160])
    if memory["notes"].strip():
        collapsed = re.sub(r"\s+", " ", memory["notes"])
        lines.append("工作笔记：" + collapsed[:360])
    if memory["next"]:
        lines.append("下一步：")
        for item in memory["next"][:6]:
            lines.append("- " + item[:160])
    if memory["artifacts"]:
        lines.append("产物：" + "；".join(item[:120] for item in memory["artifacts"][:8]))
    return "\n".join(lines).strip()[:1400]