#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""阶段十四：apk_tool 容器预置工具自测（Python3 标准库 unittest）。

覆盖：
- 五种 action 的 argv、退出码、合并输出；全部参数校验错误与未知 action；
- install 成功前缀、update 无前缀、失败退出码合并输出、超时 exit_code=-1；
- 两档输出截断（8000 字符档与 64KB 捕获档）；
- 进度事件序列、初始文案、无输出 finish、search 不发进度；
- ApkProgressParser 逐条比对 golden fixture；CLI 端到端 stdout 不含进度 JSON；
- 未注入 WMB_PROGRESS_FD 时不报错。

测试不调用真实 apk：fake `apk` 可执行脚本置于临时 PATH。
运行：python3 -B scripts/tests/test_container_apk_tool.py
"""

import importlib.util
import io
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
APK_TOOL_DIR = os.path.join(PRELOAD, "apk_tool")
MAIN_PY = os.path.join(APK_TOOL_DIR, "main.py")
GOLDEN = os.path.join(os.path.dirname(__file__), "fixtures", "apk_progress_golden.json")
PY = sys.executable

_spec = importlib.util.spec_from_file_location("apk_tool_main", MAIN_PY)
main = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(main)


FAKE_APK = r'''#!{py}
# -*- coding: utf-8 -*-
import os, sys, time
out = os.environ.get("FAKE_APK_OUT", "")
exit_code = int(os.environ.get("FAKE_APK_EXIT", "0"))
sleep = float(os.environ.get("FAKE_APK_SLEEP", "0"))
if sleep:
    time.sleep(sleep)
if os.environ.get("FAKE_APK_ECHO", "1") != "0":
    sys.stdout.write(" ".join(sys.argv) + "\n")
if out:
    sys.stdout.write(out)
sys.exit(exit_code)
'''


class ApkEnv:
    """临时 PATH 里放一个 fake apk 脚本。"""

    def __init__(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-apk-test.")
        self.bin = os.path.join(self.tmp, "bin")
        os.makedirs(self.bin)
        apk_path = os.path.join(self.bin, "apk")
        with open(apk_path, "w", encoding="utf-8") as f:
            f.write(FAKE_APK.format(py=PY))
        os.chmod(apk_path, os.stat(apk_path).st_mode | stat.S_IXUSR)
        self._old_path = os.environ.get("PATH", "")
        os.environ["PATH"] = self.bin + os.pathsep + self._old_path
        os.environ.pop("WMB_PROGRESS_FD", None)

    def env(self, extra=None):
        env = dict(os.environ)
        if extra:
            env.update(extra)
        return env

    def run_cli(self, args, extra_env=None, stdin=None):
        proc = subprocess.run(
            [PY, "-B", MAIN_PY],
            input=stdin if stdin is not None else json.dumps(args, ensure_ascii=False),
            capture_output=True, text=True, env=self.env(extra_env),
            cwd=APK_TOOL_DIR,
        )
        return proc.returncode, proc.stdout, proc.stderr

    def cleanup(self):
        os.environ["PATH"] = self._old_path
        shutil.rmtree(self.tmp, ignore_errors=True)


class RecordingSink:
    def __init__(self):
        self.events = []

    def send(self, percent, text):
        self.events.append({"percent": percent, "text": text})


class SpecTests(unittest.TestCase):
    def setUp(self):
        self.env = ApkEnv()

    def tearDown(self):
        self.env.cleanup()

    def _argv_of(self, action, packages):
        argv, _timeout, error = main.build_spec(action, packages)
        self.assertIsNone(error)
        return argv

    def test_search_argv(self):
        self.assertEqual(
            self._argv_of("search", "curl postgresql"),
            ["apk", "search", "-q", "curl", "postgresql"])

    def test_info_argv(self):
        self.assertEqual(
            self._argv_of("info", "curl"),
            ["apk", "info", "-a", "curl"])

    def test_list_empty_argv(self):
        self.assertEqual(self._argv_of("list", ""), ["apk", "info", "-v"])

    def test_list_tokens_argv(self):
        self.assertEqual(
            self._argv_of("list", "curl git"),
            ["apk", "info", "-e", "curl", "git"])

    def test_install_argv(self):
        self.assertEqual(
            self._argv_of("install", "curl"),
            ["apk", "--progress", "add", "--no-cache", "curl"])

    def test_update_argv(self):
        self.assertEqual(
            self._argv_of("update", ""),
            ["apk", "--progress", "update"])

    def test_search_cli_output(self):
        code, out, err = self.env.run_cli({"action": "search", "packages": "curl"})
        self.assertEqual(code, 0, err)
        self.assertIn("apk search -q curl", out)
        self.assertIn("退出码 0", out)
        self.assertNotIn("安装完成", out)

    def test_info_cli_output(self):
        code, out, err = self.env.run_cli({"action": "info", "packages": "curl"})
        self.assertEqual(code, 0, err)
        self.assertIn("apk info -a curl", out)

    def test_install_success_prefix(self):
        code, out, err = self.env.run_cli({"action": "install", "packages": "curl"})
        self.assertEqual(code, 0, err)
        self.assertTrue(out.startswith("安装完成，可以重新执行刚才缺少命令的操作。\n"), out)
        self.assertIn("退出码 0", out)

    def test_update_no_prefix(self):
        code, out, err = self.env.run_cli({"action": "update"})
        self.assertEqual(code, 0, err)
        self.assertNotIn("安装完成", out)
        self.assertIn("退出码 0", out)

    def test_failure_exit_code_and_merged_output(self):
        code, out, err = self.env.run_cli(
            {"action": "info", "packages": "curl"},
            extra_env={"FAKE_APK_EXIT": "3", "FAKE_APK_OUT": "boom detail\n"})
        self.assertEqual(code, 1)
        self.assertIn("退出码 3", out)
        self.assertIn("boom detail", out)

    def test_unknown_action_uses_raw_value(self):
        code, out, err = self.env.run_cli({"action": "REMOVE", "packages": "curl"})
        self.assertEqual(code, 1)
        self.assertEqual(out, "不支持的 action：REMOVE，可用 search / info / list / install / update\n")


class ValidationTests(unittest.TestCase):
    def setUp(self):
        self.env = ApkEnv()

    def tearDown(self):
        self.env.cleanup()

    def _check_error(self, action, packages, expected):
        code, out, err = self.env.run_cli({"action": action, "packages": packages})
        self.assertEqual(code, 1)
        self.assertEqual(out, expected + "\n")
        _, _, events = main.run(action, packages, sink=RecordingSink())
        self.assertEqual(events, [])

    def test_search_empty(self):
        self._check_error("search", "",
                          "请在 packages 里填写要搜索的关键词，例如 curl 或 postgresql")

    def test_search_bad_token(self):
        self._check_error("search", "cu&rl", "搜索关键词不合法：cu&rl")

    def test_info_empty(self):
        self._check_error("info", "", "请在 packages 里填写要查看的包名")

    def test_info_bad_token(self):
        self._check_error("info", "cu&rl", "包名不合法：cu&rl")

    def test_list_bad_token(self):
        self._check_error("list", "x/y", "包名不合法：x/y")

    def test_install_empty(self):
        self._check_error("install", "",
                          "请在 packages 里填写要安装的包名，例如 curl 或 git")

    def test_install_bad_token(self):
        self._check_error("install", "git#", "包名不合法：git#")

    def test_unknown_action(self):
        self._check_error("purge", "curl",
                          "不支持的 action：purge，可用 search / info / list / install / update")

    def test_action_raw_case_preserved_in_error(self):
        _, out, _ = self.env.run_cli({"action": "Other", "packages": ""})
        self.assertIn("不支持的 action：Other", out)


class ExecTests(unittest.TestCase):
    def setUp(self):
        self.env = ApkEnv()

    def tearDown(self):
        self.env.cleanup()

    def test_timeout_exit_minus_one_keeps_output(self):
        old_sleep = os.environ.get("FAKE_APK_SLEEP")
        os.environ["FAKE_APK_SLEEP"] = "2"
        try:
            sink = RecordingSink()
            parser = main.ApkProgressParser()
            exit_code, captured, truncated = main.execute(
                ["apk", "--progress", "add", "--no-cache", "curl"],
                0.2, parser, sink)
        finally:
            if old_sleep is None:
                os.environ.pop("FAKE_APK_SLEEP", None)
            else:
                os.environ["FAKE_APK_SLEEP"] = old_sleep
        self.assertEqual(exit_code, -1)
        self.assertFalse(truncated)
        self.assertTrue(captured is not None)

    def test_timeout_failure_progress(self):
        old_sleep = os.environ.get("FAKE_APK_SLEEP")
        os.environ["FAKE_APK_SLEEP"] = "2"
        try:
            sink = RecordingSink()
            parser = main.ApkProgressParser()
            main.execute(["apk", "--progress", "update"], 0.2, parser, sink)
        finally:
            if old_sleep is None:
                os.environ.pop("FAKE_APK_SLEEP", None)
            else:
                os.environ["FAKE_APK_SLEEP"] = old_sleep
        finish = parser.finish(False)
        self.assertEqual(finish, {"percent": None, "text": "软件包安装失败"})

    def test_capture_limit_64kb(self):
        big = "x" * 70000
        env = self.env.env({"FAKE_APK_OUT": big})
        proc = subprocess.run(
            [PY, "-B", MAIN_PY], input=json.dumps({"action": "update"}),
            capture_output=True, text=True, env=env, cwd=APK_TOOL_DIR)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertLessEqual(len(big), 70000)
        # 64KB 捕获档截断文案
        self.assertIn("输出超过容器捕获上限（64KB）", proc.stdout)

    def test_clip_short_body_untouched(self):
        body = "a" * 100
        self.assertEqual(main.clip_tool_body(body, False), body)

    def test_clip_8000_tier_reason(self):
        body = "b" * 9000
        clipped = main.clip_tool_body(body, False)
        self.assertIn("原始约 9000 字符，仅返回前 8000 字符", clipped)
        self.assertIn("…（输出已截断：", clipped)
        self.assertIn("请查看任务日志或缩小命令输出范围", clipped)

    def test_clip_64kb_tier_reason(self):
        body = "c" * 70000
        clipped = main.clip_tool_body(body, True)
        self.assertIn("输出超过容器捕获上限（64KB），仅返回前 8000 字符", clipped)


class ProgressTests(unittest.TestCase):
    def setUp(self):
        self.env = ApkEnv()

    def tearDown(self):
        self.env.cleanup()

    def test_install_progress_sequence(self):
        sink = RecordingSink()
        exit_code, out, events = main.run("install", "curl", sink=sink)
        self.assertEqual(exit_code, 0)
        texts = [e["text"] for e in events]
        self.assertEqual(texts[0], "正在解析软件包索引…")
        self.assertEqual(events[-1], {"percent": 100, "text": "软件包安装完成"})

    def test_update_progress_initial_text(self):
        sink = RecordingSink()
        main.run("update", "", sink=sink)
        self.assertEqual(sink.events[0],
                         {"percent": None, "text": "正在更新软件包索引…"})
        self.assertEqual(sink.events[-1],
                         {"percent": 100, "text": "软件包安装完成"})

    def test_finish_success_without_output(self):
        old_echo = os.environ.get("FAKE_APK_ECHO")
        os.environ["FAKE_APK_ECHO"] = "0"
        try:
            sink = RecordingSink()
            code, out, _ = main.run("update", "", sink=sink)
        finally:
            if old_echo is None:
                os.environ.pop("FAKE_APK_ECHO", None)
            else:
                os.environ["FAKE_APK_ECHO"] = old_echo
        self.assertEqual(code, 0)
        self.assertIn("（没有输出）", out)
        self.assertEqual(sink.events[-1],
                         {"percent": 100, "text": "软件包安装完成"})

    def test_search_emits_no_progress(self):
        sink = RecordingSink()
        main.run("search", "curl", sink=sink)
        self.assertEqual(sink.events, [])

    def test_cli_stdout_contains_no_progress_json(self):
        prd, pwr = os.pipe()
        try:
            env = self.env.env({"WMB_PROGRESS_FD": str(pwr)})
            proc = subprocess.run(
                [PY, "-B", MAIN_PY], input=json.dumps({"action": "install", "packages": "curl"}),
                capture_output=True, text=True, env=env, cwd=APK_TOOL_DIR,
                pass_fds=[pwr])
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertNotIn('"percent"', proc.stdout)
            os.close(pwr)
            progress_raw = os.read(prd, 65536).decode("utf-8")
            lines = [json.loads(line) for line in progress_raw.splitlines() if line.strip()]
            self.assertTrue(lines)
            self.assertEqual(lines[0], {"percent": None, "text": "正在解析软件包索引…"})
            self.assertEqual(lines[-1], {"percent": 100, "text": "软件包安装完成"})
        finally:
            os.close(prd)

    def test_missing_progress_fd_no_crash(self):
        code, out, err = self.env.run_cli({"action": "install", "packages": "curl"})
        self.assertEqual(code, 0, err)
        self.assertIn("退出码 0", out)


class ParserGoldenTests(unittest.TestCase):
    def setUp(self):
        with open(GOLDEN, encoding="utf-8") as f:
            self.golden = json.load(f)

    def test_golden_cases(self):
        for case in self.golden["cases"]:
            parser = main.ApkProgressParser()
            events = []
            for chunk in case["chunks"]:
                update = parser.feed(chunk)
                if update is not None:
                    events.append(update)
            self.assertEqual(events, case["events"], case["name"])
            finish = parser.finish(case["finish"])
            self.assertEqual(finish, case["finishEvent"], case["name"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
