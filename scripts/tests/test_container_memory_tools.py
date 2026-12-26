#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""记忆子系统预置包自测（Python3 标准库 unittest，不访问真实网络或真实 PostgreSQL）。

运行：
  python3 scripts/tests/test_container_memory_tools.py
"""

import contextlib
import hashlib
import importlib.util
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest

sys.dont_write_bytecode = True

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
WMB_TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
PY = sys.executable
SEARCH_DIR = os.path.join(PRELOAD, "memory_search")


def _load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


# 直接加载 memory_search 包内的共享实现（四个包内的 memory_core.py 必须逐字节一致）
sys.path.insert(0, SEARCH_DIR)
try:
    core = _load_module("memory_core_under_test", os.path.join(SEARCH_DIR, "memory_core.py"))
finally:
    sys.path.remove(SEARCH_DIR)


@contextlib.contextmanager
def env_override(values=None, remove=()):
    values = values or {}
    saved = {key: os.environ.get(key) for key in list(values.keys()) + list(remove)}
    try:
        for key in remove:
            os.environ.pop(key, None)
        for key, value in values.items():
            os.environ[key] = value
        yield
    finally:
        for key, value in saved.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value


def load_main(package_name):
    """加载某个预置包的 main.py；返回 (main_module, core_module)。"""
    pkg_dir = os.path.join(PRELOAD, package_name)
    if "memory_core" not in sys.modules:
        sys.path.insert(0, pkg_dir)
        _load_module("memory_core", os.path.join(pkg_dir, "memory_core.py"))
        sys.path.remove(pkg_dir)
    # 确保 main.py 中 import memory_core 命中共享实现
    if pkg_dir not in sys.path:
        sys.path.insert(0, pkg_dir)
    module = _load_module(package_name + "_main", os.path.join(pkg_dir, "main.py"))
    return module, sys.modules["memory_core"]


def fake_exec(handler):
    calls = []

    def executor(sql, timeout=60000):
        calls.append((sql, timeout))
        return handler(sql, timeout, len(calls))

    return executor, calls


class VectorGoldenTests(unittest.TestCase):
    def test_向量golden与kotlin浮点格式逐字节兼容(self):
        # 由与 MemoryVector.kt 完全相同的 Java float 逻辑计算得到的黄金值
        expected = {
            "VPN": "d8bb24da04a30adb49ff57141ffc80a6fb1978cb18b8105f51cee2e5c0b59637",
            "用户喜欢喝美式咖啡": "81d02a92fd62667013b5da8ec570474fe396f9182bef7d1e03197ed37e61ad2e",
            "Alpine 镜像源 https://mirrors.tuna.tsinghua.edu.cn/alpine /etc/apk/repositories":
                "dcbf7f610abfeb7f9c97860c7f2a6eee8968ac6302eb83996627123faa7c84f8",
            "": "4ac0ee5fff229964bba99c83e71c4e67b24cfe2fb3eb75745bf73c1891364a39",
        }
        for text, digest in expected.items():
            literal = core.MemoryVector.literal(text)
            self.assertEqual(digest, hashlib.sha256(literal.encode("utf-8")).hexdigest(), text)
            self.assertRegex(literal, r"^\[-?\d+\.\d{6}(,-?\d+\.\d{6}){255}\]$")

    def test_向量确定且归一化(self):
        vector = core.MemoryVector.embed("VPN 项目 记住")
        self.assertEqual(256, len(vector))
        length = sum(v * v for v in vector) ** 0.5
        self.assertAlmostEqual(1.0, length, places=5)
        self.assertEqual(vector, core.MemoryVector.embed("VPN 项目 记住"))
        self.assertTrue(all(v == 0.0 for v in core.MemoryVector.embed("   ")))
        # 中文单字、二元组、英文词与字符三元组都参与哈希
        self.assertEqual(core.MemoryVector.embed("咖啡"), core.MemoryVector.embed("咖啡"))
        self.assertNotEqual(core.MemoryVector.embed("咖啡"), core.MemoryVector.embed("拿铁"))


class MemorySqlTests(unittest.TestCase):
    def test_表结构查询只覆盖固定记忆表(self):
        for sql in (core.MemorySql.schema_columns(), core.MemorySql.schema_indexes(),
                    core.MemorySql.schema_vector_columns()):
            self.assertIn("'wizard_memories'", sql)
            self.assertIn("'wizard_memory_promotions'", sql)
        self.assertIn("information_schema.columns", core.MemorySql.schema_columns())
        self.assertIn("pg_indexes", core.MemorySql.schema_indexes())
        self.assertIn("pg_extension", core.MemorySql.schema_extensions())
        self.assertIn("pg_attribute", core.MemorySql.schema_vector_columns())

    def test_写入SQL作用域转义与合并解析(self):
        sql = core.MemorySql.store(
            text="it's a preference",
            kind="preference",
            importance=1.5,
            workspace_id="w'1",
            scope=core.MemoryScope.WORKSPACE,
            scope_key="w'1",
            parent_workspace_id="",
            promoted_from="conv#1",
        )
        self.assertIn("'it''s a preference'", sql)
        self.assertIn("scope = 'workspace' AND scope_key = 'w''1'", sql)
        self.assertIn("LEAST(1.0, GREATEST(m.importance, 1.000) + 0.05)", sql)
        self.assertIn("promoted_from = CASE WHEN 'conv#1' <> '' THEN 'conv#1' ELSE m.promoted_from END", sql)
        self.assertIn("NULLIF('', '')", sql)
        self.assertIn("E'\\t'", sql)
        self.assertIn("SELECT id || E'\\t' || 'merged' AS info FROM updated", sql)
        self.assertIn("SELECT id || E'\\t' || 'inserted' AS info FROM inserted", sql)
        global_sql = core.MemorySql.store(
            text="x", kind="fact", importance=0.01, workspace_id="global",
            scope=core.MemoryScope.GLOBAL, scope_key="global",
        )
        self.assertIn("scope = 'global' AND scope_key = 'global'", global_sql)
        self.assertIn("NULLIF('', ''), ''", global_sql)
        self.assertIn("GREATEST(m.importance, 0.100)", global_sql)

    def test_检索SQL按上下文分池并支持类型过滤(self):
        vec = core.MemoryVector.literal("VPN")
        sql = core.MemorySql.search(vec, "fact", "w'1", "c1")
        self.assertIn("SELECT 'conversation'", sql)
        self.assertIn("SELECT 'workspace'", sql)
        self.assertIn("SELECT 'global'", sql)
        self.assertIn("scope_key = 'c1' AND parent_workspace_id = 'w''1' AND kind = 'fact'", sql)
        self.assertIn("LIMIT 15)\nUNION ALL\n", sql)
        self.assertIn("LIMIT 8)", sql)
        self.assertTrue(sql.endswith(";"))
        no_conv = core.MemorySql.search(vec, "", "w1", "")
        self.assertNotIn("SELECT 'conversation'", no_conv)
        self.assertNotIn("AND kind =", no_conv)
        self.assertIn("scope = 'workspace' AND scope_key = 'w1'", no_conv)

    def test_最近删除与状态SQL按作用域过滤(self):
        recent = core.MemorySql.recent("w1", "c1", 5)
        self.assertIn("(scope = 'workspace' AND scope_key = 'w1') OR (scope = 'conversation' AND scope_key = 'c1'", recent)
        self.assertIn("OR scope = 'global') ORDER BY id DESC LIMIT 5;", recent)
        self.assertNotIn("conversation", core.MemorySql.recent("w1", "", 5))
        delete = core.MemorySql.delete(3, "w1", "c1")
        self.assertIn("DELETE FROM wizard_memories WHERE id = 3 AND (scope = 'global' OR (scope = 'workspace' AND scope_key = 'w1') OR (scope = 'conversation' AND scope_key = 'c1' AND parent_workspace_id = 'w1')) RETURNING id;", delete)
        self.assertNotIn("conversation", core.MemorySql.delete(3, "w1", ""))
        status = core.MemorySql.status("w1", "c1")
        self.assertIn("scope_key = 'c1' AND parent_workspace_id = 'w1'", status)
        self.assertIn("wizard_memory_promotions WHERE status = 'pending'", status)
        self.assertTrue(status.endswith("OR scope = 'global'));"))
        self.assertNotIn(" OR (scope = 'conversation'", core.MemorySql.status("w1", ""))

    def test_提升审批队列SQL与清理SQL(self):
        queue = core.MemorySql.queue_promotion("偏好'x", "preference", 0.8, "c1", "")
        self.assertIn("'偏好''x'", queue)
        self.assertIn("'preference', 0.800", queue)
        self.assertIn("'global', 'c1', 'conversation:c1'", queue)
        self.assertIn("SELECT 'queued' AS info FROM ins", queue)
        self.assertIn("SELECT 'pending_duplicate' WHERE NOT EXISTS (SELECT 1 FROM ins);", queue)
        no_conv = core.MemorySql.queue_promotion("x", "fact", 0.5, "", "")
        self.assertIn("'global', '', ''", no_conv)
        explicit = core.MemorySql.queue_promotion("x", "fact", 0.5, "c2", "conversation:c1#8")
        self.assertIn("'conversation:c1#8'", explicit)
        pending = core.MemorySql.pending_promotions(7)
        self.assertIn("WHERE status = 'pending' AND target_scope = 'global' ORDER BY id DESC LIMIT 7;", pending)
        self.assertIn("LIMIT 1;", core.MemorySql.promotion_row(9))
        self.assertIn("status = 'approved', decided_at = now()", core.MemorySql.update_promotion_status(9, "approved"))
        self.assertIn("WHERE id = 9 AND status = 'pending' RETURNING id;", core.MemorySql.update_promotion_status(9, "approved"))
        purge_ws = core.MemorySql.purge_workspace("w'1")
        self.assertIn("scope = 'workspace' AND scope_key = 'w''1'", purge_ws)
        self.assertNotIn("scope = 'global'", purge_ws)
        purge_conv = core.MemorySql.purge_conversation("c1", "w1")
        self.assertIn("scope = 'conversation'", purge_conv)
        self.assertNotIn("scope = 'global'", purge_conv)
        self.assertIn("LIMIT 40;", core.MemorySql.conversation_memories("c1", "w1"))


class MemoryRankingTests(unittest.TestCase):
    now = 1_800_000_000_000

    def _record(self, rid, content, score, scope="workspace", key="w1", parent="", **kwargs):
        return core.MemoryRecord(
            rid, content, score,
            kind=kwargs.get("kind", "fact"),
            importance=kwargs.get("importance", 0.5),
            created_at_millis=kwargs.get("created", self.now),
            access_count=kwargs.get("access", 0),
            last_accessed_millis=kwargs.get("last_access", 0),
            scope=scope, scope_key=key, parent_workspace_id=parent,
        )

    def test_归一化指纹与类型推断(self):
        self.assertEqual("用户 喜欢 美式咖啡", core.MemoryRanking.normalize_content("  用户   喜欢\t美式咖啡\n"))
        self.assertEqual("", core.MemoryRanking.normalize_content("\u0000 \n"))
        self.assertEqual(
            core.MemoryRanking.content_hash("  用户 喜欢 \n 美式咖啡  "),
            core.MemoryRanking.content_hash("用户 喜欢 美式咖啡"),
        )
        self.assertEqual("preference", core.MemoryRanking.normalize_kind("", "用户希望以后回答简洁一点"))
        self.assertEqual("task", core.MemoryRanking.normalize_kind("", "下一步继续修复容器"))
        self.assertEqual("conclusion", core.MemoryRanking.normalize_kind("", "已经完成登录模块，结论是通过"))
        self.assertEqual("fact", core.MemoryRanking.normalize_kind("unknown", "容器路径是 /var/lib/wizard"))
        self.assertEqual("preference", core.MemoryRanking.normalize_kind("偏好", "随便"))
        self.assertEqual("conclusion", core.MemoryRanking.normalize_kind("结论", "随便"))
        self.assertEqual("preference", core.MemoryRanking.normalize_kind_filter("preference"))
        self.assertEqual("", core.MemoryRanking.normalize_kind_filter("all"))
        self.assertEqual("", core.MemoryRanking.normalize_kind_filter("none"))
        self.assertTrue(core.MemoryRanking.is_allowed_kind(""))
        self.assertTrue(core.MemoryRanking.is_allowed_kind("偏好"))
        self.assertFalse(core.MemoryRanking.is_allowed_kind("bad"))
        self.assertAlmostEqual(0.88, core.MemoryRanking.infer_importance("必须记住这个关键偏好", "preference"))
        self.assertEqual(0.5, core.MemoryRanking.infer_importance("普通事实", "fact"))

    def test_关键词与关键标识命中可超过略高向量相似度(self):
        exact = core.MemoryRecord(
            1, "Alpine 镜像源地址是 https://mirrors.tuna.tsinghua.edu.cn/alpine ，配置文件 /etc/apk/repositories",
            0.78, "fact", 0.5, self.now,
        )
        unrelated = core.MemoryRecord(2, "晚餐准备吃火锅和烧烤", 0.84, "fact", 0.5, self.now)
        hits = core.MemoryRanking.rank(
            "清华 alpine 镜像源 /etc/apk/repositories", [unrelated, exact], 2, self.now,
        )
        self.assertEqual(1, hits[0].record.id)
        self.assertGreater(hits[0].anchor_score, 0.9)
        self.assertGreater(hits[0].lexical_score, 0.5)

    def test_时间衰减与历史查询不惩罚旧记忆(self):
        old = core.MemoryRecord(1, "用户喜欢喝美式咖啡", 0.8, created_at_millis=self.now - 180 * 86400000, access_count=50)
        fresh = core.MemoryRecord(2, "用户喜欢喝美式咖啡", 0.8, created_at_millis=self.now)
        normal = core.MemoryRanking.rank("用户喜欢喝什么", [old, fresh], 2, self.now)
        self.assertEqual(2, normal[0].record.id)
        self.assertTrue(0.3 <= normal[-1].recency_factor <= 0.33)
        temporal = core.MemoryRanking.rank("之前用户喜欢喝什么", [old, fresh], 2, self.now)
        self.assertEqual(1.0, temporal[0].recency_factor)
        self.assertLess(abs(temporal[0].final_score - temporal[1].final_score), 0.05)
        hit = core.MemoryRecord(1, "Alpine 镜像源", 0.9, created_at_millis=self.now)
        self.assertEqual([], core.MemoryRanking.rank("完全无关的问题", [hit], 5, self.now, min_score=0.95))
        self.assertEqual(1, len(core.MemoryRanking.rank("Alpine 镜像源", [hit], 5, self.now, min_score=0.1)))
        self.assertEqual([], core.MemoryRanking.rank("x", [hit], 0, self.now))

    def test_三级检索作用域配额全局强匹配与去重(self):
        records = [
            self._record(1, "VPN 项目使用 Kotlin 开发", 0.9, "conversation", "c1", "w1"),
            self._record(2, "VPN 项目使用 Kotlin 开发", 0.9, "workspace", "w1"),
            self._record(3, "VPN 项目使用 Kotlin 开发", 0.9, "global", "global"),
            self._record(4, "其他工作区的 VPN 项目记忆", 0.95, "workspace", "w2"),
            self._record(5, "其他对话的 VPN 项目记忆", 0.95, "conversation", "c2", "w1"),
        ]
        result = core.MemoryRanking.retrieve("VPN 项目", records, "w1", "c1", 8, self.now)
        self.assertEqual([1], [hit.record.id for hit in result.hits])
        self.assertIn("越界", result.trace)
        self.assertIn("跨级重复2", result.trace)

        many = []
        for i in range(1, 7):
            many.append(self._record(i, "VPN 项目结论 %d" % i, 0.9, "conversation", "c1", "w1"))
        for i in range(7, 13):
            many.append(self._record(i, "VPN 项目契约 %d" % i, 0.92, "workspace", "w1"))
        many.append(self._record(13, "VPN 项目全局约束", 0.9, "global", "global"))
        limited = core.MemoryRanking.retrieve("VPN 项目", many, "w1", "c1", 8, self.now)
        conv = [hit for hit in limited.hits if hit.scope == "conversation"]
        ws = [hit for hit in limited.hits if hit.scope == "workspace"]
        self.assertEqual(3, len(conv))
        self.assertEqual(3, len(ws))
        self.assertEqual("conversation", limited.hits[0].scope)
        self.assertIn("配额 对话 3/3、工作区 3/3、全局 1/2", limited.trace)

        strong = core.MemoryRanking.retrieve(
            "回答偏好",
            [
                self._record(1, "用户周末喜欢爬山", 0.55, "global", "global"),
                self._record(2, "用户偏好回答直接给结论", 0.88, "global", "global"),
            ],
            "w1", "c1", 8, self.now,
        )
        self.assertEqual([2], [hit.record.id for hit in strong.hits])
        self.assertEqual("全局（背景约束）", core.MemoryScope.display_label(strong.hits[0].scope))

        anchors = core.MemoryRanking.retrieve(
            "0.0.1 的启动崩溃怎么修",
            [
                self._record(1, "用户喜欢深色主题", 0.98, "workspace", "w1"),
                self._record(2, "版本 0.0.1 修复了启动崩溃", 0.5, "workspace", "w1"),
            ],
            "w1", "c1", 5, self.now,
        )
        self.assertEqual([2], [hit.record.id for hit in anchors.hits])
        self.assertIn("标识未命中", anchors.trace)

    def test_空候选检索留痕与相似内容去重(self):
        empty = core.MemoryRanking.retrieve("x", [], "w1", "c1", 8, self.now)
        self.assertEqual("检索留痕：无候选", empty.trace)
        self.assertTrue(core.MemoryRanking.is_duplicate_content(" 用户 喜欢 \n咖啡 ", "用户 喜欢 咖啡"))
        self.assertFalse(core.MemoryRanking.is_duplicate_content("", "x"))
        self.assertFalse(core.MemoryRanking.is_duplicate_content("用户喜欢咖啡", "服务器部署在东京"))
        self.assertFalse(core.MemoryRanking.is_duplicate_content("用户喜欢咖啡", "VPN 端口 54329 与路径 /etc/apk/repositories"))


class MemorySchemaReportTests(unittest.TestCase):
    def test_解析字段索引扩展向量与维度(self):
        col1 = core.MemorySchemaReport.parse_column("wizard_memories\tembedding\tARRAY\tNO\t\tvector")
        col2 = core.MemorySchemaReport.parse_column("wizard_memories\tcontent\ttext\tNO\t\ttext")
        col3 = core.MemorySchemaReport.parse_column("wizard_memory_promotions\tstatus\ttext\tNO\t'pending'::text\ttext")
        self.assertTrue(col1 is not None and not col1.nullable and col1.udt == "vector")
        self.assertIsNone(core.MemorySchemaReport.parse_column("too\tshort"))
        idx = core.MemorySchemaReport.parse_index("wizard_memories\tidx_kind\tCREATE INDEX ON wizard_memories(kind)")
        ext = core.MemorySchemaReport.parse_extension("vector\t0.8.7")
        vec = core.MemorySchemaReport.parse_vector("wizard_memories\tembedding\t256")
        self.assertIsNone(core.MemorySchemaReport.parse_index("a\tb"))
        self.assertIsNone(core.MemorySchemaReport.parse_extension("vector"))
        self.assertIsNone(core.MemorySchemaReport.parse_vector("a\tb\tnope"))
        self.assertIsNone(core.MemorySchemaReport.vector_dimension(-1))
        self.assertEqual(256, core.MemorySchemaReport.vector_dimension(256))
        report = core.MemorySchemaReport.format([col1, col2, col3], [idx], [ext], [vec])
        self.assertIn("【表 wizard_memories】", report)
        self.assertIn("【表 wizard_memory_promotions】", report)
        self.assertIn("- embedding：vector，非空", report)
        self.assertIn("默认 'pending'::text", report)
        self.assertIn("  - idx_kind：CREATE INDEX ON wizard_memories(kind)", report)
        self.assertIn("  向量列 embedding：维度 256", report)
        self.assertIn("- vector 版本 0.8.7", report)
        self.assertFalse(report.endswith("\n"))
        empty = core.MemorySchemaReport.format([], [], [], [])
        self.assertIn("（未读取到列定义）", empty)
        self.assertIn("（未读取到扩展列表）", empty)
        unknown = core.MemorySchemaReport.format([col1], [], [], [core.MemorySchemaVector("wizard_memories", "embedding", -1)])
        self.assertIn("维度未知", unknown)


class MemoryActionTests(unittest.TestCase):
    def setUp(self):
        self.patch = env_override(
            {"WMB_WORKSPACE_ID": "w1", "WMB_TASK_ID": "c1"},
            remove=("WMB_PGDATA", "WMB_SOCKET_DIR", "WMB_PGPORT", "WMB_DB_USER", "WMB_DATABASE"),
        )
        self.patch.__enter__()
        self.addCleanup(self.patch.__exit__, None, None, None)
        self.config = core.PgConfig()

    def test_写入合并插入与全局审批提示(self):
        executor, calls = fake_exec(lambda sql, timeout, n: (0, ["7\tinserted"]))
        output, error = core.memory_tool(
            "store", content="用户 喜欢 美式咖啡", kind="偏好", scope="", exec_sql=executor, config=self.config,
        )
        self.assertFalse(error)
        self.assertEqual("已存入工作区记忆 #7（类型 preference，重要度 0.78，PostgreSQL 向量库已保存）", output)
        sql, timeout = calls[0]
        self.assertEqual(60000, timeout)
        self.assertIn("scope = 'workspace' AND scope_key = 'w1'", sql)
        self.assertNotIn("conversation", sql)

        merged, merged_error = core.memory_tool(
            "store", content="用户 喜欢 美式咖啡", kind="", scope="conversation",
            exec_sql=fake_exec(lambda *_: (0, ["5\tmerged"]))[0], config=self.config,
        )
        self.assertFalse(merged_error)
        self.assertTrue(merged.startswith("已与已有对话记忆 #5 合并强化（类型 preference"))

        global_output, global_error = core.memory_tool(
            "store", content="跨项目约定", kind="", scope="global",
            exec_sql=fake_exec(lambda *_: (0, ["9\tinserted"]))[0], config=self.config,
        )
        self.assertFalse(global_error)
        self.assertIn("已存入全局（背景约束）记忆 #9（已经用户批准）（类型 fact，重要度 0.50", global_output)
        self.assertIn("PostgreSQL 向量库已保存", global_output)

        no_row, no_row_error = core.memory_tool(
            "store", content="x", exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config,
        )
        self.assertFalse(no_row_error)
        self.assertEqual("写入成功，但没有返回记忆编号", no_row)

    def test_写入校验作用域上下文与长度(self):
        calls = []
        def executor(sql, timeout=60000):
            calls.append(sql)
            return 0, ["1\tinserted"]
        self.assertEqual("memory_save 需要提供 content（要记住的内容）",
                         core.memory_tool("store", content="  ", exec_sql=executor, config=self.config)[0])
        long_text = "字" * 4001
        self.assertEqual("记忆内容过长（4001 字），请压缩到 4000 字以内。",
                         core.memory_tool("store", content=long_text, exec_sql=executor, config=self.config)[0])
        self.assertEqual(
            "scope 取值非法：outerspace。合法作用域为 global（全局）、workspace（工作区）、conversation（对话）。",
            core.memory_tool("store", content="x", scope="outerspace", exec_sql=executor, config=self.config)[0],
        )
        self.assertEqual(
            "kind 取值非法：bad。合法类型为 preference、fact、task、conclusion、general。",
            core.memory_tool("store", content="x", kind="bad", exec_sql=executor, config=self.config)[0],
        )
        with env_override({"WMB_TASK_ID": "default"}):
            out, err = core.memory_tool(
                "store", content="x", scope="conversation", exec_sql=executor, config=self.config,
            )
            self.assertTrue(err)
            self.assertEqual("当前没有对话上下文，不能写入对话级记忆；请改用 workspace 或 global（全局需审批）。", out)
        with env_override({"WMB_TASK_ID": "default"}):
            # 默认对话无上下文仍可写工作区
            out, err = core.memory_tool("store", content="x", scope="workspace", exec_sql=executor, config=self.config)
            self.assertFalse(err)
        self.assertIn("scope = 'workspace' AND scope_key = 'w1'", calls[-1])
        # 别名作用域被识别并转换为规范 wire 值
        with env_override({"WMB_TASK_ID": "c9", "WMB_WORKSPACE_ID": "w9"}):
            out, err = core.memory_tool("store", content="x", scope="对话", exec_sql=executor, config=self.config)
            self.assertFalse(err)
            self.assertIn("'conversation', 'c9', NULLIF('w9', ''), ''", calls[-1])

    def test_检索输出排序解析与空结果(self):
        rows = [
            "workspace\t42\t0.8000\tfact\t0.50\t0\t0\t0\tVPN 项目使用 Kotlin 开发",
            "global\t43\t0.9100\tpreference\t0.80\t0\t0\t0\tVPN 项目偏好简洁回答",
            "bad line without tabs",
            "workspace\tnope\t0.8\tfact\t0.5\t0\t0\t0\t跳过",
        ]
        executor, calls = fake_exec(lambda *_: (0, rows))
        output, error = core.memory_tool(
            "search", query="VPN 项目", limit=8, kind="all", min_score=-1,
            exec_sql=executor, config=self.config,
        )
        self.assertFalse(error)
        self.assertTrue(output.startswith("找到 2 条相关记忆（按作用域配额与相关度排序）：\n"))
        lines = output.splitlines()
        self.assertTrue(lines[1].startswith("• [工作区 · #42 · 综合 "))
        self.assertIn("向量 0.800 · fact] VPN 项目使用 Kotlin 开发", lines[1])
        self.assertTrue(lines[2].startswith("• [全局（背景约束） · #43 · 综合 "))
        self.assertIn("检索留痕：命中 工作区#42=", lines[3])
        self.assertIn("配额 对话 0/3、工作区 1/3、全局 1/2", lines[3])
        self.assertEqual(90000, calls[0][1])
        self.assertNotIn("AND kind =", calls[0][0])
        self.assertIn("SELECT 'conversation'", calls[0][0])

        empty_output, empty_error = core.memory_tool(
            "search", query="不存在", exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config,
        )
        self.assertFalse(empty_error)
        self.assertEqual("没有找到相关记忆；可以降低 min_score 或换个关键词。\n检索留痕：无候选", empty_output)
        missing = core.memory_tool("search", query="  ", exec_sql=executor, config=self.config)
        self.assertEqual("memory_search(action=search) 需要提供 query（要检索的问题或关键词）", missing[0])
        self.assertTrue(missing[1])
        # kind 过滤传进 SQL，limit 夹取 1..20
        filt_exec, filt_calls = fake_exec(lambda *_: (0, []))
        core.memory_tool("search", query="x", kind="fact", limit=99, exec_sql=filt_exec, config=self.config)
        self.assertIn("AND kind = 'fact'", filt_calls[0][0])
        self.assertIn("LIMIT 8);", filt_calls[0][0])
        # count 夹取：limit=0 时只返回 1 条
        three_rows = [
            "workspace\t1\t0.8\tfact\t0.5\t0\t0\t0\t第一条",
            "workspace\t2\t0.7\tfact\t0.5\t0\t0\t0\t第二条",
            "workspace\t3\t0.6\tfact\t0.5\t0\t0\t0\t第三条",
        ]
        clamped, _ = core.memory_tool(
            "search", query="条", limit=0, exec_sql=fake_exec(lambda *_: (0, three_rows))[0], config=self.config,
        )
        self.assertIn("找到 1 条相关记忆", clamped)
        self.assertNotIn("第二条", clamped)

    def test_最近与状态输出(self):
        now_sec = int(time.time() * 1000) // 1000
        rows = [
            "conversation\t12\t%d\tfact\t0.80\t旧对话内容" % (now_sec - 600),
            "weird\t13\t%d\tpreference\t0.90\t未知作用域回退" % now_sec,
        ]
        output, error = core.memory_tool(
            "recent", limit=5, exec_sql=fake_exec(lambda *_: (0, rows))[0], config=self.config,
        )
        self.assertFalse(error)
        self.assertIn("最近 2 条记忆：\n", output)
        self.assertRegex(output, r"\[对话 · #12 · fact · \d+ 分钟前\] 旧对话内容")
        self.assertIn("[工作区 · #13 · preference · ", output)
        self.assertIn("] 未知作用域回退", output)
        empty, empty_err = core.memory_tool("recent", exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config)
        self.assertFalse(empty_err)
        self.assertEqual("记忆库还是空的，可以先调用 memory_save 保存内容。", empty)
        # 默认对话不拼 conversation 条件
        no_conv_exec, no_conv_calls = fake_exec(lambda *_: (0, []))
        with env_override({"WMB_TASK_ID": "default"}):
            core.memory_tool("recent", exec_sql=no_conv_exec, config=self.config)
        self.assertNotIn("'conversation'", no_conv_calls[0][0])

        status_output, status_err = core.memory_tool(
            "status", exec_sql=fake_exec(lambda *_: (0, ["2\t5\t1\t3\t8"]))[0], config=self.config,
        )
        self.assertFalse(status_err)
        self.assertEqual(
            "容器记忆库已连接：PostgreSQL + pgvector。对话级 2 条，工作区级 5 条，全局级 1 条；"
            "当前上下文可用 8 条，待审批全局提升 3 条。\n"
            "容器内连接：psql -h /tmp -p 54329 -U postgres -d wizard_memory"
            "（仅本机 Unix socket 可用，外部不可连；本机受信任连接，未配置密码，不要在记忆或日志里记录口令）",
            status_output,
        )
        fallback, fallback_err = core.memory_tool(
            "status", exec_sql=fake_exec(lambda *_: (0, ["2\t5\t1\t3"]))[0], config=self.config,
        )
        self.assertFalse(fallback_err)
        self.assertIn("当前上下文可用 8 条", fallback)

    def test_删除待审批提升与审批动作(self):
        delete_out, delete_err = core.memory_tool(
            "delete", record_id=7, exec_sql=fake_exec(lambda *_: (0, ["7"]))[0], config=self.config,
        )
        self.assertFalse(delete_err)
        self.assertEqual("已删除记忆 #7", delete_out)
        missing_out, missing_err = core.memory_tool(
            "delete", record_id=7, exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config,
        )
        self.assertTrue(missing_err)
        self.assertEqual("没有找到编号为 7 的记忆，或它不属于当前工作区。", missing_out)
        invalid = core.memory_tool("delete", record_id=0, exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config)
        self.assertEqual("memory_review(action=delete) 需要提供有效的记忆编号 id", invalid[0])
        self.assertTrue(invalid[1])

        now_sec = int(time.time() * 1000) // 1000
        pending_rows = ["3\tpreference\t0.80\t%d\t全局偏好内容" % (now_sec - 120)]
        pending_out, pending_err = core.memory_tool(
            "pending", exec_sql=fake_exec(lambda *_: (0, pending_rows))[0], config=self.config,
        )
        self.assertFalse(pending_err)
        self.assertIn("待审批的全局记忆提升（请让用户选择：批准写入全局 / 留在工作区 / 丢弃）：\n", pending_out)
        self.assertRegex(pending_out, r"• \[#3 · preference · 重要度 0\.80 · \d+ 分钟前\] 全局偏好内容")
        self.assertTrue(pending_out.endswith("处理时调用 memory_review 的 approve、keep_local 或 reject，并带上对应 id。"))
        pending_empty, pending_empty_err = core.memory_tool(
            "pending", exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config,
        )
        self.assertFalse(pending_empty_err)
        self.assertEqual("没有待审批的全局记忆提升。", pending_empty)

        def approve_handler(sql, timeout, n):
            if "FROM wizard_memory_promotions" in sql and "LIMIT 1" in sql:
                return 0, ["11\tpreference\t0.80\thash\ttask-1:c\t跨项目偏好内容"]
            if "INSERT INTO wizard_memories" in sql:
                return 0, ["21\tmerged"]
            if "UPDATE wizard_memory_promotions SET status" in sql:
                return 0, ["11"]
            return 1, ["unexpected"]

        approve_exec, approve_calls = fake_exec(approve_handler)
        approve_out, approve_err = core.memory_tool(
            "approve", record_id=11, exec_sql=approve_exec, config=self.config,
        )
        self.assertFalse(approve_err)
        self.assertEqual("已处理待审批提升 #11：已合并到全局（背景约束）记忆 #21。", approve_out)
        self.assertEqual(30000, approve_calls[0][1])
        self.assertIn("scope = 'global' AND scope_key = 'global'", approve_calls[1][0])
        self.assertIn("'task-1:c'", approve_calls[1][0])
        self.assertIn("scope_key = 'global'", approve_calls[1][0])
        self.assertIn("status = 'approved'", approve_calls[2][0])
        self.assertEqual(30000, approve_calls[2][1])

        def keep_handler(sql, timeout, n):
            if "FROM wizard_memory_promotions" in sql and "LIMIT 1" in sql:
                return 0, ["12\tfact\t0.60\thash\t\t本地偏好内容"]
            if "INSERT INTO wizard_memories" in sql:
                return 0, ["22\tinserted"]
            if "UPDATE wizard_memory_promotions SET status" in sql:
                return 0, ["12"]
            return 1, ["unexpected"]

        keep_exec, keep_calls = fake_exec(keep_handler)
        keep_out, keep_err = core.memory_tool("keep_local", record_id=12, exec_sql=keep_exec, config=self.config)
        self.assertFalse(keep_err)
        self.assertEqual("已处理待审批提升 #12：已写入工作区记忆 #22。", keep_out)
        self.assertIn("scope = 'workspace' AND scope_key = 'w1'", keep_calls[1][0])
        self.assertIn("status = 'local'", keep_calls[2][0])

        missing_row = core.memory_tool(
            "approve", record_id=99, exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config,
        )
        self.assertTrue(missing_row[1])
        self.assertEqual("没有找到编号为 99 的待审批提升，可能已经处理。", missing_row[0])
        reject_out, reject_err = core.memory_tool(
            "reject", record_id=3, exec_sql=fake_exec(lambda *_: (0, ["3"]))[0], config=self.config,
        )
        self.assertFalse(reject_err)
        self.assertEqual("已丢弃待审批提升 #3。", reject_out)
        reject_missing = core.memory_tool(
            "reject", record_id=3, exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config,
        )
        self.assertTrue(reject_missing[1])
        self.assertEqual("没有找到编号为 3 的待审批提升，可能已经处理。", reject_missing[0])

    def test_错误前缀截断与不支持动作(self):
        long_err = "E" * 1500
        cases = [
            ("store", dict(content="x"), "记忆库操作失败："),
            ("search", dict(query="x"), "记忆检索失败："),
            ("recent", dict(), "记忆查询失败："),
            ("delete", dict(record_id=1), "删除记忆失败："),
            ("status", dict(), "读取记忆状态失败："),
            ("pending", dict(), "读取待审批提升失败："),
            ("approve", dict(record_id=1), "读取待审批提升失败："),
            ("reject", dict(record_id=1), "丢弃待审批提升失败："),
        ]
        for action, kwargs, prefix in cases:
            args = dict(content="", query="", record_id=-1, exec_sql=fake_exec(lambda *_: (2, [long_err]))[0], config=self.config)
            args.update(kwargs)
            output, error = core.memory_tool(action, **args)
            self.assertTrue(error, action)
            self.assertEqual(prefix + "E" * 1200, output, action)
        fallback = core.memory_tool(
            "status", exec_sql=fake_exec(lambda *_: (5, [""]))[0], config=self.config,
        )
        self.assertEqual("读取记忆状态失败：退出码 5", fallback[0])
        unsupported = core.memory_tool("wat", exec_sql=fake_exec(lambda *_: (0, []))[0], config=self.config)
        self.assertTrue(unsupported[1])
        self.assertEqual(
            "不支持的 action：wat，可用 store / search / recent / status / pending / approve / keep_local / reject / delete；"
            "请按用途分别使用 memory_search、memory_save 或 memory_review",
            unsupported[0],
        )

    def test_表结构报告动作与错误前缀(self):
        col_rows = [
            "wizard_memories\tembedding\tARRAY\tNO\t\tvector",
            "wizard_memories\tcontent\ttext\tNO\t\ttext",
            "wizard_memory_promotions\tstatus\ttext\tNO\t'pending'::text\ttext",
        ]
        idx_rows = ["wizard_memories\tidx_kind\tCREATE INDEX ON wizard_memories(kind)"]
        ext_rows = ["vector\t0.8.7"]
        vec_rows = ["wizard_memories\tembedding\t256"]

        def handler(sql, timeout, n):
            if "information_schema.columns" in sql:
                return 0, col_rows
            if "pg_indexes" in sql:
                return 0, idx_rows
            if "pg_extension" in sql:
                return 0, ext_rows
            if "pg_attribute" in sql:
                return 0, vec_rows
            return 1, ["unexpected"]

        executor, calls = fake_exec(handler)
        output, error = core.memory_schema_report(exec_sql=executor)
        self.assertFalse(error)
        self.assertEqual(4, len(calls))
        self.assertEqual(60000, calls[0][1])
        self.assertIn("记忆库表结构（只读，来自 PostgreSQL 系统目录）：", output)
        self.assertIn("向量列 embedding：维度 256", output)
        self.assertIn("vector 版本 0.8.7", output)
        prefixes = ["读取记忆表结构失败：", "读取记忆表索引失败：", "读取数据库扩展失败：", "读取向量列信息失败："]
        for fail_index, prefix in enumerate(prefixes):
            def fail_handler(sql, timeout, n, target=fail_index):
                if n - 1 == target:
                    return 3, ["失败了" + "x" * 1500]
                return 0, []
            out, err = core.memory_schema_report(exec_sql=fake_exec(fail_handler)[0])
            self.assertTrue(err)
            self.assertEqual(prefix + "失败了" + "x" * 1197, out)
        no_cols = core.memory_schema_report(
            exec_sql=fake_exec(lambda *_: (0, []))[0],
        )
        self.assertTrue(no_cols[1])
        self.assertEqual("查询成功，但没有读取到记忆表的列定义；请确认记忆库已完成初始化。", no_cols[0])


class MemoryMainWrapperTests(unittest.TestCase):
    def test_四个包共享模块完全一致(self):
        base = open(os.path.join(SEARCH_DIR, "memory_core.py"), "rb").read()
        for name in ("memory_save", "memory_review", "memory_schema"):
            self.assertEqual(base, open(os.path.join(PRELOAD, name, "memory_core.py"), "rb").read(), name)

    def test_各工具入口校验与转发的参数(self):
        search_mod, search_core = load_main("memory_search")
        save_mod, save_core = load_main("memory_save")
        review_mod, review_core = load_main("memory_review")
        schema_mod, schema_core = load_main("memory_schema")

        calls = []
        def fake_tool(action, **kwargs):
            calls.append((action, kwargs))
            return "ok-" + action, False
        originals = [search_core.memory_tool, save_core.memory_tool, review_core.memory_tool]
        try:
            search_core.memory_tool = fake_tool
            save_core.memory_tool = fake_tool
            review_core.memory_tool = fake_tool
            out, err = search_mod.execute({"action": "search"})
            self.assertTrue(err)
            self.assertIn("非空的 query", out)
            out, err = search_mod.execute({"action": "search", "query": "  "})
            self.assertTrue(err)
            self.assertEqual(0, len(calls))
            out, err = search_mod.execute({"action": "recent", "limit": 9})
            self.assertFalse(err)
            self.assertEqual("ok-recent", out)
            self.assertEqual(9, calls[-1][1]["limit"])
            out, err = search_mod.execute({"action": "", "query": "x", "kind": "fact", "min_score": 0.2})
            self.assertFalse(err)
            self.assertEqual("search", calls[-1][0])
            self.assertEqual("fact", calls[-1][1]["kind"])
            self.assertEqual(0.2, calls[-1][1]["min_score"])

            empty, err = save_mod.execute({"content": "  "})
            self.assertTrue(err)
            self.assertEqual("memory_save 需要提供非空的 content（要记住的内容）。", empty)
            bad_kind, err = save_mod.execute({"content": "x", "kind": "bad"})
            self.assertEqual("memory_save 的 kind 只能是 preference、fact、task、conclusion、general；当前值「bad」不合法。", bad_kind)
            bad_scope, err = save_mod.execute({"content": "x", "scope": "outerspace"})
            self.assertEqual("memory_save 的 scope 只能是 global、workspace、conversation；当前值「outerspace」不合法。", bad_scope)
            self.assertEqual(0, len([c for c in calls if c[0] == "store"]))
            out, err = save_mod.execute({"content": " 偏好 ", "kind": "偏好", "scope": "全局"})
            self.assertFalse(err)
            self.assertEqual("ok-store", out)
            self.assertEqual("preference", calls[-1][1]["kind"])
            self.assertEqual("global", calls[-1][1]["scope"])

            missing_id, err = review_mod.execute({"action": "approve"})
            self.assertTrue(err)
            self.assertEqual("memory_review(action=approve) 需要提供有效的编号 id（正整数）。", missing_id)
            missing_delete, err = review_mod.execute({"action": "delete", "id": "abc"})
            self.assertTrue(err)
            self.assertIn("有效的编号 id", missing_delete)
            out, err = review_mod.execute({"action": "pending", "limit": 3})
            self.assertFalse(err)
            self.assertEqual("ok-pending", out)
            out, err = review_mod.execute({"action": "reject", "id": "7"})
            self.assertFalse(err)
            self.assertEqual(7, calls[-1][1]["record_id"])
        finally:
            search_core.memory_tool, save_core.memory_tool, review_core.memory_tool = originals

        original_schema = schema_core.memory_schema_report
        try:
            schema_core.memory_schema_report = lambda: ("schema-ok", False)
            self.assertEqual(("schema-ok", False), schema_mod.execute({}))
        finally:
            schema_core.memory_schema_report = original_schema
        self.assertEqual(("参数必须是 JSON 对象。", True), search_mod.execute([]))

    def test_预置包元信息审批与状态变更(self):
        expected = {
            "memory_search": ("检索记忆", True, False, "never", 120),
            "memory_save": ("保存记忆", False, True, {"mode": "action", "param": "scope", "values": ["global"]}, 90),
            "memory_review": ("整理记忆", False, True, {"mode": "action", "param": "action", "values": ["delete", "approve"]}, 90),
            "memory_schema": ("查看记忆库表结构", True, False, "never", 300),
        }
        for name, (title, read_only, state_change, approval, timeout) in expected.items():
            with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as f:
                manifest = json.load(f)
            self.assertEqual(title, manifest["title"])
            self.assertEqual("记忆与任务", manifest["group"])
            self.assertEqual("python3", manifest["runtime"])
            self.assertEqual("main.py", manifest["entry"])
            self.assertEqual("text", manifest["output"])
            self.assertEqual(read_only, manifest["readOnly"])
            self.assertEqual(state_change, manifest["stateChange"])
            self.assertEqual(approval, manifest["approval"])
            self.assertEqual(timeout, manifest["timeoutSec"])
            self.assertEqual("unprivileged", manifest["runAs"])
            self.assertEqual(1, manifest["schema"])


FAKE_PG_CTL = r'''#!/usr/bin/env python3
import json, os, sys, time
args = sys.argv[1:]
action = "status" if "status" in args else ("stop" if "stop" in args else ("start" if "start" in args else "other"))
keys = ["PGDATA", "SOCKET_DIR", "PGPORT", "DB_USER", "DATABASE", "PGOPTIONS", "LD_PRELOAD",
        "WMB_WORKSPACE_ID", "WMB_TASK_ID", "WMB_PGDATA"]
record = {"bin": "pg_ctl", "action": action, "args": args,
          "env": {k: os.environ.get(k) for k in keys}}
with open(os.environ["FAKE_PG_LOG"], "a", encoding="utf-8") as f:
    f.write(json.dumps(record, ensure_ascii=False) + "\n")
if action == "status":
    sys.exit(int(os.environ.get("FAKE_STATUS_EXIT", "1")))
if action == "start":
    if os.environ.get("FAKE_START_SLEEP"):
        time.sleep(float(os.environ["FAKE_START_SLEEP"]))
    if os.environ.get("FAKE_START_STDERR"):
        sys.stderr.write(os.environ["FAKE_START_STDERR"])
    sys.exit(int(os.environ.get("FAKE_START_EXIT", "0")))
if action == "stop":
    sys.exit(int(os.environ.get("FAKE_STOP_EXIT", "0")))
sys.exit(0)
'''

FAKE_PSQL = r'''#!/usr/bin/env python3
import json, os, sys, time
data = sys.stdin.read()
args = sys.argv[1:]
keys = ["PGDATA", "SOCKET_DIR", "PGPORT", "DB_USER", "DATABASE", "PGOPTIONS", "LD_PRELOAD",
        "WMB_WORKSPACE_ID", "WMB_TASK_ID", "WMB_PGDATA"]
record = {"bin": "psql", "args": args, "stdin": data,
          "env": {k: os.environ.get(k) for k in keys}}
with open(os.environ["FAKE_PG_LOG"], "a", encoding="utf-8") as f:
    f.write(json.dumps(record, ensure_ascii=False) + "\n")
if os.environ.get("FAKE_PSQL_SLEEP"):
    time.sleep(float(os.environ["FAKE_PSQL_SLEEP"]))
out_file = os.environ.get("FAKE_PSQL_OUT_FILE")
if out_file and os.path.isfile(out_file):
    with open(out_file, "r", encoding="utf-8") as f:
        sys.stdout.write(f.read())
elif os.environ.get("FAKE_PSQL_OUT"):
    sys.stdout.write(os.environ["FAKE_PSQL_OUT"])
if os.environ.get("FAKE_PSQL_ERR"):
    sys.stderr.write(os.environ["FAKE_PSQL_ERR"])
sys.exit(int(os.environ.get("FAKE_PSQL_EXIT", "0")))
'''


class PostgresChainTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-memory-test.")
        self.log = os.path.join(self.tmp, "calls.jsonl")
        self.pg_ctl = os.path.join(self.tmp, "pg_ctl")
        self.psql = os.path.join(self.tmp, "psql")
        self.out_file = os.path.join(self.tmp, "psql.out")
        for path, content in ((self.pg_ctl, FAKE_PG_CTL), (self.psql, FAKE_PSQL)):
            with open(path, "w", encoding="utf-8") as f:
                f.write(content)
            os.chmod(path, 0o755)
        self.shm = os.path.join(self.tmp, "libwizard_shm.so")
        self.config = core.PgConfig(
            pgdata=os.path.join(self.tmp, "pgdata"),
            socket_dir=self.tmp,
            pgport="55432",
            db_user="tester",
            database="memdb",
            pg_ctl=self.pg_ctl,
            psql=self.psql,
            pg_log=os.path.join(self.tmp, "postgres.log"),
            shm_lib=self.shm,
        )
        self.base_env = {
            "FAKE_PG_LOG": self.log,
            "FAKE_PSQL_OUT_FILE": self.out_file,
            "FAKE_STATUS_EXIT": "1",
            "FAKE_START_EXIT": "0",
            "FAKE_PSQL_EXIT": "0",
        }

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def records(self):
        if not os.path.isfile(self.log):
            return []
        with open(self.log, encoding="utf-8") as f:
            return [json.loads(line) for line in f if line.strip()]

    def write_out(self, text):
        with open(self.out_file, "w", encoding="utf-8") as f:
            f.write(text)

    def test_启库执行停库链路与psql参数环境stdin(self):
        self.write_out("row1\nrow2\n")
        with env_override(self.base_env):
            code, output = core.run_query("SELECT 'x' AS v;", True, 5000, self.config)
        self.assertEqual((0, "row1\nrow2\n"), (code, output))
        records = self.records()
        self.assertEqual(["status", "start", "psql", "stop"], [r["action"] if r["bin"] == "pg_ctl" else "psql" for r in records])
        pg_start = records[1]
        self.assertEqual(["-D", self.config.pgdata, "-l", self.config.pg_log, "-w", "start"], pg_start["args"])
        psql = records[2]
        self.assertEqual(["-h", self.tmp, "-p", "55432", "-U", "tester", "-d", "memdb",
                          "-v", "ON_ERROR_STOP=1", "-qAt", "-F", "\t", "-f", "-"], psql["args"])
        self.assertEqual("SELECT 'x' AS v;", psql["stdin"])
        self.assertEqual(self.config.pgdata, psql["env"]["PGDATA"])
        self.assertEqual(self.tmp, psql["env"]["SOCKET_DIR"])
        self.assertEqual("55432", psql["env"]["PGPORT"])
        self.assertEqual("tester", psql["env"]["DB_USER"])
        self.assertEqual("memdb", psql["env"]["DATABASE"])
        self.assertEqual("-c hnsw.ef_search=80", psql["env"]["PGOPTIONS"])
        self.assertEqual(["-D", self.config.pgdata, "-m", "fast", "-w", "stop"], records[3]["args"])
        self.assertEqual("55432", records[1]["env"]["PGPORT"])

    def test_运行中的库先停再启并允许状态成功(self):
        self.write_out("ok\n")
        with env_override(dict(self.base_env, FAKE_STATUS_EXIT="0")):
            code, output = core.run_query("SELECT 1;", True, 5000, self.config)
        self.assertEqual(0, code)
        self.assertEqual(["status", "stop", "start", "psql", "stop"],
                         [r["action"] if r["bin"] == "pg_ctl" else "psql" for r in self.records()])

    def test_psql失败与超时仍会finally停库(self):
        self.write_out("")
        with env_override(dict(self.base_env, FAKE_PSQL_EXIT="3", FAKE_PSQL_ERR="connection refused\n")):
            code, output = core.run_query("SELECT 1;", True, 5000, self.config)
        self.assertEqual(3, code)
        self.assertIn("connection refused", output)
        self.assertEqual(["status", "start", "psql", "stop"],
                         [r["action"] if r["bin"] == "pg_ctl" else "psql" for r in self.records()])
        os.remove(self.log)
        with env_override(dict(self.base_env, FAKE_PSQL_EXIT="3", FAKE_PSQL_ERR="connection refused\n")):
            self.assertEqual(3, core.execute_sql("SELECT 1;", config=self.config)[0])

        # 超时：消耗少量时间后返回 124，并在 finally 中停库
        os.remove(self.log)
        started = time.monotonic()
        with env_override(dict(self.base_env, FAKE_PSQL_SLEEP="3")):
            code, output = core.run_query("SELECT pg_sleep(3);", True, 700, self.config)
        self.assertLess(time.monotonic() - started, 2.0)
        self.assertEqual(124, code)
        self.assertIn("超时", output)
        self.assertEqual(["status", "start", "psql", "stop"],
                         [r["action"] if r["bin"] == "pg_ctl" else "psql" for r in self.records()])

    def test_启库失败不运行psql且不触发清理(self):
        with env_override(dict(self.base_env, FAKE_START_EXIT="1", FAKE_START_STDERR="start failed\n")):
            code, output = core.run_query("SELECT 1;", True, 5000, self.config)
        self.assertEqual(1, code)
        self.assertEqual("start failed\n", output)
        self.assertEqual(["status", "start"],
                         [r["action"] if r["bin"] == "pg_ctl" else "psql" for r in self.records()])
        os.remove(self.log)
        with env_override(dict(self.base_env, FAKE_START_EXIT="1", FAKE_START_STDERR="start failed\n")):
            out, err = core.memory_tool(
                "status", exec_sql=lambda sql, timeout: core.execute_sql(sql, timeout, config=self.config),
                config=self.config,
            )
        self.assertTrue(err)
        self.assertTrue(out.startswith("读取记忆状态失败："), out)

    def test_子进程环境注入PG变量与共享内存预加载(self):
        # 真实容器里 libwizard_shm.so 存在时，LD_PRELOAD 以它开头并保留原有值
        real_shm = os.path.join(self.tmp, "real_shm.so")
        with open(real_shm, "wb") as f:
            f.write(b"fake")
        cfg = core.PgConfig(**{**self.config.__dict__, "shm_lib": real_shm})
        with env_override({"LD_PRELOAD": "/existing/lib.so"}):
            env = core._child_env(cfg, with_shm=True, with_pgoptions=True)
        self.assertEqual(real_shm + ":/existing/lib.so", env["LD_PRELOAD"])
        self.assertEqual(cfg.pgdata, env["PGDATA"])
        self.assertEqual(cfg.socket_dir, env["SOCKET_DIR"])
        self.assertEqual(cfg.pgport, env["PGPORT"])
        self.assertEqual(cfg.db_user, env["DB_USER"])
        self.assertEqual(cfg.database, env["DATABASE"])
        self.assertEqual("-c hnsw.ef_search=80", env["PGOPTIONS"])
        with env_override({}, remove=("LD_PRELOAD",)):
            no_pg = core._child_env(cfg, with_shm=True, with_pgoptions=False)
        self.assertEqual(real_shm, no_pg["LD_PRELOAD"])
        self.assertNotIn("PGOPTIONS", no_pg)

    def test_execute_sql分行去空白与tupleOnly非模式(self):
        self.write_out(" a\t1 \r\n\n  b\t2\n")
        with env_override(self.base_env):
            code, rows = core.execute_sql("SELECT 1;", config=self.config)
        self.assertEqual(0, code)
        self.assertEqual(["a\t1", "b\t2"], rows)
        # tupleOnly=False 时使用 -q -P pager=off
        os.remove(self.log)
        with env_override(self.base_env):
            core.run_query("SELECT 1;", False, 5000, self.config)
        psql = [r for r in self.records() if r["bin"] == "psql"][0]
        self.assertIn("-q", psql["args"])
        self.assertIn("-P", psql["args"])
        self.assertIn("pager=off", psql["args"])
        self.assertNotIn("-qAt", psql["args"])
        self.assertEqual(["-q", "-P", "pager=off", "-f", "-"], psql["args"][-5:])

    def test_wmb_tool启动的工具进程继承上下文与环境变量(self):
        self.write_out("9\tinserted\n")
        wmb_env = dict(os.environ)
        wmb_env.update({
            "WIZARD_GLOBAL_TOOLS": PRELOAD,
            "WIZARD_WORKSPACE_TOOLS": os.path.join(self.tmp, "workspace-tools"),
            "WIZARD_TOOL_CWD": os.path.join(self.tmp, "cwd"),
            "WMB_WORKSPACE_ID": "ws-int",
            "WMB_TASK_ID": "task-int",
            "WMB_PGDATA": self.config.pgdata,
            "WMB_SOCKET_DIR": self.tmp,
            "WMB_PGPORT": "55432",
            "WMB_DB_USER": "tester",
            "WMB_DATABASE": "memdb",
            "WMB_PG_CTL": self.pg_ctl,
            "WMB_PSQL": self.psql,
            "WMB_PG_LOG": self.config.pg_log,
            "WMB_SHM_LIB": self.shm,
            "FAKE_PG_LOG": self.log,
            "FAKE_PSQL_OUT_FILE": self.out_file,
            "FAKE_STATUS_EXIT": "1",
        })
        os.makedirs(wmb_env["WIZARD_TOOL_CWD"], exist_ok=True)
        proc = subprocess.run(
            [PY, WMB_TOOL, "run", "memory_save"],
            input=json.dumps({"content": "环境变量 记忆 测试"}),
            capture_output=True, text=True, env=wmb_env, cwd=wmb_env["WIZARD_TOOL_CWD"],
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertIn("已存入工作区记忆 #9（类型 fact", proc.stdout)
        records = self.records()
        psql = [r for r in records if r["bin"] == "psql"][0]
        self.assertIn("scope_key = 'ws-int'", psql["stdin"])
        self.assertEqual("ws-int", psql["env"]["WMB_WORKSPACE_ID"])
        self.assertEqual("task-int", psql["env"]["WMB_TASK_ID"])
        self.assertEqual(self.config.pgdata, psql["env"]["PGDATA"])
        self.assertEqual("-c hnsw.ef_search=80", psql["env"]["PGOPTIONS"])

        # 对话级记忆通过 WMB_TASK_ID 获得 conversationId 上下文
        os.remove(self.log)
        proc = subprocess.run(
            [PY, WMB_TOOL, "run", "memory_save"],
            input=json.dumps({"content": "对话级 记忆", "scope": "conversation"}),
            capture_output=True, text=True, env=wmb_env, cwd=wmb_env["WIZARD_TOOL_CWD"],
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        psql = [r for r in self.records() if r["bin"] == "psql"][0]
        self.assertIn("'conversation', 'task-int', NULLIF('ws-int', ''), ''", psql["stdin"])

        # 缺失 WMB_TASK_ID 回退 default，对话级 scope 按原规则拒绝且不触碰数据库
        no_task_env = dict(wmb_env)
        no_task_env.pop("WMB_TASK_ID", None)
        os.remove(self.log)
        proc = subprocess.run(
            [PY, WMB_TOOL, "run", "memory_save"],
            input=json.dumps({"content": "无上下文 对话", "scope": "conversation"}),
            capture_output=True, text=True, env=no_task_env, cwd=wmb_env["WIZARD_TOOL_CWD"],
        )
        self.assertNotEqual(0, proc.returncode)
        self.assertIn("当前没有对话上下文，不能写入对话级记忆", proc.stderr)
        self.assertEqual([], self.records())

        # 另一个预置工具 review 的 pending 通过 wmb-tool 正常返回
        if os.path.exists(self.log):
            os.remove(self.log)
        self.write_out("3\tpreference\t0.80\t0\t全局偏好\n")
        proc = subprocess.run(
            [PY, WMB_TOOL, "run", "memory_review"],
            input=json.dumps({"action": "pending"}),
            capture_output=True, text=True, env=wmb_env, cwd=wmb_env["WIZARD_TOOL_CWD"],
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertIn("待审批的全局记忆提升", proc.stdout)
        self.assertIn("全局偏好", proc.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)