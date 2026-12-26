#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""容器侧 GitHub 登录态守卫（只读宿主落盘的 0600 网景 Cookie 文件 + 非敏感状态文件）。

- Cookie 文件：/root/.cache/wizard-web/github.cookies（网景格式，宿主 0600 落盘）；
  内容只在 curl `--cookie/--cookie-jar` 参数文件中流转，不进入命令行内容、输出或日志。
- 状态文件：/root/.cache/wizard-web/github.status，仅保存非敏感状态文本：
  `logged_in` 或 `expired:<原因>`；宿主在登录成功、验证失效、退出登录时维护，
  容器在 401/403/登录页时写入 expired 状态以失败关闭。
"""

import os
import time

from search_support import WebLoginRequirement, login_artifact, login_output

SITE_ID = "github"
SITE_NAME = "GitHub"
COOKIE_FILE = "/root/.cache/wizard-web/github.cookies"
STATUS_FILE = "/root/.cache/wizard-web/github.status"
SESSION_COOKIE_NAMES = ("user_session", "__Host-user_session_same_site")
ACTION = "代码搜索"


def _safe_write_status(text):
    try:
        directory = os.path.dirname(STATUS_FILE)
        os.makedirs(directory, exist_ok=True)
        try:
            os.chmod(directory, 0o700)
        except OSError:
            pass
        tmp = STATUS_FILE + ".tmp.%d" % os.getpid()
        with open(tmp, "w", encoding="utf-8") as handle:
            handle.write(text)
        try:
            os.chmod(tmp, 0o600)
        except OSError:
            pass
        os.replace(tmp, STATUS_FILE)
        try:
            os.chmod(STATUS_FILE, 0o600)
        except OSError:
            pass
    except OSError:
        pass


def read_status():
    try:
        with open(STATUS_FILE, "r", encoding="utf-8", errors="replace") as handle:
            return handle.read().strip()
    except OSError:
        return ""


def has_valid_github_cookie_file():
    try:
        with open(COOKIE_FILE, "r", encoding="utf-8", errors="replace") as handle:
            text = handle.read()
    except OSError:
        return False
    for raw_line in text.splitlines():
        line = raw_line
        if line.startswith("#HttpOnly_"):
            line = line[len("#HttpOnly_"):]
        elif line.startswith("#") or not line.strip():
            continue
        fields = line.split("\t")
        if len(fields) < 7:
            continue
        domain = fields[0].strip().lower().lstrip(".")
        if domain != "github.com" and not domain.endswith(".github.com"):
            continue
        name = fields[5].strip()
        value = fields[6].strip()
        if name in SESSION_COOKIE_NAMES and value:
            return True
    return False


def github_login_state():
    """返回 (state, detail)：state 为 logged_in / not_logged_in / session_expired / session_cookie_missing。"""
    status = read_status()
    if status == "logged_out":
        return "not_logged_in", ""
    if status.startswith("expired:"):
        return "session_expired", status[len("expired:"):].strip() or "登录会话已失效"
    if status == "logged_in":
        if not has_valid_github_cookie_file():
            return "session_cookie_missing", "缺少会话 Cookie"
        return "logged_in", ""
    # 兼容尚未写入 status 的老版本：有合法会话 Cookie 文件才视为已登录，否则未登录
    if os.path.isfile(COOKIE_FILE):
        if has_valid_github_cookie_file():
            return "logged_in", ""
        return "session_cookie_missing", "缺少会话 Cookie"
    return "not_logged_in", ""


def mark_github_expired(reason="登录会话已失效"):
    """失败关闭：写入非敏感 expired 状态；不修改/不删除 Cookie 文件，避免破坏宿主加密状态。"""
    _safe_write_status("expired:" + (reason or "登录会话已失效"))


def write_logged_in_status():
    _safe_write_status("logged_in")


def make_requirement(reason, query, github_type="auto"):
    return WebLoginRequirement(
        site_id=SITE_ID,
        site_name=SITE_NAME,
        reason=reason,
        action=ACTION,
        query=query,
        engine="github",
        github_type=github_type or "code",
    )


def requirement_for_state(state, query, github_type="auto"):
    if state == "session_expired":
        return make_requirement("session_expired", query, github_type)
    if state == "session_cookie_missing":
        return make_requirement("session_cookie_missing", query, github_type)
    return make_requirement("not_logged_in", query, github_type)


def login_outcome(req):
    class _Outcome(object):
        pass
    out = _Outcome()
    out.output = login_output(req)
    out.is_error = False
    out.artifact = login_artifact(req)
    return out


def logged_in_cookie_path():
    if github_login_state()[0] != "logged_in":
        return None
    if os.path.isfile(COOKIE_FILE):
        return COOKIE_FILE
    return None
