#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""web_search 正文抽取模块（Python 3 标准库实现，无网络访问）。

迁移自 Kotlin ``WebPageExtractor``（及配套的 ``WebSearchParser.decodeEntities``、
``WebSearchOptimizer.queryTerms``）：在本地完成脚本/样式/导航清理、主内容选择、
标题/代码/表格保留和相关性段落选择，只把少量正文交给模型，避免整页 HTML 占用
上下文。公开函数：

- ``readable_text(html)``：把 HTML 转成保留标题、列表、代码、表格与引用的近似
  Markdown 文本；
- ``extract(html, query, max_passages=2, max_chars=700)``：从网页中挑选与查询
  最相关的若干段落，压缩到指定字符数内，并保留所在章节标题。

查询词提取优先使用同批同伴落地的 ``search_optimizer.query_terms``（与搜索排序
同口径）；为避免模块级循环导入或同伴模块尚未落盘，在 ``extract`` 内延迟导入，
失败时回退到本地等价实现，规则与 Kotlin ``queryTerms`` 完全一致。
"""

import re

MAX_READABLE_CHARS = 60_000
MAIN_CONTENT_MIN_CHARS = 80

DROP_BLOCKS = (
    "script", "style", "noscript", "svg", "template", "nav", "header", "footer",
    "form", "iframe", "aside", "dialog", "button", "select", "textarea", "canvas",
)
DROP_ROLES = ("navigation", "banner", "contentinfo", "complementary", "search", "dialog")
BLOCK_TAGS = (
    "p|div|section|article|ul|ol|tr|td|th|br|blockquote|pre|table|main|figure|"
    "figcaption|dl|dt|dd"
)

# ---------------------------------------------------------------------------
# 正则预编译
# ---------------------------------------------------------------------------

MAIN_CONTENT_RE = re.compile(r"<(article|main)\b[^>]*>(.*?)</\1\s*>", re.DOTALL | re.IGNORECASE)
SCRIPT_STYLE_NOSCRIPT_RE = re.compile(
    r"<(script|style|noscript)[^>]*>.*?</\1\s*>", re.DOTALL | re.IGNORECASE
)
HTML_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)
TABLE_CONVERT_RE = re.compile(r"<table\b[^>]*>(.*?)</table\s*>", re.DOTALL | re.IGNORECASE)
TR_CONVERT_RE = re.compile(r"<tr\b[^>]*>(.*?)</tr\s*>", re.DOTALL | re.IGNORECASE)
CELL_CONVERT_RE = re.compile(r"<t[hd]\b[^>]*>(.*?)</t[hd]\s*>", re.DOTALL | re.IGNORECASE)
PRE_CONVERT_RE = re.compile(r"<pre\b[^>]*>(.*?)</pre\s*>", re.DOTALL | re.IGNORECASE)
BR_RE = re.compile(r"<br\s*/?>", re.IGNORECASE)
TAG_RE = re.compile(r"<[^>]+>")
DROP_ROLE_RES = [
    re.compile(
        r"<([a-z0-9]+)\b[^>]*role\s*=\s*[\"']%s[\"'][^>]*>.*?</\1\s*>" % role,
        re.DOTALL | re.IGNORECASE,
    )
    for role in DROP_ROLES
]
HIDDEN_RE = re.compile(
    r"<([a-z0-9]+)\b[^>]*(?:\shidden(?:\s|>|=)|aria-hidden\s*=\s*[\"']true[\"'])[^>]*>"
    r".*?</\1\s*>",
    re.DOTALL | re.IGNORECASE,
)
BLOCK_TAG_RE = re.compile(r"</?(?:%s)\b[^>]*>" % BLOCK_TAGS, re.IGNORECASE)
BLOCKQUOTE_OPEN_RE = re.compile(r"<blockquote\b[^>]*>", re.IGNORECASE)
BLOCKQUOTE_CLOSE_RE = re.compile(r"</blockquote\s*>", re.IGNORECASE)
H_OPEN_RE = re.compile(r"<h([1-6])\b[^>]*>", re.IGNORECASE)
H_CLOSE_RE = re.compile(r"</h[1-6]\s*>", re.IGNORECASE)
LI_OPEN_RE = re.compile(r"<li\b[^>]*>", re.IGNORECASE)
INLINE_WS_RE = re.compile(r"[\t\x0b\f ]+")

NUMERIC_ENTITY = re.compile(r"&#(x?)([0-9a-fA-F]+);")
WORD = re.compile(r"[a-z0-9][a-z0-9_+#.-]*")
CJK_RUN = re.compile(r"[\u4e00-\u9fff]+")

BOILERPLATE_CN = re.compile(
    r"^(首页|登录|注册|分享|收藏|点赞|评论|上一篇|下一篇|相关阅读|返回顶部|扫码|关注我们|版权所有)"
)
BOILERPLATE_EN = re.compile(
    r"^(cookie|accept all|subscribe|sign in|log in|skip to content|back to top)\b"
)


# ---------------------------------------------------------------------------
# 内部数据结构
# ---------------------------------------------------------------------------


class Candidate(object):
    __slots__ = ("text", "index", "heading", "is_heading")

    def __init__(self, text, index, heading, is_heading=False):
        self.text = text
        self.index = index
        self.heading = heading
        self.is_heading = is_heading


# ---------------------------------------------------------------------------
# HTML 实体解码（与 Kotlin WebSearchParser.decodeEntities 一致）
# ---------------------------------------------------------------------------


def decode_entities(value):
    text = (value
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " "))

    def numeric_repl(match):
        radix = 16 if match.group(1) else 10
        try:
            code = int(match.group(2), radix)
        except ValueError:
            return match.group(0)
        if code > 0:
            try:
                return chr(code)
            except ValueError:
                return match.group(0)
        return match.group(0)

    return NUMERIC_ENTITY.sub(numeric_repl, text)


def _collapse_ws(text):
    return re.sub(r"\s+", " ", text)


# ---------------------------------------------------------------------------
# 主内容选择 / 表格 / 代码块转换
# ---------------------------------------------------------------------------


def select_main_content(html):
    """页面若包含足够长的 article/main 区块，只读其中最长的一块。"""
    matches = list(MAIN_CONTENT_RE.finditer(html))
    if not matches:
        return html

    def visible_text(match):
        value = SCRIPT_STYLE_NOSCRIPT_RE.sub(" ", match.group(2))
        value = TAG_RE.sub(" ", value)
        return _collapse_ws(value).strip()

    best = matches[0]
    best_len = len(visible_text(best))
    for match in matches[1:]:
        length = len(visible_text(match))
        if length > best_len:
            best = match
            best_len = length
    if best_len >= MAIN_CONTENT_MIN_CHARS:
        return best.group(2)
    return html


def convert_code_blocks(html):
    def repl(match):
        raw = BR_RE.sub("\n", match.group(1))
        raw = TAG_RE.sub("", raw)
        code = decode_entities(raw).strip("\n\r")
        if not code.strip():
            return "\n"
        return "\n\n```\n%s\n```\n\n" % code

    return PRE_CONVERT_RE.sub(repl, html)


def convert_tables(html):
    def table_repl(table_match):
        rows = []
        for row_match in TR_CONVERT_RE.finditer(table_match.group(1)):
            cells = []
            for cell_match in CELL_CONVERT_RE.finditer(row_match.group(1)):
                inner = TAG_RE.sub(" ", cell_match.group(1))
                cell = _collapse_ws(decode_entities(inner)).strip().replace("|", "\\|")
                cells.append(cell)
            if any(cell.strip() for cell in cells):
                rows.append(cells)
        if not rows:
            return "\n"
        width = max(len(row) for row in rows)
        lines = []
        for index, cells in enumerate(rows):
            padded = cells + [""] * (width - len(cells))
            row_line = "| " + " | ".join(padded) + " |"
            if index == 0:
                lines.append(row_line)
                lines.append("| " + " | ".join(["---"] * width) + " |")
            else:
                lines.append(row_line)
        return "\n\n" + "\n".join(lines) + "\n\n"

    return TABLE_CONVERT_RE.sub(table_repl, html)


# ---------------------------------------------------------------------------
# 公开：可读正文
# ---------------------------------------------------------------------------


def readable_text(html):
    """把 HTML 转成保留标题、列表、代码、表格与引用的近似 Markdown 文本。"""
    if not html or not html.strip():
        return ""
    text = select_main_content(html)
    text = HTML_COMMENT_RE.sub(" ", text)
    for tag in DROP_BLOCKS:
        pattern = re.compile(
            r"<%s\b[^>]*>.*?</%s\s*>" % (tag, tag), re.DOTALL | re.IGNORECASE
        )
        text = pattern.sub("\n", text)
    for pattern in DROP_ROLE_RES:
        text = pattern.sub("\n", text)
    text = HIDDEN_RE.sub("\n", text)
    text = convert_tables(text)
    text = convert_code_blocks(text)
    text = BLOCKQUOTE_OPEN_RE.sub("\n> ", text)
    text = BLOCKQUOTE_CLOSE_RE.sub("\n\n", text)
    text = H_OPEN_RE.sub(
        lambda m: "\n\n" + "#" * max(1, min(6, int(m.group(1)))) + " ", text
    )
    text = H_CLOSE_RE.sub("\n\n", text)
    text = LI_OPEN_RE.sub("\n- ", text)
    text = BR_RE.sub("\n", text)
    text = BLOCK_TAG_RE.sub("\n", text)
    text = TAG_RE.sub(" ", text)
    text = decode_entities(text)

    lines = []
    in_fence = False
    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    for raw_line in normalized.split("\n"):
        trimmed = raw_line.strip()
        if trimmed.startswith("```"):
            in_fence = not in_fence
            if lines and lines[-1] != "":
                lines.append("")
            lines.append("```")
            continue
        if in_fence:
            lines.append(raw_line.rstrip())
            continue
        cleaned = INLINE_WS_RE.sub(" ", raw_line).strip()
        if cleaned == "":
            if lines and lines[-1] != "":
                lines.append("")
        else:
            lines.append(cleaned)
    while lines and lines[-1] == "":
        lines.pop()
    return "\n".join(lines)[:MAX_READABLE_CHARS].strip()


# ---------------------------------------------------------------------------
# 查询词提取（优先 search_optimizer，本地 fallback 与 Kotlin queryTerms 一致）
# ---------------------------------------------------------------------------


def _fallback_query_terms(query):
    lower = query.lower()
    terms = []
    seen = set()

    def add(term):
        if term not in seen:
            seen.add(term)
            terms.append(term)

    for match in WORD.finditer(lower):
        value = match.group(0).strip(".-")
        if len(value) >= 2:
            add(value)
    for match in CJK_RUN.finditer(lower):
        text = match.group(0)
        if len(text) == 1:
            add(text)
        else:
            for index in range(len(text) - 1):
                add(text[index:index + 2])
    return terms


def _load_query_terms():
    try:
        from search_optimizer import query_terms
        return query_terms
    except ImportError:
        return _fallback_query_terms


# ---------------------------------------------------------------------------
# 段落切分 / 样板过滤
# ---------------------------------------------------------------------------


def split_long_paragraph(text):
    sentences = [part.strip() for part in re.split(r"(?<=[。！？!?；;])|\.\s+", text)]
    sentences = [part for part in sentences if part]
    if not sentences:
        return [text[:280]]
    chunks = []
    current = ""
    for sentence in sentences:
        if current and len(current) + len(sentence) > 240:
            chunks.append(current)
            current = ""
        if len(sentence) > 280:
            if current:
                chunks.append(current)
                current = ""
            for start in range(0, len(sentence), 280):
                chunks.append(sentence[start:start + 280])
        else:
            current += sentence
    if current:
        chunks.append(current)
    return chunks


def looks_like_boilerplate(line):
    value = line.strip().lower()
    if len(value) > 24:
        return False
    return bool(BOILERPLATE_CN.search(value) or BOILERPLATE_EN.search(value))


# ---------------------------------------------------------------------------
# 公开：查询相关段落抽取
# ---------------------------------------------------------------------------


def extract(html, query, max_passages=2, max_chars=700):
    """挑选与查询最相关的若干段落，压缩到指定字符数内，保留章节标题。"""
    text = readable_text(html)
    if not text.strip():
        return ""

    candidates = []
    heading = ""
    paragraph_index = 0
    in_fence = False
    for raw_line in text.split("\n"):
        line = raw_line.rstrip()
        trimmed = line.strip()
        if trimmed.startswith("```"):
            in_fence = not in_fence
            continue
        if in_fence:
            if len(trimmed) >= 12:
                candidates.append(Candidate(trimmed, paragraph_index, heading))
                paragraph_index += 1
            continue
        if not trimmed:
            continue
        if trimmed.startswith("#"):
            value = trimmed.lstrip("#").strip()
            if value:
                heading = value[:80]
                if len(value) >= 4:
                    candidates.append(Candidate(value, paragraph_index, heading, True))
                    paragraph_index += 1
            continue
        cleaned = trimmed
        if cleaned.startswith("- "):
            cleaned = cleaned[2:]
        if cleaned.startswith("> "):
            cleaned = cleaned[2:]
        cleaned = cleaned.strip()
        if len(cleaned) < 12:
            continue
        if looks_like_boilerplate(cleaned):
            continue
        chunks = [cleaned] if len(cleaned) <= 280 else split_long_paragraph(cleaned)
        for chunk in chunks:
            if len(chunk) >= 12:
                candidates.append(Candidate(chunk, paragraph_index, heading))
                paragraph_index += 1

    unique = []
    seen = set()
    for candidate in candidates:
        if candidate.is_heading and len(candidate.text) < 8:
            continue
        key = candidate.text[:80]
        if key in seen:
            continue
        seen.add(key)
        unique.append(candidate)
    if not unique:
        return ""

    # 延迟导入：同伴模块尚未落盘或存在循环风险时回退到本地等价实现。
    query_terms = _load_query_terms()
    terms = query_terms(query)
    normalized_query = _collapse_ws(query).strip().lower()

    scored = []
    for candidate in unique:
        lower = candidate.text.lower()
        heading_lower = candidate.heading.lower()
        hits = sum(1 for term in terms if term in lower)
        coverage = 0.0 if not terms else float(hits) / float(len(terms))
        heading_hits = sum(1 for term in terms if term in heading_lower)
        phrase_bonus = 1.2 if (len(normalized_query) >= 2 and normalized_query in lower) else 0.0
        heading_bonus = heading_hits * 0.25
        position_bonus = 0.15 / (1.0 + candidate.index / 25.0)
        score = hits + coverage * 2.0 + phrase_bonus + heading_bonus + position_bonus
        third = hits + heading_hits + (1 if phrase_bonus > 0 else 0)
        scored.append((candidate, score, third))

    matched = [item for item in scored if item[2] > 0]
    matched.sort(key=lambda item: (-item[1], item[0].index))
    fallback = sorted(unique, key=lambda item: item.index)
    matched_ids = set(id(item[0]) for item in matched)
    pool_raw = [item[0] for item in matched] + [item for item in fallback if id(item) not in matched_ids]
    pool = []
    pool_seen = set()
    for item in pool_raw:
        if item.is_heading:
            continue
        key = item.text[:80]
        if key in pool_seen:
            continue
        pool_seen.add(key)
        pool.append(item)
    if not pool:
        return ""

    top = sorted(pool[:max(1, max_passages)], key=lambda item: item.index)
    result = ""
    for item in top:
        context = "【%s】" % item.heading if (item.heading.strip() and len(item.heading) <= 40) else ""
        passage = context + item.text
        addition = passage if not result else " … " + passage
        if len(result) + len(addition) <= max_chars:
            result += addition
        else:
            remaining = max_chars - len(result)
            if remaining > 50:
                result += ("" if not result else " … ") + passage[:remaining - 4]
            break
    return result.strip()
