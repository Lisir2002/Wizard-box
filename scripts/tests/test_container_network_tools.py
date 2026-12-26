#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""网络与数据类容器原生工具包自测（Python3 标准库 unittest）。

覆盖：
- extract_data：summary / json_get / html_get、脚本识别、路径分页、字符上限、工作区与文件守卫；
- http_request：内网/localhost 字面量拦截、DoH 固定 IP 与失败关闭、--resolve 固定、
  重定向逐跳校验（内网/解析到内网/次数上限）、GET/POST 限制、头/正文校验、输出裁剪与落盘；
- download_file：路径约束（/root 内、父目录符号链接逃逸）、默认不覆盖与 overwrite、
  重定向与 DoH 安全链路、临时目录清理。

所有网络交互都通过测试替身 fake curl（脚本）在本地模拟，不访问真实网络或内网。

运行：
  python3 scripts/tests/test_container_network_tools.py
"""

import importlib.util
import io
import sys

sys.dont_write_bytecode = True
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import urllib.parse
import uuid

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
if "-w" in args and "http_code" in item:
    sys.stdout.write(str(item["http_code"]))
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
    spec = importlib.util.spec_from_file_location(module_name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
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


# ---------------------------------------------------------------------------
# 场景替身构造
# ---------------------------------------------------------------------------

def doh_answer(addresses=None, status=0):
    payload = {"Status": status}
    if addresses is not None:
        payload["Answer"] = [{"type": t, "data": d} for t, d in addresses]
    return {"rc": 0, "stdout": json.dumps(payload)}


def doh_fail(message="curl: (7) Failed to connect", rc=7):
    return {"rc": rc, "stderr": message}


def http_ok(body="hello", status=200, location=None):
    headers = "HTTP/1.1 %d OK\r\nContent-Length: %d\r\n" % (status, len(body.encode("utf-8")))
    if location is not None:
        headers += "Location: %s\r\n" % location
    headers += "\r\n"
    return {"rc": 0, "headers": headers, "body": body, "http_code": str(status)}


def http_redirect(location, status=302):
    headers = "HTTP/1.1 %d Found\r\nLocation: %s\r\nContent-Length: 0\r\n\r\n" % (status, location)
    return {"rc": 0, "headers": headers, "body": "", "http_code": str(status)}


class ToolTestBase(unittest.TestCase):
    TOOL_NAME = ""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-net-test.")
        self.home = os.path.join(self.tmp, "home")
        os.makedirs(self.home)
        self.scenario_path = os.path.join(self.tmp, "scenario.json")
        self.log_path = os.path.join(self.tmp, "calls.jsonl")
        self.fake_curl = os.path.join(self.tmp, "fake-curl")
        write_fake_curl(self.fake_curl)
        self.old_env = {
            key: os.environ.get(key)
            for key in ("WMB_WORK_HOME", "FAKE_CURL_SCENARIO", "FAKE_CURL_LOG")
        }
        os.environ["WMB_WORK_HOME"] = self.home
        os.environ["FAKE_CURL_SCENARIO"] = self.scenario_path
        os.environ["FAKE_CURL_LOG"] = self.log_path
        self.set_scenario({"doh": [], "http": []})
        self.mod = load_tool_module(self.TOOL_NAME)
        self.mod.CURL = self.fake_curl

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
# UrlGuard / DoH / curl 参数等价单测（http_request 实现）
# ---------------------------------------------------------------------------

class GuardUnitTests(ToolTestBase):
    TOOL_NAME = "http_request"

    def test_回环私网与保留地址一律拒绝(self):
        blocked = [
            "127.0.0.1", "10.0.0.1", "172.16.0.1", "172.31.255.255",
            "192.168.1.1", "169.254.1.1", "100.64.0.1", "100.127.255.255",
            "0.0.0.0", "198.18.0.1", "240.0.0.1", "224.0.0.1",
            "255.255.255.255", "192.0.2.1", "198.51.100.1", "203.0.113.1",
            "::1", "::", "fe80::1", "fc00::1", "fd12:3456::1",
            "::ffff:127.0.0.1", "::ffff:10.0.0.1",
        ]
        for ip in blocked:
            addr = self.mod.parse_literal_host(ip)
            self.assertIsNotNone(addr, ip)
            self.assertFalse(self.mod.is_public_address(addr), "应拒绝 " + ip)
        for ip in ["8.8.8.8", "1.1.1.1", "140.82.112.3", "2606:4700:4700::1111"]:
            addr = self.mod.parse_literal_host(ip)
            self.assertIsNotNone(addr, ip)
            self.assertTrue(self.mod.is_public_address(addr), "应允许 " + ip)

    def test_本机域名与内网后缀和字面量识别(self):
        for host in ["localhost", "LOCALHOST.", "a.localhost", "printer.local",
                     "nas.lan", "x.internal", "y.home.arpa"]:
            self.assertTrue(self.mod.is_blocked_host_name(host), host)
        for host in ["example.com", "api.github.com", "localhost.example.com"]:
            self.assertFalse(self.mod.is_blocked_host_name(host), host)
        for host in ["127.0.0.1", "10.0.0.1", "192.168.1.5", "169.254.169.254", "::1", "[::1]"]:
            self.assertTrue(self.mod.is_blocked_literal_host(host), host)
        for host in ["8.8.8.8", "example.com", "api.github.com"]:
            self.assertFalse(self.mod.is_blocked_literal_host(host), host)

    def test_DoH响应只接受目标记录类型且混合内网判定阻断(self):
        raw = json.dumps({
            "Status": 0,
            "Answer": [
                {"name": "example.com.", "type": 5, "data": "example.net."},
                {"name": "example.com.", "type": 1, "data": "93.184.216.34"},
                {"name": "sneaky.example.", "type": 1, "data": "127.0.0.1"},
            ],
        })
        parsed = self.mod.parse_doh_json(raw, 1)
        self.assertIsNotNone(parsed)
        self.assertEqual(0, parsed[0])
        self.assertEqual(2, len(parsed[1]))
        self.assertTrue(self.mod.is_blocked_resolved(parsed[1]))
        self.assertIsNone(self.mod.parse_doh_json("not json", 1))
        self.assertIsNone(self.mod.parse_doh_json("{}", 1))
        self.assertEqual((3, []), self.mod.parse_doh_json('{"Status":3}', 1))
        self.assertIsNone(self.mod.parse_doh_json('{"Status":0,"Answer":[{"type":1,"data":"93.184.216.34"}] ,,}', 1))

    def test_curl_resolve参数包含端口与IPv6(self):
        public = self.mod.parse_literal_host("93.184.216.34")
        info = self.mod.parse_http_uri("https://example.com/a")
        self.assertEqual("example.com:443:93.184.216.34", self.mod.curl_resolve_arg(info, [public]))
        info2 = self.mod.parse_http_uri("http://example.com:8080/a")
        self.assertEqual("example.com:8080:93.184.216.34", self.mod.curl_resolve_arg(info2, [public]))
        ipv6 = self.mod.parse_literal_host("2606:4700:4700::1111")
        self.assertEqual("example.com:443:[2606:4700:4700::1111]",
                         self.mod.curl_resolve_arg(info, [ipv6]))
        self.assertIsNone(self.mod.curl_resolve_arg(self.mod.parse_http_uri("http://127.0.0.1/"), [public]))
        self.assertIsNone(self.mod.curl_resolve_arg(info, []))


# ---------------------------------------------------------------------------
# http_request
# ---------------------------------------------------------------------------

class HttpRequestTests(ToolTestBase):
    TOOL_NAME = "http_request"

    def test_内网localhost字面量与非法协议不触发curl(self):
        blocked_urls = [
            "http://127.0.0.1/",
            "http://localhost/",
            "http://LOCALHOST./x",
            "http://[::1]/",
            "http://192.168.1.1/",
            "http://172.16.0.1/",
            "http://169.254.169.254/latest/meta-data",
            "http://10.0.0.1:8080/",
            "http://100.64.0.1/",
            "http://0.0.0.0/",
            "http://printer.local/",
            "http://example.com@127.0.0.1/",
            "http://[::ffff:127.0.0.1]/",
        ]
        for url in blocked_urls:
            code, out, err = run_main(self.mod, {"url": url})
            self.assertEqual(1, code, url)
            self.assertIn("不允许访问本机或内网地址", err, url)
        self.assertEqual([], self.calls())
        code, _, err = run_main(self.mod, {"url": "ftp://example.com/a"})
        self.assertEqual(1, code)
        self.assertIn("地址不合法", err)
        self.assertEqual([], self.calls())

    def test_方法与请求头请求体校验(self):
        url = "https://93.184.216.34/"
        code, _, err = run_main(self.mod, {"url": url, "method": "PUT"})
        self.assertEqual(1, code)
        self.assertIn("只允许 GET 或 POST：PUT", err)
        code, _, err = run_main(self.mod, {"url": url, "headers": {"Bad Header": "x"}})
        self.assertEqual(1, code)
        self.assertIn("请求头名称不合法", err)
        code, _, err = run_main(self.mod, {"url": url, "headers": {"X-Test": "a\r\nb"}})
        self.assertEqual(1, code)
        self.assertIn("请求头内容包含非法换行", err)
        code, _, err = run_main(self.mod, {"url": url, "headers": {"X-Test\n": "v"}})
        self.assertEqual(1, code)
        self.assertIn("请求头名称不合法", err)
        code, _, err = run_main(self.mod, {"url": url, "body": "x" * (48 * 1024 + 1)})
        self.assertEqual(1, code)
        self.assertIn("请求正文过大", err)
        self.assertEqual([], self.calls())

    def test_DoH成功时固定公网IP且重定向到内网被拒绝(self):
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")])],
            "http": [http_redirect("http://127.0.0.1/admin")],
        })
        code, out, err = run_main(self.mod, {"url": "http://example.com/start"})
        self.assertEqual(1, code)
        self.assertIn("重定向目标不在允许范围：127.0.0.1", err)
        self.assertFalse(os.path.exists(os.path.join(self.home, ".cache")))
        doh_calls = self.calls("doh")
        http_calls = self.calls("http")
        self.assertEqual(1, len(doh_calls))
        self.assertEqual(1, len(http_calls), "不得再向 127.0.0.1 发出请求")
        doh_argv = doh_calls[0]["argv"]
        self.assertIn("--resolve", doh_argv)
        self.assertIn("dns.alidns.com:443:223.5.5.5", doh_argv)
        self.assertIn("--proto", doh_argv)
        self.assertIn("=https", doh_argv)
        self.assertIn("https://dns.alidns.com/dns-query?name=example.com&type=A", doh_argv)
        http_argv = http_calls[0]["argv"]
        self.assertIn("--resolve", http_argv)
        self.assertIn("example.com:80:93.184.216.34", http_argv)
        self.assertIn("--max-redirs", http_argv)
        self.assertEqual("0", http_argv[http_argv.index("--max-redirs") + 1])
        self.assertIn("=http,https", http_argv)
        self.assertIn("--noproxy", http_argv)
        self.assertEqual("*", http_argv[http_argv.index("--noproxy") + 1])

    def test_DoH失败关闭且绝不退回系统DNS或发出目标请求(self):
        self.set_scenario({"doh": [doh_fail() for _ in range(20)], "http": []})
        code, out, err = run_main(self.mod, {"url": "https://example.com/"})
        self.assertEqual(1, code)
        self.assertIn("请求失败：无法解析目标域名：example.com", err)
        self.assertGreaterEqual(len(self.calls("doh")), 1)
        self.assertEqual([], self.calls("http"))

    def test_DoH返回非法JSON同样失败关闭(self):
        self.set_scenario({"doh": [{"rc": 0, "stdout": "not json"} for _ in range(20)], "http": []})
        code, _, err = run_main(self.mod, {"url": "https://example.com/"})
        self.assertEqual(1, code)
        self.assertIn("无法解析目标域名：example.com", err)
        self.assertEqual([], self.calls("http"))

    def test_DoH域名不存在立即拒绝(self):
        self.set_scenario({"doh": [doh_answer(status=3)], "http": []})
        code, _, err = run_main(self.mod, {"url": "https://no-such-host.example/"})
        self.assertEqual(1, code)
        self.assertIn("域名不存在：no-such-host.example", err)
        self.assertEqual(1, len(self.calls("doh")))
        self.assertEqual([], self.calls("http"))

    def test_DoH解析到内网或混合结果时拒绝(self):
        for answers in ([(1, "10.0.0.5")], [(1, "93.184.216.34"), (1, "10.0.0.5")]):
            self.set_scenario({"doh": [doh_answer(answers)], "http": [http_ok()]})
            code, _, err = run_main(self.mod, {"url": "https://example.com/"})
            self.assertEqual(1, code)
            self.assertIn("请求失败：域名解析到本机、内网或保留地址：example.com", err)
            self.assertEqual([], self.calls("http"))

    def test_A记录为空时继续查AAAA并固定IPv6(self):
        self.set_scenario({
            "doh": [
                doh_answer([]),
                doh_answer([(28, "2606:4700:4700::1111")]),
            ],
            "http": [http_ok("v6 ok")],
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/"})
        self.assertEqual(0, code, err)
        self.assertIn("HTTP 200\nv6 ok", out)
        doh_calls = self.calls("doh")
        self.assertEqual(2, len(doh_calls))
        self.assertIn("type=A", doh_calls[0]["argv"][-1])
        self.assertIn("type=AAAA", doh_calls[1]["argv"][-1])
        http_argv = self.calls("http")[0]["argv"]
        self.assertIn("example.com:443:[2606:4700:4700::1111]", http_argv)

    def test_重定向到解析为内网的域名时拒绝(self):
        self.set_scenario({
            "doh": [
                doh_answer([(1, "93.184.216.34")]),
                doh_answer([(1, "10.0.0.7")]),
            ],
            "http": [http_redirect("https://inner.example/path")],
        })
        code, _, err = run_main(self.mod, {"url": "https://outer.example/start"})
        self.assertEqual(1, code)
        self.assertIn("请求失败：域名解析到本机、内网或保留地址：inner.example", err)
        self.assertEqual(2, len(self.calls("doh")))
        self.assertEqual(1, len(self.calls("http")), "解析到内网后不得发出第二次请求")

    def test_GET与POST成功并固定解析结果且正文不进入命令行(self):
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")])],
            "http": [http_ok("get-ok")],
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/path?q=1"})
        self.assertEqual(0, code, err)
        self.assertEqual("HTTP 200\nget-ok", out)
        get_argv = self.calls("http")[0]["argv"]
        self.assertNotIn("--data-binary", get_argv)
        self.assertIn("example.com:443:93.184.216.34", get_argv)

        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")])],
            "http": [http_ok("post-ok")],
        })
        body = '{"hello":"世界","token":"do-not-leak-into-argv"}'
        code, out, err = run_main(self.mod, {
            "url": "http://example.com/api",
            "method": "post",
            "body": body,
            "headers": {"Content-Type": "application/json"},
        })
        self.assertEqual(0, code, err)
        self.assertIn("HTTP 200\npost-ok", out)
        post_argv = self.calls("http")[0]["argv"]
        self.assertIn("--data-binary", post_argv)
        self.assertTrue(post_argv[post_argv.index("--data-binary") + 1].startswith("@"))
        self.assertIn("--header", post_argv)
        self.assertIn("Content-Type: application/json", post_argv)
        self.assertIn("example.com:80:93.184.216.34", post_argv)
        joined = " ".join(post_argv)
        self.assertNotIn("do-not-leak-into-argv", joined)
        self.assertNotIn("世界", joined)

    def test_303与POST_301_302改为GET_307保留POST(self):
        # POST + 303：下一跳改 GET 且不再携带正文
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")]), doh_answer([(1, "93.184.216.34")])],
            "http": [http_redirect("https://example.com/next", 303), http_ok("after-303")],
        })
        code, out, err = run_main(self.mod, {
            "url": "https://example.com/start", "method": "POST", "body": "abc"})
        self.assertEqual(0, code, err)
        self.assertIn("HTTP 200\nafter-303", out)
        http_calls = self.calls("http")
        self.assertEqual(2, len(http_calls))
        self.assertIn("--data-binary", http_calls[0]["argv"])
        self.assertNotIn("--data-binary", http_calls[1]["argv"])

        # 307：POST 与正文保留
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")]), doh_answer([(1, "93.184.216.34")])],
            "http": [http_redirect("https://example.com/next", 307), http_ok("after-307")],
        })
        code, out, err = run_main(self.mod, {
            "url": "https://example.com/start", "method": "POST", "body": "abc"})
        self.assertEqual(0, code, err)
        self.assertIn("HTTP 200\nafter-307", out)
        http_calls = self.calls("http")
        self.assertEqual(2, len(http_calls))
        self.assertIn("--data-binary", http_calls[1]["argv"])

    def test_重定向次数上限为5跳(self):
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")]) for _ in range(10)],
            "http": [http_redirect("https://example.com/loop") for _ in range(10)],
        })
        code, _, err = run_main(self.mod, {"url": "https://example.com/loop"})
        self.assertEqual(1, code)
        self.assertIn("重定向次数过多", err)
        self.assertEqual(6, len(self.calls("http")))

    def test_非2xx返回错误并带状态码与正文(self):
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")])],
            "http": [http_ok("not found", 404)],
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/missing"})
        self.assertEqual(1, code)
        self.assertIn("HTTP 404\nnot found", err)

        # 3xx 但没有 Location：按最终响应处理（isError）
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")])],
            "http": [{"rc": 0, "headers": "HTTP/1.1 302 Found\r\nContent-Length: 0\r\n\r\n", "body": ""}],
        })
        code, _, err = run_main(self.mod, {"url": "https://example.com/redirectless"})
        self.assertEqual(1, code)
        self.assertIn("HTTP 302", err)

    def test_超长响应裁剪到8000字并落盘完整正文(self):
        body = "A" * 9000
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")])],
            "http": [http_ok(body)],
        })
        code, out, err = run_main(self.mod, {"url": "https://example.com/big"})
        self.assertEqual(0, code, err)
        self.assertTrue(out.startswith("HTTP 200\n" + "A" * 100))
        self.assertIn("输出已截断：原始约 9000 字符，仅返回前 8000 字符", out)
        self.assertIn("响应内容已自动保存到临时目录 .cache/wizard-tools/http-", out)
        self.assertLess(len(out), 8800)
        spill_dir = os.path.join(self.home, ".cache", "wizard-tools")
        names = [n for n in os.listdir(spill_dir) if n.startswith("http-")]
        self.assertEqual(1, len(names))
        with open(os.path.join(spill_dir, names[0]), encoding="utf-8") as handle:
            self.assertEqual(9000, len(handle.read()))

    def test_容器缺少curl时明确报错(self):
        self.mod.CURL = os.path.join(self.tmp, "no-such-curl")
        code, _, err = run_main(self.mod, {"url": "https://example.com/"})
        self.assertEqual(1, code)
        self.assertIn("容器内缺少 curl", err)
        code, _, err = run_main(self.mod, {"url": "https://93.184.216.34/"})
        self.assertEqual(1, code)
        self.assertIn("容器内缺少 curl", err)


# ---------------------------------------------------------------------------
# download_file
# ---------------------------------------------------------------------------

class DownloadFileTests(ToolTestBase):
    TOOL_NAME = "download_file"

    def test_路径约束与父目录符号链接逃逸(self):
        public_url = "https://93.184.216.34/file.bin"
        outside = os.path.join(self.tmp, "outside")
        os.makedirs(outside)
        os.symlink(outside, os.path.join(self.home, "escape"))
        bad_paths = [
            "",
            "../etc/passwd",
            "sub/../../outside.txt",
            "/etc/passwd",
            "/root/../etc/passwd",
            self.home,
            "escape/file.bin",
        ]
        for path in bad_paths:
            code, _, err = run_main(self.mod, {"url": public_url, "path": path})
            self.assertEqual(1, code, path)
            self.assertTrue(
                ("路径不合法" in err) or ("保存路径不能为空" in err)
                or ("保存路径不能是 /root 本身" in err),
                "path=%r err=%s" % (path, err),
            )
        self.assertEqual([], self.calls())
        self.assertEqual([], os.listdir(outside))

    def test_默认不覆盖已有文件且不发请求(self):
        target = os.path.join(self.home, "keep.txt")
        with open(target, "w", encoding="utf-8") as handle:
            handle.write("old")
        code, _, err = run_main(self.mod, {
            "url": "https://93.184.216.34/file.bin", "path": "keep.txt"})
        self.assertEqual(1, code)
        self.assertIn("目标文件已存在：keep.txt；如需覆盖请传 overwrite=true。", err)
        self.assertEqual([], self.calls())
        with open(target, encoding="utf-8") as handle:
            self.assertEqual("old", handle.read())

    def test_overwrite覆盖文件并报告大小与清理临时目录(self):
        target = os.path.join(self.home, "keep.txt")
        with open(target, "w", encoding="utf-8") as handle:
            handle.write("old-content")
        before_tmp = set(n for n in os.listdir(tempfile.gettempdir()) if n.startswith("wizard-dl-"))
        self.set_scenario({"doh": [], "http": [http_ok("new content", 200)]})
        code, out, err = run_main(self.mod, {
            "url": "https://93.184.216.34/file.bin", "path": "keep.txt", "overwrite": True})
        self.assertEqual(0, code, err)
        self.assertIn("已在容器内下载文件：keep.txt（HTTP 200，11 B）", out)
        with open(target, encoding="utf-8") as handle:
            self.assertEqual("new content", handle.read())
        calls = self.calls()
        self.assertEqual(1, len(calls))
        argv = calls[0]["argv"]
        self.assertNotIn("--resolve", argv, "IP 字面量目标不需要固定解析结果")
        self.assertIn("-A", argv)
        self.assertIn("--max-filesize", argv)
        self.assertEqual("52428800", argv[argv.index("--max-filesize") + 1])
        self.assertIn("--max-redirs", argv)
        after_tmp = set(n for n in os.listdir(tempfile.gettempdir()) if n.startswith("wizard-dl-"))
        self.assertEqual(before_tmp, after_tmp)

    def test_域名下载固定IP并逐跳校验安全重定向(self):
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")]), doh_answer([(1, "93.184.216.35")])],
            "http": [http_redirect("https://cdn.example.net/final"), http_ok("data", 200)],
        })
        code, out, err = run_main(self.mod, {
            "url": "http://example.com/file", "path": "sub/out.bin"})
        self.assertEqual(0, code, err)
        self.assertIn("已在容器内下载文件：sub/out.bin（HTTP 200，4 B）", out)
        self.assertIn("最终地址：https://cdn.example.net/final", out)
        with open(os.path.join(self.home, "sub", "out.bin"), encoding="utf-8") as handle:
            self.assertEqual("data", handle.read())
        self.assertEqual(2, len(self.calls("doh")))
        http_calls = self.calls("http")
        self.assertEqual(2, len(http_calls))
        self.assertIn("example.com:80:93.184.216.34", http_calls[0]["argv"])
        self.assertIn("cdn.example.net:443:93.184.216.35", http_calls[1]["argv"])

    def test_重定向到内网字面量或解析到内网的域名时拒绝(self):
        self.set_scenario({
            "doh": [doh_answer([(1, "93.184.216.34")])],
            "http": [http_redirect("http://127.0.0.1/secret")],
        })
        code, _, err = run_main(self.mod, {
            "url": "https://example.com/file", "path": "a.bin"})
        self.assertEqual(1, code)
        self.assertIn("下载失败：重定向目标不在允许范围（127.0.0.1）", err)
        self.assertEqual(1, len(self.calls("http")))
        self.assertFalse(os.path.exists(os.path.join(self.home, "a.bin")))

        self.set_scenario({
            "doh": [
                doh_answer([(1, "93.184.216.34")]),
                doh_answer([(1, "10.0.0.9")]),
            ],
            "http": [http_redirect("http://inner.example/x")],
        })
        code, _, err = run_main(self.mod, {
            "url": "https://example.com/file", "path": "b.bin"})
        self.assertEqual(1, code)
        self.assertIn("下载失败：域名解析到本机、内网或保留地址：inner.example", err)
        self.assertEqual(1, len(self.calls("http")))
        self.assertFalse(os.path.exists(os.path.join(self.home, "b.bin")))

    def test_下载直连内网与DoH失败关闭(self):
        for url in ["http://127.0.0.1/a", "http://localhost/a", "http://192.168.1.2/a"]:
            code, _, err = run_main(self.mod, {"url": url, "path": "x.bin"})
            self.assertEqual(1, code)
            self.assertIn("不允许访问本机或内网地址", err)
        self.assertEqual([], self.calls())

        self.set_scenario({"doh": [doh_fail() for _ in range(20)], "http": []})
        code, _, err = run_main(self.mod, {
            "url": "https://example.com/file", "path": "x.bin"})
        self.assertEqual(1, code)
        self.assertIn("下载失败：无法解析目标域名：example.com", err)
        self.assertEqual([], self.calls("http"))

        self.set_scenario({"doh": [doh_answer([(1, "10.0.0.8")])], "http": []})
        code, _, err = run_main(self.mod, {
            "url": "https://example.com/file", "path": "x.bin"})
        self.assertEqual(1, code)
        self.assertIn("下载失败：域名解析到本机、内网或保留地址：example.com", err)
        self.assertEqual([], self.calls("http"))

    def test_HTTP错误_缺失Location_与curl失败(self):
        self.set_scenario({"http": [http_ok("not found", 404)]})
        code, _, err = run_main(self.mod, {
            "url": "https://93.184.216.34/file", "path": "x.bin"})
        self.assertEqual(1, code)
        self.assertIn("下载失败：HTTP 404", err)

        self.set_scenario({"http": [{
            "rc": 0, "headers": "HTTP/1.1 302 Found\r\nContent-Length: 0\r\n\r\n",
            "body": "", "http_code": "302"}]})
        code, _, err = run_main(self.mod, {
            "url": "https://93.184.216.34/file", "path": "x.bin"})
        self.assertEqual(1, code)
        self.assertIn("下载失败：HTTP 302 没有 Location 响应头", err)

        self.set_scenario({"http": [{"rc": 7, "stderr": "curl: (7) Failed to connect"}]})
        code, _, err = run_main(self.mod, {
            "url": "https://93.184.216.34/file", "path": "x.bin"})
        self.assertEqual(1, code)
        self.assertIn("下载失败：curl: (7) Failed to connect", err)
        self.assertFalse(os.path.exists(os.path.join(self.home, "x.bin")))


# ---------------------------------------------------------------------------
# extract_data
# ---------------------------------------------------------------------------

class ExtractDataTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-extract-test.")
        self.home = os.path.join(self.tmp, "home")
        os.makedirs(self.home)
        self.old_home = os.environ.get("WMB_WORK_HOME")
        os.environ["WMB_WORK_HOME"] = self.home
        self.mod = load_tool_module("extract_data")

    def tearDown(self):
        if self.old_home is None:
            os.environ.pop("WMB_WORK_HOME", None)
        else:
            os.environ["WMB_WORK_HOME"] = self.old_home
        shutil.rmtree(self.tmp, ignore_errors=True)

    def write_home(self, rel, content, mode="w"):
        path = os.path.join(self.home, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        if "b" in mode:
            with open(path, mode) as handle:
                handle.write(content)
        else:
            with open(path, mode, encoding="utf-8") as handle:
                handle.write(content)
        return path

    def html_fixture(self):
        payload = ('{"app":{"video":{"detail":{"id":"123","title":"测试视频",'
                   '"author":{"name":"小明"},"items":[{"name":"a"},{"name":"b"}]}}}}')
        encoded = urllib.parse.quote_plus(payload)
        html = (
            '<!DOCTYPE html><html><head>\n'
            '<script id="RENDER_DATA" type="application/json">%s</script>\n'
            '<script>window.__INIT_PROPS__ = {"page":"search"};</script>\n'
            '</head><body><div>页面</div></body></html>\n'
        ) % encoded
        return html

    def test_HTML摘要与html_get按路径提取及脚本识别(self):
        html = self.html_fixture()
        self.write_home("page.html", html)

        code, out, err = run_main(self.mod, {"path": "page.html", "action": "summary"})
        self.assertEqual(0, code, err)
        self.assertIn("RENDER_DATA", out)
        self.assertIn("__INIT_PROPS__", out)
        self.assertIn("URL 编码 JSON", out)
        self.assertIn("含 __INIT_PROPS__", out)
        self.assertIn("不要直接打印整段脚本", out)

        code, out, err = run_main(self.mod, {
            "path": "page.html", "action": "html_get", "script": "RENDER_DATA",
            "key": "app.video.detail.items.1.name"})
        self.assertEqual(0, code, err)
        self.assertIn("b", out)
        self.assertIn("page.html · RENDER_DATA · app.video.detail.items.1.name", out)

        code, out, err = run_main(self.mod, {
            "path": "page.html", "action": "html_get", "script": "RENDER_DATA",
            "key": "app.video.detail"})
        self.assertEqual(0, code, err)
        self.assertIn("对象", out)
        self.assertNotIn("RENDER_DATA</script>", out)

        code, out, err = run_main(self.mod, {
            "path": "page.html", "action": "html_get", "script": "__INIT_PROPS__", "key": "page"})
        self.assertEqual(0, code, err)
        self.assertIn("search", out)

        # 省略 script 选最大脚本，不带 key 返回结构摘要
        code, out, err = run_main(self.mod, {"path": "page.html", "action": "html_get"})
        self.assertEqual(0, code, err)
        self.assertIn("脚本：RENDER_DATA", out)
        self.assertIn("顶层类型：object", out)
        self.assertIn("app.video", out)
        # 路径支持数组下标写法与 $ 前缀
        code, out, err = run_main(self.mod, {
            "path": "page.html", "action": "html_get", "script": "RENDER_DATA",
            "key": "$.app.video.detail.items[0].name"})
        self.assertEqual(0, code, err)
        self.assertIn("：a", out)

    def test_HTML脚本不是JSON或找不到脚本时给出提示(self):
        html = (
            '<html><head><script id="CODE">var demo = 1;</script>'
            '<script type="text/x-note">window.__NEXT_DATA__ = {"props":{"ok":true}};</script>'
            '</head></html>'
        )
        self.write_home("weird.html", html)
        code, out, err = run_main(self.mod, {
            "path": "weird.html", "action": "html_get", "script": "CODE"})
        self.assertEqual(0, code, err)
        self.assertIn("不是可解析的 JSON", out)
        self.assertIn("var demo = 1;", out)

        code, out, err = run_main(self.mod, {
            "path": "weird.html", "action": "html_get", "script": "does-not-exist"})
        self.assertEqual(0, code, err)
        self.assertIn("没有找到脚本：does-not-exist", out)
        self.assertIn("CODE(", out)

        code, out, err = run_main(self.mod, {
            "path": "weird.html", "action": "html_get", "script": "__NEXT_DATA__",
            "key": "props.ok"})
        self.assertEqual(0, code, err)
        self.assertIn("true", out)

        self.write_home("plain.html", "<html><body>no scripts</body></html>")
        code, out, err = run_main(self.mod, {"path": "plain.html", "action": "html_get"})
        self.assertEqual(0, code, err)
        self.assertIn("没有发现 <script> 内嵌脚本", out)
        code, out, err = run_main(self.mod, {"path": "plain.html", "action": "summary"})
        self.assertEqual(0, code, err)
        self.assertIn("没有发现 <script> 内嵌脚本", out)

    def test_JSON摘要与json_get字段读取与数组分页(self):
        items = ",".join(
            '{"id":%d,"title":"title-%d","desc":"%s"}' % (i, i, "x" * 80)
            for i in range(80)
        )
        raw = '{"code":0,"data":{"list":[%s]}}' % items
        self.write_home("data.json", raw)

        code, out, err = run_main(self.mod, {"path": "data.json", "action": "summary"})
        self.assertEqual(0, code, err)
        self.assertIn("顶层类型：object", out)
        self.assertIn("data", out)
        self.assertIn("array", out)
        self.assertIn("json_get", out)

        code, out, err = run_main(self.mod, {
            "path": "data.json", "action": "json_get", "key": "data.list.0.title"})
        self.assertEqual(0, code, err)
        self.assertIn("title-0", out)

        code, out, err = run_main(self.mod, {
            "path": "data.json", "action": "json_get", "key": "data.list[1].title"})
        self.assertEqual(0, code, err)
        self.assertIn("title-1", out)

        code, out, err = run_main(self.mod, {
            "path": "data.json", "action": "json_get", "key": "data.list",
            "offset": 10, "limit": 1200})
        self.assertEqual(0, code, err)
        self.assertIn("数组共 80 项", out)
        self.assertIn("title-10", out)
        self.assertTrue(("输出已截断" in out) or ("offset=" in out))
        self.assertLessEqual(len(out), 1300)

        code, out, err = run_main(self.mod, {
            "path": "data.json", "action": "json_get", "key": "data.none"})
        self.assertEqual(0, code, err)
        self.assertIn("找不到路径", out)

        code, out, err = run_main(self.mod, {
            "path": "data.json", "action": "json_get", "key": "data.list", "offset": 999})
        self.assertEqual(0, code, err)
        self.assertIn("offset=999 已超出范围", out)

        # limit 下限 400：极端截断提示中显示 400
        huge = '{"data":{"text":"%s"}}' % ("y" * 5000)
        self.write_home("huge.json", huge)
        code, out, err = run_main(self.mod, {
            "path": "huge.json", "action": "json_get", "key": "data.text", "limit": 10})
        self.assertEqual(0, code, err)
        self.assertIn("仅显示前 400 字符", out)

    def test_JSON空路径_非法JSON与无效action(self):
        self.write_home("obj.json", '{"a":{"b":1},"arr":["x",{"k":"v"}],"n":null}')
        code, out, err = run_main(self.mod, {
            "path": "obj.json", "action": "json_get", "key": "arr[1].k"})
        self.assertEqual(0, code, err)
        self.assertIn("v", out)
        code, out, err = run_main(self.mod, {
            "path": "obj.json", "action": "json_get", "key": "n"})
        self.assertEqual(0, code, err)
        self.assertIn("找不到路径", out)
        code, out, err = run_main(self.mod, {
            "path": "obj.json", "action": "json_get", "key": ""})
        self.assertEqual(0, code, err)
        self.assertIn("a: object", out)
        self.assertIn("arr: array", out)

        self.write_home("bad.json", "{not valid json")
        code, out, err = run_main(self.mod, {"path": "bad.json", "action": "summary"})
        self.assertEqual(0, code, err)
        self.assertIn("无法解析为 JSON", out)
        code, out, err = run_main(self.mod, {"path": "bad.json", "action": "json_get", "key": "a"})
        self.assertEqual(0, code, err)
        self.assertIn("无法解析为 JSON", out)

        # action 不在枚举时由 wmb-tool 前置拒绝；直接调 inspect 仍有兜底错误
        output, is_error = self.mod.inspect("obj.json", '{"a":1}', "other")
        self.assertTrue(is_error)
        self.assertIn("action 只能是 summary、json_get 或 html_get", output)

    def test_工作区路径约束与文件大小二进制校验(self):
        code, _, err = run_main(self.mod, {"path": "  ", "action": "summary"})
        self.assertEqual(1, code)
        self.assertIn("path 不能为空", err)

        code, _, err = run_main(self.mod, {"path": self.home, "action": "summary"})
        self.assertEqual(1, code)
        self.assertIn("path 需要指向具体文件", err)

        code, _, err = run_main(self.mod, {"path": "/etc/passwd", "action": "summary"})
        self.assertEqual(1, code)
        self.assertIn("extract_data 只读取工作区内的文件", err)

        outside = os.path.join(self.tmp, "outside.json")
        with open(outside, "w", encoding="utf-8") as handle:
            handle.write('{"a":1}')
        code, _, err = run_main(self.mod, {"path": "../outside.json", "action": "summary"})
        self.assertEqual(1, code)
        self.assertIn("超出当前工作区范围", err)
        os.symlink(outside, os.path.join(self.home, "link.json"))
        code, _, err = run_main(self.mod, {"path": "link.json", "action": "summary"})
        self.assertEqual(1, code)
        self.assertIn("超出当前工作区范围", err)

        code, _, err = run_main(self.mod, {"path": "missing.json", "action": "summary"})
        self.assertEqual(1, code)
        self.assertIn("文件不存在", err)

        self.write_home("binary.bin", b'{"a":1}\x00rest', mode="wb")
        code, _, err = run_main(self.mod, {"path": "binary.bin", "action": "summary"})
        self.assertEqual(1, code)
        self.assertIn("文件是二进制内容", err)

        self.write_home("empty.json", "")
        code, out, err = run_main(self.mod, {"path": "empty.json", "action": "summary"})
        self.assertEqual(0, code, err)
        self.assertIn("文件内容为空：empty.json", out)

        large = os.path.join(self.home, "large.json")
        with open(large, "wb") as handle:
            handle.truncate(16 * 1024 * 1024 + 10)
        code, _, err = run_main(self.mod, {"path": "large.json", "action": "summary"})
        self.assertEqual(1, code)
        self.assertIn("文件过大（16.0 MB）", err)

        # /root 前缀在测试根下等价地被接受；带 /root/ 前缀的相对名显示保留
        self.write_home("ok.json", '{"v":"ok"}')
        code, out, err = run_main(self.mod, {
            "path": self.home + "/ok.json", "action": "json_get", "key": "v"})
        self.assertEqual(0, code, err)
        self.assertIn("ok", out)

    def test_通过wmb_tool端到端运行三种action(self):
        env_dir = tempfile.mkdtemp(prefix="wmb-extract-e2e.")
        try:
            global_root = os.path.join(env_dir, "global")
            cwd = os.path.join(env_dir, "cwd")
            os.makedirs(cwd)
            env = dict(os.environ)
            env["WIZARD_GLOBAL_TOOLS"] = global_root
            env["WIZARD_WORKSPACE_TOOLS"] = os.path.join(env_dir, "ws")
            env["WIZARD_TOOL_CWD"] = cwd
            env["WMB_WORK_HOME"] = cwd
            proc = subprocess.run(
                [PY, TOOL, "install", os.path.join(PRELOAD, "extract_data"), "--scope", "global"],
                capture_output=True, text=True, env=env, cwd=cwd)
            self.assertEqual(0, proc.returncode, proc.stderr)
            with open(os.path.join(cwd, "data.json"), "w", encoding="utf-8") as handle:
                handle.write('{"data":{"items":[{"name":"first"},{"name":"second"}]}}')
            with open(os.path.join(cwd, "page.html"), "w", encoding="utf-8") as handle:
                handle.write(self.html_fixture())

            def run_tool(args):
                return subprocess.run(
                    [PY, TOOL, "run", "extract_data"],
                    input=json.dumps(args, ensure_ascii=False),
                    capture_output=True, text=True, env=env, cwd=cwd)

            proc = run_tool({"path": "data.json", "action": "summary"})
            self.assertEqual(0, proc.returncode, proc.stderr)
            self.assertIn("顶层类型：object", proc.stdout)
            proc = run_tool({"path": "data.json", "action": "json_get", "key": "data.items.1.name"})
            self.assertEqual(0, proc.returncode, proc.stderr)
            self.assertIn("second", proc.stdout)
            proc = run_tool({"path": "page.html", "action": "html_get", "script": "RENDER_DATA",
                             "key": "app.video.detail.title"})
            self.assertEqual(0, proc.returncode, proc.stderr)
            self.assertIn("测试视频", proc.stdout)
            # action 枚举校验由 wmb-tool 前置执行
            proc = run_tool({"path": "data.json", "action": "bogus"})
            self.assertEqual(2, proc.returncode)
            self.assertIn("参数校验失败", proc.stderr)
        finally:
            shutil.rmtree(env_dir, ignore_errors=True)


# ---------------------------------------------------------------------------
# 清单字段
# ---------------------------------------------------------------------------

class ManifestTests(unittest.TestCase):
    def manifest(self, name):
        with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as handle:
            return json.load(handle)

    def test_三个工具包manifest字段与旧定义对齐(self):
        extract = self.manifest("extract_data")
        self.assertEqual("提取网页数据", extract["title"])
        self.assertEqual("网页与数据", extract["group"])
        self.assertTrue(extract["readOnly"])
        self.assertFalse(extract["stateChange"])
        self.assertEqual("never", extract["approval"])
        self.assertEqual(60, extract["timeoutSec"])
        self.assertEqual(["path", "action"], extract["parameters"]["required"])
        self.assertEqual(["summary", "json_get", "html_get"],
                         extract["parameters"]["properties"]["action"]["enum"])
        for key in ("path", "key", "script", "offset", "limit"):
            self.assertIn(key, extract["parameters"]["properties"])

        http = self.manifest("http_request")
        self.assertEqual("发送请求", http["title"])
        self.assertEqual("网页与数据", http["group"])
        self.assertFalse(http["readOnly"])
        self.assertFalse(http["stateChange"])
        self.assertEqual("always", http["approval"])
        self.assertEqual(70, http["timeoutSec"])
        self.assertEqual(["url"], http["parameters"]["required"])
        for key in ("url", "method", "body", "headers"):
            self.assertIn(key, http["parameters"]["properties"])
        self.assertFalse(any("cookie" in k.lower() for k in http["parameters"]["properties"]),
                         "http_request 不应暴露 Cookie 参数")

        download = self.manifest("download_file")
        self.assertEqual("下载文件到容器", download["title"])
        self.assertEqual("网页与数据", download["group"])
        self.assertFalse(download["readOnly"])
        self.assertTrue(download["stateChange"])
        self.assertEqual("always", download["approval"])
        self.assertEqual(100, download["timeoutSec"])
        self.assertEqual(["url", "path"], download["parameters"]["required"])
        self.assertEqual("boolean", download["parameters"]["properties"]["overwrite"]["type"])

    def test_wmb_tool校验通过(self):
        for name in ("extract_data", "http_request", "download_file"):
            proc = subprocess.run(
                [PY, TOOL, "validate", os.path.join(PRELOAD, name)],
                capture_output=True, text=True)
            self.assertEqual(0, proc.returncode, proc.stderr)
            self.assertIn("OK\t%s\t" % name, proc.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)