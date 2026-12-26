#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""web_search 的公网 HTTP 传输层（容器内 curl + 固定 IP DoH + 逐跳重定向校验）。

复用 web_fetch / http_request / download_file 的安全链路：仅 http/https 公网地址，
域名只通过固定 IP DoH 解析 A/AAAA（失败关闭，不退回系统 DNS），curl 用 --resolve
固定解析结果；不跟随 curl 自动重定向，逐跳校验 Location 且最多 5 跳；Cookie Jar
通过 --cookie/--cookie-jar 文件引用，Cookie 内容绝不进入命令行参数或日志。
"""

import ipaddress
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
from urllib.parse import quote_plus, urljoin, urlsplit

CURL = "/usr/bin/curl"
MAX_RESPONSE_BYTES = 480 * 1024
MAX_CURL_FILESIZE = 2 * 1024 * 1024
MAX_REDIRECTS = 5
REDIRECT_CODES = (301, 302, 303, 307, 308)
ATTEMPT_BUDGET_SEC = 42.0
DOH_BUDGET_SEC = 16.0
RETRY_DELAY_SEC = 0.7
MAX_REQUEST_BODY_BYTES = 48 * 1024
SEARCH_CACHE_DIR = "/root/.cache/wizard-search"
COOKIE_JAR_PATH_RE = re.compile(r"^/[A-Za-z0-9._/-]+$")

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


class FetchFailure(Exception):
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


def collapse_ws(text):
    return re.sub(r"\s+", " ", text)


def opt_string(value):
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return "true" if value else "false"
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


def curl_available():
    return os.path.isfile(CURL) and os.access(CURL, os.X_OK)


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
        if first == 0xFE and (second & 0xC0) == 0x80:
            return False
        if first == 0xFE and (second & 0xC0) == 0xC0:
            return False
        if first == 0xFF:
            return False
        if packed[:10] == b"\x00" * 10 and packed[10] == 0xFF and packed[11] == 0xFF:
            return is_public_v4(packed[12:16])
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


# ---------------------------------------------------------------------------
# URL 解析
# ---------------------------------------------------------------------------

def parse_http_uri(value):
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

def parse_doh_json(raw, record_type):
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
            break
        if hit_deadline:
            break
    raise GuardError("无法解析目标域名：%s（%s）" % (host, last_reason))


def resolve_public_addresses(info, deadline):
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


def parse_doh_json(raw, record_type):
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
            break
        if hit_deadline:
            break
    raise GuardError("无法解析目标域名：%s（%s）" % (host, last_reason))


def resolve_public_addresses(info, deadline):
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
# curl 请求与重定向链路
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


def summarize_http_error_body(body):
    trimmed = body.strip()
    if not trimmed:
        return ""
    from_json = None
    try:
        root = json.loads(trimmed)
        if isinstance(root, dict):
            error = root.get("error")
            if isinstance(error, dict):
                message = opt_string(error.get("message")).strip()
                if message:
                    from_json = message
            if not from_json:
                message = opt_string(root.get("message")).strip()
                if message:
                    from_json = message
    except Exception:
        from_json = None
    source = from_json if from_json else trimmed
    source = re.sub(r"(?is)<script[^>]*>.*?</script>", " ", source)
    source = re.sub(r"(?is)<style[^>]*>.*?</style>", " ", source)
    source = re.sub(r"<[^>]+>", " ", source)
    source = collapse_ws(source).strip()
    return source[:240]


def follow_redirect(base_url, location):
    loc = location.strip()
    if not loc or any(ord(ch) < 0x20 or ord(ch) == 0x7F or ch in URL_FORBIDDEN_CHARS for ch in loc):
        return None, None, "重定向地址无效"
    try:
        joined = urljoin(base_url, loc)
    except ValueError:
        return None, None, "重定向地址无效"
    if not joined:
        return None, None, "重定向地址无效"
    info = parse_http_uri(joined)
    if info is None:
        return None, None, "重定向地址无效"
    return joined, info, None


def validate_cookie_jar_path(path):
    if not path:
        return None
    if len(path) > 240 or COOKIE_JAR_PATH_RE.fullmatch(path) is None or ".." in path or "//" in path:
        return "Cookie Jar 路径不合法：" + path
    return None


def http_once(info, url, headers, addresses, deadline, cookie_jar=None):
    if not curl_available():
        return None, "容器内缺少 curl 且安装失败，无法校验目标地址"
    cookie_error = validate_cookie_jar_path(cookie_jar)
    if cookie_error:
        return None, cookie_error
    remaining = deadline - time.monotonic()
    if remaining <= 1:
        return None, "curl 请求超时（单次抓取超过 %d 秒）" % int(ATTEMPT_BUDGET_SEC)
    max_time = max(1, min(25, int(remaining)))
    connect_time = max(1, min(10, max_time))
    resolve_arg = curl_resolve_arg(info, addresses)
    literal_host = parse_literal_host(strip_brackets(info.host)) is not None
    if not literal_host and resolve_arg is None:
        return None, "目标域名缺少解析校验结果"
    if cookie_jar:
        try:
            os.makedirs(os.path.dirname(cookie_jar) or "/", exist_ok=True)
        except OSError:
            pass
    temp_dir = tempfile.mkdtemp(prefix="wizard-search-http.")
    headers_file = os.path.join(temp_dir, "headers")
    body_file = os.path.join(temp_dir, "out")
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
    if cookie_jar:
        argv += ["--cookie", cookie_jar, "--cookie-jar", cookie_jar]
    if resolve_arg is not None:
        argv += ["--resolve", resolve_arg]
    argv += ["-D", headers_file, "-o", body_file]
    for name, value in headers.items():
        argv += ["--header", "%s: %s" % (name, value)]
    argv += ["--", url]
    try:
        proc = subprocess.run(
            argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            timeout=max_time + 3)
        header_text = ""
        try:
            with open(headers_file, "rb") as handle:
                header_text = handle.read().decode("utf-8", errors="replace")
        except OSError:
            pass
        stderr_text = proc.stderr.decode("utf-8", errors="replace").strip()
        stdout_text = proc.stdout.decode("utf-8", errors="replace").strip()
        if proc.returncode == 63 or "max file size" in stderr_text.lower() or "maximum file size" in stderr_text.lower():
            detail = stderr_text or stdout_text or "退出码 63"
            if not detail.lower().startswith("curl"):
                detail = "curl: (63) " + detail
            return None, "%s（max-filesize 上限）" % detail[:600]
        status = None
        for match in re.finditer(r"(?m)^\s*HTTP/[0-9.]*\s+(\d{3})\b", header_text):
            status = int(match.group(1))
        if status is None:
            low = stderr_text.lower()
            if proc.returncode == 28 or "timed out" in low or "operation timeout" in low:
                return None, "curl 请求超时（%d 秒）：%s" % (max_time, stderr_text[:300] or "timed out")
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
    except subprocess.TimeoutExpired:
        return None, "curl 请求超时（%d 秒）" % max_time
    except OSError:
        return None, "容器内缺少 curl 且安装失败，无法校验目标地址"
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)


def _validate_text_request(url, headers, method, body):
    header_error = validate_headers(headers or {})
    if header_error:
        raise FetchFailure(header_error)
    verb = (method or "GET").strip().upper() or "GET"
    if body and len(body.encode("utf-8")) > MAX_REQUEST_BODY_BYTES:
        raise FetchFailure("请求正文过大")
    current = parse_http_uri(url)
    if current is None:
        raise FetchFailure("地址不合法")
    if not is_allowed_http_uri(current):
        raise FetchFailure("地址不在允许范围")
    return current, verb


def fetch_public_text(url, headers, deadline, cookie_jar=None, method="GET", body=None,
                      max_redirects=MAX_REDIRECTS):
    current, current_method = _validate_text_request(url, headers, method, body)
    current_body = body
    hops = 0
    while True:
        try:
            addresses = resolve_public_addresses(current, deadline)
        except GuardError as exc:
            raise FetchFailure(str(exc))
        response, error = http_once(current, current.url, headers or {}, addresses, deadline, cookie_jar=cookie_jar)
        if response is None:
            raise FetchFailure(error or "请求失败")
        location = response.location
        if response.status in REDIRECT_CODES and location:
            if hops >= max_redirects:
                raise FetchFailure("重定向次数过多")
            next_url, next_info, next_error = follow_redirect(current.url, location)
            if next_error or next_info is None:
                raise FetchFailure("重定向地址无效")
            if not is_allowed_http_uri(next_info):
                raise FetchFailure("重定向目标不在允许范围")
            if response.status == 303 or (response.status in (301, 302) and current_method == "POST"):
                current_method = "GET"
                current_body = None
            current = next_info
            hops += 1
            continue
        if not (200 <= response.status <= 299):
            detail = summarize_http_error_body(response.body)
            suffix = "" if not detail else "：" + detail
            raise FetchFailure("HTTP %d%s" % (response.status, suffix))
        return response.body


def fetch_public_text_retry(url, headers, attempts=2, cookie_jar=None, method="GET", body=None,
                            deadline=None):
    total = max(1, int(attempts or 1))
    if deadline is None:
        deadline = time.monotonic() + 42.0 * total
    last = None
    for index in range(total):
        remaining = deadline - time.monotonic()
        if remaining <= 0.1:
            raise FetchFailure("请求超时（总时长超过预算）")
        try:
            attempt_deadline = min(deadline, time.monotonic() + ATTEMPT_BUDGET_SEC)
            return fetch_public_text(url, headers, attempt_deadline, cookie_jar=cookie_jar,
                                     method=method, body=body)
        except FetchFailure as exc:
            last = exc
            message = str(exc)
            # 延迟导入避免与 support 形成模块环
            try:
                from search_support import is_search_retryable
            except Exception:
                is_search_retryable = lambda m: True
            if index < total - 1 and is_search_retryable(message):
                time.sleep(RETRY_DELAY_SEC * (index + 1))
            else:
                raise
    raise last or FetchFailure("请求失败")


def format_bytes(size):
    if size >= 1024 * 1024:
        return "%.1f MB" % (size / (1024.0 * 1024.0))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % size


def download_public_page(url, headers, max_bytes=8 * 1024 * 1024, deadline=None, cookie_jar=None):
    """把较大的搜索页（抖音移动页）落盘下载到缓存目录再完整读取，逐跳校验重定向。"""
    if deadline is None:
        deadline = time.monotonic() + 60.0
    header_error = validate_headers(headers or {})
    if header_error:
        raise FetchFailure(header_error)
    cookie_error = validate_cookie_jar_path(cookie_jar)
    if cookie_error:
        raise FetchFailure(cookie_error)
    try:
        os.makedirs(SEARCH_CACHE_DIR, exist_ok=True)
    except OSError:
        pass
    temp_dir = tempfile.mkdtemp(prefix="douyin-", dir=SEARCH_CACHE_DIR if os.path.isdir(SEARCH_CACHE_DIR) else None)
    out_file = os.path.join(temp_dir, "page.html")
    try:
        current = parse_http_uri(url)
        if current is None:
            raise FetchFailure("下载搜索页失败：地址不合法")
        if not is_allowed_http_uri(current):
            raise FetchFailure("下载搜索页失败：地址不在允许范围")
        hops = 0
        while True:
            try:
                addresses = resolve_public_addresses(current, deadline)
            except GuardError as exc:
                raise FetchFailure("下载搜索页失败：" + str(exc))
            remaining = deadline - time.monotonic()
            if remaining <= 1:
                raise FetchFailure("下载搜索页失败：请求超时")
            max_time = max(1, min(25, int(remaining)))
            connect_time = max(1, min(10, max_time))
            resolve_arg = curl_resolve_arg(current, addresses)
            literal_host = parse_literal_host(strip_brackets(current.host)) is not None
            if not literal_host and resolve_arg is None:
                raise FetchFailure("下载搜索页失败：目标域名缺少解析校验结果")
            if cookie_jar:
                try:
                    os.makedirs(os.path.dirname(cookie_jar) or "/", exist_ok=True)
                except OSError:
                    pass
            hdr_file = os.path.join(temp_dir, "hdr")
            err_file = os.path.join(temp_dir, "err")
            if os.path.exists(out_file):
                try:
                    os.remove(out_file)
                except OSError:
                    pass
            argv = [
                CURL, "-sS",
                "--connect-timeout", str(connect_time),
                "--max-time", str(max_time),
                "--proto", "=http,https",
                "--max-redirs", "0",
                "--max-filesize", str(max_bytes),
                "--noproxy", "*",
                "--globoff",
            ]
            if cookie_jar:
                argv += ["--cookie", cookie_jar, "--cookie-jar", cookie_jar]
            if resolve_arg is not None:
                argv += ["--resolve", resolve_arg]
            argv += ["-o", out_file, "-D", hdr_file, "-w", "%{http_code}"]
            for name, value in headers.items():
                argv += ["--header", "%s: %s" % (name, value)]
            argv += ["--", current.url]
            try:
                with open(err_file, "wb") as err_handle:
                    proc = subprocess.run(argv, stdout=subprocess.PIPE, stderr=err_handle, timeout=max_time + 3)
            except subprocess.TimeoutExpired:
                raise FetchFailure("下载搜索页失败：请求超时（%d 秒）" % max_time)
            except OSError:
                raise FetchFailure("下载搜索页失败：容器内缺少 curl 且安装失败")
            err_text = ""
            try:
                with open(err_file, "rb") as handle:
                    err_text = handle.read().decode("utf-8", errors="replace").strip()
            except OSError:
                pass
            if proc.returncode == 63 or "max file size" in err_text.lower() or "maximum file size" in err_text.lower():
                raise FetchFailure("搜索页体积过大（%s）" % format_bytes(max_bytes))
            if proc.returncode != 0 or not os.path.isfile(out_file):
                detail = err_text.replace("__WIZARD_DL_ERROR__", "").strip()[:300] or ("退出码 %d" % proc.returncode)
                raise FetchFailure("下载搜索页失败：" + detail)
            code_text = proc.stdout.decode("utf-8", errors="replace").strip()
            status = int(code_text) if code_text.isdigit() else None
            if status is None:
                raise FetchFailure("下载搜索页失败：无法解析状态码")
            hdr_text = ""
            try:
                with open(hdr_file, "rb") as handle:
                    hdr_text = handle.read().decode("utf-8", errors="replace").replace("\r\n", "\n")
            except OSError:
                pass
            if 200 <= status <= 299:
                break
            if 300 <= status <= 399:
                if hops >= MAX_REDIRECTS:
                    raise FetchFailure("下载搜索页失败：重定向次数过多")
                location = None
                for match in re.finditer(r"(?im)^location:\s*(.+?)\s*$", hdr_text):
                    location = match.group(1).strip()
                if not location:
                    raise FetchFailure("下载搜索页失败：HTTP %d 没有 Location 响应头" % status)
                next_url, next_info, next_err = follow_redirect(current.url, location)
                if next_err or next_info is None:
                    raise FetchFailure("下载搜索页失败：重定向地址无效")
                if not is_allowed_http_uri(next_info):
                    raise FetchFailure("下载搜索页失败：目标不在允许范围")
                current = next_info
                hops += 1
                continue
            raise FetchFailure("下载搜索页失败：HTTP %d" % status)
        try:
            size = os.path.getsize(out_file)
        except OSError:
            size = 0
        if size > max_bytes:
            raise FetchFailure("搜索页体积过大（%s）" % format_bytes(size))
        try:
            with open(out_file, "rb") as handle:
                data = handle.read()
        except OSError:
            raise FetchFailure("下载搜索页失败：读取临时失败")
        return data.decode("utf-8", errors="replace")
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)


