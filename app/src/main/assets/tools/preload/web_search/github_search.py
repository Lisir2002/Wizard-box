#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""GitHub 垂直搜索规划 / 解析 / 排序（从 Kotlin GithubSearchPlanner / Parser / Optimizer 移植）。

仅依赖 Python 3 标准库；不访问网络。跨模块复用：
- search_support.WebSearchHit（统一结果载体）
- search_optimizer: canonical_url / query_terms / term_coverage / matched_term_count /
  parse_published_ms / build_github_query
- search_parser: clean_text / format_stars

同伴模块未落盘时使用函数内延迟导入，避免模块加载阶段失败。
"""

import json
import math
import re
from dataclasses import dataclass, replace
from typing import Any, List, Optional
from urllib.parse import urlsplit

from search_support import WebSearchHit

# ---------------------------------------------------------------------------
# 类型与常量
# ---------------------------------------------------------------------------

#: 模型/工具层允许传入的 githubType 取值（对应 Kotlin GithubSearchPlanner.TYPES）
GITHUB_SEARCH_TYPES = ("auto", "repositories", "code", "users", "repo")

#: 类型 wire 取值（对应 Kotlin GithubSearchType 枚举的 wire 字段）
TYPE_REPOSITORIES = "repositories"
TYPE_CODE = "code"
TYPE_USERS = "users"
TYPE_REPO = "repo"

_ONE_DAY_MS = 24 * 60 * 60 * 1000
_FRESHNESS_WINDOW_MS = 365 * _ONE_DAY_MS


# ---------------------------------------------------------------------------
# 数据类
# ---------------------------------------------------------------------------


@dataclass
class GithubCandidate:
    """GitHub 搜索结果候选。缺失字段一律给 0 / 空串，不伪造数据。"""

    hit: WebSearchHit
    stars: int = 0
    forks: int = 0
    followers: int = 0
    updated_at: str = ""
    language: str = ""
    description: str = ""
    order_index: int = 0
    exact: bool = False

    def copy(self, **changes):
        return replace(self, **changes)


@dataclass
class GithubParseResult:
    """解析结果包装：区分「已解析但空结果」「限流」「解析失败/接口报错」。"""

    items: List[GithubCandidate] = None
    parsed: bool = False
    rate_limited: bool = False
    error: str = ""

    def __post_init__(self):
        if self.items is None:
            self.items = []


@dataclass
class GithubSearchIntent:
    """一次 GitHub 搜索的规划结果：类型、清理后的查询词、直连定位信息。"""

    type: str
    query: str
    owner_repo: str = ""
    login: str = ""
    force_stars: bool = False


# ---------------------------------------------------------------------------
# 延迟导入同伴模块（避免同伴文件尚未落盘时模块加载失败）
# ---------------------------------------------------------------------------


def _optimizer():
    from search_optimizer import (  # type: ignore
        canonical_url,
        query_terms,
        term_coverage,
        matched_term_count,
        parse_published_ms,
        build_github_query,
    )
    return {
        "canonical_url": canonical_url,
        "query_terms": query_terms,
        "term_coverage": term_coverage,
        "matched_term_count": matched_term_count,
        "parse_published_ms": parse_published_ms,
        "build_github_query": build_github_query,
    }


def _parser_text():
    from search_parser import clean_text, format_stars  # type: ignore
    return clean_text, format_stars


# ---------------------------------------------------------------------------
# 规划层
# ---------------------------------------------------------------------------

#: github.com 下的保留路径，不作为 owner 段参与仓库直连识别
_RETAINED_PATHS = frozenset({
    "search", "login", "signin", "signup", "explore", "topics", "trending",
    "settings", "notifications", "new", "organizations", "orgs", "features",
    "pricing", "join", "marketplace", "sponsors", "collections", "events",
    "issues", "pulls", "pull", "users", "account", "sessions", "password",
    "about", "contact", "security", "enterprise", "team", "followers",
    "following", "stars", "repositories",
})

_GITHUB_URL_RE = re.compile(
    r"https?://(?:www\.)?github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)",
    re.IGNORECASE,
)
_BARE_REPO_RE = re.compile(
    r"(?<![A-Za-z0-9_./@-])([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9_.-]+)(?![A-Za-z0-9_.-])"
)
_AT_LOGIN_RE = re.compile(r"@([A-Za-z0-9](?:[A-Za-z0-9-]{0,38}))")
_STAR_HINT_RE = re.compile(
    r"高星|热门|最热|最受欢迎|人气最高|star 最多|最多 star|stars 最多|star 数|stars?\s*:|sort:stars",
    re.IGNORECASE,
)
_USER_WORD_RE = re.compile(r"用户|开发者|组织|团队|账号|作者")
_CODE_WORD_RE = re.compile(r"代码|函数|实现|调用|源码")
_CODE_SYMBOL_RE = re.compile(r"->|::|=>|==|!=|</|#include|\{\}|\(\)")
_CODE_IMPORT_RE = re.compile(r"\bimport\s+[A-Za-z]", re.IGNORECASE)
_CODE_DEFINE_RE = re.compile(r"\b(def|func|fun|class)\s+[A-Za-z_]", re.IGNORECASE)
_VERSION_SEGMENT_RE = re.compile(r"^v?\d+(\.\d+)*$")
_UPPER_ABBREV_RE = re.compile(r"^[A-Z]+/[A-Z]+$")
_BARE_OWNER_STOPWORDS = frozenset({
    "and", "or", "a", "an", "the", "of", "to", "in", "for", "with", "on", "by",
    "from", "at", "is", "are", "be", "as", "vs", "via", "if", "not", "this", "that", "it",
})
_LEADING_POLITE_RE = re.compile(
    r"^(?:请问|请|麻烦|帮我|帮忙|我想知道|想了解一下|想了解|想查一下|想找|找一下|搜一下|搜索一下|搜索|查一下|给我|推荐一下|推荐|看看)\s*"
)
_GITHUB_WORD_RE = re.compile(r"github(?:\.com)?", re.IGNORECASE)
_LOGIN_NAME_RE = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})")


def _is_retained(segment: str) -> bool:
    return segment.strip("-.").lower() in _RETAINED_PATHS


def _strip_repo_suffix(segment: str) -> str:
    return segment.removesuffix(".git").strip("-.").strip()


def _extract_owner_repo(raw: str) -> str:
    m = _GITHUB_URL_RE.search(raw)
    if m:
        owner = m.group(1)
        repo = _strip_repo_suffix(m.group(2))
        if not _is_retained(owner) and repo:
            return "%s/%s" % (owner, repo)
    text_without_url = _GITHUB_URL_RE.sub(" ", raw)
    for match in _BARE_REPO_RE.finditer(text_without_url):
        owner = match.group(1)
        repo = _strip_repo_suffix(match.group(2))
        if _is_retained(owner) or _is_retained(repo):
            continue
        if owner.lower() in _BARE_OWNER_STOPWORDS:
            continue
        if _UPPER_ABBREV_RE.match(match.group(0)):
            continue
        if _VERSION_SEGMENT_RE.match(repo):
            continue
        if owner and repo:
            return "%s/%s" % (owner, repo)
    return ""


def _extract_login(raw: str) -> str:
    m = _AT_LOGIN_RE.search(raw)
    if m:
        return m.group(1)
    stripped = _USER_WORD_RE.sub(" ", raw)
    stripped = stripped.replace("@", " ")
    stripped = _GITHUB_WORD_RE.sub(" ", stripped)
    stripped = re.sub(r"\s+", " ", stripped).strip()
    if _LOGIN_NAME_RE.fullmatch(stripped):
        return stripped
    return ""


def _mentions_class(text: str) -> bool:
    index = text.find("类")
    while index >= 0:
        prev = text[index - 1] if index - 1 >= 0 else None
        nxt = text[index + 1] if index + 1 < len(text) else None
        blocked = (prev is not None and prev in "似型分") or (nxt is not None and nxt in "似型型")
        allowed_context = nxt is not None and nxt in "定实的"
        if not blocked or allowed_context:
            return True
        index = text.find("类", index + 1)
    return False


def _is_code_query(text: str) -> bool:
    if _CODE_WORD_RE.search(text):
        return True
    if _mentions_class(text):
        return True
    if _CODE_SYMBOL_RE.search(text):
        return True
    if _CODE_IMPORT_RE.search(text):
        return True
    if _CODE_DEFINE_RE.search(text):
        return True
    return False


def _clean_user_query(raw: str, build_query) -> str:
    text = build_query(raw)
    text = text.replace("@", " ")
    text = _USER_WORD_RE.sub(" ", text)
    text = _GITHUB_WORD_RE.sub(" ", text)
    text = re.sub(r"\s+", " ", text).strip()
    return text


def _clean_code_query(raw: str) -> str:
    text = re.sub(r"\bgithub(?:\.com)?\b", " ", raw, flags=re.IGNORECASE)
    text = _LEADING_POLITE_RE.sub(" ", text)
    text = re.sub(r"\s+", " ", text).strip()
    text = text.strip("\"'“”，,。；;？?")
    return text


def plan_github_search(raw_query: str, github_type: str = "auto") -> GithubSearchIntent:
    """规划入口；githubType 为空或 auto 时走 auto 推断，显式取值不再做类型推断。"""
    raw = raw_query or ""
    optimizer = _optimizer()
    build_query = optimizer["build_github_query"]

    force_stars = bool(_STAR_HINT_RE.search(raw))
    explicit = (github_type or "").strip().lower()
    explicit_type = {
        "repositories": TYPE_REPOSITORIES,
        "code": TYPE_CODE,
        "users": TYPE_USERS,
        "repo": TYPE_REPO,
    }.get(explicit)

    if explicit_type is not None:
        if explicit_type == TYPE_REPO:
            owner_repo = _extract_owner_repo(raw)
            return GithubSearchIntent(
                type=explicit_type,
                query=owner_repo if owner_repo else build_query(raw),
                owner_repo=owner_repo,
                force_stars=force_stars,
            )
        if explicit_type == TYPE_USERS:
            login = _extract_login(raw)
            return GithubSearchIntent(
                type=explicit_type,
                query=_clean_user_query(raw, build_query),
                login=login,
                force_stars=force_stars,
            )
        if explicit_type == TYPE_CODE:
            return GithubSearchIntent(
                type=explicit_type,
                query=_clean_code_query(raw),
                force_stars=force_stars,
            )
        return GithubSearchIntent(
            type=explicit_type,
            query=build_query(raw),
            force_stars=force_stars,
        )

    owner_repo = _extract_owner_repo(raw)
    if owner_repo:
        return GithubSearchIntent(
            type=TYPE_REPO,
            query=owner_repo,
            owner_repo=owner_repo,
            force_stars=force_stars,
        )

    login = _extract_login(raw)
    if login or _USER_WORD_RE.search(raw):
        return GithubSearchIntent(
            type=TYPE_USERS,
            query=_clean_user_query(raw, build_query),
            login=login,
            force_stars=force_stars,
        )

    if _is_code_query(raw):
        return GithubSearchIntent(
            type=TYPE_CODE,
            query=_clean_code_query(raw),
            force_stars=force_stars,
        )

    return GithubSearchIntent(
        type=TYPE_REPOSITORIES,
        query=build_query(raw),
        force_stars=force_stars,
    )


# ---------------------------------------------------------------------------
# 解析层
# ---------------------------------------------------------------------------

_EMBEDDED_DATA_SCRIPT_RE = re.compile(
    r'<script[^>]*data-target="react-app\.embeddedData"[^>]*>(.*?)</script>',
    re.DOTALL | re.IGNORECASE,
)
_JSON_SCRIPT_RE = re.compile(
    r'<script[^>]*type="application/json"[^>]*>(.*?)</script>',
    re.DOTALL | re.IGNORECASE,
)
_RATE_LIMIT_RE = re.compile(r"rate limit|limit exceeded|too many requests|\b429\b", re.IGNORECASE)
_ANCHOR_REPO_RE = re.compile(
    r'href="https?://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)(?:/[^"#]*)?"',
    re.IGNORECASE,
)
_ANCHOR_BLOB_RE = re.compile(
    r'href="https?://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/blob/([^"#?]+)"',
    re.IGNORECASE,
)
_META_USER_LOGIN_RE = re.compile(
    r'name="user-login"[^>]*content="([^"]*)"|content="([^"]*)"[^>]*name="user-login"',
    re.IGNORECASE,
)
_DATA_LOGIN_RE = re.compile(r'data-login="([^"]*)"', re.IGNORECASE)
_OG_TITLE_RE = re.compile(
    r'property="og:title"[^>]*content="([^"]*)"|content="([^"]*)"[^>]*property="og:title"',
    re.IGNORECASE,
)
_OG_DESC_RE = re.compile(
    r'property="og:description"[^>]*content="([^"]*)"|content="([^"]*)"[^>]*property="og:description"',
    re.IGNORECASE,
)
_TITLE_RE = re.compile(r"<title>(.*?)</title>", re.DOTALL | re.IGNORECASE)
_STARS_TEXT_RE = re.compile(
    r"([0-9,]+(?:\.[0-9]+)?k?)\s*(?:users\s*)?stars?", re.IGNORECASE
)
_FOLLOWERS_TEXT_RE = re.compile(r"([0-9,]+(?:\.[0-9]+)?k?)\s*followers", re.IGNORECASE)
_ARIA_STARS_RE = re.compile(
    r'aria-label="([0-9,]+(?:\.[0-9]+)?k?)\s*(?:users\s*)?stars?"', re.IGNORECASE,
)
_COUNT_RE = re.compile(r"([0-9,]+(?:\.[0-9]+)?)(k?)", re.IGNORECASE)
_EM_TAG_RE = re.compile(r"</?em>", re.IGNORECASE)
_RETAINED_SEGMENTS = frozenset({
    "search", "login", "signin", "signup", "explore", "topics", "trending",
    "settings", "notifications", "new", "organizations", "orgs", "features",
    "pricing", "join", "marketplace", "sponsors", "collections", "events",
    "issues", "pulls", "pull", "users", "account", "sessions", "password",
})


# -- JSON 取值辅助 -----------------------------------------------------------


def _opt_str(obj: Any, key: str) -> str:
    if not isinstance(obj, dict):
        return ""
    value = obj.get(key)
    if value is None:
        return ""
    return str(value)


def _opt_int(obj: Any, key: str, default: int = 0) -> int:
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
            return int(float(value.replace(",", "")))
        except ValueError:
            return default
    return default


def _clean(value: str) -> str:
    """对应 Kotlin clean()：trim；空白或字符串 "null" 视为空。"""
    text = (value or "").strip()
    if not text or text == "null":
        return ""
    return text


def _parse_json_object(text: str) -> Optional[dict]:
    try:
        data = json.loads(text)
    except Exception:
        return None
    return data if isinstance(data, dict) else None


def _message_of(root: dict) -> str:
    message = _opt_str(root, "message").strip()
    if message and message != "null":
        return message
    return ""


def _parse_count(raw: str) -> int:
    m = _COUNT_RE.search(raw or "")
    if not m:
        return 0
    numeric = m.group(1).replace(",", "")
    try:
        value = float(numeric)
    except ValueError:
        return 0
    if m.group(2).lower() == "k":
        return int(value * 1000)
    return int(value)


def _clean_highlight(value: str) -> str:
    clean_text, _ = _parser_text()
    return clean_text(_EM_TAG_RE.sub("", value or ""))


# -- 内嵌 JSON 定位与递归扫描 -------------------------------------------------


def _root_embedded_data(html: str) -> Optional[dict]:
    m = _EMBEDDED_DATA_SCRIPT_RE.search(html or "")
    if not m:
        return None
    return _parse_json_object(m.group(1))


def _all_embedded_roots(html: str) -> List[dict]:
    roots: List[dict] = []
    seen = set()

    def add(text: str) -> None:
        if not text or text[:120] in seen:
            return
        seen.add(text[:120])
        parsed = _parse_json_object(text)
        if parsed is not None:
            roots.append(parsed)

    for m in _EMBEDDED_DATA_SCRIPT_RE.finditer(html or ""):
        add(m.group(1))
    for m in _JSON_SCRIPT_RE.finditer(html or ""):
        add(m.group(1))
    return roots


def _walk(value: Any, depth: int, action) -> None:
    if depth > 8 or value is None:
        return
    if isinstance(value, dict):
        action(value)
        for child in value.values():
            _walk(child, depth + 1, action)
    elif isinstance(value, list):
        for child in value:
            _walk(child, depth + 1, action)


def _is_retained_segment(segment: str) -> bool:
    return segment.strip("-.").lower() in _RETAINED_SEGMENTS


# -- 候选装配 ---------------------------------------------------------------


def _build_repo_snippet(stars: int, forks: int, language: str, description: str) -> str:
    _, format_stars = _parser_text()
    meta_parts: List[str] = []
    if stars > 0:
        meta_parts.append("★ " + format_stars(stars))
    if forks > 0:
        meta_parts.append("forks " + str(forks))
    if language:
        meta_parts.append(language)
    meta = " · ".join(meta_parts)
    parts = [p for p in (meta, description) if p]
    return " · ".join(parts)[:360]


def _build_repo_candidate(
    full_name: str,
    url: str,
    stars: int,
    forks: int,
    updated_at: str,
    language: str,
    description: str,
    order_index: int,
    source: str,
    exact: bool = False,
) -> GithubCandidate:
    snippet = _build_repo_snippet(stars, forks, language, description)
    hit = WebSearchHit(
        title=full_name,
        url=url,
        snippet=snippet,
        source=source,
        published=(updated_at or "")[:10],
    )
    return GithubCandidate(
        hit=hit,
        stars=stars,
        forks=forks,
        updated_at=updated_at or "",
        language=language,
        description=description,
        order_index=order_index,
        exact=exact,
    )


def _add_repo(
    full_name: str,
    url: str,
    stars: int,
    forks: int,
    updated_at: str,
    language: str,
    description: str,
    order_index: int,
    source: str,
    candidates: List[GithubCandidate],
    seen: set,
    exact: bool = False,
) -> None:
    canonical = _optimizer()["canonical_url"](url)
    if canonical in seen:
        return
    seen.add(canonical)
    candidates.append(_build_repo_candidate(
        full_name=full_name,
        url=url,
        stars=stars,
        forks=forks,
        updated_at=updated_at,
        language=language,
        description=description,
        order_index=order_index,
        source=source,
        exact=exact,
    ))


def _add_user(
    login: str,
    url: str,
    followers: int,
    type_: str,
    order_index: int,
    candidates: List[GithubCandidate],
    seen: set,
) -> None:
    canonical = _optimizer()["canonical_url"](url)
    if canonical in seen:
        return
    seen.add(canonical)
    snippet = type_ if type_ else "GitHub 用户"
    hit = WebSearchHit(
        title=login,
        url=url,
        snippet=snippet[:360],
        source="github-web",
    )
    candidates.append(GithubCandidate(
        hit=hit, followers=followers, order_index=order_index,
    ))


def _add_code(
    title: str,
    url: str,
    snippet: str,
    order_index: int,
    candidates: List[GithubCandidate],
    seen: set,
) -> None:
    canonical = _optimizer()["canonical_url"](url)
    if canonical in seen:
        return
    seen.add(canonical)
    candidates.append(GithubCandidate(
        hit=WebSearchHit(title=title, url=url, snippet=(snippet or "")[:360], source="github-code"),
        order_index=order_index,
    ))


def _add_repo_result_from_embedded(
    item: dict,
    order_index: int,
    candidates: List[GithubCandidate],
    seen: set,
) -> None:
    repo = item.get("repo")
    repo = repo.get("repository") if isinstance(repo, dict) else None
    hl_name = _clean_highlight(_opt_str(item, "hl_name"))
    owner = ""
    name = ""
    if isinstance(repo, dict):
        owner = _opt_str(repo, "owner_login")
        name = _opt_str(repo, "name")
    if not owner:
        owner = hl_name.split("/", 1)[0] if "/" in hl_name else ""
    if not name:
        name = hl_name.split("/", 1)[1] if "/" in hl_name else hl_name
    full_name = "%s/%s" % (owner, name) if owner and name else hl_name
    if not full_name:
        return

    stars = _opt_int(item, "followers", None) if item.get("followers") is not None else None
    if stars is None:
        stars = _opt_int(repo, "stargazers_count", 0) if isinstance(repo, dict) else 0
    forks = _opt_int(repo, "forks_count", 0) if isinstance(repo, dict) else 0
    language = _clean(_opt_str(item, "language")) or (
        _clean(_opt_str(repo, "language")) if isinstance(repo, dict) else ""
    )
    description = _clean_highlight(_opt_str(item, "hl_trunc_description")) or (
        _clean(_opt_str(repo, "description")) if isinstance(repo, dict) else ""
    )
    updated_at = _opt_str(repo, "updated_at") if isinstance(repo, dict) else ""

    _add_repo(
        full_name=full_name,
        url="https://github.com/" + full_name,
        stars=stars,
        forks=forks,
        updated_at=updated_at,
        language=language,
        description=description,
        order_index=order_index,
        source="github-web",
        candidates=candidates,
        seen=seen,
    )


def _anchor_repo_links(
    html: str,
    limit: int,
    candidates: List[GithubCandidate],
    seen: set,
) -> None:
    for match in _ANCHOR_REPO_RE.finditer(html or ""):
        if len(candidates) >= limit:
            break
        owner, name = match.group(1), match.group(2)
        if _is_retained_segment(owner) or _is_retained_segment(name):
            continue
        full_name = "%s/%s" % (owner, name)
        _add_repo(
            full_name=full_name,
            url="https://github.com/" + full_name,
            stars=0,
            forks=0,
            updated_at="",
            language="",
            description="",
            order_index=len(candidates),
            source="github-web",
            candidates=candidates,
            seen=seen,
        )


# -- REST API 解析 -----------------------------------------------------------


def parse_repository_search_api(json_text: str, limit: int = 30) -> GithubParseResult:
    """解析 /search/repositories 响应；无 items 且 message 含限流信息时标记 rate_limited。"""
    if limit <= 0:
        return GithubParseResult(parsed=True)
    root = _parse_json_object(json_text)
    if root is None:
        return GithubParseResult(parsed=False, error="GitHub API 返回的不是有效 JSON")

    items = root.get("items")
    message = _message_of(root)
    if not isinstance(items, list):
        return GithubParseResult(
            parsed=False,
            rate_limited=bool(message) and bool(_RATE_LIMIT_RE.search(message)),
            error=message if message else "GitHub API 响应缺少 items 字段",
        )

    result: List[GithubCandidate] = []
    for i, raw_item in enumerate(items):
        if len(result) >= limit:
            break
        if not isinstance(raw_item, dict):
            continue
        full_name = _clean(_opt_str(raw_item, "full_name")) or _clean(_opt_str(raw_item, "name"))
        url = _opt_str(raw_item, "html_url")
        if not full_name or not url.startswith("http"):
            continue
        stars = _opt_int(raw_item, "stargazers_count", 0)
        forks = _opt_int(raw_item, "forks_count", 0)
        language = _clean(_opt_str(raw_item, "language"))
        description = _clean(_opt_str(raw_item, "description"))
        updated = _opt_str(raw_item, "updated_at")
        result.append(_build_repo_candidate(
            full_name=full_name,
            url=url,
            stars=stars,
            forks=forks,
            updated_at=updated,
            language=language,
            description=description,
            order_index=i,
            source="github-api",
        ))
    return GithubParseResult(items=result, parsed=True)


def parse_user_search_api(json_text: str, limit: int = 30) -> GithubParseResult:
    """解析 /search/users 响应：items 含 login / html_url / type。"""
    if limit <= 0:
        return GithubParseResult(parsed=True)
    root = _parse_json_object(json_text)
    if root is None:
        return GithubParseResult(parsed=False, error="GitHub API 返回的不是有效 JSON")

    items = root.get("items")
    message = _message_of(root)
    if not isinstance(items, list):
        return GithubParseResult(
            parsed=False,
            rate_limited=bool(message) and bool(_RATE_LIMIT_RE.search(message)),
            error=message if message else "GitHub API 响应缺少 items 字段",
        )

    result: List[GithubCandidate] = []
    for i, raw_item in enumerate(items):
        if len(result) >= limit:
            break
        if not isinstance(raw_item, dict):
            continue
        login = _clean(_opt_str(raw_item, "login"))
        url = _opt_str(raw_item, "html_url")
        if not login or not url.startswith("http"):
            continue
        type_ = _clean(_opt_str(raw_item, "type"))
        snippet = type_ if type_ else "GitHub 用户"
        hit = WebSearchHit(
            title=login,
            url=url,
            snippet=snippet[:360],
            source="github-api",
        )
        result.append(GithubCandidate(hit=hit, order_index=i, followers=0))
    return GithubParseResult(items=result, parsed=True)


def parse_user_profile_api(json_text: str) -> GithubParseResult:
    """解析 /users/{login} 单对象；exact=True，followers 取自 followers 字段。"""
    root = _parse_json_object(json_text)
    if root is None:
        return GithubParseResult(parsed=False, error="GitHub API 返回的不是有效 JSON")

    login = _clean(_opt_str(root, "login"))
    url = _opt_str(root, "html_url")
    if not login:
        message = _message_of(root)
        return GithubParseResult(
            parsed=False,
            error=message if message else "用户对象缺少 login 字段",
        )

    name = _clean(_opt_str(root, "name"))
    bio = _clean(_opt_str(root, "bio"))
    followers = _opt_int(root, "followers", 0)
    public_repos = _opt_int(root, "public_repos", 0)

    snippet_parts: List[str] = []
    if name:
        snippet_parts.append(name)
    if bio:
        snippet_parts.append(bio)
    snippet_parts.append("followers " + str(followers))
    if public_repos > 0:
        snippet_parts.append("public repos " + str(public_repos))
    snippet = " · ".join(snippet_parts).strip().strip("· ").strip()

    hit = WebSearchHit(
        title=name if name else login,
        url=url if url else "https://github.com/" + login,
        snippet=snippet[:360],
        source="github-api",
    )
    return GithubParseResult(
        items=[GithubCandidate(hit=hit, followers=followers, exact=True, order_index=0)],
        parsed=True,
    )


def parse_repository_profile_api(json_text: str) -> GithubParseResult:
    """解析 /repos/{owner}/{repo} 单对象。"""
    root = _parse_json_object(json_text)
    if root is None:
        return GithubParseResult(parsed=False, error="GitHub API 返回的不是有效 JSON")

    full_name = _clean(_opt_str(root, "full_name")) or _clean(_opt_str(root, "name"))
    url = _opt_str(root, "html_url")
    if not full_name:
        message = _message_of(root)
        return GithubParseResult(
            parsed=False,
            error=message if message else "仓库对象缺少 full_name 字段",
        )

    stars = _opt_int(root, "stargazers_count", 0)
    forks = _opt_int(root, "forks_count", 0)
    language = _clean(_opt_str(root, "language"))
    description = _clean(_opt_str(root, "description"))
    updated = _opt_str(root, "updated_at")
    return GithubParseResult(
        items=[_build_repo_candidate(
            full_name=full_name,
            url=url if url else "https://github.com/" + full_name,
            stars=stars,
            forks=forks,
            updated_at=updated,
            language=language,
            description=description,
            order_index=0,
            source="github-api",
            exact=True,
        )],
        parsed=True,
    )


# -- 网页 SSR 解析 -----------------------------------------------------------


def parse_repository_search_html(html: str, limit: int = 30) -> List[GithubCandidate]:
    """仓库搜索网页 SSR：embeddedData 结果 → 递归扫描兜底 → HTML 锚点。"""
    if not html or limit <= 0:
        return []
    candidates: List[GithubCandidate] = []
    seen = set()

    root = _root_embedded_data(html)
    if root is not None:
        payload = root.get("payload") if isinstance(root, dict) else None
        route = payload.get("blackbirdSearchRoute") if isinstance(payload, dict) else None
        results = route.get("results") if isinstance(route, dict) else None
        if isinstance(results, list):
            for i, raw_item in enumerate(results):
                if len(candidates) >= limit:
                    break
                if isinstance(raw_item, dict):
                    _add_repo_result_from_embedded(raw_item, i, candidates, seen)

    if len(candidates) < limit:
        for embedded in _all_embedded_roots(html):
            def action(obj: dict) -> None:
                if len(candidates) >= limit:
                    return
                repo = obj.get("repo")
                repo = repo.get("repository") if isinstance(repo, dict) else None
                if repo is None:
                    repo = obj.get("repository")
                if not isinstance(repo, dict):
                    return
                full_name = _clean(_opt_str(repo, "full_name"))
                if not full_name:
                    owner = _clean(_opt_str(repo, "owner_login"))
                    name = _clean(_opt_str(repo, "name"))
                    if owner and name:
                        full_name = "%s/%s" % (owner, name)
                if not full_name:
                    return
                stars = _opt_int(obj, "followers", None) if obj.get("followers") is not None else None
                if stars is None:
                    stars = _opt_int(repo, "stargazers_count", 0)
                _add_repo(
                    full_name=full_name,
                    url="https://github.com/" + full_name,
                    stars=stars,
                    forks=_opt_int(repo, "forks_count", 0),
                    updated_at=_opt_str(repo, "updated_at"),
                    language=_clean(_opt_str(repo, "language")),
                    description=_clean(_opt_str(obj, "hl_trunc_description")) or _clean(_opt_str(repo, "description")),
                    order_index=len(candidates),
                    source="github-web",
                    candidates=candidates,
                    seen=seen,
                )
            _walk(embedded, 0, action)

    if len(candidates) < limit:
        _anchor_repo_links(html, limit, candidates, seen)
    return candidates[:limit]


def parse_user_search_html(html: str, limit: int = 30) -> List[GithubCandidate]:
    """用户搜索网页 SSR：embeddedData 用户条目 + HTML 锚点兜底。"""
    if not html or limit <= 0:
        return []
    candidates: List[GithubCandidate] = []
    seen = set()

    root = _root_embedded_data(html)
    if root is not None:
        payload = root.get("payload") if isinstance(root, dict) else None
        route = payload.get("blackbirdSearchRoute") if isinstance(payload, dict) else None
        results = route.get("results") if isinstance(route, dict) else None
        if isinstance(results, list):
            for i, raw_item in enumerate(results):
                if len(candidates) >= limit:
                    break
                if not isinstance(raw_item, dict):
                    continue
                login = _clean(_opt_str(raw_item, "login"))
                if not login:
                    continue
                url = _opt_str(raw_item, "html_url") or "https://github.com/" + login
                _add_user(
                    login=login,
                    url=url,
                    followers=_opt_int(raw_item, "followers", 0),
                    type_=_clean(_opt_str(raw_item, "type")),
                    order_index=i,
                    candidates=candidates,
                    seen=seen,
                )

    if len(candidates) < limit:
        for embedded in _all_embedded_roots(html):
            def action(obj: dict) -> None:
                if len(candidates) >= limit:
                    return
                login = _clean(_opt_str(obj, "login")) or _clean(_opt_str(obj, "owner_login"))
                if not login:
                    return
                url = _opt_str(obj, "html_url") or "https://github.com/" + login
                if not url.startswith("http"):
                    return
                _add_user(
                    login=login,
                    url=url,
                    followers=_opt_int(obj, "followers", 0),
                    type_=_clean(_opt_str(obj, "type")),
                    order_index=len(candidates),
                    candidates=candidates,
                    seen=seen,
                )
            _walk(embedded, 0, action)

    if len(candidates) < limit:
        for match in _ANCHOR_REPO_RE.finditer(html or ""):
            if len(candidates) >= limit:
                break
            owner, name = match.group(1), match.group(2)
            if _is_retained_segment(owner) or _is_retained_segment(name):
                continue
            # 用户锚点无法从 URL 区分仓库/用户，这里仅补全 embeddedData 缺登录名时的条目
            _add_user(
                login=owner,
                url="https://github.com/" + owner,
                followers=0,
                type_="",
                order_index=len(candidates),
                candidates=candidates,
                seen=seen,
            )
    return candidates[:limit]


def parse_code_search_html(html: str, limit: int = 30) -> List[GithubCandidate]:
    """代码搜索网页 SSR：递归扫描 embeddedData 找仓库定位 + 路径；缺失时 HTML blob 锚点兜底。"""
    if not html or limit <= 0:
        return []
    candidates: List[GithubCandidate] = []
    seen = set()

    for embedded in _all_embedded_roots(html):
        def action(obj: dict) -> None:
            if len(candidates) >= limit:
                return
            repo_obj = obj.get("repo")
            repo_obj = repo_obj.get("repository") if isinstance(repo_obj, dict) else None
            repository = obj.get("repository")
            repo = _clean(_opt_str(obj, "repo_nwo"))
            if not repo and isinstance(repo_obj, dict):
                repo = _clean(_opt_str(repo_obj, "name_with_owner"))
            if not repo and isinstance(repository, dict):
                repo = _clean(_opt_str(repository, "name_with_owner"))
            if not repo:
                return
            path = _clean(_opt_str(obj, "hl_path")) or _clean(_opt_str(obj, "path"))
            if not path:
                return
            branch = _clean(_opt_str(obj, "branch")) or "HEAD"
            url = "https://github.com/%s/blob/%s/%s" % (repo, branch, path)
            snippet = (
                _clean_highlight(_opt_str(obj, "hl_trunc_description"))
                or _clean(_opt_str(obj, "description"))
                or _clean(_opt_str(obj, "text"))
            )
            title = "%s/%s" % (repo, path)
            _add_code(title, url, snippet, len(candidates), candidates, seen)
        _walk(embedded, 0, action)

    if len(candidates) < limit:
        for match in _ANCHOR_BLOB_RE.finditer(html or ""):
            if len(candidates) >= limit:
                break
            owner, name, path = match.group(1), match.group(2), match.group(3).strip("/")
            if _is_retained_segment(owner) or _is_retained_segment(name):
                continue
            url = "https://github.com/%s/%s/blob/%s" % (owner, name, path)
            _add_code("%s/%s/%s" % (owner, name, path), url, "", len(candidates), candidates, seen)
    return candidates[:limit]


# -- 网页兜底：登录态 / 单仓库 / 单用户 --------------------------------------


def parse_github_login_from_html(html: str) -> str:
    """从 meta[name=user-login] 或 data-login 取当前 GitHub 登录名；取不到返回空串。"""
    if not html:
        return ""
    m = _META_USER_LOGIN_RE.search(html)
    if m:
        login = m.group(1) or m.group(2) or ""
        login = _clean(login)
        if login:
            return login
    m = _DATA_LOGIN_RE.search(html)
    if m:
        return _clean(m.group(1))
    return ""


def is_github_sign_in_page(html: str) -> bool:
    """判断页面是否为 GitHub 登录页（Cookie 会话失效时常见）。"""
    if not html:
        return False
    m = _TITLE_RE.search(html)
    title = m.group(1) if m else ""
    if "sign in to github" in title.lower():
        return True
    has_login_field = re.search(r'name="login"', html, re.IGNORECASE) is not None
    has_password_field = re.search(r'name="password"', html, re.IGNORECASE) is not None
    if has_login_field and has_password_field:
        return True
    has_login_id = re.search(r'id="login"', html, re.IGNORECASE) is not None
    has_password_type = re.search(r'type="password"', html, re.IGNORECASE) is not None
    return has_login_id and has_password_type


def parse_repository_html_page(html: str, owner_repo: str) -> Optional[GithubCandidate]:
    """单仓库网页兜底：og:title/og:description + star 数；取不到可识别标题时返回 None。"""
    if not html:
        return None
    m = _OG_TITLE_RE.search(html)
    title = _clean(m.group(1) or m.group(2) or "") if m else ""
    m = _OG_DESC_RE.search(html)
    description = _clean(m.group(1) or m.group(2) or "") if m else ""

    stars = 0
    m = _ARIA_STARS_RE.search(html)
    if m:
        stars = _parse_count(m.group(1))
    else:
        m = _STARS_TEXT_RE.search(html)
        if m:
            stars = _parse_count(m.group(1))

    if not title and not description and stars == 0:
        return None
    url = "https://github.com/" + owner_repo.strip("/")
    hit = WebSearchHit(
        title=title if title else owner_repo,
        url=url,
        snippet=description[:360],
        source="github-web",
    )
    return GithubCandidate(
        hit=hit,
        stars=stars,
        description=description,
        order_index=0,
        exact=True,
    )


def parse_user_html_page(html: str, login: str) -> Optional[GithubCandidate]:
    """单用户网页兜底：og:title/og:description + followers 数；取不到可识别标题时返回 None。"""
    if not html:
        return None
    m = _OG_TITLE_RE.search(html)
    title = _clean(m.group(1) or m.group(2) or "") if m else ""
    m = _OG_DESC_RE.search(html)
    description = _clean(m.group(1) or m.group(2) or "") if m else ""

    followers = 0
    m = _FOLLOWERS_TEXT_RE.search(html)
    if m:
        followers = _parse_count(m.group(1))

    if not title and not description and followers == 0:
        return None
    url = "https://github.com/" + login
    hit = WebSearchHit(
        title=title if title else login,
        url=url,
        snippet=description[:360],
        source="github-web",
    )
    return GithubCandidate(
        hit=hit,
        followers=followers,
        exact=True,
        order_index=0,
    )


# ---------------------------------------------------------------------------
# 排序层
# ---------------------------------------------------------------------------


def _login_of(candidate: GithubCandidate) -> str:
    try:
        path = urlsplit(candidate.hit.url).path.strip("/")
    except Exception:
        path = ""
    segment = path.split("/")[-1] if path else ""
    if segment:
        return segment
    return candidate.hit.title.lstrip("@").strip()


def _title_hit_bonus(terms: set, title: str) -> float:
    if not terms:
        return 0.0
    lower = (title or "").lower()
    hits = sum(1 for term in terms if term in lower)
    return hits * 0.15


def _freshness_score(updated_at: str, now_ms: int) -> float:
    optimizer = _optimizer()
    ms = optimizer["parse_published_ms"](updated_at)
    if ms is None:
        return 0.0
    age = max(0, now_ms - ms)
    if age >= _FRESHNESS_WINDOW_MS:
        return 0.0
    return 1.0 - age / float(_FRESHNESS_WINDOW_MS)


def _exact_tier(candidate: GithubCandidate, exact_login: str) -> int:
    if candidate.exact:
        return 2
    if exact_login and _login_of(candidate).lower() == exact_login:
        return 1
    return 0


def rank_repositories(
    query: str,
    candidates: List[GithubCandidate],
    limit: int,
    force_stars: bool,
    now_ms: Optional[int] = None,
) -> List[WebSearchHit]:
    """仓库排序。

    默认：原始顺序 RRF + 词面相关（覆盖率 + 标题命中加权）+ stars 对数归一化 +
    365 天线性新鲜度衰减；force_stars=True 时严格按 stars 降序，并列按 updatedAt 降序、
    原始顺序保持稳定。
    """
    optimizer = _optimizer()
    if limit <= 0 or not candidates:
        return []

    if now_ms is None:
        import time
        now_ms = int(time.time() * 1000)

    if force_stars:
        ordered = sorted(
            enumerate(candidates),
            key=lambda pair: (
                -pair[1].stars,
                -(optimizer["parse_published_ms"](pair[1].updated_at) or 0),
                pair[0],
            ),
        )
        hits = [c.hit for _, c in ordered]
        seen = set()
        result: List[WebSearchHit] = []
        for hit in hits:
            key = optimizer["canonical_url"](hit.url)
            if key in seen:
                continue
            seen.add(key)
            result.append(hit)
            if len(result) >= limit:
                break
        return result

    terms = optimizer["query_terms"](query)
    max_stars = max((c.stars for c in candidates), default=0)
    scored: List[tuple] = []
    for index, candidate in enumerate(candidates):
        hit = candidate.hit
        rrf = 1.0 / (60.0 + index + 1.0)
        coverage = optimizer["term_coverage"](query, hit)
        matched = optimizer["matched_term_count"](query, hit)
        title_bonus = _title_hit_bonus(terms, hit.title)
        lexical = coverage + title_bonus + matched * 0.05
        if max_stars > 0:
            stars_score = math.log1p(candidate.stars) / math.log1p(max_stars)
        else:
            stars_score = 0.0
        freshness = _freshness_score(candidate.updated_at, now_ms)
        score = rrf * 5.0 + lexical * 1.6 + stars_score * 0.6 + freshness * 0.25
        scored.append((index, candidate.copy(hit=hit.copy(score=score))))

    scored.sort(key=lambda pair: (-pair[1].hit.score, pair[0]))
    hits = [c.hit for _, c in scored]
    seen = set()
    result: List[WebSearchHit] = []
    for hit in hits:
        key = optimizer["canonical_url"](hit.url)
        if key in seen:
            continue
        seen.add(key)
        result.append(hit)
        if len(result) >= limit:
            break
    return result


def rank_users(
    query: str,
    candidates: List[GithubCandidate],
    limit: int,
    exact_login: str = "",
) -> List[WebSearchHit]:
    """用户排序：exact=true 或登录名与 exactLogin 大小写不敏感相等的排最前；其余 followers 降序。"""
    optimizer = _optimizer()
    if limit <= 0 or not candidates:
        return []
    exact = (exact_login or "").strip().lower()
    ordered = sorted(
        enumerate(candidates),
        key=lambda pair: (
            -_exact_tier(pair[1], exact),
            -pair[1].followers,
            pair[0],
        ),
    )
    hits = [c.hit for _, c in ordered]
    seen = set()
    result: List[WebSearchHit] = []
    for hit in hits:
        key = optimizer["canonical_url"](hit.url)
        if key in seen:
            continue
        seen.add(key)
        result.append(hit)
        if len(result) >= limit:
            break
    return result


def rank_code(query: str, candidates: List[GithubCandidate], limit: int) -> List[WebSearchHit]:
    """代码结果排序：词面相关优先，原始顺序做 RRF 基础分；canonical URL 去重并截断。"""
    optimizer = _optimizer()
    if limit <= 0 or not candidates:
        return []
    terms = optimizer["query_terms"](query)
    scored: List[tuple] = []
    for index, candidate in enumerate(candidates):
        hit = candidate.hit
        rrf = 1.0 / (60.0 + index + 1.0)
        coverage = optimizer["term_coverage"](query, hit)
        matched = optimizer["matched_term_count"](query, hit)
        title_bonus = _title_hit_bonus(terms, hit.title)
        score = rrf * 3.0 + (coverage + title_bonus + matched * 0.05) * 1.8
        scored.append((index, candidate.copy(hit=hit.copy(score=score))))

    scored.sort(key=lambda pair: (-pair[1].hit.score, pair[0]))
    hits = [c.hit for _, c in scored]
    seen = set()
    result: List[WebSearchHit] = []
    for hit in hits:
        key = optimizer["canonical_url"](hit.url)
        if key in seen:
            continue
        seen.add(key)
        result.append(hit)
        if len(result) >= limit:
            break
    return result
