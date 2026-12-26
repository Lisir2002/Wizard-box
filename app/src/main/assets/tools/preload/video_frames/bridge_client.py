#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""宿主桥 v1 客户端（容器内 -> 宿主）。仅 Python 标准库。

协议：
- 运行时文件：默认 /var/lib/wizard/run/host-bridge.json，
  可用环境变量 WMB_HOST_BRIDGE_FILE 覆盖。
- 仅允许 TCP 回环连接（127.0.0.1 / localhost），单行 UTF-8 JSON 请求/响应。
- 超时默认 8 秒，可用环境变量 WMB_HOST_BRIDGE_TIMEOUT_MS 覆盖（毫秒）。
- 响应单行读取直到换行，上限 64MB（媒体 base64 可能很大）。
- 所有失败均以 BridgeError 抛出，message 为可直接展示的清晰中文说明，
  不包含堆栈信息。
"""

import json
import os
import socket
import uuid

DEFAULT_RUNTIME_FILE = "/var/lib/wizard/run/host-bridge.json"
DEFAULT_TIMEOUT_MS = 8000
MAX_RESPONSE_BYTES = 64 * 1024 * 1024
_LOOPBACK_HOSTS = ("127.0.0.1", "localhost")


class BridgeError(Exception):
    """宿主桥调用失败，message 可直接作为工具输出展示。"""


def _safe_text(exc):
    try:
        text = str(exc)
    except Exception:
        text = ""
    return text or "未知错误"


def _stringify(value):
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    return str(value)


def _timeout_seconds():
    raw = os.environ.get("WMB_HOST_BRIDGE_TIMEOUT_MS")
    try:
        ms = int(raw) if raw else DEFAULT_TIMEOUT_MS
        if ms <= 0:
            ms = DEFAULT_TIMEOUT_MS
        return ms / 1000.0
    except (TypeError, ValueError):
        return DEFAULT_TIMEOUT_MS / 1000.0


def _load_runtime():
    path = os.environ.get("WMB_HOST_BRIDGE_FILE") or DEFAULT_RUNTIME_FILE
    if not os.path.isfile(path):
        raise BridgeError(
            "宿主桥尚未就绪：运行时文件不存在（%s）。请确认宿主桥服务已启动后重试。" % path)
    try:
        with open(path, "rb") as f:
            raw = f.read()
    except OSError as exc:
        raise BridgeError("宿主桥运行时文件无效：无法读取运行时文件（%s）。" % _safe_text(exc))
    try:
        data = json.loads(raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise BridgeError("宿主桥运行时文件无效：运行时文件不是合法 JSON。")
    if not isinstance(data, dict):
        raise BridgeError("宿主桥运行时文件无效：运行时文件必须是 JSON 对象。")
    if data.get("schema") != 1:
        raise BridgeError("宿主桥运行时文件无效：schema 版本不受支持。")
    if data.get("transport") != "tcp":
        raise BridgeError("宿主桥运行时文件无效：transport 仅支持 tcp。")
    host = data.get("host")
    if not isinstance(host, str) or host not in _LOOPBACK_HOSTS:
        raise BridgeError("宿主桥运行时文件无效：host 必须是回环地址（127.0.0.1 或 localhost）。")
    port = data.get("port")
    if isinstance(port, bool) or not isinstance(port, int) or not (1 <= port <= 65535):
        raise BridgeError("宿主桥运行时文件无效：port 必须是 1-65535 整数。")
    token = data.get("token")
    if not isinstance(token, str) or not token:
        raise BridgeError("宿主桥运行时文件无效：token 必须是非空字符串。")
    return {"host": host, "port": port, "token": token}


def _build_params(extra):
    workspace = os.environ.get("WMB_WORKSPACE_ID")
    if not isinstance(workspace, str) or not workspace.strip():
        workspace = "default"
    task = os.environ.get("WMB_TASK_ID")
    if not isinstance(task, str) or not task.strip():
        task = "default"
    params = {"workspace_id": workspace, "task_id": task}
    if extra:
        params.update(extra)
    return params


def _read_response_line(conn):
    chunks = []
    size = 0
    while True:
        chunk = conn.recv(4096)
        if not chunk:
            raise BridgeError("宿主桥响应格式错误：服务端在响应前提前断开连接。")
        chunks.append(chunk)
        size += len(chunk)
        if b"\n" in chunk:
            break
        if size > MAX_RESPONSE_BYTES:
            raise BridgeError("宿主桥响应格式错误：响应超出大小上限（64MB）。")
    raw = b"".join(chunks)
    line = raw.split(b"\n", 1)[0]
    try:
        return line.decode("utf-8")
    except UnicodeDecodeError:
        raise BridgeError("宿主桥响应格式错误：响应不是合法 UTF-8 文本。")


def _parse_response(text, request_id):
    try:
        data = json.loads(text)
    except ValueError:
        raise BridgeError("宿主桥响应格式错误：响应不是合法 JSON。")
    if not isinstance(data, dict):
        raise BridgeError("宿主桥响应格式错误：响应必须是 JSON 对象。")
    if data.get("v") != 1:
        raise BridgeError("宿主桥协议错误：响应 v 字段与协议版本不匹配。")
    if data.get("id") != request_id:
        raise BridgeError("宿主桥协议错误：响应 id 与请求 id 不一致。")
    ok = data.get("ok")
    if not isinstance(ok, bool):
        raise BridgeError("宿主桥协议错误：响应 ok 字段必须是布尔值。")

    if ok:
        result = data.get("result")
        if not isinstance(result, dict):
            raise BridgeError("宿主桥协议错误：成功响应缺少 result 对象。")
        output = result.get("output")
        artifact = result.get("artifact")
        is_error = result.get("isError")
        if not isinstance(output, str):
            raise BridgeError("宿主桥协议错误：result.output 必须是字符串。")
        if not isinstance(artifact, str):
            raise BridgeError("宿主桥协议错误：result.artifact 必须是字符串。")
        if not isinstance(is_error, bool):
            raise BridgeError("宿主桥协议错误：result.isError 必须是布尔值。")

        media = result.get("media", [])
        if not isinstance(media, list):
            raise BridgeError("宿主桥协议错误：result.media 必须是数组。")
        for item in media:
            if not isinstance(item, dict):
                raise BridgeError("宿主桥协议错误：result.media 元素必须是对象。")

        vision_refused = result.get("visionRefused", False)
        if not isinstance(vision_refused, bool):
            raise BridgeError("宿主桥协议错误：result.visionRefused 必须是布尔值。")

        return {
            "output": output,
            "isError": is_error,
            "artifact": artifact,
            "media": media,
            "visionRefused": vision_refused,
        }

    error = data.get("error")
    if not isinstance(error, dict):
        raise BridgeError("宿主桥协议错误：失败响应缺少 error 对象。")
    code = _stringify(error.get("code")) or "UNKNOWN"
    message = _stringify(error.get("message")) or "未知错误"
    raise BridgeError("宿主桥调用失败：%s（code=%s）" % (message, code))


def call(method, extra=None):
    """调用宿主桥方法，返回 {"output", "isError", "artifact", "media", "visionRefused"}。

    本地、传输或协议层面的失败均抛 BridgeError；宿主 ok=false 同样抛 BridgeError。
    """
    runtime = _load_runtime()
    request_id = uuid.uuid4().hex
    request = {
        "v": 1,
        "id": request_id,
        "token": runtime["token"],
        "method": method,
        "params": _build_params(extra or {}),
    }
    payload = json.dumps(request, ensure_ascii=False).encode("utf-8") + b"\n"
    timeout = _timeout_seconds()

    try:
        conn = socket.create_connection((runtime["host"], runtime["port"]), timeout=timeout)
    except (TimeoutError, socket.timeout):
        raise BridgeError("宿主桥请求超时：连接宿主桥超过 %.0f 秒。" % timeout)
    except OSError as exc:
        raise BridgeError("连接宿主桥失败：%s。" % _safe_text(exc))

    try:
        try:
            conn.sendall(payload)
        except OSError as exc:
            raise BridgeError("宿主桥响应格式错误：发送请求失败（%s）。" % _safe_text(exc))
        try:
            text = _read_response_line(conn)
        except (TimeoutError, socket.timeout):
            raise BridgeError("宿主桥请求超时：等待宿主桥响应超过 %.0f 秒。" % timeout)
        except OSError as exc:
            raise BridgeError("宿主桥响应格式错误：读取响应失败（%s）。" % _safe_text(exc))
    finally:
        try:
            conn.close()
        except OSError:
            pass

    return _parse_response(text, request_id)
