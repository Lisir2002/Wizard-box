#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""checkpoint：工作区检查点（create/list/restore）。仅 Python 3 标准库。

移植 Checkpoints 的 tar 快照命令与宿主持久化逻辑：
- 快照放在 /root/.wizard-checkpoints/cp-<时间戳>/，排除 .wizard、.wizard-checkpoints、.cache；
- 最多保留最近 20 个检查点（按修改时间倒序清理）；
- restore 前先校验编号/是否存在/后台任务数（WMB_ACTIVE_JOBS），自动创建安全检查点，
  再解包到临时目录后替换工作目录内容，运行数据目录保持不变；
- 所有成功/失败/缺失/损坏标记与输出文案对齐原 Kotlin 实现。
"""

import datetime
import json
import os
import re
import subprocess
import sys

MAX_KEEP = 20
OK_MARKER = "__WIZARD_CHECKPOINT_OK__"
EXISTS_MARKER = "__WIZARD_CHECKPOINT_EXISTS__"
EMPTY_MARKER = "__WIZARD_CHECKPOINT_EMPTY__"
MISSING_MARKER = "__WIZARD_CHECKPOINT_MISSING__"
BROKEN_MARKER = "__WIZARD_CHECKPOINT_BROKEN__"
RESTORE_OK_MARKER = "__WIZARD_RESTORE_OK__"
ID_RE = re.compile(r"^cp-[0-9]{8}-[0-9]{6}(?:-[0-9]{1,2})?$")
RUNTIME_DIRS = (".wizard-checkpoints", ".wizard", ".cache")
CREATE_TIMEOUT_SEC = 180
LIST_TIMEOUT_SEC = 30
RESTORE_TIMEOUT_SEC = 180


def home_dir():
    value = os.environ.get("WMB_WORK_HOME") or "/root"
    return value.rstrip("/") or "/"


def checkpoint_root():
    return os.path.join(home_dir(), ".wizard-checkpoints")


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


def valid_id(value):
    return bool(ID_RE.match(value))


def sanitize_note(raw):
    text = as_string(raw)
    text = text.replace("\r", " ").replace("\n", " ").replace("\t", " ").replace("|", "/")
    return text.strip()[:120]


def active_jobs():
    raw = os.environ.get("WMB_ACTIVE_JOBS", "0")
    try:
        return max(0, int(str(raw).strip()))
    except (TypeError, ValueError):
        return 0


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
    return proc.returncode, proc.stdout


def create_command(checkpoint_id, note, created):
    if not valid_id(checkpoint_id):
        raise ValueError("非法检查点编号")
    root = checkpoint_root()
    directory = os.path.join(root, checkpoint_id)
    info = "note=" + sanitize_note(note) + "\ncreated=" + str(created).replace("\n", " ").replace("\r", " ") + "\n"
    exclude_args = " ".join(shell_quote(name) for name in RUNTIME_DIRS)
    return "\n".join([
        "root=" + shell_quote(root),
        "dir=" + shell_quote(directory),
        'mkdir -p "$root" || exit 2',
        'mkdir "$dir" 2>/dev/null || { echo ' + shell_quote(EXISTS_MARKER) + "; exit 3; }",
        "printf '%s' " + shell_quote(info) + ' > "$dir/info.txt" || exit 4',
        "printf '%s\\n' " + exclude_args + ' > "$dir/exclude.txt" || exit 5',
        "cd " + shell_quote(home_dir()) + " || exit 6",
        'tar -czf "$dir/workspace.tar.gz" -X "$dir/exclude.txt" . 2>"$dir/tar.err"',
        "rc=$?",
        'if [ $rc -ne 0 ]; then cat "$dir/tar.err" 2>/dev/null; rm -rf "$dir"; exit $rc; fi',
        'rm -f "$dir/tar.err"',
        "size=$(wc -c < \"$dir/workspace.tar.gz\" | tr -d ' ')",
        "echo " + shell_quote(OK_MARKER + " " + checkpoint_id) + " $size",
        "count=0",
        'for old in $(ls -1dt "$root"/cp-* 2>/dev/null); do',
        "  count=$((count + 1))",
        "  if [ $count -gt %d ]; then rm -rf \"$old\" 2>/dev/null; fi" % MAX_KEEP,
        "done",
        "exit 0",
    ]) + "\n"


def list_command():
    root = checkpoint_root()
    return "\n".join([
        "root=" + shell_quote(root),
        "[ -d \"$root\" ] || { echo '%s'; exit 0; }" % EMPTY_MARKER,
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
        "[ \"$found\" = \"1\" ] || echo '%s'" % EMPTY_MARKER,
        "exit 0",
    ]) + "\n"


def restore_command(checkpoint_id):
    if not valid_id(checkpoint_id):
        raise ValueError("非法检查点编号")
    root = checkpoint_root()
    directory = os.path.join(root, checkpoint_id)
    tmp = root + "/.restore-" + checkpoint_id + "-$$"
    home = home_dir()
    return "\n".join([
        "root=" + shell_quote(root),
        "dir=" + shell_quote(directory),
        'tmp="' + tmp + '"',
        "[ -f \"$dir/workspace.tar.gz\" ] || { echo '%s'; exit 2; }" % MISSING_MARKER,
        'rm -rf "$tmp"',
        'mkdir -p "$tmp" || exit 3',
        "trap 'rm -rf \"$tmp\"' EXIT",
        'tar -xzf "$dir/workspace.tar.gz" -C "$tmp" || { echo ' + shell_quote(BROKEN_MARKER) + "; exit 4; }",
        "find " + shell_quote(home) + " -mindepth 1 -maxdepth 1 ! -name '.wizard-checkpoints' ! -name '.wizard' ! -name '.cache' -exec rm -rf {} + || exit 5",
        'for f in "$tmp"/* "$tmp"/.[!.]* "$tmp"/..?*; do',
        '  [ -e "$f" ] || [ -L "$f" ] || continue',
        "  mv \"$f\" " + shell_quote(home.rstrip("/") + "/") + " || exit 6",
        "done",
        "echo '%s'" % RESTORE_OK_MARKER,
        "exit 0",
    ]) + "\n"


def format_byte_size(size):
    size = max(0, int(size or 0))
    if size >= 1024 * 1024:
        return "%.1f MB" % (size / (1024.0 * 1024.0))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % size


def parse_list(output):
    result = []
    for raw in (output or "").splitlines():
        line = raw.strip()
        if not line or line == EMPTY_MARKER:
            continue
        parts = line.split("|", 3)
        if len(parts) < 3:
            continue
        checkpoint_id = parts[0].strip()
        if not valid_id(checkpoint_id):
            continue
        created = parts[1].strip()
        try:
            size = int(parts[2].strip())
        except (TypeError, ValueError):
            size = 0
        note = parts[3].strip() if len(parts) > 3 else ""
        result.append({"id": checkpoint_id, "created": created, "size": size, "note": note})
    result.sort(key=lambda item: item["id"], reverse=True)
    return result


def create_snapshot(note):
    now = datetime.datetime.now()
    created = now.strftime("%Y-%m-%d %H:%M:%S")
    # 与 Checkpoints.validId 的 cp-YYYYMMDD-HHMMSS(?:-1..99) 约定保持一致；
    # 同一秒内重复创建通过 -2..-20 后缀重试。
    stamp = now.strftime("%Y%m%d-%H%M%S")
    for attempt in range(1, 21):
        checkpoint_id = ("cp-" + stamp) if attempt == 1 else ("cp-" + stamp + "-" + str(attempt))
        code, raw = run_shell(create_command(checkpoint_id, note, created), CREATE_TIMEOUT_SEC)
        output = (raw or "").strip()
        if EXISTS_MARKER in output:
            continue
        if code != 0:
            lines = [
                line for line in output.splitlines()
                if OK_MARKER not in line and line != EXISTS_MARKER
            ]
            reason = "\n".join(lines).strip()
            if not reason:
                reason = "退出码 %d" % code
            return None, "创建检查点失败：" + reason
        marker_line = next((line for line in output.splitlines() if line.startswith(OK_MARKER)), None)
        if marker_line is None:
            return None, "创建检查点失败：容器没有返回成功标记\n" + output[:500]
        tail = marker_line[len(OK_MARKER):].strip()
        try:
            size = int(tail.split(" ")[-1])
        except (TypeError, ValueError):
            size = 0
        return {"id": checkpoint_id, "size": size}, None
    return None, "创建检查点失败：短时间内同名快照过多，请稍后再试"


def list_checkpoints():
    code, raw = run_shell(list_command(), LIST_TIMEOUT_SEC)
    output = (raw or "").strip()
    if code != 0:
        return "读取检查点列表失败：" + (output if output else ("退出码 %d" % code))[:600], True
    items = parse_list(output)
    if not items:
        return "还没有检查点。需要回滚保护时先调用 checkpoint(action=create)。", False
    lines = ["检查点列表（共 %d 个，最多保留 %d 个）：" % (len(items), MAX_KEEP)]
    for item in items:
        line = "- %s · %s · %s" % (
            item["id"],
            item["created"] if item["created"] else "时间未知",
            format_byte_size(item["size"]),
        )
        if item["note"]:
            line += " · " + item["note"]
        lines.append(line)
    lines.append("对比用 checkpoint(action=diff, id=...)；恢复用 checkpoint(action=restore, id=...)。")
    return "\n".join(lines), False


def restore_checkpoint(checkpoint_id):
    key = as_string(checkpoint_id).strip()
    if not valid_id(key):
        return "检查点编号不合法：" + key, True
    active = active_jobs()
    if active > 0:
        return (
            "还有 %d 个后台任务在运行，先停止它们再恢复检查点，避免文件被同时改写。" % active,
            True,
        )
    archive = os.path.join(checkpoint_root(), key, "workspace.tar.gz")
    if not os.path.isfile(archive):
        return "检查点不存在或已损坏：%s（用 action=list 查看可用检查点）。" % key, True
    safety, safety_error = create_snapshot("恢复 %s 前自动备份" % key)
    if safety is None:
        return "恢复已取消：无法先备份当前工作目录。\n" + (safety_error or ""), True
    code, raw = run_shell(restore_command(key), RESTORE_TIMEOUT_SEC)
    output = (raw or "").strip()
    if code != 0 or RESTORE_OK_MARKER not in output:
        markers = {RESTORE_OK_MARKER, MISSING_MARKER, BROKEN_MARKER}
        lines = [line for line in output.splitlines() if line not in markers]
        reason = "\n".join(lines).strip()
        if not reason:
            reason = "退出码 %d" % code
        return (
            "恢复检查点 %s 失败：%s\n当前状态已提前备份到：%s（可用它再次恢复）" % (key, reason, safety["id"]),
            True,
        )
    return (
        "已把工作目录 /root 恢复到检查点 %s。\n恢复前的状态自动备份为：%s\n运行数据目录（.wizard、.wizard-checkpoints、.cache）保持不变。"
        % (key, safety["id"]),
        False,
    )


def execute(args):
    if not isinstance(args, dict):
        args = {}
    action = as_string(args.get("action")).strip().lower()
    if action == "create":
        note = as_string(args.get("note"))
        created, error = create_snapshot(note)
        if created is None:
            return error or "创建检查点失败", True
        active = active_jobs()
        warning = (
            "\n提示：当前还有 %d 个后台任务在运行，快照可能只捕捉到中间状态。" % active
            if active > 0 else ""
        )
        clean_note = sanitize_note(note) or "（无）"
        return (
            "已创建检查点：%s\n大小：%s\n说明：%s%s\n需要对比差异用 diff_file，回滚用 checkpoint(action=restore, id=%s)。"
            % (created["id"], format_byte_size(created["size"]), clean_note, warning, created["id"]),
            False,
        )
    if action == "list":
        return list_checkpoints()
    if action == "restore":
        return restore_checkpoint(as_string(args.get("id")).strip())
    return "action 只能是 create、list、restore；对比差异请用 diff_file。", True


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
