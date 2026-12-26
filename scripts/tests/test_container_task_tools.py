#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""todo / scratch / task_memory 容器原生工具包自测（Python 3 标准库 unittest）。

覆盖：WMB_TASK_ID/WMB_WORKSPACE_ID 环境上下文与安全 taskId、todo 全量校验/损坏文件/
空清单/渲染、scratch status/clear/目录统计/符号链接拒绝、task_memory 合并语义/保留旧值/
MD+JSON 双写/0600 与 0700 权限/损坏 JSON 回退/摘要格式，以及经 wmb-tool run 的端到端链路。
所有文件操作都在临时 WMB_WORK_HOME 隔离目录，不访问网络。

运行：
  python3 scripts/tests/test_container_task_tools.py
"""

import importlib.util
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime

sys.dont_write_bytecode = True

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PY = sys.executable


def load_module(unique_name, path):
    spec = importlib.util.spec_from_file_location(unique_name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[unique_name] = module
    spec.loader.exec_module(module)
    return module


TODO_DIR = os.path.join(PRELOAD, "todo")
SCRATCH_DIR = os.path.join(PRELOAD, "scratch")
MEMORY_DIR = os.path.join(PRELOAD, "task_memory")
sys.path.insert(0, SCRATCH_DIR)
todo_main = load_module("wmb_todo_main", os.path.join(TODO_DIR, "main.py"))
task_core = load_module("wmb_task_core", os.path.join(SCRATCH_DIR, "task_core.py"))
scratch_main = load_module("wmb_scratch_main", os.path.join(SCRATCH_DIR, "main.py"))
# task_memory 通过同名 task_core 导入；复用已加载的同一份实现（两份源文件必须完全一致）
sys.modules.setdefault("task_core", task_core)
memory_main = load_module("wmb_task_memory_main", os.path.join(MEMORY_DIR, "main.py"))


class TaskToolTestBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-task-tools.")
        self.home = os.path.join(self.tmp, "home")
        os.makedirs(self.home)
        self.old_env = {key: os.environ.get(key) for key in (
            "WMB_WORK_HOME", "WMB_TASK_ID", "WMB_WORKSPACE_ID",
            "WIZARD_GLOBAL_TOOLS", "WIZARD_WORKSPACE_TOOLS", "WIZARD_TOOL_CWD",
        )}
        os.environ["WMB_WORK_HOME"] = self.home
        os.environ.pop("WMB_TASK_ID", None)
        os.environ.pop("WMB_WORKSPACE_ID", None)

    def tearDown(self):
        for key, value in self.old_env.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        shutil.rmtree(self.tmp, ignore_errors=True)

    def set_task(self, task_id):
        if task_id is None:
            os.environ.pop("WMB_TASK_ID", None)
        else:
            os.environ["WMB_TASK_ID"] = task_id

    @property
    def wizard_dir(self):
        return os.path.join(self.home, ".wizard")

    @property
    def scratch_root(self):
        return os.path.join(self.wizard_dir, "scratch")

    def scratch_path(self, task):
        return os.path.join(self.scratch_root, task)

    def todo_file(self):
        return os.path.join(self.wizard_dir, "todo.json")


class TodoToolTests(TaskToolTestBase):
    def test_missing_empty_corrupt_and_clear(self):
        out, err = todo_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertEqual(out, "当前没有任务清单。可以用 action=write 写入清单。")
        # 空文件等同缺失
        os.makedirs(self.wizard_dir, exist_ok=True)
        with open(self.todo_file(), "w", encoding="utf-8") as f:
            f.write("  \n")
        out, err = todo_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertIn("当前没有任务清单", out)
        # 非 JSON 与 JSON 数组都视为损坏
        for raw in ("{broken", "[1,2]", "null", '"text"'):
            with open(self.todo_file(), "w", encoding="utf-8") as f:
                f.write(raw)
            out, err = todo_main.execute({"action": "read"})
            self.assertTrue(err, raw)
            self.assertEqual(out, "任务清单文件内容损坏，请用 action=write 重新写入清单")
        # items 为空或非数组 → 空清单
        for raw in ('{"items":[]}', '{"items":"oops"}', '{}'):
            with open(self.todo_file(), "w", encoding="utf-8") as f:
                f.write(raw)
            out, err = todo_main.execute({"action": "read"})
            self.assertFalse(err)
            self.assertEqual(out, "当前任务清单为空。")
        # 非法 action
        out, err = todo_main.execute({"action": "delete"})
        self.assertTrue(err)
        self.assertEqual(out, "action 只能是 read 或 write。")

    def test_write_read_roundtrip_render_and_structure(self):
        before = int(time.time() * 1000)
        items = [
            {"content": "调研方案", "status": "completed"},
            {"content": "实现\n卡片", "status": "In_Progress "},
            {"content": "补测试", "status": "pending"},
            {"content": "已废弃", "status": "cancelled"},
        ]
        out, err = todo_main.execute({"action": "write", "items": items, "explanation": "拆成四步"})
        self.assertFalse(err)
        self.assertEqual(
            out,
            "任务清单已更新。\n"
            "任务清单（1/3 已完成）\n"
            "1. [completed] 调研方案\n"
            "2. [in_progress] 实现 卡片\n"
            "3. [pending] 补测试\n"
            "4. [cancelled] 已废弃\n"
            "说明：拆成四步",
        )
        self.assertTrue(os.path.isfile(self.todo_file()))
        self.assertEqual(stat.S_IMODE(os.stat(self.todo_file()).st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(os.stat(self.wizard_dir).st_mode), 0o700)
        with open(self.todo_file(), encoding="utf-8") as f:
            stored = json.load(f)
        self.assertEqual(stored["version"], 1)
        self.assertEqual(stored["explanation"], "拆成四步")
        self.assertGreaterEqual(stored["updatedAt"], before)
        self.assertEqual(stored["items"][1], {"content": "实现 卡片", "status": "in_progress"})
        self.assertEqual(list(stored.keys()), ["version", "updatedAt", "explanation", "items"])

        out, err = todo_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertIn("任务清单（1/3 已完成）", out)
        self.assertIn("2. [in_progress] 实现 卡片", out)
        self.assertIn("说明：拆成四步", out)

        # 清空写入
        out, err = todo_main.execute({"action": "write", "items": []})
        self.assertFalse(err)
        self.assertEqual(out, "任务清单已清空。")
        out, err = todo_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertEqual(out, "当前任务清单为空。")
        with open(self.todo_file(), encoding="utf-8") as f:
            stored = json.load(f)
        self.assertEqual(stored["items"], [])
        self.assertEqual(stored["explanation"], "")

    def test_write_validation_messages(self):
        cases = [
            ({}, "items 必须是数组"),
            ({"items": "x"}, "items 必须是数组"),
            ({"items": ["x"]}, "第 1 项必须是包含 content 和 status 的对象"),
            ({"items": [{}]}, "第 1 项缺少 content"),
            ({"items": [{"content": "  ", "status": "pending"}]}, "第 1 项缺少 content"),
            ({"items": [{"content": "x", "status": "running"}]},
             "第 1 项状态不合法：running，只能是 pending、in_progress、completed、cancelled"),
            ({"items": [{"content": "a" * 201, "status": "pending"}]},
             "第 1 项内容过长（201 字），最多 200 字"),
            ({"items": [{"content": "a", "status": "in_progress"}, {"content": "b", "status": "in_progress"}]},
             "同一时间最多只能有一个 in_progress 任务，请先把其他任务改回 pending"),
            ({"items": [{"content": str(i), "status": "pending"} for i in range(21)]},
             "任务清单最多 20 项，请合并或精简"),
        ]
        for args, expected in cases:
            out, err = todo_main.execute(dict({"action": "write"}, **args))
            self.assertTrue(err, args)
            self.assertEqual(out, expected)
        # 写入失败不应留下文件
        self.assertFalse(os.path.exists(self.todo_file()))
        # 边界：恰好 20 项、200 字可通过
        items = [{"content": ("字" * 200) if i == 0 else str(i), "status": "pending"} for i in range(20)]
        out, err = todo_main.execute({"action": "write", "items": items})
        self.assertFalse(err)
        self.assertIn("任务清单（0/20 已完成）", out)

    def test_explanation_truncated_and_read_decode_parse_error(self):
        out, err = todo_main.execute({
            "action": "write",
            "items": [{"content": "任务", "status": "pending"}],
            "explanation": "说" * 500,
        })
        self.assertFalse(err)
        self.assertEqual(out.count("说明："), 1)
        self.assertIn("说明：" + "说" * 400, out)
        self.assertNotIn("说" * 401, out)
        with open(self.todo_file(), encoding="utf-8") as f:
            self.assertEqual(len(json.load(f)["explanation"]), 400)
        # 手工写入超过 20 项、状态非法等损坏清单应报对应校验错误
        with open(self.todo_file(), "w", encoding="utf-8") as f:
            json.dump({"items": [{"content": "x", "status": "bad"}]}, f)
        out, err = todo_main.execute({"action": "read"})
        self.assertTrue(err)
        self.assertIn("状态不合法", out)
        # 非对象 explanation 不崩溃
        with open(self.todo_file(), "w", encoding="utf-8") as f:
            f.write('{"items":[{"content":"x","status":"pending"}],"explanation":{"a":1},"updatedAt":"12"}')
        out, err = todo_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertIn("1. [pending] x", out)
        self.assertIn("说明：", out)


class ScratchToolTests(TaskToolTestBase):
    def test_safe_task_id_rules(self):
        self.assertEqual(task_core.safe_task_id("task-1_A"), "task-1_A")
        self.assertEqual(task_core.safe_task_id("  spaced  "), "spaced")
        self.assertEqual(task_core.safe_task_id("a" * 80), "a" * 64)
        self.assertEqual(task_core.safe_task_id("任务 01!@#"), "任务01")
        for bad in ("../evil", "a/b", "a\\b", "..", "x..y"):
            self.assertEqual(task_core.safe_task_id(bad), "default", bad)
        for empty in ("", "   ", "!!!", None):
            self.assertEqual(task_core.safe_task_id(empty), "default", repr(empty))
        # 环境变量缺失/空白回退 default，正常值进入路径
        self.set_task(None)
        out, err = scratch_main.execute({"action": "status"})
        self.assertFalse(err)
        self.assertIn(self.scratch_path("default"), out)
        self.set_task("   ")
        out, err = scratch_main.execute({"action": "status"})
        self.assertFalse(err)
        self.assertIn(self.scratch_path("default"), out)
        self.set_task("../evil")
        out, err = scratch_main.execute({"action": "status"})
        self.assertFalse(err)
        self.assertIn(self.scratch_path("default"), out)
        self.assertFalse(os.path.exists(os.path.join(self.home, "evil")))
        self.set_task("task-a")
        out, err = scratch_main.execute({"action": "status"})
        self.assertFalse(err)
        self.assertIn(self.scratch_path("task-a"), out)
        self.assertNotIn(self.scratch_path("default"), out)

    def test_status_creates_layout_and_reports_usage_and_memory(self):
        self.set_task("task-status")
        out, err = scratch_main.execute({"action": "status"})
        self.assertFalse(err)
        target = self.scratch_path("task-status")
        self.assertIn("临时目录：" + target + "（不进入项目文件统计和检查点）", out)
        self.assertIn("当前占用：0 个文件，0 B", out)
        self.assertIn("目录结构：scripts/ 测试脚本、screenshots/ 临时截图、logs/ 临时日志、memory.md、memory.json", out)
        self.assertIn("临时记忆：\n尚未记录。多步骤任务可用 task_memory(action=write) 保存目标、已验证结论、下一步和产物。", out)
        self.assertTrue(out.endswith("清理前先把要交付的文件复制到工作区正式目录。"))
        for sub in ("scripts", "screenshots", "logs"):
            path = os.path.join(target, sub)
            self.assertTrue(os.path.isdir(path))
            self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o700)
        # 放两个文件后再看占用
        script = os.path.join(target, "scripts", "t.sh")
        shot = os.path.join(target, "screenshots", "a.png")
        with open(script, "w", encoding="utf-8") as f:
            f.write("echo hi")
        with open(shot, "wb") as f:
            f.write(b"x" * 128)
        out, err = scratch_main.execute({"action": "status"})
        self.assertFalse(err)
        self.assertIn("当前占用：2 个文件，135 B", out)
        # 写入临时记忆后摘要出现在 status 中
        self.set_task("task-status")
        write_out, write_err = memory_main.execute({
            "action": "write",
            "goal": "查看占用",
            "status": "done",
            "notes": "完成",
            "facts": ["已放置两个文件"],
        })
        self.assertFalse(write_err, write_out)
        out, err = scratch_main.execute({"action": "status"})
        self.assertFalse(err)
        self.assertIn("目标：查看占用", out)
        self.assertIn("状态：已完成", out)
        self.assertIn("已验证结论：\n- 已放置两个文件", out)

    def test_clear_only_current_task_and_statistics(self):
        self.set_task("task-current")
        target = self.scratch_path("task-current")
        scratch_main.execute({"action": "status"})
        with open(os.path.join(target, "scripts", "a.sh"), "w", encoding="utf-8") as f:
            f.write("echo a")
        with open(os.path.join(target, "logs", "run.log"), "wb") as f:
            f.write(b"y" * 300)
        other = os.path.join(self.scratch_root, "task-other")
        os.makedirs(other)
        with open(os.path.join(other, "keep.txt"), "w", encoding="utf-8") as f:
            f.write("other")
        project_file = os.path.join(self.home, "project.txt")
        with open(project_file, "w", encoding="utf-8") as f:
            f.write("project")

        # 先清理一个不存在的任务
        self.set_task("task-empty")
        out, err = scratch_main.execute({"action": "clear"})
        self.assertFalse(err)
        self.assertEqual(out, "当前任务临时目录已经是空的，无需清理。")
        self.assertFalse(os.path.exists(self.scratch_path("task-empty")))

        self.set_task("task-current")
        out, err = scratch_main.execute({"action": "clear"})
        self.assertFalse(err)
        self.assertEqual(
            out,
            "已清理当前任务临时目录 " + target + "：删除 2 个文件，释放 306 B。"
            "目录会在后续需要时重新创建；需要交付的产物请确认已经复制到工作区正式目录。",
        )
        self.assertFalse(os.path.exists(target))
        self.assertTrue(os.path.isfile(os.path.join(other, "keep.txt")))
        self.assertTrue(os.path.isfile(project_file))
        out, err = scratch_main.execute({"action": "clear"})
        self.assertFalse(err)
        self.assertIn("已经是空的", out)
        # 清理后 status 会重新创建目录
        out, err = scratch_main.execute({"action": "status"})
        self.assertFalse(err)
        self.assertTrue(os.path.isdir(target))

    def test_clear_refuses_symlink_task_dir(self):
        self.set_task("task-link")
        os.makedirs(self.scratch_root, exist_ok=True)
        outside = os.path.join(self.tmp, "outside")
        os.makedirs(outside)
        with open(os.path.join(outside, "keep.txt"), "w", encoding="utf-8") as f:
            f.write("keep")
        os.symlink(outside, os.path.join(self.scratch_root, "task-link"))
        out, err = scratch_main.execute({"action": "clear"})
        self.assertTrue(err)
        self.assertEqual(out, "临时目录操作失败：临时目录是符号链接，拒绝清理")
        self.assertTrue(os.path.isfile(os.path.join(outside, "keep.txt")))
        out, err = scratch_main.execute({"action": "status"})
        self.assertTrue(err)
        self.assertIn("临时目录是符号链接", out)

    def test_invalid_action_and_format_units(self):
        self.set_task("task-a")
        out, err = scratch_main.execute({"action": "read_memory"})
        self.assertTrue(err)
        self.assertEqual(out, "action 只能是 status 或 clear；读写临时记忆请用 task_memory。")
        self.assertEqual(task_core.format_byte_size(0), "0 B")
        self.assertEqual(task_core.format_byte_size(1023), "1023 B")
        self.assertEqual(task_core.format_byte_size(1024), "1.0 KB")
        self.assertEqual(task_core.format_byte_size(1024 * 1024), "1.0 MB")
        self.assertEqual(task_core.format_byte_size(3 * 1024 * 1024 // 2), "1.5 MB")


class TaskMemoryToolTests(TaskToolTestBase):
    def test_missing_read_and_write_validation(self):
        self.set_task("task-mem")
        out, err = memory_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertEqual(
            out,
            "临时记忆尚未记录。多步骤任务可用 task_memory(action=write, goal=...) 保存目标、已验证结论、下一步和产物。",
        )
        for args in (
            {"action": "write"},
            {"action": "write", "status": "done"},
            {"action": "write", "goal": "  ", "notes": "\n", "facts": [], "next": [], "artifacts": []},
        ):
            out, err = memory_main.execute(args)
            self.assertTrue(err, args)
            self.assertEqual(out, "write 至少需要提供 goal、notes、facts、next、artifacts 中的一项。")
        out, err = memory_main.execute({"action": "clear"})
        self.assertTrue(err)
        self.assertEqual(out, "action 只能是 read 或 write。")

    def test_write_persists_md_json_permissions_and_reads_back(self):
        self.set_task("task-mem")
        out, err = memory_main.execute({
            "action": "write",
            "goal": "完成个人主页",
            "status": "in_progress",
            "notes": "已确认结构",
            "facts": ["页面使用 HTML/CSS", "- 无外部依赖", "无外部依赖"],
            "next": ["生成本地截图"],
            "artifacts": ["screenshots/home.png"],
        })
        self.assertFalse(err)
        target = self.scratch_path("task-mem")
        md_path = os.path.join(target, "memory.md")
        json_path = os.path.join(target, "memory.json")
        self.assertTrue(os.path.isfile(md_path))
        self.assertTrue(os.path.isfile(json_path))
        for path in (md_path, json_path):
            self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600, path)
        for path in (self.scratch_root, target, os.path.join(target, "scripts")):
            self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o700, path)
        self.assertFalse([n for n in os.listdir(target) if n.endswith(".tmp")])
        with open(md_path, encoding="utf-8") as f:
            md = f.read()
        self.assertTrue(md.startswith("# 当前任务临时记忆\n\n- 目标：完成个人主页\n- 状态：进行中\n- 更新时间："))
        self.assertIn("## 已验证结论\n\n- 页面使用 HTML/CSS\n- 无外部依赖\n\n## 工作笔记\n\n已确认结构\n\n## 下一步", md)
        self.assertIn("## 产物\n\n- screenshots/home.png", md)
        self.assertTrue(md.endswith("\n") and not md.endswith("\n\n"))
        with open(json_path, encoding="utf-8") as f:
            data = json.load(f)
        self.assertEqual(data["version"], 1)
        self.assertEqual(data["goal"], "完成个人主页")
        self.assertEqual(data["status"], "in_progress")
        self.assertEqual(data["facts"], ["页面使用 HTML/CSS", "无外部依赖"])
        self.assertIsInstance(data["updatedAt"], int)
        self.assertGreater(data["updatedAt"], 0)
        self.assertIn("临时记忆已更新（memory.md / memory.json）：\n目标：完成个人主页", out)
        self.assertIn("\n临时目录：" + target, out)

        out, err = memory_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertTrue(out.startswith("临时记忆（memory.md / memory.json）：\n目标：完成个人主页\n状态：进行中（更新于 "))
        self.assertIn("已验证结论：\n- 页面使用 HTML/CSS\n- 无外部依赖", out)
        self.assertIn("工作笔记：已确认结构", out)
        self.assertIn("下一步：\n- 生成本地截图", out)
        self.assertIn("产物：screenshots/home.png", out)
        self.assertTrue(out.endswith("\n临时目录：" + target))

    def test_merge_preserves_missing_and_empty_fields_and_status(self):
        self.set_task("task-merge")
        self.assertFalse(memory_main.execute({
            "action": "write", "goal": "目标一", "status": "blocked", "notes": "笔记一",
            "facts": ["旧事实"], "next": ["旧下一步"], "artifacts": ["旧产物"],
        })[1])
        # 只写 notes：其余全部保留，status 省略不重置为 in_progress
        self.assertFalse(memory_main.execute({"action": "write", "notes": "笔记二"})[1])
        saved = task_core.read_memory("task-merge")
        self.assertEqual(saved["goal"], "目标一")
        self.assertEqual(saved["status"], "blocked")
        self.assertEqual(saved["notes"], "笔记二")
        self.assertEqual(saved["facts"], ["旧事实"])
        self.assertEqual(saved["next"], ["旧下一步"])
        self.assertEqual(saved["artifacts"], ["旧产物"])
        # 全部传入为空/空数组 → 至少一项非空校验报错，不改动已有记忆
        out, err = memory_main.execute({
            "action": "write", "goal": "  ", "status": "", "notes": "", "facts": [], "next": ["  "],
            "artifacts": [],
        })
        self.assertTrue(err)
        self.assertIn("write 至少需要提供", out)
        saved = task_core.read_memory("task-merge")
        self.assertEqual(saved["notes"], "笔记二")
        self.assertEqual(saved["artifacts"], ["旧产物"])
        # 空字符串 / 空数组不覆盖旧值；传入非空列表整体覆盖
        self.assertFalse(memory_main.execute({
            "action": "write", "goal": "  ", "status": "", "notes": "", "facts": [],
            "next": ["  "], "artifacts": ["新产物A", "新产物B"],
        })[1])
        saved = task_core.read_memory("task-merge")
        self.assertEqual(saved["goal"], "目标一")
        self.assertEqual(saved["status"], "blocked")
        self.assertEqual(saved["notes"], "笔记二")
        self.assertEqual(saved["facts"], ["旧事实"])
        self.assertEqual(saved["next"], ["旧下一步"])
        self.assertEqual(saved["artifacts"], ["新产物A", "新产物B"])
        self.assertFalse(memory_main.execute({
            "action": "write", "facts": ["新事实A", "* 新事实B", "新事实A"], "next": [],
        })[1])
        saved = task_core.read_memory("task-merge")
        self.assertEqual(saved["facts"], ["新事实A", "新事实B"])
        self.assertEqual(saved["next"], ["旧下一步"])
        self.assertEqual(saved["artifacts"], ["新产物A", "新产物B"])
        # status 单独传入不算有效内容（与旧版 write 至少一项非空规则一致），需搭配任一内容字段
        self.assertTrue(memory_main.execute({"action": "write", "status": "finished"})[1])
        self.assertFalse(memory_main.execute({"action": "write", "status": "finished", "notes": "笔记二"})[1])
        saved = task_core.read_memory("task-merge")
        self.assertEqual(saved["status"], "done")
        self.assertEqual(saved["goal"], "目标一")

    def test_normalization_limits_and_status_aliases(self):
        memory = task_core.normalize_memory(
            goal="目" * 310,
            status=" 卡住 ",
            notes="记" * 4100,
            facts=["  - 事实%d " % i for i in range(25)],
            next_items=["• 步骤%d" % i for i in range(12)],
            artifacts=["x" * 260] + ["产物%d" % i for i in range(25)],
            updated_at=1_700_000_000_000,
        )
        self.assertEqual(len(memory["goal"]), 300)
        self.assertEqual(memory["status"], "blocked")
        self.assertEqual(len(memory["notes"]), 4000)
        self.assertEqual(len(memory["facts"]), 20)
        self.assertEqual(memory["facts"][0], "事实0")
        self.assertEqual(len(memory["next"]), 10)
        self.assertEqual(memory["next"][0], "步骤0")
        self.assertEqual(len(memory["artifacts"]), 20)
        self.assertEqual(memory["artifacts"][0], "x" * 240)
        self.assertEqual(memory["artifacts"][1], "产物0")
        expected = {
            "done": ("done", "finished", "completed", "完成", "已完成"),
            "blocked": ("blocked", "block", "阻塞", "卡住"),
            "in_progress": ("in_progress", "running", "", "随便"),
        }
        for want, aliases in expected.items():
            for alias in aliases:
                self.assertEqual(task_core.normalize_status(alias), want, alias)

    def test_markdown_and_summary_format_and_truncation(self):
        memory = task_core.normalize_memory(
            goal="", status="done", notes="第一行\n\n第二行 " + "长" * 500,
            facts=["事实0" + "x" * 200] + ["事实%d" % i for i in range(1, 8)],
            next_items=["下一步0" + "y" * 200] + ["下一步%d" % i for i in range(1, 8)],
            artifacts=["产物0" + "z" * 150] + ["产物%d" % i for i in range(1, 10)],
            updated_at=1_700_000_000_000,
        )
        stamp = datetime.fromtimestamp(1_700_000_000_000 / 1000.0).strftime("%Y-%m-%d %H:%M")
        summary = task_core.format_summary(memory)
        self.assertTrue(summary.startswith("目标：（未填写）\n状态：已完成（更新于 %s）\n已验证结论：\n" % stamp))
        self.assertIn("- " + ("事实0" + "x" * 200)[:160], summary)
        self.assertNotIn("事实6", summary)  # facts 仅取前 6 条
        self.assertIn("工作笔记：第一行 第二行 ", summary)
        self.assertNotIn("\n\n", summary.split("工作笔记：")[1][:10])
        self.assertEqual(summary.count("- 下一步"), 6)
        self.assertIn("- " + ("下一步0" + "y" * 200)[:160], summary)
        self.assertIn("产物：" + ("产物0" + "z" * 150)[:120], summary)
        self.assertNotIn("产物8", summary)
        self.assertLessEqual(len(summary), 1400)
        md = task_core.render_markdown(memory)
        self.assertIn("- 目标：（未填写）\n- 状态：已完成\n- 更新时间：" + stamp, md)
        self.assertIn("## 已验证结论\n\n- 事实0", md)
        self.assertIn("## 下一步\n\n- 下一步0", md)
        self.assertIn("## 产物\n\n- 产物0", md)
        self.assertTrue(md.endswith("\n"))
        huge = dict(memory)
        huge["facts"] = ["事实" + str(i) * 200 for i in range(20)]
        huge["notes"] = "笔记" * 4000
        self.assertLessEqual(len(task_core.format_summary(huge)), 1400)

    def test_corrupt_json_falls_back_to_markdown_and_recovers_on_write(self):
        self.set_task("task-corrupt")
        target = self.scratch_path("task-corrupt")
        os.makedirs(target)
        md_path = os.path.join(target, "memory.md")
        json_path = os.path.join(target, "memory.json")
        with open(md_path, "w", encoding="utf-8") as f:
            f.write("## 历史笔记\n\n- 目标：旧目标\n\n保留正文")
        with open(json_path, "w", encoding="utf-8") as f:
            f.write("{broken json")
        saved = task_core.read_memory("task-corrupt")
        self.assertIsNotNone(saved)
        self.assertEqual(saved["goal"], "旧目标")
        self.assertEqual(saved["status"], "in_progress")
        self.assertEqual(saved["facts"], [])
        self.assertIn("保留正文", saved["notes"])
        self.assertGreater(saved["updatedAt"], 0)
        out, err = memory_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertIn("目标：旧目标", out)
        self.assertIn("工作笔记：## 历史笔记", out)
        # write 时以上述只读结果合并并重建合法 JSON
        self.assertFalse(memory_main.execute({"action": "write", "notes": "修复后笔记"})[1])
        with open(json_path, encoding="utf-8") as f:
            data = json.load(f)
        self.assertEqual(data["goal"], "旧目标")
        self.assertEqual(data["notes"], "修复后笔记")
        self.assertEqual(data["status"], "in_progress")
        # 两份都损坏/为空 → 视为未记录
        with open(json_path, "w", encoding="utf-8") as f:
            f.write("not json")
        with open(md_path, "w", encoding="utf-8") as f:
            f.write("   \n")
        out, err = memory_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertIn("临时记忆尚未记录", out)
        os.remove(md_path)
        out, err = memory_main.execute({"action": "read"})
        self.assertFalse(err)
        self.assertIn("临时记忆尚未记录", out)
        # 缺字段 / 全空 JSON 不产出记忆
        with open(json_path, "w", encoding="utf-8") as f:
            f.write('{"goal":"","status":"done","facts":[],"notes":""}')
        self.assertIsNone(task_core.read_memory("task-corrupt"))

    def test_decode_json_status_and_limits(self):
        raw = json.dumps({
            "version": 1, "goal": " 目标 ", "status": "blocked", "notes": " 笔记 ",
            "facts": [" 事实 ", "", "事实2"], "next": [" 下一步 "], "artifacts": [" 产物 "],
            "updatedAt": "1700000000000",
        }, ensure_ascii=False)
        memory = task_core.decode_json(raw)
        self.assertEqual(memory["goal"], "目标")
        self.assertEqual(memory["status"], "blocked")
        self.assertEqual(memory["notes"], "笔记")
        self.assertEqual(memory["facts"], ["事实", "事实2"])
        self.assertEqual(memory["updatedAt"], 1700000000000)
        for raw_value, want in (("done", "done"), ("blocked", "blocked"), ("finished", "in_progress"),
                                ("in_progress", "in_progress"), ("", "in_progress")):
            got = task_core.decode_json(json.dumps({"goal": "x", "status": raw_value}))
            self.assertEqual(got["status"], want, raw_value)
        for bad in ("", "  ", "{x", "[]", '{"goal":" "}', '{"facts":[""]}'):
            self.assertIsNone(task_core.decode_json(bad), bad)

    def test_read_text_limits_and_mtime_fallback(self):
        target = self.scratch_path("task-limit")
        os.makedirs(target)
        md_path = os.path.join(target, "memory.md")
        with open(md_path, "w", encoding="utf-8") as f:
            f.write("- 目标：" + "目" * 400 + "\n" + "a" * 9000)
        saved = task_core.read_memory("task-limit")
        self.assertEqual(len(saved["goal"]), 300)
        self.assertEqual(len(saved["notes"]), 4000)
        # 64KB 限制：json 超过限制被截断后损坏，回退到 md
        json_path = os.path.join(target, "memory.json")
        with open(md_path, "w", encoding="utf-8") as f:
            f.write("- 目标：回退目标\n\n正文")
        with open(json_path, "w", encoding="utf-8") as f:
            f.write('{"goal":"超大JSON","notes":"' + ("x" * (70 * 1024)) + '"}')
        saved = task_core.read_memory("task-limit")
        self.assertEqual(saved["goal"], "回退目标")
        self.assertIsNotNone(saved["updatedAt"])


class WmbToolEndToEndTests(TaskToolTestBase):
    def _env(self, extra=None):
        env = dict(os.environ)
        env.update({
            "WIZARD_GLOBAL_TOOLS": os.path.join(self.tmp, "global"),
            "WIZARD_WORKSPACE_TOOLS": os.path.join(self.tmp, "workspace"),
            "WIZARD_TOOL_CWD": self.home,
            "WMB_WORK_HOME": self.home,
        })
        if extra:
            env.update(extra)
        return env

    def run_tool(self, *args, stdin=None, extra_env=None):
        proc = subprocess.run(
            [PY, TOOL, *args], input=stdin, capture_output=True, text=True,
            env=self._env(extra_env), cwd=self.home,
        )
        return proc.returncode, proc.stdout, proc.stderr

    def test_wmb_tool_run_inherits_task_and_workspace_env(self):
        for name in ("todo", "scratch", "task_memory"):
            code, out, err = self.run_tool("install", os.path.join(PRELOAD, name), "--scope", "global")
            self.assertEqual(code, 0, name + ": " + err)
        env = {"WMB_TASK_ID": "env-task-1", "WMB_WORKSPACE_ID": "ws-demo"}

        code, out, err = self.run_tool("run", "scratch", stdin='{"action":"status"}', extra_env=env)
        self.assertEqual(code, 0, err)
        self.assertIn(self.scratch_path("env-task-1"), out)
        self.assertNotIn(self.scratch_path("default"), out)
        self.assertTrue(os.path.isdir(os.path.join(self.scratch_path("env-task-1"), "scripts")))

        # 非法 WMB_TASK_ID 经 safeTaskId 收敛为 default
        code, out, err = self.run_tool(
            "run", "scratch", stdin='{"action":"status"}',
            extra_env={"WMB_TASK_ID": "../../etc", "WMB_WORKSPACE_ID": "ws-demo"},
        )
        self.assertEqual(code, 0, err)
        self.assertIn(self.scratch_path("default"), out)

        # todo 经 wmb-tool 参数校验与 stdout/stderr 文本协议
        code, out, err = self.run_tool(
            "run", "todo",
            stdin=json.dumps({"action": "write", "items": [{"content": "端到端", "status": "pending"}],
                              "explanation": "验证"}, ensure_ascii=False),
            extra_env=env,
        )
        self.assertEqual(code, 0, err)
        self.assertIn("任务清单已更新", out)
        code, out, err = self.run_tool("run", "todo", stdin='{"action":"read"}', extra_env=env)
        self.assertEqual(code, 0, err)
        self.assertIn("1. [pending] 端到端", out)
        self.assertIn("说明：验证", out)
        # 参数枚举校验失败由 wmb-tool 拒绝并返回退出码 2
        code, out, err = self.run_tool("run", "todo", stdin='{"action":"delete"}', extra_env=env)
        self.assertEqual(code, 2)
        self.assertIn("取值不在枚举内", err)

        # task_memory 经 wmb-tool 写入同一任务目录，scratch 能读到摘要
        code, out, err = self.run_tool(
            "run", "task_memory",
            stdin=json.dumps({"action": "write", "goal": "环境上下文目标", "status": "blocked",
                              "notes": "WMB_TASK_ID 生效"}, ensure_ascii=False),
            extra_env=env,
        )
        self.assertEqual(code, 0, err)
        self.assertIn("临时记忆已更新", out)
        code, out, err = self.run_tool("run", "task_memory", stdin='{"action":"read"}', extra_env=env)
        self.assertEqual(code, 0, err)
        self.assertIn("目标：环境上下文目标", out)
        self.assertIn("状态：阻塞", out)
        target = self.scratch_path("env-task-1")
        self.assertTrue(os.path.isfile(os.path.join(target, "memory.md")))
        self.assertTrue(os.path.isfile(os.path.join(target, "memory.json")))
        code, out, err = self.run_tool("run", "scratch", stdin='{"action":"status"}', extra_env=env)
        self.assertEqual(code, 0, err)
        self.assertIn("目标：环境上下文目标", out)
        # 非法 action 在 schema 层拒绝
        code, out, err = self.run_tool("run", "scratch", stdin='{"action":"read_memory"}', extra_env=env)
        self.assertEqual(code, 2)
        self.assertIn("取值不在枚举内", err)

    def test_shared_core_is_identical_and_manifests_have_expected_shape(self):
        with open(os.path.join(SCRATCH_DIR, "task_core.py"), "rb") as f:
            scratch_core = f.read()
        with open(os.path.join(MEMORY_DIR, "task_core.py"), "rb") as f:
            memory_core = f.read()
        self.assertEqual(scratch_core, memory_core)
        for name in ("todo", "scratch", "task_memory"):
            with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as f:
                manifest = json.load(f)
            self.assertEqual(manifest["group"], "记忆与任务")
            self.assertEqual(manifest["runtime"], "python3")
            self.assertEqual(manifest["entry"], "main.py")
            self.assertFalse(manifest["readOnly"])
            self.assertTrue(manifest["stateChange"])
            self.assertEqual(manifest["parameters"]["required"], ["action"])
        with open(os.path.join(PRELOAD, "todo", "tool.json"), encoding="utf-8") as f:
            todo_manifest = json.load(f)
        self.assertEqual(todo_manifest["approval"], "never")
        self.assertEqual(todo_manifest["parameters"]["properties"]["action"]["enum"], ["read", "write"])
        with open(os.path.join(PRELOAD, "scratch", "tool.json"), encoding="utf-8") as f:
            scratch_manifest = json.load(f)
        self.assertEqual(scratch_manifest["approval"], {"mode": "action", "param": "action", "values": ["clear"]})
        self.assertEqual(set(scratch_manifest["parameters"]["properties"].keys()), {"action"})
        self.assertEqual(scratch_manifest["parameters"]["properties"]["action"]["enum"], ["status", "clear"])
        with open(os.path.join(PRELOAD, "task_memory", "tool.json"), encoding="utf-8") as f:
            memory_manifest = json.load(f)
        self.assertEqual(memory_manifest["approval"], "never")
        self.assertEqual(set(memory_manifest["parameters"]["properties"].keys()), {
            "action", "goal", "status", "notes", "facts", "next", "artifacts",
        })


if __name__ == "__main__":
    unittest.main(verbosity=2)