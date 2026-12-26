#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""edit_file：在容器内对文本文件做精确替换。仅 Python3 标准库。"""

import json
import os
import sys

HOME = os.environ.get("WMB_WORK_HOME") or "/root"
WRITE_MAX_BYTES = 2 * 1024 * 1024
EDIT_MAX_BYTES = 32 * 1024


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


def utf16_len(text):
    return len(text.encode("utf-16-le")) // 2


def main():
    args = read_args()

    raw_path = args.get("path")
    path = raw_path if isinstance(raw_path, str) else ""
    old_text = args.get("old_text")
    old_text = old_text if isinstance(old_text, str) else ""
    new_text = args.get("new_text")
    new_text = new_text if isinstance(new_text, str) else ""
    replace_all = args.get("replace_all", False)
    if not isinstance(replace_all, bool):
        replace_all = False

    cleaned = path.strip()
    if not cleaned:
        sys.stderr.write("路径不能为空\n")
        sys.exit(1)
    if old_text == "":
        sys.stderr.write("old_text 不能为空\n")
        sys.exit(1)
    if len(new_text.encode("utf-8")) > WRITE_MAX_BYTES:
        sys.stderr.write(
            "new_text 过大，超过单次写入上限；请改用 shell 或拆成多次编辑。\n")
        sys.exit(1)

    guest = resolve_work_path(cleaned)
    if guest is None:
        sys.stderr.write(
            "路径不合法：%s，编辑只能操作容器工作目录 /root 下的文件。\n" % cleaned)
        sys.exit(1)

    if not os.path.exists(guest) and not os.path.islink(guest):
        reason = "文件不存在：" + guest
        sys.stderr.write("读取待编辑文件失败：%s\n%s\n" % (cleaned, reason))
        sys.exit(1)
    if not os.path.isfile(guest):
        reason = "不是普通文件：" + guest
        sys.stderr.write("读取待编辑文件失败：%s\n%s\n" % (cleaned, reason))
        sys.exit(1)
    try:
        size = os.path.getsize(guest)
    except OSError as exc:
        sys.stderr.write("读取待编辑文件失败：%s\n%s\n" % (cleaned, str(exc)[:600]))
        sys.exit(1)
    if size > EDIT_MAX_BYTES:
        reason = ("文件过大（超过 %d 字节），edit_file 只适合改中小型文本文件，"
                  "请用 shell 处理。" % EDIT_MAX_BYTES)
        sys.stderr.write("读取待编辑文件失败：%s\n%s\n" % (cleaned, reason))
        sys.exit(1)

    try:
        with open(guest, "rb") as f:
            bytes_ = f.read()
    except OSError as exc:
        sys.stderr.write("读取待编辑文件失败：%s\n%s\n" % (cleaned, str(exc)[:600]))
        sys.exit(1)

    if b"\0" in bytes_:
        sys.stderr.write("待编辑文件包含二进制内容，edit_file 只能处理文本文件。\n")
        sys.exit(1)
    try:
        content = bytes_.decode("utf-8")
    except UnicodeDecodeError:
        sys.stderr.write("待编辑文件不是有效的 UTF-8 文本，edit_file 无法安全替换。\n")
        sys.exit(1)
    if content.encode("utf-8") != bytes_:
        sys.stderr.write("待编辑文件不是有效的 UTF-8 文本，edit_file 无法安全替换。\n")
        sys.exit(1)

    if old_text == new_text:
        sys.stderr.write("old_text 和 new_text 相同，没有需要修改的内容\n")
        sys.exit(1)

    count = 0
    index = content.find(old_text)
    while index >= 0:
        count += 1
        index = content.find(old_text, index + len(old_text))

    if count == 0:
        sys.stderr.write(
            "没有找到与 old_text 完全匹配的文本，请先用 read_file 确认原文（含空格和换行）\n")
        sys.exit(1)
    if count > 1 and not replace_all:
        sys.stderr.write(
            "old_text 在文件中出现了 %d 次，请补充更多上下文使其唯一，或把 replace_all 设为 true\n"
            % count)
        sys.exit(1)

    if replace_all:
        updated = content.replace(old_text, new_text)
        applied_count = count
    else:
        updated = content.replace(old_text, new_text, 1)
        applied_count = 1

    updated_bytes = updated.encode("utf-8")
    if len(updated_bytes) > WRITE_MAX_BYTES:
        sys.stderr.write(
            "编辑后的文件过大（%d 字节），超过单次写入上限。\n" % len(updated_bytes))
        sys.exit(1)

    try:
        parent = os.path.dirname(guest)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(guest, "wb") as f:
            f.write(updated_bytes)
    except OSError as exc:
        sys.stderr.write("保存编辑结果失败：%s\n%s\n" % (cleaned, str(exc)[:600]))
        sys.exit(1)

    sys.stdout.write(
        "已在容器内编辑 %s：替换 %d 处（%d 字符 → %d 字符）\n"
        % (cleaned, applied_count, utf16_len(old_text), utf16_len(new_text)))


if __name__ == "__main__":
    main()
