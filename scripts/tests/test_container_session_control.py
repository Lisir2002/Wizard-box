#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""ask_user / context_compress 会话控制预置工具包自测（Python3 标准库 unittest）。

覆盖：
- tool.json 字段、schema、group、readOnly/stateChange/approval 与参数关键字段
  （ask_user 的 questions 嵌套数组 schema；context_compress 的 focus/keep_recent）；
- main.py 无 stdin / 有 stdin / 多余参数：退出码 0、输出合法占位错误信封、
  output 与原 Kotlin 占位文案逐字一致；不设置任何运行时环境变量也能成功；
  AST 检查仅标准库、无 socket/bridge_client 导入、无跨包依赖；
- wmb-tool run 端到端：stdout 为完整合法信封，isError 时 wmb-tool 退出码 1。

运行：
  python3 -B scripts/tests/test_container_session_control.py
"""

import ast
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
PY = sys.executable

EXPECTED = {
    "ask_user": {
        "output": "ask_user 只能在聊天会话中调用。",
        "title": "询问用户",
        "group": "会话控制",
        "keywords": ["询问用户", "向用户提问", "提问", "询问", "用户",
                     "选择", "澄清", "ask", "question"],
    },
    "context_compress": {
        "output": "context_compress 只能在聊天会话中调用。",
        "title": "压缩对话上下文",
        "group": "会话控制",
        "keywords": ["压缩上下文", "压缩", "上下文", "摘要", "context",
                     "compress", "token"],
    },
}

EXPECTED_KEYS = {
    "schema", "name", "version", "title", "description", "group",
    "runtime", "entry", "keywords", "aliases", "notFor", "readOnly",
    "stateChange", "approval", "timeoutSec", "output", "parameters", "examples",
}

STDLIB_MODULES = {"json", "sys"}
# main.py 明确禁止出现的导入（socket/桥客户端/其他运行时模块）
FORBIDDEN_MODULES = {"socket", "bridge_client", "os", "subprocess", "uuid", "time"}

PRELOAD_PKGS = {
    name for name in os.listdir(PRELOAD)
    if os.path.isdir(os.path.join(PRELOAD, name))
}


def _load_manifest(name):
    with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as f:
        return json.load(f)


class ManifestTests(unittest.TestCase):
    def test_manifest_fields_and_values(self):
        for name, meta in EXPECTED.items():
            manifest = _load_manifest(name)
            self.assertEqual(EXPECTED_KEYS, set(manifest.keys()), name)
            self.assertEqual(manifest["schema"], 1)
            self.assertEqual(manifest["name"], name)
            self.assertEqual(manifest["version"], "1.0.0")
            self.assertEqual(manifest["title"], meta["title"])
            self.assertTrue(manifest["description"].strip())
            self.assertEqual(manifest["group"], meta["group"])
            self.assertEqual(manifest["runtime"], "python3")
            self.assertEqual(manifest["entry"], "main.py")
            self.assertEqual(manifest["keywords"], meta["keywords"])
            self.assertEqual(manifest["aliases"], [])
            self.assertEqual(manifest["notFor"], [])
            self.assertFalse(manifest["readOnly"], name)
            self.assertFalse(manifest["stateChange"], name)
            self.assertEqual(manifest["approval"], "never")
            self.assertEqual(manifest["timeoutSec"], 60)
            self.assertEqual(manifest["output"], "json")
            self.assertEqual(manifest["examples"], [])

    def test_ask_user_parameters_schema(self):
        params = _load_manifest("ask_user")["parameters"]
        self.assertEqual(params["type"], "object")
        props = params["properties"]
        questions = props["questions"]
        self.assertEqual(questions["type"], "array")
        self.assertEqual(questions["description"], "要问用户的问题，1-4 个")

        item = questions["items"]
        self.assertEqual(item["type"], "object")
        self.assertEqual(item["required"], ["question"])
        item_props = item["properties"]

        self.assertEqual(item_props["question"]["type"], "string")
        self.assertEqual(item_props["question"]["description"], "完整的问题文本，最多 400 字")
        self.assertEqual(item_props["header"]["type"], "string")
        self.assertEqual(item_props["header"]["description"], "可选，简短标签，最多 20 字")

        options = item_props["options"]
        self.assertEqual(options["type"], "array")
        self.assertEqual(options["description"], "可选，2-4 个互斥选项；不传则让用户自由填写")
        opt_item = options["items"]
        opt_props = opt_item["properties"]
        self.assertEqual(opt_item["required"], ["label"])
        self.assertEqual(opt_props["label"]["type"], "string")
        self.assertEqual(opt_props["label"]["description"], "选项短标签，最多 40 字")
        self.assertEqual(opt_props["description"]["type"], "string")
        self.assertEqual(opt_props["description"]["description"], "选项说明与取舍，最多 160 字")

        self.assertEqual(item_props["multiSelect"]["type"], "boolean")
        self.assertEqual(item_props["multiSelect"]["description"], "可选，是否允许多选，默认 false")
        self.assertEqual(params["required"], ["questions"])

    def test_context_compress_parameters_schema(self):
        params = _load_manifest("context_compress")["parameters"]
        self.assertEqual(params["type"], "object")
        props = params["properties"]
        self.assertEqual(props["focus"]["type"], "string")
        self.assertEqual(props["focus"]["description"], "可选，希望摘要重点关注的主题或关键词")
        self.assertEqual(props["keep_recent"]["type"], "integer")
        self.assertEqual(props["keep_recent"]["description"],
                         "可选，保留最近多少条原文，默认 6，范围 2-20")
        self.assertNotIn("required", params)

    def test_validate_packages(self):
        for name in EXPECTED:
            proc = subprocess.run(
                [PY, TOOL, "validate", os.path.join(PRELOAD, name)],
                capture_output=True, text=True,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertIn("OK\t%s\t" % name, proc.stdout)


class PlaceholderEnvelopeTests(unittest.TestCase):
    @staticmethod
    def _minimal_env():
        # 不携带任何 WMB_/WIZARD_ 运行时变量，证明工具不依赖 runtime 或宿主桥
        env = {"PATH": os.environ.get("PATH", "/usr/bin"),
               "PYTHONIOENCODING": "utf-8"}
        home = os.environ.get("HOME")
        if home:
            env["HOME"] = home
        return env

    def _run_main(self, name, stdin_text, extra_args):
        main_py = os.path.join(PRELOAD, name, "main.py")
        return subprocess.run(
            [PY, "-B", main_py] + extra_args,
            input=stdin_text, capture_output=True, text=True,
            env=self._minimal_env(),
        )

    def _assert_envelope(self, proc, name):
        self.assertEqual(proc.returncode, 0, proc.stderr)
        lines = [line for line in proc.stdout.splitlines() if line.strip()]
        self.assertEqual(len(lines), 1, name)
        envelope = json.loads(lines[0])
        self.assertFalse(envelope["ok"], name)
        self.assertTrue(envelope["isError"], name)
        self.assertEqual(envelope["output"], EXPECTED[name]["output"], name)
        self.assertEqual(envelope["media"], [], name)
        self.assertEqual(envelope["artifact"], "", name)
        self.assertFalse(envelope["visionRefused"], name)

    def test_no_stdin(self):
        for name, meta in EXPECTED.items():
            proc = self._run_main(name, None, [])
            self._assert_envelope(proc, name)

    def test_with_stdin_args(self):
        cases = {
            "ask_user": {"questions": [{"question": "选哪个方案？",
                                        "options": [{"label": "A", "description": "方案 A"}]}]},
            "context_compress": {"focus": "项目进度", "keep_recent": 3},
        }
        for name, args in cases.items():
            proc = self._run_main(name, json.dumps(args), [])
            self._assert_envelope(proc, name)

    def test_extra_argv_args(self):
        for name in EXPECTED:
            proc = self._run_main(name, "{}", ["--extra", "x", "123"])
            self._assert_envelope(proc, name)

    def test_ast_imports_stdlib_only(self):
        for name in EXPECTED:
            path = os.path.join(PRELOAD, name, "main.py")
            with open(path, encoding="utf-8") as f:
                tree = ast.parse(f.read())
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    for alias in node.names:
                        root = alias.name.split(".")[0]
                        self.assertIn(root, STDLIB_MODULES, path)
                        self.assertNotIn(root, FORBIDDEN_MODULES, path)
                        self.assertNotIn(root, PRELOAD_PKGS, path)
                elif isinstance(node, ast.ImportFrom):
                    root = (node.module or "").split(".")[0]
                    self.assertIn(root, STDLIB_MODULES, path)
                    self.assertNotIn(root, FORBIDDEN_MODULES, path)
                    self.assertNotIn(root, PRELOAD_PKGS, path)

    def test_no_pycache(self):
        for name in EXPECTED:
            self.assertFalse(
                os.path.exists(os.path.join(PRELOAD, name, "__pycache__")), name)


class WmbToolEndToEndTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="session-control-e2e.")
        self.global_root = os.path.join(self.tmp, "global")
        self.workspace_root = os.path.join(self.tmp, "workspace")
        self.cwd = os.path.join(self.tmp, "cwd")
        os.makedirs(self.cwd)

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _env(self):
        env = dict(os.environ)
        env["WIZARD_GLOBAL_TOOLS"] = self.global_root
        env["WIZARD_WORKSPACE_TOOLS"] = self.workspace_root
        env["WIZARD_TOOL_CWD"] = self.cwd
        env["WMB_WORK_HOME"] = self.cwd
        return env

    def _install(self, env):
        for name in EXPECTED:
            proc = subprocess.run(
                [PY, TOOL, "install", os.path.join(PRELOAD, name), "--scope", "global"],
                capture_output=True, text=True, env=env, cwd=self.cwd,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_run_both_exit_one_with_valid_envelope(self):
        env = self._env()
        self._install(env)
        cases = {
            "ask_user": {"questions": [{"question": "选哪个方案？"}]},
            "context_compress": {"focus": "项目进度", "keep_recent": 3},
        }
        for name, args in cases.items():
            proc = subprocess.run(
                [PY, TOOL, "run", name], input=json.dumps(args),
                capture_output=True, text=True, env=env, cwd=self.cwd,
            )
            # isError 信封：wmb-tool 退出码 1，但 stdout 仍是完整合法信封
            self.assertEqual(proc.returncode, 1, proc.stderr)
            envelope = json.loads(proc.stdout)
            self.assertTrue(envelope["isError"], name)
            self.assertFalse(envelope["ok"], name)
            self.assertEqual(envelope["output"], EXPECTED[name]["output"], name)
            self.assertEqual(envelope["media"], [], name)
            self.assertEqual(envelope["artifact"], "", name)
            self.assertFalse(envelope["visionRefused"], name)


if __name__ == "__main__":
    unittest.main(verbosity=2)
