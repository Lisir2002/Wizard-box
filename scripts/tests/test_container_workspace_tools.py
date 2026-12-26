#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""checkpoint / workspace_status 容器原生工具包自测（Python 3 标准库 unittest）。

覆盖：
- checkpoint：真实 tar 快照 create/list/restore、运行目录排除、20 个保留上限、
  恢复前自动安全检查点、活动任务拒绝、缺失/损坏/非法编号、失败输出文案；
- workspace_status：文件统计/顶层条目 20、todo 缺失/损坏/正常渲染、最近 3 个检查点、
  scratch 安全 taskId 与占用、长期记忆状态（fake pg_ctl/psql）与失败停机/截断、
  整体 8000 字符截断；
- wmb-tool run 端到端链路。
所有文件操作落在临时 WMB_WORK_HOME，不访问网络、不触碰真实数据库。

运行：
  python3 scripts/tests/test_container_workspace_tools.py
"""

import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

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


checkpoint_main = load_module("wmb_checkpoint_main", os.path.join(PRELOAD, "checkpoint", "main.py"))
status_main = load_module("wmb_workspace_status_main", os.path.join(PRELOAD, "workspace_status", "main.py"))

ENV_KEYS = (
    "WMB_WORK_HOME", "WMB_TASK_ID", "WMB_WORKSPACE_ID", "WMB_ACTIVE_JOBS",
    "WMB_PGDATA", "PGDATA", "WMB_SOCKET_DIR", "SOCKET_DIR", "WMB_PGPORT", "PGPORT",
    "WMB_DB_USER", "DB_USER", "WMB_DATABASE", "DATABASE", "WMB_PG_CTL", "PG_CTL",
    "WMB_PSQL", "WMB_PG_LOG", "WMB_SHM_LIB",
    "FAKE_PG_LOG", "FAKE_SQL_CAPTURE", "FAKE_PSQL_OUT", "FAKE_PSQL_CODE",
    "FAKE_PG_STATUS", "FAKE_PG_START_CODE", "FAKE_PG_START_ERR",
    "WIZARD_GLOBAL_TOOLS", "WIZARD_WORKSPACE_TOOLS", "WIZARD_TOOL_CWD", "PYTHONDONTWRITEBYTECODE",
)


class WorkspaceToolTestBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-workspace-tools.")
        self.home = os.path.join(self.tmp, "home")
        os.makedirs(self.home)
        self.old_env = {key: os.environ.get(key) for key in ENV_KEYS}
        for key in ENV_KEYS:
            os.environ.pop(key, None)
        os.environ["WMB_WORK_HOME"] = self.home
        os.environ["WMB_SHM_LIB"] = os.path.join(self.tmp, "no-such-shm.so")

        # fake pg_ctl / psql：默认模拟 pg_ctl 未运行 -> start -> psql 成功 -> stop
        self.bin_dir = os.path.join(self.tmp, "bin")
        os.makedirs(self.bin_dir)
        self.fake_pg_log = os.path.join(self.tmp, "fake-pg.log")
        self.sql_capture = os.path.join(self.tmp, "captured.sql")
        os.environ["FAKE_PG_LOG"] = self.fake_pg_log
        os.environ["FAKE_SQL_CAPTURE"] = self.sql_capture
        os.environ["FAKE_PG_STATUS"] = "1"
        os.environ["FAKE_PSQL_OUT"] = "2\t3\t4\t1\t9\n"
        self.pg_ctl = os.path.join(self.bin_dir, "pg_ctl")
        self.psql = os.path.join(self.bin_dir, "psql")
        with open(self.pg_ctl, "w", encoding="utf-8") as stream:
            stream.write(
                "#!/bin/sh\n"
                'echo "$@" >> "$FAKE_PG_LOG"\n'
                'case "$*" in\n'
                '  *status*) exit "${FAKE_PG_STATUS:-1}" ;;\n'
                '  *start*) if [ "${FAKE_PG_START_CODE:-0}" != "0" ]; then '
                'printf "%s\\n" "${FAKE_PG_START_ERR:-fake start failed}" >&2; exit "$FAKE_PG_START_CODE"; fi; exit 0 ;;\n'
                '  *stop*) exit 0 ;;\n'
                "esac\n"
                "exit 0\n"
            )
        with open(self.psql, "w", encoding="utf-8") as stream:
            stream.write(
                "#!/bin/sh\n"
                'cat > "$FAKE_SQL_CAPTURE" 2>/dev/null\n'
                'if [ "${FAKE_PSQL_CODE:-0}" != "0" ]; then '
                'printf "%s" "${FAKE_PSQL_OUT:-fake psql failed}"; exit "$FAKE_PSQL_CODE"; fi\n'
                'printf "%s" "${FAKE_PSQL_OUT:-}"\n'
            )
        os.chmod(self.pg_ctl, 0o755)
        os.chmod(self.psql, 0o755)
        os.environ["WMB_PGDATA"] = os.path.join(self.tmp, "pgdata")
        os.environ["WMB_SOCKET_DIR"] = os.path.join(self.tmp, "socket")
        os.environ["WMB_PGPORT"] = "55432"
        os.environ["WMB_DB_USER"] = "wmb_user"
        os.environ["WMB_DATABASE"] = "ws_memory"
        os.environ["WMB_PG_CTL"] = self.pg_ctl
        os.environ["WMB_PSQL"] = self.psql
        os.environ["WMB_PG_LOG"] = os.path.join(self.tmp, "postgres.log")

    def tearDown(self):
        for key, value in self.old_env.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        shutil.rmtree(self.tmp, ignore_errors=True)

    def write(self, rel, content, mode=None):
        path = os.path.join(self.home, rel)
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(path, "w", encoding="utf-8") as stream:
            stream.write(content)
        if mode is not None:
            os.chmod(path, mode)
        return path

    def read(self, rel):
        with open(os.path.join(self.home, rel), encoding="utf-8") as stream:
            return stream.read()

    def make_checkpoint(self, cid, files=None, created="2026-12-26 12:00:00", note="", mtime=None):
        directory = os.path.join(self.home, ".wizard-checkpoints", cid)
        os.makedirs(directory, exist_ok=True)
        with open(os.path.join(directory, "workspace.tar.gz"), "wb") as stream:
            stream.write(b"fake-archive")
        with open(os.path.join(directory, "info.txt"), "w", encoding="utf-8") as stream:
            stream.write("note=" + note + "\ncreated=" + created + "\n")
        if mtime is not None:
            os.utime(directory, (mtime, mtime))
        return directory

    def run_checkpoint(self, args):
        return checkpoint_main.execute(args)

    def run_status(self, args=None):
        return status_main.execute({} if args is None else args)

    def fake_log(self):
        if not os.path.isfile(self.fake_pg_log):
            return []
        with open(self.fake_pg_log, encoding="utf-8") as stream:
            return [line.strip() for line in stream if line.strip()]

    def captured_sql(self):
        with open(self.sql_capture, encoding="utf-8") as stream:
            return stream.read()


class CheckpointToolTests(WorkspaceToolTestBase):
    def test_manifest_helpers_and_command_contract(self):
        self.assertTrue(checkpoint_main.valid_id("cp-20261217-034501"))
        self.assertTrue(checkpoint_main.valid_id("cp-20261217-034501-2"))
        self.assertTrue(checkpoint_main.valid_id("cp-20261217-034501-20"))
        self.assertFalse(checkpoint_main.valid_id("cp-20261217-034501-123"))
        self.assertFalse(checkpoint_main.valid_id("../etc"))
        self.assertFalse(checkpoint_main.valid_id("cp-2026"))
        self.assertFalse(checkpoint_main.valid_id(""))
        self.assertEqual("快照 说明/带竖线", checkpoint_main.sanitize_note(" 快照\n说明|带竖线\t"))
        self.assertEqual(120, len(checkpoint_main.sanitize_note("长" * 200)))
        self.assertEqual(0, checkpoint_main.active_jobs())
        os.environ["WMB_ACTIVE_JOBS"] = "3"
        self.assertEqual(3, checkpoint_main.active_jobs())
        os.environ["WMB_ACTIVE_JOBS"] = "-5"
        self.assertEqual(0, checkpoint_main.active_jobs())
        os.environ["WMB_ACTIVE_JOBS"] = "abc"
        self.assertEqual(0, checkpoint_main.active_jobs())
        os.environ.pop("WMB_ACTIVE_JOBS", None)
        self.assertEqual("512 B", checkpoint_main.format_byte_size(512))
        self.assertEqual("1.5 KB", checkpoint_main.format_byte_size(1536))
        self.assertEqual("2.0 MB", checkpoint_main.format_byte_size(2 * 1024 * 1024))

        create = checkpoint_main.create_command("cp-20261217-034501", "第一次\n修改|前", "2026-12-17 03:45:01")
        self.assertIn("tar -czf", create)
        self.assertIn("'.wizard-checkpoints' '.wizard' '.cache'", create)
        self.assertIn("mkdir \"$dir\"", create)
        self.assertIn("echo '__WIZARD_CHECKPOINT_OK__ cp-20261217-034501' $size", create)
        self.assertIn("-gt 20", create)
        restore = checkpoint_main.restore_command("cp-20261217-034501")
        self.assertIn("tar -xzf", restore)
        self.assertIn("! -name '.wizard-checkpoints' ! -name '.wizard' ! -name '.cache'", restore)
        self.assertIn("__WIZARD_RESTORE_OK__", restore)
        self.assertIn("__WIZARD_CHECKPOINT_MISSING__", restore)
        self.assertIn("__WIZARD_CHECKPOINT_BROKEN__", restore)
        self.assertNotIn("diff -rq", create + restore)

        raw = "\n".join([
            "__WIZARD_CHECKPOINT_EMPTY__",
            "cp-20261217-034501|2026-12-17 03:45:01|2048|第一次",
            "bad-id|x|1|忽略",
            "cp-20261217-040501||notnum|",
        ])
        items = checkpoint_main.parse_list(raw)
        self.assertEqual(2, len(items))
        self.assertEqual("cp-20261217-040501", items[0]["id"])
        self.assertEqual(0, items[0]["size"])
        self.assertEqual("", items[0]["note"])
        self.assertEqual("cp-20261217-034501", items[1]["id"])
        self.assertEqual(2048, items[1]["size"])

    def test_create_list_and_restore_roundtrip_with_safety_backup(self):
        self.write("a.txt", "hello-one")
        self.write("dir/nested.txt", "nested-one")
        self.write(".wizard/state.txt", "state-one")
        self.write(".cache/cache.txt", "cache-one")
        out, err = self.run_checkpoint({"action": "create", "note": " 第一版\n说明|带竖线 "})
        self.assertFalse(err, out)
        self.assertIn("已创建检查点：cp-", out)
        self.assertIn("说明：第一版 说明/带竖线", out)
        self.assertIn("需要对比差异用 diff_file", out)
        cid = re.search(r"已创建检查点：(cp-[0-9]{8}-[0-9]{6}(?:-[0-9]{1,2})?)", out).group(1)
        self.assertTrue(checkpoint_main.valid_id(cid))
        self.assertIn(cid, self.run_checkpoint({"action": "list"})[0])

        # 修改、删除并新增文件；运行数据目录也变化
        self.write("a.txt", "hello-two")
        os.remove(os.path.join(self.home, "dir", "nested.txt"))
        self.write("new.txt", "should-disappear")
        self.write(".wizard/state.txt", "state-two")
        self.write(".cache/cache.txt", "cache-two")

        out, err = self.run_checkpoint({"action": "restore", "id": cid})
        self.assertFalse(err, out)
        self.assertIn("已把工作目录 /root 恢复到检查点 %s" % cid, out)
        self.assertIn("运行数据目录（.wizard、.wizard-checkpoints、.cache）保持不变", out)
        safety_id = re.search(r"恢复前的状态自动备份为：(cp-[0-9]{8}-[0-9]{6}(?:-[0-9]{1,2})?)", out).group(1)
        self.assertNotEqual(cid, safety_id)
        self.assertTrue(checkpoint_main.valid_id(safety_id))

        # 工作区文件恢复到快照；新增文件消失；运行数据目录保持恢复前的内容
        self.assertEqual("hello-one", self.read("a.txt"))
        self.assertEqual("nested-one", self.read("dir/nested.txt"))
        self.assertFalse(os.path.exists(os.path.join(self.home, "new.txt")))
        self.assertEqual("state-two", self.read(".wizard/state.txt"))
        self.assertEqual("cache-two", self.read(".cache/cache.txt"))
        # 快照本身不包含运行数据（只包含工作区文件）
        archive = os.path.join(self.home, ".wizard-checkpoints", cid, "workspace.tar.gz")
        names = subprocess.run(["tar", "-tzf", archive], capture_output=True, text=True, check=True).stdout
        self.assertIn("a.txt", names)
        self.assertIn("dir/nested.txt", names)
        self.assertNotIn(".wizard/", names)
        self.assertNotIn(".cache/", names)
        self.assertNotIn(".wizard-checkpoints", names)

        # 自动备份保存的是恢复前状态，可用于再次恢复
        list_out, list_err = self.run_checkpoint({"action": "list"})
        self.assertFalse(list_err)
        self.assertIn("检查点列表（共 2 个，最多保留 20 个）", list_out)
        self.assertIn("恢复 %s 前自动备份" % cid, list_out)
        out_back, err_back = self.run_checkpoint({"action": "restore", "id": safety_id})
        self.assertFalse(err_back, out_back)
        self.assertEqual("hello-two", self.read("a.txt"))
        self.assertEqual("should-disappear", self.read("new.txt"))

    def test_restore_refuses_when_background_jobs_running_and_create_warns(self):
        self.write("a.txt", "before")
        out, err = self.run_checkpoint({"action": "create", "note": "base"})
        self.assertFalse(err, out)
        cid = re.search(r"(cp-[0-9]{8}-[0-9]{6}(?:-[0-9]{1,2})?)", out).group(1)
        self.write("a.txt", "after")

        os.environ["WMB_ACTIVE_JOBS"] = "2"
        out, err = self.run_checkpoint({"action": "restore", "id": cid})
        self.assertTrue(err)
        self.assertEqual("还有 2 个后台任务在运行，先停止它们再恢复检查点，避免文件被同时改写。", out)
        self.assertEqual("after", self.read("a.txt"))

        out, err = self.run_checkpoint({"action": "create", "note": "忙碌时"})
        self.assertFalse(err, out)
        self.assertIn("提示：当前还有 2 个后台任务在运行，快照可能只捕捉到中间状态。", out)

        # 非法值按 0 处理，允许恢复
        os.environ["WMB_ACTIVE_JOBS"] = "not-a-number"
        out, err = self.run_checkpoint({"action": "restore", "id": cid})
        self.assertFalse(err, out)
        self.assertEqual("before", self.read("a.txt"))

    def test_restore_missing_invalid_and_broken_archive(self):
        self.write("a.txt", "current")
        for bad in ("../etc", "cp-2026", "cp-20261217-034501-123", ""):
            out, err = self.run_checkpoint({"action": "restore", "id": bad})
            self.assertTrue(err)
            self.assertTrue(out.startswith("检查点编号不合法："), out)

        missing = "cp-20261217-034501"
        out, err = self.run_checkpoint({"action": "restore", "id": missing})
        self.assertTrue(err)
        self.assertEqual("检查点不存在或已损坏：%s（用 action=list 查看可用检查点）。" % missing, out)

        # 有效编号但 archive 损坏：先创建安全检查点，再解包失败；当前文件保持不变
        broken_dir = self.make_checkpoint(missing, note="坏包")
        with open(os.path.join(broken_dir, "workspace.tar.gz"), "wb") as stream:
            stream.write(b"this is not a gzip tar archive")
        out, err = self.run_checkpoint({"action": "restore", "id": missing})
        self.assertTrue(err)
        self.assertIn("恢复检查点 %s 失败：" % missing, out)
        self.assertIn("当前状态已提前备份到：cp-", out)
        self.assertEqual("current", self.read("a.txt"))
        items = checkpoint_main.parse_list(checkpoint_main.run_shell(checkpoint_main.list_command(), 10)[1])
        self.assertEqual(2, len(items))
        self.assertTrue(any("恢复 %s 前自动备份" % missing in item["note"] for item in items))

        # 损坏编号被 list 忽略，空编号有明确提示
        self.make_checkpoint("bad-id")
        out, err = self.run_checkpoint({"action": "list"})
        self.assertFalse(err)
        self.assertNotIn("bad-id", out)
        self.assertIn("共 2 个", out)
        out, err = self.run_checkpoint({"action": "unknown"})
        self.assertTrue(err)
        self.assertIn("action 只能是 create、list、restore", out)
        out, err = self.run_checkpoint({"action": "list", "note": "ignored"})
        self.assertFalse(err)

    def test_keep_latest_20_checkpoints(self):
        base = time.time() - 10000
        # 预置 21 个旧检查点（时间从旧到新），再创建 1 个新的，共 22 -> 最旧 2 个被清理
        ids = ["cp-20260101-%06d" % (i + 1) for i in range(21)]
        for index, cid in enumerate(ids):
            self.make_checkpoint(cid, note="old-%d" % index, mtime=base + index * 100)
        out, err = self.run_checkpoint({"action": "create", "note": "newest"})
        self.assertFalse(err, out)
        new_id = re.search(r"(cp-[0-9]{8}-[0-9]{6}(?:-[0-9]{1,2})?)", out).group(1)
        remaining = sorted(os.listdir(os.path.join(self.home, ".wizard-checkpoints")))
        self.assertEqual(20, len(remaining))
        self.assertIn(new_id, remaining)
        self.assertNotIn(ids[0], remaining)
        self.assertNotIn(ids[1], remaining)
        self.assertIn(ids[2], remaining)
        self.assertIn(ids[-1], remaining)
        list_out, _ = self.run_checkpoint({"action": "list"})
        self.assertIn("共 20 个，最多保留 20 个", list_out)

    def test_create_failure_and_empty_list(self):
        # WMB_WORK_HOME 指向普通文件：cd 失败，create 输出失败原因
        blocker = os.path.join(self.tmp, "not-a-directory")
        with open(blocker, "w", encoding="utf-8") as stream:
            stream.write("x")
        os.environ["WMB_WORK_HOME"] = blocker
        out, err = self.run_checkpoint({"action": "create", "note": "x"})
        self.assertTrue(err)
        self.assertTrue(out.startswith("创建检查点失败："), out)
        self.assertIn("Not a directory", out)

        os.environ["WMB_WORK_HOME"] = self.home
        out, err = self.run_checkpoint({"action": "list"})
        self.assertFalse(err)
        self.assertEqual("还没有检查点。需要回滚保护时先调用 checkpoint(action=create)。", out)

        # 空 note 用（无），过长 note 截断到 120
        out, err = self.run_checkpoint({"action": "create"})
        self.assertFalse(err, out)
        self.assertIn("说明：（无）", out)
        out, err = self.run_checkpoint({"action": "create", "note": "长" * 200})
        self.assertFalse(err, out)
        self.assertIn("说明：" + "长" * 120, out)
        self.assertNotIn("长" * 121, out)


class WorkspaceStatusToolTests(WorkspaceToolTestBase):
    def test_basic_status_sections_and_sql_scope(self):
        self.write("a.txt", "abc")
        self.write("dir/b.txt", "defg")
        self.write(".wizard/state.txt", "ignored-in-file-count")
        self.write(".cache/cache.bin", "ignored")
        self.write(".wizard/scratch/task-1/x.txt", "12345")
        self.write(".wizard/scratch/task-1/sub/y.txt", "678")
        self.write(".wizard/todo.json", json.dumps({
            "version": 1, "updatedAt": 1, "explanation": "按顺序推进",
            "items": [
                {"content": "调研", "status": "completed"},
                {"content": "实现", "status": "in_progress"},
                {"content": "取消项", "status": "cancelled"},
            ],
        }, ensure_ascii=False))
        self.make_checkpoint("cp-20261226-100000", note="旧")
        self.make_checkpoint("cp-20261226-110000", note="中")
        self.make_checkpoint("cp-20261226-120000", note="新")
        os.environ["WMB_TASK_ID"] = "task-1"
        os.environ["WMB_WORKSPACE_ID"] = "ws-test"

        out, err = self.run_status()
        self.assertFalse(err, out)
        lines = out.splitlines()
        self.assertTrue(lines[0].startswith("工作区 /root：2 个文件，占用约 "), lines[0])
        self.assertTrue(lines[0].endswith("（含运行数据目录）"))
        self.assertEqual("顶层条目（最多 20 个）：", lines[1])
        self.assertIn("- a.txt", out)
        self.assertIn("- dir", out)
        self.assertNotIn("- .wizard\n", out)
        self.assertNotIn("- .cache\n", out)
        self.assertNotIn("- .wizard-checkpoints\n", out)
        self.assertIn("任务清单：\n任务清单（1/2 已完成）\n1. [completed] 调研\n2. [in_progress] 实现\n3. [cancelled] 取消项\n说明：按顺序推进", out)
        self.assertIn("检查点：共 3 个，最近 3 个：\n- cp-20261226-120000 · 2026-12-26 12:00:00 · 12 B · 新\n- cp-20261226-110000", out)
        self.assertIn("当前任务临时目录：/root/.wizard/scratch/task-1（2 个文件，8 B）", out)
        self.assertIn(
            "长期记忆：容器记忆库已连接：PostgreSQL + pgvector。对话级 2 条，工作区级 3 条，"
            "全局级 4 条；当前上下文可用 9 条，待审批全局提升 1 条。",
            out,
        )
        self.assertIn(
            "容器内连接：psql -h %s -p 55432 -U wmb_user -d ws_memory" % os.environ["WMB_SOCKET_DIR"],
            out,
        )
        self.assertTrue(out.endswith(
            "查看具体记忆用 memory_search(action=search, query=...)；对比差异用 diff_file，回滚用 checkpoint(action=restore)。"
        ))
        sql = self.captured_sql()
        self.assertIn("scope_key = 'task-1'", sql)
        self.assertIn("parent_workspace_id = 'ws-test'", sql)
        self.assertIn("scope_key = 'ws-test'", sql)
        self.assertIn("status = 'pending'", sql)
        log = self.fake_log()
        self.assertTrue(any("status" in line for line in log))
        self.assertTrue(any("start" in line for line in log))
        self.assertEqual(1, sum(1 for line in log if " stop" in line))

    def test_top_level_entries_capped_at_20(self):
        for index in range(25):
            self.write("item-%02d.txt" % index, "x")
        out, err = self.run_status()
        self.assertFalse(err, out)
        self.assertIn("工作区 /root：25 个文件", out)
        section = out.split("顶层条目（最多 20 个）：\n", 1)[1].split("\n任务清单：", 1)[0]
        entries = [line for line in section.splitlines() if line.startswith("- ")]
        self.assertEqual(20, len(entries))

    def test_todo_missing_empty_corrupt_and_invalid(self):
        out, err = self.run_status()
        self.assertFalse(err, out)
        self.assertIn("任务清单：\n暂无任务清单（可用 todo 工具写入）", out)

        self.write(".wizard/todo.json", "")
        out, err = self.run_status()
        self.assertIn("暂无任务清单（可用 todo 工具写入）", out)

        self.write(".wizard/todo.json", "{not-json")
        out, err = self.run_status()
        self.assertFalse(err, out)
        self.assertIn("任务清单：\n任务清单文件内容损坏，请用 action=write 重新写入清单", out)

        self.write(".wizard/todo.json", json.dumps({"items": [{"content": "A", "status": "pending"}, {"content": "B", "status": "pending"}]}))
        out, err = self.run_status()
        self.assertIn("任务清单（0/2 已完成）\n1. [pending] A\n2. [pending] B", out)

        self.write(".wizard/todo.json", json.dumps({"items": []}))
        out, err = self.run_status()
        self.assertIn("任务清单：\n当前任务清单为空。\n", out)

        too_many = [{"content": "任务 %d" % i, "status": "pending"} for i in range(21)]
        self.write(".wizard/todo.json", json.dumps({"items": too_many}))
        out, err = self.run_status()
        self.assertIn("任务清单最多 20 项，请合并或精简", out)

        self.write(".wizard/todo.json", json.dumps({
            "items": [
                {"content": "A", "status": "in_progress"},
                {"content": "B", "status": "in_progress"},
            ]
        }))
        out, err = self.run_status()
        self.assertIn("同一时间最多只能有一个 in_progress 任务", out)

        long_explanation = "说" * 500
        self.write(".wizard/todo.json", json.dumps({
            "items": [{"content": "A", "status": "completed"}],
            "explanation": long_explanation,
        }, ensure_ascii=False))
        out, err = self.run_status()
        self.assertIn("说明：" + "说" * 400, out)
        self.assertNotIn("说" * 401, out)

    def test_checkpoints_section_empty_and_recent_three(self):
        out, err = self.run_status()
        self.assertFalse(err, out)
        self.assertIn("检查点：暂无（修改文件前可用 checkpoint(action=create) 创建）", out)

        for hour in range(5):
            self.make_checkpoint("cp-20261226-%02d0000" % (10 + hour), note="第%d个" % hour)
        self.make_checkpoint("not-a-checkpoint", note="忽略")
        out, err = self.run_status()
        self.assertFalse(err, out)
        self.assertIn("检查点：共 5 个，最近 3 个：", out)
        section = out.split("检查点：共 5 个，最近 3 个：\n", 1)[1].split("\n当前任务临时目录：", 1)[0]
        rows = [line for line in section.splitlines() if line.startswith("- ")]
        self.assertEqual(3, len(rows))
        self.assertTrue(rows[0].startswith("- cp-20261226-140000 · 2026-12-26 12:00:00 · 12 B · 第4个"))
        self.assertTrue(rows[1].startswith("- cp-20261226-130000"))
        self.assertTrue(rows[2].startswith("- cp-20261226-120000"))
        self.assertNotIn("cp-20261226-110000", section)
        self.assertNotIn("not-a-checkpoint", out)

    def test_scratch_task_id_sanitization_and_missing_directory(self):
        os.environ["WMB_TASK_ID"] = "../evil"
        out, err = self.run_status()
        self.assertFalse(err, out)
        self.assertIn("当前任务临时目录：/root/.wizard/scratch/default（0 个文件，0 B）", out)
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "evil")))

        self.write(".wizard/scratch/default/a.bin", "1234567")
        out, _ = self.run_status()
        self.assertIn("当前任务临时目录：/root/.wizard/scratch/default（1 个文件，7 B）", out)

        os.environ["WMB_TASK_ID"] = "task;bad id!"
        self.write(".wizard/scratch/taskbadid/two.txt", "ab")
        out, _ = self.run_status()
        self.assertIn("当前任务临时目录：/root/.wizard/scratch/taskbadid（1 个文件，2 B）", out)

        os.environ["WMB_TASK_ID"] = " safe_task-1 "
        self.write(".wizard/scratch/safe_task-1/three.txt", "abc")
        out, _ = self.run_status()
        self.assertIn("当前任务临时目录：/root/.wizard/scratch/safe_task-1（1 个文件，3 B）", out)

    def test_memory_failure_truncation_and_stop_in_finally(self):
        os.environ["WMB_TASK_ID"] = "default"
        os.environ["FAKE_PSQL_CODE"] = "1"
        os.environ["FAKE_PSQL_OUT"] = "E" * 800
        out, err = self.run_status()
        self.assertFalse(err, out)
        memory_line = next(line for line in out.splitlines() if line.startswith("长期记忆："))
        self.assertTrue(memory_line.startswith("长期记忆：读取记忆状态失败："))
        self.assertEqual(400, len(memory_line) - len("长期记忆："))
        self.assertEqual("E" * (400 - len("读取记忆状态失败：")), memory_line[len("长期记忆：读取记忆状态失败："):])
        log = self.fake_log()
        self.assertTrue(log[-1].endswith(" stop"), log)
        sql = self.captured_sql()
        self.assertIn("scope_key = ''", sql)
        self.assertIn("parent_workspace_id = 'default'", sql)

        # psql 成功但输出为空：状态报告全 0，连接串使用实际配置
        os.environ["FAKE_PSQL_CODE"] = "0"
        os.environ["FAKE_PSQL_OUT"] = "\n"
        out, err = self.run_status()
        self.assertFalse(err, out)
        self.assertIn(
            "长期记忆：容器记忆库已连接：PostgreSQL + pgvector。对话级 0 条，工作区级 0 条，"
            "全局级 0 条；当前上下文可用 0 条，待审批全局提升 0 条。",
            out,
        )

        # pg_ctl start 失败：输出读取失败且不尝试 stop（启动前已失败）
        open(self.fake_pg_log, "w").close()
        os.environ["FAKE_PG_START_CODE"] = "1"
        os.environ["FAKE_PG_START_ERR"] = "启动失败" * 300
        out, err = self.run_status()
        self.assertFalse(err, out)
        memory_line = next(line for line in out.splitlines() if line.startswith("长期记忆："))
        self.assertTrue(memory_line.startswith("长期记忆：读取记忆状态失败：启动失败"))
        self.assertLessEqual(len(memory_line) - len("长期记忆："), 400)
        log = self.fake_log()
        self.assertFalse(any(" stop" in line for line in log), log)
        self.assertTrue(any(" start" in line for line in log), log)

    def test_output_truncated_to_8000(self):
        os.environ["WMB_TASK_ID"] = "t" * 64
        os.environ["WMB_SOCKET_DIR"] = "/tmp/" + ("s" * 100)
        os.environ["WMB_DATABASE"] = "d" * 100
        for index in range(20):
            self.write(("f%02d-" % index) + ("x" * 251), "y")
        for index in range(3):
            self.make_checkpoint("cp-20261226-1%d0000" % index, note=("备" * 200) + str(index))
        self.write(".wizard/todo.json", json.dumps({
            "items": [
                {"content": "任务%02d" % i + "长" * 190, "status": "in_progress" if i == 0 else "pending"}
                for i in range(15)
            ],
            "explanation": "说明" * 150,
        }, ensure_ascii=False))
        out, err = self.run_status()
        self.assertFalse(err, out)
        self.assertEqual(8000, len(out))
        self.assertNotIn("查看具体记忆用 memory_search", out)

    def test_invalid_args_and_wmb_tool_run_roundtrip(self):
        out, err = self.run_status(["not", "object"])
        self.assertTrue(err)
        self.assertEqual("参数必须是 JSON 对象。", out)

        global_root = os.path.join(self.tmp, "global-tools")
        workspace_root = os.path.join(self.tmp, "workspace-tools")
        cwd = os.path.join(self.tmp, "cwd")
        os.makedirs(cwd)
        env = dict(os.environ)
        env.update({
            "WIZARD_GLOBAL_TOOLS": global_root,
            "WIZARD_WORKSPACE_TOOLS": workspace_root,
            "WIZARD_TOOL_CWD": cwd,
            "WMB_WORK_HOME": self.home,
            "WMB_TASK_ID": "e2e-task",
            "WMB_WORKSPACE_ID": "e2e-ws",
            "WMB_ACTIVE_JOBS": "0",
            "PYTHONDONTWRITEBYTECODE": "1",
        })
        for name in ("checkpoint", "workspace_status"):
            proc = subprocess.run(
                [PY, "-B", TOOL, "validate", os.path.join(PRELOAD, name)],
                capture_output=True, text=True, env=env, cwd=cwd,
            )
            self.assertEqual(0, proc.returncode, proc.stderr)
            self.assertIn("OK\t%s\t" % name, proc.stdout)
            proc = subprocess.run(
                [PY, "-B", TOOL, "install", os.path.join(PRELOAD, name), "--scope", "global"],
                capture_output=True, text=True, env=env, cwd=cwd,
            )
            self.assertEqual(0, proc.returncode, proc.stderr)

        self.write("note.txt", "v1")
        proc = subprocess.run(
            [PY, "-B", TOOL, "run", "checkpoint"], input='{"action":"create","note":"端到端"}',
            capture_output=True, text=True, env=env, cwd=cwd,
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertIn("已创建检查点：cp-", proc.stdout)
        cid = re.search(r"(cp-[0-9]{8}-[0-9]{6}(?:-[0-9]{1,2})?)", proc.stdout).group(1)
        self.write("note.txt", "v2")
        proc = subprocess.run(
            [PY, "-B", TOOL, "run", "checkpoint"], input=json.dumps({"action": "restore", "id": cid}),
            capture_output=True, text=True, env=env, cwd=cwd,
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertIn("已把工作目录 /root 恢复到检查点 " + cid, proc.stdout)
        self.assertEqual("v1", self.read("note.txt"))

        proc = subprocess.run(
            [PY, "-B", TOOL, "run", "workspace_status"], input="{}",
            capture_output=True, text=True, env=env, cwd=cwd,
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertIn("工作区 /root：1 个文件", proc.stdout)
        self.assertIn("任务清单：\n暂无任务清单（可用 todo 工具写入）", proc.stdout)
        self.assertIn("检查点：共 2 个，最近 2 个：", proc.stdout)
        self.assertIn("当前任务临时目录：/root/.wizard/scratch/e2e-task", proc.stdout)
        self.assertIn("长期记忆：容器记忆库已连接：PostgreSQL + pgvector。", proc.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
