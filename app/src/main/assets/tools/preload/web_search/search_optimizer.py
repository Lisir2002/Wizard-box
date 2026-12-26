#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""网页搜索结果的查询规划、URL 规范化、去重、融合排序与来源区分。

移植自 Kotlin ``WebSearchOptimizer``，只使用 Python 3 标准库，不访问网络。
这一层不处理搜索结果抓取，只处理已经取回的结果，方便单元测试，也避免把搜索排序
完全交给单一搜索引擎。
"""

import re
import time
from dataclasses import dataclass, field
from datetime import date, datetime, timezone
from email.utils import parsedate_to_datetime
from urllib.parse import quote_plus, urlsplit

from search_support import WebSearchHit

TRACKING_PARAMS = {
    "gclid", "fbclid", "msclkid", "yclid", "mc_cid", "mc_eid", "igshid", "spm", "scm",
    "vd_source", "ref", "ref_src", "ref_url", "trk", "sourceid", "ocid",
}

CJK_RUN = re.compile(r"[\u4e00-\u9fff]+")
WORD = re.compile(r"[a-z0-9][a-z0-9_+#.-]*")
HOST = re.compile(r"^[a-z0-9][a-z0-9.-]*\.[a-z]{2,}$")
DATE_ONLY = re.compile(r"^\d{4}-\d{2}-\d{2}$")
MONTHS = {
    "jan": 1, "feb": 2, "mar": 3, "apr": 4, "may": 5, "jun": 6,
    "jul": 7, "aug": 8, "sep": 9, "oct": 10, "nov": 11, "dec": 12,
}

POSITIVE_SITE = re.compile(r"(?<!-)\bsite:", re.IGNORECASE)

_BING_LEADING_POLITE = re.compile(
    r"^(?:请问|请|麻烦|帮我|帮忙|我想知道|想了解一下|想了解|想查一下|想找|找一下|搜一下|搜索一下|搜索|查一下|给我|推荐一下)\s*"
)
_BING_LEADING_TIME = re.compile(
    r"^(?:(?:最近|近期|目前|当前|现在|如今|今年|去年|明年|20\d{2}年?)(?:\s+|(?=[\u4e00-\u9fff]))?)+"
)
_BING_QUESTION_TAIL = re.compile(
    r"(?:(?:有哪些|是什么|为什么|怎么样|怎么|如何|哪些|哪个|是否|吗|呢|？|\?)\s*)+$"
)
_BING_NATURAL_HINT = re.compile(r"适合|带孩子|带娃|去哪|哪里|有哪些|怎么|如何|可以|帮我|求推荐|想找|值得")
_BING_COMPACT_FILLER = re.compile(
    r"(?:适合|带孩子|带娃|去哪里|去哪|哪里|有哪些|怎么|如何|可以|比较好|好玩|值得关注|值得一看|值得推荐|值得|的|去)"
)
_BING_SCOPE_PREFIX = re.compile(r"^(?:国内|中国|中文|全球|国外|海外)(?=\s|[\u4e00-\u9fff])")
_BING_OPINION_PREFIX = re.compile(
    r"^(?:(?:非常|很|超|比较|特别|十分|极其|较为|最)?(?:火爆|热门|流行|受欢迎|值得关注|值得一看|值得推荐|值得|优质|优秀|不错|好|有趣)的?|"
    r"(?:火爆|热门|流行|受欢迎|值得关注|值得一看|值得推荐|值得|优质|优秀|不错|好|有趣)的)"
)
_BING_TRAILING_NOISE = re.compile(
    r"(?:[\s　]*(?:推荐一下|推荐|热门|排行榜|排行|榜单|排名|名单|合集|汇总|大全|精选|整理|盘点|有哪些|值得关注|值得一看|值得推荐|20\d{2}年?|年))+$"
)
_RECOMMEND_INTENT = re.compile(r"推荐|值得|热门|火爆|排行|榜单|排名|精选|合集|汇总|盘点|有哪些|关注")

_GITHUB_SITE = re.compile(r"(?i)\bsite:\S+")
_GITHUB_WORD = re.compile(r"(?i)\bgithub(?:\.com)?(?:\s*(?:上|的))?")
_GITHUB_OPEN_SOURCE = re.compile(r"开源的?")
_GITHUB_LEADING = re.compile(
    r"^(?:请|帮我|麻烦)?\s*(?:找一下|找找|找|搜索一下|搜索|搜一下|搜|查找|查一下|查|推荐|看看)(?:一些|几个|关于)?\s*"
)
_GITHUB_TRAILING = re.compile(
    r"\s*(?:相关|的)?\s*(?:开源)?\s*(?:项目|仓库|repo|repository)\s*$", re.IGNORECASE
)
_GITHUB_IN = re.compile(r"(?i)(^|\s)in:(name|description|readme|topics)(\s|$)")

_KEYWORD_LEADING = re.compile(
    r"^(?:请问|请帮我|帮我|麻烦|我想知道|想了解一下|想了解|想查一下|想找|找一下|搜索一下|对比一下|比较一下|分析一下|介绍一下)\s*"
)
_KEYWORD_TAIL = re.compile(
    r"(?:(?:有哪些|是什么|为什么|怎么样|怎么|如何|哪些|哪个|是否|吗|呢|？|\?)\s*)+$"
)
_KEYWORD_EN_LEADING = re.compile(
    r"(?i)^(?:how|what|why|when|where|which|who)\s+(?:(?:to|is|are|does|do|can)\s+)?"
)

_WHITESPACE = re.compile(r"\s+")
_QUERY_LIMIT = 200


@dataclass
class RankOptions:
    """搜索结果站点过滤与时效选项；默认值保持与旧行为兼容。"""

    objective: str = ""
    time_range: str = ""
    published_after: str = ""
    published_before: str = ""
    allowed_sites: list = field(default_factory=list)
    exclude_sites: list = field(default_factory=list)
    now_ms: int = field(default_factory=lambda: int(time.time() * 1000))
    """并行发出的其他查询（含改写后的短语变体），参与词面相关性评估。"""
    alternate_queries: list = field(default_factory=list)
    """最低词面覆盖率；大于 0 时，若存在达到门槛的结果则剔除只擦到停用词的噪声。"""
    min_term_coverage: float = 0.0
    """至少命中的不同查询词项数；配合 min_term_coverage 过滤只擦到“深圳”“小米”等单个常见词的结果。"""
    min_matched_terms: int = 0

    def __post_init__(self):
        # 与 Kotlin data class 不可变列表默认值保持一致：避免可变默认被共享。
        if self.allowed_sites is None:
            self.allowed_sites = []
        if self.exclude_sites is None:
            self.exclude_sites = []
        if self.alternate_queries is None:
            self.alternate_queries = []


def detect_engine(requested, query):
    """支持的搜索来源；auto 会按查询词判断是否走垂直搜索。"""
    mode = (requested or "").strip().lower()
    if mode in ("bing", "github", "douyin"):
        return mode
    if mode and mode != "auto":
        return mode
    lower = (query or "").lower()
    if "抖音" in lower or "douyin" in lower:
        return "douyin"
    if (
        "github" in lower
        or "开源" in lower
        or "repository" in lower
        or re.search(r"(^|\s)repo(\s|$)", lower)
    ):
        return "github"
    return "bing"


def build_github_query(raw):
    """把模型或用户输入整理成适合 GitHub 仓库搜索的关键词。"""
    text = re.sub(_GITHUB_SITE, " ", raw)
    text = re.sub(_GITHUB_WORD, " ", text)
    text = re.sub(_GITHUB_OPEN_SOURCE, " ", text)
    text = _WHITESPACE.sub(" ", text).strip()
    text = re.sub(_GITHUB_LEADING, "", text)
    text = re.sub(_GITHUB_TRAILING, "", text)
    text = text.strip("\"'“”，,。；;")
    return _WHITESPACE.sub(" ", text).strip()


def build_github_search_query(raw):
    """生成 GitHub 仓库搜索 q 参数；已包含 in: 限定时不重复追加。"""
    base = build_github_query(raw)
    if not base:
        return ""
    if re.search(_GITHUB_IN, base):
        return base
    return base + " in:name,description,readme"


def build_github_fallback_query(raw):
    """生成 GitHub 直连失败时用于 Bing 站内兜底的查询：清理后的关键词 + site:github.com。"""
    base = build_github_query(raw)
    if not base:
        return ""
    return apply_site(base, "github.com")


def build_douyin_mobile_search_url(raw, now_ms=None, width=412, height=915):
    """生成抖音移动端搜索页地址。

    reloadNavStart 用当前时间避免命中旧缓存；URLEncoder 对空格编码为 ``+``，
    与 Kotlin ``URLEncoder.encode`` 一致。
    """
    if now_ms is None:
        now_ms = int(time.time() * 1000)
    query = _WHITESPACE.sub(" ", raw or "").strip()
    params = [
        ("keyword", query),
        ("in_tfs", "SEO"),
        ("innerWidth", str(width)),
        ("innerHeight", str(height)),
        ("reloadNavStart", str(now_ms)),
        ("is_no_width_reload", "1"),
    ]
    return "https://so.douyin.com/s?" + "&".join(
        quote_plus(key) + "=" + quote_plus(value) for key, value in params
    )


def normalize_site(raw):
    """校验并去掉 site 参数里的协议、路径与空白（兼容旧的单域名参数）。"""
    value = (raw or "").strip().lower()
    if value.startswith("https://"):
        value = value[len("https://"):]
    if value.startswith("http://"):
        value = value[len("http://"):]
    value = value.split("/", 1)[0].split("?", 1)[0].split("#", 1)[0]
    if not value:
        return ""
    if not HOST.match(value):
        return None
    return value


def normalize_site_filter(raw):
    """校验现代搜索过滤项：允许 ``example.com`` 或 ``example.com/docs`` 这样的域名/路径前缀。"""
    value = (raw or "").strip().lower()
    if value.startswith("https://"):
        value = value[len("https://"):]
    if value.startswith("http://"):
        value = value[len("http://"):]
    value = value.split("?", 1)[0].split("#", 1)[0].strip("/")
    if not value:
        return ""
    host = value.split("/", 1)[0]
    if not HOST.match(host):
        return None
    path = value.split("/", 1)[1] if "/" in value else ""
    path = path.strip("/")
    if not path:
        return host
    if ".." in path or path.startswith("\\") or any(ch.isspace() or ch == "\\" for ch in path):
        return None
    return host + "/" + path


def apply_site(query, site):
    """把 site 条件写进查询；用户已经写了正向 site: 时不重复追加（排除用的 -site: 不算）。"""
    if not site or not site.strip():
        return query
    if POSITIVE_SITE.search(query or ""):
        return query
    return (query.strip() + " site:" + site).strip()


def apply_time_range(query, range):
    """把时间范围约束折算成查询提示词；精确筛选由本地时间过滤完成。"""
    hint = {
        "hour": "最近一小时",
        "day": "最近一天",
        "week": "最近一周",
        "month": "最近一个月",
        "year": "最近一年",
    }.get((range or "").strip().lower())
    if hint is None:
        return query
    return (query.strip() + " " + hint).strip()


def apply_site_filters(query, allowed_sites=None, exclude_sites=None):
    """把站点允许/排除条件转成引擎友好的查询提示。

    允许列表只有一个域名时追加 site:；多个域名写成括号 OR；排除列表追加 -site:。
    带路径的过滤项只做本地过滤，不强行拼进查询。
    """
    allowed_sites = allowed_sites or []
    exclude_sites = exclude_sites or []
    result = (query or "").strip()
    allowed_domains = []
    for item in allowed_sites:
        normalized = normalize_site_filter(item)
        if normalized is None:
            continue
        domain = normalized.split("/", 1)[0]
        if domain and domain not in allowed_domains:
            allowed_domains.append(domain)
    if allowed_domains and not POSITIVE_SITE.search(result):
        if len(allowed_domains) == 1:
            result = (result + " site:" + allowed_domains[0]).strip()
        else:
            joined = " OR ".join("site:" + domain for domain in allowed_domains)
            result = (result + " (" + joined + ")").strip()
    for excluded in exclude_sites:
        domain = normalize_site_filter(excluded)
        domain = domain.split("/", 1)[0] if domain else ""
        if not domain:
            continue
        operator = "-site:" + domain
        if operator.lower() not in result.lower():
            result = (result + " " + operator).strip()
    return result


def build_queries(raw, max_queries=3):
    """生成用于召回的查询列表。

    原查询始终保留；包含问号、分号、换行或多个逗号分句的复杂问题额外拆出最多 2 个子查询，
    简单查询不拆分，避免无意义放大请求量。
    """
    normalized = _WHITESPACE.sub(" ", raw or "").strip()
    if not normalized:
        return []
    result = [normalized]
    split_source = normalized
    pieces = []
    pieces.extend(re.split(r"[?？;；\n]+", split_source))
    if len(split_source) > 40:
        pieces.extend(re.split(r"[，,]", split_source))
    pieces.extend(re.split(r"\s+vs\.?\s+", split_source, flags=re.IGNORECASE))
    for piece in pieces:
        cleaned = piece.strip("\"'“”，,。.")
        if len(cleaned) >= 2 and cleaned != normalized:
            result.append(cleaned)
            if len(result) >= max_queries:
                break
    return result[:max_queries]


def _normalize_query_text(raw):
    return _WHITESPACE.sub(" ", raw or "").strip().strip("\"'“”").strip()


def _keyword_variant(raw):
    value = re.sub(_KEYWORD_LEADING, "", raw)
    value = re.sub(_KEYWORD_TAIL, "", value)
    value = re.sub(_KEYWORD_EN_LEADING, "", value)
    value = re.sub(r"\s*\?$", "", value)
    value = _WHITESPACE.sub(" ", value).strip()
    if 2 <= len(value) < len(raw):
        return value
    return ""


def plan_queries(query, additional_queries=None, depth="balanced"):
    """现代搜索工具的查询规划：支持模型显式给出的补充查询，未给出时按深度自动拆分。"""
    additional_queries = additional_queries or []
    original = _normalize_query_text(query)
    if not original:
        return []
    extras = []
    for item in additional_queries:
        normalized = _normalize_query_text(item)[:_QUERY_LIMIT]
        if normalized and normalized != original and normalized not in extras:
            extras.append(normalized)
    if extras:
        merged = [original] + extras
        dedup = []
        for item in merged:
            if item not in dedup:
                dedup.append(item)
        return dedup[:4]
    auto_max = {"fast": 1, "deep": 4}.get(depth.strip().lower(), 3)
    if auto_max == 1:
        return [original]
    result = list(build_queries(original, auto_max))
    if len(result) < auto_max:
        keyword = _keyword_variant(original)
        if keyword and keyword != original and keyword not in result:
            result.append(keyword)
    if len(result) < auto_max:
        compact = compact_natural_query(original)
        if compact and compact not in result:
            result.append(compact)
    return result[:auto_max]


def bing_friendly_query(raw):
    """把中文长问句改写成搜索引擎更容易召回的短语查询。"""
    normalized = _normalize_query_text(raw)
    if not normalized:
        return ""
    if not any(ord(ch) > 127 for ch in normalized):
        return ""
    if '"' in normalized or re.search(r"(?:^|\s)[a-z-]+:", normalized, re.IGNORECASE):
        return ""
    core = _BING_LEADING_TIME.sub("", normalized).strip()
    if not core:
        return ""
    scoped = _BING_SCOPE_PREFIX.sub("", core).strip()
    if len(scoped) >= 4:
        core = scoped
    core = _BING_OPINION_PREFIX.sub("", core).strip()
    core = _BING_TRAILING_NOISE.sub("", core)
    core = _WHITESPACE.sub(" ", core).strip()
    if len(core) < 2 or core == normalized:
        return ""
    intent = bool(_RECOMMEND_INTENT.search(normalized))
    quoted = intent and len(core) <= 16 and not any(ch.isspace() for ch in core)
    if quoted:
        return '"' + core + '" 推荐'
    if intent and not core.endswith("推荐"):
        return core + " 推荐"
    return core


def compact_natural_query(raw):
    """把“深圳周末适合带孩子去的公园”这类长口语压成“深圳周末公园”。"""
    normalized = _normalize_query_text(raw)
    if not normalized or not _BING_NATURAL_HINT.search(normalized):
        return ""
    core = _BING_LEADING_POLITE.sub("", normalized).strip()
    core = _BING_LEADING_TIME.sub("", core).strip()
    core = _BING_QUESTION_TAIL.sub("", core).strip()
    core = _BING_COMPACT_FILLER.sub("", core)
    core = _WHITESPACE.sub(" ", core).strip()
    if len(core) >= 2 and core != normalized:
        return core
    return ""


def bing_query_signature(query):
    """查询去重签名：只忽略引号差异，保留空格差异作为独立变体补充结果。"""
    return re.sub(r"[\"'“”]", "", (query or "").lower()).strip()


def expand_bing_queries(queries, max_queries=8):
    """为必应构建原始查询 + 短语化改写 + 口语长句压缩的请求列表，保持顺序并去重。"""
    result = []
    seen_signatures = set()

    def add(candidate):
        cleaned = _WHITESPACE.sub(" ", candidate or "").strip()
        if not cleaned or len(result) >= max_queries:
            return
        signature = bing_query_signature(cleaned)
        if signature and signature not in seen_signatures:
            seen_signatures.add(signature)
            result.append(cleaned)

    for query in queries:
        cleaned = _normalize_query_text(query)
        if not cleaned:
            continue
        add(cleaned)
        add(bing_friendly_query(cleaned))
        add(compact_natural_query(cleaned))
        if len(result) >= max_queries:
            break
    return result[:max_queries]


def build_bing_search_url(query, first=1):
    """必应搜索页地址：只带 q/setmkt/setlang，翻页时追加 first。绝不拼接 count。"""
    cleaned = _normalize_query_text(query)
    params = ["q=" + quote_plus(cleaned), "setmkt=zh-CN", "setlang=zh-CN"]
    if first > 1:
        params.append("first=" + str(first))
    return "https://www.bing.com/search?" + "&".join(params)


def bing_page_confidence(query, hits):
    """一页必应结果里最高的查询词项覆盖率，用来评估该候选查询的召回质量。"""
    if not hits:
        return 0.0
    return max((term_coverage(query, hit) for hit in hits), default=0.0)


def bing_query_quality_ok(query, hits):
    """粗判一次召回是否抓住查询重点，而不是只命中“小米”“深圳”这类常见词。"""
    terms = query_terms(query)
    if not hits or not terms:
        return False
    coverages = [term_coverage(query, hit) for hit in hits]
    best = max(coverages)
    if len(terms) <= 6:
        return best >= 0.6 and any(c >= 0.45 for c in coverages)
    return best >= 0.25 and sum(1 for c in coverages if c >= 0.15) >= 2


def canonical_url(raw):
    """统一 URL 形态用于去重：去片段、去追踪参数、排参数顺序、去末尾斜杠。"""
    trimmed = (raw or "").strip()
    try:
        parts = urlsplit(trimmed)
    except Exception:
        return trimmed
    scheme = (parts.scheme or "").lower()
    host = (parts.hostname or "").lower()
    if not scheme or not host:
        return trimmed
    port = parts.port
    port_str = ""
    if port is not None and not (
        (scheme == "http" and port == 80) or (scheme == "https" and port == 443)
    ):
        port_str = ":" + str(port)
    path = parts.path or "/"
    if len(path) > 1 and path.endswith("/"):
        path = path.rstrip("/")
    path = path or "/"
    query_parts = [p for p in (parts.query or "").split("&") if p.strip()]
    kept = []
    for part in query_parts:
        key = part.split("=", 1)[0].lower()
        if not key.startswith("utm_") and key not in TRACKING_PARAMS:
            kept.append(part)
    kept.sort()
    query = "&".join(kept)
    out = scheme + "://" + host + port_str + path
    if query:
        out += "?" + query
    return out


def domain_of(raw):
    """归组用的域名，去掉 www 前缀。"""
    try:
        host = (urlsplit((raw or "").strip()).hostname or "").lower()
    except Exception:
        host = ""
    return host[4:] if host.startswith("www.") else host


def matches_site_filter(url, filter):
    """判断 URL 是否命中站点过滤项；过滤项带路径时再要求路径前缀一致。"""
    normalized = normalize_site_filter(filter)
    if normalized is None:
        return False
    if not normalized:
        return False
    filter_host = normalized.split("/", 1)[0]
    if filter_host.startswith("www."):
        filter_host = filter_host[4:]
    host = domain_of(url)
    if not host:
        return False
    if host != filter_host and not host.endswith("." + filter_host):
        return False
    filter_path = normalized.split("/", 1)[1] if "/" in normalized else ""
    filter_path = filter_path.strip("/")
    if not filter_path:
        return True
    try:
        path = (urlsplit((url or "").strip()).path or "").strip("/")
    except Exception:
        path = ""
    return path.lower() == filter_path.lower() or path.lower().startswith(filter_path.lower() + "/")


def filter_hits_by_sites(hits, allowed_sites=None, exclude_sites=None):
    """依次应用允许列表与排除列表；允许列表为空表示不限制。"""
    allowed_sites = allowed_sites or []
    exclude_sites = exclude_sites or []
    allowed = [n for n in (normalize_site_filter(item) for item in allowed_sites) if n]
    excluded = [n for n in (normalize_site_filter(item) for item in exclude_sites) if n]
    kept = []
    for hit in hits:
        allowed_ok = not allowed or any(matches_site_filter(hit.url, item) for item in allowed)
        excluded_hit = any(matches_site_filter(hit.url, item) for item in excluded)
        if allowed_ok and not excluded_hit:
            kept.append(hit)
    return kept


def query_terms(query):
    """查询关键词：英文/数字词加中文二元组，用于轻量相关性打分。返回保持插入顺序的列表。"""
    lower = (query or "").lower()
    terms = []
    for match in WORD.finditer(lower):
        value = match.group(0).strip(".-")
        if len(value) >= 2 and value not in terms:
            terms.append(value)
    for run in CJK_RUN.finditer(lower):
        text = run.group(0)
        if len(text) == 1:
            if text not in terms:
                terms.append(text)
        else:
            for index in range(len(text) - 1):
                bigram = text[index:index + 2]
                if bigram not in terms:
                    terms.append(bigram)
    return terms


def term_coverage(query, hit):
    """命中的独立词项占查询词项的比例，用来区分“真的相关”和只擦到一个停用词的噪声。"""
    terms = query_terms(query)
    if not terms:
        return 0.0
    text = (hit.title + " " + hit.snippet + " " + hit.url).lower()
    matched = sum(1 for term in terms if term in text)
    return matched / len(terms)


def matched_term_count(query, hit):
    """命中不同查询词项的个数；与覆盖率一起用来过滤只擦到一个常见词的结果。"""
    terms = query_terms(query)
    if not terms:
        return 0
    text = (hit.title + " " + hit.snippet + " " + hit.url).lower()
    return sum(1 for term in terms if term in text)


def topicality(query, hits):
    """取前几条里最高的查询词项覆盖率，用来判断某次发动机召回是否正常。"""
    if not hits:
        return 0.0
    return max((term_coverage(query, hit) for hit in hits[:5]), default=0.0)


def _lexical_score(query, hit):
    terms = query_terms(query)
    if not terms:
        return 0.0
    title = hit.title.lower()
    body = (hit.snippet + " " + hit.url).lower()
    title_hits = 0
    body_hits = 0
    for term in terms:
        if term in title:
            title_hits += 1
        if term in body:
            body_hits += 1
    normalized_query = _WHITESPACE.sub(" ", query or "").strip().lower()
    exact_title = 0.2 if normalized_query and normalized_query in title else 0.0
    return (title_hits * 2.0 + body_hits * 0.6) / (len(terms) * 2.6) + exact_title


def _authority_boost(url):
    value = (url or "").lower()
    domain = domain_of(value)
    score = 0.05 if value.startswith("https://") else 0.0
    if (
        domain.startswith("docs.")
        or domain.startswith("developer.")
        or domain.startswith("learn.")
        or domain in ("github.com", "wikipedia.org", "arxiv.org")
        or domain.endswith(".gov")
        or domain.endswith(".edu")
        or domain.endswith(".org")
    ):
        score += 0.12
    return score


def parse_date_only_start(raw):
    """解析 YYYY-MM-DD 为 UTC 当日 00:00 毫秒；非法或不存在日期返回 None。"""
    value = (raw or "").strip()
    if not DATE_ONLY.match(value):
        return None
    try:
        parsed = date.fromisoformat(value)
        return int(datetime(parsed.year, parsed.month, parsed.day, tzinfo=timezone.utc).timestamp() * 1000)
    except ValueError:
        return None


def _parse_instant_ms(value):
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=timezone.utc)
        return int(parsed.timestamp() * 1000)
    except ValueError:
        return None


def _parse_rfc1123_ms(value):
    try:
        parsed = parsedate_to_datetime(value)
        if parsed is None:
            return None
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=timezone.utc)
        return int(parsed.timestamp() * 1000)
    except (ValueError, TypeError):
        return None


_RFC_LIKE = re.compile(
    r"\b(\d{1,2})\s+([A-Za-z]{3})\s+(\d{4})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?\s*(GMT|UTC|\+0000)?",
    re.IGNORECASE,
)

_DATETIME_PATTERNS = [
    "%Y-%m-%d %H:%M:%S",
    "%Y/%m/%d %H:%M:%S",
    "%Y-%m-%d %H:%M",
    "%Y/%m/%d %H:%M",
]


def parse_published_ms(raw):
    """解析 RSS / ISO / 常见网页日期为毫秒时间戳；无法识别返回 None。"""
    value = (raw or "").strip()
    if not value:
        return None
    if DATE_ONLY.match(value):
        return parse_date_only_start(value)
    instant = _parse_instant_ms(value)
    if instant is not None:
        return instant
    offset = _parse_instant_ms(value)
    if offset is not None:
        return offset
    rfc1123 = _parse_rfc1123_ms(value)
    if rfc1123 is not None:
        return rfc1123
    rfc_like = _RFC_LIKE.search(value)
    if rfc_like:
        month = MONTHS.get(rfc_like.group(2).lower())
        if month is None:
            return None
        try:
            day = int(rfc_like.group(1))
            year = int(rfc_like.group(3))
            hour = int(rfc_like.group(4))
            minute = int(rfc_like.group(5))
            second = int(rfc_like.group(6) or "0")
            parsed = datetime(year, month, day, hour, minute, second, tzinfo=timezone.utc)
            return int(parsed.timestamp() * 1000)
        except ValueError:
            return None
    for pattern in _DATETIME_PATTERNS:
        try:
            parsed = datetime.strptime(value, pattern).replace(tzinfo=timezone.utc)
            return int(parsed.timestamp() * 1000)
        except ValueError:
            continue
    try:
        parsed = date.fromisoformat(value)
        return int(datetime(parsed.year, parsed.month, parsed.day, tzinfo=timezone.utc).timestamp() * 1000)
    except ValueError:
        return None


def format_published(raw):
    """把抓到的发布时间统一成 YYYY-MM-DD，便于模型快速判断时效。"""
    ms = parse_published_ms(raw)
    if ms is None:
        return (raw or "").strip()[:40]
    return datetime.fromtimestamp(ms / 1000, tz=timezone.utc).strftime("%Y-%m-%d")


def query_bounds(options):
    start = None
    end = None
    now = options.now_ms
    range = options.time_range.strip().lower()
    hour_ms = 60 * 60 * 1000
    day_ms = 24 * hour_ms
    window_start = {
        "hour": now - hour_ms,
        "day": now - day_ms,
        "week": now - 7 * day_ms,
        "month": now - 30 * day_ms,
        "year": now - 365 * day_ms,
    }.get(range)
    if window_start is not None:
        start = window_start
    after = parse_date_only_start(options.published_after)
    if after is not None:
        start = after if start is None else max(start, after)
    before = parse_date_only_start(options.published_before)
    if before is not None:
        before_end = before + 24 * 60 * 60 * 1000 - 1
        end = before_end if end is None else min(end, before_end)
    return start, end


def freshness_score(ms, options, start, end):
    if ms is None:
        return 0.0
    range = options.time_range.strip().lower()
    hour_ms = 60 * 60 * 1000
    day_ms = 24 * hour_ms
    window_start = {
        "hour": options.now_ms - hour_ms,
        "day": options.now_ms - day_ms,
        "week": options.now_ms - 7 * day_ms,
        "month": options.now_ms - 30 * day_ms,
        "year": options.now_ms - 365 * day_ms,
    }.get(range)
    if window_start is not None:
        span = max(options.now_ms - window_start, 1)
        age = max(options.now_ms - ms, 0)
        ratio = min(max(age / span, 0.0), 1.0)
        return 0.45 * (1.0 - ratio)
    if start is not None or end is not None:
        return 0.25
    return 0.0


def rank(query, result_lists, limit, max_per_domain=2, options=None):
    """跨查询/跨来源融合排序。

    同一规范化 URL 只保留一条，命中多个列表时累加 RRF 分数并合并摘要；
    再叠加查询词/研究目标匹配、发布时间时效与来源质量，按域名多样性吐出结果。
    """
    if limit <= 0:
        return []
    if options is None:
        options = RankOptions()
    start_ms, end_ms = query_bounds(options)

    class Acc:
        def __init__(self, hit):
            self.hit = hit
            self.rrf = 0.0
            self.published = hit.published
            self.published_ms = None
            self.snippets = []
            self.sources = []

    by_url = {}
    filtered_lists = [
        filter_hits_by_sites(it, options.allowed_sites, options.exclude_sites)
        for it in result_lists
    ]
    for listed in filtered_lists:
        for rank, hit in enumerate(listed):
            published_ms = parse_published_ms(hit.published)
            if published_ms is not None:
                if start_ms is not None and published_ms < start_ms:
                    continue
                if end_ms is not None and published_ms > end_ms:
                    continue
            key = canonical_url(hit.url)
            acc = by_url.get(key)
            if acc is None:
                acc = Acc(hit)
                by_url[key] = acc
            acc.rrf += 1.0 / (60.0 + rank + 1.0)
            if hit.snippet.strip() and hit.snippet not in acc.snippets:
                acc.snippets.append(hit.snippet)
            if hit.source.strip():
                acc.sources.append(hit.source)
            if acc.published_ms is None and published_ms is not None:
                acc.published_ms = published_ms
                acc.published = format_published(hit.published)
            elif not acc.published.strip() and hit.published.strip():
                acc.published = format_published(hit.published)

    objective = options.objective.strip()
    relevance_queries = []
    for item in [query] + options.alternate_queries:
        trimmed = item.strip()
        if trimmed and trimmed not in relevance_queries:
            relevance_queries.append(trimmed)

    scored = []
    for acc in by_url.values():
        snippet = " … ".join(acc.snippets)
        snippet = snippet if snippet.strip() else acc.hit.snippet
        base = acc.hit.copy(
            snippet=snippet[:400],
            source="/".join(acc.sources),
            published=format_published(acc.published) if acc.published.strip() else acc.published,
        )
        lexical = max((_lexical_score(it, base) for it in relevance_queries), default=0.0)
        coverage = 0.0
        matched = 0
        for candidate in relevance_queries:
            candidate_coverage = term_coverage(candidate, base)
            candidate_matched = matched_term_count(candidate, base)
            if candidate_coverage > coverage or (
                candidate_coverage == coverage and candidate_matched > matched
            ):
                coverage = candidate_coverage
                matched = candidate_matched
        score = (
            acc.rrf * 5.0
            + lexical * 1.6
            + (_lexical_score(objective, base) * 0.25 if objective else 0.0)
            + freshness_score(acc.published_ms, options, start_ms, end_ms) * 0.25
            + _authority_boost(base.url) * 0.35
        )
        scored.append((base.copy(score=score), score, coverage, matched))

    scored.sort(key=lambda item: (-item[1], -len(item[0].title)))

    filter_active = options.min_term_coverage > 0.0 or options.min_matched_terms > 0
    if filter_active:
        passing = [
            item for item in scored
            if item[2] >= options.min_term_coverage and item[3] >= options.min_matched_terms
        ]
    else:
        passing = scored
    relevant = passing if passing else scored

    selected = []
    domain_counts = {}
    overflow = []
    for item in relevant:
        hit = item[0]
        domain = domain_of(hit.url)
        used = domain_counts.get(domain, 0)
        if domain and used >= max_per_domain:
            overflow.append(hit)
        else:
            selected.append(hit)
            if domain:
                domain_counts[domain] = used + 1
        if len(selected) >= limit:
            break
    if len(selected) < limit:
        for hit in overflow:
            if len(selected) >= limit:
                break
            selected.append(hit)
    return selected[:limit]
