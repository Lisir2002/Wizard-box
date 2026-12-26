#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""workspace_status：工作区整体概况（只读）。

完整移植旧宿主 workspaceStatus 的输出结构与文案：
- 文件数（排除 .wizard/.wizard-checkpoints/.cache）与 du 占用（含运行目录）；
- 顶层条目最多 20 个；
- 任务清单摘要（/root/.wizard/todo.json，损坏时输出错误文案）；
- 最近 3 个检查点；
- 当前任务临时目录占用（WMB_TASK_ID 安全化）；
- 长期记忆状态摘要（与记忆工具同一 PostgreSQL，输出对齐 formatMemoryStatusReport）；
- 整体截断到 8000 字符。仅 Python 3 标准库。
"""

import json
import os
import re
import subprocess
import sys
import time
from dataclasses import dataclass

OUTPUT_LIMIT = 8000
MAX_KEEP = 20
WS_STAT_MARKER = "__WIZARD_WS_STAT__|"
EMPTY_CHECKPOINT_MARKER = "__WIZARD_CHECKPOINT_EMPTY__"
CHECKPOINT_ID_RE = re.compile(r"^cp-[0-9]{8}-[0-9]{6}(?:-[0-9]{1,2})?$")
RUNTIME_DIRS = (".wizard-checkpoints", ".wizard", ".cache")
SAFE_TASK_ID_RE = re.compile(r"[A-Za-z0-9_-]{1,64}")

TODO_STATUSES = ("pending", "in_progress", "completed", "cancelled")
TODO_MAX_ITEMS = 20
TODO_MAX_CONTENT = 200
TODO_MAX_EXPLANATION = 400

DEFAULT_PGDATA = "/var/lib/wizard/pgdata"
DEFAULT_PGPORT = "54329"
DEFAULT_DATABASE = "wizard_memory"
DEFAULT_DB_USER = "postgres"
DEFAULT_SOCKET_DIR = "/tmp"
DEFAULT_PG_CTL = "/usr/bin/pg_ctl"
DEFAULT_PSQL = "/usr/bin/psql"
DEFAULT_PG_LOG = "/var/lib/wizard/postgres.log"
DEFAULT_SHM_LIB = "/usr/lib/libwizard_shm.so"
CLEANUP_TIMEOUT_SEC = 30.0


# ---------------------------------------------------------------------------
# 基础工具
# ---------------------------------------------------------------------------


def work_home():
    value = os.environ.get("WMB_WORK_HOME") or "/root"
    return value.rstrip("/") or "/"


def shell_quote(value):
    return "'" + str(value).replace("'", "'\\''") + "'"


def as_string(value):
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


def opt_long(value, default=0):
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


def format_byte_size(size):
    size = max(0, int(size or 0))
    if size >= 1024 * 1024:
        return "%.1f MB" % (size / (1024.0 * 1024.0))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % size


def run_shell(script, timeout_sec):
    try:
        proc = subprocess.run(
            ["/bin/sh", "-c", script],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=timeout_sec,
            check=False,
        )
    except subprocess.TimeoutExpired:
        return 124, ""
    except OSError as exc:
        return 127, str(exc)
    return proc.returncode, proc.stdout or ""


# ---------------------------------------------------------------------------
# 工作区统计与顶层条目
# ---------------------------------------------------------------------------


def stat_command():
    home = work_home()
    return (
        "cd " + shell_quote(home) + " || exit 2; "
        "files=$(find . -type f ! -path './.wizard-checkpoints/*' ! -path './.wizard/*' ! -path './.cache/*' 2>/dev/null | wc -l | tr -d ' '); "
        "size=$(du -sk . 2>/dev/null | cut -f1 | tr -d ' '); "
        "echo '__WIZARD_WS_STAT__|'$files'|'$size; "
        "ls -1A . 2>/dev/null | grep -v -E '^\\.(wizard|wizard-checkpoints|cache)$' | head -20"
    )


def read_workspace_stats():
    """返回 (files, size_kb, entries, error_output_or_None)。"""
    code, raw = run_shell(stat_command(), 30)
    output = (raw or "").strip()
    if code != 0:
        return 0, 0, [], "读取工作区状态失败：" + (output if output else ("退出码 %d" % code))[:600]
    lines = [line.rstrip("\r") for line in (raw or "").splitlines()]
    marker_index = next((i for i, line in enumerate(lines) if line.startswith(WS_STAT_MARKER)), -1)
    if marker_index < 0:
        return 0, 0, [], "读取工作区状态失败：容器没有返回统计信息。"
    parts = lines[marker_index][len(WS_STAT_MARKER):].split("|")
    try:
        files = int(parts[0].strip()) if len(parts) > 0 else 0
    except (TypeError, ValueError):
        files = 0
    try:
        size_kb = int(parts[1].strip()) if len(parts) > 1 else 0
    except (TypeError, ValueError):
        size_kb = 0
    entries = []
    for line in lines[marker_index + 1:]:
        text = line.strip()
        if text:
            entries.append(text)
    return files, size_kb, entries[:20], None


# ---------------------------------------------------------------------------
# 任务清单摘要（与 TodoList / todo 预置包同一解析与渲染规则）
# ---------------------------------------------------------------------------


class TodoError(Exception):
    pass


def todo_parse_items(raw):
    if not isinstance(raw, list):
        raise TodoError("items 必须是数组")
    if len(raw) > TODO_MAX_ITEMS:
        raise TodoError("任务清单最多 %d 项，请合并或精简" % TODO_MAX_ITEMS)
    items = []
    for index, obj in enumerate(raw):
        number = index + 1
        if not isinstance(obj, dict):
            raise TodoError("第 %d 项必须是包含 content 和 status 的对象" % number)
        content = as_string(obj.get("content")).strip().replace("\n", " ").replace("\r", " ")
        if not content:
            raise TodoError("第 %d 项缺少 content" % number)
        if len(content) > TODO_MAX_CONTENT:
            raise TodoError("第 %d 项内容过长（%d 字），最多 %d 字" % (number, len(content), TODO_MAX_CONTENT))
        status = as_string(obj.get("status")).strip().lower()
        if status not in TODO_STATUSES:
            raise TodoError("第 %d 项状态不合法：%s，只能是 %s" % (number, status, "、".join(TODO_STATUSES)))
        items.append({"content": content, "status": status})
    if sum(1 for item in items if item["status"] == "in_progress") > 1:
        raise TodoError("同一时间最多只能有一个 in_progress 任务，请先把其他任务改回 pending")
    return items


def todo_decode(raw):
    text = (raw or "").strip()
    if not text:
        return {"items": [], "explanation": "", "updatedAt": 0}
    try:
        root = json.loads(text)
    except (TypeError, ValueError):
        raise TodoError("任务清单文件内容损坏，请用 action=write 重新写入清单")
    if not isinstance(root, dict):
        raise TodoError("任务清单文件内容损坏，请用 action=write 重新写入清单")
    raw_items = root.get("items")
    if not isinstance(raw_items, list):
        raw_items = []
    items = todo_parse_items(raw_items)
    return {
        "items": items,
        "explanation": as_string(root.get("explanation")).strip()[:TODO_MAX_EXPLANATION],
        "updatedAt": opt_long(root.get("updatedAt"), 0),
    }


def todo_render(items, explanation=""):
    if not items:
        return "当前任务清单为空。"
    effective = [item for item in items if item["status"] != "cancelled"]
    completed = sum(1 for item in effective if item["status"] == "completed")
    lines = ["任务清单（%d/%d 已完成）\n" % (completed, len(effective))]
    for index, item in enumerate(items):
        lines.append("%d. [%s] %s\n" % (index + 1, item["status"], item["content"]))
    text = "".join(lines)
    if explanation.strip():
        text += "说明：" + explanation[:TODO_MAX_EXPLANATION]
    return text.rstrip()


def read_todo_summary():
    """返回 (text, is_error, no_list)；与旧 AgentToolHost.readTodoSummary 对齐。"""
    path = os.path.join(work_home(), ".wizard", "todo.json")
    if not os.path.isfile(path):
        return "当前没有任务清单。可以用 action=write 写入清单。", False, True
    try:
        with open(path, "rb") as stream:
            raw = stream.read().decode("utf-8", errors="replace").strip()
    except OSError as exc:
        return "读取任务清单失败：" + ((str(exc) or "未知原因")[:600]), True, False
    if not raw or raw == "__WIZARD_TODO_EMPTY__":
        return "当前没有任务清单。可以用 action=write 写入清单。", False, True
    try:
        state = todo_decode(raw)
    except TodoError as exc:
        return str(exc), True, False
    return todo_render(state["items"], state["explanation"]), False, False


# ---------------------------------------------------------------------------
# 检查点列表（与 checkpoint / Checkpoints 同一目录与输出约定）
# ---------------------------------------------------------------------------


def checkpoint_root():
    return os.path.join(work_home(), ".wizard-checkpoints")


def checkpoint_list_command():
    root = checkpoint_root()
    return "\n".join([
        "root=" + shell_quote(root),
        '[ -d "$root" ] || { echo \'%s\'; exit 0; }' % EMPTY_CHECKPOINT_MARKER,
        "found=0",
        'for d in "$root"/cp-*; do',
        '  [ -d "$d" ] || continue',
        '  [ -f "$d/workspace.tar.gz" ] || continue',
        "  id=${d##*/}",
        "  size=$(wc -c < \"$d/workspace.tar.gz\" 2>/dev/null | tr -d ' ')",
        "  created=$(sed -n 's/^created=//p' \"$d/info.txt\" 2>/dev/null | head -n 1)",
        "  note=$(sed -n 's/^note=//p' \"$d/info.txt\" 2>/dev/null | head -n 1)",
        "  printf '%s|%s|%s|%s\\n' \"$id\" \"$created\" \"$size\" \"$note\"",
        "  found=1",
        "done",
        '[ "$found" = "1" ] || echo \'%s\'' % EMPTY_CHECKPOINT_MARKER,
        "exit 0",
    ]) + "\n"


def parse_checkpoints(output):
    items = []
    for raw in (output or "").splitlines():
        line = raw.strip()
        if not line or line == EMPTY_CHECKPOINT_MARKER:
            continue
        parts = line.split("|", 3)
        if len(parts) < 3:
            continue
        checkpoint_id = parts[0].strip()
        if not CHECKPOINT_ID_RE.match(checkpoint_id):
            continue
        created = parts[1].strip()
        try:
            size = int(parts[2].strip())
        except (TypeError, ValueError):
            size = 0
        note = parts[3].strip() if len(parts) > 3 else ""
        items.append({"id": checkpoint_id, "created": created, "size": size, "note": note})
    items.sort(key=lambda item: item["id"], reverse=True)
    return items


def read_checkpoints():
    code, raw = run_shell(checkpoint_list_command(), 30)
    if code != 0:
        return []
    return parse_checkpoints(raw)


# ---------------------------------------------------------------------------
# 当前任务 scratch 占用（与 ScratchWorkspace.stats 对齐）
# ---------------------------------------------------------------------------


def raw_task_id():
    raw = os.environ.get("WMB_TASK_ID")
    if raw is None or not raw.strip():
        return "default"
    return raw


def safe_task_id(raw):
    text = as_string(raw).strip()
    if SAFE_TASK_ID_RE.fullmatch(text):
        return text
    if ".." in text or "/" in text or "\\" in text:
        return "default"
    cleaned = "".join(ch for ch in text if ch.isalnum() or ch in "_-")[:64]
    return cleaned or "default"


def current_workspace_id():
    raw = os.environ.get("WMB_WORKSPACE_ID")
    if raw is None or not raw.strip():
        return "default"
    return raw


def scratch_stats(task_dir):
    if not os.path.isdir(task_dir):
        return 0, 0
    files = 0
    total = 0
    stack = [task_dir]
    while stack:
        current = stack.pop()
        try:
            with os.scandir(current) as iterator:
                for entry in iterator:
                    try:
                        if entry.is_dir(follow_symlinks=False):
                            stack.append(entry.path)
                        else:
                            files += 1
                            total += entry.stat(follow_symlinks=False).st_size
                    except OSError:
                        continue
        except OSError:
            continue
    return files, total


# ---------------------------------------------------------------------------
# 长期记忆状态（与 memory_core.Container PostgreSQL 同一执行链路）
# ---------------------------------------------------------------------------


@dataclass
class PgConfig:
    pgdata: str = DEFAULT_PGDATA
    socket_dir: str = DEFAULT_SOCKET_DIR
    pgport: str = DEFAULT_PGPORT
    db_user: str = DEFAULT_DB_USER
    database: str = DEFAULT_DATABASE
    pg_ctl: str = DEFAULT_PG_CTL
    psql: str = DEFAULT_PSQL
    pg_log: str = DEFAULT_PG_LOG
    shm_lib: str = DEFAULT_SHM_LIB


def pg_config():
    return PgConfig(
        pgdata=os.environ.get("WMB_PGDATA") or os.environ.get("PGDATA") or DEFAULT_PGDATA,
        socket_dir=os.environ.get("WMB_SOCKET_DIR") or os.environ.get("SOCKET_DIR") or DEFAULT_SOCKET_DIR,
        pgport=os.environ.get("WMB_PGPORT") or os.environ.get("PGPORT") or DEFAULT_PGPORT,
        db_user=os.environ.get("WMB_DB_USER") or os.environ.get("DB_USER") or DEFAULT_DB_USER,
        database=os.environ.get("WMB_DATABASE") or os.environ.get("DATABASE") or DEFAULT_DATABASE,
        pg_ctl=os.environ.get("WMB_PG_CTL") or os.environ.get("PG_CTL") or DEFAULT_PG_CTL,
        psql=os.environ.get("WMB_PSQL") or DEFAULT_PSQL,
        pg_log=os.environ.get("WMB_PG_LOG") or DEFAULT_PG_LOG,
        shm_lib=os.environ.get("WMB_SHM_LIB") or DEFAULT_SHM_LIB,
    )


def _child_env(config, with_shm, with_pgoptions):
    env = dict(os.environ)
    env["PGDATA"] = config.pgdata
    env["SOCKET_DIR"] = config.socket_dir
    env["PGPORT"] = config.pgport
    env["DB_USER"] = config.db_user
    env["DATABASE"] = config.database
    if with_shm and os.path.isfile(config.shm_lib):
        existing = env.get("LD_PRELOAD", "")
        env["LD_PRELOAD"] = config.shm_lib + (":" + existing if existing else "")
    if with_pgoptions:
        env["PGOPTIONS"] = "-c hnsw.ef_search=80"
    return env


def _decode(data):
    if data is None:
        return ""
    if isinstance(data, str):
        return data
    return data.decode("utf-8", errors="replace")


def _run_process(args, env, timeout_sec, input_bytes=None, stdout=subprocess.PIPE, stderr=subprocess.PIPE):
    if timeout_sec <= 0:
        return 124, "", "命令执行超时"
    try:
        proc = subprocess.run(
            args,
            input=input_bytes,
            stdout=stdout,
            stderr=stderr,
            env=env,
            timeout=timeout_sec,
            check=False,
        )
    except subprocess.TimeoutExpired:
        return 124, "", "命令执行超时"
    except OSError as exc:
        return 127, "", str(exc)
    return proc.returncode, _decode(proc.stdout), _decode(proc.stderr)


def _remaining(deadline):
    return max(0.0, deadline - time.monotonic())


def run_query(sql, timeout_ms=60000, config=None):
    cfg = config or pg_config()
    deadline = time.monotonic() + max(0.001, float(timeout_ms) / 1000.0)
    base_env = _child_env(cfg, with_shm=True, with_pgoptions=False)
    status_code, _, _ = _run_process(
        [cfg.pg_ctl, "-D", cfg.pgdata, "status"],
        base_env,
        _remaining(deadline),
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    if status_code == 0:
        _run_process(
            [cfg.pg_ctl, "-D", cfg.pgdata, "-m", "fast", "-w", "stop"],
            base_env,
            _remaining(deadline),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    start_code, _, start_err = _run_process(
        [cfg.pg_ctl, "-D", cfg.pgdata, "-l", cfg.pg_log, "-w", "start"],
        base_env,
        _remaining(deadline),
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
    )
    if start_code != 0:
        return start_code, start_err
    env = _child_env(cfg, with_shm=True, with_pgoptions=True)
    args = [
        cfg.psql, "-h", cfg.socket_dir, "-p", cfg.pgport,
        "-U", cfg.db_user, "-d", cfg.database,
        "-v", "ON_ERROR_STOP=1", "-qAt", "-F", "\t", "-f", "-",
    ]
    try:
        code, out, _ = _run_process(
            args, env, _remaining(deadline),
            input_bytes=(sql or "").encode("utf-8"),
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        )
        if code == 124:
            return 124, "记忆库操作超时"
        return code, out
    finally:
        _run_process(
            [cfg.pg_ctl, "-D", cfg.pgdata, "-m", "fast", "-w", "stop"],
            base_env, CLEANUP_TIMEOUT_SEC,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )


def sql_literal(value):
    return "'" + str(value).replace("'", "''") + "'"


def status_sql(workspace_id, conversation_id):
    ws_lit = sql_literal(workspace_id)
    conv_lit = sql_literal(conversation_id)
    conv_part = "" if not conversation_id.strip() else (
        " OR (scope = 'conversation' AND scope_key = %s AND parent_workspace_id = %s)" % (conv_lit, ws_lit)
    )
    return (
        "SELECT "
        + "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'conversation' AND scope_key = "
        + conv_lit + " AND parent_workspace_id = " + ws_lit + "), "
        + "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'workspace' AND scope_key = " + ws_lit + "), "
        + "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'global'), "
        + "(SELECT count(*) FROM wizard_memory_promotions WHERE status = 'pending' AND target_scope = 'global'), "
        + "(SELECT count(*) FROM wizard_memories WHERE active AND ((scope = 'workspace' AND scope_key = " + ws_lit + ")"
        + conv_part
        + " OR scope = 'global'));"
    )


def format_memory_status_report(parts, cfg=None):
    conf = cfg or pg_config()
    def num(index):
        if index < len(parts):
            try:
                return int(str(parts[index]).strip())
            except (TypeError, ValueError):
                return 0
        return 0
    conv_count = num(0)
    ws_count = num(1)
    global_count = num(2)
    pending_count = num(3)
    if len(parts) > 4:
        try:
            visible_count = int(str(parts[4]).strip())
        except (TypeError, ValueError):
            visible_count = conv_count + ws_count + global_count
    else:
        visible_count = conv_count + ws_count + global_count
    connect_line = (
        "容器内连接：psql -h %s -p %s -U %s -d %s"
        "（仅本机 Unix socket 可用，外部不可连；本机受信任连接，未配置密码，不要在记忆或日志里记录口令）"
        % (conf.socket_dir, conf.pgport, conf.db_user, conf.database)
    )
    return (
        "容器记忆库已连接：PostgreSQL + pgvector。对话级 %d 条，工作区级 %d 条，"
        "全局级 %d 条；当前上下文可用 %d 条，待审批全局提升 %d 条。\n%s"
        % (conv_count, ws_count, global_count, visible_count, pending_count, connect_line)
    )


def read_memory_status():
    cfg = pg_config()
    workspace_id = current_workspace_id()
    task_id = raw_task_id()
    conversation_id = "" if task_id == "default" else task_id
    sql_text = status_sql(workspace_id, conversation_id)
    try:
        code, output = run_query(sql_text, 60000, cfg)
    except Exception as exc:  # noqa: BLE001 - 状态摘要不能拖垮其他只读统计
        return "读取记忆状态失败：" + (str(exc) or "未知原因")[:1200]
    if code != 0:
        detail = (output or "").strip()
        if not detail:
            detail = "退出码 %d" % code
        return "读取记忆状态失败：" + detail[:1200]
    rows = [line.strip() for line in (output or "").splitlines() if line.strip()]
    parts = rows[-1].split("\t") if rows else []
    return format_memory_status_report(parts, cfg)


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------


def dispatch():
    files, size_kb, entries, stat_error = read_workspace_stats()
    if stat_error is not None:
        return stat_error, True
    lines = []
    lines.append(
        "工作区 /root：%d 个文件，占用约 %s（含运行数据目录）"
        % (files, format_byte_size(size_kb * 1024))
    )
    lines.append("顶层条目（最多 20 个）：")
    if not entries:
        lines.append("（空）")
    else:
        for entry in entries:
            lines.append("- " + entry)

    todo_text, todo_error, todo_empty = read_todo_summary()
    lines.append("任务清单：")
    if todo_error:
        lines.append(todo_text[:600])
    elif todo_empty or todo_text.startswith("当前没有任务清单"):
        lines.append("暂无任务清单（可用 todo 工具写入）")
    else:
        lines.append(todo_text[:1500])

    checkpoints = read_checkpoints()
    if not checkpoints:
        lines.append("检查点：暂无（修改文件前可用 checkpoint(action=create) 创建）")
    else:
        shown = min(3, len(checkpoints))
        lines.append("检查点：共 %d 个，最近 %d 个：" % (len(checkpoints), shown))
        for item in checkpoints[:3]:
            row = "- %s · %s · %s" % (
                item["id"],
                item["created"] if item["created"] else "时间未知",
                format_byte_size(item["size"]),
            )
            if item["note"]:
                row += " · " + item["note"]
            lines.append(row)

    task_key = safe_task_id(raw_task_id())
    scratch_path = os.path.join(work_home(), ".wizard", "scratch", task_key)
    scratch_files, scratch_bytes = scratch_stats(scratch_path)
    lines.append(
        "当前任务临时目录：/root/.wizard/scratch/%s（%d 个文件，%s）"
        % (task_key, scratch_files, format_byte_size(scratch_bytes))
    )

    memory = read_memory_status()
    lines.append("长期记忆：" + memory.strip()[:400])
    lines.append(
        "查看具体记忆用 memory_search(action=search, query=...)；对比差异用 diff_file，回滚用 checkpoint(action=restore)。"
    )
    return "\n".join(lines)[:OUTPUT_LIMIT], False


def execute(args):
    """返回 (output, is_error)，便于单元测试直接调用。"""
    try:
        if not isinstance(args, dict):
            return "参数必须是 JSON 对象。", True
        return dispatch()
    except Exception as exc:  # noqa: BLE001 - 工具边界统一转成可读错误
        return "读取工作区状态失败：" + (str(exc) or "未知原因")[:600], True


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
