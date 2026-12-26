#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""web_search 公共数据模型、失败分类、结果格式化与 GitHub 登录卡片信封。"""

import json
import re
from dataclasses import dataclass, field, replace
from typing import Any


@dataclass
class WebSearchHit:
    title: str
    url: str
    snippet: str
    source: str = ""
    published: str = ""
    score: float = 0.0

    def copy(self, **changes):
        return replace(self, **changes)


AUTH_REQUIRED = "AUTH_REQUIRED"
RATE_LIMITED = "RATE_LIMITED"
BLOCKED_BY_FILTER = "BLOCKED_BY_FILTER"
NETWORK_ERROR = "NETWORK_ERROR"
PARSE_ERROR = "PARSE_ERROR"
EMPTY_RESULT = "EMPTY_RESULT"
UNKNOWN = "UNKNOWN"


def _contains_any(text, needles):
    return any(n in text for n in needles)


def classify_search_failure(signals):
    text = "\n".join(s for s in (signals or []) if s is not None).lower()
    if not text.strip():
        return UNKNOWN
    if _contains_any(text, (
        "rate limit", "secondary rate", "too many requests", "abuse detection", "api limit",
        "http 429", "429", "限流", "请求过于频繁",
    )):
        return RATE_LIMITED
    if _contains_any(text, (
        "bad credentials", "requires authentication", "authentication required",
        "not authenticated", "http 401", "401", "未授权", "需要登录",
    )):
        return AUTH_REQUIRED
    if _contains_any(text, (
        "high risk", "considered high risk", "content_filter", "content filter",
        "rejected because", "request was rejected", "access denied", "blocked by",
        "forbidden", "http 403", "captcha", "风控", "访问被拒绝",
    )):
        return BLOCKED_BY_FILTER
    if _contains_any(text, (
        "timeout", "timed out", "connection", "connect", "resolve", "unknownhost",
        "network", "ssl", "http 5", "http 50", "http 502", "http 503", "http 504",
        "超时", "连接失败",
    )):
        return NETWORK_ERROR
    if _contains_any(text, (
        "解析", "parse", "没有返回内嵌", "缺少", "不是有效 json", "结构异常", "invalid json",
    )):
        return PARSE_ERROR
    if _contains_any(text, ("没有找到", "no results", "empty result", "0 条", "未找到")):
        return EMPTY_RESULT
    return UNKNOWN


def is_search_retryable(message):
    if message is None or not str(message).strip():
        return True
    lower = str(message).lower()
    if _contains_any(lower, ("high risk", "content_filter", "rejected because", "http 401", "http 403", "http 404")):
        return False
    code = classify_search_failure([message])
    return code == NETWORK_ERROR or "429" in lower or "rate limit" in lower


def describe_search_failure(code):
    return {
        AUTH_REQUIRED: "上游要求登录或凭据，公开搜索通道暂不可用；可改用 engine=bing 并带 site=github.com。",
        RATE_LIMITED: "触发了上游访问频率限制，请稍后重试；本次没有重复消耗额度。",
        BLOCKED_BY_FILTER: "请求被上游安全策略拒绝，不代表仓库不存在；可稍后换更具体的关键词重试，或改用 engine=bing 并带 site=github.com。",
        NETWORK_ERROR: "网络连接失败或超时，稍后重试可能恢复。",
        PARSE_ERROR: "上游页面结构异常或解析失败，可换关键词重试，或改用 engine=bing 并带 site=github.com。",
        EMPTY_RESULT: "GitHub 确实没有返回匹配仓库，请换更具体或更短的关键词。",
        UNKNOWN: "未识别的上游错误，可稍后重试，或改用 engine=bing 并带 site=github.com。",
    }.get(code, "未识别的上游错误，可稍后重试，或改用 engine=bing 并带 site=github.com。")


def _domain_of(url):
    try:
        from urllib.parse import urlsplit
        host = (urlsplit(url.strip()).hostname or "").lower()
        return host[4:] if host.startswith("www.") else host
    except Exception:
        return ""


def _render_entry(index, hit, excerpt):
    meta = []
    if hit.source.strip():
        meta.append("来源 " + hit.source)
    domain = _domain_of(hit.url)
    if domain:
        meta.append("域名 " + domain)
    if hit.published.strip():
        meta.append("时间 " + hit.published)
    parts = ["[%d] %s" % (index + 1, hit.title if hit.title.strip() else "（无标题）")]
    parts.append("   " + hit.url)
    if meta:
        parts.append("   " + " · ".join(meta))
    if hit.snippet.strip():
        parts.append("   摘要: " + hit.snippet)
    if excerpt and excerpt.strip():
        parts.append("   正文摘录: " + excerpt)
    return "\n".join(parts)


def format_hits(hits, excerpts=None, max_chars=8000):
    if not hits:
        return ""
    excerpts = excerpts or {}
    budget = max(600, int(max_chars))
    builder = ""
    shown = 0
    for index, hit in enumerate(hits):
        separator = "" if not builder else "\n\n"
        full_entry = _render_entry(index, hit, excerpts.get(index))
        remaining = budget - len(builder)
        if len(full_entry) + len(separator) <= remaining:
            builder += separator + full_entry
            shown += 1
            continue
        without_excerpt = _render_entry(index, hit, None)
        if len(without_excerpt) + len(separator) <= remaining - 100:
            builder += separator + without_excerpt
            shown += 1
            break
        if shown == 0:
            clipped = full_entry[:max(200, remaining - len(separator))]
            builder += separator + clipped
            shown += 1
        break
    omitted = len(hits) - shown
    if omitted > 0:
        note = "\n\n…（受 max_chars=%d 预算限制，已省略其余 %d 条；可提高 max_chars、减少 limit 或关闭 fetch_top 后再试）" % (budget, omitted)
        if len(builder) + len(note) <= budget:
            builder += note
        else:
            keep = max(0, budget - len(note))
            boundary = builder.rfind("\n", 0, keep)
            boundary = boundary if boundary > 0 else keep
            builder = builder[:boundary] + note
    return builder.rstrip()


@dataclass
class WebSearchCard:
    index: int
    title: str
    url: str
    domain: str
    source: str
    published: str
    snippet: str
    excerpt: str = ""


@dataclass
class WebSearchCards:
    summary: str
    items: list = field(default_factory=list)


_MARKER = re.compile(r"(?m)^\[(\d+)]\s*")
_CHINESE_DATE = re.compile(r"(\d{1,2})\s+(\d{1,2})月\s+(\d{4})")


def parse_search_cards(raw):
    if not raw or not raw.strip():
        return None
    text = raw.replace("\r\n", "\n").replace("\r", "\n").strip()
    markers = list(_MARKER.finditer(text))
    if not markers:
        return None
    summary = _summarize_cards(text[:markers[0].start()])
    items = []
    for pos, marker in enumerate(markers):
        start = marker.end()
        end = markers[pos + 1].start() if pos + 1 < len(markers) else len(text)
        number = int(marker.group(1)) if marker.group(1).isdigit() else pos + 1
        card = _parse_card_block(number, text[start:end].strip())
        if card is not None:
            items.append(card)
    if not items:
        return None
    return WebSearchCards(summary=summary, items=items)


def _summarize_cards(prefix):
    lines = [ln.strip() for ln in prefix.split("\n")]
    lines = [ln for ln in lines if ln and ln not in ("搜索并读取正文：", "搜索并读取正文:")]
    return " ".join(lines).strip().rstrip("：:")


def _parse_card_block(index, block):
    lines = [ln.strip() for ln in block.split("\n") if ln.strip()]
    if not lines:
        return None
    title = lines[0]
    url = ""
    source = ""
    domain = ""
    published = ""
    snippet = []
    excerpt = []
    for line in lines[1:]:
        if not url and (line.startswith("http://") or line.startswith("https://")):
            url = line.split(" ", 1)[0].strip()
        elif "来源 " in line or " · 域名 " in line:
            for part in line.split(" · "):
                item = part.strip()
                if item.startswith("来源 "):
                    source = item[len("来源 "):].strip()
                elif item.startswith("域名 "):
                    domain = item[len("域名 "):].strip()
                elif item.startswith("时间 "):
                    published = item[len("时间 "):].strip()
        elif line.startswith("正文摘录:") or line.startswith("正文摘录："):
            value = line.split(":", 1)[1].strip() if ":" in line else line.split("：", 1)[1].strip()
            if value:
                excerpt.append(value)
        elif line.startswith("摘要:") or line.startswith("摘要："):
            value = line.split(":", 1)[1].strip() if ":" in line else line.split("：", 1)[1].strip()
            if value:
                snippet.append(value)
        elif line.startswith("…（受 max_chars") or line.startswith("…（已省略其余"):
            continue
        else:
            snippet.append(line)
    if not url or not _is_web_url(url):
        return None
    host = domain if domain else _host_of(url)
    return WebSearchCard(
        index=index,
        title=title if title else (host if host else url),
        url=url,
        domain=host,
        source=_source_label(source),
        published=_normalize_date(published),
        snippet=" ".join(snippet).strip(),
        excerpt=" ".join(excerpt).strip(),
    )


def _is_web_url(url):
    if not (url.startswith("http://") or url.startswith("https://")):
        return False
    try:
        from urllib.parse import urlsplit
        return bool(urlsplit(url).hostname)
    except Exception:
        return False


def _host_of(url):
    try:
        from urllib.parse import urlsplit
        host = (urlsplit(url).hostname or "")
        return host[4:] if host.startswith("www.") else host
    except Exception:
        return ""


def _source_label(source):
    lower = source.lower()
    if lower in ("bing", "必应"):
        return "必应"
    if lower == "github":
        return "GitHub"
    if lower in ("douyin", "抖音"):
        return "抖音"
    return source


def _normalize_date(raw):
    if not raw.strip():
        return ""
    m = _CHINESE_DATE.search(raw)
    if m:
        return "%s-%02d-%02d" % (m.group(3), int(m.group(2)), int(m.group(1)))
    return raw[:24]


# ---------------------------------------------------------------------------
# 网页账号登录守卫与卡片信封（与 Kotlin WebLoginGate 完全一致）
# ---------------------------------------------------------------------------

LOGIN_CARD_SCHEMA = "wizard.login_card/v1"
LOGIN_ENTRY_PAGE = "web_accounts"
LOGIN_TYPES = {
    "not_logged_in": "尚未登录",
    "session_expired": "登录会话已失效",
    "session_cookie_missing": "未读取到会话 Cookie",
}


@dataclass
class WebLoginRequirement:
    site_id: str
    site_name: str
    reason: str
    action: str
    query: str
    engine: str = "github"
    github_type: str = ""

    @property
    def entry(self):
        return "设置 → 网页账号 → " + self.site_name

    @property
    def title(self):
        return "需要登录 " + self.site_name

    @property
    def reason_text(self):
        if self.reason == "not_logged_in":
            return "「" + self.action + "」需要 " + self.site_name + " 登录态，请先登录后再搜索"
        if self.reason == "session_expired":
            return self.site_name + " 登录会话已失效，请重新登录后再搜索"
        return "未读取到 " + self.site_name + " 的会话 Cookie，请重新登录"

    @property
    def continue_prompt(self):
        hints = []
        if self.engine.strip():
            hints.append("engine=" + self.engine)
        if self.github_type.strip() and self.github_type != "auto":
            hints.append("github_type=" + self.github_type)
        suffix = "" if not hints else "（" + "，".join(hints) + "）"
        return "已登录 " + self.site_name + "，继续搜索：" + self.query + suffix


def make_login_requirement(site_id, site_name, reason, action, query, engine="github", github_type=""):
    return WebLoginRequirement(site_id, site_name, reason, action, query, engine, github_type)


def login_artifact(req):
    payload = {
        "schema": LOGIN_CARD_SCHEMA,
        "site": req.site_id,
        "site_name": req.site_name,
        "reason": req.reason,
        "reason_text": req.reason_text,
        "action": req.action,
        "query": req.query,
        "engine": req.engine,
        "github_type": req.github_type,
        "entry": req.entry,
        "entry_page": LOGIN_ENTRY_PAGE,
    }
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def login_output(req):
    payload = {
        "login_required": {
            "site": req.site_id,
            "site_name": req.site_name,
            "reason": req.reason,
            "reason_text": req.reason_text,
            "entry": req.entry,
            "entry_page": LOGIN_ENTRY_PAGE,
            "action": req.action,
            "query": req.query,
            "next_step": (
                "需要用户在「" + req.entry + "」或对话卡片中登录 " + req.site_name +
                "；登录完成后由用户点击「已登录，继续搜索」重新发起，不要编造搜索结果，也不要自动重试。"
            ),
        }
    }
    body = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    return (
        "login_required：需要先登录 " + req.site_name + " 才能继续「" + req.action +
        "」，本次未返回任何搜索结果，禁止编造结果。\n" + body
    )
