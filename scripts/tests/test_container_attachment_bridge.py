#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""attachment_list / attachment_inspect 宿主桥 v1 链路自测（Python3 标准库 unittest）。

全部本地 fake bridge TCP 服务 + 临时运行时文件，不依赖 Kotlin、真实网络或真实宿主。

覆盖：
- 两个工具成功返回：请求 v/id/token/method/params 正确，workspace_id/task_id 默认值与透传，
  inspect 的 id 会 trim；isError 与 artifact 透传到最终信封；
- 扩展信封：media（缺省 []）与 visionRefused（缺省 false）原样透传；缺省字段兼容；
  media 非数组、visionRefused 非布尔值均报协议错误；>4MB（6MB base64）响应可完整读取；
- 宿主 ok=false：信封 isError=true、output 带中文说明与 code/message、artifact 为空、退出码 0；
- 运行时文件缺失/坏 JSON/缺字段/非 tcp/非回环 host、连接拒绝、读超时、坏 JSON 响应、
  错误 v/id、缺 result/output、服务提前断开：均输出合法 JSON 信封 isError=true 且中文错误；
- inspect 缺/空 id 不发桥请求，直接返回原 Kotlin 文案；
- wmb-tool run 端到端：成功退出 0；宿主 isError=true 时 wmb-tool 退出 1，但 stdout 仍是完整合法信封；
- 两个包 validate 通过、清单字段齐全、无跨包 import、仅标准库、无 __pycache__。

运行：
  python3 -B scripts/tests/test_container_attachment_bridge.py
"""

import base64
import json
import os
import shutil
import socket
import subprocess
import sys

sys.dont_write_bytecode = True

import tempfile
import threading
import time
import unittest

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
PY = sys.executable

LIST_PKG = "attachment_list"
INSPECT_PKG = "attachment_inspect"

MISSING_ID_MESSAGE = (
    "attachment_inspect 需要提供附件编号，参数名必须是 id"
    "（不是 attachment_id 等其他名称）；可先用 attachment_list 查看附件编号。"
)

STDLIB_MODULES = {
    "json", "os", "sys", "socket", "uuid", "re", "time", "threading",
    "hashlib", "math", "io", "subprocess", "ast", "bridge_client",
}


class FakeBridge:
    """本地回环 TCP 假宿主桥，按配置应答并记录收到的请求。"""

    def __init__(self, mode="handler", response=None, raw=None, handler=None):
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(8)
        self.port = self.sock.getsockname()[1]
        self.mode = mode
        self.response = response
        self.raw = raw
        self.handler = handler
        self.echo_id = True
        if mode == "handler" and handler is None:
            self.mode = "response"
        self.requests = []
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._serve, daemon=True)
        self._thread.start()

    def _serve(self):
        self.sock.settimeout(0.2)
        while not self._stop.is_set():
            try:
                conn, _ = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._handle, args=(conn,), daemon=True).start()

    def _handle(self, conn):
        try:
            if self.mode == "close_after_connect":
                return
            conn.settimeout(30)
            data = b""
            while b"\n" not in data:
                chunk = conn.recv(4096)
                if not chunk:
                    break
                data += chunk
            if data:
                try:
                    req = json.loads(data.decode("utf-8"))
                except ValueError:
                    req = None
                with self._lock:
                    self.requests.append(req)
            if self.mode == "hang":
                time.sleep(2.0)
                return
            if self.mode == "close_after_read":
                return
            if self.mode == "handler":
                body_obj = self.handler(req)
            elif self.mode == "raw":
                body = self.raw if isinstance(self.raw, bytes) else self.raw.encode("utf-8")
                conn.sendall(body)
                return
            else:
                body_obj = self.response
            if self.echo_id and isinstance(body_obj, dict) and isinstance(req, dict):
                body_obj["id"] = req.get("id", body_obj.get("id"))
            body = json.dumps(body_obj, ensure_ascii=False).encode("utf-8") + b"\n"
            conn.sendall(body)
        except OSError:
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def stop(self):
        self._stop.set()
        try:
            self.sock.close()
        except OSError:
            pass

    def latest_request(self):
        with self._lock:
            return self.requests[-1] if self.requests else None


_ABSENT = object()


def success_result(output="清单内容", is_error=False, artifact="art-1",
                   media=_ABSENT, vision_refused=_ABSENT):
    result = {"output": output, "isError": is_error, "artifact": artifact}
    if media is not _ABSENT:
        result["media"] = media
    if vision_refused is not _ABSENT:
        result["visionRefused"] = vision_refused
    return {
        "v": 1,
        "id": "ignored",
        "ok": True,
        "result": result,
    }


def write_runtime(path, port, **overrides):
    data = {"schema": 1, "transport": "tcp", "host": "127.0.0.1",
            "port": port, "token": "test-token"}
    data.update(overrides)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f)


def base_env(tmp, runtime_path, extra=None):
    env = dict(os.environ)
    for key in ("WMB_HOST_BRIDGE_FILE", "WMB_WORKSPACE_ID", "WMB_TASK_ID",
                "WMB_HOST_BRIDGE_TIMEOUT_MS"):
        env.pop(key, None)
    env["WMB_HOST_BRIDGE_FILE"] = runtime_path
    if extra:
        env.update(extra)
    return env


def run_main(pkg, stdin_obj, env):
    main_py = os.path.join(PRELOAD, pkg, "main.py")
    proc = subprocess.run(
        [PY, "-B", main_py],
        input=json.dumps(stdin_obj), capture_output=True, text=True, env=env,
    )
    envelope = json.loads(proc.stdout)
    return proc.returncode, envelope, proc.stderr


class BridgeSuccessTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attachment-bridge-test.")
        self.bridge = FakeBridge(handler=lambda req: success_result())

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _env(self, extra=None):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        return base_env(self.tmp, rt, extra)

    def test_list_success_request_fields_and_default_ids(self):
        env = self._env()
        code, envelope, err = run_main(LIST_PKG, {}, env)
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["ok"])
        self.assertFalse(envelope["isError"])
        self.assertEqual(envelope["output"], "清单内容")
        self.assertEqual(envelope["artifact"], "art-1")
        self.assertEqual(envelope["media"], [])
        self.assertFalse(envelope["visionRefused"])

        req = self.bridge.latest_request()
        self.assertIsNotNone(req)
        self.assertEqual(req["v"], 1)
        self.assertEqual(req["method"], "attachment.list")
        self.assertEqual(req["token"], "test-token")
        self.assertEqual(len(req["id"]), 32)
        self.assertEqual(req["params"]["workspace_id"], "default")
        self.assertEqual(req["params"]["task_id"], "default")
        self.assertNotIn("id", req["params"])

    def test_list_env_workspace_task_ids_passed(self):
        env = self._env({"WMB_WORKSPACE_ID": "ws-9", "WMB_TASK_ID": "task-7"})
        code, envelope, err = run_main(LIST_PKG, {}, env)
        self.assertEqual(code, 0, err)
        req = self.bridge.latest_request()
        self.assertEqual(req["params"]["workspace_id"], "ws-9")
        self.assertEqual(req["params"]["task_id"], "task-7")

    def test_inspect_success_id_trimmed(self):
        def handler(req):
            return success_result(output="附件详情：a12", artifact="art-inspect")

        self.bridge.handler = handler
        env = self._env({"WMB_WORKSPACE_ID": "ws-3"})
        code, envelope, err = run_main(INSPECT_PKG, {"id": "  a12  "}, env)
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["ok"])
        self.assertEqual(envelope["output"], "附件详情：a12")
        self.assertEqual(envelope["artifact"], "art-inspect")

        req = self.bridge.latest_request()
        self.assertEqual(req["method"], "attachment.inspect")
        self.assertEqual(req["params"]["id"], "a12")
        self.assertEqual(req["params"]["workspace_id"], "ws-3")
        self.assertEqual(req["params"]["task_id"], "default")

    def test_is_error_and_artifact_passthrough(self):
        def handler(req):
            return success_result(output="部分附件处理失败", is_error=True, artifact="art-xyz")

        self.bridge.handler = handler
        env = self._env()
        code, envelope, err = run_main(LIST_PKG, {}, env)
        self.assertEqual(code, 0, err)
        self.assertFalse(envelope["ok"])
        self.assertTrue(envelope["isError"])
        self.assertEqual(envelope["output"], "部分附件处理失败")
        self.assertEqual(envelope["artifact"], "art-xyz")

    def test_default_media_and_vision_refused_compat(self):
        # 宿主 result 不带 media/visionRefused 时按缺省值兼容
        env = self._env()
        code, envelope, err = run_main(LIST_PKG, {}, env)
        self.assertEqual(code, 0, err)
        self.assertEqual(envelope["media"], [])
        self.assertFalse(envelope["visionRefused"])

    def test_media_and_vision_refused_passthrough(self):
        media = [{"type": "image", "data": "abc123"}, {"type": "file", "name": "a.txt"}]

        def handler(req):
            return success_result(media=media, vision_refused=True)

        self.bridge.handler = handler
        env = self._env()
        code, envelope, err = run_main(LIST_PKG, {}, env)
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["ok"])
        self.assertEqual(envelope["media"], media)
        self.assertTrue(envelope["visionRefused"])

    def test_inspect_media_and_vision_refused_passthrough(self):
        media = [{"type": "image", "data": "img-data"}]

        def handler(req):
            return success_result(output="附件详情：a12", media=media, vision_refused=False)

        self.bridge.handler = handler
        env = self._env()
        code, envelope, err = run_main(INSPECT_PKG, {"id": "a12"}, env)
        self.assertEqual(code, 0, err)
        self.assertEqual(envelope["media"], media)
        self.assertFalse(envelope["visionRefused"])

    def test_large_response_over_4mb_readable(self):
        # 6MB base64（4.5MB 字节 -> 6,000,000 字符）放在 media 中，整行响应 >4MB
        blob = base64.b64encode(b"x" * 4_500_000).decode("ascii")
        self.assertEqual(len(blob), 6_000_000)

        def handler(req):
            return success_result(media=[{"type": "image", "data": blob}])

        self.bridge.handler = handler
        env = self._env()
        proc = subprocess.run(
            [PY, "-B", os.path.join(PRELOAD, LIST_PKG, "main.py")],
            input="{}", capture_output=True, text=True, env=env,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        lines = [line for line in proc.stdout.splitlines() if line.strip()]
        self.assertEqual(len(lines), 1)
        envelope = json.loads(lines[0])
        self.assertTrue(envelope["ok"])
        self.assertEqual(len(envelope["media"]), 1)
        self.assertEqual(envelope["media"][0]["data"], blob)
        self.assertFalse(envelope["visionRefused"])


class BridgeHostErrorTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attachment-bridge-test.")
        self.bridge = FakeBridge(handler=lambda req: {
            "v": 1, "id": "ignored", "ok": False,
            "error": {"code": "ATTACHMENT_NOT_FOUND", "message": "编号不存在"},
        })

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_host_error_envelope_exit_zero(self):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        env = base_env(self.tmp, rt)
        code, envelope, err = run_main(LIST_PKG, {}, env)
        self.assertEqual(code, 0, err)
        self.assertFalse(envelope["ok"])
        self.assertTrue(envelope["isError"])
        self.assertEqual(envelope["artifact"], "")
        self.assertIn("宿主桥调用失败", envelope["output"])
        self.assertIn("ATTACHMENT_NOT_FOUND", envelope["output"])
        self.assertIn("编号不存在", envelope["output"])

        # stdout 是唯一一行合法 JSON 信封
        proc = subprocess.run(
            [PY, "-B", os.path.join(PRELOAD, LIST_PKG, "main.py")],
            input="{}", capture_output=True, text=True, env=env,
        )
        self.assertEqual(proc.returncode, 0)
        lines = [line for line in proc.stdout.splitlines() if line.strip()]
        self.assertEqual(len(lines), 1)
        json.loads(lines[0])


class BridgeRuntimeFailureTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attachment-bridge-test.")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _run(self, pkg, stdin_obj, extra=None, runtime_builder=None):
        rt = os.path.join(self.tmp, "host-bridge.json")
        if runtime_builder is not None:
            runtime_builder(rt)
        env = base_env(self.tmp, rt, extra)
        return run_main(pkg, stdin_obj, env)

    def _assert_local_error(self, envelope, needle):
        self.assertTrue(envelope["isError"])
        self.assertFalse(envelope["ok"])
        self.assertEqual(envelope["artifact"], "")
        self.assertIn(needle, envelope["output"])

    def test_missing_runtime_file(self):
        rt = os.path.join(self.tmp, "nope", "host-bridge.json")
        env = base_env(self.tmp, rt)
        code, envelope, err = run_main(LIST_PKG, {}, env)
        self.assertEqual(code, 0, err)
        self._assert_local_error(envelope, "宿主桥尚未就绪")
        self.assertIn("运行时文件", envelope["output"])

    def test_runtime_bad_json(self):
        def builder(rt):
            with open(rt, "wb") as f:
                f.write(b"{not json")
        code, envelope, err = self._run(LIST_PKG, {}, runtime_builder=builder)
        self.assertEqual(code, 0, err)
        self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_missing_field(self):
        def builder(rt):
            with open(rt, "w", encoding="utf-8") as f:
                json.dump({"schema": 1, "transport": "tcp", "host": "127.0.0.1"}, f)
        code, envelope, err = self._run(LIST_PKG, {}, runtime_builder=builder)
        self.assertEqual(code, 0, err)
        self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_non_tcp(self):
        def builder(rt):
            write_runtime(rt, 1, transport="unix")
        code, envelope, err = self._run(LIST_PKG, {}, runtime_builder=builder)
        self.assertEqual(code, 0, err)
        self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_non_loopback_host(self):
        def builder(rt):
            write_runtime(rt, 1, host="10.0.0.5")
        code, envelope, err = self._run(LIST_PKG, {}, runtime_builder=builder)
        self.assertEqual(code, 0, err)
        self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_connection_refused(self):
        code, envelope, err = self._run(
            LIST_PKG, {}, runtime_builder=lambda rt: write_runtime(rt, 1))
        self.assertEqual(code, 0, err)
        self._assert_local_error(envelope, "连接宿主桥失败")

    def test_read_timeout(self):
        bridge = FakeBridge(mode="hang")
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt, {"WMB_HOST_BRIDGE_TIMEOUT_MS": "300"})
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥请求超时")
        finally:
            bridge.stop()

    def test_bad_json_response(self):
        bridge = FakeBridge(mode="raw", raw="not-json\n")
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥响应格式错误")
        finally:
            bridge.stop()

    def test_wrong_version(self):
        bridge = FakeBridge(response={"v": 2, "id": "x", "ok": True,
                                     "result": {"output": "x", "isError": False, "artifact": ""}})
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_wrong_response_id(self):
        bridge = FakeBridge(response={"v": 1, "id": "other", "ok": True,
                                     "result": {"output": "x", "isError": False, "artifact": ""}})
        bridge.echo_id = False
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_missing_result_object(self):
        bridge = FakeBridge(response={"v": 1, "id": "ignored", "ok": True})
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_missing_output_field(self):
        bridge = FakeBridge(response={"v": 1, "id": "ignored", "ok": True,
                                     "result": {"isError": False, "artifact": ""}})
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_media_non_list_protocol_error(self):
        bridge = FakeBridge(response=success_result(media="not-a-list"))
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥协议错误")
            self.assertIn("result.media", envelope["output"])
        finally:
            bridge.stop()

    def test_vision_refused_non_bool_protocol_error(self):
        bridge = FakeBridge(response=success_result(vision_refused="yes"))
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥协议错误")
            self.assertIn("result.visionRefused", envelope["output"])
        finally:
            bridge.stop()

    def test_server_disconnect_after_connect(self):
        bridge = FakeBridge(mode="close_after_connect")
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥响应格式错误")
        finally:
            bridge.stop()

    def test_server_disconnect_after_read(self):
        bridge = FakeBridge(mode="close_after_read")
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(LIST_PKG, {}, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥响应格式错误")
            self.assertEqual(len(bridge.requests), 1)
        finally:
            bridge.stop()


class InspectMissingIdTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attachment-bridge-test.")
        self.bridge = FakeBridge(handler=lambda req: success_result())

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _run(self, stdin_obj):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        env = base_env(self.tmp, rt)
        return run_main(INSPECT_PKG, stdin_obj, env)

    def test_missing_id(self):
        code, envelope, err = self._run({})
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["isError"])
        self.assertEqual(envelope["output"], MISSING_ID_MESSAGE)
        self.assertIsNone(self.bridge.latest_request())

    def test_non_string_id(self):
        code, envelope, err = self._run({"id": 123})
        self.assertEqual(code, 0, err)
        self.assertEqual(envelope["output"], MISSING_ID_MESSAGE)
        self.assertIsNone(self.bridge.latest_request())

    def test_empty_and_whitespace_id(self):
        for stdin_obj in ({"id": ""}, {"id": "   "}, {"id": "\t"}):
            code, envelope, err = self._run(stdin_obj)
            self.assertEqual(code, 0, err)
            self.assertEqual(envelope["output"], MISSING_ID_MESSAGE)
        self.assertIsNone(self.bridge.latest_request())


class WmbToolEndToEndTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attachment-bridge-e2e.")
        self.global_root = os.path.join(self.tmp, "global")
        self.workspace_root = os.path.join(self.tmp, "workspace")
        self.cwd = os.path.join(self.tmp, "cwd")
        os.makedirs(self.cwd)
        self.bridge = FakeBridge(handler=lambda req: success_result())

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _env(self, extra=None):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        env = base_env(self.tmp, rt, extra)
        env["WIZARD_GLOBAL_TOOLS"] = self.global_root
        env["WIZARD_WORKSPACE_TOOLS"] = self.workspace_root
        env["WIZARD_TOOL_CWD"] = self.cwd
        env["WMB_WORK_HOME"] = self.cwd
        return env

    def _install(self, env):
        for name in (LIST_PKG, INSPECT_PKG):
            pkg = os.path.join(PRELOAD, name)
            proc = subprocess.run(
                [PY, TOOL, "install", pkg, "--scope", "global"],
                capture_output=True, text=True, env=env, cwd=self.cwd,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_run_list_envelope(self):
        env = self._env()
        self._install(env)
        proc = subprocess.run(
            [PY, TOOL, "run", LIST_PKG], input="{}",
            capture_output=True, text=True, env=env, cwd=self.cwd,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        envelope = json.loads(proc.stdout)
        self.assertTrue(envelope["ok"])
        self.assertFalse(envelope["isError"])
        self.assertEqual(envelope["output"], "清单内容")
        self.assertEqual(envelope["artifact"], "art-1")
        req = self.bridge.latest_request()
        self.assertEqual(req["method"], "attachment.list")

    def test_run_inspect_envelope(self):
        self.bridge.handler = lambda req: success_result(output="详情：a7", artifact="art-a7")
        env = self._env()
        self._install(env)
        proc = subprocess.run(
            [PY, TOOL, "run", INSPECT_PKG], input=json.dumps({"id": "  a7  "}),
            capture_output=True, text=True, env=env, cwd=self.cwd,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        envelope = json.loads(proc.stdout)
        self.assertTrue(envelope["ok"])
        self.assertEqual(envelope["artifact"], "art-a7")
        req = self.bridge.latest_request()
        self.assertEqual(req["params"]["id"], "a7")

    def test_run_host_is_error_exit1_but_valid_envelope(self):
        self.bridge.handler = lambda req: success_result(
            output="部分失败", is_error=True, artifact="art-err")
        env = self._env()
        self._install(env)
        proc = subprocess.run(
            [PY, TOOL, "run", LIST_PKG], input="{}",
            capture_output=True, text=True, env=env, cwd=self.cwd,
        )
        self.assertEqual(proc.returncode, 1)
        envelope = json.loads(proc.stdout)
        self.assertTrue(envelope["isError"])
        self.assertEqual(envelope["output"], "部分失败")
        self.assertEqual(envelope["artifact"], "art-err")

    def test_run_host_error_exit1_but_valid_envelope(self):
        self.bridge.handler = lambda req: {
            "v": 1, "id": "x", "ok": False,
            "error": {"code": "E_UPSTREAM", "message": "上游不可用"},
        }
        env = self._env()
        self._install(env)
        proc = subprocess.run(
            [PY, TOOL, "run", LIST_PKG], input="{}",
            capture_output=True, text=True, env=env, cwd=self.cwd,
        )
        self.assertEqual(proc.returncode, 1)
        envelope = json.loads(proc.stdout)
        self.assertTrue(envelope["isError"])
        self.assertIn("宿主桥调用失败", envelope["output"])
        self.assertIn("E_UPSTREAM", envelope["output"])
        self.assertEqual(envelope["artifact"], "")


class PackageIntegrityTests(unittest.TestCase):
    def test_validate_both_packages(self):
        for name in (LIST_PKG, INSPECT_PKG):
            proc = subprocess.run(
                [PY, TOOL, "validate", os.path.join(PRELOAD, name)],
                capture_output=True, text=True,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertIn("OK\t%s\t" % name, proc.stdout)

    def test_manifest_fields_complete(self):
        expected_keys = {
            "schema", "name", "version", "title", "description", "group",
            "runtime", "entry", "keywords", "aliases", "notFor", "readOnly",
            "stateChange", "approval", "timeoutSec", "output", "parameters", "examples",
        }
        for name in (LIST_PKG, INSPECT_PKG):
            with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as f:
                manifest = json.load(f)
            self.assertEqual(expected_keys, set(manifest.keys()), name)
            self.assertEqual(manifest["schema"], 1)
            self.assertEqual(manifest["version"], "1.0.0")
            self.assertEqual(manifest["runtime"], "python3")
            self.assertEqual(manifest["entry"], "main.py")
            self.assertEqual(manifest["output"], "json")
            self.assertTrue(manifest["readOnly"])
            self.assertFalse(manifest["stateChange"])
            self.assertEqual(manifest["approval"], "never")
            self.assertEqual(manifest["timeoutSec"], 60)
            self.assertEqual(manifest["examples"], [])

    def test_no_cross_package_import(self):
        import ast
        forbidden = {LIST_PKG, INSPECT_PKG}
        for name in (LIST_PKG, INSPECT_PKG):
            for fname in ("main.py", "bridge_client.py"):
                path = os.path.join(PRELOAD, name, fname)
                with open(path, encoding="utf-8") as f:
                    tree = ast.parse(f.read())
                for node in ast.walk(tree):
                    if isinstance(node, ast.Import):
                        for alias in node.names:
                            self.assertNotIn(alias.name.split(".")[0], forbidden, path)
                    elif isinstance(node, ast.ImportFrom):
                        self.assertNotIn((node.module or "").split(".")[0], forbidden, path)

    def test_only_stdlib_imports(self):
        import ast
        for name in (LIST_PKG, INSPECT_PKG):
            for fname in ("main.py", "bridge_client.py"):
                path = os.path.join(PRELOAD, name, fname)
                with open(path, encoding="utf-8") as f:
                    tree = ast.parse(f.read())
                for node in ast.walk(tree):
                    if isinstance(node, ast.Import):
                        for alias in node.names:
                            self.assertIn(alias.name.split(".")[0], STDLIB_MODULES, path)
                    elif isinstance(node, ast.ImportFrom):
                        self.assertIn(node.module.split(".")[0], STDLIB_MODULES, path)

    def test_no_pycache(self):
        for name in (LIST_PKG, INSPECT_PKG):
            self.assertFalse(os.path.exists(os.path.join(PRELOAD, name, "__pycache__")), name)


if __name__ == "__main__":
    unittest.main(verbosity=2)
