#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""http_request：在容器内发起一次受控 HTTP/HTTPS 请求（GET/POST），仅用 Python3 标准库。

安全不变量（迁移自原 Kotlin UrlGuard / ContainerHttp / AgentToolHost）：
- 只允许 http/https，拒绝 localhost、*.localhost/*.local/*.internal/*.lan/*.home.arpa
  以及回环、私网、链路本地、CGNAT、组播、文档/保留段、唯一本地 IPv6、IPv4 映射内网地址；
- 域名只走固定 IP 的 DoH（alidns / doh.pub，先 A 后 AAAA），失败关闭，绝不退回系统 DNS；
- curl 用 --resolve 固定已校验的解析结果，禁跟随重定向、禁用代理、禁用 URL glob；
- 重定向逐跳校验 Location 的协议与地址，最多 5 跳，303 / POST+301/302 转 GET；
- 请求头、请求体大小、响应大小、超时与输出字符数都有硬上限，响应过长落盘并裁剪输出。
不提供 Cookie 参数，不向工具暴露任何 Cookie / Token 透传能力。
"""

import datetime
import ipaddress
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from urllib.parse import quote_plus, urljoin, urlsplit

CURL = "/usr/bin/curl"
HOME = os.environ.get("WMB_WORK_HOME") or "/root"

MAX_REQUEST_BODY_BYTES = 48 * 1024
MAX_RESPONSE_BYTES = 480 * 1024
MAX_CURL_FILESIZE = 2 * 1024 * 1024
OUTPUT_LIMIT = 8000
MAX_REDIRECTS = 5
REDIRECT_CODES = (301, 302, 303, 307, 308)
TOTAL_BUDGET_SEC = 60.0
DOH_BUDGET_SEC = 16.0

DOH_ENDPOINTS = (
    ("dns.alidns.com", "223.5.5.5", "https://dns.alidns.com/dns-query"),
    ("dns.alidns.com", "223.6.6.6", "https://dns.alidns.com/dns-query"),
    ("doh.pub", "1.12.12.12", "https://doh.pub/dns-query"),
    ("doh.pub", "120.53.53.53", "https://doh.pub/dns-query"),
)

BLOCKED_HOST_SUFFIXES = (".localhost", ".local", ".internal", ".lan", ".home.arpa")

HEADER_NAME = re.compile(r"[A-Za-z0-9-]+")
URL_FORBIDDEN_CHARS = set(' "<>\\^`{|}')


class GuardError(Exception):
    pass


class URLInfo(object):
    def __init__(self, url, scheme, host, port):
        self.url = url
        self.scheme = scheme
        self.host = host
        self.port = port


class HttpResponse(object):
    def __init__(self, status, location, body):
        self.status = status
        self.location = location
        self.body = body


def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


def abort(message):
    sys.stderr.write(message + "\n")
    sys.exit(1)


# ---------------------------------------------------------------------------
# UrlGuard 等价实现
# ---------------------------------------------------------------------------

def is_blocked_host_name(host):
    normalized = host.strip().rstrip(".").lower()
    if not normalized:
        return True
    if normalized == "localhost":
        return True
    return any(normalized.endswith(suffix) for suffix in BLOCKED_HOST_SUFFIXES)


def strip_brackets(host):
    value = host.strip().rstrip(".")
    if len(value) >= 2 and value.startswith("[") and value.endswith("]"):
        return value[1:-1]
    return value


def parse_ipv4(host):
    parts = host.split(".")
    if len(parts) != 4:
        return None
    vals = []
    for part in parts:
        if not part or len(part) > 3 or any(ch < "0" or ch > "9" for ch in part):
            return None
        value = int(part)
        if value < 0 or value > 255:
            return None
        vals.append(value)
    return ipaddress.IPv4Address(bytes(vals))


def parse_literal_host(host):
    normalized = strip_brackets(host)
    if not normalized:
        return None
    v4 = parse_ipv4(normalized)
    if v4 is not None:
        return v4
    if ":" not in normalized:
        return None
    if not re.match(r"^[0-9A-Fa-f:.]+$", normalized):
        return None
    try:
        return ipaddress.IPv6Address(normalized)
    except ValueError:
        return None


def is_public_v4(packed):
    if len(packed) != 4:
        return False
    a, b, c = packed[0], packed[1], packed[2]
    if a == 0 or a == 10 or a == 127:
        return False
    if a == 100 and 64 <= b <= 127:
        return False
    if a == 169 and b == 254:
        return False
    if a == 172 and 16 <= b <= 31:
        return False
    if a == 192 and b == 168:
        return False
    if a == 192 and b == 0 and (c == 0 or c == 2):
        return False
    if a == 198 and (b == 18 or b == 19):
        return False
    if a == 198 and b == 51 and c == 100:
        return False
    if a == 203 and b == 0 and c == 113:
        return False
    if a >= 224:
        return False
    return True


def is_public_address(address):
    """与 UrlGuard.isPublicAddress 一致：仅允许公网单播地址。"""
    if isinstance(address, ipaddress.IPv4Address):
        return is_public_v4(address.packed)
    if isinstance(address, ipaddress.IPv6Address):
        packed = address.packed
        if address == ipaddress.IPv6Address("::"):
            return False
        if address == ipaddress.IPv6Address("::1"):
            return False
        first = packed[0]
        second = packed[1]
        # fe80::/10 链路本地
        if first == 0xFE and (second & 0xC0) == 0x80:
            return False
        # fec0::/10 站点本地（已废弃，但旧规则仍拒绝）
        if first == 0xFE and (second & 0xC0) == 0xC0:
            return False
        # ff00::/8 组播
        if first == 0xFF:
            return False
        # ::ffff:a.b.c.d 按内嵌 IPv4 判断
        if packed[:10] == b"\x00" * 10 and packed[10] == 0xFF and packed[11] == 0xFF:
            return is_public_v4(packed[12:16])
        # fc00::/7 唯一本地地址
        if (first & 0xFE) == 0xFC:
            return False
        return True
    return False


def is_blocked_literal_host(host):
    normalized = strip_brackets(host)
    literal = parse_literal_host(normalized)
    if literal is not None:
        return not is_public_address(literal)
    return ":" in normalized


def is_blocked_resolved(addresses):
    return (not addresses) or any(not is_public_address(a) for a in addresses)


def opt_int(value, default=-1):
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


def parse_doh_json(raw, record_type):
    """解析 application/dns-json；返回 (status, addresses) 或 None。"""
    text = raw.strip()
    if not text:
        return None
    try:
        root = json.loads(text, parse_constant=lambda v: (_ for _ in ()).throw(ValueError(v)))
    except Exception:
        return None
    if not isinstance(root, dict) or "Status" not in root:
        return None
    status = opt_int(root.get("Status"), -1)
    if status != 0:
        return status, []
    answer = root.get("Answer")
    if not isinstance(answer, list):
        return 0, []
    out = []
    for item in answer:
        if not isinstance(item, dict):
            continue
        if opt_int(item.get("type"), -1) != record_type:
            continue
        data = opt_string(item.get("data")).strip()
        address = parse_literal_host(data)
        if address is None:
            continue
        matches = (
            (record_type == 1 and isinstance(address, ipaddress.IPv4Address))
            or (record_type == 28 and isinstance(address, ipaddress.IPv6Address))
        )
        if matches and address not in out:
            out.append(address)
    return 0, out


def curl_resolve_arg(info, addresses):
    host = info.host
    if not host or parse_literal_host(host) is not None:
        return None
    if not addresses:
        return None
    if info.port is not None and info.port > 0:
        port = info.port
    elif info.scheme.lower() == "https":
        port = 443
    else:
        port = 80
    ips = []
    for address in addresses:
        ip = str(address).split("%")[0]
        if not ip:
            ips.append("")
        elif isinstance(address, ipaddress.IPv6Address):
            ips.append("[" + ip + "]")
        else:
            ips.append(ip)
    if not ",".join(ips).strip():
        return None
    return "%s:%d:%s" % (host, port, ",".join(ips))


# ---------------------------------------------------------------------------
# URL 解析与校验
# ---------------------------------------------------------------------------

def parse_http_uri(value):
    """等价 parseHttpUri：仅接受合法 http/https 绝对地址，返回保留原始主机大小写的 URLInfo。"""
    if not isinstance(value, str):
        return None
    trimmed = value.strip()
    if not trimmed:
        return None
    for ch in trimmed:
        code = ord(ch)
        if code < 0x20 or code == 0x7F or ch in URL_FORBIDDEN_CHARS:
            return None
    try:
        parts = urlsplit(trimmed)
    except ValueError:
        return None
    scheme = parts.scheme.lower()
    if scheme not in ("http", "https"):
        return None
    netloc = parts.netloc
    if not netloc:
        return None
    try:
        py_host = parts.hostname
        port = parts.port
    except ValueError:
        return None
    if not py_host:
        return None
    authority = netloc.rsplit("@", 1)[-1]
    if authority.startswith("["):
        end = authority.find("]")
        if end < 0:
            return None
        host = authority[1:end]
        rest = authority[end + 1:]
        if rest and not rest.startswith(":"):
            return None
    else:
        if ":" in authority:
            host, _, port_text = authority.rpartition(":")
            if ":" in host:
                return None
            if port_text and not port_text.isdigit():
                return None
        else:
            host = authority
    if not host:
        return None
    return URLInfo(trimmed, scheme, host, port)


def is_allowed_http_uri(info):
    if info is None:
        return False
    if info.scheme not in ("http", "https"):
        return False
    if not info.host:
        return False
    if is_blocked_host_name(info.host):
        return False
    return not is_blocked_literal_host(info.host)


def curl_available():
    return os.path.isfile(CURL) and os.access(CURL, os.X_OK)


# ---------------------------------------------------------------------------
# DoH 解析（固定 IP，失败关闭）
# ---------------------------------------------------------------------------

def resolve_host_via_doh(host, deadline):
    if not curl_available():
        raise GuardError("容器内缺少 curl，无法校验域名解析结果")
    encoded = quote_plus(host, safe="*")
    doh_deadline = min(deadline, time.monotonic() + DOH_BUDGET_SEC)
    last_reason = "无解析结果"
    hit_deadline = False
    for record_type in (1, 28):
        for endpoint_host, endpoint_ip, endpoint_url in DOH_ENDPOINTS:
            remaining = doh_deadline - time.monotonic()
            if remaining <= 0.2:
                if last_reason == "无解析结果":
                    last_reason = "DoH 请求超时"
                hit_deadline = True
                break
            max_time = max(1, min(12, int(remaining)))
            connect_time = max(1, min(6, max_time))
            query = "%s?name=%s&type=%s" % (
                endpoint_url, encoded, "A" if record_type == 1 else "AAAA")
            argv = [
                CURL, "-sS",
                "--connect-timeout", str(connect_time),
                "--max-time", str(max_time),
                "--proto", "=https",
                "--noproxy", "*",
                "--globoff",
                "--max-filesize", "262144",
                "--resolve", "%s:443:%s" % (endpoint_host, endpoint_ip),
                "-H", "accept: application/dns-json",
                query,
            ]
            try:
                proc = subprocess.run(
                    argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                    timeout=max_time + 2)
            except subprocess.TimeoutExpired:
                last_reason = "DoH 请求超时（%d 秒）" % max_time
                continue
            except OSError:
                raise GuardError("容器内缺少 curl，无法校验域名解析结果")
            stdout = proc.stdout.decode("utf-8", errors="replace")
            stderr = proc.stderr.decode("utf-8", errors="replace")
            if proc.returncode != 0:
                detail = stderr.strip() or ("curl 退出码 %d" % proc.returncode)
                last_reason = detail[:160]
                continue
            parsed = parse_doh_json(stdout, record_type)
            if parsed is None:
                continue
            status, addresses = parsed
            if status != 0:
                last_reason = "DNS 状态 %d" % status
                if status == 3:
                    raise GuardError("域名不存在：" + host)
                continue
            if addresses:
                return addresses
            # 该线路返回成功但没有对应类型记录，换 AAAA 类型继续查
            break
        if hit_deadline:
            break
    raise GuardError("无法解析目标域名：%s（%s）" % (host, last_reason))


def resolve_public_addresses(info, deadline):
    """解析并校验目标地址：IP 字面量直接判定；域名走 DoH 并要求全部为公网单播地址。"""
    if info.scheme not in ("http", "https"):
        raise GuardError("地址不合法")
    host = info.host
    if not host:
        raise GuardError("地址不合法")
    if is_blocked_host_name(host):
        raise GuardError("不允许访问本机或内网地址：" + host)
    normalized = strip_brackets(host)
    literal = parse_literal_host(normalized)
    if literal is not None:
        if not is_public_address(literal):
            raise GuardError("不允许访问本机或内网地址：" + host)
        return [literal]
    if (not normalized or ":" in normalized or len(normalized) > 253
            or any(ord(ch) > 127 or ch.isspace() for ch in normalized)):
        raise GuardError("域名不合法：" + host)
    addresses = resolve_host_via_doh(normalized, deadline)
    if is_blocked_resolved(addresses):
        raise GuardError("域名解析到本机、内网或保留地址：" + host)
    return addresses


# ---------------------------------------------------------------------------
# curl 请求与输出处理
# ---------------------------------------------------------------------------

def validate_headers(headers):
    for name, value in headers.items():
        if HEADER_NAME.fullmatch(name) is None:
            return "请求头名称不合法：" + name
        if any(ch in value for ch in ("\r", "\n", "\u0000")):
            return "请求头内容包含非法换行：" + name
        if len(name) + len(value) > 8192:
            return "请求头过长：" + name
    return None


def http_once(info, url, method, body, headers, addresses, deadline, temp_dir):
    """在容器里执行一次 HTTP 请求并解析结果；重定向由上层逐跳校验。"""
    if not curl_available():
        return None, "容器内缺少 curl 且安装失败，无法校验目标地址"
    remaining = deadline - time.monotonic()
    if remaining <= 1:
        return None, "请求超时（总时长超过 %d 秒）" % int(TOTAL_BUDGET_SEC)
    max_time = max(1, min(25, int(remaining)))
    connect_time = max(1, min(10, max_time))
    resolve_arg = curl_resolve_arg(info, addresses)
    headers_file = os.path.join(temp_dir, "headers")
    body_file = os.path.join(temp_dir, "out")
    request_file = os.path.join(temp_dir, "request")
    argv = [
        CURL, "-sS",
        "--connect-timeout", str(connect_time),
        "--max-time", str(max_time),
        "--proto", "=http,https",
        "--max-redirs", "0",
        "--max-filesize", str(MAX_CURL_FILESIZE),
        "--noproxy", "*",
        "--globoff",
    ]
    if resolve_arg is not None:
        argv += ["--resolve", resolve_arg]
    argv += ["-D", headers_file, "-o", body_file]
    for name, value in headers.items():
        argv += ["--header", "%s: %s" % (name, value)]
    if method == "POST":
        try:
            with open(request_file, "wb") as handle:
                handle.write((body or "").encode("utf-8"))
        except OSError as exc:
            return None, "无法准备请求正文：%s" % exc
        argv += ["--data-binary", "@" + request_file]
    argv += ["--", url]
    for stale in (headers_file, body_file):
        try:
            os.remove(stale)
        except OSError:
            pass
    try:
        proc = subprocess.run(
            argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            timeout=max_time + 3)
    except subprocess.TimeoutExpired:
        return None, "curl 请求超时（%d 秒）" % max_time
    except OSError:
        return None, "容器内缺少 curl 且安装失败，无法校验目标地址"
    header_text = ""
    try:
        with open(headers_file, "rb") as handle:
            header_text = handle.read().decode("utf-8", errors="replace")
    except OSError:
        pass
    status = None
    for match in re.finditer(r"(?m)^\s*HTTP/[0-9.]*\s+(\d{3})\b", header_text):
        status = int(match.group(1))
    if status is None:
        stderr_text = proc.stderr.decode("utf-8", errors="replace").strip()
        detail = stderr_text or header_text.strip()[-600:] or ("退出码 %d" % proc.returncode)
        return None, detail[:800]
    location = None
    for line in header_text.splitlines():
        match = re.match(r"^\s*[Ll][Oo][Cc][Aa][Tt][Ii][Oo][Nn]:\s*(.*)$", line)
        if match:
            loc = match.group(1).replace("\r", "").strip()
            location = loc if loc else None
    body_bytes = b""
    try:
        with open(body_file, "rb") as handle:
            body_bytes = handle.read(MAX_RESPONSE_BYTES)
    except OSError:
        pass
    body_text = body_bytes.decode("utf-8", errors="replace")
    return HttpResponse(status, location, body_text), ""


def save_spill(body):
    """响应过长时把完整正文落到工作区缓存目录；返回相对 /root 的路径，失败返回 None。"""
    try:
        spill_dir = os.path.join(HOME, ".cache", "wizard-tools")
        os.makedirs(spill_dir, exist_ok=True)
        stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S-%f")
        name = "http-%s.log" % stamp
        path = os.path.join(spill_dir, name)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(body)
        return ".cache/wizard-tools/" + name
    except OSError:
        return None


def clip_body(body, limit, hint):
    raw_length = len(body)
    if raw_length <= limit:
        return body
    cut = body[:limit].rstrip()
    reason = "原始约 %d 字符，仅返回前 %d 字符" % (raw_length, limit)
    return "%s\n\n…（输出已截断：%s；%s）" % (cut, reason, hint)


def follow_redirect(base_url, location):
    """解析重定向 Location；返回 (joined_url, URLInfo 或 None, 错误说明或 None)。"""
    loc = location.strip()
    if not loc or any(ord(ch) < 0x20 or ord(ch) == 0x7F or ch in URL_FORBIDDEN_CHARS for ch in loc):
        return None, None, "重定向地址无效"
    try:
        joined = urljoin(base_url, loc)
    except ValueError:
        return None, None, "重定向地址无效"
    if not joined:
        return None, None, "重定向地址无效"
    return joined, parse_http_uri(joined), None


def main():
    args = read_args()
    raw_url = args.get("url") if isinstance(args.get("url"), str) else ""
    raw_method = args.get("method") if isinstance(args.get("method"), str) else ""
    verb = raw_method.strip().upper() or "GET"
    if verb != "GET" and verb != "POST":
        abort("只允许 GET 或 POST：%s" % verb)

    raw_body = args.get("body") if isinstance(args.get("body"), str) else None
    body = raw_body if (raw_body is not None and raw_body.strip() != "") else None

    raw_headers = args.get("headers") if isinstance(args.get("headers"), dict) else {}
    headers = {}
    for key in raw_headers:
        headers[str(key)] = opt_string(raw_headers[key])
    header_error = validate_headers(headers)
    if header_error:
        abort(header_error)

    body_size = len(body.encode("utf-8")) if body is not None else 0
    if body_size > MAX_REQUEST_BODY_BYTES:
        abort("请求正文过大（%d 字节），单次最多 %d 字节。" % (body_size, MAX_REQUEST_BODY_BYTES))

    current_url = raw_url.strip()
    info = parse_http_uri(current_url)
    if info is None:
        abort("地址不合法：%s" % raw_url)
    if not is_allowed_http_uri(info):
        abort("不允许访问本机或内网地址：%s" % (info.host or raw_url))

    deadline = time.monotonic() + TOTAL_BUDGET_SEC
    current_method = verb
    current_body = body
    hops = 0
    temp_dir = tempfile.mkdtemp(prefix="wizard-http.")
    try:
        while True:
            try:
                addresses = resolve_public_addresses(info, deadline)
            except GuardError as exc:
                abort("请求失败：%s" % exc)
            response, error = http_once(
                info, current_url, current_method, current_body,
                headers, addresses, deadline, temp_dir)
            if response is None:
                abort("请求失败：%s" % (error or "未知原因"))
            location = response.location
            if response.status in REDIRECT_CODES and location:
                if hops >= MAX_REDIRECTS:
                    abort("重定向次数过多")
                next_url, next_info, next_error = follow_redirect(current_url, location)
                if next_error:
                    abort(next_error)
                if next_info is None or not is_allowed_http_uri(next_info):
                    host = ""
                    if next_url:
                        try:
                            host = urlsplit(next_url).hostname or ""
                        except ValueError:
                            host = ""
                    abort("重定向目标不在允许范围：" + (host or "无效地址"))
                if response.status == 303 or (
                        response.status in (301, 302) and current_method == "POST"):
                    current_method = "GET"
                    current_body = None
                current_url = next_url
                info = next_info
                hops += 1
                continue

            http_body = response.body
            if len(http_body) > OUTPUT_LIMIT:
                spill_path = save_spill(http_body)
                if spill_path:
                    hint = (
                        "响应内容已自动保存到临时目录 %s；请用 extract_data 按字段提取或 "
                        "search_files/read_file 分页查看" % spill_path
                    )
                else:
                    hint = (
                        "HTTP 响应过大；请用 download_file 或 shell 的 curl -o 保存到临时目录文件，"
                        "再用 extract_data 按字段提取"
                    )
                http_body = clip_body(http_body, OUTPUT_LIMIT, hint)
            message = "HTTP %d\n%s" % (response.status, http_body)
            if 200 <= response.status <= 299:
                sys.stdout.write(message)
                return
            abort(message)
    except SystemExit:
        raise
    except Exception as exc:
        abort("请求失败：%s" % (str(exc) or "未知原因"))
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)


if __name__ == "__main__":
    main()