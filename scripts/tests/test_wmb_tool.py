#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""wmb-tool 容器原生工具包协议自测（Python3 标准库 unittest）。

运行：
  python3 scripts/tests/test_wmb_tool.py
"""

import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
PY = sys.executable

PRELOAD_TOOLS = [
    "list_tools", "shell", "read_file", "write_file",
    "list_dir", "delete_path", "search_files",
    "extract_data", "http_request", "download_file", "web_fetch", "web_search",
    "edit_file", "apply_patch", "make_dir", "copy_path", "move_path",
    "find_files", "stat_path", "chmod_path", "diff_file",
    "todo", "scratch", "task_memory",
    "memory_search", "memory_save", "memory_review", "memory_schema",
    "checkpoint", "workspace_status",
    "math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve",
    "math_calculus", "math_discrete", "math_optimize", "math_linalg", "math_stats",
    "math_plot", "data_chart", "math_geometry2d", "math_solid",
    "apk_tool",
    "attachment_list", "attachment_inspect", "attachment_extract", "attachment_read",
    "attachment_import", "document_extract", "image_slice", "video_frames",
    "job", "ask_user", "context_compress",
]


class ToolEnv:
    """为每个用例提供隔离的全局/工作区根目录与临时 cwd。"""

    def __init__(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-tool-test.")
        self.global_root = os.path.join(self.tmp, "global")
        self.workspace_root = os.path.join(self.tmp, "workspace")
        self.cwd = os.path.join(self.tmp, "cwd")
        self.marker = os.path.join(self.tmp, "marker.txt")
        os.makedirs(self.cwd)

    def env(self, extra=None):
        env = dict(os.environ)
        env["WIZARD_GLOBAL_TOOLS"] = self.global_root
        env["WIZARD_WORKSPACE_TOOLS"] = self.workspace_root
        env["WIZARD_TOOL_CWD"] = self.cwd
        env["WMB_WORK_HOME"] = self.cwd
        env["MARKER_FILE"] = self.marker
        if extra:
            env.update(extra)
        return env

    def run(self, *args, stdin=None, extra_env=None, pass_fds=None):
        proc = subprocess.run(
            [PY, TOOL, *args],
            input=stdin, capture_output=True, text=True,
            env=self.env(extra_env), cwd=self.cwd,
            pass_fds=pass_fds or [],
        )
        return proc.returncode, proc.stdout, proc.stderr

    def cleanup(self):
        shutil.rmtree(self.tmp, ignore_errors=True)


def make_manifest(name, **overrides):
    base = {
        "schema": 1,
        "name": name,
        "version": "1.0.0",
        "title": "测试工具",
        "description": "用于测试的工具包",
        "group": "测试",
        "runtime": "python3",
        "entry": "main.py",
        "keywords": [],
        "aliases": [],
        "notFor": [],
        "readOnly": True,
        "stateChange": False,
        "approval": "never",
        "timeoutSec": 30,
        "output": "text",
        "parameters": {"type": "object", "properties": {}},
        "examples": [],
    }
    base.update(overrides)
    return base


def make_package(root, name, manifest, files=None):
    pkg = os.path.join(root, name)
    os.makedirs(pkg, exist_ok=True)
    with open(os.path.join(pkg, "tool.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    files = files or {"main.py": "import sys; print('hello')\n"}
    for rel, content in files.items():
        dest = os.path.join(pkg, rel)
        os.makedirs(os.path.dirname(dest), exist_ok=True) if os.path.dirname(rel) else None
        with open(dest, "w", encoding="utf-8") as f:
            f.write(content)
    return pkg


def make_tarball(pkg_dir, name, dest):
    with tarfile.open(dest, "w:gz") as tf:
        tf.add(pkg_dir, arcname=name)


def make_zipball(pkg_dir, name, dest):
    with zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED) as zf:
        for dirpath, _, filenames in os.walk(pkg_dir):
            for fname in filenames:
                abspath = os.path.join(dirpath, fname)
                rel = os.path.relpath(abspath, pkg_dir)
                zf.write(abspath, os.path.join(name, rel))


class ValidateTests(unittest.TestCase):
    def setUp(self):
        self.env = ToolEnv()
        self.root = os.path.join(self.env.tmp, "pkgs")
        os.makedirs(self.root)

    def tearDown(self):
        self.env.cleanup()

    def test_validate_ok(self):
        pkg = make_package(self.root, "demo", make_manifest("demo"))
        code, out, err = self.env.run("validate", pkg)
        self.assertEqual(code, 0, err)
        self.assertEqual(out.strip(), "OK\tdemo\t1.0.0\t测试工具")

    def test_validate_missing_readonly_fails(self):
        manifest = make_manifest("demo")
        del manifest["readOnly"]
        pkg = make_package(self.root, "demo", manifest)
        code, out, err = self.env.run("validate", pkg)
        self.assertNotEqual(code, 0)
        self.assertIn("wmb-tool:", err)
        self.assertIn("readOnly", err)

    def test_validate_name_mismatch_fails(self):
        pkg = make_package(self.root, "demo", make_manifest("other"))
        code, _, err = self.env.run("validate", pkg)
        self.assertNotEqual(code, 0)
        self.assertIn("name", err)

    def test_validate_tar_archive(self):
        src = make_package(self.root, "demo", make_manifest("demo"))
        archive = os.path.join(self.root, "demo.tar.gz")
        make_tarball(src, "demo", archive)
        code, out, err = self.env.run("validate", archive)
        self.assertEqual(code, 0, err)
        self.assertIn("OK\tdemo", out)

    def test_validate_zip_archive(self):
        src = make_package(self.root, "demo", make_manifest("demo"))
        archive = os.path.join(self.root, "demo.zip")
        make_zipball(src, "demo", archive)
        code, out, err = self.env.run("validate", archive)
        self.assertEqual(code, 0, err)
        self.assertIn("OK\tdemo", out)

    def test_validate_tar_dotdot_rejected(self):
        archive = os.path.join(self.root, "bad.tar.gz")
        data = b"evil"
        with tarfile.open(archive, "w:gz") as tf:
            info = tarfile.TarInfo("../evil")
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))
        code, _, err = self.env.run("validate", archive)
        self.assertNotEqual(code, 0)
        self.assertIn("..", err)

    def test_validate_zip_dotdot_rejected(self):
        archive = os.path.join(self.root, "bad.zip")
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("../evil", "evil")
        code, _, err = self.env.run("validate", archive)
        self.assertNotEqual(code, 0)
        self.assertIn("..", err)

    def test_validate_tar_symlink_rejected(self):
        archive = os.path.join(self.root, "link.tar.gz")
        with tarfile.open(archive, "w:gz") as tf:
            info = tarfile.TarInfo("link")
            info.type = tarfile.SYMTYPE
            info.linkname = "/etc/passwd"
            tf.addfile(info)
        code, _, err = self.env.run("validate", archive)
        self.assertNotEqual(code, 0)
        self.assertIn("链接", err)

    def test_validate_entry_dotdot_rejected(self):
        manifest = make_manifest("demo", entry="../escape.py")
        pkg = make_package(self.root, "demo", manifest,
                           {"main.py": "print(1)\n", "../escape.py": "print(2)\n"})
        code, _, err = self.env.run("validate", pkg)
        self.assertNotEqual(code, 0)

    def test_validate_entry_symlink_rejected(self):
        pkg = make_package(self.root, "demo", make_manifest("demo"))
        link = os.path.join(pkg, "main.py")
        os.remove(link)
        os.symlink("/etc/hostname", link)
        code, _, err = self.env.run("validate", pkg)
        self.assertNotEqual(code, 0)


class InstallListShowTests(unittest.TestCase):
    def setUp(self):
        self.env = ToolEnv()
        self.root = os.path.join(self.env.tmp, "pkgs")
        os.makedirs(self.root)

    def tearDown(self):
        self.env.cleanup()

    def _pkg(self, name, **over):
        return make_package(self.root, name, make_manifest(name, **over))

    def test_install_global_list_json_fields(self):
        self._pkg("demo", title="演示工具")
        code, out, err = self.env.run("install", os.path.join(self.root, "demo"),
                                      "--scope", "global")
        self.assertEqual(code, 0, err)
        self.assertIn("已安装 demo（scope=global）", out)

        code, out, err = self.env.run("list", "--json")
        self.assertEqual(code, 0, err)
        items = json.loads(out)
        self.assertEqual(len(items), 1)
        item = items[0]
        self.assertEqual(item["name"], "demo")
        self.assertEqual(item["version"], "1.0.0")
        self.assertEqual(item["scope"], "global")
        self.assertTrue(item["path"].endswith("global/demo"))
        self.assertEqual(len(item["hash"]), 64)
        self.assertEqual(item["manifest"]["title"], "演示工具")

    def test_list_text_header(self):
        self._pkg("demo")
        self.env.run("install", os.path.join(self.root, "demo"), "--scope", "global")
        code, out, _ = self.env.run("list")
        self.assertEqual(code, 0)
        self.assertTrue(out.startswith("name\tscope\tversion\tpath\n"))
        self.assertIn("demo", out)

    def test_workspace_shadow_requires_force(self):
        self._pkg("demo", version="1.0.0")
        self.env.run("install", os.path.join(self.root, "demo"), "--scope", "global")

        # 无 --force：遮蔽同名全局应拒绝
        code, _, err = self.env.run("install", os.path.join(self.root, "demo"),
                                    "--scope", "workspace")
        self.assertNotEqual(code, 0)
        self.assertIn("遮蔽", err)

        # --force 后安装成功，生效条目为工作区
        code, out, err = self.env.run("install", os.path.join(self.root, "demo"),
                                      "--scope", "workspace", "--force")
        self.assertEqual(code, 0, err)

        code, out, _ = self.env.run("list", "--json")
        items = json.loads(out)
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["scope"], "workspace")

        # --all 同时列出被遮蔽的全局项
        code, out, _ = self.env.run("list", "--json", "--all")
        rows = json.loads(out)
        self.assertEqual(len(rows), 2)
        scopes = {r["scope"]: r["effective"] for r in rows}
        self.assertTrue(scopes["workspace"])
        self.assertFalse(scopes["global"])

    def test_show_json(self):
        self._pkg("demo", title="展示工具")
        self.env.run("install", os.path.join(self.root, "demo"), "--scope", "global")
        code, out, err = self.env.run("show", "demo", "--json")
        self.assertEqual(code, 0, err)
        item = json.loads(out)
        self.assertEqual(item["name"], "demo")
        self.assertEqual(item["manifest"]["title"], "展示工具")
        self.assertEqual(len(item["hash"]), 64)

    def test_remove_fallback_to_global(self):
        self._pkg("demo")
        self.env.run("install", os.path.join(self.root, "demo"), "--scope", "global")
        self.env.run("install", os.path.join(self.root, "demo"),
                     "--scope", "workspace", "--force")
        # 优先删工作区
        code, out, _ = self.env.run("remove", "demo")
        self.assertEqual(code, 0)
        self.assertIn("已删除 demo", out)
        code, out, _ = self.env.run("list", "--json")
        items = json.loads(out)
        self.assertEqual(items[0]["scope"], "global")
        # 再删全局
        self.env.run("remove", "demo")
        code, out, _ = self.env.run("list", "--json")
        self.assertEqual(json.loads(out), [])

    def test_hash_changes_with_content(self):
        pkg = self._pkg("demo")
        self.env.run("install", pkg, "--scope", "global")
        _, out, _ = self.env.run("list", "--json")
        hash1 = json.loads(out)[0]["hash"]

        with open(os.path.join(pkg, "main.py"), "w", encoding="utf-8") as f:
            f.write("print('changed')\n")
        self.env.run("install", pkg, "--scope", "global", "--force")
        _, out, _ = self.env.run("list", "--json")
        hash2 = json.loads(out)[0]["hash"]
        self.assertNotEqual(hash1, hash2)

    def test_pack(self):
        self._pkg("demo")
        self.env.run("install", os.path.join(self.root, "demo"), "--scope", "global")
        archive = os.path.join(self.env.tmp, "out.tar.gz")
        code, out, err = self.env.run("pack", "demo", archive)
        self.assertEqual(code, 0, err)
        self.assertTrue(os.path.isfile(archive))
        with tarfile.open(archive, "r:gz") as tf:
            names = tf.getnames()
        self.assertTrue(any(n.startswith("demo/") for n in names))
        # 打包产物可被 validate 接受
        code, out, err = self.env.run("validate", archive)
        self.assertEqual(code, 0, err)

    def test_reindex_counts(self):
        self._pkg("alpha")
        self._pkg("beta")
        self.env.run("install", os.path.join(self.root, "alpha"), "--scope", "global")
        self.env.run("install", os.path.join(self.root, "beta"), "--scope", "global")
        code, out, _ = self.env.run("reindex")
        self.assertEqual(code, 0)
        self.assertIn("global=2", out)
        # 工作区索引按生效视角合并工作区与全局条目（与 wmb-skill 一致）
        self.assertIn("workspace=2", out)
        with open(os.path.join(self.env.global_root, ".index.tsv"), encoding="utf-8") as f:
            lines = f.read().splitlines()
        self.assertEqual(lines[0], "name\tscope\tversion\ttitle\tpath\thash")
        self.assertEqual(len(lines), 3)


class RunTests(unittest.TestCase):
    def setUp(self):
        self.env = ToolEnv()
        self.root = os.path.join(self.env.tmp, "pkgs")
        os.makedirs(self.root)

    def tearDown(self):
        self.env.cleanup()

    def _install(self, name, manifest, files=None):
        pkg = make_package(self.root, name, manifest, files)
        code, _, err = self.env.run("install", pkg, "--scope", "global")
        self.assertEqual(code, 0, err)
        return pkg

    def test_run_text_success(self):
        manifest = make_manifest("ok")
        files = {"main.py": "import sys; print('hello from tool')\n"}
        self._install("ok", manifest, files)
        code, out, err = self.env.run("run", "ok", stdin="{}")
        self.assertEqual(code, 0, err)
        self.assertIn("hello from tool", out)

    def test_run_text_failure_passes_exit_code(self):
        manifest = make_manifest("fail")
        files = {"main.py": "import sys; sys.stderr.write('boom\\n'); sys.exit(1)\n"}
        self._install("fail", manifest, files)
        code, out, err = self.env.run("run", "fail", stdin="{}")
        self.assertEqual(code, 1)
        self.assertIn("boom", err)

    def test_run_missing_param_exit2_and_not_executed(self):
        manifest = make_manifest(
            "demo",
            parameters={"type": "object",
                        "properties": {"command": {"type": "string"}},
                        "required": ["command"]})
        marker_entry = (
            "import os, sys, json\n"
            "open(os.environ['MARKER_FILE'], 'w').write('ran')\n"
        )
        self._install("demo", manifest, {"main.py": marker_entry})
        code, _, err = self.env.run("run", "demo", stdin="{}")
        self.assertEqual(code, 2)
        self.assertIn("command", err)
        self.assertFalse(os.path.exists(self.env.marker))

    def test_run_type_error_exit2(self):
        manifest = make_manifest(
            "demo",
            parameters={"type": "object",
                        "properties": {"count": {"type": "integer"}},
                        "required": ["count"]})
        self._install("demo", manifest)
        code, _, err = self.env.run("run", "demo", stdin='{"count": "not-a-number"}')
        self.assertEqual(code, 2)
        self.assertIn("count", err)

    def test_run_enum_error_exit2(self):
        manifest = make_manifest(
            "demo",
            parameters={"type": "object",
                        "properties": {"mode": {"type": "string", "enum": ["a", "b"]}},
                        "required": ["mode"]})
        self._install("demo", manifest)
        code, _, err = self.env.run("run", "demo", stdin='{"mode": "z"}')
        self.assertEqual(code, 2)
        self.assertIn("mode", err)

    def test_run_range_error_exit2(self):
        manifest = make_manifest(
            "demo",
            parameters={"type": "object",
                        "properties": {"n": {"type": "integer", "minimum": 10, "maximum": 20}},
                        "required": ["n"]})
        self._install("demo", manifest)
        code, _, err = self.env.run("run", "demo", stdin='{"n": 3}')
        self.assertEqual(code, 2)
        self.assertIn("n", err)

    def test_run_non_json_stdin_exit2(self):
        self._install("demo", make_manifest("demo"))
        code, _, err = self.env.run("run", "demo", stdin="{not json")
        self.assertEqual(code, 2)
        self.assertIn("JSON", err)

    def test_run_non_object_stdin_exit2(self):
        self._install("demo", make_manifest("demo"))
        code, _, err = self.env.run("run", "demo", stdin="[1,2,3]")
        self.assertEqual(code, 2)

    def test_run_empty_stdin_ok(self):
        files = {"main.py": "import sys; print('empty-ok')\n"}
        self._install("demo", make_manifest("demo"), files)
        code, out, err = self.env.run("run", "demo", stdin="")
        self.assertEqual(code, 0, err)
        self.assertIn("empty-ok", out)

    def test_run_unknown_name(self):
        code, _, err = self.env.run("run", "nope", stdin="{}")
        self.assertNotEqual(code, 0)
        self.assertIn("找不到工具", err)

    def test_run_json_envelope_ok(self):
        manifest = make_manifest("demo", output="json")
        entry = (
            "import sys, json\n"
            "print(json.dumps({'ok': True, 'output': 'done', 'isError': False,\n"
            "                   'media': [], 'artifact': ''}))\n"
        )
        self._install("demo", manifest, {"main.py": entry})
        code, out, err = self.env.run("run", "demo", stdin="{}")
        self.assertEqual(code, 0, err)
        envelope = json.loads(out)
        self.assertEqual(envelope["output"], "done")
        self.assertTrue(envelope["ok"])
        self.assertFalse(envelope["isError"])

    def test_run_json_envelope_missing_fields_defaulted(self):
        manifest = make_manifest("demo", output="json")
        entry = "import sys; print('{\"ok\": true}')\n"
        self._install("demo", manifest, {"main.py": entry})
        code, out, _ = self.env.run("run", "demo", stdin="{}")
        self.assertEqual(code, 0)
        envelope = json.loads(out)
        self.assertEqual(envelope["output"], "")
        self.assertEqual(envelope["media"], [])
        self.assertEqual(envelope["artifact"], "")
        self.assertFalse(envelope["isError"])

    def test_run_json_envelope_invalid_exit1(self):
        manifest = make_manifest("demo", output="json")
        entry = "import sys; print('not an envelope')\n"
        self._install("demo", manifest, {"main.py": entry})
        code, _, err = self.env.run("run", "demo", stdin="{}")
        self.assertEqual(code, 1)
        self.assertIn("信封", err)

    def test_run_json_is_error_exit1(self):
        manifest = make_manifest("demo", output="json")
        entry = (
            "import sys, json\n"
            "print(json.dumps({'ok': False, 'output': 'boom', 'isError': True}))\n"
        )
        self._install("demo", manifest, {"main.py": entry})
        code, out, err = self.env.run("run", "demo", stdin="{}")
        self.assertEqual(code, 1)
        envelope = json.loads(out)
        self.assertEqual("boom", envelope["output"])
        self.assertTrue(envelope["isError"])

    def test_run_json_artifact_and_error_envelope(self):
        manifest = make_manifest("demo", output="json")
        artifact = json.dumps({"schema": "wizard.login_card/v1", "site": "github"})
        entry = (
            "import sys, json\n"
            "print(json.dumps({'ok': True, 'output': 'login_required', 'isError': False,\n"
            "                   'media': [], 'artifact': " + repr(artifact) + "}))\n"
        )
        self._install("demo", manifest, {"main.py": entry})
        code, out, err = self.env.run("run", "demo", stdin="{}")
        self.assertEqual(code, 0, err)
        envelope = json.loads(out)
        self.assertEqual("login_required", envelope["output"])
        self.assertEqual(artifact, envelope["artifact"])

    def test_run_json_envelope_media_and_vision_refused_preserved(self):
        manifest = make_manifest("demo", output="json")
        media = [{
            "id": "m1", "originalName": "a.png", "mimeType": "image/png",
            "base64": "aGVsbG8=", "kind": "IMAGE", "width": 10, "height": 20,
            "tier": "SLICE",
            "mapping": {"sourceWidth": 10, "sourceHeight": 40, "sourceX": 0, "sourceY": 0,
                        "sourceRegionWidth": 10, "sourceRegionHeight": 20, "scale": 0.5,
                        "partial": True},
            "sourceAttachmentId": "att-1", "sliceIndex": 1, "totalBlocks": 2,
            "planTag": "p", "frameIndex": 0, "totalFrames": 0, "videoTimestampMs": 0,
        }]
        entry = (
            "import sys, json\n"
            "print(json.dumps({'ok': True, 'output': 'slice', 'isError': False,\n"
            "                   'media': " + repr(media) + ", 'artifact': 'art', 'visionRefused': False,\n"
            "                   'extra': 'kept'}))\n"
        )
        self._install("demo", manifest, {"main.py": entry})
        code, out, err = self.env.run("run", "demo", stdin="{}")
        self.assertEqual(code, 0, err)
        envelope = json.loads(out)
        self.assertEqual(envelope["media"], media)
        self.assertFalse(envelope["visionRefused"])
        self.assertEqual(envelope["extra"], "kept")

    def test_run_json_envelope_bad_media_fails_closed(self):
        manifest = make_manifest("demo", output="json")
        cases = [
            ("invalid base64", {'id': 'm', 'originalName': 'a', 'mimeType': 'image/png', 'base64': '!!!',
                                'kind': 'IMAGE', 'width': 1, 'height': 1, 'tier': 'ORIGINAL'}),
            ("bad kind", {'id': 'm', 'originalName': 'a', 'mimeType': 'image/png', 'base64': 'aGVsbG8=',
                          'kind': 'UNKNOWN', 'width': 1, 'height': 1, 'tier': 'ORIGINAL'}),
            ("missing id", {'originalName': 'a', 'mimeType': 'image/png', 'base64': 'aGVsbG8=',
                            'kind': 'IMAGE', 'width': 1, 'height': 1, 'tier': 'ORIGINAL'}),
            ("bad mapping", {'id': 'm', 'originalName': 'a', 'mimeType': 'image/png', 'base64': 'aGVsbG8=',
                             'kind': 'IMAGE', 'width': 1, 'height': 1, 'tier': 'SLICE',
                             'mapping': {'sourceWidth': 1}}),
        ]
        for i, (label, bad) in enumerate(cases):
            name = "demo-bad-media-%d" % i
            entry = "import json; print(json.dumps({'ok': True, 'output': '', 'media': [" + repr(bad) + "]}))\n"
            self._install(name, make_manifest(name, output="json"), {"main.py": entry})
            code, out, err = self.env.run("run", name, stdin="{}")
            self.assertEqual(code, 1, label)
            self.assertEqual(out, "", label)
            self.assertIn("media", err, label)

    def test_run_json_envelope_invalid_vision_refused_or_media_type_fails(self):
        manifest = make_manifest("demo", output="json")
        for i, entry in enumerate((
            "print('{\"ok\": true, \"visionRefused\": \"yes\"}')\n",
            "print('{\"ok\": true, \"visionRefused\": 1}')\n",
            "print('{\"ok\": true, \"media\": \"oops\"}')\n",
        )):
            name = "demo-bad-type-%d" % i
            self._install(name, make_manifest(name, output="json"), {"main.py": entry})
            code, out, err = self.env.run("run", name, stdin="{}")
            self.assertEqual(code, 1, entry)
            self.assertEqual(out, "", entry)

    def test_run_timeout_exit124(self):
        manifest = make_manifest("demo", timeoutSec=1)
        entry = "import time; time.sleep(2)\n"
        self._install("demo", manifest, {"main.py": entry})
        code, _, err = self.env.run("run", "demo", stdin="{}")
        self.assertEqual(code, 124)
        self.assertIn("超时", err)


class ProgressRunTests(unittest.TestCase):
    def setUp(self):
        self.env = ToolEnv()
        self.root = os.path.join(self.env.tmp, "pkgs")
        os.makedirs(self.root)

    def tearDown(self):
        self.env.cleanup()

    def _install(self, name, manifest, files):
        pkg = make_package(self.root, name, manifest, files)
        code, _, err = self.env.run("install", pkg, "--scope", "global")
        self.assertEqual(code, 0, err)
        return pkg

    def test_progress_forwarded_and_output_separated(self):
        child = (
            "import os, sys\n"
            "fd = int(os.environ['WMB_PROGRESS_FD'])\n"
            "os.write(fd, '{\"percent\": 5, \"text\": \"正在下载软件包\"}\\n'.encode('utf-8'))\n"
            "os.write(fd, '{\"percent\": 42, \"text\": \"正在下载软件包\"}\\n'.encode('utf-8'))\n"
            "sys.stdout.write('tool stdout\\n')\n"
            "sys.stderr.write('tool stderr\\n')\n"
        )
        self._install("prog", make_manifest("prog", progress=True),
                      {"main.py": child})
        prd, pwr = os.pipe()
        try:
            code, out, err = self.env.run(
                "run", "prog", stdin="{}",
                extra_env={"WMB_TOOL_PROGRESS_FD": str(pwr)}, pass_fds=[pwr])
            self.assertEqual(code, 0, err)
            self.assertIn("tool stdout", out)
            self.assertIn("tool stderr", err)
            self.assertNotIn('"percent"', out)
            os.close(pwr)
            raw = os.read(prd, 65536).decode("utf-8")
            lines = [json.loads(x) for x in raw.splitlines() if x.strip()]
            self.assertEqual(lines, [
                {"percent": 5, "text": "正在下载软件包"},
                {"percent": 42, "text": "正在下载软件包"},
            ])
        finally:
            os.close(prd)

    def test_progress_json_envelope_not_polluted(self):
        child = (
            "import os, sys, json\n"
            "fd = int(os.environ['WMB_PROGRESS_FD'])\n"
            "os.write(fd, '{\"percent\": 7, \"text\": \"正在安装软件包\"}\\n'.encode('utf-8'))\n"
            "print(json.dumps({'ok': True, 'output': 'envelope-ok', 'isError': False,\n"
            "                   'media': [], 'artifact': ''}))\n"
        )
        self._install("prog", make_manifest("prog", output="json", progress=True),
                      {"main.py": child})
        prd, pwr = os.pipe()
        try:
            code, out, err = self.env.run(
                "run", "prog", stdin="{}",
                extra_env={"WMB_TOOL_PROGRESS_FD": str(pwr)}, pass_fds=[pwr])
            self.assertEqual(code, 0, err)
            envelope = json.loads(out)
            self.assertEqual(envelope["output"], "envelope-ok")
            self.assertNotIn("percent", out)
            os.close(pwr)
            raw = os.read(prd, 65536).decode("utf-8")
            self.assertEqual(json.loads(raw.strip()),
                             {"percent": 7, "text": "正在安装软件包"})
        finally:
            os.close(prd)

    def test_progress_false_does_not_inject_fd(self):
        child = (
            "import os, sys\n"
            "sys.stdout.write('FD=' + os.environ.get('WMB_PROGRESS_FD', 'none'))\n"
        )
        self._install("plain", make_manifest("plain", progress=False),
                      {"main.py": child})
        code, out, err = self.env.run("run", "plain", stdin="{}")
        self.assertEqual(code, 0, err)
        self.assertIn("FD=none", out)

    def test_invalid_progress_lines_ignored(self):
        child = (
            "import os, sys\n"
            "fd = int(os.environ['WMB_PROGRESS_FD'])\n"
            "os.write(fd, b'not-json\\n')\n"
            "os.write(fd, b'{\"percent\": \"x\", \"text\": \"bad\"}\\n')\n"
            "os.write(fd, b'{\"percent\": 3, \"text\": 123}\\n')\n"
            "os.write(fd, b'{\"percent\": 9, \"text\": \"ok\"}\\n')\n"
            "os.write(fd, b'{\"percent\": 11}\\n')\n"
        )
        self._install("prog", make_manifest("prog", progress=True),
                      {"main.py": child})
        prd, pwr = os.pipe()
        try:
            code, out, err = self.env.run(
                "run", "prog", stdin="{}",
                extra_env={"WMB_TOOL_PROGRESS_FD": str(pwr)}, pass_fds=[pwr])
            self.assertEqual(code, 0, err)
            os.close(pwr)
            raw = os.read(prd, 65536).decode("utf-8")
            lines = [json.loads(x) for x in raw.splitlines() if x.strip()]
            self.assertEqual(lines, [{"percent": 9, "text": "ok"}])
        finally:
            os.close(prd)

    def test_parent_fd_unavailable_silent(self):
        self._install("prog", make_manifest("prog", progress=True),
                      {"main.py": "import sys; sys.stdout.write('ok')\n"})
        code, out, err = self.env.run(
            "run", "prog", stdin="{}",
            extra_env={"WMB_TOOL_PROGRESS_FD": "999"})
        self.assertEqual(code, 0, err)
        self.assertIn("ok", out)

    def test_progress_timeout_kills_and_keeps_forwarded(self):
        child = (
            "import os, sys, time\n"
            "fd = int(os.environ['WMB_PROGRESS_FD'])\n"
            "os.write(fd, '{\"percent\": 1, \"text\": \"正在准备\"}\\n'.encode('utf-8'))\n"
            "time.sleep(2)\n"
        )
        self._install("prog", make_manifest("prog", progress=True, timeoutSec=1),
                      {"main.py": child})
        prd, pwr = os.pipe()
        try:
            code, out, err = self.env.run(
                "run", "prog", stdin="{}",
                extra_env={"WMB_TOOL_PROGRESS_FD": str(pwr)}, pass_fds=[pwr])
            self.assertEqual(code, 124)
            self.assertIn("超时", err)
            os.close(pwr)
            raw = os.read(prd, 65536).decode("utf-8")
            self.assertIn("正在准备", raw)
        finally:
            os.close(prd)

    def test_validate_progress_non_bool_fails(self):
        manifest = make_manifest("demo", progress="yes")
        pkg = make_package(self.root, "demo", manifest)
        code, _, err = self.env.run("validate", pkg)
        self.assertNotEqual(code, 0)
        self.assertIn("progress 必须是布尔值", err)


class PreloadSmokeTests(unittest.TestCase):
    def setUp(self):
        self.env = ToolEnv()

    def tearDown(self):
        self.env.cleanup()

    def test_preload_validate_all(self):
        self.assertEqual(56, len(PRELOAD_TOOLS))
        for name in PRELOAD_TOOLS:
            pkg = os.path.join(PRELOAD, name)
            code, out, err = self.env.run("validate", pkg)
            self.assertEqual(code, 0, "%s: %s" % (name, err))
            self.assertIn("OK\t%s\t" % name, out)

    def _install_all(self):
        for name in PRELOAD_TOOLS:
            pkg = os.path.join(PRELOAD, name)
            code, _, err = self.env.run("install", pkg, "--scope", "global")
            self.assertEqual(code, 0, "%s: %s" % (name, err))

    def test_preload_manifest_fields(self):
        expected = {
            "list_tools": dict(readOnly=True, stateChange=False, approval="never",
                               group="环境与命令", timeoutSec=30),
            "shell": dict(readOnly=False, stateChange=True, approval="always",
                          group="环境与命令", timeoutSec=130),
            "read_file": dict(readOnly=True, stateChange=False, approval="never",
                              group="文件", timeoutSec=60),
            "write_file": dict(readOnly=False, stateChange=True, approval="always",
                                group="文件", timeoutSec=60),
            "list_dir": dict(readOnly=True, stateChange=False, approval="never",
                             group="文件", timeoutSec=60),
            "delete_path": dict(readOnly=False, stateChange=True, approval="always",
                                group="文件", timeoutSec=60),
            "search_files": dict(readOnly=True, stateChange=False, approval="never",
                                 group="文件", timeoutSec=90),
            "extract_data": dict(readOnly=True, stateChange=False, approval="never",
                                 group="网页与数据", timeoutSec=60),
            "http_request": dict(readOnly=False, stateChange=False, approval="always",
                                 group="网页与数据", timeoutSec=70),
            "download_file": dict(readOnly=False, stateChange=True, approval="always",
                                  group="网页与数据", timeoutSec=100),
            "web_fetch": dict(readOnly=True, stateChange=False, approval="never",
                              group="网页与数据", timeoutSec=100),
            "web_search": dict(readOnly=True, stateChange=False, approval="never",
                               group="网页与数据", timeoutSec=300),
            "edit_file": dict(readOnly=False, stateChange=True, approval="always",
                              group="文件", timeoutSec=60),
            "apply_patch": dict(readOnly=False, stateChange=True, approval="always",
                                group="文件", timeoutSec=90),
            "make_dir": dict(readOnly=False, stateChange=True, approval="always",
                             group="文件", timeoutSec=60),
            "copy_path": dict(readOnly=False, stateChange=True, approval="always",
                              group="文件", timeoutSec=60),
            "move_path": dict(readOnly=False, stateChange=True, approval="always",
                              group="文件", timeoutSec=60),
            "find_files": dict(readOnly=True, stateChange=False, approval="never",
                               group="文件", timeoutSec=90),
            "stat_path": dict(readOnly=True, stateChange=False, approval="never",
                              group="文件", timeoutSec=60),
            "chmod_path": dict(readOnly=False, stateChange=True, approval="always",
                               group="文件", timeoutSec=60),
            "diff_file": dict(readOnly=True, stateChange=False, approval="never",
                              group="文件", timeoutSec=90),
            "todo": dict(readOnly=False, stateChange=True, approval="never",
                         group="记忆与任务", timeoutSec=60),
            "scratch": dict(readOnly=False, stateChange=True,
                            approval={"mode": "action", "param": "action", "values": ["clear"]},
                            group="记忆与任务", timeoutSec=60),
            "task_memory": dict(readOnly=False, stateChange=True, approval="never",
                                group="记忆与任务", timeoutSec=60),
            "memory_search": dict(readOnly=True, stateChange=False, approval="never",
                                  group="记忆与任务", timeoutSec=120),
            "memory_save": dict(readOnly=False, stateChange=True,
                                approval={"mode": "action", "param": "scope", "values": ["global"]},
                                group="记忆与任务", timeoutSec=90),
            "memory_review": dict(readOnly=False, stateChange=True,
                                  approval={"mode": "action", "param": "action", "values": ["delete", "approve"]},
                                  group="记忆与任务", timeoutSec=90),
            "memory_schema": dict(readOnly=True, stateChange=False, approval="never",
                                  group="记忆与任务", timeoutSec=300),
            "checkpoint": dict(readOnly=False, stateChange=True,
                               approval={"mode": "action", "param": "action", "values": ["restore"]},
                               group="记忆与任务", timeoutSec=420),
            "workspace_status": dict(readOnly=True, stateChange=False, approval="never",
                                     group="记忆与任务", timeoutSec=180, runAs="unprivileged"),
            "math_calc": dict(readOnly=True, stateChange=False, approval="never",
                              group="数学", timeoutSec=60),
            "math_verify": dict(readOnly=True, stateChange=False, approval="never",
                                group="数学", timeoutSec=90),
            "unit_convert": dict(readOnly=True, stateChange=False, approval="never",
                                 group="数学", timeoutSec=30),
            "math_algebra": dict(readOnly=True, stateChange=False, approval="never",
                                 group="数学", timeoutSec=60),
            "math_solve": dict(readOnly=True, stateChange=False, approval="never",
                               group="数学", timeoutSec=90),
            "math_calculus": dict(readOnly=True, stateChange=False, approval="never",
                                  group="数学", timeoutSec=90),
            "math_discrete": dict(readOnly=True, stateChange=False, approval="never",
                                  group="数学", timeoutSec=60),
            "math_optimize": dict(readOnly=True, stateChange=False, approval="never",
                                  group="数学", timeoutSec=60),
            "math_linalg": dict(readOnly=True, stateChange=False, approval="never",
                                group="数学", timeoutSec=60),
            "math_stats": dict(readOnly=True, stateChange=False, approval="never",
                               group="数学", timeoutSec=60),
            "math_plot": dict(readOnly=True, stateChange=False, approval="never",
                              group="数学", timeoutSec=90),
            "data_chart": dict(readOnly=True, stateChange=False, approval="never",
                               group="数学", timeoutSec=60),
            "math_geometry2d": dict(readOnly=True, stateChange=False, approval="never",
                                    group="数学", timeoutSec=60),
            "math_solid": dict(readOnly=True, stateChange=False, approval="never",
                               group="数学", timeoutSec=90),
            "apk_tool": dict(readOnly=False, stateChange=True,
                             approval={"mode": "action", "param": "action",
                                       "values": ["install", "update"]},
                             group="环境与命令", timeoutSec=250,
                             output="text", progress=True),
            "attachment_list": dict(readOnly=True, stateChange=False, approval="never",
                                   group="附件与文件", timeoutSec=60, output="json"),
            "attachment_inspect": dict(readOnly=True, stateChange=False, approval="never",
                                      group="附件与文件", timeoutSec=60, output="json"),
            "attachment_extract": dict(readOnly=True, stateChange=False, approval="never",
                                       group="附件与文件", timeoutSec=120, output="json"),
            "attachment_read": dict(readOnly=True, stateChange=False, approval="never",
                                    group="附件与文件", timeoutSec=60, output="json"),
            "attachment_import": dict(readOnly=False, stateChange=True, approval="always",
                                      group="附件与文件", timeoutSec=60, output="json"),
            "document_extract": dict(readOnly=True, stateChange=False, approval="never",
                                     group="附件与文件", timeoutSec=120, output="json"),
            "image_slice": dict(readOnly=True, stateChange=False, approval="never",
                                group="附件与文件", timeoutSec=120, output="json"),
            "video_frames": dict(readOnly=True, stateChange=False, approval="never",
                                 group="附件与文件", timeoutSec=180, output="json"),
            "job": dict(readOnly=False, stateChange=True,
                        approval={"mode": "action", "param": "action", "values": ["start"]},
                        group="环境与命令", timeoutSec=60, output="json"),
            "ask_user": dict(readOnly=False, stateChange=False, approval="never",
                             group="会话控制", timeoutSec=60, output="json"),
            "context_compress": dict(readOnly=False, stateChange=False, approval="never",
                                     group="会话控制", timeoutSec=60, output="json"),
        }
        for name, want in expected.items():
            with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as f:
                manifest = json.load(f)
            for key, value in want.items():
                self.assertEqual(manifest[key], value, "%s.%s" % (name, key))
            self.assertEqual(manifest["runtime"], "python3")
            self.assertEqual(manifest["entry"], "main.py")
        for json_tool in ("web_search", "math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve", "math_calculus", "math_discrete", "math_optimize", "math_linalg", "math_stats", "math_plot", "data_chart", "math_geometry2d", "math_solid", "attachment_list", "attachment_inspect", "attachment_extract", "attachment_read", "attachment_import", "document_extract", "image_slice", "video_frames", "job", "ask_user", "context_compress"):
            with open(os.path.join(PRELOAD, json_tool, "tool.json"), encoding="utf-8") as f:
                self.assertEqual(json.load(f)["output"], "json", json_tool)

    def test_preload_smoke_workflow(self):
        self._install_all()

        # write → read → search → list → delete
        code, out, err = self.env.run(
            "run", "write_file",
            stdin=json.dumps({"path": "note.txt",
                              "content": "alpha line one\nbeta line\nalpha again\n"}))
        self.assertEqual(code, 0, err)
        self.assertIn("写入", out)

        code, out, err = self.env.run("run", "read_file", stdin='{"path": "note.txt"}')
        self.assertEqual(code, 0, err)
        self.assertIn("alpha line one", out)
        self.assertIn("共 3 行", out)

        code, out, err = self.env.run("run", "search_files", stdin='{"pattern": "alpha"}')
        self.assertEqual(code, 0, err)
        self.assertIn("alpha", out)
        self.assertIn("2 处匹配", out)

        code, out, err = self.env.run("run", "list_dir", stdin="{}")
        self.assertEqual(code, 0, err)
        self.assertIn("note.txt", out)

        code, out, err = self.env.run("run", "delete_path", stdin='{"path": "note.txt"}')
        self.assertEqual(code, 0, err)
        self.assertIn("已在容器内删除", out)

        # shell 跑 echo
        code, out, err = self.env.run("run", "shell", stdin='{"command": "echo hi"}')
        self.assertEqual(code, 0, err)
        self.assertIn("退出码 0", out)
        self.assertIn("hi", out)

        # list_tools 不崩
        code, out, err = self.env.run("run", "list_tools", stdin="{}")
        self.assertEqual(code, 0, err)
        self.assertIn("容器内可用工具", out)

    def test_preload_shell_failure_exit1(self):
        self._install_all()
        code, out, _ = self.env.run("run", "shell", stdin='{"command": "exit 3"}')
        self.assertEqual(code, 1)
        self.assertIn("退出码 3", out)


if __name__ == "__main__":
    unittest.main(verbosity=2)
