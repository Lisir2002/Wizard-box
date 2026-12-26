#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""image_slice / video_frames / job 宿主桥 v1 链路自测（Python3 标准库 unittest）。

全部本地 fake bridge TCP 服务 + 临时运行时文件，不依赖 Kotlin、真实网络或真实宿主。

覆盖：
- 三个工具成功返回：请求 v/id/token/method/params 正确，workspace_id/task_id 默认值与透传，
  id/action 会 trim，整数参数与 region 对象原样透传；
- isError / artifact / media / visionRefused 透传到最终信封；两个 media 元素各带约 6MB
  base64，验证 64MB 响应上限能读完整并原样输出；
- 宿主 ok=false：信封 isError=true、output 带中文说明与 code/message、artifact 为空、media=[]、
  visionRefused=false、退出码 0；
- 运行时文件缺失/坏 JSON/缺字段/非 tcp/非回环 host、连接拒绝、读超时、坏 JSON 响应、
  错误 v/id、缺 result/output、服务提前断开：均输出合法 JSON 信封 isError=true 且中文错误；
- image_slice / video_frames 缺/空 id 不发桥请求，直接返回原 Kotlin 文案；
- job 缺/空 action 不发桥请求；action trim+小写；offset 缺省不传（宿主侧 -1）与显式值透传；
- tool.json 字段/schema/审批对象/readOnly/stateChange/timeoutSec 断言；
- 无跨包 import、仅标准库、无 __pycache__；
- wmb-tool run 端到端：成功退出 0；宿主 isError=true 或 ok=false 时退出 1，但 stdout 仍是
  完整合法信封。

运行：
  python3 -B scripts/tests/test_container_media_job_bridge.py
"""

import ast
import base64
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest

sys.dont_write_bytecode = True

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
PY = sys.executable

IMAGE_PKG = "image_slice"
VIDEO_PKG = "video_frames"
JOB_PKG = "job"

ALL_PACKAGES = (IMAGE_PKG, VIDEO_PKG, JOB_PKG)

MISSING_ID_MESSAGE = {
    IMAGE_PKG: (
        "image_slice 需要提供附件编号，参数名必须是 id"
        "（不是 attachment_id 等其他名称）；可先用 attachment_list 查看附件编号。"
    ),
    VIDEO_PKG: (
        "video_frames 需要提供附件编号，参数名必须是 id"
        "（不是 attachment_id 等其他名称）；可先用 attachment_list 查看附件编号。"
    ),
}

MISSING_ACTION_MESSAGE = (
    "后台任务需要提供 action（start/status/logs/stop/list）。"
)

ERROR_PREFIX = {
    IMAGE_PKG: "图片切片失败：",
    VIDEO_PKG: "视频抽帧失败：",
    JOB_PKG: "后台任务失败：",
}

STDLIB_MODULES = {
    "json", "os", "sys", "socket", "uuid", "re", "time", "threading",
    "hashlib", "math", "io", "subprocess", "ast", "tempfile", "shutil",
    "bridge_client",
}

# 约 6MB 的合法 Base64 占位内容（两个 media 元素合计约 12MB，远低于 64MB 响应上限）。
_BLOCK = base64.b64encode(os.urandom(3072))
BIG_BASE64 = (_BLOCK * (6 * 1024 * 1024 // len(_BLOCK))).decode("ascii")


def make_media(seed):
    return {
        "id": "media-%d" % seed,
        "originalName": "frame-%d.jpg" % seed,
        "mimeType": "image/jpeg",
        "base64": BIG_BASE64,
        "kind": "IMAGE",
        "width": 1024,
        "height": 768,
        "tier": "SLICE",
        "mapping": {
            "sourceWidth": 2048,
            "sourceHeight": 1536,
            "sourceX": 0,
            "sourceY": seed * 10,
            "sourceRegionWidth": 1024,
            "sourceRegionHeight": 768,
            "scale": 2.0,
            "partial": False,
        },
        "sourceAttachmentId": "a1",
        "sliceIndex": seed,
        "totalBlocks": 3,
        "planTag": "block",
        "frameIndex": seed,
        "totalFrames": 9,
        "videoTimestampMs": seed * 1000,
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


def success_result(output="结果", is_error=False, artifact="", media=None,
                   vision_refused=False):
    return {
        "v": 1,
        "id": "ignored",
        "ok": True,
        "result": {
            "output": output,
            "isError": is_error,
            "artifact": artifact,
            "media": list(media) if media else [],
            "visionRefused": vision_refused,
        },
    }


def host_error_result(code="E_UPSTREAM", message="宿主侧失败"):
    return {
        "v": 1,
        "id": "ignored",
        "ok": False,
        "error": {"code": code, "message": message},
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
        self.tmp = tempfile.mkdtemp(prefix="media-job-bridge-test.")
        self.bridge = FakeBridge(handler=lambda req: success_result())

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _env(self, extra=None):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        return base_env(self.tmp, rt, extra)

    def test_image_slice_default_context_and_id_trim(self):
        env = self._env()
        code, envelope, err = run_main(IMAGE_PKG, {"id": "  img-7  "}, env)
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["ok"])
        self.assertFalse(envelope["isError"])
        self.assertEqual(envelope["output"], "结果")
        self.assertEqual(envelope["artifact"], "")
        self.assertEqual(envelope["media"], [])
        self.assertFalse(envelope["visionRefused"])

        req = self.bridge.latest_request()
        self.assertIsNotNone(req)
        self.assertEqual(req["v"], 1)
        self.assertEqual(req["method"], "image.slice")
        self.assertEqual(req["token"], "test-token")
        self.assertEqual(len(req["id"]), 32)
        self.assertEqual(req["params"]["workspace_id"], "default")
        self.assertEqual(req["params"]["task_id"], "default")
        self.assertEqual(req["params"]["id"], "img-7")
        # 缺省可选参数不透传，由宿主侧应用默认值
        self.assertNotIn("region", req["params"])
        self.assertNotIn("block_height", req["params"])
        self.assertNotIn("overlap", req["params"])
        self.assertNotIn("cursor", req["params"])
        self.assertNotIn("limit", req["params"])

    def test_image_slice_region_and_int_passthrough(self):
        def handler(req):
            return success_result(output="切片完成", artifact="art-slice")

        self.bridge.handler = handler
        env = self._env({"WMB_WORKSPACE_ID": "ws-3", "WMB_TASK_ID": "task-5"})
        args = {
            "id": " img-9 ",
            "region": {"x": 10, "y": 20, "w": 300, "h": 400},
            "block_height": 512,
            "overlap": 64,
            "cursor": 3,
            "limit": 10,
        }
        code, envelope, err = run_main(IMAGE_PKG, args, env)
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["ok"])
        self.assertEqual(envelope["artifact"], "art-slice")

        req = self.bridge.latest_request()
        self.assertEqual(req["method"], "image.slice")
        self.assertEqual(req["params"]["id"], "img-9")
        self.assertEqual(req["params"]["region"], {"x": 10, "y": 20, "w": 300, "h": 400})
        self.assertEqual(req["params"]["block_height"], 512)
        self.assertEqual(req["params"]["overlap"], 64)
        self.assertEqual(req["params"]["cursor"], 3)
        self.assertEqual(req["params"]["limit"], 10)
        self.assertEqual(req["params"]["workspace_id"], "ws-3")
        self.assertEqual(req["params"]["task_id"], "task-5")

    def test_video_frames_default_context_and_id_trim(self):
        env = self._env()
        code, envelope, err = run_main(VIDEO_PKG, {"id": "  vid-2  "}, env)
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["ok"])

        req = self.bridge.latest_request()
        self.assertEqual(req["method"], "video.frames")
        self.assertEqual(req["params"]["workspace_id"], "default")
        self.assertEqual(req["params"]["task_id"], "default")
        self.assertEqual(req["params"]["id"], "vid-2")
        for key in ("interval_seconds", "start_seconds", "end_seconds", "cursor", "limit"):
            self.assertNotIn(key, req["params"])

    def test_video_frames_int_passthrough(self):
        env = self._env({"WMB_TASK_ID": "task-9"})
        args = {
            "id": "vid-4",
            "interval_seconds": 15,
            "start_seconds": 30,
            "end_seconds": 120,
            "cursor": 2,
            "limit": 8,
        }
        code, envelope, err = run_main(VIDEO_PKG, args, env)
        self.assertEqual(code, 0, err)
        req = self.bridge.latest_request()
        self.assertEqual(req["method"], "video.frames")
        self.assertEqual(req["params"]["id"], "vid-4")
        self.assertEqual(req["params"]["interval_seconds"], 15)
        self.assertEqual(req["params"]["start_seconds"], 30)
        self.assertEqual(req["params"]["end_seconds"], 120)
        self.assertEqual(req["params"]["cursor"], 2)
        self.assertEqual(req["params"]["limit"], 8)
        self.assertEqual(req["params"]["task_id"], "task-9")

    def test_job_action_lowercase_and_passthrough(self):
        env = self._env()
        args = {
            "action": " START ",
            "command": "echo hello",
            "id": "  job-1  ",
            "offset": 42,
            "lines": 50,
        }
        code, envelope, err = run_main(JOB_PKG, args, env)
        self.assertEqual(code, 0, err)
        self.assertTrue(envelope["ok"])

        req = self.bridge.latest_request()
        self.assertEqual(req["method"], "job.run")
        self.assertEqual(req["params"]["action"], "start")
        self.assertEqual(req["params"]["command"], "echo hello")
        self.assertEqual(req["params"]["id"], "job-1")
        self.assertEqual(req["params"]["offset"], 42)
        self.assertEqual(req["params"]["lines"], 50)

    def test_job_offset_absent_and_null_omitted(self):
        env = self._env()
        code, _, err = run_main(JOB_PKG, {"action": "logs", "id": "job-1"}, env)
        self.assertEqual(code, 0, err)
        req = self.bridge.latest_request()
        self.assertNotIn("offset", req["params"])
        self.assertNotIn("lines", req["params"])

        code, _, err = run_main(JOB_PKG, {"action": "logs", "id": "job-1", "offset": None}, env)
        self.assertEqual(code, 0, err)
        req = self.bridge.latest_request()
        self.assertNotIn("offset", req["params"])

    def test_job_default_strings(self):
        env = self._env()
        code, _, err = run_main(JOB_PKG, {"action": "list"}, env)
        self.assertEqual(code, 0, err)
        req = self.bridge.latest_request()
        self.assertEqual(req["params"]["action"], "list")
        self.assertEqual(req["params"]["command"], "")
        self.assertEqual(req["params"]["id"], "")


class MediaPassthroughTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="media-job-bridge-media.")
        self.media = [make_media(1), make_media(2)]

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _env(self, bridge):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, bridge.port)
        return base_env(self.tmp, rt)

    def _run_passthrough(self, pkg, args, is_error, vision_refused):
        bridge = FakeBridge(handler=lambda req: success_result(
            output="带媒体结果", is_error=is_error, artifact="art-media",
            media=self.media, vision_refused=vision_refused))
        try:
            env = self._env(bridge)
            code, envelope, err = run_main(pkg, args, env)
            self.assertEqual(code, 0, err)
            return envelope, bridge
        finally:
            bridge.stop()

    def test_image_slice_media_and_vision_refused_passthrough(self):
        envelope, _ = self._run_passthrough(
            IMAGE_PKG, {"id": "img-3"}, is_error=True, vision_refused=True)
        self.assertTrue(envelope["isError"])
        self.assertEqual(envelope["artifact"], "art-media")
        self.assertTrue(envelope["visionRefused"])
        self.assertEqual(len(envelope["media"]), 2)
        for index, item in enumerate(envelope["media"]):
            self.assertIsInstance(item, dict)
            self.assertEqual(item["id"], "media-%d" % (index + 1))
            self.assertEqual(item["base64"], BIG_BASE64)
            self.assertEqual(len(item["base64"]), len(BIG_BASE64))
            self.assertEqual(item["width"], 1024)
            self.assertEqual(item["videoTimestampMs"], (index + 1) * 1000)

    def test_video_frames_media_passthrough(self):
        envelope, _ = self._run_passthrough(
            VIDEO_PKG, {"id": "vid-5"}, is_error=False, vision_refused=False)
        self.assertFalse(envelope["isError"])
        self.assertEqual(envelope["artifact"], "art-media")
        self.assertFalse(envelope["visionRefused"])
        self.assertEqual(len(envelope["media"]), 2)
        for index, item in enumerate(envelope["media"]):
            self.assertEqual(item["base64"], BIG_BASE64)

    def test_job_media_passthrough(self):
        envelope, _ = self._run_passthrough(
            JOB_PKG, {"action": "status", "id": "job-2"},
            is_error=False, vision_refused=False)
        self.assertFalse(envelope["isError"])
        self.assertEqual(envelope["artifact"], "art-media")
        self.assertEqual(len(envelope["media"]), 2)
        for item in envelope["media"]:
            self.assertEqual(item["base64"], BIG_BASE64)


class BridgeHostErrorTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="media-job-bridge-host.")
        self.bridge = FakeBridge(handler=lambda req: host_error_result())

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _env(self):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        return base_env(self.tmp, rt)

    def test_host_error_envelope(self):
        cases = {
            IMAGE_PKG: {"id": "img-1"},
            VIDEO_PKG: {"id": "vid-1"},
            JOB_PKG: {"action": "list"},
        }
        for pkg, args in cases.items():
            env = self._env()
            code, envelope, err = run_main(pkg, args, env)
            self.assertEqual(code, 0, err)
            self.assertFalse(envelope["ok"])
            self.assertTrue(envelope["isError"])
            self.assertEqual(envelope["artifact"], "")
            self.assertEqual(envelope["media"], [])
            self.assertFalse(envelope["visionRefused"])
            self.assertIn(ERROR_PREFIX[pkg], envelope["output"])
            self.assertIn("宿主桥调用失败", envelope["output"])
            self.assertIn("E_UPSTREAM", envelope["output"])
            self.assertIn("宿主侧失败", envelope["output"])


class BridgeRuntimeFailureTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="media-job-bridge-runtime.")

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

    def _all_pkg_args(self):
        return {
            IMAGE_PKG: {"id": "img-1"},
            VIDEO_PKG: {"id": "vid-1"},
            JOB_PKG: {"action": "list"},
        }

    def test_missing_runtime_file(self):
        for pkg, args in self._all_pkg_args().items():
            rt = os.path.join(self.tmp, "nope", "host-bridge.json")
            env = base_env(self.tmp, rt)
            code, envelope, err = run_main(pkg, args, env)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥尚未就绪")

    def test_runtime_bad_json(self):
        def builder(rt):
            with open(rt, "wb") as f:
                f.write(b"{not json")
        for pkg, args in self._all_pkg_args().items():
            code, envelope, err = self._run(pkg, args, runtime_builder=builder)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_missing_field(self):
        def builder(rt):
            with open(rt, "w", encoding="utf-8") as f:
                json.dump({"schema": 1, "transport": "tcp", "host": "127.0.0.1"}, f)
        for pkg, args in self._all_pkg_args().items():
            code, envelope, err = self._run(pkg, args, runtime_builder=builder)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_non_tcp(self):
        def builder(rt):
            write_runtime(rt, 1, transport="unix")
        for pkg, args in self._all_pkg_args().items():
            code, envelope, err = self._run(pkg, args, runtime_builder=builder)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_runtime_non_loopback_host(self):
        def builder(rt):
            write_runtime(rt, 1, host="10.0.0.5")
        for pkg, args in self._all_pkg_args().items():
            code, envelope, err = self._run(pkg, args, runtime_builder=builder)
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "宿主桥运行时文件无效")

    def test_connection_refused(self):
        for pkg, args in self._all_pkg_args().items():
            code, envelope, err = self._run(
                pkg, args, runtime_builder=lambda rt: write_runtime(rt, 1))
            self.assertEqual(code, 0, err)
            self._assert_local_error(envelope, "连接宿主桥失败")

    def test_read_timeout(self):
        bridge = FakeBridge(mode="hang")
        try:
            for pkg, args in self._all_pkg_args().items():
                rt = os.path.join(self.tmp, "host-bridge.json")
                write_runtime(rt, bridge.port)
                env = base_env(self.tmp, rt, {"WMB_HOST_BRIDGE_TIMEOUT_MS": "300"})
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥请求超时")
        finally:
            bridge.stop()

    def test_bad_json_response(self):
        bridge = FakeBridge(mode="raw", raw="not-json\n")
        try:
            for pkg, args in self._all_pkg_args().items():
                rt = os.path.join(self.tmp, "host-bridge.json")
                write_runtime(rt, bridge.port)
                env = base_env(self.tmp, rt)
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥响应格式错误")
        finally:
            bridge.stop()

    def test_wrong_version(self):
        bridge = FakeBridge(response={"v": 2, "id": "x", "ok": True,
                                     "result": {"output": "x", "isError": False,
                                                "artifact": "", "media": [],
                                                "visionRefused": False}})
        try:
            for pkg, args in self._all_pkg_args().items():
                rt = os.path.join(self.tmp, "host-bridge.json")
                write_runtime(rt, bridge.port)
                env = base_env(self.tmp, rt)
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_wrong_response_id(self):
        bridge = FakeBridge(response={"v": 1, "id": "other", "ok": True,
                                     "result": {"output": "x", "isError": False,
                                                "artifact": "", "media": [],
                                                "visionRefused": False}})
        bridge.echo_id = False
        try:
            for pkg, args in self._all_pkg_args().items():
                rt = os.path.join(self.tmp, "host-bridge.json")
                write_runtime(rt, bridge.port)
                env = base_env(self.tmp, rt)
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_missing_result_object(self):
        bridge = FakeBridge(response={"v": 1, "id": "ignored", "ok": True})
        try:
            for pkg, args in self._all_pkg_args().items():
                rt = os.path.join(self.tmp, "host-bridge.json")
                write_runtime(rt, bridge.port)
                env = base_env(self.tmp, rt)
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_missing_output_field(self):
        bridge = FakeBridge(response={"v": 1, "id": "ignored", "ok": True,
                                     "result": {"isError": False, "artifact": ""}})
        try:
            for pkg, args in self._all_pkg_args().items():
                rt = os.path.join(self.tmp, "host-bridge.json")
                write_runtime(rt, bridge.port)
                env = base_env(self.tmp, rt)
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥协议错误")
        finally:
            bridge.stop()

    def test_server_disconnect_after_connect(self):
        bridge = FakeBridge(mode="close_after_connect")
        try:
            for pkg, args in self._all_pkg_args().items():
                rt = os.path.join(self.tmp, "host-bridge.json")
                write_runtime(rt, bridge.port)
                env = base_env(self.tmp, rt)
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥响应格式错误")
        finally:
            bridge.stop()

    def test_server_disconnect_after_read(self):
        bridge = FakeBridge(mode="close_after_read")
        try:
            for pkg, args in self._all_pkg_args().items():
                before = len(bridge.requests)
                rt = os.path.join(self.tmp, "host-bridge.json")
                write_runtime(rt, bridge.port)
                env = base_env(self.tmp, rt)
                code, envelope, err = run_main(pkg, args, env)
                self.assertEqual(code, 0, err)
                self._assert_local_error(envelope, "宿主桥响应格式错误")
                self.assertEqual(len(bridge.requests), before + 1)
        finally:
            bridge.stop()


class MissingIdActionTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="media-job-bridge-missing.")
        self.bridge = FakeBridge(handler=lambda req: success_result())

    def tearDown(self):
        self.bridge.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _env(self):
        rt = os.path.join(self.tmp, "host-bridge.json")
        write_runtime(rt, self.bridge.port)
        return base_env(self.tmp, rt)

    def test_image_slice_missing_id_variants(self):
        for stdin_obj in ({}, {"id": 123}, {"id": ""}, {"id": "   "}, {"id": "\t"}):
            code, envelope, err = run_main(IMAGE_PKG, stdin_obj, self._env())
            self.assertEqual(code, 0, err)
            self.assertTrue(envelope["isError"])
            self.assertEqual(envelope["output"], MISSING_ID_MESSAGE[IMAGE_PKG])
        self.assertIsNone(self.bridge.latest_request())

    def test_video_frames_missing_id_variants(self):
        for stdin_obj in ({}, {"id": 123}, {"id": ""}, {"id": "   "}, {"id": "\t"}):
            code, envelope, err = run_main(VIDEO_PKG, stdin_obj, self._env())
            self.assertEqual(code, 0, err)
            self.assertTrue(envelope["isError"])
            self.assertEqual(envelope["output"], MISSING_ID_MESSAGE[VIDEO_PKG])
        self.assertIsNone(self.bridge.latest_request())

    def test_job_missing_action_variants(self):
        for stdin_obj in ({}, {"action": 123}, {"action": ""}, {"action": "   "},
                          {"action": "\t"}):
            code, envelope, err = run_main(JOB_PKG, stdin_obj, self._env())
            self.assertEqual(code, 0, err)
            self.assertTrue(envelope["isError"])
            self.assertEqual(envelope["output"], MISSING_ACTION_MESSAGE)
        self.assertIsNone(self.bridge.latest_request())


class WmbToolEndToEndTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="media-job-bridge-e2e.")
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
        for name in ALL_PACKAGES:
            pkg = os.path.join(PRELOAD, name)
            proc = subprocess.run(
                [PY, TOOL, "install", pkg, "--scope", "global"],
                capture_output=True, text=True, env=env, cwd=self.cwd,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_run_success_exit_zero(self):
        self._install(self._env())
        cases = {
            IMAGE_PKG: {"id": "img-e2e"},
            VIDEO_PKG: {"id": "vid-e2e"},
            JOB_PKG: {"action": "list"},
        }
        for name, args in cases.items():
            proc = subprocess.run(
                [PY, TOOL, "run", name], input=json.dumps(args),
                capture_output=True, text=True, env=self._env(), cwd=self.cwd,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            envelope = json.loads(proc.stdout)
            self.assertTrue(envelope["ok"])
            self.assertFalse(envelope["isError"])
            req = self.bridge.latest_request()
            self.assertIn(req["method"], ("image.slice", "video.frames", "job.run"))

    def test_run_host_is_error_exit1_valid_envelope(self):
        self.bridge.handler = lambda req: success_result(
            output="部分失败", is_error=True, artifact="art-err",
            media=[make_media(1)], vision_refused=False)
        self._install(self._env())
        proc = subprocess.run(
            [PY, TOOL, "run", JOB_PKG], input=json.dumps({"action": "status", "id": "job-9"}),
            capture_output=True, text=True, env=self._env(), cwd=self.cwd,
        )
        self.assertEqual(proc.returncode, 1)
        envelope = json.loads(proc.stdout)
        self.assertTrue(envelope["isError"])
        self.assertEqual(envelope["output"], "部分失败")
        self.assertEqual(envelope["artifact"], "art-err")
        self.assertEqual(len(envelope["media"]), 1)

    def test_run_host_error_exit1_valid_envelope(self):
        self.bridge.handler = lambda req: host_error_result("E_JOB", "任务不存在")
        self._install(self._env())
        proc = subprocess.run(
            [PY, TOOL, "run", IMAGE_PKG], input=json.dumps({"id": "img-x"}),
            capture_output=True, text=True, env=self._env(), cwd=self.cwd,
        )
        self.assertEqual(proc.returncode, 1)
        envelope = json.loads(proc.stdout)
        self.assertTrue(envelope["isError"])
        self.assertIn("宿主桥调用失败", envelope["output"])
        self.assertIn("E_JOB", envelope["output"])
        self.assertEqual(envelope["artifact"], "")
        self.assertEqual(envelope["media"], [])


class PackageIntegrityTests(unittest.TestCase):
    def test_validate_all_packages(self):
        for name in ALL_PACKAGES:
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
        expectations = {
            IMAGE_PKG: {"group": "附件与文件", "readOnly": True, "stateChange": False,
                        "approval": "never", "timeoutSec": 120,
                        "keywords": ["切片", "裁剪", "长图", "截图", "局部", "ROI",
                                     "image", "slice", "crop", "tile", "读图", "多模态"]},
            VIDEO_PKG: {"group": "附件与文件", "readOnly": True, "stateChange": False,
                        "approval": "never", "timeoutSec": 180,
                        "keywords": ["视频", "抽帧", "帧", "画面", "时间戳", "视频帧",
                                     "video", "frame", "frames", "thumbnail", "多模态"]},
            JOB_PKG: {"group": "环境与命令", "readOnly": False, "stateChange": True,
                      "approval": {"mode": "action", "param": "action",
                                    "values": ["start"]},
                      "timeoutSec": 60,
                      "keywords": ["后台任务", "后台", "任务", "服务", "日志", "常驻",
                                   "job", "background", "server"]},
        }
        for name in ALL_PACKAGES:
            with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as f:
                manifest = json.load(f)
            self.assertEqual(expected_keys, set(manifest.keys()), name)
            self.assertEqual(manifest["schema"], 1)
            self.assertEqual(manifest["version"], "1.0.0")
            self.assertEqual(manifest["runtime"], "python3")
            self.assertEqual(manifest["entry"], "main.py")
            self.assertEqual(manifest["output"], "json")
            self.assertEqual(manifest["examples"], [])
            self.assertEqual(manifest["aliases"], [])
            self.assertEqual(manifest["notFor"], [])

            exp = expectations[name]
            self.assertEqual(manifest["group"], exp["group"])
            self.assertEqual(manifest["readOnly"], exp["readOnly"])
            self.assertEqual(manifest["stateChange"], exp["stateChange"])
            self.assertEqual(manifest["approval"], exp["approval"])
            self.assertEqual(manifest["timeoutSec"], exp["timeoutSec"])
            self.assertEqual(manifest["keywords"], exp["keywords"])

    def test_image_slice_parameters(self):
        with open(os.path.join(PRELOAD, IMAGE_PKG, "tool.json"), encoding="utf-8") as f:
            manifest = json.load(f)
        props = manifest["parameters"]["properties"]
        self.assertEqual(manifest["parameters"]["required"], ["id"])
        self.assertEqual(set(props.keys()),
                         {"id", "region", "block_height", "overlap", "cursor", "limit"})
        self.assertEqual(props["id"]["type"], "string")
        self.assertEqual(props["region"]["type"], "object")
        self.assertEqual(set(props["region"]["properties"].keys()),
                         {"x", "y", "w", "h"})
        for key in ("block_height", "overlap", "cursor", "limit"):
            self.assertEqual(props[key]["type"], "integer")

    def test_video_frames_parameters(self):
        with open(os.path.join(PRELOAD, VIDEO_PKG, "tool.json"), encoding="utf-8") as f:
            manifest = json.load(f)
        props = manifest["parameters"]["properties"]
        self.assertEqual(manifest["parameters"]["required"], ["id"])
        self.assertEqual(set(props.keys()),
                         {"id", "interval_seconds", "start_seconds", "end_seconds",
                          "cursor", "limit"})
        for key in props:
            self.assertEqual(props[key]["type"], "string" if key == "id" else "integer")

    def test_job_parameters(self):
        with open(os.path.join(PRELOAD, JOB_PKG, "tool.json"), encoding="utf-8") as f:
            manifest = json.load(f)
        props = manifest["parameters"]["properties"]
        self.assertEqual(manifest["parameters"]["required"], ["action"])
        self.assertEqual(set(props.keys()),
                         {"action", "command", "id", "offset", "lines"})
        self.assertEqual(props["action"]["enum"],
                         ["start", "status", "logs", "stop", "list"])
        self.assertEqual(props["action"]["type"], "string")
        self.assertEqual(props["command"]["type"], "string")
        self.assertEqual(props["id"]["type"], "string")
        self.assertEqual(props["offset"]["type"], "integer")
        self.assertEqual(props["lines"]["type"], "integer")

    def test_no_cross_package_import(self):
        forbidden = set(ALL_PACKAGES)
        for name in ALL_PACKAGES:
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
        for name in ALL_PACKAGES:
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
        for name in ALL_PACKAGES:
            self.assertFalse(os.path.exists(os.path.join(PRELOAD, name, "__pycache__")),
                             name)


if __name__ == "__main__":
    unittest.main(verbosity=2)
