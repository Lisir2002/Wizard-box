#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""web_fetch 容器原生工具包自测（Python3 标准库 unittest）。

覆盖：
- HTML 解析与正文抽取：标题/作者/时间/站点/canonical/章节/链接，脚本导航清理，
  主内容选择，代码块/表格/引用，query 相关性摘录与章节上下文；
- 参数与拦截：空/非法/非 http(s)、本机内网/localhost、非 HTML 资源、
  max_chars 夹取、offset 分页/越界/负数；
- 网络链路（本地 fake curl，不访问真实网络）：固定 IP DoH A/AAAA、失败关闭、
  --resolve、重定向逐跳校验/次数上限/跳内网、UA 与 Accept、无 Cookie 透传；
- 失败与分类：HTTP 错误、超时、超大、登录墙/风控、JS 渲染、空正文、NUL。

运行：
  python3 scripts/tests/test_container_web_fetch.py
"""

import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import uuid

sys.dont_write_bytecode = True

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
PY = sys.executable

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
item = queue[index] if index < len(queue) else {
    "rc": 99, "stderr": "fake curl: unexpected %%s call" %% kind}
with open(log_path, "a", encoding="utf-8") as f:
    f.write(json.dumps({"kind": kind, "argv": args, "index": index}, ensure_ascii=False) + "\n")

def flag_value(name):
    if name in args:
        pos = args.index(name)
        return args[pos + 1] if pos + 1 < len(args) else None
    return None

out_path = flag_value("-o")
if out_path and "body" in item:
    body = item["body"]
    with open(out_path, "wb") as f:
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


def load_tool_module(name):
    path = os.path.join(PRELOAD, name, "main.py")
    module_name = "wmb_preload_%s_%s" % (name, uuid.uuid4().hex)
    spec = importlib_spec_from_file_location(module_name, path)
    module = importlib_module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


def importlib_spec_from_file_location(name, path):
    import importlib.util
    return importlib.util.spec_from_file_location(name, path)


def importlib_module_from_spec(spec):
    import importlib.util
    module = importlib.util.module_from_spec(spec)
    return module


def run_main(module, args):
    old_stdin, old_stdout, old_stderr = sys.stdin, sys.stdout, sys.stderr
    sys.stdin = io.StringIO(json.dumps(args, ensure_ascii=False))
    out, err = io.StringIO(), io.StringIO()
    sys.stdout, sys.stderr = out, err
    code = 0
    try:
        module.main()
    except SystemExit as exc:
        if isinstance(exc.code, int):
            code = exc.code
        elif exc.code is None:
            code = 0
        else:
            code = 1
    finally:
        sys.stdin, sys.stdout, sys.stderr = old_stdin, old_stdout, old_stderr
    return code, out.getvalue(), err.getvalue()


def doh_answer(addresses=None, status=0):
    payload = {"Status": status}
    if addresses is not None:
        payload["Answer"] = [{"type": t, "data": d} for t, d in addresses]
    return {"rc": 0, "stdout": json.dumps(payload)}


def doh_fail(message="curl: (7) Failed to connect", rc=7):
    return {"rc": rc, "stderr": message}


def http_response(body="", status=200, location=None, headers_extra=""):
    headers = "HTTP/1.1 %d X\r\nContent-Length: %d\r\n" % (status, len(body.encode("utf-8")))
    if location is not None:
        headers += "Location: %s\r\n" % location
    headers += headers_extra + "\r\n"
    return {"rc": 0, "headers": headers, "body": body}


def http_redirect(location, status=302):
    return http_response("", status, location)


def page_html(article_text, title="测试页面", extra_head="", extra_body=""):
    return (
        "<html><head><title>%s</title>%s</head><body>"
        "<nav>导航菜单</nav>"
        "<article><h1>文章标题</h1><h2>第一节</h2><p>%s</p>%s</article>"
        "<footer>页脚版权</footer></body></html>"
        % (title, extra_head, article_text, extra_body)
    )


class ToolTestBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-webfetch-test.")
        self.scenario_path = os.path.join(self.tmp, "scenario.json")
        self.log_path = os.path.join(self.tmp, "calls.jsonl")
        self.fake_curl = os.path.join(self.tmp, "fake-curl")
        write_fake_curl(self.fake_curl)
        self.old_env = {
            key: os.environ.get(key)
            for key in ("FAKE_CURL_SCENARIO", "FAKE_CURL_LOG")
        }
        os.environ["FAKE_CURL_SCENARIO"] = self.scenario_path
        os.environ["FAKE_CURL_LOG"] = self.log_path
        self.set_scenario({"doh": [], "http": []})
        self.mod = load_tool_module("web_fetch")
        self.mod.CURL = self.fake_curl
        self.mod.RETRY_DELAY_SEC = 0

    def tearDown(self):
        for key, value in self.old_env.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        shutil.rmtree(self.tmp, ignore_errors=True)

    def set_scenario(self, scenario):
        with open(self.scenario_path, "w", encoding="utf-8") as handle:
            json.dump(scenario, handle, ensure_ascii=False)
        if os.path.exists(self.log_path):
            os.remove(self.log_path)

    def calls(self, kind=None):
        if not os.path.exists(self.log_path):
            return []
        result = []
        with open(self.log_path, encoding="utf-8") as handle:
            for line in handle:
                line = line.strip()
                if line:
                    item = json.loads(line)
                    if kind is None or item["kind"] == kind:
                        result.append(item)
        return result


# ---------------------------------------------------------------------------
# 解析与抽取纯逻辑
# ---------------------------------------------------------------------------

class ParserExtractorTests(ToolTestBase):
    def test_正文清理脚本导航并保留标题列表(self):
        html = """
            <html><head><title>测试页</title><style>body{color:red}</style></head>
            <body>
              <nav>导航菜单 不应该出现</nav>
              <h1>容器内搜索工具</h1>
              <p>第一段正文，介绍 web_fetch 如何提取网页内容。</p>
              <script>var hidden = "脚本内容";</script>
              <ul><li>要点一</li><li>要点二</li></ul>
              <footer>页脚版权</footer>
            </body></html>
        """
        text = self.mod.readable_text(html)
        self.assertIn("# 容器内搜索工具", text)
        self.assertIn("第一段正文", text)
        self.assertIn("- 要点一", text)
        self.assertNotIn("脚本内容", text)
        self.assertNotIn("导航菜单", text)
        self.assertNotIn("页脚版权", text)
        self.assertNotIn("color:red", text)

    def test_主内容区块与代码表格引用(self):
        article_text = ("这是一段足够长的主内容，用来验证页面存在 article 区块时会优先保留文章正文，"
                        "而不是把侧栏推荐和页面底部导航一起塞进上下文。文章继续补充搜索工具与网页"
                        "阅读的设计细节，确保正文长度超过主内容阈值，避免回退到整页 HTML。")
        html = """
            <html><body>
              <div class="sidebar">侧栏广告位：热门排行榜</div>
              <article><h1>搜索阅读设计</h1><p>%s</p>
                <pre><code>fun main() {\n  println("hi")\n}</code></pre>
                <table><tr><th>名称</th><th>值</th></tr><tr><td>阈值</td><td>80%%</td></tr></table>
                <blockquote>引用内容需要保留</blockquote>
              </article>
              <footer>页脚版权信息</footer>
            </body></html>
        """ % article_text
        text = self.mod.readable_text(html)
        self.assertIn("# 搜索阅读设计", text)
        self.assertIn("主内容", text)
        self.assertNotIn("侧栏广告位", text)
        self.assertNotIn("页脚版权", text)
        self.assertIn("```", text)
        self.assertIn("fun main() {", text)
        self.assertIn('  println("hi")', text)
        self.assertIn("| 名称 | 值 |", text)
        self.assertIn("| --- | --- |", text)
        self.assertIn("> 引用内容需要保留", text)

    def test_结构化元数据章节与链接(self):
        html = """
            <html><head>
              <title>页面 &amp; 标题</title>
              <meta name="author" content="张三">
              <meta property="article:published_time" content="2024-01-02T03:04:05Z">
              <meta property="og:site_name" content="示例站">
              <link rel="canonical" href="https://example.com/canonical">
            </head><body>
              <h1>大标题</h1><h2>章节一</h2><h3>小节</h3>
              <p>正文第一段内容足够长，用来验证解析器和链接抽取是否正常。</p>
              <a href="/a">链接 A</a><a href="https://other.example/x">链接 B</a>
              <a href="#anchor">锚点</a><a href="/a">重复链接</a>
            </body></html>
        """
        page = self.mod.parse_page(html, "https://example.com/page")
        self.assertEqual("页面 & 标题", page["title"])
        self.assertEqual("张三", page["author"])
        self.assertEqual("2024-01-02T03:04:05Z", page["published"])
        self.assertEqual("示例站", page["site"])
        self.assertEqual("https://example.com/canonical", page["canonical_url"])
        self.assertEqual([(1, "大标题"), (2, "章节一"), (3, "小节")],
                         [(h["level"], h["text"]) for h in page["headings"]][:3])
        self.assertEqual(2, len(page["links"]))
        self.assertEqual("https://example.com/a", page["links"][0]["href"])
        self.assertEqual("链接 A", page["links"][0]["text"])
        self.assertEqual("https://other.example/x", page["links"][1]["href"])
        self.assertIn("# 大标题", page["text"])
        self.assertIn("正文第一段内容", page["text"])

    def test_query摘录相关性章节上下文与上限(self):
        html = """
            <html><body>
              <p>今天天气晴朗适合出门散步。</p>
              <h2>手动触发</h2>
              <p>在设置页点击立即压缩即可手动触发上下文压缩，并写入结构化摘要。</p>
              <h2>阈值配置</h2>
              <p>当上下文占用超过百分之八十时自动触发压缩，保留最近对话和关键结论。</p>
            </body></html>
        """
        excerpt = self.mod.extract_passages(html, "手动触发压缩", max_passages=1, max_chars=200)
        self.assertIn("【手动触发】", excerpt)
        self.assertIn("手动触发上下文压缩", excerpt)
        self.assertLessEqual(len(excerpt), 200)
        long_excerpt = self.mod.extract_passages(html, "上下文压缩", max_passages=3, max_chars=500)
        self.assertIn("上下文压缩", long_excerpt)
        self.assertLessEqual(len(long_excerpt), 500)

    def test_发布时间格式与边界解析(self):
        self.assertEqual("2024-01-02", self.mod.format_published("2024-01-02T03:04:05Z"))
        self.assertEqual("2008-06-03", self.mod.format_published("Tue, 3 Jun 2008 11:05:30 GMT"))
        self.assertEqual("2024-01-02", self.mod.format_published("2024/01/02 03:04"))
        self.assertEqual("2024-01-02", self.mod.format_published("2024-01-02"))
        self.assertEqual("unknown raw", self.mod.format_published("unknown raw"))
        self.assertEqual("x" * 40, self.mod.format_published("x" * 60))
        self.assertIsNone(self.mod.parse_published_ms("2024-02-30"))
        self.assertIsNone(self.mod.parse_published_ms(""))

    def test_文件类型判定与错误分类纯函数(self):
        self.assertEqual("HTML", self.mod.file_kind_of("https://example.com/article", None))
        self.assertEqual("HTML", self.mod.file_kind_of("https://example.com/", None))
        self.assertEqual("HTML", self.mod.file_kind_of("https://example.com/a.html", None))
        self.assertEqual("PDF", self.mod.file_kind_of("https://example.com/a.pdf", None))
        self.assertEqual("IMAGE", self.mod.file_kind_of("https://example.com/i.PNG", None))
        self.assertEqual("ARCHIVE", self.mod.file_kind_of("https://example.com/a.tar.gz", None))
        self.assertEqual("OFFICE", self.mod.file_kind_of("https://example.com/a.docx", None))
        self.assertEqual("CSV", self.mod.file_kind_of("https://example.com/a.csv", None))
        self.assertEqual("MARKDOWN", self.mod.file_kind_of("https://example.com/a.md", None))
        self.assertEqual("CODE", self.mod.file_kind_of("https://example.com/a.kt", None))
        self.assertEqual("OTHER", self.mod.file_kind_of("https://example.com/a.xyz", None))
        self.assertEqual("HTML", self.mod.file_kind_of("https://example.com/page", "text/html"))
        self.assertEqual("TIMEOUT", self.mod.classify_fetch_error(None, "curl: (28) Operation timed out"))
        self.assertEqual("OVERSIZED", self.mod.classify_fetch_error(None, "超过 max-filesize"))
        self.assertEqual("LOGIN_PAYWALL", self.mod.classify_fetch_error(403, "HTTP 403：Please sign in"))
        self.assertEqual("BLOCKED", self.mod.classify_fetch_error(403, "HTTP 403：Forbidden"))
        self.assertEqual("HTTP_ERROR", self.mod.classify_fetch_error(404, "HTTP 404：not found"))
        self.assertEqual("UNKNOWN", self.mod.classify_fetch_error(None, "从未见过的问题"))
        self.assertTrue(self.mod.looks_like_js_render("<script></script><script></script><script></script>", ""))
        self.assertFalse(self.mod.looks_like_js_render("<script></script><script></script><script></script>", "x" * 200))


# ---------------------------------------------------------------------------
# 主流程：参数与拦截
# ---------------------------------------------------------------------------

class MainValidationTests(ToolTestBase):
    def test_空地址非法协议和本机内网地址不发请求(self):
        code, out, err = run_main(self.mod, {"url": "   "})
        self.assertEqual(1, code)
        self.assertEqual("url 不能为空\n", err)
        for url in ["ftp://example.com/a", "file:///etc/passwd", "not-a-url", "http:///x"]:
            code, _, err = run_main(self.mod, {"url": url})
            self.assertEqual(1, code, url)
            self.assertIn("地址不合法：", err, url)
        blocked = [
            "http://127.0.0.1/",
            "http://localhost/",
            "http://LOCALHOST./x",
            "http://[::1]/",
            "http://192.168.1.1/",
            "http://10.0.0.1:8080/",
            "http://169.254.169.254/latest/meta-data",
            "http://172.16.0.1/",
            "http://printer.local/",
            "http://example.com@127.0.0.1/",
        ]
        for url in blocked:
            code, _, err = run_main(self.mod, {"url": url})
            self.assertEqual(1, code, url)
            self.assertIn("不允许访问本机或内网地址", err, url)
        self.assertEqual([], self.calls())

    def test_非HTML资源拒绝并提示下载和文档提取(self):
        cases = [
            ("https://example.com/a.pdf", "PDF 文档"),
            ("https://example.com/a.docx", "Office 文档"),
            ("https://example.com/a.csv", "CSV 表格"),
            ("https://example.com/a.md", "Markdown 文件"),
            ("https://example.com/a.kt", "代码文件"),
            ("https://example.com/a.zip", "压缩包"),
            ("https://example.com/a.png", "图片"),
            ("https://example.com/a.xyz", "其他类型文件"),
        ]
        for url, label in cases:
            code, _, err = run_main(self.mod, {"url": url})
            self.assertEqual(1, code, url)
            self.assertIn("目标是%s，不是可直接解析的网页" % label, err, url)
            self.assertIn("download_file", err, url)
            self.assertIn("attachment_extract", err, url)
        self.assertEqual([], self.calls())


# ---------------------------------------------------------------------------
# 主流程：成功路径
# ---------------------------------------------------------------------------

class MainFetchTests(ToolTestBase):
    def test_公网IP直接抓取并输出头部正文与请求头(self):
        article = ("这是用于验证 web_fetch 正常抓取流程的正文内容，需要超过八十个字符才能触发主内容区块选择，"
                   "所以这里继续补充一些说明文字，确保解析器只保留文章正文而不是导航和页脚。")
        html = page_html(article)
        self.set_scenario({"doh": [], "http": [http_response(html)]})
        code, out, err = run_main(self.mod, {"url": "https://93.184.216.34/article"})
        self.assertEqual(0, code, err)
        self.assertEqual("", err)
        self.assertIn("网页：https://93.184.216.34/article", out)
        self.assertIn("标题：测试页面", out)
        self.assertIn("章节：# 文章标题 / ## 第一节", out)
        self.assertIn("正文共 ", out)
        self.assertIn("正文共 ", out)
        self.assertIn("正文位置：0-", out)
        self.assertIn("这是用于验证 web_fetch 正常抓取流程的正文内容", out)
        calls = self.calls("http")
        self.assertEqual(1, len(calls))
        argv = calls[0]["argv"]
        self.assertIn("--header", argv)
        joined = "\n".join(argv)
        self.assertIn("User-Agent: Mozilla/5.0 (Linux; Android 14; Pixel 8)", joined)
        self.assertIn("Accept: text/html,application/xhtml+xml", joined)
        self.assertNotIn("cookie", joined.lower())
        self.assertIn("--max-filesize", argv)
        self.assertIn("--max-redirs", argv)
        self.assertEqual("0", argv[argv.index("--max-redirs") + 1])

    def test_DoH解析A失败后查AAAA并固定IPv6(self):
        html = page_html("测试 IPv6 网站抓取流程的正文内容，需要足够长才能被正文提取器保留下来，"
                         "所以追加一段说明文字确保长度超过阈值并展示正常输出。")
        self.set_scenario({
            "doh": [
                doh_answer([], 0),
                doh_answer([(28, "2606:4700:4700::1111")], 0),
            ],
            "http": [http_response(html)],
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/article"})
        self.assertEqual(0, code, err)
        self.assertIn("网页：https://example.com/article", out)
        doh_calls = self.calls("doh")
        self.assertEqual(2, len(doh_calls))
        self.assertIn("type=A", doh_calls[0]["argv"][-1])
        self.assertIn("type=AAAA", doh_calls[1]["argv"][-1])
        http_argv = self.calls("http")[0]["argv"]
        self.assertIn("example.com:443:[2606:4700:4700::1111]", http_argv)

    def test_query按问题抽取并随max_chars调整段数上限(self):
        body = (
            "<html><body>"
            "<h2>手动触发</h2><p>在设置页点击立即压缩即可手动触发上下文压缩，并写入结构化摘要。</p>"
            "<h2>阈值配置</h2><p>当上下文占用超过百分之八十时自动触发压缩，保留最近对话和关键结论。</p>"
            "<h2>自动压缩</h2><p>上下文接近上限时上下文压缩会自动运行，避免模型超限并保留关键事实。</p>"
            "<p>无关内容：今天天气晴朗适合出门散步。</p>"
            "</body></html>"
        )
        for max_chars, expected in ((99999, 8), (12000, 8), (4000, 6), (500, 3), (100, 3)):
            self.set_scenario({"doh": [], "http": [http_response(body)]})
            code, out, err = run_main(self.mod, {
                "url": "https://93.184.216.34/article",
                "query": "  上下文压缩   什么时候触发  ",
                "max_chars": max_chars,
            })
            self.assertEqual(0, code, err)
            self.assertIn("相关片段（按问题提取，最多 %d 段）：" % expected, out, max_chars)
            self.assertIn("提示：需要读全文时去掉 query，再按 offset 分页读取。", out)
            self.assertIn("上下文压缩", out)
            self.assertIn("正文共 ", out)

    def test_无query按offset分页与max_chars夹取及越界(self):
        chars = "甲乙丙丁戊己庚辛壬癸"
        long_text = "".join("第%02d段：%s。" % (i, chars * 8) for i in range(1, 14))
        html = page_html(long_text)
        expected_text = self.mod.readable_text(html)
        total = self.mod.utf16_len(expected_text)

        self.set_scenario({"doh": [], "http": [http_response(html)]})
        code, out, err = run_main(self.mod, {
            "url": "https://93.184.216.34/article",
            "offset": 0,
            "max_chars": 100,
        })
        self.assertEqual(0, code, err)
        self.assertIn("正文位置：0-500 / %d 字符" % total, out)
        self.assertIn("继续读取请传 offset=500", out)

        self.set_scenario({"doh": [], "http": [http_response(html)]})
        code, out, err = run_main(self.mod, {
            "url": "https://93.184.216.34/article",
            "offset": 500,
            "max_chars": 99999,
        })
        self.assertEqual(0, code, err)
        expected_end = min(500 + 12000, total)
        self.assertIn("正文位置：500-%d / %d 字符" % (expected_end, total), out)

        self.set_scenario({"doh": [], "http": [http_response(html)]})
        code, out, err = run_main(self.mod, {
            "url": "https://93.184.216.34/article",
            "offset": -25,
            "max_chars": 500,
        })
        self.assertEqual(0, code, err)
        self.assertIn("正文位置：0-500 / %d 字符" % total, out)

        self.set_scenario({"doh": [], "http": [http_response(html)]})
        code, out, err = run_main(self.mod, {
            "url": "https://93.184.216.34/article",
            "offset": total + 10,
        })
        self.assertEqual(0, code, err)
        self.assertEqual("offset=%d 已超出正文长度（共 %d 字符）。\n" % (total + 10, total), out)

    def test_长正文分页读取最后一段无继续提示(self):
        long_text = "文" * 700
        html = page_html(long_text)
        self.set_scenario({"doh": [], "http": [http_response(html)]})
        code, out, err = run_main(self.mod, {
            "url": "https://93.184.216.34/article",
            "offset": 300,
            "max_chars": 500,
        })
        self.assertEqual(0, code, err)
        self.assertIn("正文位置：300-", out)
        self.assertNotIn("继续读取请传 offset", out)


# ---------------------------------------------------------------------------
# 主流程：失败、安全与分类
# ---------------------------------------------------------------------------

class MainSecurityFailureTests(ToolTestBase):
    def test_DoH失败关闭不退回系统DNS且不发目标请求(self):
        self.set_scenario({"doh": [doh_fail() for _ in range(30)], "http": []})
        code, out, err = run_main(self.mod, {"url": "https://example.com/article"})
        self.assertEqual(1, code)
        self.assertIn("网页抓取失败：", err)
        self.assertIn("无法解析目标域名：example.com", err)
        self.assertGreaterEqual(len(self.calls("doh")), 1)
        self.assertEqual([], self.calls("http"))

    def test_DoH返回内网地址被拒绝且不发起目标请求(self):
        self.set_scenario({
            "doh": [doh_answer([(1, "127.0.0.1")])],
            "http": [],
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/article"})
        self.assertEqual(1, code)
        self.assertIn("域名解析到本机、内网或保留地址：example.com", err)
        self.assertEqual([], self.calls("http"))

    def test_DoH返回非法JSON同样失败关闭(self):
        self.set_scenario({
            "doh": [{"rc": 0, "stdout": "not json"} for _ in range(30)],
            "http": [],
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/article"})
        self.assertEqual(1, code)
        self.assertIn("无法解析目标域名：example.com", err)
        self.assertEqual([], self.calls("http"))

    def test_重定向逐跳校验且拒绝跳转内网与解析到内网(self):
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")])],
            "http": [http_redirect("http://127.0.0.1/admin")],
        })
        code, out, err = run_main(self.mod, {"url": "http://example.com/start"})
        self.assertEqual(1, code)
        self.assertIn("重定向目标不在允许范围", err)
        self.assertEqual(1, len(self.calls("http")), "不得再向 127.0.0.1 发出请求")
        doh_argv = self.calls("doh")[0]["argv"]
        self.assertIn("--resolve", doh_argv)
        self.assertIn("dns.alidns.com:443:223.5.5.5", doh_argv)
        self.assertIn("--proto", doh_argv)
        self.assertIn("=https", doh_argv)
        self.assertIn("https://dns.alidns.com/dns-query?name=example.com&type=A", doh_argv)
        http_argv = self.calls("http")[0]["argv"]
        self.assertIn("example.com:80:93.184.216.34", http_argv)
        self.assertIn("--noproxy", http_argv)
        self.assertEqual("*", http_argv[http_argv.index("--noproxy") + 1])

        # 重定向到解析结果含内网的域名
        self.set_scenario({
            "doh": [
                doh_answer([(1, "93.184.216.34")]),
                doh_answer([(1, "10.0.0.8")]),
            ],
            "http": [http_redirect("http://evil.example/private")],
        })
        code, out, err = run_main(self.mod, {"url": "http://example.com/start"})
        self.assertEqual(1, code)
        self.assertIn("域名解析到本机、内网或保留地址：evil.example", err)
        self.assertEqual(1, len(self.calls("http")))

    def test_重定向最多五跳且第六跳报次数过多(self):
        redirects = [http_redirect("https://example.com/r%d" % i) for i in range(1, 7)]
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")]) for _ in range(10)],
            "http": redirects,
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/start"})
        self.assertEqual(1, code)
        self.assertIn("重定向次数过多", err)
        self.assertEqual(6, len(self.calls("http")))

        # 正常跟随 2 跳后成功
        html = page_html("重定向之后正常返回的网页正文内容，需要超过八十个字符才会优先选择文章区块，"
                         "所以继续补充说明文字以便验证重定向链路成功并输出正文。")
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")]) for _ in range(10)],
            "http": [
                http_redirect("https://example.com/step2"),
                http_redirect("https://example.com/final"),
                http_response(html),
            ],
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/start"})
        self.assertEqual(0, code, err)
        self.assertIn("重定向之后正常返回的网页正文内容", out)
        self.assertEqual(3, len(self.calls("http")))

    def test_HTTP错误分类与重试策略(self):
        # 404：不重试，HTTP_ERROR
        self.set_scenario({
            "doh": [],
            "http": [http_response('{"error":{"message":"Not Found"}}', 404)],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("网页抓取失败：上游返回 HTTP 错误状态码（HTTP 404：Not Found）", err)
        self.assertEqual(1, len(self.calls("http")))

        # 401：登录墙，不重试
        self.set_scenario({
            "doh": [],
            "http": [http_response("Unauthorized", 401)],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("目标页面需要登录或付费才能查看，公开抓取无法取得正文", err)
        self.assertEqual(1, len(self.calls("http")))

        # 403 + sign in：登录墙优先于风控
        self.set_scenario({
            "doh": [],
            "http": [http_response("<html><body>Please sign in</body></html>", 403)],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("目标页面需要登录或付费才能查看，公开抓取无法取得正文", err)
        self.assertIn("HTTP 403：Please sign in", err)
        self.assertEqual(1, len(self.calls("http")))

        # 403 + captcha：风控
        self.set_scenario({
            "doh": [],
            "http": [http_response("<html>captcha challenge</html>", 403)],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("请求被站点访问策略或风控拦截", err)

        # 503：可重试，两次后失败，仍是 HTTP_ERROR
        self.set_scenario({
            "doh": [],
            "http": [http_response("unavailable", 503), http_response("unavailable", 503)],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("上游返回 HTTP 错误状态码（HTTP 503：unavailable）", err)
        self.assertEqual(2, len(self.calls("http")))

        # 429：可重试两次
        self.set_scenario({
            "doh": [],
            "http": [http_response("rate limit", 429), http_response("rate limit", 429)],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("HTTP 429", err)
        self.assertEqual(2, len(self.calls("http")))

    def test_超时与超大页面分类及重试(self):
        self.set_scenario({
            "doh": [],
            "http": [
                {"rc": 28, "stderr": "curl: (28) Operation timed out"},
                {"rc": 28, "stderr": "curl: (28) Operation timed out"},
            ],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("网页抓取失败：连接或响应超时，可稍后重试（curl: (28) Operation timed out）", err)
        self.assertEqual(2, len(self.calls("http")))

        self.set_scenario({
            "doh": [],
            "http": [{"rc": 63, "stderr": "curl: (63) Maximum file size exceeded"}],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("网页抓取失败：页面体积超过抓取上限", err)
        self.assertIn("max-filesize", err)
        self.assertEqual(1, len(self.calls("http")))

    def test_空正文区分JS渲染与一般失败以及NUL拒绝(self):
        js_html = "<html><head></head><body><script>a()</script><script>b()</script><script>c()</script></body></html>"
        self.set_scenario({"doh": [], "http": [http_response(js_html)]})
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertEqual("页面由脚本动态渲染，静态 HTML 中没有可读正文\n", err)

        empty_html = "<html><body><div></div></body></html>"
        self.set_scenario({"doh": [], "http": [http_response(empty_html)]})
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertEqual("网页没有提取到可读正文（可能需要登录、由脚本动态渲染或禁止抓取）。\n", err)

        nul_html = "<html><body><p>正常文本</p>\x00</body></html>"
        self.set_scenario({"doh": [], "http": [http_response(nul_html)]})
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertEqual("目标地址返回的内容不是可读文本网页，无法提取正文。\n", err)

    def test_重定向到非http协议与缺Location按错误处理(self):
        self.set_scenario({
            "doh": [],
            "http": [http_redirect("javascript:alert(1)")],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("重定向地址无效", err)
        self.assertEqual(1, len(self.calls("http")))

        self.set_scenario({
            "doh": [],
            "http": [http_response("moved", 302, None)],
        })
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/a"})
        self.assertEqual(1, code)
        self.assertIn("HTTP 302：moved", err)
        self.assertEqual(1, len(self.calls("http")))

    def test_wmb_tool校验web_fetch包清单(self):
        # 包校验由 test_wmb_tool.py 覆盖；这里验证本地 wmb-tool 能识别该包
        proc = subprocess.run(
            [PY, TOOL, "validate", os.path.join(PRELOAD, "web_fetch")],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertIn("OK\tweb_fetch\t1.0.0\t抓取网页正文", proc.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)