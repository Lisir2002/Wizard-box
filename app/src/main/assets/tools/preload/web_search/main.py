#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""web_search：容器原生网页搜索（Python 3 标准库实现）。

完整移植 Kotlin WebSearchHost / WebSearchOptimizer / WebSearchParser /
GithubSearchPlanner/Parser/Optimizer / WebSearchFormatter / WebPageExtractor /
SearchFailureClassifier / WebLoginGate 逻辑：
- 参数校验与规划：query/objective/queries/site/allowed_sites/exclude_sites/
  time_range/published_after/published_before/depth/limit/fetch_top/max_chars/
  engine/github_type；
- 引擎路由：auto 按查询自动选择 github / douyin / bing；
- Bing：预热首页 Cookie、串行请求节流、移动 HTML 解析、查询改写/压缩、
  候选评估与 first 翻页、本地词面/目标/时效/来源重排、站点与时间过滤；
- GitHub：repositories/users/code/repo 与 auto 规划，REST + 网页 SSR +
  Bing 站内兜底；代码搜索读取宿主 0600 网景 Cookie 文件并失败关闭，
  未登录/失效返回与 WebLoginGate 完全一致的 login_required 输出与卡片 artifact；
- 抖音：移动端搜索页落盘到 /root/.cache/wizard-search 再完整读取解析，二次正则兜底与 Bing 兜底；
- 结果预算与编号证据格式、top 页面并发抓取摘录、16KB 结果缓存；
- 网络复用公网地址校验 + 固定 IP DoH（A/AAAA，失败关闭）+ curl --resolve +
  逐跳重定向校验（最多 5 跳）+ 超时/大小限制，Cookie 仅通过文件参数传递。
"""

import concurrent.futures
import dataclasses
import hashlib
import json
import os
import re
import sys
import threading
import time
from dataclasses import dataclass
from urllib.parse import quote_plus

from http_transport import (
    CURL,
    FetchFailure,
    SEARCH_CACHE_DIR as TRANSPORT_CACHE_DIR,
    download_public_page,
    fetch_public_text_retry,
)
import http_transport
import web_login_state
from search_support import (
    EMPTY_RESULT,
    WebSearchHit,
    classify_search_failure,
    describe_search_failure,
    format_hits,
    login_artifact,
    login_output,
)
from search_optimizer import (
    RankOptions,
    apply_site_filters,
    bing_page_confidence,
    bing_query_quality_ok,
    build_douyin_mobile_search_url,
    build_github_fallback_query,
    build_github_search_query,
    build_queries,
    canonical_url,
    detect_engine,
    domain_of,
    expand_bing_queries,
    filter_hits_by_sites,
    normalize_site,
    normalize_site_filter,
    parse_date_only_start,
    parse_published_ms,
    plan_queries,
    rank,
)
from search_parser import (
    parse_bing_html,
    parse_douyin_html,
    parse_douyin_mobile_html,
)
from github_search import (
    GITHUB_SEARCH_TYPES,
    parse_code_search_html,
    parse_repository_html_page,
    parse_repository_profile_api,
    parse_repository_search_api,
    parse_repository_search_html,
    parse_user_profile_api,
    parse_user_search_api,
    parse_user_search_html,
    plan_github_search,
    rank_code,
    rank_repositories,
    rank_users,
    is_github_sign_in_page,
)
import page_extract

SEARCH_CACHE_LIMIT = 16_000
BING_HOME_WARM_URL = "https://www.bing.com/?setlang=zh-CN&cc=CN"
BING_MOBILE_SAFARI_UA = (
    "Mozilla/5.0 (iPhone; CPU iPhone OS 17_6 like Mac OS X) AppleWebKit/605.1.15 "
    "(KHTML, like Gecko) Version/17.6 Mobile/15E148 Safari/604.1"
)
BROWSER_USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
)
BING_WARM_TTL_MS = 30 * 60 * 1000
BING_WARM_RETRY_MS = 30 * 1000
BING_PAGE_STEP = 5
BING_PAGE_RESULT_LIMIT = 20
BING_TARGET_SLACK = 5
BING_REQUEST_INTERVAL_MS = 350
MIN_BING_TERM_COVERAGE = 0.12
MIN_BING_MATCHED_TERMS = 2
SEARCH_TOTAL_BUDGET_SEC = 285.0
ALL_SEARCH_PROVIDERS = ("bing", "github", "douyin")

# 这些路径在真实容器中位于 /root/.cache；单测会替换为临时目录
SEARCH_CACHE_DIR = "/root/.cache/wizard-search"
BING_COOKIE_JAR = SEARCH_CACHE_DIR + "/bing.cookies"

_bing_warm_lock = threading.Lock()
_bing_request_lock = threading.Lock()
_bing_warmed_at = 0
_bing_warm_failed_at = 0
_bing_last_request_at = 0


@dataclass
class Outcome:
    output: str
    is_error: bool = False
    artifact: str = ""


@dataclass
class SearchRequest:
    provider: str
    query: str
    objective: str
    queries: list
    count: int
    top_pages: int
    depth: str
    max_chars: int
    time_range: str
    published_after: str
    published_before: str
    allowed_sites: list
    exclude_sites: list
    rank_options: object
    github_type: str = "auto"
    deadline: float = 0.0


@dataclass
class BingRequestPlan:
    eval_candidates: int
    max_requests: int


@dataclass
class BingCollection:
    hits: list
    executed_queries: list
    request_count: int
    last_error: object


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def opt_string(value):
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    if value is True:
        return "true"
    if value is False:
        return "false"
    if isinstance(value, (int, float)):
        return str(value)
    return ""


def opt_int(value, default):
    if isinstance(value, bool) or value is None:
        return default
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value)
    if isinstance(value, str):
        text = value.strip()
        try:
            return int(text, 10)
        except ValueError:
            try:
                return int(float(text))
            except ValueError:
                return default
    return default


def string_list(args, key):
    value = args.get(key)
    if not isinstance(value, list):
        return []
    out = []
    for item in value:
        text = opt_string(item).strip()
        if text:
            out.append(text)
    return out


def encode_uri(value):
    # 对齐 Java URLEncoder.encode(value, "UTF-8")
    return quote_plus(value, safe="*")


def _utf16_len(text):
    return len(text.encode("utf-16-le", errors="surrogatepass")) // 2


def _take_utf16(text, limit):
    if _utf16_len(text) <= limit:
        return text
    out = []
    used = 0
    for ch in text:
        units = 2 if ord(ch) > 0xFFFF else 1
        if used + units > limit:
            break
        out.append(ch)
        used += units
    return "".join(out)


def _copy_rank_options(options, **changes):
    if dataclasses.is_dataclass(options):
        return dataclasses.replace(options, **changes)
    values = dict(getattr(options, "__dict__", {}))
    values.update(changes)
    return RankOptions(**values)


def resolve_search_provider(requested_raw, text):
    requested = (requested_raw or "").strip().lower() or "auto"
    if requested != "auto":
        return requested
    vertical = detect_engine("auto", text)
    if vertical in ("github", "douyin"):
        return vertical
    return "bing"


def candidate_limit(req):
    if req.depth == "fast":
        return max(5, min(20, req.count * 2))
    if req.depth == "deep":
        return max(5, min(30, req.count * 4))
    return max(5, min(24, req.count * 3))


def query_note(req):
    if len(req.queries) > 1:
        joined = " | ".join(req.queries)[:240]
        return "（查询 %d 组：%s）" % (len(req.queries), joined)
    return ""


def filter_note(req):
    parts = []
    if req.allowed_sites:
        parts.append("仅限 " + ", ".join(req.allowed_sites))
    if req.exclude_sites:
        parts.append("排除 " + ", ".join(req.exclude_sites))
    if req.time_range:
        parts.append("时效 " + req.time_range)
    if req.published_after or req.published_before:
        parts.append(
            "发布时间 " + (req.published_after or "不限") + " ~ " + (req.published_before or "不限")
        )
    return "" if not parts else "（过滤：" + "；".join(parts) + "）"


def filter_hints(req):
    parts = []
    if req.allowed_sites:
        parts.append("允许站点：" + ", ".join(req.allowed_sites))
    if req.exclude_sites:
        parts.append("排除站点：" + ", ".join(req.exclude_sites))
    if req.time_range:
        parts.append("时效：" + req.time_range)
    if req.published_after or req.published_before:
        parts.append(
            "发布时间：" + (req.published_after or "不限") + " ~ " + (req.published_before or "不限")
        )
    return "" if not parts else "；当前过滤条件 — " + "；".join(parts)


def render_search_output(header, hits, excerpts, req):
    head = header.rstrip()
    body_budget = max(600, req.max_chars - len(head) - 2)
    body = format_hits(hits, excerpts, body_budget)
    return Outcome(head if not body.strip() else head + "\n\n" + body)


def failure_code(signals):
    if not signals:
        return EMPTY_RESULT
    return classify_search_failure(signals)


def _now_ms():
    return int(time.time() * 1000)


def _search_cache_path(key):
    return os.path.join(SEARCH_CACHE_DIR, key + ".txt")


def search_cache_key(parts):
    raw = "\u001f".join(parts)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def read_search_cache(key, ttl_seconds):
    path = _search_cache_path(key)
    try:
        mtime = os.path.getmtime(path)
        age = time.time() - mtime
        if age < 0 or age > ttl_seconds:
            return None
        with open(path, "r", encoding="utf-8", errors="replace") as handle:
            text = handle.read().rstrip()
        return text if text.strip() else None
    except OSError:
        return None


def write_search_cache(key, text):
    try:
        os.makedirs(SEARCH_CACHE_DIR, exist_ok=True)
        path = _search_cache_path(key)
        tmp = path + ".tmp.%d" % os.getpid()
        with open(tmp, "w", encoding="utf-8") as handle:
            handle.write(_take_utf16(text, SEARCH_CACHE_LIMIT))
        os.replace(tmp, path)
    except OSError:
        return


# ---------------------------------------------------------------------------
# Bing 通道
# ---------------------------------------------------------------------------

def bing_request_plan(depth):
    if depth == "fast":
        return BingRequestPlan(1, 1)
    if depth == "deep":
        return BingRequestPlan(3, 6)
    return BingRequestPlan(2, 4)


def ensure_bing_warmed(deadline):
    global _bing_warmed_at, _bing_warm_failed_at
    now = _now_ms()
    if _bing_warmed_at > 0 and now - _bing_warmed_at < BING_WARM_TTL_MS:
        return
    if _bing_warm_failed_at > 0 and now - _bing_warm_failed_at < BING_WARM_RETRY_MS:
        return
    with _bing_warm_lock:
        now = _now_ms()
        if _bing_warmed_at > 0 and now - _bing_warmed_at < BING_WARM_TTL_MS:
            return
        if _bing_warm_failed_at > 0 and now - _bing_warm_failed_at < BING_WARM_RETRY_MS:
            return
        headers = {
            "User-Agent": BING_MOBILE_SAFARI_UA,
            "Accept": "text/html,application/xhtml+xml",
            "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        }
        try:
            page = fetch_public_text_retry(
                BING_HOME_WARM_URL, headers, attempts=1, cookie_jar=BING_COOKIE_JAR, deadline=deadline
            )
            if page.strip():
                _bing_warmed_at = _now_ms()
            else:
                _bing_warm_failed_at = _now_ms()
        except Exception:
            _bing_warm_failed_at = _now_ms()


def fetch_bing_html_page(query, first, limit, deadline):
    ensure_bing_warmed(deadline)
    headers = {
        "User-Agent": BING_MOBILE_SAFARI_UA,
        "Accept": "text/html,application/xhtml+xml",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
    }
    from search_optimizer import build_bing_search_url
    html = fetch_public_text_retry(
        build_bing_search_url(query, first), headers, attempts=2,
        cookie_jar=BING_COOKIE_JAR, deadline=deadline,
    )
    return parse_bing_html(html, limit)


def collect_bing_hits(queries, candidate_target, plan, deadline):
    global _bing_last_request_at
    raw_target = candidate_target + BING_TARGET_SLACK
    seen = set()
    merged = []
    executed = []
    requests = 0
    last_error = None

    def fetch_page(query, first):
        nonlocal requests, last_error
        global _bing_last_request_at
        if query not in executed:
            executed.append(query)
        requests += 1
        with _bing_request_lock:
            wait = BING_REQUEST_INTERVAL_MS - (_now_ms() - _bing_last_request_at)
            if _bing_last_request_at > 0 and wait > 0:
                time.sleep(wait / 1000.0)
            try:
                page = fetch_bing_html_page(query, first, BING_PAGE_RESULT_LIMIT, deadline)
            except Exception as exc:
                last_error = exc
                return None
            finally:
                _bing_last_request_at = _now_ms()
        for hit in page:
            key = canonical_url(hit.url)
            if key not in seen:
                seen.add(key)
                merged.append(hit)
        return page

    good_queries = []
    candidates = queries[:plan.eval_candidates]
    for index, query in enumerate(candidates):
        if requests >= plan.max_requests:
            break
        page = fetch_page(query, 1)
        if page is None:
            continue
        if page and bing_query_quality_ok(query, page):
            good_queries.append((bing_page_confidence(query, page), index))

    if good_queries:
        good_queries.sort(key=lambda item: (-item[0], item[1]))
        ordered = [candidates[idx] for _, idx in good_queries]
        for lead in ordered:
            if requests >= plan.max_requests or len(seen) >= raw_target:
                break
            pages_done = 1
            while requests < plan.max_requests and len(seen) < raw_target:
                first = 1 + pages_done * BING_PAGE_STEP
                before = len(seen)
                page = fetch_page(lead, first)
                if page is None:
                    break
                pages_done += 1
                if not page or len(seen) == before:
                    break
    return BingCollection(merged, executed, requests, last_error)


def bing_search(query, limit, depth="balanced", deadline=None):
    if deadline is None:
        deadline = time.monotonic() + SEARCH_TOTAL_BUDGET_SEC
    return collect_bing_hits([query], limit, bing_request_plan(depth), deadline).hits


def search_bing(req):
    expanded = expand_bing_queries(req.queries)
    queries = []
    for item in expanded:
        applied = apply_site_filters(item, req.allowed_sites, req.exclude_sites)
        if applied not in queries:
            queries.append(applied)
    if not queries:
        return Outcome("搜索关键词不能为空", True)
    collection = collect_bing_hits(queries, candidate_limit(req), bing_request_plan(req.depth), req.deadline)
    if not collection.hits and collection.last_error is not None:
        detail = str(collection.last_error) or "未知原因"
        return Outcome(
            "必应搜索失败：" + detail + "；可以稍后重试，或改用 github / douyin 引擎。", True
        )
    rank_options = _copy_rank_options(
        req.rank_options,
        alternate_queries=expanded,
        min_term_coverage=MIN_BING_TERM_COVERAGE,
        min_matched_terms=MIN_BING_MATCHED_TERMS,
    )
    hits = rank(req.query, [collection.hits], req.count, options=rank_options)
    if not hits:
        detail = filter_hints(req)
        return Outcome(
            "在必应搜索没有找到「" + req.query + "」的相关结果" + detail +
            "。可以换个关键词、放宽站点/时间过滤或稍后重试。"
        )
    excerpts = fetch_excerpts(hits, req)
    header = (
        "必应搜索「" + req.query + "」" + query_note(req) + filter_note(req) +
        "共 " + str(len(hits)) + " 条结果（深度 " + req.depth + "，已去重并重排）："
    )
    return render_search_output(header, hits, excerpts, req)


# ---------------------------------------------------------------------------
# GitHub 通道
# ---------------------------------------------------------------------------

def github_html_headers():
    return {
        "User-Agent": BROWSER_USER_AGENT,
        "Accept": "text/html,application/xhtml+xml",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        "Referer": "https://github.com/",
    }


def github_api_headers(accept="application/vnd.github+json"):
    return {
        "Accept": accept,
        "User-Agent": BROWSER_USER_AGENT,
        "X-GitHub-Api-Version": "2022-11-28",
    }


def github_fetch_retry(url, headers, attempts, req, cookie_jar=None):
    return fetch_public_text_retry(
        url, headers, attempts=attempts, cookie_jar=cookie_jar, deadline=req.deadline
    )


def _github_login_outcome(requirement):
    return Outcome(login_output(requirement), False, login_artifact(requirement))


def github_required_outcome(req):
    state, _detail = web_login_state.github_login_state()
    if state == "logged_in":
        requirement = web_login_state.make_requirement("session_cookie_missing", req.query, req.github_type or "code")
    else:
        requirement = web_login_state.requirement_for_state(state, req.query, req.github_type or "code")
    return _github_login_outcome(requirement)


def prepare_logged_in_jar_if_any():
    return web_login_state.logged_in_cookie_path()


def time_range_cutoff_ms(range_value, now_ms):
    lower = (range_value or "").lower()
    if lower == "hour":
        return now_ms - 3_600_000
    if lower == "day":
        return now_ms - 86_400_000
    if lower == "week":
        return now_ms - 7 * 86_400_000
    if lower == "month":
        return now_ms - 30 * 86_400_000
    if lower == "year":
        return now_ms - 365 * 86_400_000
    return None


def filter_github_hits(hits, req):
    if not hits:
        return hits
    result = list(hits)
    if req.allowed_sites or req.exclude_sites:
        result = filter_hits_by_sites(result, req.allowed_sites, req.exclude_sites)
    now = _now_ms()
    if req.published_after.strip():
        after_ms = parse_date_only_start(req.published_after)
    elif req.time_range.strip():
        after_ms = time_range_cutoff_ms(req.time_range, now)
    else:
        after_ms = None
    before_ms = None
    if req.published_before.strip():
        start = parse_date_only_start(req.published_before)
        if start is not None:
            before_ms = start + 86_400_000 - 1
    if after_ms is not None or before_ms is not None:
        filtered = []
        for hit in result:
            published = parse_published_ms(hit.published)
            if published is None:
                filtered.append(hit)
                continue
            if after_ms is not None and published < after_ms:
                continue
            if before_ms is not None and published > before_ms:
                continue
            filtered.append(hit)
        result = filtered
    return result


def is_github_result(url):
    domain = domain_of(url)
    return domain == "github.com" or domain.endswith(".github.com")


def github_bing_fallback(req, fallback_query, headline, limit):
    if not fallback_query.strip():
        return None
    try:
        raw = bing_search(fallback_query, limit, req.depth, req.deadline)
        github_only = [hit for hit in raw if is_github_result(hit.url)]
        fallback_hits = rank(
            req.query, [github_only], req.count, max_per_domain=req.count, options=req.rank_options
        )
        if not fallback_hits:
            return None
        excerpts = fetch_excerpts(fallback_hits, req)
        header = (
            headline + "「" + req.query + "」" + filter_note(req) + "共 " + str(len(fallback_hits)) +
            " 条结果（通道：Bing 站内兜底；来源：Bing 网页搜索，非 GitHub 原生结果，仅作降级参考）："
        )
        return render_search_output(header, fallback_hits, excerpts, req)
    except Exception:
        return None


def search_github(req):
    intent = plan_github_search(req.query, req.github_type)
    if intent.type != "repo" and not intent.query.strip():
        return Outcome(
            "GitHub 搜索需要具体的项目名、技术栈或功能关键词，不能只填写 GitHub 或开源项目。"
            "请在 query 中补充关键词，例如「个人主页 新拟态」。",
            True,
        )
    if intent.type == "repo":
        return search_github_repo(req, intent)
    if intent.type == "users":
        return search_github_users(req, intent)
    if intent.type == "code":
        return search_github_code(req, intent)
    return search_github_repositories(req, intent)


def _error_detail(exc):
    text = str(exc)
    return text if text.strip() else exc.__class__.__name__


def search_github_repositories(req, intent):
    text = req.query
    limit = candidate_limit(req)
    query = build_github_search_query(intent.query)
    if not query.strip():
        return Outcome(
            "GitHub 搜索需要具体的项目名、技术栈或功能关键词，不能只填写 GitHub 或开源项目。"
            "请在 query 中补充关键词，例如「个人主页 新拟态」。",
            True,
        )
    failures = []
    signals = []
    candidates = []
    channel = ""
    api_url = (
        "https://api.github.com/search/repositories?q=" + encode_uri(query) +
        "&per_page=" + str(max(1, min(50, limit))) +
        ("&sort=stars&order=desc" if intent.force_stars else "")
    )
    try:
        body = github_fetch_retry(api_url, github_api_headers(), 2, req)
        parsed = parse_repository_search_api(body, limit)
        if parsed.parsed:
            candidates = parsed.items
            channel = "GitHub REST API /search/repositories"
        else:
            detail = parsed.error or "解析失败"
            failures.append("REST API：" + detail)
            signals.append(detail)
    except Exception as exc:
        detail = _error_detail(exc)
        failures.append("REST API：" + detail)
        signals.append(detail)

    if not candidates:
        try:
            jar = prepare_logged_in_jar_if_any()
            html_url = (
                "https://github.com/search?q=" + encode_uri(query) + "&type=repositories" +
                ("&s=stars&o=desc" if intent.force_stars else "")
            )
            html = github_fetch_retry(html_url, github_html_headers(), 2, req, cookie_jar=jar)
            web_candidates = parse_repository_search_html(html, limit)
            if web_candidates:
                candidates = web_candidates
                channel = "GitHub 网页搜索（SSR 兜底）"
            else:
                failures.append("网页搜索：未解析到仓库结果")
                signals.append("网页搜索未解析到结果")
        except Exception as exc:
            detail = _error_detail(exc)
            failures.append("网页搜索：" + detail)
            signals.append(detail)

    if candidates:
        ranked = rank_repositories(
            query=intent.query, candidates=candidates, limit=limit,
            force_stars=intent.force_stars, now_ms=_now_ms(),
        )
        hits = filter_github_hits(ranked, req)
        if hits:
            order_note = "按 stars 降序" if intent.force_stars else "按 GitHub 相关度 + 本地词面/stars/更新时间重排"
            if intent.query != text.strip():
                query_part = "（检索词：" + intent.query + "；匹配仓库名称、描述和 README）"
            else:
                query_part = "（匹配仓库名称、描述和 README）"
            excerpts = fetch_excerpts(hits, req)
            header = (
                "GitHub 仓库搜索「" + text + "」" + query_part + filter_note(req) +
                "共 " + str(len(hits)) + " 条结果（来源：" + channel + "；" + order_note +
                "；深度 " + req.depth + "，已去重）："
            )
            return render_search_output(header, hits, excerpts, req)

    code = failure_code(signals)
    if failures:
        headline = "GitHub 仓库搜索直连通道不可用 [" + code + "]，已自动改用 Bing 站内检索（来源：Bing）"
    else:
        headline = "GitHub 仓库搜索没有匹配结果 [" + EMPTY_RESULT + "]，已自动改用 Bing 站内检索（来源：Bing）"
    fallback = github_bing_fallback(
        req, build_github_fallback_query(text), headline, limit
    )
    if fallback is not None:
        return fallback
    if failures:
        detail = "；".join(failures)[:500]
        return Outcome(
            "GitHub 仓库搜索失败 [" + code + "]：已自动尝试 REST API、网页搜索和 Bing 站内兜底，均未成功。\n" +
            "失败详情：" + detail + "\n建议：" + describe_search_failure(code),
            True,
        )
    return Outcome(
        "在 GitHub 仓库搜索没有找到「" + text + "」的相关仓库 [" + EMPTY_RESULT + "]" + filter_hints(req) +
        "\n建议：" + describe_search_failure(EMPTY_RESULT)
    )


def enrich_github_followers(items):
    head = items[:5]
    tail = items[5:]

    def one(candidate):
        login = candidate.hit.title.strip()
        if not login:
            return candidate
        try:
            url = "https://api.github.com/users/" + encode_uri(login)
            # deadline 由外层统一传递；这里用模块级当前 deadline
            body = fetch_public_text_retry(url, github_api_headers(), attempts=1, deadline=_CURRENT_DEADLINE)
            parsed = parse_user_profile_api(body)
            profile = parsed.items[0] if parsed.items else None
            if profile is not None:
                return candidate.copy(followers=profile.followers, description=profile.description)
            return candidate
        except Exception:
            return candidate

    if head:
        with concurrent.futures.ThreadPoolExecutor(max_workers=min(5, len(head))) as pool:
            enriched = list(pool.map(one, head))
    else:
        enriched = []
    return enriched + tail


_CURRENT_DEADLINE = time.monotonic() + SEARCH_TOTAL_BUDGET_SEC


def search_github_users(req, intent):
    global _CURRENT_DEADLINE
    text = req.query
    limit = candidate_limit(req)
    keyword = intent.query if intent.query.strip() else intent.login
    if not keyword.strip():
        return Outcome("GitHub 用户搜索需要用户名或关键词，例如「@octocat」或「Rust 开发者」。", True)
    exact_login = intent.login
    failures = []
    signals = []
    candidates = []
    channel = ""
    if exact_login.strip():
        try:
            url = "https://api.github.com/users/" + encode_uri(exact_login)
            body = github_fetch_retry(url, github_api_headers(), 2, req)
            parsed = parse_user_profile_api(body)
            if parsed.parsed and parsed.items:
                candidates = parsed.items
                channel = "GitHub REST API /users/{login} 精确直查"
        except Exception as exc:
            detail = _error_detail(exc)
            failures.append("用户直查：" + detail)
            signals.append(detail)
    if not candidates:
        try:
            url = (
                "https://api.github.com/search/users?q=" + encode_uri(keyword) +
                "&per_page=" + str(max(1, min(50, limit)))
            )
            body = github_fetch_retry(url, github_api_headers(), 2, req)
            parsed = parse_user_search_api(body, limit)
            if parsed.parsed and parsed.items:
                _CURRENT_DEADLINE = req.deadline
                candidates = enrich_github_followers(parsed.items)
                channel = "GitHub REST API /search/users（followers 经 /users/{login} 补全）"
            elif not parsed.parsed:
                failures.append("REST 用户搜索：" + (parsed.error or "解析失败"))
                signals.append(parsed.error)
        except Exception as exc:
            detail = _error_detail(exc)
            failures.append("REST 用户搜索：" + detail)
            signals.append(detail)
    if not candidates:
        try:
            jar = prepare_logged_in_jar_if_any()
            url = "https://github.com/search?q=" + encode_uri(keyword) + "&type=users"
            html = github_fetch_retry(url, github_html_headers(), 2, req, cookie_jar=jar)
            web_candidates = parse_user_search_html(html, limit)
            if web_candidates:
                candidates = web_candidates
                channel = "GitHub 网页搜索（SSR 兜底，网页未提供 followers 时按原始顺序）"
            else:
                failures.append("网页搜索：未解析到用户结果")
                signals.append("网页搜索未解析到结果")
        except Exception as exc:
            detail = _error_detail(exc)
            failures.append("网页搜索：" + detail)
            signals.append(detail)
    if candidates:
        ranked = rank_users(keyword, candidates, req.count, exact_login=exact_login)
        hits = filter_github_hits(ranked, req)
        if hits:
            order_note = "精确登录名置顶，其余按 followers 降序" if exact_login.strip() else "按 followers 降序"
            excerpts = fetch_excerpts(hits, req)
            header = (
                "GitHub 用户搜索「" + text + "」" + filter_note(req) + "共 " + str(len(hits)) +
                " 条结果（来源：" + channel + "；" + order_note + "；已去重）："
            )
            return render_search_output(header, hits, excerpts, req)
    code = failure_code(signals)
    if failures:
        headline = "GitHub 用户搜索直连通道不可用 [" + code + "]，已自动改用 Bing 站内检索（来源：Bing）"
    else:
        headline = "GitHub 用户搜索没有匹配结果 [" + EMPTY_RESULT + "]，已自动改用 Bing 站内检索（来源：Bing）"
    fallback = github_bing_fallback(req, build_github_fallback_query(keyword), headline, limit)
    if fallback is not None:
        return fallback
    if failures:
        detail = "；".join(failures)[:500]
        return Outcome(
            "GitHub 用户搜索失败 [" + code + "]：失败详情：" + detail +
            "\n建议：" + describe_search_failure(code),
            True,
        )
    return Outcome(
        "在 GitHub 没有找到「" + text + "」的相关用户 [" + EMPTY_RESULT + "]" + filter_hints(req) +
        "\n建议：" + describe_search_failure(EMPTY_RESULT)
    )


def search_github_code(req, intent):
    state, _detail = web_login_state.github_login_state()
    if state == "session_cookie_missing":
        web_login_state.mark_github_expired("缺少会话 Cookie")
        return _github_login_outcome(
            web_login_state.make_requirement("session_cookie_missing", req.query, req.github_type or "code")
        )
    if state != "logged_in":
        return _github_login_outcome(
            web_login_state.requirement_for_state(state, req.query, req.github_type or "code")
        )
    jar_path = web_login_state.logged_in_cookie_path()
    if not jar_path:
        web_login_state.mark_github_expired("缺少会话 Cookie")
        return _github_login_outcome(
            web_login_state.make_requirement("session_cookie_missing", req.query, req.github_type or "code")
        )
    limit = candidate_limit(req)
    failures = []
    signals = []
    html = None
    try:
        url = "https://github.com/search?q=" + encode_uri(intent.query) + "&type=code"
        html = github_fetch_retry(url, github_html_headers(), 2, req, cookie_jar=jar_path)
    except Exception as exc:
        detail = _error_detail(exc)
        failures.append("GitHub 网页代码搜索：" + detail)
        signals.append(detail)
        if "HTTP 401" in detail or "HTTP 403" in detail:
            web_login_state.mark_github_expired("登录会话已失效")
            return github_required_outcome(req)
    if html is not None:
        if is_github_sign_in_page(html):
            web_login_state.mark_github_expired("登录会话已失效")
            return github_required_outcome(req)
        candidates = parse_code_search_html(html, limit)
        if candidates:
            ranked = rank_code(intent.query, candidates, limit)
            hits = filter_github_hits(ranked, req)
            if hits:
                excerpts = fetch_excerpts(hits, req)
                header = (
                    "GitHub 代码搜索「" + req.query + "」" + filter_note(req) + "共 " + str(len(hits)) +
                    " 条结果（来源：GitHub 网页搜索 type=code，已使用登录态；按词面相关重排，已去重）："
                )
                return render_search_output(header, hits, excerpts, req)
        else:
            failures.append("GitHub 网页代码搜索：未解析到代码结果")
            signals.append("网页代码搜索未解析到结果")
    headline = "GitHub 代码搜索未返回可解析结果，已回退 Bing 站内检索（来源：Bing，非 GitHub 原生代码结果）"
    fallback = github_bing_fallback(req, build_github_fallback_query(req.query), headline, limit)
    if fallback is not None:
        return fallback
    return Outcome(
        "GitHub 代码搜索没有找到「" + req.query + "」的相关代码结果" + filter_hints(req) +
        "。可以换更精确的关键词（如函数名、符号名），或改用 github_type=repositories 搜仓库。"
    )


def search_github_repo(req, intent):
    owner_repo = intent.owner_repo
    if not owner_repo.strip():
        return Outcome(
            "github_type=repo 需要提供仓库链接（https://github.com/owner/repo）或 owner/repo 形式的仓库名。",
            True,
        )
    segments = owner_repo.split("/")
    failures = []
    signals = []
    candidate = None
    channel = ""
    try:
        url = "https://api.github.com/repos/" + "/".join(encode_uri(seg) for seg in segments)
        body = github_fetch_retry(url, github_api_headers(), 2, req)
        parsed = parse_repository_profile_api(body)
        if parsed.parsed and parsed.items:
            candidate = parsed.items[0]
            channel = "GitHub REST API /repos/{owner}/{repo}"
        else:
            failures.append("REST API：" + (parsed.error or "解析失败"))
            signals.append(parsed.error)
    except Exception as exc:
        detail = _error_detail(exc)
        failures.append("REST API：" + detail)
        signals.append(detail)
    if candidate is None:
        try:
            jar = prepare_logged_in_jar_if_any()
            url = "https://github.com/" + "/".join(encode_uri(seg) for seg in segments)
            html = github_fetch_retry(url, github_html_headers(), 2, req, cookie_jar=jar)
            page = None if is_github_sign_in_page(html) else parse_repository_html_page(html, owner_repo)
            if page is not None:
                candidate = page
                channel = "GitHub 网页仓库页（兜底）"
            else:
                failures.append("网页仓库页：未解析到仓库信息")
                signals.append("网页仓库页未解析到结果")
        except Exception as exc:
            detail = _error_detail(exc)
            failures.append("网页仓库页：" + detail)
            signals.append(detail)
    if candidate is not None:
        hits = filter_github_hits([candidate.hit], req)
        if hits:
            excerpts = fetch_excerpts(hits, req)
            header = (
                "GitHub 仓库「" + owner_repo + "」" + filter_note(req) + "共 " + str(len(hits)) +
                " 条结果（来源：" + channel + "）："
            )
            return render_search_output(header, hits, excerpts, req)
    code = failure_code(signals)
    headline = "GitHub 仓库「" + owner_repo + "」直查不可用 [" + code + "]，已自动改用 Bing 站内检索（来源：Bing）"
    fallback = github_bing_fallback(
        req, build_github_fallback_query("github " + owner_repo), headline, candidate_limit(req)
    )
    if fallback is not None:
        return fallback
    detail = "；".join(failures)[:400]
    output = (
        "没有找到 GitHub 仓库「" + owner_repo + "」[" + code + "]" +
        (("：" + detail) if detail.strip() else "") +
        "\n建议：确认 owner/repo 拼写正确，或改用 github_type=repositories 搜索关键词。"
    )
    return Outcome(output, bool(failures))


# ---------------------------------------------------------------------------
# 抖音通道
# ---------------------------------------------------------------------------

def search_douyin(req):
    text = req.query
    limit = candidate_limit(req)
    mobile_html = ""
    try:
        mobile_html = download_public_page(
            build_douyin_mobile_search_url(text),
            {
                "User-Agent": BROWSER_USER_AGENT,
                "Accept": "text/html,application/xhtml+xml",
                "Accept-Language": "zh-CN,zh;q=0.9",
            },
            max_bytes=8 * 1024 * 1024,
            deadline=req.deadline,
        )
    except Exception:
        mobile_html = ""
    mobile_hits = rank(
        text, [parse_douyin_mobile_html(mobile_html, limit)], req.count,
        max_per_domain=req.count, options=req.rank_options,
    )
    if mobile_hits:
        excerpts = fetch_excerpts(mobile_hits, req)
        header = (
            "抖音移动端搜索「" + text + "」" + query_note(req) + filter_note(req) +
            "共 " + str(len(mobile_hits)) + " 条结果（深度 " + req.depth + "，已去重并重排）："
        )
        return render_search_output(header, mobile_hits, excerpts, req)
    regex_hits = rank(
        text, [parse_douyin_html(mobile_html, limit)], req.count,
        max_per_domain=req.count, options=req.rank_options,
    )
    if regex_hits:
        excerpts = fetch_excerpts(regex_hits, req)
        header = (
            "抖音搜索「" + text + "」" + query_note(req) + filter_note(req) +
            "共 " + str(len(regex_hits)) + " 条结果（深度 " + req.depth + "，已去重并重排）："
        )
        return render_search_output(header, regex_hits, excerpts, req)
    fallback_site = req.allowed_sites[0].split("/")[0] if req.allowed_sites else ""
    if not fallback_site.strip():
        fallback_site = "douyin.com"
    fallback_query = "site:" + fallback_site + " " + text
    try:
        fallback = bing_search(fallback_query, limit, req.depth, req.deadline)
    except Exception:
        fallback = []
    hits = rank(text, [fallback], req.count, options=req.rank_options)
    if not hits:
        return Outcome(
            "抖音搜索「" + text + "」没有返回结果（可能该词在抖音内容较少，或页面校验未通过）" +
            filter_hints(req) + "。可以换用更短的关键词，或改用 web_search 搜索「" + text + " 抖音」相关内容。",
            True,
        )
    excerpts = fetch_excerpts(hits, req)
    header = (
        "抖音移动端搜索未直接返回结果；以下是必应对抖音内容的站内检索" + filter_note(req) +
        "（共 " + str(len(hits)) + " 条，已去重并重排）："
    )
    return render_search_output(header, hits, excerpts, req)


def fetch_excerpts(hits, req):
    if req.top_pages <= 0:
        return {}
    targets = hits[:req.top_pages]
    focus = " ".join(part for part in (req.query, req.objective) if part.strip())
    passages = 3 if req.depth == "deep" else 2
    if req.depth == "fast":
        chars = 480
    elif req.depth == "deep":
        chars = 900
    else:
        chars = 650

    def one(hit):
        try:
            html = fetch_public_text_retry(
                hit.url,
                {
                    "User-Agent": BROWSER_USER_AGENT,
                    "Accept": "text/html,application/xhtml+xml",
                },
                attempts=1,
                deadline=req.deadline,
            )
            return page_extract.extract(html, focus, max_passages=passages, max_chars=chars)
        except Exception:
            return ""

    if targets:
        with concurrent.futures.ThreadPoolExecutor(max_workers=min(3, len(targets))) as pool:
            excerpts = list(pool.map(one, targets))
    else:
        excerpts = []
    result = {}
    for index, excerpt in enumerate(excerpts):
        if excerpt and excerpt.strip():
            result[index] = excerpt
    return result


# ---------------------------------------------------------------------------
# 主入口与参数校验
# ---------------------------------------------------------------------------

def _validate_and_build(args):
    query = opt_string(args.get("query"))
    text = re.sub(r"\s+", " ", query).strip()
    github_type_raw = opt_string(args.get("github_type")).strip().lower()
    clean_github_type = github_type_raw or "auto"
    if clean_github_type not in GITHUB_SEARCH_TYPES:
        return None, Outcome("github_type 只能是 auto、repositories、code、users、repo", True)
    if not text:
        return None, Outcome("搜索关键词不能为空", True)
    if len(text) > 2000:
        return None, Outcome("搜索关键词过长，请提炼到 2000 字符以内", True)
    clean_objective = re.sub(r"\s+", " ", opt_string(args.get("objective"))).strip()
    if len(clean_objective) > 500:
        return None, Outcome("objective 过长，请控制在 500 字符以内", True)

    site_raw = opt_string(args.get("site"))
    clean_site = normalize_site(site_raw)
    if clean_site is None:
        return None, Outcome("site 不合法：" + site_raw + "，请填写域名，例如 github.com", True)
    allowed_sites_raw = string_list(args, "allowed_sites")
    exclude_sites_raw = string_list(args, "exclude_sites")
    if len(allowed_sites_raw) > 10:
        return None, Outcome("allowed_sites 最多 10 个", True)
    if len(exclude_sites_raw) > 10:
        return None, Outcome("exclude_sites 最多 10 个", True)
    allowed = []
    if clean_site:
        allowed.append(clean_site)
    for raw in allowed_sites_raw:
        if not raw.strip():
            continue
        normalized = normalize_site_filter(raw)
        if normalized is None:
            return None, Outcome(
                "allowed_sites 含不合法项：" + raw + "，请填写域名或域名/路径前缀", True
            )
        if normalized and normalized not in allowed:
            allowed.append(normalized)
    excluded = []
    for raw in exclude_sites_raw:
        if not raw.strip():
            continue
        normalized = normalize_site_filter(raw)
        if normalized is None:
            return None, Outcome(
                "exclude_sites 含不合法项：" + raw + "，请填写域名或域名/路径前缀", True
            )
        if normalized and normalized not in excluded:
            excluded.append(normalized)
    if len(allowed) > 10:
        return None, Outcome("站点允许列表合计最多 10 个", True)

    range_raw = opt_string(args.get("time_range")).strip().lower()
    clean_range = "" if range_raw in ("", "any") else range_raw
    if clean_range and clean_range not in ("hour", "day", "week", "month", "year"):
        return None, Outcome("time_range 只能是 any、hour、day、week、month、year", True)
    after = opt_string(args.get("published_after")).strip()
    before = opt_string(args.get("published_before")).strip()
    after_ms = None
    if after:
        after_ms = parse_date_only_start(after)
        if after_ms is None:
            return None, Outcome("published_after 必须是有效日期，格式 YYYY-MM-DD", True)
    before_ms = None
    if before:
        before_ms = parse_date_only_start(before)
        if before_ms is None:
            return None, Outcome("published_before 必须是有效日期，格式 YYYY-MM-DD", True)
    if after_ms is not None and before_ms is not None and after_ms > before_ms:
        return None, Outcome("published_after 不能晚于 published_before", True)

    clean_depth = opt_string(args.get("depth")).strip().lower() or "balanced"
    if clean_depth not in ("fast", "balanced", "deep"):
        return None, Outcome("depth 只能是 fast、balanced、deep", True)
    count = max(1, min(10, opt_int(args.get("limit"), 5)))
    raw_top = max(0, min(3, opt_int(args.get("fetch_top"), 0)))
    top_pages = min(2, count) if clean_depth == "deep" and raw_top == 0 else raw_top
    budget = max(2000, min(12000, opt_int(args.get("max_chars"), 8000)))
    queries_raw = string_list(args, "queries")
    if len(queries_raw) > 4:
        return None, Outcome("queries 最多 4 条", True)
    for item in queries_raw:
        if len(item) > 200:
            return None, Outcome("queries 中单条查询请控制在 200 字符以内", True)
    planned_queries = plan_queries(text, queries_raw, clean_depth)

    engine_raw = opt_string(args.get("engine")).strip() or "auto"
    provider = resolve_search_provider(engine_raw, text)
    if provider not in ALL_SEARCH_PROVIDERS:
        return None, Outcome(
            "不支持的 engine：" + opt_string(args.get("engine")) + "，可用 auto / bing / github / douyin",
            True,
        )
    rank_options = RankOptions(
        objective=clean_objective,
        time_range=clean_range,
        published_after=after,
        published_before=before,
        allowed_sites=allowed,
        exclude_sites=excluded,
    )
    req = SearchRequest(
        provider=provider,
        query=text,
        objective=clean_objective,
        queries=planned_queries,
        count=count,
        top_pages=top_pages,
        depth=clean_depth,
        max_chars=budget,
        time_range=clean_range,
        published_after=after,
        published_before=before,
        allowed_sites=allowed,
        exclude_sites=excluded,
        rank_options=rank_options,
        github_type=clean_github_type,
        deadline=time.monotonic() + SEARCH_TOTAL_BUDGET_SEC,
    )
    return req, None


def web_search(args):
    req, invalid = _validate_and_build(args)
    if invalid is not None:
        return invalid
    cache_parts = [
        req.provider, req.query, req.objective, "\u001e".join(req.queries), str(req.count),
        str(req.top_pages), req.depth, str(req.max_chars), req.time_range,
        req.published_after, req.published_before,
        ",".join(req.allowed_sites), ",".join(req.exclude_sites), req.github_type,
    ]
    cache_key = search_cache_key(cache_parts)
    if req.provider == "douyin":
        ttl = 300
    elif req.provider == "github":
        ttl = 600
    elif req.time_range == "hour":
        ttl = 120
    elif req.time_range == "day":
        ttl = 300
    else:
        ttl = 900
    cached = read_search_cache(cache_key, ttl)
    if cached is not None:
        return Outcome(cached)
    try:
        if req.provider == "github":
            outcome = search_github(req)
        elif req.provider == "douyin":
            outcome = search_douyin(req)
        else:
            outcome = search_bing(req)
        if (not outcome.is_error and not outcome.artifact and outcome.output.strip()
                and req.top_pages == 0):
            write_search_cache(cache_key, outcome.output)
        return outcome
    except Exception as exc:
        return Outcome("网页搜索失败：" + (str(exc) or "未知原因"), True)


def emit(outcome):
    envelope = {
        "ok": not outcome.is_error,
        "output": outcome.output,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }
    sys.stdout.write(json.dumps(envelope, ensure_ascii=False) + "\n")


def main():
    args = read_args()
    try:
        outcome = web_search(args)
    except Exception as exc:
        outcome = Outcome("网页搜索失败：" + (str(exc) or "未知原因"), True)
    emit(outcome)


if __name__ == "__main__":
    main()
