#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""apply_patch：解析并应用 Codex 风格的多文件补丁。仅 Python3 标准库。"""

import json
import os
import sys
from collections import OrderedDict

HOME = os.environ.get("WMB_WORK_HOME") or "/root"
WRITE_MAX_BYTES = 2 * 1024 * 1024
PATCH_MAX_BYTES = 128 * 1024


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


def display_path(path):
    if path == HOME:
        return "/root"
    if path.startswith(HOME + "/"):
        return path[len(HOME) + 1:]
    return path


def fail(message):
    sys.stderr.write(message + "\n")
    sys.exit(1)


# ---------------------------------------------------------------------------
# 补丁解析（移植 ContainerPatch.parse）
# ---------------------------------------------------------------------------

def is_header(line):
    return (line.startswith("*** Add File: ") or
            line.startswith("*** Delete File: ") or
            line.startswith("*** Update File: ") or
            line.startswith("*** Move to: ") or
            line == "*** End Patch")


def lines_to_content(lines):
    if not lines:
        return ""
    return "\n".join(lines) + "\n"


def parse(text):
    """返回 (ops, error)；ops 元素为 (kind, raw_path, content, move_to, hunks)。"""
    if not text.strip():
        return None, "补丁内容不能为空"
    lines = text.replace("\r\n", "\n").split("\n")
    start = 0
    while start < len(lines) and not lines[start].strip():
        start += 1
    if start >= len(lines) or lines[start].strip() != "*** Begin Patch":
        return None, "补丁必须以 *** Begin Patch 开头"
    end = len(lines) - 1
    while end > start and not lines[end].strip():
        end -= 1
    if end <= start or lines[end].strip() != "*** End Patch":
        return None, "补丁必须以 *** End Patch 结尾"

    ops = []
    index = start + 1
    while index < end:
        line = lines[index]
        if not line.strip():
            index += 1
            continue

        if line.startswith("*** Add File: "):
            path = line[len("*** Add File: "):].strip()
            if not path:
                return None, "Add File 缺少路径"
            content = []
            index += 1
            while index < end and not is_header(lines[index]):
                body = lines[index]
                if body and body[0] != "+":
                    return None, "Add File 的内容行必须以 + 开头：" + path
                content.append("" if body == "" else body[1:])
                index += 1
            ops.append(("Add", path, lines_to_content(content), None, []))

        elif line.startswith("*** Delete File: "):
            path = line[len("*** Delete File: "):].strip()
            if not path:
                return None, "Delete File 缺少路径"
            ops.append(("Delete", path, None, None, []))
            index += 1

        elif line.startswith("*** Update File: "):
            path = line[len("*** Update File: "):].strip()
            if not path:
                return None, "Update File 缺少路径"
            index += 1
            move_to = None
            if index < end and lines[index].startswith("*** Move to: "):
                move_to = lines[index][len("*** Move to: "):].strip() or None
                index += 1

            hunks = []
            current_anchor = None
            current_changes = []
            in_hunk = False

            def flush():
                nonlocal in_hunk, current_changes, current_anchor
                if in_hunk or current_changes:
                    hunks.append((current_anchor, current_changes))
                current_anchor = None
                current_changes = []
                in_hunk = False

            while index < end and not is_header(lines[index]):
                hunk_line = lines[index]
                if hunk_line.startswith("@@"):
                    flush()
                    in_hunk = True
                    current_anchor = hunk_line[2:].strip() or None
                elif hunk_line == "*** End of File":
                    pass
                elif hunk_line[:1] in ("+", "-", " "):
                    in_hunk = True
                    current_changes.append((hunk_line[0], hunk_line[1:]))
                elif hunk_line == "":
                    in_hunk = True
                    current_changes.append((" ", ""))
                else:
                    return None, "Update File 的修改行格式不正确：%s -> %s" % (path, hunk_line)
                index += 1
            flush()

            if not hunks and move_to is None:
                return None, "Update File 没有任何修改或移动目标：" + path
            ops.append(("Update", path, None, move_to, hunks))

        elif line.startswith("*** "):
            return None, "无法识别的补丁操作：" + line
        else:
            return None, "补丁操作前出现多余内容：" + line

    if not ops:
        return None, "补丁里没有文件操作"
    return ops, None


# ---------------------------------------------------------------------------
# 补丁块应用（移植 ContainerPatch.applyUpdate）
# ---------------------------------------------------------------------------

def _block_matches(lines, target, start):
    for offset in range(len(target)):
        if lines[start + offset] != target[offset]:
            return False
    return True


def find_block(lines, target, from_index):
    if not target:
        return None
    index = max(from_index, 0)
    while index + len(target) <= len(lines):
        if _block_matches(lines, target, index):
            return index
        index += 1
    return None


def find_unique_block(lines, target):
    found = -1
    count = 0
    index = 0
    while index + len(target) <= len(lines):
        if _block_matches(lines, target, index):
            count += 1
            found = index
            if count > 1:
                return None
            index += len(target)
        else:
            index += 1
    return found if count == 1 else None


def apply_update(content, op):
    _kind, _path, _c, _move_to, hunks = op
    had_trailing_newline = content.endswith("\n")
    body = content[:-1] if had_trailing_newline else content
    lines = [] if content == "" else body.split("\n")
    cursor = 0

    for hunk_index, (anchor, changes) in enumerate(hunks):
        old_lines = [text for o, text in changes if o != "+"]
        new_lines = [text for o, text in changes if o != "-"]
        search_from = cursor
        anchor_text = (anchor or "").strip()
        if anchor_text:
            anchor_index = next(
                (i for i, line in enumerate(lines) if anchor_text in line), -1)
            if anchor_index < 0:
                return None, "第 %d 个修改块找不到锚点：%s" % (hunk_index + 1, anchor_text)
            search_from = anchor_index

        if not old_lines:
            insert_at = search_from + 1 if anchor_text else len(lines)
            insert_at = max(0, min(insert_at, len(lines)))
            lines[insert_at:insert_at] = new_lines
            cursor = insert_at + len(new_lines)
            continue

        position = find_block(lines, old_lines, search_from)
        if position is None:
            position = find_unique_block(lines, old_lines)
        if position is None:
            return None, ("第 %d 个修改块无法匹配文件内容，请先用 read_file 确认原文"
                          % (hunk_index + 1))

        lines[position:position + len(old_lines)] = new_lines
        cursor = position + len(new_lines)

    result = "\n".join(lines)
    final_content = result + "\n" if had_trailing_newline and result else result
    return final_content, None


# ---------------------------------------------------------------------------
# 文件读取与类型判断（移植 readPatchFile / containerPathKind）
# ---------------------------------------------------------------------------

def path_kind(guest):
    if os.path.isfile(guest):
        return "F"
    if os.path.islink(guest):
        return "L"
    if os.path.exists(guest):
        return "O"
    return "N"


def read_patch_file(guest):
    if not os.path.exists(guest) and not os.path.islink(guest):
        return {"ok": True, "exists": False, "content": None, "error": None}
    if not os.path.isfile(guest):
        return {"ok": False, "exists": False, "content": None,
                "error": "不是普通文件：" + guest}
    try:
        size = os.path.getsize(guest)
    except OSError as exc:
        return {"ok": False, "exists": False, "content": None, "error": str(exc)[:400]}
    if size > PATCH_MAX_BYTES:
        return {"ok": False, "exists": False, "content": None,
                "error": ("文件过大（超过 %d 字节），apply_patch 只适合中小型文本文件，"
                          "请拆分或用 edit_file/shell 处理。" % PATCH_MAX_BYTES)}
    try:
        with open(guest, "rb") as f:
            bytes_ = f.read()
    except OSError as exc:
        return {"ok": False, "exists": False, "content": None, "error": str(exc)[:400]}
    if b"\0" in bytes_:
        return {"ok": False, "exists": False, "content": None,
                "error": "文件包含二进制内容，apply_patch 只处理文本"}
    try:
        content = bytes_.decode("utf-8")
    except UnicodeDecodeError:
        return {"ok": False, "exists": False, "content": None,
                "error": "文件不是有效的 UTF-8 文本"}
    if content.encode("utf-8") != bytes_:
        return {"ok": False, "exists": False, "content": None,
                "error": "文件不是有效的 UTF-8 文本"}
    return {"ok": True, "exists": True, "content": content, "error": None}


def main():
    args = read_args()
    patch = args.get("patch")
    patch = patch if isinstance(patch, str) else ""

    ops, parse_error = parse(patch)
    if parse_error:
        fail("补丁解析失败：" + parse_error)

    original = OrderedDict()
    overlay = OrderedDict()
    summaries = []

    def current(guest):
        if guest in overlay:
            value = overlay[guest]
            return {"ok": True, "exists": value is not None, "content": value, "error": None}
        loaded = read_patch_file(guest)
        if loaded["ok"] and guest not in original:
            original[guest] = loaded["content"] if loaded["exists"] else None
        return loaded

    for op in ops:
        kind, raw_path = op[0], op[1]

        if kind == "Add":
            content = op[2]
            guest = resolve_work_path(raw_path)
            if guest is None:
                fail("补丁路径不合法：%s，只能操作容器 /root 下的路径。" % raw_path)
            if guest == HOME:
                fail("补丁不能把文件写到 /root 本身")
            if guest in overlay:
                exists = overlay[guest] is not None
            else:
                exists = path_kind(guest) != "N"
            if exists:
                fail("新增失败：路径已存在（%s）" % display_path(guest))
            if guest not in original:
                original[guest] = None
            overlay[guest] = content
            summaries.append("新增 " + display_path(guest))

        elif kind == "Delete":
            guest = resolve_work_path(raw_path)
            if guest is None:
                fail("补丁路径不合法：%s，只能操作容器 /root 下的路径。" % raw_path)
            if guest == HOME:
                fail("补丁不能删除 /root 本身")
            if guest in overlay:
                exists = overlay[guest] is not None
            else:
                kind = path_kind(guest)
                if kind in ("F", "L"):
                    original[guest] = ""
                    exists = True
                elif kind == "N":
                    exists = False
                else:
                    fail("删除失败：路径不是普通文件（%s）" % display_path(guest))
            if not exists:
                fail("删除失败：文件不存在（%s）" % display_path(guest))
            overlay[guest] = None
            summaries.append("删除 " + display_path(guest))

        else:
            move_to, hunks = op[3], op[4]
            guest = resolve_work_path(raw_path)
            if guest is None:
                fail("补丁路径不合法：%s，只能操作容器 /root 下的路径。" % raw_path)
            if guest == HOME:
                fail("补丁不能修改 /root 本身")

            cur = current(guest)
            if not cur["ok"]:
                fail("读取待修改文件失败：%s：%s"
                     % (display_path(guest), cur["error"] or "未知原因"))
            if not cur["exists"]:
                fail("修改失败：文件不存在（%s）" % display_path(guest))
            source = cur["content"] or ""

            move_guest = None
            if move_to and move_to.strip():
                target = resolve_work_path(move_to)
                if target is None:
                    fail("移动目标路径不合法：%s" % move_to)
                if target == HOME:
                    fail("补丁不能移动到 /root 本身")
                if target != guest:
                    if target in overlay:
                        dest_kind = "F" if overlay[target] is not None else "N"
                    else:
                        dest_kind = path_kind(target)
                    if dest_kind != "N":
                        fail("移动失败：目标已存在（%s）" % display_path(target))
                    move_guest = target

            updated, apply_error = apply_update(source, op)
            if apply_error:
                fail("补丁应用失败：%s：%s" % (display_path(guest), apply_error))
            updated = updated or ""
            if len(updated.encode("utf-8")) > WRITE_MAX_BYTES:
                fail("修改后文件过大，超过单次写入上限：%s" % display_path(guest))

            if move_guest is None:
                overlay[guest] = updated
                summaries.append(("保持 " if not hunks else "修改 ") + display_path(guest))
            else:
                if move_guest not in original:
                    dest_cur = current(move_guest)
                    if not dest_cur["ok"]:
                        fail("读取移动目标失败：%s" % (dest_cur["error"] or "未知原因"))
                overlay[guest] = None
                overlay[move_guest] = updated
                summaries.append("移动 %s → %s"
                                 % (display_path(guest), display_path(move_guest)))

    paths = list(original.keys())
    for path in overlay.keys():
        if path not in paths:
            paths.append(path)

    for path in paths:
        before = original.get(path)
        after = overlay[path] if path in overlay else before
        if after is not None and after != before:
            try:
                parent = os.path.dirname(path)
                if parent:
                    os.makedirs(parent, exist_ok=True)
                with open(path, "wb") as f:
                    f.write(after.encode("utf-8"))
            except OSError as exc:
                fail("写入失败：%s：%s" % (display_path(path), str(exc)[:400]))

    for path in paths:
        before = original.get(path)
        after = overlay[path] if path in overlay else before
        if before is not None and after is None:
            try:
                os.remove(path)
            except OSError as exc:
                fail("删除失败：%s：%s" % (display_path(path), str(exc)[:400]))

    sys.stdout.write(
        "已在容器内应用补丁（%d 项操作）：\n%s\n"
        % (len(summaries), "\n".join(summaries)))


if __name__ == "__main__":
    main()
