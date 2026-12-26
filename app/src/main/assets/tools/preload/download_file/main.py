#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""download_file：在容器内用 curl 下载公网 http/https 资源到 /root 下的文件，仅用 Python3 标准库。

安全不变量（迁移自原 Kotlin UrlGuard / ContainerFiles / AgentToolHost.downloadFile）：
- 只允许 http/https；拒绝 localhost 及局域网后缀，拒绝回环、私网、链路本地、CGNAT、
  文档/保留段、组播、唯一本地 IPv6、IPv4 映射内网地址；
- 域名走固定 IP 的 DoH（A/AAAA），失败关闭，不退回系统 DNS；curl 用 --resolve 固定解析结果；
- 重定向逐跳校验 Location 的协议与地址，最多 5 跳；
- 目标路径只能位于工作目录 /root 下，默认不覆盖已有文件，overwrite=true 才覆盖；
- 单文件最大 50MB，超时预算内完成，临时目录在结束后清理。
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
import uuid
from urllib.parse import quote_plus, urljoin, urlsplit

CURL = "/usr/bin/curl"
HOME = (os.environ.get("WMB_WORK_HOME") or "/root").rstrip("/") or "/"

DOWNLOAD_MAX_BYTES = 50 * 1024 * 1024
MAX_REDIRECTS = 5
REDIRECT_CODES = (301, 302, 303, 307, 308)
TOTAL_BUDGET_SEC = 88.0
DOH_BUDGET_SEC = 18.0
USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
)

DOH_ENDPOINTS = (
    ("dns.alidns.com", "223.5.5.5", "https://dns.alidns.com/dns-query"),
    ("dns.alidns.com", "223.6.6.6", "https://dns.alidns.com/dns-query"),
    ("doh.pub", "1.12.12.12", "https://doh.pub/dns-query"),
    ("doh.pub", "120.53.53.53", "https://doh.pub/dns-query"),
)

BLOCKED_HOST_SUFFIXES = (".localhost", ".local", ".internal", ".lan", ".home.arpa")
URL_FORBIDDEN_CHARS = set(' "<>\\^`{|}')


class GuardError(Exception):
    pass


class URLInfo(object):
    def __init__(self, url, scheme, host, port):
        self.url = url
        self.scheme = scheme
        self.host = host
        self.port = port


class DownloadResponse(object):
    def __init__(self, status, location):
        self.status = status
        self.location = location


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
# 工作目录路径约束（ContainerFiles.resolveWorkPath）
# ---------------------------------------------------------------------------

def normalize_work_path(raw):
    if any(ch in raw for ch in ("\u0000", "\n", "\r")):
        return None
    absolute = raw.startswith("/")
    combined = raw if absolute else HOME + "/" + raw
    parts = []
    for segment in combined.split("/"):
        if segment == "" or segment == ".":
            continue
        if segment == "..":
            if parts:
                parts.pop()
            else:
                return None
        else:
            parts.append(segment)
    return "/" + "/".join(parts)


def resolve_work_path(raw):
    trimmed = raw.strip()
    if not trimmed:
        return None
    normalized = normalize_work_path(trimmed)
    if normalized is None:
        return None
    if HOME == "/":
        return normalized
    if normalized != HOME and not normalized.startswith(HOME + "/"):
        return None
    return normalized


def display_work_path(path):
    if path == HOME:
        return "/root"
    if HOME == "/":
        return path.lstrip("/")
    if path.startswith(HOME + "/"):
        return path[len(HOME) + 1:]
    return path


def format_bytes(size):
    if size >= 1024 * 1024:
        return "%.1f MB" % (size / (1024.0 * 1024.0))
    if size >= 1024:
        return "%.1f KB" % (size / 1024.0)
    return "%d B" % size


# ---------------------------------------------------------------------------
# DoH 与 curl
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


def download_once(info, url, addresses, deadline, body_file, header_file):
    """单次下载尝试（不跟随重定向）；成功返回 DownloadResponse，失败返回错误说明。"""
    if not curl_available():
        return None, "容器内缺少 curl 且安装失败，无法下载文件"
    remaining = deadline - time.monotonic()
    if remaining <= 1:
        return None, "请求超时（总时长超过 %d 秒）" % int(TOTAL_BUDGET_SEC)
    max_time = max(1, min(60, int(remaining)))
    connect_time = max(1, min(10, max_time))
    resolve_arg = curl_resolve_arg(info, addresses)
    argv = [
        CURL, "-sS",
        "--connect-timeout", str(connect_time),
        "--max-time", str(max_time),
        "--proto", "=http,https",
        "--max-redirs", "0",
        "--max-filesize", str(DOWNLOAD_MAX_BYTES),
        "--noproxy", "*",
        "--globoff",
    ]
    if resolve_arg is not None:
        argv += ["--resolve", resolve_arg]
    argv += [
        "-A", USER_AGENT,
        "-o", body_file,
        "-D", header_file,
        "-w", "%{http_code}",
        "--", url,
    ]
    for stale in (body_file, header_file):
        try:
            os.remove(stale)
        except OSError:
            pass
    try:
        proc = subprocess.run(
            argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            timeout=max_time + 3)
    except subprocess.TimeoutExpired:
        return None, "curl 超时（%d 秒）" % max_time
    except OSError:
        return None, "容器内缺少 curl 且安装失败，无法下载文件"
    if proc.returncode != 0:
        detail = proc.stderr.decode("utf-8", errors="replace").strip()[:500]
        return None, detail or ("curl 退出码 %d" % proc.returncode)
    stdout_text = proc.stdout.decode("utf-8", errors="replace")
    lines = [line.strip() for line in stdout_text.replace("\r\n", "\n").split("\n") if line.strip()]
    if not lines:
        return None, "容器没有返回 HTTP 状态码"
    try:
        status = int(lines[-1], 10)
    except ValueError:
        return None, "无法解析 HTTP 状态码"
    location = None
    header_text = ""
    try:
        with open(header_file, "rb") as handle:
            header_text = handle.read().decode("utf-8", errors="replace")
    except OSError:
        pass
    for line in header_text.splitlines():
        match = re.match(r"^\s*[Ll][Oo][Cc][Aa][Tt][Ii][Oo][Nn]:\s*(.*)$", line)
        if match:
            loc = match.group(1).replace("\r", "").strip()
            location = loc if loc else None
    return DownloadResponse(status, location), ""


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
    return joined, parse_http_uri(joined), None


def main():
    args = read_args()
    raw_url = args.get("url") if isinstance(args.get("url"), str) else ""
    raw_path = args.get("path") if isinstance(args.get("path"), str) else ""
    raw_overwrite = args.get("overwrite")
    overwrite = raw_overwrite if isinstance(raw_overwrite, bool) else False

    cleaned_url = raw_url.strip()
    initial = parse_http_uri(cleaned_url)
    if initial is None:
        abort("下载地址不合法：%s" % raw_url)
    if not is_allowed_http_uri(initial):
        abort("不允许访问本机或内网地址：%s" % (initial.host or raw_url))

    cleaned_path = raw_path.strip()
    if not cleaned_path:
        abort("保存路径不能为空")
    dest = resolve_work_path(cleaned_path)
    if dest is None:
        abort("路径不合法：%s，只能保存到容器工作目录 /root 下。" % cleaned_path)
    if dest == HOME:
        abort("保存路径不能是 /root 本身")
    if os.path.isdir(dest) and not os.path.islink(dest):
        abort("保存路径是目录，不能作为文件保存：" + display_work_path(dest))
    if os.path.lexists(dest) and not overwrite:
        abort("目标文件已存在：%s；如需覆盖请传 overwrite=true。" % display_work_path(dest))

    parent = dest.rsplit("/", 1)[0] or "/"
    home_real = os.path.realpath(HOME)
    parent_real = os.path.realpath(parent)
    if parent_real != home_real and not parent_real.startswith(home_real + os.sep):
        abort("路径不合法：%s，只能保存到容器工作目录 /root 下。" % cleaned_path)

    deadline = time.monotonic() + TOTAL_BUDGET_SEC
    temp_dir = tempfile.mkdtemp(prefix="wizard-dl-")
    body_file = os.path.join(temp_dir, "body")
    header_file = os.path.join(temp_dir, "headers")
    try:
        current_url = cleaned_url
        info = initial
        hops = 0
        final_status = 0
        while True:
            try:
                addresses = resolve_public_addresses(info, deadline)
            except GuardError as exc:
                abort("下载失败：%s" % exc)
            response, error = download_once(info, current_url, addresses, deadline, body_file, header_file)
            if response is None:
                abort("下载失败：%s" % (error or "未知原因"))
            status = response.status
            final_status = status
            if 200 <= status <= 299:
                break
            if status in REDIRECT_CODES:
                if hops >= MAX_REDIRECTS:
                    abort("下载失败：重定向次数过多")
                if not response.location:
                    abort("下载失败：HTTP %d 没有 Location 响应头" % status)
                next_url, next_info, next_error = follow_redirect(current_url, response.location)
                if next_error:
                    abort("下载失败：%s" % next_error)
                if next_info is None or not is_allowed_http_uri(next_info):
                    host = ""
                    if next_url:
                        try:
                            host = urlsplit(next_url).hostname or ""
                        except ValueError:
                            host = ""
                    abort("下载失败：重定向目标不在允许范围（%s）" % (host or "无效地址"))
                current_url = next_url
                info = next_info
                hops += 1
                continue
            abort("下载失败：HTTP %d" % status)

        if not os.path.isfile(body_file):
            abort("保存下载文件失败：容器没有生成下载文件")
        try:
            os.makedirs(parent, exist_ok=True)
        except OSError as exc:
            abort("保存下载文件失败：%s" % (exc.strerror or str(exc)))
        # 再次确认父目录没有在下载过程中被替换为指向工作区外的符号链接
        parent_real = os.path.realpath(parent)
        if parent_real != home_real and not parent_real.startswith(home_real + os.sep):
            abort("保存下载文件失败：目标目录不在工作区范围内")
        if not overwrite and os.path.lexists(dest):
            abort("保存下载文件失败：目标文件已存在：" + display_work_path(dest))

        tmp_dest = dest + ".wizard-tmp-" + uuid.uuid4().hex[:12]
        try:
            with open(body_file, "rb") as source, open(tmp_dest, "wb") as target:
                shutil.copyfileobj(source, target)
            os.replace(tmp_dest, dest)
            try:
                os.remove(body_file)
            except OSError:
                pass
        except OSError as exc:
            try:
                if os.path.lexists(tmp_dest):
                    os.remove(tmp_dest)
            except OSError:
                pass
            abort("保存下载文件失败：%s" % (exc.strerror or str(exc)))

        try:
            size = os.path.getsize(dest)
        except OSError:
            size = 0
        redirect_note = ("\n最终地址：" + current_url) if hops > 0 else ""
        sys.stdout.write(
            "已在容器内下载文件：%s（HTTP %d，%s）%s\n"
            % (display_work_path(dest), final_status, format_bytes(size), redirect_note)
        )
    except SystemExit:
        raise
    except Exception as exc:
        abort("下载失败：%s" % (str(exc) or "未知原因"))
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)


if __name__ == "__main__":
    main()