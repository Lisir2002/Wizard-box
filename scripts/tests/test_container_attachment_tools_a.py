#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""attachment_extract / attachment_read / attachment_import / document_extract 宿主桥 v1 链路自测。

全部本地 fake bridge TCP 服务 + 临时运行时文件，不依赖 Kotlin、真实网络或真实宿主。

覆盖（四个工具包逐一对应）：
- 成功请求：method/params/workspace_id/task_id 正确，workspace/task 缺省为 default，id 与字符串参数 trim；
- isError / artifact / media / visionRefused 原样透传；旧响应缺 media/visionRefused 按 []/false 兼容；
- 宿主 ok=false：信封 isError=true、output 带中文说明与 code/message；
- 运行时文件缺失/坏 JSON/缺字段/非 tcp/非回环 host、连接拒绝、读超时、坏 JSON 响应、错误 v/id、
  缺 result/output、media/visionRefused 类型错误、服务提前断开：均输出合法 JSON 信封 isError=true；
- 缺 id（三个附件工具）与 document_extract path/id 双选校验：不连桥，直接返回原 Kotlin 文案；
- tool.json 关键字段与 schema 校验、validate 通过、无跨包 import、仅标准库、无 __pycache__；
- wmb-tool run 端到端：成功退出 0；宿主 isError/ok=false 退出 1，但 stdout 仍是完整合法信封。

运行：
  python3 -B scripts/tests/test_container_attachment_tools_a.py
"""

import ast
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

TOOLS = [
    "attachment_extract",
    "attachment_read",
    "attachment_import",
    "document_extract",
]

METHODS = {
    "attachment_extract": "attachment.extract",
    "attachment_read": "attachment.read",
    "attachment_import": "attachment.import",
    "document_extract": "document.extract",
}

# 各包 tool.json 声明的静态策略（与 CodeModeRegistry / AgentTool.kt 一致）
MANIFEST_POLICY = {
    "attachment_extract": dict(readOnly=True, stateChange=False, approval="never", timeoutSec=120),
    "attachment_read": dict(readOnly=True, stateChange=False, approval="never", timeoutSec=60),
    "attachment_import": dict(readOnly=False, stateChange=True, approval="always", timeoutSec=60),
    "document_extract": dict(readOnly=True, stateChange=False, approval="never", timeoutSec=120),
}

STDLIB_MODULES = {
    "json", "os", "sys", "socket", "uuid", "ast", "bridge_client",
}


def missing_id_message(tool):
    return (
        "%s 需要提供附件编号，参数名必须是 id"
        "（不是 attachment_id 等其他名称）；可先用 attachment_list 查看附件编号。" % tool
    )


EMPTY_PATH_ID_MESSAGE = (
    "document_extract 需要提供 path 或 id（二选一）；参数名必须是 path 或 id，"
    "不是 attachment_id 或 file_path。"
)
BOTH_PATH_ID_MESSAGE = (
    "document_extract 的 path 与 id 只能二选一：path 用于工作区文件，id 用于收件箱附件。"
)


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


def success_result(output="附件内容", is_error=False, artifact="art-1",
                   media=None, vision_refused=False):
    return {
        "v": 1,
        "id": "ignored",
        "ok": True,
        "result": {
            "output": output,
            "isError": is_error,
            "artifact": artifact,
            "media": media if media is not None else [],
            "visionRefused": vision_refused,
        },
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


# 每个工具包成功时的入参与预期 params（除 workspace_id/task_id 外）
SUCCESS_CASES = {
    "attachment_extract": ({"id": "  a12  "}, {"id": "a12"}),
    "attachment_read": ({"id": "  a12  ", "start_line": 3, "end_line": 40},
                        {"id": "a12", "start_line": 3, "end_line": 40}),
    "attachment_import": ({"id": "  a12  ", "target": "  out/x.txt  "},
                          {"id": "a12", "target": "out/x.txt"}),
    "document_extract": ({"path": "  doc.pdf ", "file": "", "format": "",
                           "offset": 2, "limit": 50},
                          {"path": "doc.pdf", "id": "", "file": "", "format": "auto",
                           "offset": 2, "limit": 50}),
}


class BridgeSuccessTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attach-tools-a.")
        self.bridge = FakeBridge(handler=lambda req: success_result())

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _env(self, extra=None):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        return base_env(self.tmp, rt, extra)

    def test_success_request_fields_and_default_ids(self):
        env = self._env()
        for pkg, (args, expect_params) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                self.bridge.requests.clear()
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self.assertTrue(envelope["ok"])
                self.assertFalse(envelope["isError"])
                self.assertEqual(envelope["output"], "附件内容")
                self.assertEqual(envelope["artifact"], "art-1")
                self.assertEqual(envelope["media"], [])
                self.assertFalse(envelope["visionRefused"])

                req = self.bridge.latest_request()
                self.assertIsNotNone(req)
                self.assertEqual(req["v"], 1)
                self.assertEqual(req["method"], METHODS[pkg])
                self.assertEqual(req["token"], "test-token")
                self.assertEqual(len(req["id"]), 32)
                self.assertEqual(req["params"]["workspace_id"], "default")
                self.assertEqual(req["params"]["task_id"], "default")
                for key, value in expect_params.items():
                    self.assertEqual(req["params"][key], value, (pkg, key, req["params"]))

    def test_env_workspace_task_ids_passed(self):
        env = self._env({"WMB_WORKSPACE_ID": "ws-9", "WMB_TASK_ID": "task-7"})
        for pkg, (args, _) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                self.bridge.requests.clear()
                code, _, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                req = self.bridge.latest_request()
                self.assertEqual(req["params"]["workspace_id"], "ws-9")
                self.assertEqual(req["params"]["task_id"], "task-7")

    def test_read_defaults_omitted(self):
        env = self._env()
        code, _, err = run_main("attachment_read", {"id": "a12"}, env)
        self.assertEqual(code, 0, err)
        req = self.bridge.latest_request()
        self.assertEqual(req["params"], {"workspace_id": "default", "task_id": "default",
                                         "id": "a12"})

    def test_document_extract_defaults(self):
        env = self._env()
        code, _, err = run_main("document_extract", {"id": "a7"}, env)
        self.assertEqual(code, 0, err)
        req = self.bridge.latest_request()
        self.assertEqual(req["params"], {
            "workspace_id": "default", "task_id": "default",
            "path": "", "id": "a7", "file": "", "format": "auto",
            "offset": 1, "limit": 200,
        })

    def test_is_error_and_artifact_passthrough(self):
        def handler(req):
            return success_result(output="部分附件处理失败", is_error=True, artifact="art-xyz")

        self.bridge.handler = handler
        env = self._env()
        for pkg, (args, _) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self.assertFalse(envelope["ok"])
                self.assertTrue(envelope["isError"])
                self.assertEqual(envelope["output"], "部分附件处理失败")
                self.assertEqual(envelope["artifact"], "art-xyz")

    def test_media_and_vision_refused_passthrough(self):
        media = [{
            "id": "m1", "originalName": "a.png", "mimeType": "image/png",
            "base64": "AA==", "kind": "image", "width": 10, "height": 10,
            "tier": 0, "mapping": None, "sourceAttachmentId": "a12",
            "sliceIndex": 0, "totalBlocks": 1, "planTag": None,
            "frameIndex": 0, "totalFrames": 1, "videoTimestampMs": 0,
        }]

        def handler(req):
            return success_result(output="带媒体结果", media=media, vision_refused=True)

        self.bridge.handler = handler
        env = self._env()
        for pkg, (args, _) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self.assertEqual(envelope["media"], media)
                self.assertTrue(envelope["visionRefused"])

    def test_legacy_response_omits_media_and_vision_refused(self):
        # 旧响应缺 media / visionRefused：客户端按 []/false 兼容，不报错
        def handler(req):
            return {"v": 1, "id": "ignored", "ok": True,
                    "result": {"output": "旧版响应", "isError": False, "artifact": ""}}

        self.bridge.handler = handler
        env = self._env()
        for pkg, (args, _) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self.assertEqual(envelope["media"], [])
                self.assertFalse(envelope["visionRefused"])


class BridgeHostErrorTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attach-tools-a.")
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
        for pkg, (args, _) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self.assertFalse(envelope["ok"])
                self.assertTrue(envelope["isError"])
                self.assertEqual(envelope["artifact"], "")
                self.assertEqual(envelope["media"], [])
                self.assertFalse(envelope["visionRefused"])
                self.assertIn("宿主桥调用失败", envelope["output"])
                self.assertIn("ATTACHMENT_NOT_FOUND", envelope["output"])
                self.assertIn("编号不存在", envelope["output"])


class BridgeRuntimeFailureTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attach-tools-a.")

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
        self.assertEqual(envelope["media"], [])
        self.assertFalse(envelope["visionRefused"])
        self.assertIn(needle, envelope["output"])

    def _cases(self):
        return [(pkg, args) for pkg, (args, _) in SUCCESS_CASES.items()]

    def test_missing_runtime_file(self):
        rt = os.path.join(self.tmp, "nope", "host-bridge.json")
        env = base_env(self.tmp, rt)
        for pkg, args in self._cases():
            with self.subTest(pkg=pkg):
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥尚未就绪")

    def test_runtime_bad_json(self):
        def builder(rt):
            with open(rt, "wb") as f:
                f.write(b"{not json")
        for pkg, args in self._cases():
            with self.subTest(pkg=pkg):
                code, envelope, err = self._run(pkg, args, runtime_builder=builder)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_missing_field(self):
        def builder(rt):
            with open(rt, "w", encoding="utf-8") as f:
                json.dump({"schema": 1, "transport": "tcp", "host": "127.0.0.1"}, f)
        for pkg, args in self._cases():
            with self.subTest(pkg=pkg):
                code, envelope, err = self._run(pkg, args, runtime_builder=builder)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_non_tcp(self):
        for pkg, args in self._cases():
            with self.subTest(pkg=pkg):
                code, envelope, err = self._run(
                    pkg, args, runtime_builder=lambda rt: write_runtime(rt, 1, transport="unix"))
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_non_loopback_host(self):
        for pkg, args in self._cases():
            with self.subTest(pkg=pkg):
                code, envelope, err = self._run(
                    pkg, args, runtime_builder=lambda rt: write_runtime(rt, 1, host="10.0.0.5"))
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_connection_refused(self):
        for pkg, args in self._cases():
            with self.subTest(pkg=pkg):
                code, envelope, err = self._run(
                    pkg, args, runtime_builder=lambda rt: write_runtime(rt, 1))
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "连接宿主桥失败")

    def test_read_timeout(self):
        bridge = FakeBridge(mode="hang")
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt, {"WMB_HOST_BRIDGE_TIMEOUT_MS": "300"})
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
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
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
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
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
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
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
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
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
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
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
                    self.assertEqual(code, 0, err)
                    self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_media_wrong_type(self):
        bridge = FakeBridge(response={"v": 1, "id": "ignored", "ok": True,
                                     "result": {"output": "x", "isError": False, "artifact": "",
                                                "media": "not-a-list"}})
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
                    self.assertEqual(code, 0, err)
                    self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_media_element_non_object(self):
        bridge = FakeBridge(response={"v": 1, "id": "ignored", "ok": True,
                                     "result": {"output": "x", "isError": False, "artifact": "",
                                                "media": ["not-an-object"]}})
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
                    self.assertEqual(code, 0, err)
                    self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_vision_refused_wrong_type(self):
        bridge = FakeBridge(response={"v": 1, "id": "ignored", "ok": True,
                                     "result": {"output": "x", "isError": False, "artifact": "",
                                                "visionRefused": "yes"}})
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
                    self.assertEqual(code, 0, err)
                    self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_server_disconnect_after_connect(self):
        bridge = FakeBridge(mode="close_after_connect")
        try:
            rt = os.path.join(self.tmp, "host-bridge.json")
            write_runtime(rt, bridge.port)
            env = base_env(self.tmp, rt)
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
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
            for pkg, args in self._cases():
                with self.subTest(pkg=pkg):
                    code, envelope, err = run_main(pkg, args, env)
                    self.assertEqual(code, 0, err)
                    self._assert_local_error(envelope, "宿主桥响应格式错误")
        finally:
            bridge.stop()


class MissingArgValidationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attach-tools-a.")
        self.bridge = FakeBridge(handler=lambda req: success_result())

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _run(self, pkg, stdin_obj):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        env = base_env(self.tmp, rt)
        return run_main(pkg, stdin_obj, env)

    def test_id_tools_missing_id(self):
        id_tools = ["attachment_extract", "attachment_read", "attachment_import"]
        for pkg in id_tools:
            with self.subTest(pkg=pkg):
                for stdin_obj in ({}, {"id": 123}, {"id": ""}, {"id": "   "}, {"id": "\t"}):
                    self.bridge.requests.clear()
                    code, envelope, err = self._run(pkg, stdin_obj)
                    self.assertEqual(code, 0, err)
                    self.assertTrue(envelope["isError"])
                    self.assertEqual(envelope["output"], missing_id_message(pkg))
                    self.assertIsNone(self.bridge.latest_request())

    def test_document_extract_path_id_validation(self):
        # 都空 / 都 trim 后为空 → 文案 A，不连桥
        for stdin_obj in ({}, {"path": "  ", "id": "  "},
                          {"path": "", "id": ""}, {"path": None, "id": None}):
            self.bridge.requests.clear()
            code, envelope, err = self._run("document_extract", stdin_obj)
            self.assertEqual(code, 0, err)
            self.assertTrue(envelope["isError"])
            self.assertEqual(envelope["output"], EMPTY_PATH_ID_MESSAGE)
            self.assertIsNone(self.bridge.latest_request())

        # 都非空 → 文案 B，不连桥
        self.bridge.requests.clear()
        code, envelope, err = self._run("document_extract", {"path": "a.txt", "id": "b7"})
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["isError"])
        self.assertEqual(envelope["output"], BOTH_PATH_ID_MESSAGE)
        self.assertIsNone(self.bridge.latest_request())

    def test_document_extract_valid_single_selection_reaches_bridge(self):
        for stdin_obj in ({"id": "a7"}, {"path": "doc.pdf"}):
            self.bridge.requests.clear()
            code, envelope, err = self._run("document_extract", stdin_obj)
            self.assertEqual(code, 0, err)
            self.assertFalse(envelope["isError"])
            self.assertIsNotNone(self.bridge.latest_request())


class WmbToolEndToEndTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="attach-tools-a-e2e.")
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
        for name in TOOLS:
            proc = subprocess.run(
                [PY, TOOL, "install", os.path.join(PRELOAD, name), "--scope", "global"],
                capture_output=True, text=True, env=env, cwd=self.cwd,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_run_success_envelope(self):
        env = self._env()
        self._install(env)
        for pkg, (args, expect_params) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                self.bridge.requests.clear()
                proc = subprocess.run(
                    [PY, TOOL, "run", pkg], input=json.dumps(args),
                    capture_output=True, text=True, env=env, cwd=self.cwd,
                )
                self.assertEqual(proc.returncode, 0, proc.stderr)
                envelope = json.loads(proc.stdout)
                self.assertTrue(envelope["ok"])
                self.assertFalse(envelope["isError"])
                self.assertEqual(envelope["artifact"], "art-1")
                req = self.bridge.latest_request()
                self.assertEqual(req["method"], METHODS[pkg])
                for key, value in expect_params.items():
                    self.assertEqual(req["params"][key], value)

    def test_run_host_is_error_exit1_valid_envelope(self):
        self.bridge.handler = lambda req: success_result(
            output="部分失败", is_error=True, artifact="art-err")
        env = self._env()
        self._install(env)
        for pkg, (args, _) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                proc = subprocess.run(
                    [PY, TOOL, "run", pkg], input=json.dumps(args),
                    capture_output=True, text=True, env=env, cwd=self.cwd,
                )
                self.assertEqual(proc.returncode, 1)
                envelope = json.loads(proc.stdout)
                self.assertTrue(envelope["isError"])
                self.assertEqual(envelope["output"], "部分失败")
                self.assertEqual(envelope["artifact"], "art-err")

    def test_run_host_error_exit1_valid_envelope(self):
        self.bridge.handler = lambda req: {
            "v": 1, "id": "x", "ok": False,
            "error": {"code": "E_UPSTREAM", "message": "上游不可用"},
        }
        env = self._env()
        self._install(env)
        for pkg, (args, _) in SUCCESS_CASES.items():
            with self.subTest(pkg=pkg):
                proc = subprocess.run(
                    [PY, TOOL, "run", pkg], input=json.dumps(args),
                    capture_output=True, text=True, env=env, cwd=self.cwd,
                )
                self.assertEqual(proc.returncode, 1)
                envelope = json.loads(proc.stdout)
                self.assertTrue(envelope["isError"])
                self.assertIn("宿主桥调用失败", envelope["output"])
                self.assertIn("E_UPSTREAM", envelope["output"])
                self.assertEqual(envelope["artifact"], "")


class PackageIntegrityTests(unittest.TestCase):
    def test_validate_all_packages(self):
        for name in TOOLS:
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
        for name in TOOLS:
            with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as f:
                manifest = json.load(f)
            self.assertEqual(expected_keys, set(manifest.keys()), name)
            self.assertEqual(manifest["schema"], 1)
            self.assertEqual(manifest["version"], "1.0.0")
            self.assertEqual(manifest["runtime"], "python3")
            self.assertEqual(manifest["entry"], "main.py")
            self.assertEqual(manifest["output"], "json")
            self.assertEqual(manifest["aliases"], [])
            self.assertEqual(manifest["notFor"], [])
            self.assertEqual(manifest["examples"], [])
            self.assertEqual(manifest["group"], "附件与文件")

            policy = MANIFEST_POLICY[name]
            self.assertEqual(manifest["readOnly"], policy["readOnly"], name)
            self.assertEqual(manifest["stateChange"], policy["stateChange"], name)
            self.assertEqual(manifest["approval"], policy["approval"], name)
            self.assertEqual(manifest["timeoutSec"], policy["timeoutSec"], name)

    def test_manifest_parameters_match_contract(self):
        with open(os.path.join(PRELOAD, "attachment_extract", "tool.json"), encoding="utf-8") as f:
            m = json.load(f)
        self.assertEqual(m["parameters"]["required"], ["id"])
        self.assertIn("id", m["parameters"]["properties"])

        with open(os.path.join(PRELOAD, "attachment_read", "tool.json"), encoding="utf-8") as f:
            m = json.load(f)
        self.assertEqual(m["parameters"]["required"], ["id"])
        self.assertEqual(set(m["parameters"]["properties"].keys()),
                         {"id", "start_line", "end_line"})
        self.assertEqual(m["parameters"]["properties"]["start_line"]["type"], "integer")
        self.assertEqual(m["parameters"]["properties"]["end_line"]["type"], "integer")

        with open(os.path.join(PRELOAD, "attachment_import", "tool.json"), encoding="utf-8") as f:
            m = json.load(f)
        self.assertEqual(m["parameters"]["required"], ["id"])
        self.assertEqual(set(m["parameters"]["properties"].keys()), {"id", "target"})

        with open(os.path.join(PRELOAD, "document_extract", "tool.json"), encoding="utf-8") as f:
            m = json.load(f)
        self.assertNotIn("required", m["parameters"])
        self.assertEqual(set(m["parameters"]["properties"].keys()),
                         {"path", "id", "file", "format", "offset", "limit"})
        self.assertEqual(m["parameters"]["properties"]["offset"]["type"], "integer")
        self.assertEqual(m["parameters"]["properties"]["limit"]["type"], "integer")

    def test_no_cross_package_import(self):
        forbidden = set(TOOLS)
        for name in TOOLS:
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
        for name in TOOLS:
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
        for name in TOOLS:
            self.assertFalse(os.path.exists(os.path.join(PRELOAD, name, "__pycache__")), name)
            for root, _dirs, files in os.walk(os.path.join(PRELOAD, name)):
                for fname in files:
                    self.assertFalse(fname.endswith(".pyc"), os.path.join(root, fname))


if __name__ == "__main__":
    unittest.main(verbosity=2)
