#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""diff_file：对比工作区文件与检查点快照，或对比两个当前文件。仅标准库。"""

import difflib
import json
import os
import re
import sys
import tarfile
import tempfile
import shutil

HOME = os.environ.get("WMB_WORK_HOME") or "/root"
CKPT_ROOT = HOME + "/.wizard-checkpoints"
RUNTIME_DIRS = {".wizard-checkpoints", ".wizard", ".cache"}
CKPT_ID_RE = re.compile(r"^cp-[0-9]{8}-[0-9]{6}(?:-[0-9]{1,2})?$")
WORKSPACE_LIMIT = 8000
OUTPUT_LIMIT = 24000


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def resolve_work_path(raw):
    trimmed = raw.strip()
    if not trimmed or any(ch in trimmed for ch in ("\0", "\n", "\r")):
        return None
    combined = trimmed if trimmed.startswith("/") else HOME + "/" + trimmed
    parts = []
    for segment in combined.split("/"):
        if segment in ("", "."):
            continue
        if segment == "..":
            if parts:
                parts.pop()
            else:
                return None
        else:
            parts.append(segment)
    normalized = "/" + "/".join(parts)
    if normalized != HOME and not normalized.startswith(HOME + "/"):
        return None
    return normalized


def coerce_int(value, default, low, high):
    if isinstance(value, bool) or not isinstance(value, int):
        return default
    return min(max(value, low), high)


def utf16_len(text):
    return len(text.encode("utf-16-le")) // 2


def truncate_utf16(text, limit):
    if utf16_len(text) <= limit:
        return text
    out = []
    length = 0
    for ch in text:
        unit = 1 if ord(ch) <= 0xFFFF else 2
        if length + unit > limit:
            break
        out.append(ch)
        length += unit
    return "".join(out)


def latest_checkpoint():
    best = None
    if not os.path.isdir(CKPT_ROOT):
        return None
    for name in os.listdir(CKPT_ROOT):
        if not CKPT_ID_RE.match(name):
            continue
        if os.path.isfile(os.path.join(CKPT_ROOT, name, "workspace.tar.gz")):
            if best is None or name > best:
                best = name
    return best


def normalize_member(name):
    normalized = name.replace("\\", "/")
    while normalized.startswith("./"):
        normalized = normalized[2:]
    if normalized.startswith("/"):
        return None
    parts = [p for p in normalized.split("/") if p and p != "."]
    if any(p == ".." for p in parts):
        return None
    return "/".join(parts)


def read_text_lines(path):
    with open(path, "rb") as handle:
        data = handle.read()
    return data.decode("utf-8", errors="replace").splitlines()


# ---------------------------------------------------------------------------
# 整工作区对比
# ---------------------------------------------------------------------------

def build_side_map(root, exclude_root):
    result = {}
    if not os.path.isdir(root):
        return result
    for dirpath, dirnames, filenames in os.walk(root):
        rel_dir = os.path.relpath(dirpath, root)
        if rel_dir == ".":
            dirnames[:] = [d for d in dirnames if d not in exclude_root]
        for name in dirnames:
            rel = name if rel_dir == "." else rel_dir + "/" + name
            result[rel] = "dir"
        for name in filenames:
            rel = name if rel_dir == "." else rel_dir + "/" + name
            full = os.path.join(dirpath, name)
            result[rel] = "file" if os.path.isfile(full) else "other"
    return result


def extract_snapshot(archive, tmp):
    with tarfile.open(archive, "r:gz") as tar:
        for member in tar.getmembers():
            rel = normalize_member(member.name)
            if rel is None:
                continue
            target = os.path.join(tmp, rel)
            if member.isdir():
                os.makedirs(target, exist_ok=True)
            elif member.isfile():
                os.makedirs(os.path.dirname(target), exist_ok=True)
                source = tar.extractfile(member)
                if source is None:
                    continue
                with source, open(target, "wb") as out:
                    shutil.copyfileobj(source, out)
            elif member.issym() or member.islnk():
                continue


def diff_workspace(key):
    archive = os.path.join(CKPT_ROOT, key, "workspace.tar.gz")
    if not os.path.isfile(archive):
        sys.stderr.write("对比检查点失败：退出码 2\n")
        sys.exit(1)

    os.makedirs(CKPT_ROOT, exist_ok=True)
    tmp = tempfile.mkdtemp(prefix=".diff-", dir=CKPT_ROOT)
    try:
        try:
            extract_snapshot(archive, tmp)
        except (tarfile.ReadError, OSError, EOFError) as exc:
            reason = str(exc).strip() or "解包失败"
            sys.stderr.write("对比检查点失败：%s\n" % reason)
            sys.exit(1)

        snap = build_side_map(tmp, RUNTIME_DIRS)
        current = build_side_map(HOME, RUNTIME_DIRS)
        lines = []
        for rel in sorted(set(snap) | set(current)):
            snap_kind = snap.get(rel)
            cur_kind = current.get(rel)
            if snap_kind is None:
                lines.append("Only in /root: " + rel)
            elif cur_kind is None:
                lines.append("Only in 快照: " + rel)
            elif snap_kind == "dir" and cur_kind == "dir":
                continue
            elif snap_kind == "file" and cur_kind == "file":
                old_path = os.path.join(tmp, rel)
                new_path = os.path.join(HOME, rel)
                try:
                    with open(old_path, "rb") as f:
                        old_bytes = f.read()
                    with open(new_path, "rb") as f:
                        new_bytes = f.read()
                    if old_bytes != new_bytes:
                        lines.append("Files 快照/%s and /root/%s differ" % (rel, rel))
                except OSError:
                    continue
            else:
                snap_text = "目录" if snap_kind == "dir" else "普通文件"
                cur_text = "目录" if cur_kind == "dir" else "普通文件"
                lines.append("快照/%s 是%s，/root/%s 是%s" % (rel, snap_text, rel, cur_text))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    if not lines:
        sys.stdout.write("当前工作目录与检查点 %s 完全一致。\n" % key)
        return
    diff_text = "\n".join(lines)
    sys.stdout.write("检查点 %s 与当前工作目录的差异（快照 → 当前）：\n%s\n"
                     % (key, truncate_utf16(diff_text, WORKSPACE_LIMIT)))


# ---------------------------------------------------------------------------
# 单文件对比
# ---------------------------------------------------------------------------

def checkpoint_old_lines(archive, rel_new):
    """返回 (old_exists, old_lines 或 None)；失败直接退出。"""
    if not os.path.isfile(archive):
        sys.stderr.write("对比文件失败：检查点不存在或已损坏：%s\n" % os.path.basename(os.path.dirname(archive)))
        sys.exit(1)
    member_name = "./" + rel_new
    try:
        tar = tarfile.open(archive, "r:gz")
    except (tarfile.ReadError, OSError, EOFError):
        sys.stderr.write("对比文件失败：解包检查点快照失败\n")
        sys.exit(1)
    with tar:
        target = None
        for member in tar.getmembers():
            if member.name == member_name:
                target = member
                break
        if target is None:
            return False, None
        if target.isdir() or target.issym() or target.islnk():
            sys.stderr.write("对比文件失败：检查点里的该路径不是普通文件：%s\n" % rel_new)
            sys.exit(1)
        if not target.isfile():
            sys.stderr.write("对比文件失败：检查点里的该路径不是普通文件：%s\n" % rel_new)
            sys.exit(1)
        source = tar.extractfile(target)
        if source is None:
            sys.stderr.write("对比文件失败：解包检查点快照失败\n")
            sys.exit(1)
        data = source.read()
    return True, data.decode("utf-8", errors="replace").splitlines()


def render_diff(title, old_rel, new_rel, old_exists, new_exists,
                old_lines, new_lines, context, offset, max_lines, checkpoint=False):
    diff_lines = list(difflib.unified_diff(
        old_lines if old_exists else [],
        new_lines if new_exists else [],
        fromfile="a/" + old_rel,
        tofile="b/" + new_rel,
        n=context, lineterm=""))
    total = len(diff_lines)
    added = sum(1 for line in diff_lines[2:] if line.startswith("+"))
    removed = sum(1 for line in diff_lines[2:] if line.startswith("-"))

    if total == 0:
        return None, total, added, removed, old_exists, new_exists

    shown = 0 if offset >= total else min(max_lines, total - offset)
    body_lines = diff_lines[offset:offset + shown]

    builder = [title + "\n"]
    if not old_exists:
        if checkpoint:
            builder.append("注意：检查点快照中不存在该文件，以下差异视为整段新增。\n")
        else:
            builder.append("注意：旧文件不存在，以下差异视为整段新增。\n")
    if not new_exists:
        builder.append("注意：当前文件中不存在该路径，以下差异视为整段删除。\n")
    builder.append("差异统计：共 %d 行，新增（+）%d 行，删除（-）%d 行\n"
                   % (total, added, removed))

    if offset >= total:
        builder.append("offset=%d 超出差异总行数 %d，没有更多内容。" % (offset, total))
        text = "".join(builder)
        return text, total, added, removed, old_exists, new_exists

    if body_lines:
        builder.append("\n".join(body_lines) + "\n\n")
    else:
        builder.append("（这次没有取到差异正文，请减小 max_lines 或稍后重试）\n\n")

    next_offset = offset + shown
    if next_offset < total:
        builder.append("已显示第 %d-%d 行（共 %d 行）。继续读取请传 offset=%d。"
                       % (offset + 1, next_offset, total, next_offset))
    else:
        builder.append("已显示全部差异。")

    text = "".join(builder)
    if utf16_len(text) > OUTPUT_LIMIT:
        text = truncate_utf16(text, OUTPUT_LIMIT) + "\n…（本次差异输出过长已截断，请减小 context 或 max_lines 后重试）"
    return text, total, added, removed, old_exists, new_exists


def diff_single_file(cleaned, other_raw, checkpoint_raw, context, offset, max_lines):
    new_guest = resolve_work_path(cleaned)
    if new_guest is None:
        sys.stderr.write("路径不合法：%s。请传工作区内的相对路径（相对 /root）。\n" % cleaned)
        sys.exit(1)
    if new_guest == HOME:
        sys.stderr.write("diff_file 只比较单个文件，不能比较整个 /root。\n")
        sys.exit(1)

    ctx = coerce_int(context, 3, 0, 10)
    start = coerce_int(offset, 0, 0, 1_000_000_000)
    max_lines = coerce_int(max_lines, 120, 20, 400)
    rel_new = new_guest[len(HOME) + 1:]

    old_guest = None
    checkpoint_id = None
    if other_raw:
        resolved = resolve_work_path(other_raw)
        if resolved is None:
            sys.stderr.write("other 路径不合法：%s。请传工作区内的相对路径（相对 /root）。\n" % other_raw)
            sys.exit(1)
        if resolved == HOME:
            sys.stderr.write("diff_file 只比较单个文件。\n")
            sys.exit(1)
        old_guest = resolved
    else:
        checkpoint_id = checkpoint_raw or latest_checkpoint()
        if checkpoint_id is None:
            sys.stderr.write("还没有检查点，无法与历史版本对比。可以传 other 比较两个当前文件，或先创建检查点。\n")
            sys.exit(1)
        if not CKPT_ID_RE.match(checkpoint_id):
            sys.stderr.write("检查点编号不合法：%s\n" % checkpoint_id)
            sys.exit(1)

    if other_raw:
        old_rel = old_guest[len(HOME) + 1:]
        if os.path.exists(old_guest) and not os.path.isfile(old_guest):
            sys.stderr.write("对比文件失败：只能比较普通文件：%s\n" % old_rel)
            sys.exit(1)
        if os.path.exists(new_guest) and not os.path.isfile(new_guest):
            sys.stderr.write("对比文件失败：只能比较普通文件：%s\n" % rel_new)
            sys.exit(1)
        old_exists = os.path.isfile(old_guest)
        new_exists = os.path.isfile(new_guest)
        if not old_exists and not new_exists:
            sys.stderr.write("对比文件失败：文件在两个版本中都不存在：%s\n" % rel_new)
            sys.exit(1)
        old_lines = read_text_lines(old_guest) if old_exists else []
        new_lines = read_text_lines(new_guest) if new_exists else []
        title = "文件差异：%s → %s" % (old_rel, rel_new)
        text, total, _, _, _, _ = render_diff(
            title, old_rel, rel_new, old_exists, new_exists,
            old_lines, new_lines, ctx, start, max_lines)
        if text is None:
            sys.stdout.write("「%s」与「%s」完全一致，没有差异。\n" % (old_rel, rel_new))
            return
        sys.stdout.write(text + "\n")
        return

    # 检查点模式
    if os.path.exists(new_guest) and not os.path.isfile(new_guest):
        sys.stderr.write("对比文件失败：只能比较普通文件：%s\n" % rel_new)
        sys.exit(1)
    archive = os.path.join(CKPT_ROOT, checkpoint_id, "workspace.tar.gz")
    old_exists, old_lines = checkpoint_old_lines(archive, rel_new)
    new_exists = os.path.isfile(new_guest)
    if not old_exists and not new_exists:
        sys.stderr.write("对比文件失败：文件在两个版本中都不存在：%s\n" % rel_new)
        sys.exit(1)
    new_lines = read_text_lines(new_guest) if new_exists else []
    title = "文件差异：检查点 %s 的快照 → 当前 %s" % (checkpoint_id, rel_new)
    text, total, _, _, _, _ = render_diff(
        title, rel_new, rel_new, old_exists, new_exists,
        old_lines if old_exists else [], new_lines, ctx, start, max_lines,
        checkpoint=True)
    if text is None:
        sys.stdout.write("检查点 %s 的快照与当前文件「%s」完全一致，没有差异。\n"
                         % (checkpoint_id, rel_new))
        return
    sys.stdout.write(text + "\n")


def main():
    args = read_args()
    cleaned = (args.get("path") or "").strip() if isinstance(args.get("path"), str) else ""
    other_raw = (args.get("other") or "").strip() if isinstance(args.get("other"), str) else ""
    checkpoint_raw = (args.get("checkpoint") or "").strip() if isinstance(args.get("checkpoint"), str) else ""
    context = args.get("context", 3)
    offset = args.get("offset", 0)
    max_lines = args.get("max_lines", 120)

    if other_raw and checkpoint_raw:
        sys.stderr.write("other 和 checkpoint 只能选一个。\n")
        sys.exit(1)

    whole_workspace = (cleaned == "" or cleaned == "." or cleaned == "./"
                       or cleaned == "/" or cleaned == HOME)
    if whole_workspace:
        if other_raw:
            sys.stderr.write("对比整个工作区时不能传 other。\n")
            sys.exit(1)
        key = checkpoint_raw or latest_checkpoint()
        if key is None:
            sys.stderr.write("还没有检查点，无法对比工作区差异。需要保护现场时先调用 checkpoint(action=create)。\n")
            sys.exit(1)
        if not CKPT_ID_RE.match(key):
            sys.stderr.write("检查点编号不合法：%s\n" % key)
            sys.exit(1)
        diff_workspace(key)
        return

    diff_single_file(cleaned, other_raw, checkpoint_raw, context, offset, max_lines)


if __name__ == "__main__":
    main()
