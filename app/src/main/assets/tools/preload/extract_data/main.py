#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""extract_data：从工作区 JSON/HTML 文件提取结构摘要或按路径分页读取字段。

行为完整迁移自原 Kotlin StructuredDataInspector 与 extractDataTool，仅依赖 Python3 标准库：
- summary：识别 JSON 顶层结构与 HTML 内嵌脚本（RENDER_DATA、__INIT_PROPS__、__NEXT_DATA__ 等）；
- json_get：按点号 / 数组下标路径读取 JSON 字段，数组支持 offset/limit 分页；
- html_get：选中脚本后解码（URL 编码 / JS 赋值包裹）再按路径读取字段；
- 返回字符数硬上限 8000，默认 4000；文件最大 16MB，二进制与工作区外路径拒绝。
"""

import json
import os
import re
import sys
from urllib.parse import unquote_plus

HOME = os.environ.get("WMB_WORK_HOME") or "/root"

MAX_FILE_BYTES = 16 * 1024 * 1024
DEFAULT_OUTPUT_CHARS = 4000
MAX_OUTPUT_CHARS = 8000
MAX_LIST_ITEMS = 200
MAX_SINGLE_ITEM_CHARS = 700

SCRIPT_BLOCK = re.compile(r"<script\b([^>]*)>(.*?)</script>", re.DOTALL | re.IGNORECASE)
SCRIPT_ID = re.compile(r"\bid\s*=\s*[\"']([^\"']+)[\"']", re.IGNORECASE)
SCRIPT_TYPE = re.compile(r"\btype\s*=\s*[\"']([^\"']+)[\"']", re.IGNORECASE)
SCRIPT_SRC = re.compile(r"\bsrc\s*=\s*[\"']([^\"']+)[\"']", re.IGNORECASE)
ARRAY_INDEX = re.compile(r"\[(\d+)\]")


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def _reject_constant(value):
    raise ValueError("非法 JSON 常量：%s" % value)


def parse_json_value(raw):
    """只接受标准 JSON 对象或数组；解析失败返回 None。"""
    trimmed = raw.strip()
    if not trimmed:
        return None
    if trimmed.startswith("{") or trimmed.startswith("["):
        try:
            return json.loads(trimmed, parse_constant=_reject_constant)
        except ValueError:
            return None
    return None


def looks_like_html(content):
    head = content[:2000].lower()
    return (
        "<html" in head
        or "<!doctype html" in head
        or "<script" in head
        or "RENDER_DATA" in content
        or "__INIT_PROPS__" in content
        or "__NEXT_DATA__" in content
    )


def scalar_text(value):
    """对应 Kotlin 的 value.toString()：布尔小写、null → null。"""
    if value is None:
        return "null"
    if value is True:
        return "true"
    if value is False:
        return "false"
    if isinstance(value, str):
        return value
    if isinstance(value, (int, float)):
        return str(value)
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def compact_value(value):
    """对应 compactValue：容器输出紧凑 JSON，字符串原样，超长截到 700 字符。"""
    if value is None:
        return "null"
    if isinstance(value, (dict, list)):
        return json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    if isinstance(value, str):
        if len(value) > MAX_SINGLE_ITEM_CHARS:
            return value[:MAX_SINGLE_ITEM_CHARS] + " …"
        return value
    return scalar_text(value)


def type_label(value):
    if value is None:
        return "null"
    if isinstance(value, dict):
        return "object"
    if isinstance(value, list):
        return "array"
    if isinstance(value, str):
        return "string"
    if isinstance(value, bool):
        return "boolean"
    if isinstance(value, (int, float)):
        return "number"
    return type(value).__name__


def clip(text, max_chars):
    if len(text) <= max_chars:
        return text
    cut = text[:max(max_chars, 200)]
    return (
        "%s\n…（输出已截断：完整内容约 %d 字符，仅显示前 %d 字符；请用 key/offset/limit 缩小范围）"
        % (cut, len(text), len(cut))
    )


def resolve_path(root, raw_path):
    """解析点号路径（支持 items[0]、$.a.b）；显式 JSON null 视为找不到路径。"""
    normalized = raw_path.strip()
    if normalized.startswith("$"):
        normalized = normalized[1:]
    if normalized.startswith("."):
        normalized = normalized[1:]
    if not normalized:
        return root, True
    normalized = ARRAY_INDEX.sub(r".\1", normalized)
    parts = [part.strip() for part in normalized.split(".") if part.strip()]
    current = root
    for part in parts:
        if isinstance(current, dict):
            if part not in current:
                return None, False
            current = current[part]
        elif isinstance(current, list):
            # Kotlin toIntOrNull：只接受可选正负号 + 十进制数字，不接受下划线或小数点
            if not re.match(r"^[+-]?\d+$", part):
                return None, False
            index = int(part, 10)
            if index < 0 or index >= len(current):
                return None, False
            current = current[index]
        else:
            return None, False
        if current is None:
            return None, False
    return current, True


def append_structure(builder, value, prefix, depth, max_depth):
    if depth >= max_depth:
        return
    if isinstance(value, dict):
        keys = list(value.keys())
        for key in keys[:20]:
            child = value.get(key)
            path = key if not prefix else prefix + "." + key
            builder.append("  " * (depth + 1) + "- " + path + ": " + type_label(child))
            if isinstance(child, dict):
                builder.append("（%d 个字段）" % len(child))
            elif isinstance(child, list):
                builder.append("（%d 项）" % len(child))
            elif isinstance(child, str):
                builder.append("（%d 字符）" % len(child))
            builder.append("\n")
            if depth + 1 < max_depth and isinstance(child, (dict, list)):
                if isinstance(child, dict):
                    append_structure(builder, child, path, depth + 1, max_depth)
                elif len(child) > 0:
                    first = child[0]
                    if isinstance(first, (dict, list)):
                        builder.append("  " * (depth + 2) + "- " + path + "[0]: " + type_label(first))
                        if isinstance(first, dict):
                            builder.append("（%d 个字段）" % len(first))
                        if isinstance(first, list):
                            builder.append("（%d 项）" % len(first))
                        builder.append("\n")
                        append_structure(builder, first, path + "[0]", depth + 2, max_depth)
        if len(keys) > 20:
            builder.append("  " * (depth + 1) + "…（还有 %d 个字段）\n" % (len(keys) - 20))
    elif isinstance(value, list):
        if len(value) > 0:
            first = value[0]
            builder.append("  " * (depth + 1) + "- [0]: " + type_label(first))
            if isinstance(first, dict):
                builder.append("（%d 个字段）" % len(first))
            if isinstance(first, list):
                builder.append("（%d 项）" % len(first))
            builder.append("\n")
            append_structure(builder, first, prefix + "[0]", depth + 1, max_depth)


def render_selected(label, value, offset, max_chars):
    if value is None:
        return label + "：null"
    if isinstance(value, list):
        total = len(value)
        if total == 0:
            return label + "：空数组（0 项）"
        start = min(max(offset, 0), total)
        if start >= total:
            return "%s：数组共 %d 项，offset=%d 已超出范围。" % (label, total, offset)
        builder = ["%s：数组共 %d 项，从第 %d 项开始：\n" % (label, total, start + 1)]
        index = start
        shown = 0
        length = len(builder[0])
        while index < total and shown < MAX_LIST_ITEMS:
            rendered = compact_value(value[index])
            if len(rendered) > MAX_SINGLE_ITEM_CHARS:
                rendered = rendered[:MAX_SINGLE_ITEM_CHARS] + " …"
            line = "[%d] %s\n" % (index, rendered)
            if shown > 0 and length + len(line) > max_chars - 120:
                break
            builder.append(line)
            length += len(line)
            shown += 1
            index += 1
        next_index = start + shown
        if next_index < total:
            builder.append("…（还有 %d 项，继续读取请传 offset=%d）" % (total - next_index, next_index))
        return clip("".join(builder).rstrip(), max_chars)
    if isinstance(value, dict):
        keys = list(value.keys())
        compact = json.dumps(value, ensure_ascii=False, indent=2)
        builder = []
        builder.append(
            "%s：对象（%d 个字段：%s%s）\n"
            % (label, len(keys), "、".join(keys[:12]), "…" if len(keys) > 12 else "")
        )
        builder.append(compact)
        builder.append("\n可用 key=\"%s.子字段\" 继续深入。" % label.rsplit(" · ", 1)[-1])
        return clip("".join(builder), max_chars)
    return clip("%s：%s" % (label, scalar_text(value)), max_chars)


def json_summary(file_name, raw, max_chars):
    parsed = parse_json_value(raw)
    if parsed is None:
        return (
            "无法解析为 JSON：%s（长度约 %d 字符）。可以先用 extract_data(action=\"summary\") 以外的 "
            "grep/search_files 检查片段，或确认文件内容。" % (file_name, len(raw))
        ), False
    builder = []
    builder.append("文件：%s（JSON，约 %d 字符）\n" % (file_name, len(raw)))
    builder.append("顶层类型：%s\n" % type_label(parsed))
    append_structure(builder, parsed, "", 0, 2)
    builder.append("\n查看具体字段用 extract_data(action=\"json_get\", key=\"字段.子字段\")；数组可用 offset/limit 分页。")
    return clip("".join(builder).rstrip(), max_chars), False


def json_get(file_name, raw, key, offset, max_chars):
    parsed = parse_json_value(raw)
    if parsed is None:
        return "无法解析为 JSON：%s（长度约 %d 字符）。" % (file_name, len(raw)), False
    if not key:
        builder = []
        builder.append("文件：%s（JSON，约 %d 字符）\n" % (file_name, len(raw)))
        append_structure(builder, parsed, "", 0, 2)
        return clip("".join(builder).rstrip(), max_chars), False
    target, found = resolve_path(parsed, key)
    if not found:
        return "找不到路径：%s。可用 extract_data(action=\"summary\") 查看顶层结构。" % key, False
    return render_selected("%s · %s" % (file_name, key), target, offset, max_chars), False


class EmbeddedScript(object):
    def __init__(self, index, attrs, sid, stype, src, content):
        self.index = index
        self.attrs = attrs
        self.id = sid
        self.type = stype
        self.src = src
        self.content = content


def collect_scripts(html):
    result = []
    for index, match in enumerate(SCRIPT_BLOCK.finditer(html)):
        attrs = match.group(1)
        content = match.group(2)
        id_match = SCRIPT_ID.search(attrs)
        type_match = SCRIPT_TYPE.search(attrs)
        src_match = SCRIPT_SRC.search(attrs)
        sid = id_match.group(1) if id_match else ""
        stype = type_match.group(1) if type_match else ""
        src = src_match.group(1) if src_match else ""
        if content.strip():
            result.append(EmbeddedScript(index, attrs, sid, stype, src, content))
    return result


def payload_hint(content):
    trimmed = content.lstrip()
    hints = []
    if trimmed[:3].lower() in ("%7b", "%5b"):
        hints.append("URL 编码 JSON")
    elif trimmed.startswith("{") or trimmed.startswith("["):
        hints.append("JSON")
    if "__INIT_PROPS__" in content:
        hints.append("含 __INIT_PROPS__")
    if "__NEXT_DATA__" in content:
        hints.append("含 __NEXT_DATA__")
    if "RENDER_DATA" in content:
        hints.append("含 RENDER_DATA")
    return " · ".join(hints)


def decode_script_payload(content):
    text = content.strip()
    if not text:
        return None
    if text[:3].lower() in ("%7b", "%5b", "%22"):
        try:
            text = unquote_plus(text, encoding="utf-8", errors="replace")
        except Exception:
            pass
    if text.startswith("{") or text.startswith("["):
        return text
    first_brace = -1
    for index, ch in enumerate(text):
        if ch == "{" or ch == "[":
            first_brace = index
            break
    if first_brace < 0:
        return None
    close = "}" if text[first_brace] == "{" else "]"
    last_brace = text.rfind(close)
    if last_brace <= first_brace:
        return None
    return text[first_brace:last_brace + 1]


def html_summary(file_name, html, max_chars):
    scripts = collect_scripts(html)
    builder = ["文件：%s（HTML，约 %d 字符）\n" % (file_name, len(html))]
    if not scripts:
        builder.append("没有发现 <script> 内嵌脚本。可以把页面正文交给 web_fetch 提取可读文本。")
        return clip("".join(builder), max_chars), False
    builder.append("发现 %d 段 <script>（按体积列出前 12 段）：\n" % len(scripts))
    ordered = sorted(scripts, key=lambda item: len(item.content), reverse=True)[:12]
    for index, item in enumerate(ordered):
        builder.append("- [%d] " % (index + 1))
        builder.append("id=%s" % (item.id if item.id else "（无）"))
        if item.type:
            builder.append(" type=%s" % item.type)
        if item.src:
            builder.append(" src=%s" % item.src[:120])
        builder.append(" 长度=%d" % len(item.content))
        hint = payload_hint(item.content)
        if hint:
            builder.append(" " + hint)
        builder.append("\n")
    if len(scripts) > 12:
        builder.append("…（其余 %d 段较小，未列出）\n" % (len(scripts) - 12))
    named = ["%s=%d" % (item.id, len(item.content)) for item in scripts if item.id][:8]
    if named:
        builder.append("可按脚本 id 提取：%s\n" % "、".join(named))
    builder.append(
        "不要直接打印整段脚本；用 extract_data(action=\"html_get\", script=\"RENDER_DATA\", key=\"字段路径\") 只取需要的字段。"
    )
    return clip("".join(builder).rstrip(), max_chars), False


def html_get(file_name, html, selector, key, offset, max_chars):
    scripts = collect_scripts(html)
    if not scripts:
        return "文件里没有发现 <script> 内嵌脚本：%s" % file_name, False
    target = None
    if not selector:
        target = max(scripts, key=lambda item: len(item.content))
    else:
        lowered = selector.lower()
        for item in scripts:
            if item.id.lower() == lowered:
                target = item
                break
        if target is None:
            for item in scripts:
                if lowered in item.attrs.lower():
                    target = item
                    break
        if target is None:
            for item in scripts:
                if lowered in item.content.lower():
                    target = item
                    break
    if target is None:
        labels = []
        for index, item in enumerate(scripts[:10]):
            name = item.id or item.type or ("script#%d" % (index + 1))
            labels.append("%s(%d)" % (name, len(item.content)))
        return "没有找到脚本：%s。可用脚本：%s" % (selector, "、".join(labels) or "（无）"), False

    label = selector if selector else "（最大脚本）"
    payload_text = target.content.strip()
    decoded = decode_script_payload(payload_text)
    if decoded is None:
        preview = re.sub(r"\s+", " ", payload_text)[:500]
        return (
            "脚本 %s 不是可解析的 JSON（长度 %d）：\n%s…\n"
            "可以改用 shell 的 grep/python3 只提取需要的键值，注意只输出少量字段（不要打印整段脚本）。"
            % (label, len(payload_text), preview)
        ), False
    parsed = parse_json_value(decoded)
    if parsed is None:
        return (
            "脚本 %s 解码后仍不是标准 JSON（长度 %d）；请用 grep/python3 精确提取单个字段。"
            % (label, len(decoded))
        ), False
    script_title = target.id if target.id else (selector if selector else "最大脚本")
    script_name = target.id or selector
    if not key:
        builder = []
        builder.append("脚本：%s（解码后 JSON，约 %d 字符）\n" % (script_title, len(decoded)))
        builder.append("顶层类型：%s\n" % type_label(parsed))
        append_structure(builder, parsed, "", 0, 2)
        builder.append(
            "\n用 extract_data(action=\"html_get\", script=\"%s\", key=\"字段.子字段\") 查看具体字段。"
            % script_name
        )
        return clip("".join(builder).rstrip(), max_chars), False
    resolved, found = resolve_path(parsed, key)
    if not found:
        return (
            "在脚本 %s 中找不到路径：%s。先不带 key 调用 action=\"html_get\" 查看顶层结构。"
            % (script_name, key)
        ), False
    return render_selected("%s · %s · %s" % (file_name, script_name, key), resolved, offset, max_chars), False


def inspect(file_name, content, action, key="", script="", offset=0, limit=DEFAULT_OUTPUT_CHARS):
    """返回 (output, is_error)，与 Kotlin StructuredDataInspector.inspect 保持一致。"""
    if not content.strip():
        return "文件内容为空：%s" % file_name, False
    if "\u0000" in content:
        return "文件是二进制内容，不能按 JSON/HTML 解析：%s" % file_name, True
    max_chars = min(max(int(limit), 400), MAX_OUTPUT_CHARS)
    start = max(int(offset), 0)
    normalized_action = (action or "").strip().lower()
    if normalized_action in ("summary", ""):
        if looks_like_html(content):
            return html_summary(file_name, content, max_chars)
        return json_summary(file_name, content, max_chars)
    if normalized_action == "json_get":
        return json_get(file_name, content, (key or "").strip(), start, max_chars)
    if normalized_action == "html_get":
        return html_get(file_name, content, (script or "").strip(), (key or "").strip(), start, max_chars)
    return "action 只能是 summary、json_get 或 html_get。", True


def inspect_file(raw_path, action, key, script, offset, limit):
    cleaned = raw_path.strip()
    if not cleaned:
        return "path 不能为空，请传工作区内文件路径。", True
    home = HOME
    if cleaned == home or cleaned == home + "/":
        return "path 需要指向具体文件，不能是工作区根目录。", True
    if cleaned.startswith(home + "/"):
        relative = cleaned[len(home) + 1:]
    elif cleaned.startswith("/"):
        return "extract_data 只读取工作区内的文件（相对 /root）；系统文件请用 read_file。", True
    else:
        relative = cleaned
    root_path = os.path.realpath(home)
    candidate = os.path.join(home, relative)
    file_path = os.path.realpath(candidate)
    if file_path == root_path or not file_path.startswith(root_path + os.sep):
        return "路径不合法：%s 超出当前工作区范围。" % cleaned, True
    if not os.path.isfile(file_path):
        return "文件不存在：%s。请确认路径，或先用 list_dir / download_file 保存文件。" % cleaned, True
    try:
        size = os.path.getsize(file_path)
    except OSError as exc:
        return "读取或解析文件失败：%s" % (exc.strerror or str(exc)), True
    if size > MAX_FILE_BYTES:
        mb = "%.1f" % (size / (1024.0 * 1024.0))
        return (
            "文件过大（%s MB），extract_data 最多读取 %dMB；"
            "请用 shell 的 grep/python3 只在文件内提取需要的少量字段，并把结果写入小文件后再查看。"
            % (mb, MAX_FILE_BYTES // (1024 * 1024))
        ), True
    try:
        with open(file_path, "rb") as handle:
            data = handle.read(MAX_FILE_BYTES + 1)
    except OSError as exc:
        return "读取或解析文件失败：%s" % (exc.strerror or str(exc)), True
    if len(data) > MAX_FILE_BYTES:
        mb = "%.1f" % (len(data) / (1024.0 * 1024.0))
        return (
            "文件过大（%s MB），extract_data 最多读取 %dMB；"
            "请用 shell 的 grep/python3 只在文件内提取需要的少量字段，并把结果写入小文件后再查看。"
            % (mb, MAX_FILE_BYTES // (1024 * 1024))
        ), True
    if b"\x00" in data:
        return "文件是二进制内容，不能按 JSON/HTML 解析：%s" % cleaned, True
    text = data.decode("utf-8", errors="replace")
    return inspect(relative, text, action, key, script, offset, limit)


def main():
    args = read_args()
    raw_path = args.get("path")
    raw_path = raw_path if isinstance(raw_path, str) else ""
    action = args.get("action")
    action = action if isinstance(action, str) else ""
    key = args.get("key")
    key = key if isinstance(key, str) else ""
    script = args.get("script")
    script = script if isinstance(script, str) else ""
    offset = args.get("offset")
    offset = offset if isinstance(offset, int) and not isinstance(offset, bool) else 0
    limit = args.get("limit")
    limit = limit if isinstance(limit, int) and not isinstance(limit, bool) else DEFAULT_OUTPUT_CHARS
    try:
        output, is_error = inspect_file(raw_path, action, key, script, offset, limit)
    except Exception as exc:  # 与旧宿主兜底一致：解析异常不崩溃
        output, is_error = "读取或解析文件失败：%s" % (str(exc) or "未知原因"), True
    if is_error:
        sys.stderr.write(output + "\n")
        sys.exit(1)
    sys.stdout.write(output + "\n")


if __name__ == "__main__":
    main()