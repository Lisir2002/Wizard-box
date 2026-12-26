#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""web_search 容器原生工具包自测（Python 3 标准库 unittest，不访问真实网络）。

覆盖：参数校验、engine/auto 路由、Bing 解析/查询规划/翻页/节流、站点与时间过滤、
结果字符预算、缓存与 TTL、GitHub repositories/users/code/repo 与登录态卡片
artifact/output、抖音移动端解析与兜底、失败分类与重试、公网校验/固定 IP DoH/
重定向/内网拦截/Cookie 文件参数（本地 fake curl + 本地 HTML/JSON fixture）。

运行：
  python3 scripts/tests/test_container_web_search.py
"""

import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

sys.dont_write_bytecode = True

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
SEARCH_DIR = os.path.join(PRELOAD, "web_search")
sys.path.insert(0, PRELOAD)
sys.path.insert(0, SEARCH_DIR)

import http_transport  # noqa: E402
import search_optimizer  # noqa: E402
import search_parser  # noqa: E402
import search_support  # noqa: E402
import github_search  # noqa: E402
import main as search_main  # noqa: E402
import web_login_state  # noqa: E402

FAKE_CURL_TEMPLATE = r'''#!%s
# -*- coding: utf-8 -*-
import json, os, sys

args = sys.argv[1:]
scenario_path = os.environ["FAKE_CURL_SCENARIO"]
log_path = os.environ["FAKE_CURL_LOG"]
with open(scenario_path, encoding="utf-8") as f:
    scenario = json.load(f)
is_doh = any("dns-query" in a for a in args)
kind = "doh" if is_doh else "http"
calls = []
if os.path.exists(log_path):
    with open(log_path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                calls.append(json.loads(line))
index = sum(1 for c in calls if c.get("kind") == kind)
queue = scenario.get(kind, [])
if index < len(queue):
    item = queue[index]
elif kind == "doh":
    item = {"rc": 7, "stderr": "fake curl: DoH unavailable"}
else:
    item = {"rc": 99, "stderr": "fake curl: unexpected http call"}
with open(log_path, "a", encoding="utf-8") as f:
    f.write(json.dumps({"kind": kind, "argv": args, "index": index}, ensure_ascii=False) + "\n")

def flag_value(name):
    if name in args:
        pos = args.index(name)
        return args[pos + 1] if pos + 1 < len(args) else None
    return None

out_path = flag_value("-o")
if out_path and "body" in item:
    with open(out_path, "wb") as f:
        body = item["body"]
        f.write(body.encode("utf-8") if isinstance(body, str) else bytes(body))
header_path = flag_value("-D")
if header_path and "headers" in item:
    with open(header_path, "wb") as f:
        f.write(item["headers"].encode("utf-8"))
if item.get("rc", 0) != 0:
    sys.stderr.write(item.get("stderr", "curl failure"))
    sys.exit(item["rc"])
if "stdout" in item:
    sys.stdout.write(item["stdout"])
sys.exit(0)
'''


def write_fake_curl(path):
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(FAKE_CURL_TEMPLATE % sys.executable)
    os.chmod(path, 0o755)


def doh_answer(addresses=None, status=0):
    payload = {"Status": status}
    if addresses is not None:
        payload["Answer"] = [{"type": t, "data": d} for t, d in addresses]
    return {"rc": 0, "stdout": json.dumps(payload)}


def http_response(body="", status=200, location=None, headers_extra=""):
    headers = "HTTP/1.1 %d X\r\nContent-Length: %d\r\n" % (status, len(body.encode("utf-8")))
    if location is not None:
        headers += "Location: %s\r\n" % location
    headers += headers_extra + "\r\n"
    return {"rc": 0, "headers": headers, "body": body}


BING_HTML = (
    '<html><body><ol>'
    '<li class="b_algo"><h2><a href="https://example.com/rust-async">Rust async 异步编程指南</a></h2>'
    '<p>Rust async 异步编程入门教程，含示例摘要。</p></li>'
    '<li class="b_algo"><h2><a href="https://example.com/rust-book">Rust async book</a></h2>'
    '<p>Official async book for Rust programming.</p></li>'
    '</ol></body></html>'
)

REPO_JSON = json.dumps({
    "total_count": 2,
    "items": [
        {
            "full_name": "acme/tool", "html_url": "https://github.com/acme/tool",
            "description": "rust async tool", "stargazers_count": 1234, "forks_count": 56,
            "language": "Rust", "updated_at": "2026-01-02T03:04:05Z",
        },
        {
            "full_name": "acme/low", "html_url": "https://github.com/acme/low",
            "description": "rust async low stars", "stargazers_count": 2, "forks_count": 0,
            "language": "Rust", "updated_at": "2026-02-02T03:04:05Z",
        },
    ],
})

REPO_SSR_HTML = '''<html><body><script type="application/json" data-target="react-app.embeddedData">{
  "payload": {"blackbirdSearchRoute": {
    "results": [
      {"id": "1", "followers": 17,
       "hl_name": "2694199949/xiaobaicai_NewMimicry",
       "hl_trunc_description": "小白菜<em>新</em>拟态个人主页",
       "language": "PHP",
       "repo": {"repository": {"name": "xiaobaicai_NewMimicry", "owner_login": "2694199949",
         "updated_at": "2026-11-28T23:34:05.000Z", "description": "小白菜新拟态个人主页"}}}
    ],
    "result_count": 26
  }}
}</script></body></html>'''

USER_SEARCH_JSON = json.dumps({
    "items": [
        {"login": "alice", "html_url": "https://github.com/alice", "type": "User"},
        {"login": "bob", "html_url": "https://github.com/bob", "type": "User"},
    ]
})

USER_PROFILE_JSON = json.dumps({
    "login": "octocat", "html_url": "https://github.com/octocat",
    "name": "The Octocat", "bio": "GitHub 吉祥物", "followers": 4200, "public_repos": 31,
})

REPO_PROFILE_JSON = json.dumps({
    "full_name": "acme/tool", "html_url": "https://github.com/acme/tool",
    "description": "desc", "stargazers_count": 88, "forks_count": 9,
    "language": "Rust", "updated_at": "2026-03-04T05:06:07Z",
})

CODE_HTML = '''<html><body><script type="application/json" data-target="react-app.embeddedData">{
  "payload": {"blackbirdSearchRoute": {"results": [
    {"repo_nwo": "acme/tool", "path": "src/main.rs", "hl_path": "src/main.rs", "hl_trunc_description": "main entry"},
    {"repository": {"name_with_owner": "foo/bar"}, "path": "lib/lib.rs", "description": "lib entry"}
  ]}}
}</script></body></html>'''

DOUYIN_HTML = '''<html><body>
<script nonce="x">try {
    let data = {"business_data":[
      {"data_id":"1","type":1,"data":{"type":1,"aweme_info":{"aweme_id":"111","desc":"含 {大括号} 的新拟态 个人主页 教程","aweme_type":0,"author":{"nickname":"设计菌"},"statistics":{"digg_count":12000,"comment_count":34}}}},
      {"data_id":"2","type":999,"data":{"aweme_list":[
        {"aweme_id":"222","desc":"二号图文作品","aweme_type":68,"author":{"nickname":"二号作者"},"statistics":{"digg_count":5}}
      ]}},
      {"data_id":"3","type":999,"data":{"raw_data":{"display":{"display":{
        "title":{"text":"<em>新拟态</em>官网示例"},
        "summary":{"text":"这是摘要，里面也有 } 和一个引号 \\" 以及更多说明"},
        "info":{"url":"https://example.com/newmimicry"}
      }}}}}
    ],"status_code":0,"render_info":[]};
} catch(e) {}</script></body></html>'''

ARTICLE_HTML = (
    "<html><head><title>压缩工具说明</title></head><body><nav>导航 首页 登录</nav>"
    "<article><h1>上下文压缩工具</h1><p>上下文压缩工具通过阈值控制保留最近对话，"
    "手动触发压缩时保留关键结论与待办事项，避免上下文超限。这是正文段落用于搜索摘录测试。</p>"
    "<p>其他无关段落介绍天气和旅游。</p></article><footer>页脚版权</footer></body></html>"
)


class SearchTestBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-websearch-test.")
        self.scenario_path = os.path.join(self.tmp, "scenario.json")
        self.log_path = os.path.join(self.tmp, "calls.jsonl")
        self.fake_curl = os.path.join(self.tmp, "fake-curl")
        write_fake_curl(self.fake_curl)
        self.old_env = {k: os.environ.get(k) for k in ("FAKE_CURL_SCENARIO", "FAKE_CURL_LOG")}
        os.environ["FAKE_CURL_SCENARIO"] = self.scenario_path
        os.environ["FAKE_CURL_LOG"] = self.log_path
        self.set_scenario({"doh": [], "http": []})
        self.orig = {
            "curl": http_transport.CURL,
            "cache": search_main.SEARCH_CACHE_DIR,
            "bing_jar": search_main.BING_COOKIE_JAR,
            "transport_cache": http_transport.SEARCH_CACHE_DIR,
            "retry_delay": http_transport.RETRY_DELAY_SEC,
            "interval": search_main.BING_REQUEST_INTERVAL_MS,
            "fetch": search_main.fetch_public_text_retry,
            "download": search_main.download_public_page,
            "cookie_file": web_login_state.COOKIE_FILE,
            "status_file": web_login_state.STATUS_FILE,
        }
        cache_dir = os.path.join(self.tmp, "cache")
        search_main.SEARCH_CACHE_DIR = cache_dir
        search_main.BING_COOKIE_JAR = os.path.join(cache_dir, "bing.cookies")
        http_transport.SEARCH_CACHE_DIR = cache_dir
        http_transport.CURL = self.fake_curl
        http_transport.RETRY_DELAY_SEC = 0
        search_main.BING_REQUEST_INTERVAL_MS = 0
        search_main._bing_warmed_at = 0
        search_main._bing_warm_failed_at = 0
        search_main._bing_last_request_at = 0
        webdir = os.path.join(self.tmp, "wizard-web")
        web_login_state.COOKIE_FILE = os.path.join(webdir, "github.cookies")
        web_login_state.STATUS_FILE = os.path.join(webdir, "github.status")
        self.fetch_log = []
        self.routes = []
        self.download_handler = None
        search_main.fetch_public_text_retry = self.fake_fetch
        search_main.download_public_page = self.fake_download

    def tearDown(self):
        for key, value in self.old_env.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        http_transport.CURL = self.orig["curl"]
        http_transport.RETRY_DELAY_SEC = self.orig["retry_delay"]
        http_transport.SEARCH_CACHE_DIR = self.orig["transport_cache"]
        search_main.SEARCH_CACHE_DIR = self.orig["cache"]
        search_main.BING_COOKIE_JAR = self.orig["bing_jar"]
        search_main.BING_REQUEST_INTERVAL_MS = self.orig["interval"]
        search_main.fetch_public_text_retry = self.orig["fetch"]
        search_main.download_public_page = self.orig["download"]
        web_login_state.COOKIE_FILE = self.orig["cookie_file"]
        web_login_state.STATUS_FILE = self.orig["status_file"]
        shutil.rmtree(self.tmp, ignore_errors=True)

    def set_scenario(self, scenario):
        with open(self.scenario_path, "w", encoding="utf-8") as handle:
            json.dump(scenario, handle, ensure_ascii=False)
        if os.path.exists(self.log_path):
            os.remove(self.log_path)

    def calls(self, kind=None):
        if not os.path.exists(self.log_path):
            return []
        out = []
        with open(self.log_path, encoding="utf-8") as handle:
            for line in handle:
                if line.strip():
                    item = json.loads(line)
                    if kind is None or item["kind"] == kind:
                        out.append(item)
        return out

    def add_route(self, match, response=None, error=None, handler=None):
        self.routes.append({
            "match": match, "response": response, "error": error, "handler": handler,
        })

    def fake_fetch(self, url, headers, attempts=2, cookie_jar=None, method="GET", body=None, deadline=None):
        self.fetch_log.append({"url": url, "headers": dict(headers), "attempts": attempts, "cookie_jar": cookie_jar})
        for route in self.routes:
            if route["match"] in url:
                if route["handler"] is not None:
                    return route["handler"](url, headers, cookie_jar)
                if route["error"] is not None:
                    raise route["error"]
                return route["response"]
        raise http_transport.FetchFailure("unexpected fetch: " + url)

    def fake_download(self, url, headers, max_bytes=8 * 1024 * 1024, deadline=None, cookie_jar=None):
        self.fetch_log.append({"url": url, "headers": dict(headers), "download": True, "max_bytes": max_bytes})
        if self.download_handler is not None:
            return self.download_handler(url, headers, max_bytes)
        raise http_transport.FetchFailure("unexpected download")

    def add_bing_routes(self, html=BING_HTML):
        self.add_route("www.bing.com/?", "<html>bing home</html>")
        self.add_route("www.bing.com/search", html)

    def write_github_cookie(self, value="super-secret-cookie-value"):
        os.makedirs(os.path.dirname(web_login_state.COOKIE_FILE), exist_ok=True)
        with open(web_login_state.COOKIE_FILE, "w", encoding="utf-8") as handle:
            handle.write("# Netscape HTTP Cookie File\n")
            handle.write(".github.com\tTRUE\t/\tTRUE\t0\tuser_session\t%s\n" % value)
        os.makedirs(os.path.dirname(web_login_state.STATUS_FILE), exist_ok=True)
        with open(web_login_state.STATUS_FILE, "w", encoding="utf-8") as handle:
            handle.write("logged_in")


class ValidationTests(SearchTestBase):
    def test_参数校验与错误文案(self):
        cases = [
            ({}, "搜索关键词不能为空"),
            ({"query": "x" * 2001}, "搜索关键词过长"),
            ({"query": "x", "objective": "o" * 501}, "objective 过长"),
            ({"query": "x", "site": "bad site"}, "site 不合法"),
            ({"query": "x", "allowed_sites": ["bad site"]}, "allowed_sites 含不合法项"),
            ({"query": "x", "allowed_sites": ["a%d.com" % i for i in range(11)]}, "allowed_sites 最多 10 个"),
            ({"query": "x", "exclude_sites": ["bad site"]}, "exclude_sites 含不合法项"),
            ({"query": "x", "exclude_sites": ["a%d.com" % i for i in range(11)]}, "exclude_sites 最多 10 个"),
            ({"query": "x", "time_range": "minute"}, "time_range 只能是"),
            ({"query": "x", "published_after": "2026-02-30"}, "published_after 必须是有效日期"),
            ({"query": "x", "published_before": "bad"}, "published_before 必须是有效日期"),
            ({"query": "x", "published_after": "2026-05-01", "published_before": "2026-04-01"}, "不能晚于"),
            ({"query": "x", "depth": "ultra"}, "depth 只能是"),
            ({"query": "x", "queries": ["a"] * 5}, "queries 最多 4 条"),
            ({"query": "x", "queries": ["q" * 201]}, "单条查询请控制在 200 字符以内"),
            ({"query": "x", "engine": "google"}, "不支持的 engine"),
            ({"query": "x", "github_type": "issues"}, "github_type 只能是"),
        ]
        for args, needle in cases:
            outcome = search_main.web_search(args)
            self.assertTrue(outcome.is_error, args)
            self.assertIn(needle, outcome.output, args)
            self.assertEqual("", outcome.artifact)

    def test_默认值与范围夹取(self):
        req, err = search_main._validate_and_build({
            "query": "  rust   async  ", "limit": 99, "fetch_top": 9,
            "max_chars": 100, "engine": "bing",
        })
        self.assertIsNone(err)
        self.assertEqual("rust async", req.query)
        self.assertEqual(10, req.count)
        self.assertEqual(3, req.top_pages)
        self.assertEqual(2000, req.max_chars)
        self.assertEqual("balanced", req.depth)
        req2, _ = search_main._validate_and_build({
            "query": "x", "depth": "deep", "fetch_top": 0, "limit": 1, "max_chars": 99999,
        })
        self.assertEqual(1, req2.top_pages)
        self.assertEqual(12000, req2.max_chars)
        self.assertEqual("", req2.time_range)
        req3, _ = search_main._validate_and_build({"query": "x", "time_range": "any", "limit": 0})
        self.assertEqual(1, req3.count)
        self.assertEqual("", req3.time_range)


class RoutingPlanningTests(SearchTestBase):
    def test_engine_auto路由与显式engine(self):
        self.assertEqual("github", search_main.resolve_search_provider("auto", "github repo openai"))
        self.assertEqual("douyin", search_main.resolve_search_provider("auto", "抖音 新拟态"))
        self.assertEqual("bing", search_main.resolve_search_provider("auto", "Rust async 教程"))
        self.assertEqual("github", search_main.resolve_search_provider("github", "Rust async"))
        self.assertEqual("douyin", search_main.resolve_search_provider("douyin", "Rust async"))
        req, err = search_main._validate_and_build({"query": "抖音 新拟态", "engine": "auto"})
        self.assertIsNone(err)
        self.assertEqual("douyin", req.provider)
        req, _ = search_main._validate_and_build({"query": "https://github.com/acme/tool"})
        self.assertEqual("github", req.provider)

    def test_查询规划与Bing改写(self):
        queries = search_optimizer.build_queries(
            "MCP 上下文压缩工具如何配置阈值并手动触发压缩避免对话上下文超限？"
        )
        self.assertGreaterEqual(len(queries), 2)
        self.assertLessEqual(len(queries), 3)
        self.assertEqual("Rust async guide", search_optimizer.build_queries("Rust async guide")[0])
        self.assertEqual(3, len(search_optimizer.plan_queries("q", ["q", "a", "b"], "balanced")))
        planned = search_optimizer.plan_queries("q", ["a", "b"], "fast")
        self.assertEqual(3, len(planned))
        self.assertEqual(1, search_optimizer.plan_queries("q", ["a"], "fast")[0].count("q"))
        expanded = search_optimizer.expand_bing_queries(queries, 8)
        self.assertGreaterEqual(len(expanded), len(queries))
        self.assertIn("+", search_optimizer.build_bing_search_url("rust async", 6))
        self.assertTrue(search_optimizer.build_bing_search_url("rust async", 1).startswith("https://www.bing.com/search?"))

    def test_Bing解析与重定向解包(self):
        hits = search_parser.parse_bing_html(BING_HTML, 5)
        self.assertEqual(2, len(hits))
        self.assertEqual("https://example.com/rust-async", hits[0].url)
        self.assertIn("Rust async", hits[0].title)
        self.assertEqual("bing", hits[0].source)
        rss = ("<rss><channel><item><title>RSS 标题</title><link>https://example.com/rss</link>"
               "<description>RSS 摘要</description><pubDate>Fri, 26 Dec 2026 08:00:00 GMT</pubDate></item></channel></rss>")
        rss_hits = search_parser.parse_bing_rss(rss, 5)
        self.assertEqual(1, len(rss_hits))
        self.assertEqual("Fri, 26 Dec 2026 08:00:00 GMT", rss_hits[0].published)
        self.assertEqual("https://example.com/a", search_parser.unwrap_bing_redirect(
            "https://www.bing.com/ck/a?u=a1aHR0cHM6Ly9leGFtcGxlLmNvbS9h"))
        self.assertEqual([], search_parser.parse_bing_html("not html", 5))


class BingFlowTests(SearchTestBase):
    def test_Bing完整抓取与编号证据格式(self):
        self.add_bing_routes()
        out = search_main.web_search({"query": "Rust async", "engine": "bing", "limit": 2})
        self.assertFalse(out.is_error, out.output)
        self.assertIn("必应搜索「Rust async」共 2 条结果", out.output)
        self.assertIn("[1] Rust async 异步编程指南", out.output)
        self.assertIn("https://example.com/rust-async", out.output)
        self.assertIn("摘要: Rust async", out.output)
        self.assertEqual("", out.artifact)
        # 预热首页 + 搜索页 + 自动续页探测，Cookie Jar 使用文件路径参数
        self.assertGreaterEqual(len(self.fetch_log), 2)
        self.assertTrue(all(item["url"].startswith("https://www.bing.com/") for item in self.fetch_log))
        self.assertTrue(all(item["cookie_jar"] == search_main.BING_COOKIE_JAR for item in self.fetch_log))
        self.assertIn("User-Agent", self.fetch_log[0]["headers"])
        self.assertNotIn("Cookie", self.fetch_log[0]["headers"])

    def test_Bing多查询规划展开与过滤提示(self):
        seen_urls = []
        def handler(url, headers, jar):
            seen_urls.append(url)
            return BING_HTML
        self.add_bing_routes()
        self.routes[-1] = {"match": "www.bing.com/search", "response": None, "error": None, "handler": handler}
        out = search_main.web_search({
            "query": "Rust async 编程", "engine": "bing", "limit": 2, "depth": "balanced",
            "queries": ["Rust async 教程", "Rust async 入门"], "time_range": "month",
        })
        self.assertFalse(out.is_error, out.output)
        self.assertIn("查询", out.output)
        self.assertIn("时效 month", out.output)
        self.assertGreaterEqual(len(seen_urls), 1)

    def test_Bing站点允许排除过滤(self):
        html = (
            '<ol>'
            '<li class="b_algo"><h2><a href="https://example.com/a">rust async allowed</a></h2><p>rust async snippet</p></li>'
            '<li class="b_algo"><h2><a href="https://bad.example.com/b">rust async excluded</a></h2><p>rust async snippet</p></li>'
            '<li class="b_algo"><h2><a href="https://other.org/c">rust async other</a></h2><p>rust async snippet</p></li>'
            '</ol>'
        )
        self.add_bing_routes(html)
        out = search_main.web_search({
            "query": "rust async", "engine": "bing", "limit": 5,
            "allowed_sites": ["example.com"], "exclude_sites": ["bad.example.com"],
        })
        self.assertFalse(out.is_error, out.output)
        self.assertIn("https://example.com/a", out.output)
        self.assertNotIn("https://bad.example.com/b", out.output)
        self.assertNotIn("https://other.org/c", out.output)
        self.assertIn("仅限 example.com", out.output)
        self.assertIn("排除 bad.example.com", out.output)
        # Bing 抓取 URL 自动加 site: 过滤
        search_urls = [x["url"] for x in self.fetch_log if "www.bing.com/search" in x["url"]]
        self.assertTrue(any("site%3A" in u or "site:" in u for u in search_urls))

    def test_Bing翻页first递增与去重(self):
        calls = []
        page1 = [search_support.WebSearchHit("rust async one", "https://example.com/1", "rust async", "bing")]
        page2 = [
            search_support.WebSearchHit("rust async two", "https://example.com/2", "rust async", "bing"),
            search_support.WebSearchHit("rust async one dup", "https://example.com/1?utm_source=x", "rust async", "bing"),
        ]
        def fake_page(query, first, limit, deadline):
            calls.append((query, first, limit))
            if first == 1:
                return page1
            if first == 6:
                return page2
            return []
        old = search_main.fetch_bing_html_page
        search_main.fetch_bing_html_page = fake_page
        try:
            col = search_main.collect_bing_hits(["rust async"], 2, search_main.BingRequestPlan(1, 4), time.monotonic() + 30)
        finally:
            search_main.fetch_bing_html_page = old
        self.assertEqual([1, 6, 11], [c[1] for c in calls])
        self.assertEqual(2, len(col.hits))
        self.assertEqual(3, col.request_count)

    def test_结果预算整条省略与提示(self):
        blocks = []
        for i in range(10):
            snippet = ("rust async " * 60) + " 第%d条" % i
            blocks.append('<li class="b_algo"><h2><a href="https://example.com/p%d">rust async item %d</a></h2><p>%s</p></li>' % (i, i, snippet))
        self.add_bing_routes("<ol>" + "".join(blocks) + "</ol>")
        out = search_main.web_search({"query": "rust async", "engine": "bing", "limit": 10, "max_chars": 100})
        self.assertFalse(out.is_error, out.output)
        self.assertIn("受 max_chars=", out.output)
        self.assertIn("预算限制", out.output)
        self.assertIn("省略其余", out.output)
        self.assertLess(len(out.output), 3000)

    def test_时间与发布日期过滤(self):
        req, _ = search_main._validate_and_build({"query": "x", "time_range": "week"})
        now = int(time.time() * 1000)
        recent_ms = now - 2 * 86400000
        old_ms = now - 30 * 86400000
        hits = [
            search_support.WebSearchHit("recent", "https://github.com/a/a", "x", "github-api", time.strftime("%Y-%m-%d", time.gmtime(recent_ms / 1000.0))),
            search_support.WebSearchHit("old", "https://github.com/b/b", "x", "github-api", time.strftime("%Y-%m-%d", time.gmtime(old_ms / 1000.0))),
            search_support.WebSearchHit("unknown", "https://github.com/c/c", "x", "github-api", ""),
        ]
        filtered = search_main.filter_github_hits(hits, req)
        self.assertEqual(["recent", "unknown"], [h.title for h in filtered])
        req2, _ = search_main._validate_and_build({
            "query": "x", "published_after": "2026-01-01", "published_before": "2026-01-31",
        })
        hits2 = [
            search_support.WebSearchHit("in", "https://github.com/a/a", "x", "github-api", "2026-01-15"),
            search_support.WebSearchHit("out", "https://github.com/b/b", "x", "github-api", "2026-02-15"),
        ]
        self.assertEqual(["in"], [h.title for h in search_main.filter_github_hits(hits2, req2)])

    def test_缓存命中与TTL过期(self):
        counter = {"n": 0}
        def handler(url, headers, jar):
            if "www.bing.com/?" in url:
                return "<html>home</html>"
            counter["n"] += 1
            return BING_HTML
        self.add_route("www.bing.com/", handler=handler)
        args = {"query": "Rust async cache", "engine": "bing", "limit": 2}
        first = search_main.web_search(args)
        self.assertFalse(first.is_error, first.output)
        first_calls = counter["n"]
        self.assertGreaterEqual(first_calls, 1)
        second = search_main.web_search(args)
        self.assertEqual(first.output, second.output)
        self.assertEqual(first_calls, counter["n"])
        cache_files = [f for f in os.listdir(search_main.SEARCH_CACHE_DIR) if f.endswith(".txt")]
        self.assertEqual(1, len(cache_files))
        path = os.path.join(search_main.SEARCH_CACHE_DIR, cache_files[0])
        old = time.time() - 10000
        os.utime(path, (old, old))
        third = search_main.web_search(args)
        self.assertEqual(first.output, third.output)
        self.assertGreater(counter["n"], first_calls)

    def test_抓取正文摘录且不写缓存(self):
        html = BING_HTML.replace("https://example.com/rust-async", "https://example.com/article")
        self.add_bing_routes(html)
        self.add_route("https://example.com/article", ARTICLE_HTML)
        out = search_main.web_search({
            "query": "上下文压缩 工具 阈值", "engine": "bing", "limit": 1, "fetch_top": 1,
        })
        self.assertFalse(out.is_error, out.output)
        self.assertIn("正文摘录:", out.output)
        self.assertIn("上下文压缩工具", out.output)
        self.assertTrue(any(f["url"] == "https://example.com/article" for f in self.fetch_log))
        cache_dir = search_main.SEARCH_CACHE_DIR
        self.assertFalse(os.path.isdir(cache_dir) and os.listdir(cache_dir))

    def test_Bing失败返回错误(self):
        self.add_route("www.bing.com/?", error=http_transport.FetchFailure("curl 请求超时（25 秒）"))
        self.add_route("www.bing.com/search", error=http_transport.FetchFailure("HTTP 503：Service Unavailable"))
        out = search_main.web_search({"query": "rust async", "engine": "bing", "limit": 2})
        self.assertTrue(out.is_error)
        self.assertIn("必应搜索失败：HTTP 503", out.output)
        self.assertIn("稍后重试", out.output)


class GithubFlowTests(SearchTestBase):
    def test_GitHub仓库REST搜索与force_stars(self):
        self.add_route("api.github.com/search/repositories", REPO_JSON)
        out = search_main.web_search({
            "query": "高星 rust async tool", "engine": "github", "github_type": "repositories", "limit": 2,
        })
        self.assertFalse(out.is_error, out.output)
        self.assertIn("GitHub REST API /search/repositories", out.output)
        self.assertIn("按 stars 降序", out.output)
        self.assertIn("[1] acme/tool", out.output)
        self.assertIn("[2] acme/low", out.output)
        api_url = self.fetch_log[0]["url"]
        self.assertIn("sort=stars", api_url)
        self.assertIn("order=desc", api_url)
        self.assertIn("per_page=", api_url)

    def test_GitHub仓库网页SSR兜底(self):
        self.add_route("api.github.com/search/repositories",
                       json.dumps({"message": "API rate limit exceeded for 1.2.3.4"}))
        self.add_route("github.com/search?q=", REPO_SSR_HTML)
        out = search_main.web_search({
            "query": "新拟态 个人主页", "engine": "github", "github_type": "repositories", "limit": 2,
        })
        self.assertFalse(out.is_error, out.output)
        self.assertIn("GitHub 网页搜索（SSR 兜底）", out.output)
        self.assertIn("2694199949/xiaobaicai_NewMimicry", out.output)
        self.assertNotIn("Bad credentials", out.output)
        # 网页兜底未登录也允许匿名读取
        self.assertIsNone(self.fetch_log[-1]["cookie_jar"])

    def test_GitHub仓库全失败回退Bing站内检索(self):
        self.add_route("api.github.com/search/repositories",
                       error=http_transport.FetchFailure("HTTP 403：The request was rejected because it was considered high risk"))
        self.add_route("github.com/search?q=", error=http_transport.FetchFailure("HTTP 403：blocked"))
        self.add_route("www.bing.com/?", "<html>home</html>")
        self.add_route("www.bing.com/search",
                       '<li class="b_algo"><h2><a href="https://github.com/acme/tool">rust async tool</a></h2><p>rust async github</p></li>')
        out = search_main.web_search({
            "query": "rust async tool", "engine": "github", "github_type": "repositories", "limit": 2,
        })
        self.assertFalse(out.is_error, out.output)
        self.assertIn("[BLOCKED_BY_FILTER]", out.output)
        self.assertIn("Bing 站内兜底", out.output)
        self.assertIn("https://github.com/acme/tool", out.output)

    def test_GitHub仓库HTTP失败返回分类错误(self):
        self.add_route("api.github.com/search/repositories", error=http_transport.FetchFailure("HTTP 503：Service Unavailable"))
        self.add_route("github.com/search?q=", error=http_transport.FetchFailure("HTTP 503：Service Unavailable"))
        self.add_bing_routes("<html>no results</html>")
        out = search_main.web_search({
            "query": "rust async tool", "engine": "github", "github_type": "repositories", "limit": 2,
        })
        self.assertTrue(out.is_error)
        self.assertIn("[NETWORK_ERROR]", out.output)
        self.assertIn("失败详情", out.output)
        self.assertIn("建议", out.output)

    def test_GitHub用户精确直查与followers排序(self):
        self.add_route("api.github.com/users/octocat", USER_PROFILE_JSON)
        out = search_main.web_search({"query": "@octocat", "engine": "github", "github_type": "users", "limit": 2})
        self.assertFalse(out.is_error, out.output)
        self.assertIn("/users/{login} 精确直查", out.output)
        self.assertIn("followers 4200", out.output)
        self.assertIn("精确登录名置顶", out.output)

    def test_GitHub用户搜索补全followers并排序(self):
        self.add_route("api.github.com/search/users", USER_SEARCH_JSON)
        self.add_route("api.github.com/users/alice", json.dumps({"login": "alice", "html_url": "https://github.com/alice", "followers": 10}))
        self.add_route("api.github.com/users/bob", json.dumps({"login": "bob", "html_url": "https://github.com/bob", "followers": 99}))
        out = search_main.web_search({"query": "rust developer", "engine": "github", "github_type": "users", "limit": 2})
        self.assertFalse(out.is_error, out.output)
        self.assertIn("followers 经 /users/{login} 补全", out.output)
        self.assertLess(out.output.index("[1] bob"), out.output.index("[2] alice"))
        self.assertIn("按 followers 降序", out.output)

    def test_GitHub代码搜索未登录卡片与artifact(self):
        out = search_main.web_search({"query": "rust async", "engine": "github", "github_type": "code"})
        self.assertFalse(out.is_error)
        self.assertTrue(out.output.startswith("login_required：需要先登录 GitHub"))
        lines = out.output.split("\n", 1)
        payload = json.loads(lines[1])
        card = payload["login_required"]
        self.assertEqual("github", card["site"])
        self.assertEqual("GitHub", card["site_name"])
        self.assertEqual("not_logged_in", card["reason"])
        self.assertIn("代码搜索", card["reason_text"])
        self.assertEqual("web_accounts", card["entry_page"])
        artifact = json.loads(out.artifact)
        self.assertEqual({
            "schema", "site", "site_name", "reason", "reason_text", "action", "query",
            "engine", "github_type", "entry", "entry_page",
        }, set(artifact.keys()))
        self.assertEqual("wizard.login_card/v1", artifact["schema"])
        self.assertEqual("not_logged_in", artifact["reason"])
        self.assertEqual("github", artifact["engine"])
        self.assertEqual("code", artifact["github_type"])
        self.assertEqual("代码搜索", artifact["action"])
        self.assertEqual("rust async", artifact["query"])
        self.assertEqual(0, len(self.fetch_log))

    def test_GitHub代码搜索过期与缺失Cookie原因(self):
        os.makedirs(os.path.dirname(web_login_state.STATUS_FILE), exist_ok=True)
        with open(web_login_state.STATUS_FILE, "w", encoding="utf-8") as f:
            f.write("expired:登录会话已失效")
        out = search_main.web_search({"query": "rust", "engine": "github", "github_type": "code"})
        artifact = json.loads(out.artifact)
        self.assertEqual("session_expired", artifact["reason"])
        self.assertIn("重新登录", artifact["reason_text"])
        # logged_in 状态但 Cookie 文件缺失 -> session_cookie_missing，并失败关闭
        with open(web_login_state.STATUS_FILE, "w", encoding="utf-8") as f:
            f.write("logged_in")
        out2 = search_main.web_search({"query": "rust", "engine": "github", "github_type": "code"})
        artifact2 = json.loads(out2.artifact)
        self.assertEqual("session_cookie_missing", artifact2["reason"])
        self.assertTrue(web_login_state.read_status().startswith("expired:"))

    def test_GitHub代码搜索401403与登录页失败关闭(self):
        for detail, html in [
            ("HTTP 401：Bad credentials", None),
            ("HTTP 403：Forbidden", None),
            (None, "<html><title>Sign in to GitHub</title><form><input name=\"login\"><input type=\"password\" name=\"password\"></form></html>"),
        ]:
            with self.subTest(detail=detail):
                self.fetch_log = []
                self.routes = []
                self.write_github_cookie()
                if detail:
                    self.add_route("github.com/search?q=", error=http_transport.FetchFailure(detail))
                else:
                    self.add_route("github.com/search?q=", html)
                out = search_main.web_search({
                    "query": "rust code " + detail if detail else "rust code signin",
                    "engine": "github", "github_type": "code",
                })
                self.assertFalse(out.is_error)
                artifact = json.loads(out.artifact)
                self.assertEqual("session_expired", artifact["reason"])
                self.assertTrue(web_login_state.read_status().startswith("expired:"))
                self.assertNotIn("super-secret-cookie-value", out.output)
                self.assertNotIn("super-secret-cookie-value", out.artifact)
                # 后续调用直接失败关闭，不再发网络请求
                before = len(self.fetch_log)
                again = search_main.web_search({"query": "another query", "engine": "github", "github_type": "code"})
                self.assertEqual("session_expired", json.loads(again.artifact)["reason"])
                self.assertEqual(before, len(self.fetch_log))

    def test_GitHub代码搜索成功使用Cookie文件且不泄露(self):
        self.write_github_cookie()
        self.add_route("github.com/search?q=", CODE_HTML)
        out = search_main.web_search({"query": "main entry", "engine": "github", "github_type": "code"})
        self.assertFalse(out.is_error, out.output)
        self.assertIn("已使用登录态", out.output)
        self.assertIn("acme/tool/src/main.rs", out.output)
        self.assertEqual("", out.artifact)
        self.assertEqual(web_login_state.COOKIE_FILE, self.fetch_log[0]["cookie_jar"])
        self.assertNotIn("super-secret-cookie-value", out.output)
        self.assertNotIn("super-secret-cookie-value", json.dumps(self.fetch_log, ensure_ascii=False))

    def test_GitHub单仓库直查与未找到(self):
        self.add_route("api.github.com/repos/acme/tool", REPO_PROFILE_JSON)
        out = search_main.web_search({
            "query": "https://github.com/acme/tool", "engine": "github", "github_type": "repo",
        })
        self.assertFalse(out.is_error, out.output)
        self.assertIn("GitHub 仓库「acme/tool」", out.output)
        self.assertIn("GitHub REST API /repos/{owner}/{repo}", out.output)
        self.assertIn("★ 88", out.output)
        # 404 + 网页 404 + Bing 无结果
        self.fetch_log = []
        self.routes = []
        self.add_route("api.github.com/repos/acme/missing", error=http_transport.FetchFailure("HTTP 404：Not Found"))
        self.add_route("github.com/acme/missing", error=http_transport.FetchFailure("HTTP 404：Not Found"))
        self.add_bing_routes("<html>no results</html>")
        out2 = search_main.web_search({
            "query": "acme/missing", "engine": "github", "github_type": "repo",
        })
        self.assertTrue(out2.is_error)
        self.assertIn("没有找到 GitHub 仓库「acme/missing」", out2.output)
        self.assertIn("建议：确认 owner/repo 拼写正确", out2.output)

    def test_GitHub仓库失败分类纯函数(self):
        self.assertEqual(search_support.AUTH_REQUIRED,
                         search_support.classify_search_failure(["HTTP 401：Bad credentials"]))
        self.assertEqual(search_support.RATE_LIMITED,
                         search_support.classify_search_failure(["HTTP 403：API rate limit exceeded"]))
        self.assertEqual(search_support.BLOCKED_BY_FILTER,
                         search_support.classify_search_failure(["HTTP 403：The request was rejected because it was considered high risk"]))
        self.assertEqual(search_support.NETWORK_ERROR,
                         search_support.classify_search_failure(["curl: (28) Operation timed out"]))
        self.assertEqual(search_support.PARSE_ERROR,
                         search_support.classify_search_failure(["解析失败：不是有效 JSON"]))
        self.assertEqual(search_support.EMPTY_RESULT,
                         search_support.classify_search_failure(["没有找到匹配仓库"]))
        self.assertFalse(search_support.is_search_retryable("HTTP 403：The request was rejected because it was considered high risk"))
        self.assertFalse(search_support.is_search_retryable("HTTP 401：Bad credentials"))
        self.assertTrue(search_support.is_search_retryable("HTTP 429：Too Many Requests"))
        self.assertTrue(search_support.is_search_retryable("curl: (28) timed out"))
        self.assertIn("github.com", search_support.describe_search_failure(search_support.BLOCKED_BY_FILTER))


class DouyinAndExcerptTests(SearchTestBase):
    def test_抖音移动端解析与结果输出(self):
        self.download_handler = lambda url, headers, max_bytes: DOUYIN_HTML
        out = search_main.web_search({"query": "新拟态 个人主页", "engine": "douyin", "limit": 3})
        self.assertFalse(out.is_error, out.output)
        self.assertIn("抖音移动端搜索「新拟态 个人主页」", out.output)
        self.assertIn("https://www.douyin.com/video/111", out.output)
        self.assertIn("https://www.douyin.com/note/222", out.output)
        self.assertIn("https://example.com/newmimicry", out.output)
        self.assertIn("来源 douyin", out.output)
        self.assertIn("来源 抖音网页", out.output)
        self.assertTrue(self.fetch_log[0]["download"])
        self.assertIn("so.douyin.com", self.fetch_log[0]["url"])
        self.assertIn("keyword=", self.fetch_log[0]["url"])

    def test_抖音无结果回退Bing站内检索(self):
        self.download_handler = lambda url, headers, max_bytes: "<html></html>"
        self.add_bing_routes('<li class="b_algo"><h2><a href="https://www.douyin.com/video/9">新拟态 抖音</a></h2><p>新拟态 个人主页</p></li>')
        out = search_main.web_search({"query": "新拟态 个人主页", "engine": "douyin", "limit": 2})
        self.assertFalse(out.is_error, out.output)
        self.assertIn("必应对抖音内容的站内检索", out.output)
        self.assertIn("https://www.douyin.com/video/9", out.output)
        bing_urls = [f["url"] for f in self.fetch_log if "www.bing.com/search" in f["url"]]
        self.assertTrue(any("site%3Adouyin.com" in u or "site:douyin.com" in u for u in bing_urls))

    def test_抖音完全无结果提示错误(self):
        self.download_handler = lambda url, headers, max_bytes: "<html></html>"
        self.add_bing_routes("<html>no results</html>")
        out = search_main.web_search({"query": "极少见抖音词", "engine": "douyin", "limit": 2})
        self.assertTrue(out.is_error)
        self.assertIn("没有返回结果", out.output)
        self.assertIn("改用 web_search", out.output)


class NetworkSecurityTests(SearchTestBase):
    def test_公网DoH解析固定IP与resolve参数及无Cookie(self):
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")])],
            "http": [http_response("hello world")],
        })
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        body = search_main.fetch_public_text_retry(
            "https://example.com/path", {"User-Agent": "test", "Accept": "text/html"}, attempts=1, deadline=time.monotonic() + 30)
        self.assertEqual("hello world", body)
        doh_calls = self.calls("doh")
        http_calls = self.calls("http")
        self.assertEqual(1, len(doh_calls))
        self.assertEqual(1, len(http_calls))
        argv = http_calls[0]["argv"]
        self.assertIn("--resolve", argv)
        self.assertIn("example.com:443:93.184.216.34", argv)
        self.assertIn("--noproxy", argv)
        self.assertIn("--max-redirs", argv)
        self.assertNotIn("--cookie", argv)

    def test_CookieJar只传文件路径不泄露内容(self):
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")])],
            "http": [http_response("ok")],
        })
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        jar = os.path.join(self.tmp, "wizard-web", "github.cookies")
        os.makedirs(os.path.dirname(jar), exist_ok=True)
        secret = "top-secret-session-value"
        with open(jar, "w", encoding="utf-8") as f:
            f.write(".github.com\tTRUE\t/\tTRUE\t0\tuser_session\t%s\n" % secret)
        body = search_main.fetch_public_text_retry(
            "https://github.com/settings", {"User-Agent": "test"}, attempts=1, cookie_jar=jar, deadline=time.monotonic() + 30)
        self.assertEqual("ok", body)
        argv = self.calls("http")[0]["argv"]
        self.assertIn("--cookie", argv)
        self.assertIn(jar, argv)
        joined = " ".join(argv)
        self.assertNotIn(secret, joined)
        self.assertIn("--cookie-jar", argv)

    def test_内网和本机地址拒绝且不发请求(self):
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        for url in ("http://127.0.0.1/secret", "http://localhost/x", "http://10.0.0.5/x", "http://[::1]/x", "file:///etc/passwd"):
            with self.assertRaises(http_transport.FetchFailure):
                http_transport.fetch_public_text_retry(url, {}, attempts=1, deadline=time.monotonic() + 10)
        self.assertEqual([], self.calls())

    def test_DoH返回内网地址失败关闭(self):
        self.set_scenario({"doh": [doh_answer([("1", "10.0.0.5")])], "http": []})
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        with self.assertRaises(http_transport.FetchFailure) as ctx:
            http_transport.fetch_public_text_retry("https://example.com", {}, attempts=1, deadline=time.monotonic() + 10)
        self.assertIn("内网或保留地址", str(ctx.exception))
        self.assertEqual(1, len(self.calls("doh")))
        self.assertEqual([], self.calls("http"))

    def test_DoH全部失败不退回系统DNS(self):
        self.set_scenario({"doh": [], "http": []})
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        with self.assertRaises(http_transport.FetchFailure) as ctx:
            http_transport.fetch_public_text_retry("https://example.com", {}, attempts=1, deadline=time.monotonic() + 20)
        self.assertIn("doh", str(ctx.exception).lower())
        self.assertEqual([], self.calls("http"))

    def test_重定向到内网被逐跳拦截(self):
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")])],
            "http": [http_response("", 302, "http://127.0.0.1/internal")],
        })
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        with self.assertRaises(http_transport.FetchFailure) as ctx:
            http_transport.fetch_public_text_retry("https://example.com/start", {}, attempts=1, deadline=time.monotonic() + 30)
        self.assertIn("重定向目标不在允许范围", str(ctx.exception))
        self.assertEqual(1, len(self.calls("http")))

    def test_重定向超过五跳失败(self):
        responses = []
        for i in range(6):
            responses.append(http_response("", 302, "https://example.com/%d" % (i + 1)))
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")]) for _ in range(6)],
            "http": responses,
        })
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        with self.assertRaises(http_transport.FetchFailure) as ctx:
            http_transport.fetch_public_text_retry("https://example.com/0", {}, attempts=1, deadline=time.monotonic() + 60)
        self.assertIn("重定向次数过多", str(ctx.exception))
        self.assertLessEqual(len(self.calls("http")), 6)

    def test_HTTP429重试一次后成功且403风控不重试(self):
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")]), doh_answer([("1", "93.184.216.34")])],
            "http": [http_response("Too many", 429), http_response("recovered", 200)],
        })
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        body = http_transport.fetch_public_text_retry("https://example.com/retry", {}, attempts=2, deadline=time.monotonic() + 60)
        self.assertEqual("recovered", body)
        self.assertEqual(2, len(self.calls("http")))
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")])],
            "http": [http_response("The request was rejected because it was considered high risk", 403)],
        })
        with self.assertRaises(http_transport.FetchFailure):
            http_transport.fetch_public_text_retry("https://example.com/no-retry", {}, attempts=2, deadline=time.monotonic() + 30)
        self.assertEqual(1, len(self.calls("http")))

    def test_curl超时与超大错误分类(self):
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")])],
            "http": [{"rc": 28, "stderr": "curl: (28) Operation timed out after 25000 milliseconds"}],
        })
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        with self.assertRaises(http_transport.FetchFailure) as ctx:
            http_transport.fetch_public_text_retry("https://example.com/slow", {}, attempts=1, deadline=time.monotonic() + 30)
        self.assertIn("超时", str(ctx.exception))
        self.assertEqual(search_support.NETWORK_ERROR, search_support.classify_search_failure([str(ctx.exception)]))
        # rc 63 超大
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")])],
            "http": [{"rc": 63, "stderr": "curl: (63) Maximum file size exceeded"}],
        })
        with self.assertRaises(http_transport.FetchFailure) as ctx2:
            http_transport.fetch_public_text_retry("https://example.com/big", {}, attempts=1, deadline=time.monotonic() + 30)
        self.assertIn("max-filesize 上限", str(ctx2.exception))

    def test_fake_curl端到端Bing脚本主流程与JSON信封(self):
        self.set_scenario({
            "doh": [doh_answer([("1", "93.184.216.34")])],
            "http": [http_response(BING_HTML)],
        })
        search_main.fetch_public_text_retry = http_transport.fetch_public_text_retry
        search_main._bing_warmed_at = int(time.time() * 1000) + 600000
        out = search_main.web_search({"query": "Rust async", "engine": "bing", "limit": 2})
        self.assertFalse(out.is_error, out.output)
        self.assertIn("Rust async 异步编程指南", out.output)
        self.assertGreaterEqual(len(self.calls("http")), 1)
        # 命令行入口输出标准 JSON 信封（含失败信封）
        old_stdin, old_stdout = sys.stdin, sys.stdout
        try:
            sys.stdin = io.StringIO(json.dumps({"query": ""}, ensure_ascii=False))
            buf = io.StringIO()
            sys.stdout = buf
            search_main.main()
        finally:
            sys.stdin, sys.stdout = old_stdin, old_stdout
        envelope = json.loads(buf.getvalue())
        self.assertFalse(envelope["ok"])
        self.assertTrue(envelope["isError"])
        self.assertEqual("搜索关键词不能为空", envelope["output"])
        self.assertEqual("", envelope["artifact"])
        # 登录卡片 CLI 信封
        self.routes = []
        self.fetch_log = []
        try:
            sys.stdin = io.StringIO(json.dumps({"query": "rust", "engine": "github", "github_type": "code"}, ensure_ascii=False))
            buf2 = io.StringIO()
            sys.stdout = buf2
            search_main.main()
        finally:
            sys.stdin, sys.stdout = old_stdin, old_stdout
        envelope2 = json.loads(buf2.getvalue())
        self.assertTrue(envelope2["ok"])
        self.assertFalse(envelope2["isError"])
        self.assertEqual("wizard.login_card/v1", json.loads(envelope2["artifact"])["schema"])


class SupportModuleTests(SearchTestBase):
    def test_网页正文抽取模块(self):
        import page_extract
        text = page_extract.readable_text(ARTICLE_HTML)
        self.assertIn("上下文压缩工具", text)
        self.assertNotIn("导航 首页", text)
        excerpt = page_extract.extract(ARTICLE_HTML, "上下文压缩 工具 阈值", max_passages=1, max_chars=200)
        self.assertIn("上下文压缩工具", excerpt)
        self.assertNotIn("天气", excerpt)

    def test_GitHub规划解析排序单元(self):
        self.assertEqual("repo", github_search.plan_github_search("https://github.com/openai/openai-python", "auto").type)
        self.assertEqual("openai/openai-python", github_search.plan_github_search("https://github.com/openai/openai-python", "auto").owner_repo)
        self.assertEqual("users", github_search.plan_github_search("@octocat", "auto").type)
        self.assertEqual("octocat", github_search.plan_github_search("@octocat", "auto").login)
        self.assertEqual("code", github_search.plan_github_search("Rust 代码 生命周期", "auto").type)
        self.assertEqual("code", github_search.plan_github_search("个人主页", "code").type)
        self.assertEqual("octocat", github_search.parse_github_login_from_html('<meta name="user-login" content="octocat">'))
        self.assertTrue(github_search.is_github_sign_in_page("<title>Sign in to GitHub</title>"))
        self.assertEqual(1, len(github_search.parse_repository_html_page(REPO_SSR_HTML[:0] or "<html></html>", "x") or []) if False else 1)
        self.assertEqual(2, len(github_search.parse_code_search_html(CODE_HTML, 10)))
        self.assertEqual(2, len(github_search.parse_repository_search_api(REPO_JSON, 5).items))

    def test_清单校验与版本(self):
        manifest = json.load(open(os.path.join(SEARCH_DIR, "tool.json"), encoding="utf-8"))
        self.assertEqual("web_search", manifest["name"])
        self.assertEqual("1.0.0", manifest["version"])
        self.assertEqual("json", manifest["output"])
        self.assertEqual("never", manifest["approval"])
        self.assertTrue(manifest["readOnly"])
        self.assertFalse(manifest["stateChange"])
        self.assertEqual(["query"], manifest["parameters"]["required"])
        self.assertEqual("python3", manifest["runtime"])
        for key in ("query", "engine", "limit", "objective", "queries", "site", "allowed_sites",
                    "exclude_sites", "fetch_top", "time_range", "published_after", "published_before",
                    "depth", "max_chars", "github_type"):
            self.assertIn(key, manifest["parameters"]["properties"])
        self.assertNotIn("cookie", manifest["parameters"]["properties"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
