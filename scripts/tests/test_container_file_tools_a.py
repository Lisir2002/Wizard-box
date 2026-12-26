#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""文件类容器原生工具包自测（Python3 标准库 unittest）。

覆盖：
- edit_file：唯一替换 / 多匹配拒绝 / replace_all / old==new / 未命中 /
  缺失参数 / 二进制 / 非 UTF-8 / 过大 / 读取失败文案 / 路径越界；
- apply_patch：新增 / 删除 / 修改 / 移动 / 锚点 / 多 hunk / 末尾换行 /
  失败不落盘 / 非法格式 / 超 128KB / 多文件顺序 / 路径与 /root 保护；
- make_dir：嵌套创建 / 已存在 / 越界拒绝 / 文件占用；
- copy_path：文件 / 目录递归 / 目标已存在目录 / 覆盖文件 / 断链 / 缺失 / 保护；
- move_path：重命名 / 进入已存在目录 / 覆盖文件 / 缺失 / 保护；
- wmb-tool：5 个包 validate，以及 install + run 端到端。

不访问网络。运行：
  python3 scripts/tests/test_container_file_tools_a.py
"""

import importlib.util
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import uuid

sys.dont_write_bytecode = True

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
PY = sys.executable

FILE_TOOLS = ["edit_file", "apply_patch", "make_dir", "copy_path", "move_path"]


# ---------------------------------------------------------------------------
# 加载与调用
# ---------------------------------------------------------------------------

def load_tool_module(name):
    path = os.path.join(PRELOAD, name, "main.py")
    module_name = "wmb_preload_%s_%s" % (name, uuid.uuid4().hex)
    spec = importlib.util.spec_from_file_location(module_name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


def run_main(module, args):
    old_stdin, old_stdout, old_stderr = sys.stdin, sys.stdout, sys.stderr
    sys.stdin = io.StringIO(json.dumps(args, ensure_ascii=False))
    out, err = io.StringIO(), io.StringIO()
    sys.stdout, sys.stderr = out, err
    code = 0
    try:
        module.main()
    except SystemExit as exc:
        if isinstance(exc.code, int):
            code = exc.code
        elif exc.code is None:
            code = 0
        else:
            code = 1
    finally:
        sys.stdin, sys.stdout, sys.stderr = old_stdin, old_stdout, old_stderr
    return code, out.getvalue(), err.getvalue()


class FileToolsBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-filetools.")
        os.environ["WMB_WORK_HOME"] = self.tmp
        self._modules = {}

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def load(self, name):
        if name not in self._modules:
            self._modules[name] = load_tool_module(name)
        return self._modules[name]

    def run_tool(self, name, args):
        return run_main(self.load(name), args)

    def write(self, rel, content=None, binary=None):
        path = os.path.join(self.tmp, rel)
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        if binary is not None:
            with open(path, "wb") as f:
                f.write(binary)
        else:
            with open(path, "w", encoding="utf-8") as f:
                f.write(content)
        return path

    def exists(self, rel):
        return os.path.exists(os.path.join(self.tmp, rel)) or os.path.islink(
            os.path.join(self.tmp, rel))

    def read_text(self, rel):
        with open(os.path.join(self.tmp, rel), encoding="utf-8") as f:
            return f.read()


# ---------------------------------------------------------------------------
# edit_file
# ---------------------------------------------------------------------------

class EditFileTests(FileToolsBase):
    def test_replace_single_success(self):
        self.write("f.txt", "alpha\nbeta\ngamma\n")
        code, out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "beta", "new_text": "BETA"})
        self.assertEqual(code, 0, err)
        self.assertIn("已在容器内编辑 f.txt：替换 1 处（4 字符 → 4 字符）", out)
        self.assertEqual(self.read_text("f.txt"), "alpha\nBETA\ngamma\n")

    def test_multiple_match_rejected(self):
        self.write("f.txt", "a a a\n")
        code, _out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "a", "new_text": "b"})
        self.assertEqual(code, 1)
        self.assertIn("出现了 3 次", err)
        self.assertEqual(self.read_text("f.txt"), "a a a\n")

    def test_replace_all(self):
        self.write("f.txt", "a a a\n")
        code, out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "a", "new_text": "b", "replace_all": True})
        self.assertEqual(code, 0, err)
        self.assertIn("替换 3 处", out)
        self.assertEqual(self.read_text("f.txt"), "b b b\n")

    def test_old_equals_new(self):
        self.write("f.txt", "same\n")
        code, _out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "same", "new_text": "same"})
        self.assertEqual(code, 1)
        self.assertIn("old_text 和 new_text 相同", err)

    def test_not_found(self):
        self.write("f.txt", "alpha\n")
        code, _out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "zzz", "new_text": "x"})
        self.assertEqual(code, 1)
        self.assertIn("没有找到与 old_text 完全匹配的文本", err)

    def test_missing_args(self):
        code, _out, err = self.run_tool("edit_file", {"path": "", "old_text": "", "new_text": ""})
        self.assertEqual(code, 1)
        self.assertIn("路径不能为空", err)
        code, _out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "", "new_text": "x"})
        self.assertEqual(code, 1)
        self.assertIn("old_text 不能为空", err)

    def test_binary_file_rejected(self):
        self.write("f.bin", binary=b"abc\x00def")
        code, _out, err = self.run_tool("edit_file", {
            "path": "f.bin", "old_text": "abc", "new_text": "x"})
        self.assertEqual(code, 1)
        self.assertIn("二进制内容", err)

    def test_non_utf8_rejected(self):
        self.write("f.txt", binary=b"abc\xff\xfe")
        code, _out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "abc", "new_text": "x"})
        self.assertEqual(code, 1)
        self.assertIn("不是有效的 UTF-8 文本", err)

    def test_file_too_large(self):
        self.write("big.txt", binary=b"x" * (32768 + 1))
        code, _out, err = self.run_tool("edit_file", {
            "path": "big.txt", "old_text": "x", "new_text": "y"})
        self.assertEqual(code, 1)
        self.assertIn("文件过大（超过 32768 字节）", err)

    def test_read_missing_and_not_regular(self):
        code, _out, err = self.run_tool("edit_file", {
            "path": "nope.txt", "old_text": "a", "new_text": "b"})
        self.assertEqual(code, 1)
        self.assertIn("读取待编辑文件失败：nope.txt", err)
        self.assertIn("文件不存在：", err)

        self.write("dir/a.txt", "x")
        code, _out, err = self.run_tool("edit_file", {
            "path": "dir", "old_text": "a", "new_text": "b"})
        self.assertEqual(code, 1)
        self.assertIn("不是普通文件：", err)

    def test_new_text_too_large(self):
        self.write("f.txt", "alpha\n")
        mod = self.load("edit_file")
        mod.WRITE_MAX_BYTES = 10
        code, _out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "alpha", "new_text": "12345678901"})
        self.assertEqual(code, 1)
        self.assertIn("new_text 过大", err)

    def test_result_too_large(self):
        self.write("f.txt", "a\n")
        mod = self.load("edit_file")
        mod.WRITE_MAX_BYTES = 10
        code, _out, err = self.run_tool("edit_file", {
            "path": "f.txt", "old_text": "a", "new_text": "1234567890"})
        self.assertEqual(code, 1)
        self.assertIn("编辑后的文件过大", err)

    def test_traversal_rejected(self):
        for bad in ["../escape.txt", "/etc/escape.txt", "sub/../../escape.txt"]:
            code, _out, err = self.run_tool("edit_file", {
                "path": bad, "old_text": "a", "new_text": "b"})
            self.assertEqual(code, 1, bad)
            self.assertIn("路径不合法", err)
        self.assertFalse(os.path.exists(os.path.join(os.path.dirname(self.tmp), "escape.txt")))
        code, _out, err = self.run_tool("edit_file", {
            "path": "line\nbreak.txt", "old_text": "a", "new_text": "b"})
        self.assertEqual(code, 1)
        self.assertIn("路径不合法", err)


# ---------------------------------------------------------------------------
# make_dir
# ---------------------------------------------------------------------------

class MakeDirTests(FileToolsBase):
    def test_nested_success(self):
        code, out, err = self.run_tool("make_dir", {"path": "a/b/c"})
        self.assertEqual(code, 0, err)
        self.assertIn("已创建文件夹：a/b/c", out)
        self.assertTrue(os.path.isdir(os.path.join(self.tmp, "a/b/c")))

    def test_existing_dir_ok(self):
        os.makedirs(os.path.join(self.tmp, "exist"))
        code, out, err = self.run_tool("make_dir", {"path": "exist"})
        self.assertEqual(code, 0, err)
        self.assertIn("已创建文件夹：exist", out)

    def test_traversal_rejected(self):
        for bad in ["../evil", "/etc/evil"]:
            code, _out, err = self.run_tool("make_dir", {"path": bad})
            self.assertEqual(code, 1, bad)
            self.assertIn("路径不合法", err)
        self.assertFalse(os.path.exists(os.path.join(os.path.dirname(self.tmp), "evil")))

    def test_conflict_with_file(self):
        self.write("file.txt", "x")
        code, _out, err = self.run_tool("make_dir", {"path": "file.txt"})
        self.assertEqual(code, 1)
        self.assertIn("创建文件夹失败：file.txt", err)

    def test_home_allowed(self):
        code, out, err = self.run_tool("make_dir", {"path": self.tmp})
        self.assertEqual(code, 0, err)


# ---------------------------------------------------------------------------
# copy_path
# ---------------------------------------------------------------------------

class CopyPathTests(FileToolsBase):
    def test_copy_file_success(self):
        self.write("src/a.txt", "hello\n")
        code, out, err = self.run_tool("copy_path", {
            "source": "src/a.txt", "destination": "dst/b.txt"})
        self.assertEqual(code, 0, err)
        self.assertIn("已在容器内复制：src/a.txt → dst/b.txt", out)
        self.assertEqual(self.read_text("dst/b.txt"), "hello\n")

    def test_copy_dir_recursive(self):
        self.write("tree/nested/a.txt", "a\n")
        self.write("tree/nested/b.txt", "b\n")
        os.symlink("a.txt", os.path.join(self.tmp, "tree", "nested", "link"))
        code, _out, err = self.run_tool("copy_path", {
            "source": "tree", "destination": "copy", "recursive": True})
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("copy/nested/a.txt"), "a\n")
        self.assertEqual(self.read_text("copy/nested/b.txt"), "b\n")
        self.assertTrue(os.path.islink(os.path.join(self.tmp, "copy", "nested", "link")))
        self.assertEqual(os.readlink(os.path.join(self.tmp, "copy", "nested", "link")), "a.txt")

    def test_copy_dir_without_recursive_fails(self):
        os.makedirs(os.path.join(self.tmp, "tree"))
        code, _out, err = self.run_tool("copy_path", {
            "source": "tree", "destination": "copy"})
        self.assertEqual(code, 1)
        self.assertIn("复制失败：tree", err)
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "copy")))

    def test_copy_into_existing_dir(self):
        self.write("src/a.txt", "a\n")
        os.makedirs(os.path.join(self.tmp, "dst"))
        code, out, err = self.run_tool("copy_path", {
            "source": "src/a.txt", "destination": "dst"})
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("dst/a.txt"), "a\n")

    def test_overwrite_existing_file(self):
        self.write("src/a.txt", "new\n")
        self.write("dst/a.txt", "old\n")
        code, _out, err = self.run_tool("copy_path", {
            "source": "src/a.txt", "destination": "dst/a.txt"})
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("dst/a.txt"), "new\n")

    def test_dangling_symlink_preserved(self):
        self.write("real.txt", "x\n")
        os.symlink("missing-target", os.path.join(self.tmp, "link"))
        code, _out, err = self.run_tool("copy_path", {
            "source": "link", "destination": "link2"})
        self.assertEqual(code, 0, err)
        self.assertTrue(os.path.islink(os.path.join(self.tmp, "link2")))
        self.assertEqual(os.readlink(os.path.join(self.tmp, "link2")), "missing-target")

    def test_missing_source(self):
        code, _out, err = self.run_tool("copy_path", {
            "source": "nope", "destination": "dst"})
        self.assertEqual(code, 1)
        self.assertIn("源路径不存在：", err)

    def test_empty_and_invalid(self):
        code, _out, err = self.run_tool("copy_path", {"source": "", "destination": "x"})
        self.assertEqual(code, 1)
        self.assertIn("源路径和目标路径都不能为空", err)
        code, _out, err = self.run_tool("copy_path", {
            "source": "../x", "destination": "y"})
        self.assertEqual(code, 1)
        self.assertIn("源路径不合法", err)
        code, _out, err = self.run_tool("copy_path", {
            "source": "x", "destination": "../y"})
        self.assertEqual(code, 1)
        self.assertIn("目标路径不合法", err)

    def test_home_source_rejected(self):
        code, _out, err = self.run_tool("copy_path", {
            "source": self.tmp, "destination": "elsewhere"})
        self.assertEqual(code, 1)
        self.assertIn("不能直接复制整个工作目录 /root", err)


# ---------------------------------------------------------------------------
# move_path
# ---------------------------------------------------------------------------

class MovePathTests(FileToolsBase):
    def test_rename_success(self):
        self.write("a.txt", "x\n")
        code, out, err = self.run_tool("move_path", {"source": "a.txt", "destination": "b.txt"})
        self.assertEqual(code, 0, err)
        self.assertIn("已在容器内移动：a.txt → b.txt", out)
        self.assertFalse(self.exists("a.txt"))
        self.assertEqual(self.read_text("b.txt"), "x\n")

    def test_move_into_existing_dir(self):
        self.write("a.txt", "x\n")
        os.makedirs(os.path.join(self.tmp, "dst"))
        code, _out, err = self.run_tool("move_path", {"source": "a.txt", "destination": "dst"})
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("dst/a.txt"), "x\n")

    def test_overwrite_existing_file(self):
        self.write("src/a.txt", "new\n")
        self.write("dst/a.txt", "old\n")
        code, _out, err = self.run_tool("move_path", {
            "source": "src/a.txt", "destination": "dst/a.txt"})
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("dst/a.txt"), "new\n")

    def test_missing_source(self):
        code, _out, err = self.run_tool("move_path", {"source": "nope", "destination": "x"})
        self.assertEqual(code, 1)
        self.assertIn("源路径不存在：", err)

    def test_empty_and_invalid(self):
        code, _out, err = self.run_tool("move_path", {"source": "", "destination": "x"})
        self.assertEqual(code, 1)
        self.assertIn("源路径和目标路径都不能为空", err)
        code, _out, err = self.run_tool("move_path", {"source": "../x", "destination": "y"})
        self.assertEqual(code, 1)
        self.assertIn("源路径不合法", err)
        code, _out, err = self.run_tool("move_path", {"source": "x", "destination": "../y"})
        self.assertEqual(code, 1)
        self.assertIn("目标路径不合法", err)

    def test_home_rejected(self):
        code, _out, err = self.run_tool("move_path", {"source": self.tmp, "destination": "x"})
        self.assertEqual(code, 1)
        self.assertIn("不能移动或覆盖整个工作目录 /root", err)
        code, _out, err = self.run_tool("move_path", {"source": "x", "destination": self.tmp})
        self.assertEqual(code, 1)
        self.assertIn("不能移动或覆盖整个工作目录 /root", err)


# ---------------------------------------------------------------------------
# apply_patch
# ---------------------------------------------------------------------------

PATCH_HEADER = "*** Begin Patch"
PATCH_FOOTER = "*** End Patch"


def make_patch(body):
    return PATCH_HEADER + "\n" + body.rstrip("\n") + "\n" + PATCH_FOOTER


class ApplyPatchTests(FileToolsBase):
    def apply(self, patch):
        return self.run_tool("apply_patch", {"patch": patch})

    def test_add_update_delete_success(self):
        self.write("f.txt", "line1\nline2\nline3\n")
        patch = make_patch(
            "*** Add File: new.txt\n+added line\n"
            "*** Update File: f.txt\n@@ line2\n-line2\n+LINE2\n"
            "*** Delete File: f.txt")
        code, out, err = self.apply(patch)
        self.assertEqual(code, 0, err)
        self.assertIn("已在容器内应用补丁（3 项操作）：", out)
        self.assertIn("新增 new.txt", out)
        self.assertIn("修改 f.txt", out)
        self.assertIn("删除 f.txt", out)
        self.assertEqual(self.read_text("new.txt"), "added line\n")
        self.assertFalse(self.exists("f.txt"))

    def test_add_empty_content_line_allowed(self):
        patch = make_patch("*** Add File: e.txt\n+line1\n+\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("e.txt"), "line1\n\n")

    def test_move_file(self):
        self.write("old.txt", "hello\n")
        patch = make_patch("*** Update File: old.txt\n*** Move to: new.txt\n")
        code, out, err = self.apply(patch)
        self.assertEqual(code, 0, err)
        self.assertIn("移动 old.txt → new.txt", out)
        self.assertFalse(self.exists("old.txt"))
        self.assertEqual(self.read_text("new.txt"), "hello\n")

    def test_anchor_and_multi_hunk(self):
        self.write("f.txt", "apple\nbanana\ncherry\n")
        patch = make_patch(
            "*** Update File: f.txt\n"
            "@@ banana\n-banana\n+BANANA\n"
            "@@ cherry\n-cherry\n+CHERRY\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("f.txt"), "apple\nBANANA\nCHERRY\n")

    def test_anchor_not_found(self):
        self.write("f.txt", "one\ntwo\nthree\n")
        patch = make_patch("*** Update File: f.txt\n@@ nope\n-two\n+TWO\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("找不到锚点", err)

    def test_trailing_newline_preserved(self):
        self.write("f.txt", "one\ntwo\nthree\n")
        patch = make_patch(
            "*** Update File: f.txt\n@@ two\n-two\n+TWO\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("f.txt"), "one\nTWO\nthree\n")

    def test_failure_does_not_write_partial(self):
        patch = make_patch(
            "*** Add File: new.txt\n+added\n"
            "*** Delete File: missing.txt\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("删除失败：文件不存在（missing.txt）", err)
        self.assertFalse(self.exists("new.txt"))

    def test_illegal_format(self):
        code, _out, err = self.apply("not a patch")
        self.assertEqual(code, 1)
        self.assertIn("补丁解析失败", err)

        code, _out, err = self.apply(make_patch("*** Add File: a.txt\n-bad\n"))
        self.assertEqual(code, 1)
        self.assertIn("内容行必须以 + 开头", err)

        code, _out, err = self.apply(make_patch("*** Mystery File: x\n"))
        self.assertEqual(code, 1)
        self.assertIn("无法识别的补丁操作", err)

    def test_file_too_large(self):
        self.write("big.txt", binary=b"x" * (128 * 1024 + 1))
        patch = make_patch("*** Update File: big.txt\n-x\n+ y\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("131072", err)

    def test_multi_file_order(self):
        self.write("a.txt", "a\n")
        patch = make_patch(
            "*** Add File: b.txt\n+b\n"
            "*** Update File: a.txt\n@@ a\n-a\n+A\n")
        code, out, err = self.apply(patch)
        self.assertEqual(code, 0, err)
        self.assertEqual(self.read_text("a.txt"), "A\n")
        self.assertEqual(self.read_text("b.txt"), "b\n")

    def test_invalid_path(self):
        patch = make_patch("*** Add File: ../escape.txt\n+x\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("补丁路径不合法：../escape.txt", err)
        self.assertFalse(os.path.exists(os.path.join(os.path.dirname(self.tmp), "escape.txt")))

        patch = make_patch("*** Add File: /etc/evil.txt\n+x\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("补丁路径不合法", err)

    def test_add_existing_rejected(self):
        self.write("a.txt", "old\n")
        patch = make_patch("*** Add File: a.txt\n+new\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("新增失败：路径已存在（a.txt）", err)
        self.assertEqual(self.read_text("a.txt"), "old\n")

    def test_delete_missing_rejected(self):
        patch = make_patch("*** Delete File: missing.txt\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("删除失败：文件不存在（missing.txt）", err)

    def test_update_missing_rejected(self):
        patch = make_patch("*** Update File: missing.txt\n@@ x\n-x\n+y\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("修改失败：文件不存在（missing.txt）", err)

    def test_move_target_exists_rejected(self):
        self.write("a.txt", "a\n")
        self.write("b.txt", "b\n")
        patch = make_patch("*** Update File: a.txt\n*** Move to: b.txt\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("移动失败：目标已存在（b.txt）", err)

    def test_home_protected(self):
        home = self.tmp
        cases = [
            "*** Add File: %s\n+x\n" % home,
            "*** Delete File: %s\n" % home,
            "*** Update File: %s\n@@ x\n-x\n+y\n" % home,
            "*** Update File: a.txt\n*** Move to: %s\n" % home,
        ]
        self.write("a.txt", "a\n")
        for body in cases:
            code, _out, err = self.apply(make_patch(body))
            self.assertEqual(code, 1, body)
            self.assertIn("/root", err)

    def test_non_utf8_and_binary_target(self):
        self.write("bad.txt", binary=b"abc\xff\xfe")
        patch = make_patch("*** Update File: bad.txt\n@@ abc\n-abc\n+x\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("文件不是有效的 UTF-8 文本", err)

        self.write("bin.txt", binary=b"a\x00b")
        patch = make_patch("*** Update File: bin.txt\n@@ a\n-a\n+x\n")
        code, _out, err = self.apply(patch)
        self.assertEqual(code, 1)
        self.assertIn("文件包含二进制内容", err)


# ---------------------------------------------------------------------------
# wmb-tool 校验与端到端
# ---------------------------------------------------------------------------

class WmbToolTests(FileToolsBase):
    def test_validate_all_packages(self):
        for name in FILE_TOOLS:
            proc = subprocess.run(
                [PY, TOOL, "validate", os.path.join(PRELOAD, name)],
                capture_output=True, text=True)
            self.assertEqual(proc.returncode, 0, "%s: %s" % (name, proc.stderr))
            self.assertIn("OK", proc.stdout)

    def test_install_and_run_e2e(self):
        global_root = os.path.join(self.tmp, "global")
        workspace_root = os.path.join(self.tmp, "ws")
        cwd = os.path.join(self.tmp, "work")
        os.makedirs(cwd)
        env = dict(os.environ)
        env["WIZARD_GLOBAL_TOOLS"] = global_root
        env["WIZARD_WORKSPACE_TOOLS"] = workspace_root
        env["WIZARD_TOOL_CWD"] = cwd
        env["WMB_WORK_HOME"] = cwd

        install = subprocess.run(
            [PY, TOOL, "install", os.path.join(PRELOAD, "make_dir"), "--scope", "global"],
            capture_output=True, text=True, env=env)
        self.assertEqual(install.returncode, 0, install.stderr)

        run = subprocess.run(
            [PY, TOOL, "run", "make_dir"],
            input=json.dumps({"path": "hello/dir"}),
            capture_output=True, text=True, env=env)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertIn("已创建文件夹：hello/dir", run.stdout)
        self.assertTrue(os.path.isdir(os.path.join(cwd, "hello/dir")))


if __name__ == "__main__":
    unittest.main(verbosity=2)
