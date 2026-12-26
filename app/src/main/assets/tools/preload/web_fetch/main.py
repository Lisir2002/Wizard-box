#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""web_fetch：在容器内抓取公网网页并提取可读正文（Python3 标准库实现）。

迁移自 AgentToolHost.webFetch 及其依赖的 UrlGuard / ContainerHttp /
WebPageParser / WebPageExtractor / FetchErrorClassifier / WebSearchOptimizer 逻辑：
- 只允许 http/https 公网地址；域名走固定 IP DoH（A/AAAA，失败关闭），curl 通过
  --resolve 固定解析结果；不跟随 curl 自动重定向，逐跳校验 Location，最多 5 跳；
- 固定移动 UA 与 Accept，不提供 Cookie 参数，不透传任何登录态；
- 响应最多读取 480KB（curl 单文件硬上限 2MB），超时/大小限制沿用抓取预算；
- HTML 解析与正文抽取保留标题/作者/发布时间/站点/规范地址/章节/链接与近似
  Markdown 文本；query 抽取按相关性与章节上下文打分，按 max_chars 压缩；
- 抓取失败按状态码与错误文案归类为登录墙、JS 渲染、超时、超大、非文本、编码、
  HTTP 错误或风控，失败页不当作正文。
"""

import datetime
import email.utils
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
USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
)
ACCEPT = "text/html,application/xhtml+xml"

MAX_RESPONSE_BYTES = 480 * 1024
MAX_CURL_FILESIZE = 2 * 1024 * 1024
MAX_REDIRECTS = 5
REDIRECT_CODES = (301, 302, 303, 307, 308)
TOTAL_BUDGET_SEC = 85.0
ATTEMPT_BUDGET_SEC = 42.0
DOH_BUDGET_SEC = 16.0
MAX_ATTEMPTS = 2
RETRY_DELAY_SEC = 0.7

MAX_READABLE_CHARS = 60_000
MAIN_CONTENT_MIN_CHARS = 80

DOH_ENDPOINTS = (
    ("dns.alidns.com", "223.5.5.5", "https://dns.alidns.com/dns-query"),
    ("dns.alidns.com", "223.6.6.6", "https://dns.alidns.com/dns-query"),
    ("doh.pub", "1.12.12.12", "https://doh.pub/dns-query"),
    ("doh.pub", "120.53.53.53", "https://doh.pub/dns-query"),
)

BLOCKED_HOST_SUFFIXES = (".localhost", ".local", ".internal", ".lan", ".home.arpa")
HEADER_NAME = re.compile(r"[A-Za-z0-9-]+")
URL_FORBIDDEN_CHARS = set(' "<>\\^`{|}')

OFFICE_EXTENSIONS = {"doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp"}
CODE_EXTENSIONS = {
    "kt", "java", "js", "ts", "py", "go", "rs", "c", "h", "cpp", "hpp", "css", "scss",
    "html", "xml", "json", "yaml", "yml", "toml", "sh", "sql", "md", "markdown",
}
ARCHIVE_EXTENSIONS = {"zip", "tar", "gz", "tgz", "rar", "7z", "jar", "aar"}
IMAGE_EXTENSIONS = {"png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "ico"}
HTML_EXTENSIONS = {"html", "htm", "xhtml", "shtml"}

DROP_BLOCKS = (
    "script", "style", "noscript", "svg", "template", "nav", "header", "footer", "form",
    "iframe", "aside", "dialog", "button", "select", "textarea", "canvas",
)
DROP_ROLES = ("navigation", "banner", "contentinfo", "complementary", "search", "dialog")
BLOCK_TAGS = "p|div|section|article|ul|ol|tr|td|th|br|blockquote|pre|table|main|figure|figcaption|dl|dt|dd"

DATE_ONLY = re.compile(r"^\d{4}-\d{2}-\d{2}$")
MONTHS = {
    "jan": 1, "feb": 2, "mar": 3, "apr": 4, "may": 5, "jun": 6,
    "jul": 7, "aug": 8, "sep": 9, "oct": 10, "nov": 11, "dec": 12,
}
RFC_LIKE = re.compile(
    r"\b(\d{1,2})\s+([A-Za-z]{3})\s+(\d{4})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?\s*(GMT|UTC|\+0000)?",
    re.IGNORECASE,
)
WORD = re.compile(r"[a-z0-9][a-z0-9_+#.-]*")
CJK_RUN = re.compile(r"[\u4e00-\u9fff]+")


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


class Candidate(object):
    __slots__ = ("text", "index", "heading", "is_heading")

    def __init__(self, text, index, heading, is_heading=False):
        self.text = text
        self.index = index
        self.heading = heading
        self.is_heading = is_heading


# ---------------------------------------------------------------------------
# 基础输入输出
# ---------------------------------------------------------------------------

def read_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        value = json.loads(raw)
        return value if isinstance(value, dict) else {}
    except ValueError:
        return {}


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


def fail(message):
    sys.stderr.write(message + "\n")
    sys.exit(1)


def utf16_len(text):
    return len(text.encode("utf-16-le", errors="surrogatepass")) // 2


def take_utf16(text, limit):
    if limit <= 0:
        return ""
    raw = text.encode("utf-16-le", errors="surrogatepass")
    if len(raw) <= limit * 2:
        return text
    return raw[:limit * 2].decode("utf-16-le", errors="ignore")


def slice_utf16(text, start, end):
    raw = text.encode("utf-16-le", errors="surrogatepass")
    chunk = raw[start * 2:end * 2]
    return chunk.decode("utf-16-le", errors="ignore")


def collapse_ws(text):
    return re.sub(r"\s+", " ", text)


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


def http_once(info, url, headers, addresses, deadline):
    if not curl_available():
        return None, "容器内缺少 curl 且安装失败，无法校验目标地址"
    remaining = deadline - time.monotonic()
    if remaining <= 1:
        return None, "请求超时（单次抓取超过 %d 秒）" % int(ATTEMPT_BUDGET_SEC)
    max_time = max(1, min(25, int(remaining)))
    connect_time = max(1, min(10, max_time))
    resolve_arg = curl_resolve_arg(info, addresses)
    literal_host = parse_literal_host(strip_brackets(info.host)) is not None
    if not literal_host and resolve_arg is None:
        return None, "目标域名缺少解析校验结果"
    temp_dir = tempfile.mkdtemp(prefix="wizard-fetch.")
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


def fetch_public_text(url, headers, deadline):
    header_error = validate_headers(headers)
    if header_error:
        raise FetchFailure(header_error)
    current = parse_http_uri(url)
    if current is None:
        raise FetchFailure("地址不合法")
    if not is_allowed_http_uri(current):
        raise FetchFailure("地址不在允许范围")
    hops = 0
    while True:
        try:
            addresses = resolve_public_addresses(current, deadline)
        except GuardError as exc:
            raise FetchFailure(str(exc))
        response, error = http_once(current, current.url, headers, addresses, deadline)
        if response is None:
            raise FetchFailure(error or "请求失败")
        location = response.location
        if response.status in REDIRECT_CODES and location:
            if hops >= MAX_REDIRECTS:
                raise FetchFailure("重定向次数过多")
            next_url, next_info, next_error = follow_redirect(current.url, location)
            if next_error or next_info is None:
                raise FetchFailure("重定向地址无效")
            if not is_allowed_http_uri(next_info):
                raise FetchFailure("重定向目标不在允许范围")
            current = next_info
            hops += 1
            continue
        if not (200 <= response.status <= 299):
            detail = summarize_http_error_body(response.body)
            suffix = "" if not detail else "：" + detail
            raise FetchFailure("HTTP %d%s" % (response.status, suffix))
        return response.body


def fetch_public_text_retry(url, headers, deadline):
    last = None
    for index in range(MAX_ATTEMPTS):
        remaining = deadline - time.monotonic()
        if remaining <= 0.1:
            raise FetchFailure("请求超时（总时长超过 %d 秒）" % int(TOTAL_BUDGET_SEC))
        try:
            attempt_deadline = min(deadline, time.monotonic() + ATTEMPT_BUDGET_SEC)
            return fetch_public_text(url, headers, attempt_deadline)
        except FetchFailure as exc:
            last = exc
            message = str(exc)
            if index < MAX_ATTEMPTS - 1 and is_retryable(message):
                time.sleep(RETRY_DELAY_SEC * (index + 1))
            else:
                raise
    raise last or FetchFailure("请求失败")


# ---------------------------------------------------------------------------
# 文件类型判定（FileKindDetector 迁移）
# ---------------------------------------------------------------------------

def extension_of(url):
    try:
        path = urlsplit(url.strip()).path
    except ValueError:
        path = ""
    name = path.rsplit("/", 1)[-1].split("?", 1)[0].split("#", 1)[0]
    return name.rsplit(".", 1)[-1].lower()


def last_segment_name(url):
    try:
        path = urlsplit(url.strip()).path
    except ValueError:
        path = ""
    return path.rsplit("/", 1)[-1].split("?", 1)[0].split("#", 1)[0]


def file_kind_of(url, content_type=None):
    """对应 FileKindDetector.kindOf；无 contentType 时把普通页面 URL 视作 HTML。

    Kotlin 版 kindOf(url, null) 因 mime 为空且 CODE_EXTENSIONS 含 html，会把所有
    无扩展名网页归为 OTHER；迁移后为让 web_fetch 能抓取普通页面，扩展名缺失按
    网页处理，明确的 PDF/Office/CSV/Markdown/代码/压缩包/图片仍拒绝。
    """
    ext = extension_of(url)
    name = last_segment_name(url)
    mime = (content_type or "").lower()
    if ext in IMAGE_EXTENSIONS or mime.startswith("image/"):
        return "IMAGE"
    if ext in ARCHIVE_EXTENSIONS or "zip" in mime or "tar" in mime:
        return "ARCHIVE"
    if ext == "pdf" or mime == "application/pdf":
        return "PDF"
    if ext in OFFICE_EXTENSIONS or "officedocument" in mime:
        return "OFFICE"
    if ext == "csv" or mime == "text/csv":
        return "CSV"
    if ext == "md" or ext == "markdown":
        return "MARKDOWN"
    if ext in HTML_EXTENSIONS:
        return "HTML"
    if ext in CODE_EXTENSIONS:
        return "CODE"
    if mime.startswith("text/") or "html" in mime:
        return "HTML"
    if content_type is None and "." not in name:
        return "HTML"
    return "OTHER"


def kind_label(kind):
    return {
        "PDF": "PDF 文档",
        "OFFICE": "Office 文档",
        "CSV": "CSV 表格",
        "MARKDOWN": "Markdown 文件",
        "CODE": "代码文件",
        "ARCHIVE": "压缩包",
        "IMAGE": "图片",
        "HTML": "网页",
        "OTHER": "其他类型文件",
    }.get(kind, "其他类型文件")


# ---------------------------------------------------------------------------
# HTML 实体 / 文本清洗与日期规范化
# ---------------------------------------------------------------------------

NUMERIC_ENTITY = re.compile(r"&#(x?)([0-9a-fA-F]+);")


def decode_entities(value):
    text = (value
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " "))

    def numeric_repl(match):
        radix = 16 if match.group(1) else 10
        try:
            code = int(match.group(2), radix)
        except ValueError:
            return match.group(0)
        if code > 0:
            try:
                return chr(code)
            except ValueError:
                return match.group(0)
        return match.group(0)

    return NUMERIC_ENTITY.sub(numeric_repl, text)


def clean_text(value):
    no_tags = collapse_ws(re.sub(r"<[^>]+>", " ", value)).strip()
    return decode_entities(no_tags)


def parser_clean(value):
    no_tags = re.sub(r"<[^>]+>", " ", value)
    return collapse_ws(decode_entities(clean_text(no_tags))).strip()


def parse_date_only_start(raw):
    value = raw.strip()
    if not DATE_ONLY.match(value):
        return None
    try:
        date = datetime.datetime.strptime(value, "%Y-%m-%d").replace(tzinfo=datetime.timezone.utc)
    except ValueError:
        return None
    return int((date - datetime.datetime(1970, 1, 1, tzinfo=datetime.timezone.utc)).total_seconds() * 1000)


def parse_published_ms(raw):
    value = raw.strip()
    if not value:
        return None
    if DATE_ONLY.match(value):
        return parse_date_only_start(value)
    epoch = datetime.datetime(1970, 1, 1, tzinfo=datetime.timezone.utc)
    # Instant.parse / OffsetDateTime.parse：仅接受带时区的 ISO 时间
    try:
        iso = value
        if iso.endswith("Z") or iso.endswith("z"):
            iso = iso[:-1] + "+00:00"
        if "T" in iso or "t" in iso:
            parsed = datetime.datetime.fromisoformat(iso)
            if parsed.tzinfo is not None:
                return int((parsed.astimezone(datetime.timezone.utc) - epoch).total_seconds() * 1000)
    except (ValueError, OverflowError):
        pass
    # ZonedDateTime RFC_1123
    try:
        parsed = email.utils.parsedate_to_datetime(value)
        if parsed is not None and parsed.tzinfo is not None:
            return int((parsed.astimezone(datetime.timezone.utc) - epoch).total_seconds() * 1000)
    except (TypeError, ValueError, OverflowError):
        pass
    match = RFC_LIKE.search(value)
    if match:
        month = MONTHS.get(match.group(2).lower())
        if month is None:
            return None
        try:
            day = int(match.group(1))
            year = int(match.group(3))
            hour = int(match.group(4))
            minute = int(match.group(5))
            second = int(match.group(6) or "0")
            parsed = datetime.datetime(year, month, day, hour, minute, second, tzinfo=datetime.timezone.utc)
            return int((parsed - epoch).total_seconds() * 1000)
        except (ValueError, OverflowError):
            return None
    for pattern in ("%Y-%m-%d %H:%M:%S", "%Y/%m/%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y/%m/%d %H:%M"):
        try:
            parsed = datetime.datetime.strptime(value, pattern).replace(tzinfo=datetime.timezone.utc)
            return int((parsed - epoch).total_seconds() * 1000)
        except ValueError:
            continue
    try:
        parsed = datetime.date.fromisoformat(value)
        parsed_dt = datetime.datetime(parsed.year, parsed.month, parsed.day, tzinfo=datetime.timezone.utc)
        return int((parsed_dt - epoch).total_seconds() * 1000)
    except ValueError:
        return None


def format_published(raw):
    ms = parse_published_ms(raw)
    if ms is None:
        return take_utf16(raw.strip(), 40)
    try:
        parsed = datetime.datetime(1970, 1, 1, tzinfo=datetime.timezone.utc) + datetime.timedelta(milliseconds=ms)
        return parsed.strftime("%Y-%m-%d")
    except (OverflowError, ValueError):
        return take_utf16(raw.strip(), 40)


# ---------------------------------------------------------------------------
# WebPageParser 迁移
# ---------------------------------------------------------------------------

ATTR_VALUE = re.compile(r'(?:href|content|src)\s*=\s*"([^"]*)"')
TITLE_RE = re.compile(r"<title\b[^>]*>(.*?)</title>", re.DOTALL | re.IGNORECASE)
CANONICAL_LINK_RE = re.compile(r"<link\b[^>]*rel\s*=\s*\"canonical\"[^>]*>", re.IGNORECASE)
HEADING_RE = re.compile(r"<h([1-6])\b[^>]*>(.*?)</h\1>", re.DOTALL | re.IGNORECASE)
LIST_RE = re.compile(r"<(ul|ol)\b[^>]*>(.*?)</\1>", re.DOTALL | re.IGNORECASE)
LIST_ITEM_RE = re.compile(r"<li\b[^>]*>(.*?)</li>", re.DOTALL | re.IGNORECASE)
TABLE_RE = re.compile(r"<table\b[^>]*>(.*?)</table>", re.DOTALL | re.IGNORECASE)
TABLE_ROW_RE = re.compile(r"<tr\b[^>]*>(.*?)</tr>", re.DOTALL | re.IGNORECASE)
TABLE_CELL_RE = re.compile(r"<t[hd]\b[^>]*>(.*?)</t[hd]>", re.DOTALL | re.IGNORECASE)
PRE_RE = re.compile(r"<pre\b[^>]*>(.*?)</pre>", re.DOTALL | re.IGNORECASE)
CODE_RE = re.compile(r"<code\b[^>]*>(.*?)</code>", re.DOTALL | re.IGNORECASE)
QUOTE_RE = re.compile(r"<blockquote\b[^>]*>(.*?)</blockquote>", re.DOTALL | re.IGNORECASE)
JSONLD_RE = re.compile(
    r'<script\b[^>]*type\s*=\s*"application/ld\+json"[^>]*>(.*?)</script>',
    re.DOTALL | re.IGNORECASE,
)
LINK_RE = re.compile(r'<a\b[^>]*href\s*=\s*"([^"]*)"[^>]*>(.*?)</a>', re.DOTALL | re.IGNORECASE)


def extract_title(html):
    match = TITLE_RE.search(html)
    if not match:
        return ""
    return parser_clean(match.group(1))


def meta_content(html, name):
    pattern = re.compile(
        r'<meta\b[^>]*(?:name|property)\s*=\s*"%s"[^>]*>' % re.escape(name),
        re.IGNORECASE,
    )
    tag = pattern.search(html)
    if not tag:
        return None
    attr = ATTR_VALUE.search(tag.group(0))
    if not attr:
        return None
    value = attr.group(1)
    if not value.strip():
        return None
    return parser_clean(value)


def absolute_href(href, base_url):
    trimmed = href.strip()
    if not trimmed or trimmed.startswith("#"):
        return ""
    if trimmed.startswith("http://") or trimmed.startswith("https://"):
        return trimmed
    base = base_url or ""
    if not base:
        return trimmed
    try:
        return urljoin(base, trimmed)
    except ValueError:
        return trimmed


def canonical_link(html):
    match = CANONICAL_LINK_RE.search(html)
    if not match:
        return ""
    attr = ATTR_VALUE.search(match.group(0))
    if not attr:
        return ""
    return absolute_href(attr.group(1), None)


def extract_headings(html):
    result = []
    for match in HEADING_RE.finditer(html):
        try:
            level = int(match.group(1))
        except ValueError:
            level = 1
        text = parser_clean(match.group(2))
        if text.strip():
            result.append({"level": level, "text": text})
    return result


def extract_lists(html):
    lists = []
    for match in LIST_RE.finditer(html):
        items = [parser_clean(item.group(1)) for item in LIST_ITEM_RE.finditer(match.group(2))]
        items = [item for item in items if item.strip()]
        if items:
            lists.append(items)
    return lists


def extract_tables(html):
    tables = []
    for match in TABLE_RE.finditer(html):
        rows = []
        for row_match in TABLE_ROW_RE.finditer(match.group(1)):
            cells = [parser_clean(cell.group(1)) for cell in TABLE_CELL_RE.finditer(row_match.group(1))]
            if cells:
                rows.append(cells)
        if rows:
            tables.append(rows)
    return tables


def extract_code_blocks(html):
    blocks = []
    for match in PRE_RE.finditer(html):
        text = parser_clean(match.group(1))
        if text.strip():
            blocks.append(text)
    for match in CODE_RE.finditer(html):
        text = parser_clean(match.group(1))
        if text.strip() and all(text not in block for block in blocks):
            blocks.append(text)
    return blocks


def extract_quotes(html):
    return [parser_clean(m.group(1)) for m in QUOTE_RE.finditer(html) if parser_clean(m.group(1)).strip()]


def extract_json_ld(html):
    return [m.group(1).strip() for m in JSONLD_RE.finditer(html) if m.group(1).strip()]


def extract_links(html, base_url):
    links = []
    seen = set()
    for match in LINK_RE.finditer(html):
        href = absolute_href(match.group(1), base_url)
        text = parser_clean(match.group(2))
        if href.strip() and href not in seen:
            seen.add(href)
            links.append({"href": href, "text": text})
    return links


def parse_page(html, base_url, fetched_at_ms=0):
    if not html.strip():
        return {
            "final_url": base_url,
            "canonical_url": "",
            "title": "",
            "author": "",
            "published": "",
            "site": "",
            "headings": [],
            "lists": [],
            "tables": [],
            "code_blocks": [],
            "quotes": [],
            "json_ld": [],
            "links": [],
            "text": "",
            "fetched_at_ms": fetched_at_ms,
        }
    canonical = meta_content(html, "canonical") or canonical_link(html)
    author = meta_content(html, "author") or meta_content(html, "article:author") or ""
    published = meta_content(html, "article:published_time") or meta_content(html, "date") or ""
    return {
        "final_url": base_url,
        "canonical_url": canonical,
        "title": extract_title(html),
        "author": author,
        "published": published,
        "site": meta_content(html, "og:site_name") or "",
        "headings": extract_headings(html),
        "lists": extract_lists(html),
        "tables": extract_tables(html),
        "code_blocks": extract_code_blocks(html),
        "quotes": extract_quotes(html),
        "json_ld": extract_json_ld(html),
        "links": extract_links(html, base_url),
        "text": readable_text(html),
        "fetched_at_ms": fetched_at_ms,
    }


# ---------------------------------------------------------------------------
# WebPageExtractor 迁移
# ---------------------------------------------------------------------------

MAIN_CONTENT_RE = re.compile(r"<(article|main)\b[^>]*>(.*?)</\1\s*>", re.DOTALL | re.IGNORECASE)
SCRIPT_STYLE_NOSCRIPT_RE = re.compile(r"<(script|style|noscript)[^>]*>.*?</\1\s*>", re.DOTALL | re.IGNORECASE)
HTML_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)
TABLE_CONVERT_RE = re.compile(r"<table\b[^>]*>(.*?)</table\s*>", re.DOTALL | re.IGNORECASE)
TR_CONVERT_RE = re.compile(r"<tr\b[^>]*>(.*?)</tr\s*>", re.DOTALL | re.IGNORECASE)
CELL_CONVERT_RE = re.compile(r"<t[hd]\b[^>]*>(.*?)</t[hd]\s*>", re.DOTALL | re.IGNORECASE)
PRE_CONVERT_RE = re.compile(r"<pre\b[^>]*>(.*?)</pre\s*>", re.DOTALL | re.IGNORECASE)
BR_RE = re.compile(r"<br\s*/?>", re.IGNORECASE)
TAG_RE = re.compile(r"<[^>]+>")
DROP_ROLE_RES = [
    re.compile(
        r"<([a-z0-9]+)\b[^>]*role\s*=\s*[\"']%s[\"'][^>]*>.*?</\1\s*>" % role,
        re.DOTALL | re.IGNORECASE,
    )
    for role in DROP_ROLES
]
HIDDEN_RE = re.compile(
    r"<([a-z0-9]+)\b[^>]*(?:\shidden(?:\s|>|=)|aria-hidden\s*=\s*[\"']true[\"'])[^>]*>.*?</\1\s*>",
    re.DOTALL | re.IGNORECASE,
)
BLOCK_TAG_RE = re.compile(r"</?(?:%s)\b[^>]*>" % BLOCK_TAGS, re.IGNORECASE)
BLOCKQUOTE_OPEN_RE = re.compile(r"<blockquote\b[^>]*>", re.IGNORECASE)
BLOCKQUOTE_CLOSE_RE = re.compile(r"</blockquote\s*>", re.IGNORECASE)
H_OPEN_RE = re.compile(r"<h([1-6])\b[^>]*>", re.IGNORECASE)
H_CLOSE_RE = re.compile(r"</h[1-6]\s*>", re.IGNORECASE)
LI_OPEN_RE = re.compile(r"<li\b[^>]*>", re.IGNORECASE)
INLINE_WS_RE = re.compile(r"[\t\x0b\f ]+")


def select_main_content(html):
    matches = list(MAIN_CONTENT_RE.finditer(html))
    if not matches:
        return html

    def visible_text(match):
        value = SCRIPT_STYLE_NOSCRIPT_RE.sub(" ", match.group(2))
        value = TAG_RE.sub(" ", value)
        return collapse_ws(value).strip()

    best = matches[0]
    best_len = len(visible_text(best))
    for match in matches[1:]:
        length = len(visible_text(match))
        if length > best_len:
            best = match
            best_len = length
    if best_len >= MAIN_CONTENT_MIN_CHARS:
        return best.group(2)
    return html


def convert_code_blocks(html):
    def repl(match):
        raw = BR_RE.sub("\n", match.group(1))
        raw = TAG_RE.sub("", raw)
        code = decode_entities(raw).strip("\n\r")
        if not code.strip():
            return "\n"
        return "\n\n```\n%s\n```\n\n" % code

    return PRE_CONVERT_RE.sub(repl, html)


def convert_tables(html):
    def table_repl(table_match):
        rows = []
        for row_match in TR_CONVERT_RE.finditer(table_match.group(1)):
            cells = []
            for cell_match in CELL_CONVERT_RE.finditer(row_match.group(1)):
                inner = TAG_RE.sub(" ", cell_match.group(1))
                cell = collapse_ws(decode_entities(inner)).strip().replace("|", "\\|")
                cells.append(cell)
            if any(cell.strip() for cell in cells):
                rows.append(cells)
        if not rows:
            return "\n"
        width = max(len(row) for row in rows)
        lines = []
        for index, cells in enumerate(rows):
            padded = cells + [""] * (width - len(cells))
            row_line = "| " + " | ".join(padded) + " |"
            if index == 0:
                lines.append(row_line)
                lines.append("| " + " | ".join(["---"] * width) + " |")
            else:
                lines.append(row_line)
        return "\n\n" + "\n".join(lines) + "\n\n"

    return TABLE_CONVERT_RE.sub(table_repl, html)


def readable_text(html):
    if not html.strip():
        return ""
    text = select_main_content(html)
    text = HTML_COMMENT_RE.sub(" ", text)
    for tag in DROP_BLOCKS:
        pattern = re.compile(r"<%s\b[^>]*>.*?</%s\s*>" % (tag, tag), re.DOTALL | re.IGNORECASE)
        text = pattern.sub("\n", text)
    for pattern in DROP_ROLE_RES:
        text = pattern.sub("\n", text)
    text = HIDDEN_RE.sub("\n", text)
    text = convert_tables(text)
    text = convert_code_blocks(text)
    text = BLOCKQUOTE_OPEN_RE.sub("\n> ", text)
    text = BLOCKQUOTE_CLOSE_RE.sub("\n\n", text)
    text = H_OPEN_RE.sub(lambda m: "\n\n" + "#" * max(1, min(6, int(m.group(1)))) + " ", text)
    text = H_CLOSE_RE.sub("\n\n", text)
    text = LI_OPEN_RE.sub("\n- ", text)
    text = BR_RE.sub("\n", text)
    text = BLOCK_TAG_RE.sub("\n", text)
    text = TAG_RE.sub(" ", text)
    text = decode_entities(text)

    lines = []
    in_fence = False
    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    for raw_line in normalized.split("\n"):
        trimmed = raw_line.strip()
        if trimmed.startswith("```"):
            in_fence = not in_fence
            if lines and lines[-1] != "":
                lines.append("")
            lines.append("```")
            continue
        if in_fence:
            lines.append(raw_line.rstrip())
            continue
        cleaned = INLINE_WS_RE.sub(" ", raw_line).strip()
        if cleaned == "":
            if lines and lines[-1] != "":
                lines.append("")
        else:
            lines.append(cleaned)
    while lines and lines[-1] == "":
        lines.pop()
    return take_utf16("\n".join(lines), MAX_READABLE_CHARS).strip()


def query_terms(query):
    lower = query.lower()
    terms = []
    seen = set()

    def add(term):
        if term not in seen:
            seen.add(term)
            terms.append(term)

    for match in WORD.finditer(lower):
        value = match.group(0).strip(".-")
        if len(value) >= 2:
            add(value)
    for match in CJK_RUN.finditer(lower):
        text = match.group(0)
        if len(text) == 1:
            add(text)
        else:
            for index in range(len(text) - 1):
                add(text[index:index + 2])
    return terms


def split_long_paragraph(text):
    sentences = [part.strip() for part in re.split(r"(?<=[。！？!?；;])|\.\s+", text)]
    sentences = [part for part in sentences if part]
    if not sentences:
        return [text[:280]]
    chunks = []
    current = ""
    for sentence in sentences:
        if current and len(current) + len(sentence) > 240:
            chunks.append(current)
            current = ""
        if len(sentence) > 280:
            if current:
                chunks.append(current)
                current = ""
            for start in range(0, len(sentence), 280):
                chunks.append(sentence[start:start + 280])
        else:
            current += sentence
    if current:
        chunks.append(current)
    return chunks


BOILERPLATE_CN = re.compile(r"^(首页|登录|注册|分享|收藏|点赞|评论|上一篇|下一篇|相关阅读|返回顶部|扫码|关注我们|版权所有)")
BOILERPLATE_EN = re.compile(r"^(cookie|accept all|subscribe|sign in|log in|skip to content|back to top)\b")


def looks_like_boilerplate(line):
    value = line.strip().lower()
    if len(value) > 24:
        return False
    return bool(BOILERPLATE_CN.search(value) or BOILERPLATE_EN.search(value))


def extract_passages(html, query, max_passages=2, max_chars=700):
    text = readable_text(html)
    if not text.strip():
        return ""
    candidates = []
    heading = ""
    paragraph_index = 0
    in_fence = False
    for raw_line in text.split("\n"):
        line = raw_line.rstrip()
        trimmed = line.strip()
        if trimmed.startswith("```"):
            in_fence = not in_fence
            continue
        if in_fence:
            if len(trimmed) >= 12:
                candidates.append(Candidate(trimmed, paragraph_index, heading))
                paragraph_index += 1
            continue
        if not trimmed:
            continue
        if trimmed.startswith("#"):
            value = trimmed.lstrip("#").strip()
            if value:
                heading = value[:80]
                if len(value) >= 4:
                    candidates.append(Candidate(value, paragraph_index, heading, True))
                    paragraph_index += 1
            continue
        cleaned = trimmed
        if cleaned.startswith("- "):
            cleaned = cleaned[2:]
        if cleaned.startswith("> "):
            cleaned = cleaned[2:]
        cleaned = cleaned.strip()
        if len(cleaned) < 12:
            continue
        if looks_like_boilerplate(cleaned):
            continue
        chunks = [cleaned] if len(cleaned) <= 280 else split_long_paragraph(cleaned)
        for chunk in chunks:
            if len(chunk) >= 12:
                candidates.append(Candidate(chunk, paragraph_index, heading))
                paragraph_index += 1

    unique = []
    seen = set()
    for candidate in candidates:
        if candidate.is_heading and len(candidate.text) < 8:
            continue
        key = candidate.text[:80]
        if key in seen:
            continue
        seen.add(key)
        unique.append(candidate)
    if not unique:
        return ""

    terms = query_terms(query)
    normalized_query = collapse_ws(query).strip().lower()
    scored = []
    for candidate in unique:
        lower = candidate.text.lower()
        heading_lower = candidate.heading.lower()
        hits = sum(1 for term in terms if term in lower)
        coverage = 0.0 if not terms else float(hits) / float(len(terms))
        heading_hits = sum(1 for term in terms if term in heading_lower)
        phrase_bonus = 1.2 if (len(normalized_query) >= 2 and normalized_query in lower) else 0.0
        heading_bonus = heading_hits * 0.25
        position_bonus = 0.15 / (1.0 + candidate.index / 25.0)
        score = hits + coverage * 2.0 + phrase_bonus + heading_bonus + position_bonus
        third = hits + heading_hits + (1 if phrase_bonus > 0 else 0)
        scored.append((candidate, score, third))
    matched = [item for item in scored if item[2] > 0]
    matched.sort(key=lambda item: (-item[1], item[0].index))
    fallback = sorted(unique, key=lambda item: item.index)
    matched_ids = set(id(item[0]) for item in matched)
    pool_raw = [item[0] for item in matched] + [item for item in fallback if id(item) not in matched_ids]
    pool = []
    pool_seen = set()
    for item in pool_raw:
        if item.is_heading:
            continue
        key = item.text[:80]
        if key in pool_seen:
            continue
        pool_seen.add(key)
        pool.append(item)
    if not pool:
        return ""
    top = sorted(pool[:max(1, max_passages)], key=lambda item: item.index)
    result = ""
    for item in top:
        context = "【%s】" % item.heading if (item.heading.strip() and len(item.heading) <= 40) else ""
        passage = context + item.text
        addition = passage if not result else " … " + passage
        if len(result) + len(addition) <= max_chars:
            result += addition
        else:
            remaining = max_chars - len(result)
            if remaining > 50:
                result += ("" if not result else " … ") + passage[:remaining - 4]
            break
    return result.strip()


# ---------------------------------------------------------------------------
# FetchErrorClassifier 与主流程
# ---------------------------------------------------------------------------

def error_contains(text, *needles):
    return any(needle in text for needle in needles)


def classify_fetch_error(status=None, message=None, body_hint=None):
    text = ((message or "") + " " + (body_hint or "")).lower()
    if error_contains(text, "timeout", "timed out", "超时", "连接超时"):
        return "TIMEOUT"
    if error_contains(text, "超大", "体积过大", "too large", "oversized", "max-filesize"):
        return "OVERSIZED"
    if error_contains(text, "binary", "二进制", "非文本", "image", "archive", "压缩包"):
        return "NON_TEXT"
    if error_contains(text, "编码", "charset", "decode", "解码", "corrupt"):
        return "ENCODING_CORRUPT"
    if error_contains(text, "login", "sign in", "登录", "付费", "paywall", "subscription", "订阅"):
        return "LOGIN_PAYWALL"
    if error_contains(text, "401", "unauthorized", "未授权"):
        return "LOGIN_PAYWALL"
    if error_contains(text, "403", "forbidden", "blocked", "风控", "访问被拒绝", "captcha", "验证"):
        return "BLOCKED"
    if status is not None and 400 <= status <= 599:
        return "HTTP_ERROR"
    return "UNKNOWN"


def describe_fetch_error(code):
    return {
        "LOGIN_PAYWALL": "目标页面需要登录或付费才能查看，公开抓取无法取得正文",
        "JS_RENDER": "页面由脚本动态渲染，静态 HTML 中没有可读正文",
        "TIMEOUT": "连接或响应超时，可稍后重试",
        "OVERSIZED": "页面体积超过抓取上限",
        "NON_TEXT": "目标不是可读文本网页，应走文件下载与文档提取链路",
        "ENCODING_CORRUPT": "页面编码损坏或无法解码",
        "HTTP_ERROR": "上游返回 HTTP 错误状态码",
        "BLOCKED": "请求被站点访问策略或风控拦截",
        "UNKNOWN": "抓取失败，原因未能归类",
    }.get(code, "抓取失败，原因未能归类")


def looks_like_js_render(html, readable):
    if len(readable) >= 200:
        return False
    script_count = len(re.findall(r"<script\b", html, re.IGNORECASE))
    return script_count >= 3 and len(readable) < 80


def search_failure_code(text):
    lower = text.lower()
    if not lower.strip():
        return "UNKNOWN"
    if error_contains(
        lower, "rate limit", "secondary rate", "too many requests", "abuse detection",
        "api limit", "http 429", "429", "限流", "请求过于频繁",
    ):
        return "RATE_LIMITED"
    if error_contains(
        lower, "bad credentials", "requires authentication", "authentication required",
        "not authenticated", "http 401", "401", "未授权", "需要登录",
    ):
        return "AUTH_REQUIRED"
    if error_contains(
        lower, "high risk", "considered high risk", "content_filter", "content filter",
        "rejected because", "request was rejected", "access denied", "blocked by",
        "forbidden", "http 403", "captcha", "风控", "访问被拒绝",
    ):
        return "BLOCKED_BY_FILTER"
    if error_contains(
        lower, "timeout", "timed out", "connection", "connect", "resolve", "unknownhost",
        "network", "ssl", "http 5", "http 50", "http 502", "http 503", "http 504",
        "超时", "连接失败",
    ):
        return "NETWORK_ERROR"
    if error_contains(
        lower, "解析", "parse", "没有返回内嵌", "缺少", "不是有效 json", "结构异常", "invalid json",
    ):
        return "PARSE_ERROR"
    if error_contains(lower, "没有找到", "no results", "empty result", "0 条", "未找到"):
        return "EMPTY_RESULT"
    return "UNKNOWN"


def is_retryable(message):
    if not message or not message.strip():
        return True
    lower = message.lower()
    if error_contains(
        lower, "high risk", "content_filter", "rejected because",
        "http 401", "http 403", "http 404",
    ):
        return False
    code = search_failure_code(message)
    return code == "NETWORK_ERROR" or "429" in lower or "rate limit" in lower


def build_page_header(url, page, total_chars):
    parts = ["网页：" + url]
    if page.get("title", "").strip():
        parts.append("标题：" + page["title"])
    if page.get("author", "").strip():
        parts.append("作者：" + page["author"])
    if page.get("published", "").strip():
        parts.append("发布时间：" + format_published(page["published"]))
    if page.get("site", "").strip():
        parts.append("站点：" + page["site"])
    if page.get("canonical_url", "").strip():
        parts.append("规范地址：" + page["canonical_url"])
    headings = page.get("headings") or []
    if headings:
        outline_items = []
        for heading in headings[:8]:
            level = max(1, min(6, int(heading.get("level", 1))))
            text = collapse_ws(heading.get("text", ""))
            outline_items.append("#" * level + " " + take_utf16(text, 48))
        outline = " / ".join(outline_items)
        line = "章节：" + outline
        if len(headings) > 8:
            line += " …（共 %d 段）" % len(headings)
        parts.append(line)
    links = page.get("links") or []
    if links:
        parts.append("正文链接：%d 条" % len(links))
    parts.append("正文共 %d 字符" % total_chars)
    return "\n".join(parts)


def main():
    args = read_args()
    raw_url = opt_string(args.get("url"))
    raw_query = opt_string(args.get("query"))
    offset = opt_int(args.get("offset", 0), 0)
    max_chars = opt_int(args.get("max_chars", 4000), 4000)

    cleaned = raw_url.strip()
    if not cleaned:
        fail("url 不能为空")
    info = parse_http_uri(cleaned)
    if info is None:
        fail("地址不合法：" + raw_url)
    if not is_allowed_http_uri(info):
        fail("不允许访问本机或内网地址：" + (info.host or raw_url))
    limit = max(500, min(12000, max_chars))
    start = max(0, offset)

    kind = file_kind_of(cleaned, None)
    if kind != "HTML":
        fail(
            "目标是%s，不是可直接解析的网页；请先用 download_file 保存到工作区，"
            "再走 attachment_extract / read_file 等既有文档提取链路读取，不要在 fetch 内重写解析。"
            % kind_label(kind)
        )

    headers = {"User-Agent": USER_AGENT, "Accept": ACCEPT}
    deadline = time.monotonic() + TOTAL_BUDGET_SEC
    try:
        html = fetch_public_text_retry(cleaned, headers, deadline)
    except Exception as error:
        message = str(error) or "未知原因"
        match = re.search(r"HTTP\s+(\d+)", message)
        status = int(match.group(1)) if match else None
        classified = classify_fetch_error(status, message)
        fail("网页抓取失败：" + describe_fetch_error(classified) + "（" + message + "）")

    if "\x00" in html:
        fail("目标地址返回的内容不是可读文本网页，无法提取正文。")
    page = parse_page(html, cleaned)
    readable = page.get("text", "")
    if not readable.strip():
        if looks_like_js_render(html, readable):
            fail(describe_fetch_error("JS_RENDER"))
        fail("网页没有提取到可读正文（可能需要登录、由脚本动态渲染或禁止抓取）。")

    total_chars = utf16_len(readable)
    focus = collapse_ws(raw_query).strip()
    if focus:
        passages = max(3, min(8, limit // 600))
        excerpt = extract_passages(html, focus, max_passages=passages, max_chars=limit)
        if excerpt.strip():
            sys.stdout.write(
                build_page_header(cleaned, page, total_chars) +
                "\n相关片段（按问题提取，最多 %d 段）：\n\n" % passages +
                excerpt +
                "\n\n提示：需要读全文时去掉 query，再按 offset 分页读取。\n"
            )
            return

    if start >= total_chars:
        sys.stdout.write("offset=%d 已超出正文长度（共 %d 字符）。\n" % (start, total_chars))
        return
    end = min(start + limit, total_chars)
    chunk = slice_utf16(readable, start, end)
    remaining = total_chars - end
    header = build_page_header(cleaned, page, total_chars) + \
        "\n正文位置：%d-%d / %d 字符" % (start, end, total_chars)
    if remaining > 0:
        header += "（还有 %d 字符，继续读取请传 offset=%d）" % (remaining, end)
    sys.stdout.write(header + "\n\n" + chunk + "\n")


if __name__ == "__main__":
    main()