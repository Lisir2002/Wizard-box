#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把各搜索来源的原始响应整理成统一的结果列表。

移植自 Kotlin ``WebSearchParser``，只使用 Python 3 标准库，不访问网络。
必应优先解析 RSS，没有结果时再退回解析 HTML 结果页；GitHub 解析仓库搜索 JSON；
抖音网页端返回的是混淆脚本时解析为空，由调用方决定是否用站内检索兜底。
所有 HTML/JSON 解析都不会抛未捕获异常，畸形输入返回空列表或 parsed=False 的错误说明。
"""

import base64
import json
import re
from dataclasses import dataclass, field
from urllib.parse import urlsplit

from search_support import WebSearchHit

ITEM = re.compile(r"<item>(.*?)</item>", re.DOTALL | re.IGNORECASE)
TITLE = re.compile(r"<title>(.*?)</title>", re.DOTALL | re.IGNORECASE)
LINK = re.compile(r"<link>(.*?)</link>", re.DOTALL | re.IGNORECASE)
DESCRIPTION = re.compile(r"<description>(.*?)</description>", re.DOTALL | re.IGNORECASE)
PUB_DATE = re.compile(r"<pubDate>(.*?)</pubDate>", re.DOTALL | re.IGNORECASE)
H2_THEN_LINK = re.compile(
    r"<h2[^>]*>\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
    re.DOTALL | re.IGNORECASE,
)
LINK_THEN_H2 = re.compile(
    r"<a[^>]*href=\"([^\"]+)\"[^>]*>\s*<h2[^>]*>(.*?)</h2>",
    re.DOTALL | re.IGNORECASE,
)
B_ALGO = re.compile(r"<li class=\"b_algo\".*?</li>", re.DOTALL)
PARAGRAPH = re.compile(r"<p[^>]*>(.*?)</p>", re.DOTALL | re.IGNORECASE)
EM_TAG = re.compile(r"</?em>", re.IGNORECASE)
INLINE_TAG = re.compile(r"</?(?:em|b|strong|font)[^>]*>", re.IGNORECASE)
NUMERIC_ENTITY = re.compile(r"&#(x?)([0-9a-fA-F]+);")
TAG = re.compile(r"<[^>]+>")
WHITESPACE = re.compile(r"\s+")
DOUYIN_MARKER = re.compile(r"let\s+data\s*=\s*\{")
DOUYIN_AWEME = re.compile(
    r"\"aweme_id\"\s*:\s*\"(\d+)\"[\s\S]{0,600}?\"desc\"\s*:\s*\"((?:[^\"\\]|\\.)*)\""
)
GITHUB_EMBEDDED = re.compile(
    r"<script[^>]*data-target=\"react-app\.embeddedData\"[^>]*>(.*?)</script>",
    re.DOTALL | re.IGNORECASE,
)

_MAX_BALANCED_CHARS = 3_000_000


@dataclass
class GitHubSearchPage:
    """GitHub 仓库搜索结果页：区分「已解析但确实没有结果」和「解析失败/接口报错」。"""

    hits: list = field(default_factory=list)
    total_count: int = 0
    error: str = ""
    parsed: bool = False


# ---------------------------------------------------------------------------
# JSON 取值辅助（对应 Kotlin JSONObject.opt* 语义，绝不抛异常）
# ---------------------------------------------------------------------------

def _as_dict(value):
    return value if isinstance(value, dict) else None


def _as_list(value):
    return value if isinstance(value, list) else None


def _opt_str(obj, key, default=""):
    if not isinstance(obj, dict):
        return default
    value = obj.get(key)
    if value is None:
        return default
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return str(value)
    if isinstance(value, (int, float)):
        return str(value)
    return default


def _opt_int(obj, key, default=0):
    if not isinstance(obj, dict):
        return default
    value = obj.get(key)
    if isinstance(value, bool):
        return int(value)
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value)
    if isinstance(value, str):
        try:
            return int(value)
        except ValueError:
            return default
    return default


def _clean_optional(value):
    """对应 Kotlin takeIf { it.isNotBlank() && it != "null" }。"""
    if isinstance(value, str) and value.strip() and value != "null":
        return value
    return None


# ---------------------------------------------------------------------------
# 通用文本清洗
# ---------------------------------------------------------------------------

def clean_text(value):
    """去掉 HTML 标签并解码实体的通用文本清洗。"""
    no_tags = TAG.sub(" ", value or "")
    no_tags = WHITESPACE.sub(" ", no_tags).strip()
    return decode_entities(no_tags)


def decode_entities(value):
    """解码常见 HTML 实体与数字实体。"""
    text = (value or "")
    for entity, replacement in (
        ("&amp;", "&"),
        ("&lt;", "<"),
        ("&gt;", ">"),
        ("&quot;", '"'),
        ("&#39;", "'"),
        ("&apos;", "'"),
        ("&nbsp;", " "),
    ):
        text = text.replace(entity, replacement)

    def _numeric(match):
        radix = 16 if match.group(1) else 10
        try:
            code = int(match.group(2), radix)
        except ValueError:
            return match.group(0)
        if code > 0:
            return chr(code)
        return match.group(0)

    return NUMERIC_ENTITY.sub(_numeric, text)


def unwrap_bing_redirect(raw):
    """必应 HTML 结果常经过 bing.com/ck/a 跳转，尽量还原真实目标地址。"""
    trimmed = (raw or "").strip()
    try:
        parts = urlsplit(trimmed)
    except Exception:
        return trimmed
    host = (parts.hostname or "").lower()
    if not host.endswith("bing.com"):
        return trimmed
    query_parts = (parts.query or "").split("&")
    target = next((p for p in query_parts if p.startswith("u=a1")), None)
    if target is None:
        return trimmed
    param = target[4:]
    try:
        padded = param + "=" * ((4 - len(param) % 4) % 4)
        decoded = base64.urlsafe_b64decode(padded).decode("utf-8")
    except Exception:
        return trimmed
    if decoded.startswith("http://") or decoded.startswith("https://"):
        return decoded
    return trimmed


def format_stars(stars):
    if stars >= 1000:
        return "%.1fk" % (stars / 1000.0)
    return str(stars)


def _clean_highlight(value):
    """GitHub 高亮标签会把中文词拆成多个 <em>，直接去标签避免字与字之间被插入空格。"""
    return clean_text(EM_TAG.sub("", value or ""))


def _github_meta(stars, language):
    parts = ["★ " + format_stars(stars)]
    if language is not None:
        parts.append(language)
    return " · ".join(parts)


# ---------------------------------------------------------------------------
# 必应
# ---------------------------------------------------------------------------

def parse_bing_rss(xml, limit, source="bing"):
    hits = []
    for match in ITEM.finditer(xml or ""):
        if len(hits) >= limit:
            break
        block = match.group(1)
        title = clean_text(TITLE.search(block).group(1) if TITLE.search(block) else "")
        raw_link = clean_text(LINK.search(block).group(1) if LINK.search(block) else "")
        link = unwrap_bing_redirect(raw_link)
        desc = clean_text(DESCRIPTION.search(block).group(1) if DESCRIPTION.search(block) else "")
        published = clean_text(PUB_DATE.search(block).group(1) if PUB_DATE.search(block) else "")
        if title.strip() and link.startswith("http"):
            hits.append(WebSearchHit(
                title, link, desc[:360], source=source, published=published[:40]
            ))
    return hits


def parse_bing_html(html, limit, source="bing"):
    hits = []
    for block in B_ALGO.finditer(html or ""):
        if len(hits) >= limit:
            break
        body = block.group(0)
        anchor = H2_THEN_LINK.search(body) or LINK_THEN_H2.search(body)
        if anchor is None:
            continue
        link = unwrap_bing_redirect(decode_entities(anchor.group(1)))
        title = clean_text(anchor.group(2))
        snippet_match = PARAGRAPH.search(body)
        snippet = clean_text(snippet_match.group(1)) if snippet_match else ""
        if title.strip() and link.startswith("http"):
            hits.append(WebSearchHit(
                title, link, snippet[:360], source=source
            ))
    return hits


# ---------------------------------------------------------------------------
# GitHub
# ---------------------------------------------------------------------------

def parse_github(json_text, limit):
    return parse_github_page(json_text, limit).hits


def parse_github_page(json_text, limit):
    try:
        root = json.loads(json_text)
    except Exception:
        return GitHubSearchPage(error="GitHub API 返回的不是有效 JSON", parsed=False)
    if not isinstance(root, dict):
        return GitHubSearchPage(error="GitHub API 返回的不是有效 JSON", parsed=False)
    items = _as_list(root.get("items"))
    message = _opt_str(root, "message").strip()
    if message == "null":
        message = ""
    if items is None:
        return GitHubSearchPage(
            total_count=0,
            error=message if message else "GitHub API 响应缺少 items 字段",
            parsed=False,
        )
    hits = []
    for item in items:
        if len(hits) >= limit:
            break
        item = _as_dict(item)
        if item is None:
            continue
        full_name = _opt_str(item, "full_name") or _opt_str(item, "name")
        url = _opt_str(item, "html_url")
        if not full_name.strip() or not url.startswith("http"):
            continue
        stars = _opt_int(item, "stargazers_count", 0)
        language = _clean_optional(_opt_str(item, "language"))
        desc = _clean_optional(_opt_str(item, "description")) or ""
        updated = _opt_str(item, "updated_at")[:10]
        snippet = "[%s] %s" % (_github_meta(stars, language), desc)
        hits.append(WebSearchHit(
            title=full_name,
            url=url,
            snippet=snippet[:360],
            source="github",
            published=updated,
        ))
    total_count = _opt_int(root, "total_count", len(hits))
    return GitHubSearchPage(
        hits=hits,
        total_count=total_count,
        error=message,
        parsed=True,
    )


def parse_github_html_page(html, limit):
    if not (html or "").strip():
        return GitHubSearchPage(error="GitHub 网页搜索返回空内容", parsed=False)
    script_match = GITHUB_EMBEDDED.search(html or "")
    if script_match is None:
        return GitHubSearchPage(
            error="GitHub 网页搜索没有返回内嵌结果数据（可能触发访问限制或页面改版）",
            parsed=False,
        )
    try:
        root = json.loads(script_match.group(1))
    except Exception:
        return GitHubSearchPage(error="GitHub 网页搜索内嵌数据解析失败", parsed=False)
    if not isinstance(root, dict):
        return GitHubSearchPage(error="GitHub 网页搜索内嵌数据解析失败", parsed=False)
    payload = _as_dict(root.get("payload"))
    route = _as_dict(payload.get("blackbirdSearchRoute")) if payload else None
    if route is None:
        return GitHubSearchPage(error="GitHub 网页搜索响应缺少结果结构", parsed=False)

    error_text = ""
    try:
        errors = _as_list(route.get("errors"))
        if errors is not None:
            parts = []
            for item in errors:
                if isinstance(item, str):
                    trimmed = item.strip()
                    if trimmed:
                        parts.append(trimmed)
                elif isinstance(item, dict):
                    trimmed = _opt_str(item, "message").strip()
                    if trimmed:
                        parts.append(trimmed)
            error_text = "；".join(parts)
    except Exception:
        error_text = ""

    results = _as_list(route.get("results")) or []
    hits = []
    for item in results:
        if len(hits) >= limit:
            break
        item = _as_dict(item)
        if item is None:
            continue
        repo = _as_dict(_as_dict(item.get("repo")) or {}).get("repository")
        repo = _as_dict(repo)
        hl_name = _clean_highlight(_opt_str(item, "hl_name"))
        owner = ""
        name = ""
        if repo is not None:
            owner = _opt_str(repo, "owner_login")
            name = _opt_str(repo, "name")
        if not owner.strip():
            owner = hl_name.split("/", 1)[0] if "/" in hl_name else ""
        if not name.strip():
            name = hl_name.split("/", 1)[1] if "/" in hl_name else hl_name
        full_name = owner + "/" + name if owner.strip() and name.strip() else hl_name
        if not full_name.strip():
            continue
        stars = _opt_int(item, "followers", 0)
        language = _clean_optional(_opt_str(item, "language"))
        desc = _clean_optional(_clean_highlight(_opt_str(item, "hl_trunc_description"))) or ""
        updated = _opt_str(repo, "updated_at")[:10] if repo is not None else ""
        snippet = "[%s] %s" % (_github_meta(stars, language), desc)
        hits.append(WebSearchHit(
            title=full_name,
            url="https://github.com/" + full_name,
            snippet=snippet[:360],
            source="github",
            published=updated,
        ))
    total_count = _opt_int(route, "result_count", len(hits))
    return GitHubSearchPage(
        hits=hits,
        total_count=total_count,
        error=error_text,
        parsed=True,
    )


# ---------------------------------------------------------------------------
# 抖音
# ---------------------------------------------------------------------------

def _clean_inline(raw):
    """高亮标签是行内标记，直接去掉即可，不能像块级标签那样替换成空格。"""
    return clean_text(INLINE_TAG.sub("", raw or ""))


def _format_count(value):
    if value >= 10000:
        return "%.1f万" % (value / 10000.0)
    return str(value)


def _decode_json_string(value):
    try:
        return json.loads('{"v": "' + value + '"}').get("v", value)
    except Exception:
        return value


def _balanced_object(text, start, max_chars):
    """从起始 ``{`` 开始按字符串转义规则做括号配对，返回完整的 JSON 对象文本。"""
    if start < 0 or start >= len(text) or text[start] != "{":
        return None
    depth = 0
    in_string = False
    escaped = False
    end_limit = min(len(text), start + max_chars)
    i = start
    while i < end_limit:
        ch = text[i]
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
        else:
            if ch == '"':
                in_string = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return text[start:i + 1]
        i += 1
    return None


def _extract_douyin_business_data(html):
    matches = list(DOUYIN_MARKER.finditer(html or ""))[:6]
    for match in matches:
        start = match.end() - 1
        raw = _balanced_object(html, start, _MAX_BALANCED_CHARS)
        if raw is None or '"business_data"' not in raw:
            continue
        try:
            parsed = json.loads(raw)
        except Exception:
            continue
        if isinstance(parsed, dict) and "business_data" in parsed:
            return parsed
    return None


def _display_text(value):
    if isinstance(value, dict):
        return _clean_inline(_opt_str(value, "text") or _opt_str(value, "marked"))
    if isinstance(value, list):
        return " ".join(_display_text(item) for item in value).strip()
    if isinstance(value, str):
        return _clean_inline(value)
    return ""


def parse_douyin_mobile_html(html, limit):
    """解析抖音移动端搜索页（so.douyin.com/s）的 SSR 数据。"""
    if not (html or "").strip() or limit <= 0:
        return []
    root = _extract_douyin_business_data(html)
    if root is None:
        return []
    business = _as_list(root.get("business_data"))
    if business is None:
        return []
    hits = []
    seen = set()

    def add(hit):
        if not hit.title.strip() or not hit.url.strip():
            return
        # 延迟导入，避免模块级循环依赖。
        from search_optimizer import canonical_url
        key = canonical_url(hit.url)
        if key in seen:
            return
        seen.add(key)
        hits.append(hit)

    def add_aweme(item):
        item = _as_dict(item)
        if item is None:
            return
        aweme_id = _opt_str(item, "aweme_id") or _opt_str(item, "awemeId")
        aweme_id = aweme_id.strip()
        if not aweme_id:
            return
        desc = clean_text(_opt_str(item, "desc"))
        author_obj = _as_dict(item.get("author"))
        author = clean_text(_opt_str(author_obj, "nickname")) if author_obj else ""
        stats = _as_dict(item.get("statistics"))
        digg = _opt_int(stats, "digg_count", 0) if stats else 0
        comment = _opt_int(stats, "comment_count", 0) if stats else 0
        is_note = _opt_int(item, "aweme_type", 0) == 68
        url = (
            "https://www.douyin.com/note/" + aweme_id
            if is_note
            else "https://www.douyin.com/video/" + aweme_id
        )
        title = desc[:60] if desc else "抖音视频 " + aweme_id
        snippet_parts = []
        if author.strip():
            snippet_parts.append("作者：" + author + " · ")
        if digg > 0:
            snippet_parts.append("赞 " + _format_count(digg) + " · ")
        if comment > 0:
            snippet_parts.append("评 " + _format_count(comment) + " · ")
        snippet_parts.append(desc[:240])
        snippet = "".join(snippet_parts).strip().rstrip("· ：")
        add(WebSearchHit(
            title=title, url=url, snippet=snippet[:360], source="douyin"
        ))

    def walk(value, depth=0):
        if depth > 6 or value is None:
            return
        if isinstance(value, dict):
            add_aweme(value.get("aweme_info"))
            aweme_list = _as_list(value.get("aweme_list"))
            if aweme_list is not None:
                for entry in aweme_list:
                    add_aweme(entry)
            for key in value:
                if key in ("aweme_info", "aweme_list"):
                    continue
                walk(value.get(key), depth + 1)
        elif isinstance(value, list):
            for entry in value:
                walk(entry, depth + 1)

    for card in business:
        card = _as_dict(card)
        if card is None:
            continue
        data = _as_dict(card.get("data"))
        if data is None:
            continue
        walk(data)
        raw_data = _as_dict(data.get("raw_data"))
        display_obj = _as_dict(_as_dict(raw_data.get("display")) if raw_data else None)
        display = _as_dict(display_obj.get("display")) if display_obj else None
        if display is None:
            continue
        title = _display_text(display.get("title"))
        summary = _display_text(display.get("summary"))
        info = _as_dict(display.get("info"))
        url = _opt_str(info, "url").strip() if info else ""
        if title.strip() and (url.startswith("https://") or url.startswith("http://")):
            add(WebSearchHit(
                title=title[:120],
                url=url,
                snippet=summary[:320],
                source="抖音网页",
            ))
    return hits[:limit]


def parse_douyin_html(html, limit):
    """抖音网页返回数据时，尝试从内嵌 JSON 中抽取视频描述和链接。"""
    if not (html or "").strip() or "$_jsvmprt" in html:
        return []
    hits = []
    seen_urls = set()
    for match in DOUYIN_AWEME.finditer(html or ""):
        if len(hits) >= limit:
            break
        aweme_id = match.group(1)
        desc = _decode_json_string(match.group(2))
        if desc.strip():
            url = "https://www.douyin.com/video/" + aweme_id
            if url in seen_urls:
                continue
            seen_urls.add(url)
            hits.append(WebSearchHit(
                title=desc[:60],
                url=url,
                snippet=desc[:360],
                source="douyin",
            ))
    return hits
