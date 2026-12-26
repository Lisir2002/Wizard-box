#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""文件类容器原生工具包自测（Python3 标准库 unittest）。

覆盖 chmod_path / find_files / stat_path / diff_file：
- 成功路径、失败路径、路径守卫、glob 语义、排序、分页、检查点快照与整工作区对比；
- 清单字段对齐 AgentTool.kt，wmb-tool validate 四个包，并经 install + run 端到端跑通。

所有文件操作落在临时 WMB_WORK_HOME 隔离目录，不访问网络。

运行：
  python3 scripts/tests/test_container_file_tools_b.py
"""

import importlib.util
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
import uuid

sys.dont_write_bytecode = True

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
PY = sys.executable

TOOL_NAMES = ["chmod_path", "find_files", "stat_path", "diff_file"]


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


def make_checkpoint(home, cid, files):
    """构造一个检查点快照；files 为 {相对路径: 文本内容}。"""
    ckdir = os.path.join(home, ".wizard-checkpoints", cid)
    os.makedirs(ckdir, exist_ok=True)
    tar_path = os.path.join(ckdir, "workspace.tar.gz")
    with tarfile.open(tar_path, "w:gz") as tar:
        for rel, content in files.items():
            data = content.encode("utf-8")
            info = tarfile.TarInfo("./" + rel)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    with open(os.path.join(ckdir, "info.txt"), "w", encoding="utf-8") as handle:
        handle.write("note=test\ncreated=2026-12-26 12:00:00\n")


class ToolTestBase(unittest.TestCase):
    TOOL_NAME = ""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-file-b-test.")
        self.home = os.path.join(self.tmp, "home")
        os.makedirs(self.home)
        self.old_env = {key: os.environ.get(key) for key in ("WMB_WORK_HOME",)}
        os.environ["WMB_WORK_HOME"] = self.home
        self.mod = load_tool_module(self.TOOL_NAME) if self.TOOL_NAME else None

    def tearDown(self):
        for key, value in self.old_env.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        shutil.rmtree(self.tmp, ignore_errors=True)

    def write(self, rel, content="x\n"):
        full = os.path.join(self.home, rel)
        directory = os.path.dirname(full)
        if directory:
            os.makedirs(directory, exist_ok=True)
        with open(full, "w", encoding="utf-8") as handle:
            handle.write(content)
        return full

    def run_tool(self, args):
        return run_main(self.mod, args)


# ---------------------------------------------------------------------------
# chmod_path
# ---------------------------------------------------------------------------

class ChmodTests(ToolTestBase):
    TOOL_NAME = "chmod_path"

    def test_数字模式修改成功(self):
        self.write("script.sh", "echo hi\n")
        code, out, err = self.run_tool({"path": "script.sh", "mode": "755"})
        self.assertEqual(0, code, err)
        self.assertIn("已在容器内修改权限：script.sh → 755", out)
        self.assertEqual(oct(os.stat(os.path.join(self.home, "script.sh")).st_mode & 0o7777),
                         "0o755")

    def test_符号模式修改成功(self):
        self.write("run.sh")
        code, out, err = self.run_tool({"path": "run.sh", "mode": "u+x"})
        self.assertEqual(0, code, err)
        self.assertIn("u+x", out)
        self.assertTrue(os.stat(os.path.join(self.home, "run.sh")).st_mode & 0o100)

    def test_递归修改目录(self):
        os.makedirs(os.path.join(self.home, "dir"))
        self.write("dir/inner.txt")
        code, out, err = self.run_tool({"path": "dir", "mode": "750", "recursive": True})
        self.assertEqual(0, code, err)
        self.assertIn("（递归）", out)
        self.assertEqual(oct(os.stat(os.path.join(self.home, "dir", "inner.txt")).st_mode & 0o7777),
                         "0o750")

    def test_拒绝修改工作目录本身(self):
        code, out, err = self.run_tool({"path": ".", "mode": "755"})
        self.assertEqual(1, code)
        self.assertIn("不能修改 /root 本身的权限", err)

    def test_非法模式被拒绝(self):
        self.write("f.txt")
        for bad in ("999", "", "abc", "77", "75555"):
            code, out, err = self.run_tool({"path": "f.txt", "mode": bad})
            self.assertEqual(1, code, "mode=%r" % bad)
            self.assertIn("权限模式不合法", err)

    def test_不存在路径报错(self):
        code, out, err = self.run_tool({"path": "missing.txt", "mode": "644"})
        self.assertEqual(1, code)
        self.assertIn("路径不存在", err)

    def test_越界路径被拒绝(self):
        code, out, err = self.run_tool({"path": "../etc", "mode": "644"})
        self.assertEqual(1, code)
        self.assertIn("路径不合法", err)


# ---------------------------------------------------------------------------
# find_files
# ---------------------------------------------------------------------------

class FindFilesTests(ToolTestBase):
    TOOL_NAME = "find_files"

    def setUp(self):
        super().setUp()
        self.write("a.kt")
        self.write("b.kt")
        self.write("src/c.kt")
        self.write("src/sub/d.md")
        self.write("docs/guide.md")
        self.write(".hidden.kt")
        os.makedirs(os.path.join(self.home, ".git"))
        self.write(".git/x.kt")
        os.makedirs(os.path.join(self.home, "node_modules"))
        self.write("node_modules/y.kt")
        self.write("sub/secret.kt")

    def names(self, out):
        return [line.split()[1] for line in out.splitlines() if line.startswith("[")]

    def test_星号匹配basename(self):
        code, out, err = self.run_tool({"pattern": "*.kt"})
        self.assertEqual(0, code, err)
        self.assertIn("a.kt", out)
        self.assertIn("b.kt", out)
        self.assertIn("src/c.kt", out)
        self.assertNotIn(".hidden.kt", out)
        self.assertNotIn(".git", out)
        self.assertNotIn("node_modules", out)

    def test_双星匹配相对路径(self):
        code, out, err = self.run_tool({"pattern": "**/*.md"})
        self.assertEqual(0, code, err)
        self.assertIn("src/sub/d.md", out)
        self.assertIn("docs/guide.md", out)

    def test_花括号展开(self):
        code, out, err = self.run_tool({"pattern": "{a,b}.kt"})
        self.assertEqual(0, code, err)
        self.assertIn("a.kt", out)
        self.assertIn("b.kt", out)
        self.assertNotIn("src/c.kt", out)

    def test_问号与字符类(self):
        code, out, err = self.run_tool({"pattern": "[ab].kt"})
        self.assertEqual(0, code, err)
        self.assertIn("a.kt", out)
        self.assertIn("b.kt", out)
        code, out, err = self.run_tool({"pattern": "[!ab].kt"})
        self.assertEqual(0, code, err)
        self.assertNotIn("a.kt", out)
        self.assertNotIn("b.kt", out)

    def test_include_hidden_contains_dotfiles(self):
        code, out, err = self.run_tool({"pattern": "*.kt", "include_hidden": True})
        self.assertEqual(0, code, err)
        self.assertIn(".hidden.kt", out)
        self.assertNotIn(".git", out)
        self.assertNotIn("node_modules", out)

    def test_type_file_dir_any(self):
        code, out, err = self.run_tool({"pattern": "*", "type": "dir"})
        self.assertEqual(0, code, err)
        self.assertIn("src", out)
        self.assertIn("[目录]", out)
        self.assertNotIn("a.kt", out)

        code, out, err = self.run_tool({"pattern": "*", "type": "file"})
        self.assertEqual(0, code, err)
        self.assertIn("[文件]", out)
        self.assertNotIn("[目录]", out)

        code, out, err = self.run_tool({"pattern": "*", "type": "any"})
        self.assertEqual(0, code, err)
        self.assertIn("[文件]", out)
        self.assertIn("[目录]", out)

    def test_非法类型报错(self):
        code, out, err = self.run_tool({"pattern": "*", "type": "symlink"})
        self.assertEqual(1, code)
        self.assertIn("type 只能是 file、dir 或 any", err)

    def test_按修改时间降序(self):
        older = os.path.join(self.home, "a.kt")
        newer = os.path.join(self.home, "b.kt")
        middle = os.path.join(self.home, "src", "c.kt")
        secret = os.path.join(self.home, "sub", "secret.kt")
        os.utime(older, (100, 100))
        os.utime(middle, (150, 150))
        os.utime(newer, (200, 200))
        os.utime(secret, (50, 50))
        code, out, err = self.run_tool({"pattern": "*.kt"})
        self.assertEqual(0, code, err)
        names = self.names(out)
        self.assertEqual("b.kt", names[0])
        self.assertEqual("sub/secret.kt", names[-1])
        self.assertLess(names.index("b.kt"), names.index("src/c.kt"))
        self.assertLess(names.index("src/c.kt"), names.index("a.kt"))
        self.assertLess(names.index("a.kt"), names.index("sub/secret.kt"))

    def test_max_depth_limits(self):
        code, out, err = self.run_tool({"pattern": "*", "max_depth": 1})
        self.assertEqual(0, code, err)
        self.assertIn("a.kt", out)
        self.assertIn("b.kt", out)
        self.assertNotIn("src", out)
        self.assertNotIn("docs", out)

    def test_max_results_truncation(self):
        code, out, err = self.run_tool({"pattern": "*.kt", "max_results": 1})
        self.assertEqual(0, code, err)
        self.assertIn("结果已截断", out)
        self.assertIn("1 /", out)

    def test_无匹配文案(self):
        code, out, err = self.run_tool({"pattern": "nomatch-xyz"})
        self.assertEqual(0, code, err)
        self.assertIn("没有找到匹配", out)
        self.assertIn("隐藏文件默认跳过", out)

    def test_无匹配包含隐藏提示关闭(self):
        code, out, err = self.run_tool({"pattern": "nomatch-xyz", "include_hidden": True})
        self.assertEqual(0, code, err)
        self.assertIn("没有找到匹配", out)
        self.assertNotIn("隐藏文件默认跳过", out)

    def test_起始路径越界(self):
        code, out, err = self.run_tool({"pattern": "*", "path": "../etc"})
        self.assertEqual(1, code)
        self.assertIn("路径不合法", err)

    def test_起始路径不是目录(self):
        code, out, err = self.run_tool({"pattern": "*", "path": "a.kt"})
        self.assertEqual(1, code)
        self.assertIn("查找路径不存在或不是目录", err)

    def test_空pattern与非法pattern(self):
        code, out, err = self.run_tool({"pattern": "   "})
        self.assertEqual(1, code)
        self.assertIn("pattern 不能为空", err)
        code, out, err = self.run_tool({"pattern": "a\nb"})
        self.assertEqual(1, code)
        self.assertIn("pattern 不合法", err)
        code, out, err = self.run_tool({"pattern": "a" * 501})
        self.assertEqual(1, code)
        self.assertIn("pattern 不合法", err)


# ---------------------------------------------------------------------------
# stat_path
# ---------------------------------------------------------------------------

class StatTests(ToolTestBase):
    TOOL_NAME = "stat_path"

    def test_普通文件(self):
        self.write("main.kt", "hello\n")
        code, out, err = self.run_tool({"path": "main.kt"})
        self.assertEqual(0, code, err)
        self.assertIn("路径：main.kt", out)
        self.assertIn("类型：普通文件", out)
        self.assertIn("大小：6 字节", out)
        self.assertIn("权限：", out)
        self.assertIn("修改时间：", out)

    def test_目录(self):
        os.makedirs(os.path.join(self.home, "folder"))
        code, out, err = self.run_tool({"path": "folder"})
        self.assertEqual(0, code, err)
        self.assertIn("类型：目录", out)

    def test_普通软链接(self):
        self.write("target.txt", "body\n")
        os.symlink("target.txt", os.path.join(self.home, "link.txt"))
        code, out, err = self.run_tool({"path": "link.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("类型：符号链接", out)
        self.assertIn("软链接：", out)
        self.assertIn("'target.txt'", out)

    def test_断链软链接(self):
        os.symlink("ghost.txt", os.path.join(self.home, "broken.txt"))
        code, out, err = self.run_tool({"path": "broken.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("类型：符号链接", out)

    def test_绝对系统路径可读(self):
        code, out, err = self.run_tool({"path": "/etc/hosts"})
        self.assertEqual(0, code, err)
        self.assertIn("路径：/etc/hosts", out)
        self.assertIn("类型：", out)

    def test_相对越界被拒绝(self):
        code, out, err = self.run_tool({"path": "../etc/hosts"})
        self.assertEqual(1, code)
        self.assertIn("路径不合法", err)

    def test_缺失路径(self):
        code, out, err = self.run_tool({"path": "nope.txt"})
        self.assertEqual(1, code)
        self.assertIn("路径不存在", err)

    def test_空路径(self):
        code, out, err = self.run_tool({"path": ""})
        self.assertEqual(1, code)
        self.assertIn("路径不能为空", err)


# ---------------------------------------------------------------------------
# diff_file：两个当前文件
# ---------------------------------------------------------------------------

class DiffTwoFilesTests(ToolTestBase):
    TOOL_NAME = "diff_file"

    def test_两文件差异统计(self):
        self.write("old.txt", "line1\nline2\nline3\n")
        self.write("new.txt", "line1\nline2 changed\nline3\nline4\n")
        code, out, err = self.run_tool({"path": "new.txt", "other": "old.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("文件差异：old.txt → new.txt", out)
        self.assertIn("新增（+）2 行", out)
        self.assertIn("删除（-）1 行", out)
        self.assertIn("line2 changed", out)

    def test_完全一致(self):
        self.write("a.txt", "same\n")
        self.write("b.txt", "same\n")
        code, out, err = self.run_tool({"path": "a.txt", "other": "b.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("完全一致，没有差异", out)

    def test_旧文件不存在视为整段新增(self):
        self.write("new.txt", "only\n")
        code, out, err = self.run_tool({"path": "new.txt", "other": "ghost.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("旧文件不存在，以下差异视为整段新增", out)
        self.assertIn("+only", out)

    def test_当前文件不存在视为整段删除(self):
        self.write("old.txt", "gone\n")
        code, out, err = self.run_tool({"path": "ghost.txt", "other": "old.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("当前文件中不存在该路径，以下差异视为整段删除", out)
        self.assertIn("-gone", out)

    def test_两边都不存在(self):
        code, out, err = self.run_tool({"path": "x.txt", "other": "y.txt"})
        self.assertEqual(1, code)
        self.assertIn("文件在两个版本中都不存在", err)

    def test_非普通文件被拒绝(self):
        os.makedirs(os.path.join(self.home, "dir"))
        self.write("real.txt")
        code, out, err = self.run_tool({"path": "dir", "other": "real.txt"})
        self.assertEqual(1, code)
        self.assertIn("只能比较普通文件", err)
        code, out, err = self.run_tool({"path": "real.txt", "other": "dir"})
        self.assertEqual(1, code)
        self.assertIn("只能比较普通文件", err)

    def test_offset_beyond_total(self):
        self.write("old.txt", "a\nb\nc\n")
        self.write("new.txt", "a\nb changed\nc\n")
        code, out, err = self.run_tool({"path": "new.txt", "other": "old.txt", "offset": 999})
        self.assertEqual(0, code, err)
        self.assertIn("offset=999 超出差异总行数", out)

    def test_offset_pagination(self):
        old = "\n".join("old-%d" % i for i in range(20)) + "\n"
        new = "\n".join("new-%d" % i for i in range(20)) + "\n"
        self.write("old.txt", old)
        self.write("new.txt", new)
        code, out, err = self.run_tool({"path": "new.txt", "other": "old.txt",
                                        "max_lines": 10})
        self.assertEqual(0, code, err)
        self.assertIn("继续读取请传 offset=", out)
        code, out, err = self.run_tool({"path": "new.txt", "other": "old.txt",
                                        "offset": 10, "max_lines": 10})
        self.assertEqual(0, code, err)
        self.assertIn("已显示第 11-", out)

    def test_context_applies(self):
        self.write("old.txt", "1\n2\n3\n4\n5\n")
        self.write("new.txt", "1\n2\n3 changed\n4\n5\n")
        code, out, err = self.run_tool({"path": "new.txt", "other": "old.txt", "context": 0})
        self.assertEqual(0, code, err)
        self.assertIn("3 changed", out)

    def test_工作区根路径配合other被拒绝(self):
        code, out, err = self.run_tool({"path": ".", "other": "old.txt"})
        self.assertEqual(1, code)
        self.assertIn("对比整个工作区时不能传 other", err)


# ---------------------------------------------------------------------------
# diff_file：检查点快照
# ---------------------------------------------------------------------------

class DiffCheckpointTests(ToolTestBase):
    TOOL_NAME = "diff_file"

    def test_修改文件对比检查点(self):
        make_checkpoint(self.home, "cp-20261226-120000", {
            "a.txt": "v1\n",
            "keep.txt": "same\n",
        })
        self.write("a.txt", "v1\nv2\n")
        self.write("keep.txt", "same\n")
        code, out, err = self.run_tool({"path": "a.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("检查点 cp-20261226-120000 的快照 → 当前 a.txt", out)
        self.assertIn("+v2", out)

    def test_新增文件视为整段新增(self):
        make_checkpoint(self.home, "cp-20261226-120000", {})
        self.write("fresh.txt", "brand new\n")
        code, out, err = self.run_tool({"path": "fresh.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("检查点快照中不存在该文件，以下差异视为整段新增", out)
        self.assertIn("+brand new", out)

    def test_删除文件视为整段删除(self):
        make_checkpoint(self.home, "cp-20261226-120000", {
            "gone.txt": "removed\n",
        })
        code, out, err = self.run_tool({"path": "gone.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("当前文件中不存在该路径，以下差异视为整段删除", out)
        self.assertIn("-removed", out)

    def test_快照里的目录成员被拒绝(self):
        ckdir = os.path.join(self.home, ".wizard-checkpoints", "cp-20261226-120000")
        os.makedirs(ckdir, exist_ok=True)
        tar_path = os.path.join(ckdir, "workspace.tar.gz")
        with tarfile.open(tar_path, "w:gz") as tar:
            info = tarfile.TarInfo("./adir")
            info.type = tarfile.DIRTYPE
            tar.addfile(info)
        self.write("adir", "current regular file\n")
        code, out, err = self.run_tool({"path": "adir"})
        self.assertEqual(1, code)
        self.assertIn("检查点里的该路径不是普通文件", err)

    def test_缺失tar报错(self):
        os.makedirs(os.path.join(self.home, ".wizard-checkpoints", "cp-20261226-120000"))
        code, out, err = self.run_tool({"path": "a.txt", "checkpoint": "cp-20261226-120000"})
        self.assertEqual(1, code)
        self.assertIn("检查点不存在或已损坏", err)

    def test_检查点编号非法(self):
        code, out, err = self.run_tool({"path": "a.txt", "checkpoint": "cp-bad"})
        self.assertEqual(1, code)
        self.assertIn("检查点编号不合法", err)

    def test_快照与当前都不存在(self):
        make_checkpoint(self.home, "cp-20261226-120000", {})
        code, out, err = self.run_tool({"path": "x.txt"})
        self.assertEqual(1, code)
        self.assertIn("文件在两个版本中都不存在", err)

    def test_检查点完全一致(self):
        make_checkpoint(self.home, "cp-20261226-120000", {"a.txt": "same\n"})
        self.write("a.txt", "same\n")
        code, out, err = self.run_tool({"path": "a.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("完全一致，没有差异", out)

    def test_默认取最新检查点(self):
        make_checkpoint(self.home, "cp-20261226-110000", {"a.txt": "old\n"})
        make_checkpoint(self.home, "cp-20261226-120000", {"a.txt": "newer\n"})
        self.write("a.txt", "newer\n")
        code, out, err = self.run_tool({"path": "a.txt"})
        self.assertEqual(0, code, err)
        self.assertIn("完全一致", out)


# ---------------------------------------------------------------------------
# diff_file：整工作区对比
# ---------------------------------------------------------------------------

class DiffWorkspaceTests(ToolTestBase):
    TOOL_NAME = "diff_file"

    def test_整工作区有差异(self):
        make_checkpoint(self.home, "cp-20261226-120000", {
            "a.txt": "old\n",
            "gone.txt": "removed\n",
        })
        self.write("a.txt", "old\nchanged\n")
        self.write("fresh.txt", "new\n")
        code, out, err = self.run_tool({"path": "."})
        self.assertEqual(0, code, err)
        self.assertIn("Files 快照/a.txt and /root/a.txt differ", out)
        self.assertIn("Only in /root: fresh.txt", out)
        self.assertIn("Only in 快照: gone.txt", out)

    def test_整工作区完全一致(self):
        make_checkpoint(self.home, "cp-20261226-120000", {"a.txt": "same\n"})
        self.write("a.txt", "same\n")
        code, out, err = self.run_tool({"path": "."})
        self.assertEqual(0, code, err)
        self.assertIn("完全一致", out)

    def test_整工作区无检查点(self):
        code, out, err = self.run_tool({"path": "."})
        self.assertEqual(1, code)
        self.assertIn("还没有检查点", err)

    def test_整工作区不能传other(self):
        make_checkpoint(self.home, "cp-20261226-120000", {})
        code, out, err = self.run_tool({"path": ".", "other": "a.txt"})
        self.assertEqual(1, code)
        self.assertIn("对比整个工作区时不能传 other", err)

    def test_other与checkpoint互斥(self):
        code, out, err = self.run_tool({"path": "a.txt", "other": "b.txt",
                                         "checkpoint": "cp-20261226-120000"})
        self.assertEqual(1, code)
        self.assertIn("other 和 checkpoint 只能选一个", err)

    def test_整工作区绝对路径形式(self):
        make_checkpoint(self.home, "cp-20261226-120000", {"a.txt": "same\n"})
        self.write("a.txt", "same\n")
        code, out, err = self.run_tool({"path": self.home})
        self.assertEqual(0, code, err)
        self.assertIn("完全一致", out)


# ---------------------------------------------------------------------------
# 清单字段 + wmb-tool validate + install/run 端到端
# ---------------------------------------------------------------------------

class ManifestE2ETests(unittest.TestCase):
    def manifest(self, name):
        with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as handle:
            return json.load(handle)

    def test_四个包清单字段对齐(self):
        chmod = self.manifest("chmod_path")
        self.assertEqual("修改文件权限", chmod["title"])
        self.assertEqual("文件", chmod["group"])
        self.assertFalse(chmod["readOnly"])
        self.assertTrue(chmod["stateChange"])
        self.assertEqual("always", chmod["approval"])
        self.assertEqual(60, chmod["timeoutSec"])
        self.assertEqual(["path", "mode"], chmod["parameters"]["required"])

        find = self.manifest("find_files")
        self.assertEqual("查找文件", find["title"])
        self.assertTrue(find["readOnly"])
        self.assertFalse(find["stateChange"])
        self.assertEqual("never", find["approval"])
        self.assertEqual(90, find["timeoutSec"])
        self.assertEqual(["pattern"], find["parameters"]["required"])

        stat = self.manifest("stat_path")
        self.assertEqual("查看路径信息", stat["title"])
        self.assertTrue(stat["readOnly"])
        self.assertEqual("never", stat["approval"])
        self.assertEqual(60, stat["timeoutSec"])

        diff = self.manifest("diff_file")
        self.assertEqual("文件差异", diff["title"])
        self.assertTrue(diff["readOnly"])
        self.assertEqual("never", diff["approval"])
        self.assertEqual(90, diff["timeoutSec"])
        self.assertIn("context", diff["parameters"]["properties"])
        self.assertIn("offset", diff["parameters"]["properties"])
        self.assertIn("max_lines", diff["parameters"]["properties"])

        for name in TOOL_NAMES:
            manifest = self.manifest(name)
            self.assertEqual(1, manifest["schema"])
            self.assertEqual("1.0.0", manifest["version"])
            self.assertEqual("python3", manifest["runtime"])
            self.assertEqual("main.py", manifest["entry"])
            self.assertEqual("text", manifest["output"])
            self.assertEqual([], manifest["aliases"])
            self.assertEqual([], manifest["notFor"])

    def test_wmb_tool_validate_four_packages(self):
        for name in TOOL_NAMES:
            proc = subprocess.run(
                [PY, TOOL, "validate", os.path.join(PRELOAD, name)],
                capture_output=True, text=True)
            self.assertEqual(0, proc.returncode, "%s: %s" % (name, proc.stderr))

    def test_install_and_run_end_to_end(self):
        env_dir = tempfile.mkdtemp(prefix="wmb-file-b-e2e.")
        try:
            global_root = os.path.join(env_dir, "global")
            cwd = os.path.join(env_dir, "cwd")
            os.makedirs(cwd)
            with open(os.path.join(cwd, "note.txt"), "w", encoding="utf-8") as handle:
                handle.write("hello\n")
            env = dict(os.environ)
            env["WIZARD_GLOBAL_TOOLS"] = global_root
            env["WIZARD_WORKSPACE_TOOLS"] = os.path.join(env_dir, "ws")
            env["WIZARD_TOOL_CWD"] = cwd
            env["WMB_WORK_HOME"] = cwd

            for name in TOOL_NAMES:
                proc = subprocess.run(
                    [PY, TOOL, "install", os.path.join(PRELOAD, name), "--scope", "global"],
                    capture_output=True, text=True, env=env, cwd=cwd)
                self.assertEqual(0, proc.returncode, proc.stderr)

            proc = subprocess.run(
                [PY, TOOL, "run", "stat_path"],
                input=json.dumps({"path": "note.txt"}, ensure_ascii=False),
                capture_output=True, text=True, env=env, cwd=cwd)
            self.assertEqual(0, proc.returncode, proc.stderr)
            self.assertIn("类型：普通文件", proc.stdout)

            proc = subprocess.run(
                [PY, TOOL, "run", "find_files"],
                input=json.dumps({"pattern": "*.txt"}, ensure_ascii=False),
                capture_output=True, text=True, env=env, cwd=cwd)
            self.assertEqual(0, proc.returncode, proc.stderr)
            self.assertIn("note.txt", proc.stdout)
        finally:
            shutil.rmtree(env_dir, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()

