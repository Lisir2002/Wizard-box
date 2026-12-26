#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""search_files：在 /root 内按文本或正则搜索文件内容。仅标准库。"""

import json
import os
import re
import sys

HOME = os.environ.get("WMB_WORK_HOME") or "/root"
SCAN_LIMIT = 5000
OUTPUT_LIMIT = 10000
LINE_CONTENT_LIMIT = 260
SKIP_DIRS = {".git", "node_modules"}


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


def expand_braces(pattern):
    alternatives = [""]
    i = 0
    while i < len(pattern):
        ch = pattern[i]
        if ch == "{":
            close = pattern.find("}", i)
            if close == -1:
                alternatives = [p + ch for p in alternatives]
                i += 1
                continue
            alts = pattern[i + 1:close].split(",")
            alternatives = [p + alt for p in alternatives for alt in alts]
            i = close + 1
        else:
            alternatives = [p + ch for p in alternatives]
            i += 1
    return alternatives


def glob_to_regex(pattern):
    regex_parts = []
    for token in re.split(r"(\*\*|\*|\?)", pattern):
        if token == "**":
            regex_parts.append(".*")
        elif token == "*":
            regex_parts.append("[^/]*")
        elif token == "?":
            regex_parts.append("[^/]")
        else:
            regex_parts.append(re.escape(token))
    return re.compile("^(?:" + "".join(regex_parts) + ")$")


def build_glob_matchers(glob):
    if not glob:
        return None
    matchers = []
    for alt in expand_braces(glob):
        matchers.append(glob_to_regex(alt))
    has_slash = "/" in glob

    def matches(rel):
        base = os.path.basename(rel)
        for matcher in matchers:
            if matcher.match(rel if has_slash else base):
                return True
        return False

    return matches


def coerce_int(value, default, low, high):
    if isinstance(value, bool) or not isinstance(value, int):
        return default
    return min(max(value, low), high)


def main():
    args = read_args()
    pattern = args.get("pattern")
    if not isinstance(pattern, str) or not pattern.strip():
        sys.stderr.write("搜索内容不能为空\n")
        sys.exit(1)
    if len(pattern) > 2000:
        sys.stderr.write("搜索内容过长，请控制在 2000 字符以内\n")
        sys.exit(1)
    if any(ch in pattern for ch in ("\n", "\r", "\0")):
        sys.stderr.write("搜索内容不能包含换行符或空字符\n")
        sys.exit(1)

    glob = args.get("glob")
    if glob is None:
        glob = ""
    if not isinstance(glob, str):
        sys.stderr.write("glob 必须是字符串\n")
        sys.exit(1)
    if len(glob) > 500 or any(ch in glob for ch in ("\n", "\r", "\0")):
        sys.stderr.write("glob 不合法，请控制在 500 字符以内且不要包含换行\n")
        sys.exit(1)

    regex_mode = args.get("regex", False)
    if not isinstance(regex_mode, bool):
        regex_mode = False
    ignore_case = args.get("ignore_case", True)
    if not isinstance(ignore_case, bool):
        ignore_case = True
    include_hidden = args.get("include_hidden", False)
    if not isinstance(include_hidden, bool):
        include_hidden = False
    max_results = coerce_int(args.get("max_results"), 80, 1, 200)

    raw_path = args.get("path")
    cleaned = raw_path.strip() if isinstance(raw_path, str) else ""
    guest = resolve_work_path(cleaned or ".")
    if guest is None:
        sys.stderr.write("路径不合法：%s，内容搜索只能位于容器工作目录 /root 内。\n" % cleaned)
        sys.exit(1)
    if not os.path.isdir(guest):
        sys.stderr.write("搜索路径不存在或不是目录：%s\n" % cleaned)
        sys.exit(1)

    flags = re.IGNORECASE if ignore_case else 0
    matcher = None
    if regex_mode:
        try:
            matcher = re.compile(pattern, flags)
        except re.error as exc:
            sys.stderr.write("正则表达式不合法：%s\n" % exc)
            sys.exit(1)
    glob_matcher = build_glob_matchers(glob.strip())

    candidates = []
    scan_truncated = False
    for dirpath, dirnames, filenames in os.walk(guest):
        rel_dir = os.path.relpath(dirpath, guest)
        dirnames[:] = [d for d in dirnames
                       if d not in SKIP_DIRS and (include_hidden or not d.startswith("."))]
        for name in filenames:
            rel = name if rel_dir == "." else rel_dir + "/" + name
            if not include_hidden and any(part.startswith(".") for part in rel.split("/")):
                continue
            if len(candidates) >= SCAN_LIMIT:
                scan_truncated = True
                break
            candidates.append(os.path.join(dirpath, name))
        if scan_truncated:
            break

    if glob_matcher is not None:
        candidates = [p for p in candidates if glob_matcher(
            os.path.relpath(p, guest))]

    matches = []
    for path in candidates:
        rel = os.path.relpath(path, guest)
        try:
            with open(path, "rb") as f:
                data = f.read()
        except OSError:
            continue
        if b"\0" in data:
            continue
        text = data.decode("utf-8", errors="replace")
        for line_no, line in enumerate(text.split("\n"), start=1):
            hit = False
            if regex_mode:
                hit = matcher.search(line) is not None
            else:
                if ignore_case:
                    hit = pattern.lower() in line.lower()
                else:
                    hit = pattern in line
            if hit:
                content = line if len(line) <= LINE_CONTENT_LIMIT \
                    else line[:LINE_CONTENT_LIMIT] + " …"
                matches.append("%s:%d: %s" % (display_path(path), line_no, content))
                if len(matches) >= max_results:
                    break
        if len(matches) >= max_results:
            break

    if not matches:
        filter_text = "（glob=%s）" % glob.strip() if glob.strip() else ""
        sys.stdout.write("在 %s 没有找到与「%s」匹配的内容%s。\n"
                         % (display_path(guest), pattern, filter_text))
        return

    label = "正则" if regex_mode else "固定文本"
    if ignore_case:
        label += "，忽略大小写"
    builder = ["在容器内搜索「%s」（%s）找到 %d 处匹配：\n\n"
               % (pattern, label, len(matches))]
    truncated = False
    for line in matches:
        if sum(len(x) for x in builder) + len(line) + 1 > OUTPUT_LIMIT:
            builder.append("…（结果较多已截断，请用 glob 缩小范围或调小 max_results）")
            truncated = True
            break
        builder.append(line + "\n")

    if scan_truncated:
        builder.append("\n提示：目录内文件超过 %d 个，只扫描了前一部分，请缩小 path。"
                       % SCAN_LIMIT)
    elif not truncated and len(matches) >= max_results:
        builder.append("\n命中结果较多，可调大 max_results 或用 glob 限定文件。")
    sys.stdout.write("".join(builder).rstrip() + "\n")


if __name__ == "__main__":
    main()
