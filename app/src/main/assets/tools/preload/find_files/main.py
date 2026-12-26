#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""find_files：按文件名/路径 glob 在容器工作目录内查找文件。仅标准库。"""

import json
import os
import re
import sys
import time

HOME = os.environ.get("WMB_WORK_HOME") or "/root"
SCAN_LIMIT = 5000
OUTPUT_LIMIT = 12000
SKIP_DIRS = {".git", "node_modules"}
LITERAL_ESCAPE = set("\\^$.|+(){}")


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


def coerce_int(value, default, low, high):
    if isinstance(value, bool) or not isinstance(value, int):
        return default
    return min(max(value, low), high)


def expand_braces(pattern):
    open_index = pattern.find("{")
    if open_index < 0:
        return [pattern]
    close = pattern.find("}", open_index + 1)
    if close < 0:
        return [pattern]
    inner = pattern[open_index + 1:close]
    if not inner or "{" in inner or "}" in inner:
        return [pattern]
    prefix = pattern[:open_index]
    suffix = pattern[close + 1:]
    result = []
    for option in inner.split(","):
        result.extend(expand_braces(prefix + option + suffix))
    return list(dict.fromkeys(result))


def find_class_end(pattern, start):
    index = start
    if index < len(pattern) and pattern[index] in ("!", "^"):
        index += 1
    if index < len(pattern) and pattern[index] == "]":
        index += 1
    while index < len(pattern):
        if pattern[index] == "]":
            return index
        index += 1
    return -1


def glob_to_regex(pattern):
    out = ["^"]
    index = 0
    length = len(pattern)
    while index < length:
        ch = pattern[index]
        if ch == "*":
            if index + 1 < length and pattern[index + 1] == "*":
                while index + 1 < length and pattern[index + 1] == "*":
                    index += 1
                if index + 1 < length and pattern[index + 1] == "/":
                    out.append("(?:.*/)?")
                    index += 1
                else:
                    out.append(".*")
            else:
                out.append("[^/]*")
        elif ch == "?":
            out.append("[^/]")
        elif ch == "[":
            close = find_class_end(pattern, index + 1)
            if close > index + 1:
                body = pattern[index + 1:close]
                if body.startswith("!"):
                    body = "^" + body[1:]
                out.append("[" + body.replace("\\", "\\\\"))
                out.append("]")
                index = close
            else:
                out.append("\\[")
        else:
            if ch in LITERAL_ESCAPE:
                out.append("\\")
            out.append(ch)
        index += 1
    out.append("$")
    return re.compile("".join(out))


class GlobMatcher:
    def __init__(self, pattern):
        raw = pattern.strip().replace("\\", "/")
        if raw.startswith("./"):
            raw = raw[2:]
        if raw.startswith("/"):
            raw = raw[1:]
        self.has_slash = "/" in raw
        self.regexes = [glob_to_regex(alt) for alt in expand_braces(raw)]

    def matches(self, path):
        normalized = path.replace("\\", "/").lstrip("/")
        target = normalized if self.has_slash else normalized.rsplit("/", 1)[-1]
        return any(regex.match(target) for regex in self.regexes)


def format_bytes(size):
    if size >= 1024 * 1024:
        return "%.1f MB" % (size / (1024.0 * 1024.0))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % size


def format_time(epoch):
    if epoch <= 0:
        return "未知"
    try:
        return time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(epoch)) + "（%d）" % epoch
    except (OSError, ValueError):
        return str(epoch)


def utf16_len(text):
    return len(text.encode("utf-16-le")) // 2


def type_label_for(full, is_link):
    import stat
    try:
        mode = os.lstat(full).st_mode
    except OSError:
        return "unknown", "[文件]"
    if stat.S_ISDIR(mode):
        return "directory", "[目录]"
    if is_link:
        return "symbolic link", "[链接]"
    if stat.S_ISREG(mode):
        return "regular file", "[文件]"
    if stat.S_ISFIFO(mode):
        return "fifo", "[文件]"
    if stat.S_ISSOCK(mode):
        return "socket", "[文件]"
    if stat.S_ISCHR(mode):
        return "character special file", "[文件]"
    if stat.S_ISBLK(mode):
        return "block special file", "[文件]"
    return "unknown", "[文件]"


def main():
    args = read_args()

    pattern = args.get("pattern")
    if not isinstance(pattern, str) or not pattern.strip():
        sys.stderr.write("pattern 不能为空，例如 *.kt 或 **/*.json\n")
        sys.exit(1)
    clean_pattern = pattern.strip()
    if len(clean_pattern) > 500 or any(ch in clean_pattern for ch in ("\n", "\r", "\0")):
        sys.stderr.write("pattern 不合法，请控制在 500 字符以内且不要包含换行\n")
        sys.exit(1)

    try:
        matcher = GlobMatcher(clean_pattern)
    except re.error:
        sys.stderr.write("pattern 不合法：%s\n" % clean_pattern)
        sys.exit(1)

    raw_path = args.get("path")
    cleaned_path = raw_path.strip() if isinstance(raw_path, str) else ""
    cleaned_path = cleaned_path or "."
    guest = resolve_work_path(cleaned_path)
    if guest is None:
        sys.stderr.write("路径不合法：%s，文件查找只能位于容器工作目录 /root 内。\n" % cleaned_path)
        sys.exit(1)
    if not os.path.isdir(guest):
        sys.stderr.write("查找路径不存在或不是目录：%s\n" % cleaned_path)
        sys.exit(1)

    raw_type = args.get("type")
    raw_type = raw_type.strip().lower() if isinstance(raw_type, str) else ""
    if raw_type in ("", "file", "f", "文件"):
        clean_type = "file"
    elif raw_type in ("dir", "directory", "d", "目录"):
        clean_type = "dir"
    elif raw_type in ("any", "all", "任意"):
        clean_type = "any"
    else:
        sys.stderr.write("type 只能是 file、dir 或 any\n")
        sys.exit(1)

    depth = coerce_int(args.get("max_depth"), 10, 1, 30)
    include_hidden = args.get("include_hidden", False)
    if not isinstance(include_hidden, bool):
        include_hidden = False
    clean_max = coerce_int(args.get("max_results"), 100, 1, 200)

    candidates = []
    scan_truncated = False
    for dirpath, dirnames, filenames in os.walk(guest):
        rel_dir = os.path.relpath(dirpath, guest)
        current_depth = 0 if rel_dir == "." else len(rel_dir.split("/"))
        kept_dirs = [name for name in dirnames
                     if name not in SKIP_DIRS and (include_hidden or not name.startswith("."))]
        dirnames[:] = kept_dirs
        if current_depth + 1 > depth:
            dirnames[:] = []
            continue
        for name in list(dirnames) + list(filenames):
            if name in SKIP_DIRS or (not include_hidden and name.startswith(".")):
                continue
            if len(candidates) >= SCAN_LIMIT:
                scan_truncated = True
                break
            full = os.path.join(dirpath, name)
            rel = name if rel_dir == "." else rel_dir + "/" + name
            is_link = os.path.islink(full)
            try:
                st = os.lstat(full)
            except OSError:
                continue
            type_label, _ = type_label_for(full, is_link)
            if clean_type == "file":
                if not (not is_link and os.path.isfile(full)):
                    continue
            elif clean_type == "dir":
                if not (not is_link and os.path.isdir(full)):
                    continue
            candidates.append({
                "path": full,
                "rel": rel,
                "mtime": int(st.st_mtime),
                "size": st.st_size,
                "type": type_label,
            })
        if scan_truncated:
            break

    entries = []
    for entry in candidates:
        rel = entry["rel"]
        if not rel:
            continue
        if not include_hidden and any(part.startswith(".") for part in rel.split("/")):
            continue
        if not matcher.matches(rel):
            continue
        _, kind = type_label_for(entry["path"], os.path.islink(entry["path"]))
        entries.append({**entry, "kind": kind})

    entries.sort(key=lambda e: (-e["mtime"], display_path(e["path"])))

    type_label = {"file": "文件", "dir": "目录", "any": "文件或目录"}[clean_type]
    if not entries:
        hidden_hint = "" if include_hidden else "；隐藏文件默认跳过，可设 include_hidden=true"
        sys.stdout.write(
            "在 %s 没有找到匹配「%s」的%s（深度 %d%s）。\n"
            % (display_path(guest), clean_pattern, type_label, depth, hidden_hint))
        return

    builder = ["在容器内找到 %d 个匹配「%s」的%s（路径 %s，按修改时间从新到旧）：\n\n"
               % (len(entries), clean_pattern, type_label, display_path(guest))]
    listed = 0
    for entry in entries[:clean_max]:
        row = "%s %s  %s  %s\n" % (
            entry["kind"], display_path(entry["path"]),
            format_bytes(entry["size"]), format_time(entry["mtime"]))
        if utf16_len("".join(builder)) + utf16_len(row) > OUTPUT_LIMIT:
            break
        builder.append(row)
        listed += 1

    if listed < len(entries) or scan_truncated:
        builder.append("\n结果已截断（显示 %d / %d 项），可以缩小 path、缩小 max_depth 或换更精确的 pattern。"
                       % (listed, len(entries)))

    sys.stdout.write("".join(builder).rstrip() + "\n")


if __name__ == "__main__":
    main()
