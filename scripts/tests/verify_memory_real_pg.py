#!/usr/bin/env python3
"""真实 PostgreSQL + pgvector 验证第七阶段记忆工具（不使用 fake pg_ctl/psql）。

用法：
    python3 -B scripts/tests/verify_memory_real_pg.py [--base /tmp/wmb-real-pg-verify]

会新建临时 PostgreSQL 实例（initdb -> 应用 ContainerProvision.kt 中真实 DDL -> wmb-tool run），
逐项调用真实 preload/memory_search|memory_save|memory_review|memory_schema 并断言结果，
同时校验每次调用后 PostgreSQL 已停库、无残留 postgres 进程。
默认要求 /usr/bin/pg_ctl、/usr/bin/psql（可用环境变量 REAL_PG_CTL/REAL_PG_PSQL/REAL_PG_INITDB 覆盖）。
"""
import argparse
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WMB_TOOL = ROOT / "app/src/main/assets/tools/wmb-tool"
PRELOAD = ROOT / "app/src/main/assets/tools/preload"
PROVISION = ROOT / "app/src/main/java/com/wizard/wmb/linux/ContainerProvision.kt"
PG_CTL = os.environ.get("REAL_PG_CTL", "/usr/bin/pg_ctl")
PSQL = os.environ.get("REAL_PG_PSQL", "/usr/bin/psql")
INITDB = os.environ.get("REAL_PG_INITDB", "/usr/bin/initdb")
PORT = os.environ.get("REAL_PG_PORT", "54329")
BASE = None
DATA = SOCKET = LOG = None
CHECKS = 0
PG_STARTS = 0
PG_STOPS = 0


def check(cond, message):
    global CHECKS
    if not cond:
        raise AssertionError(message)
    CHECKS += 1
    print("  ✓ " + message)


def run_cmd(args, *, env=None, input_text=None, timeout=120, stdout=subprocess.PIPE, stderr=subprocess.PIPE):
    return subprocess.run(
        args, env=env, input=input_text, stdout=stdout, stderr=stderr,
        text=True, timeout=timeout, check=False,
    )


def pg_running():
    return run_cmd([PG_CTL, "-D", str(DATA), "status"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0


def start_pg():
    global PG_STARTS
    if pg_running():
        return
    proc = run_cmd([PG_CTL, "-D", str(DATA), "-l", str(LOG), "-w", "start"])
    if proc.returncode != 0:
        raise RuntimeError("pg_ctl start failed: " + proc.stderr + Path(LOG).read_text(errors="ignore"))
    PG_STARTS += 1


def stop_pg():
    global PG_STOPS
    if not pg_running():
        return
    proc = run_cmd([PG_CTL, "-D", str(DATA), "-m", "fast", "-w", "stop"])
    if proc.returncode != 0:
        raise RuntimeError("pg_ctl stop failed: " + proc.stderr)
    PG_STOPS += 1


def postgres_pids():
    found = []
    target = str(DATA)
    for entry in os.listdir("/proc"):
        if not entry.isdigit():
            continue
        try:
            comm = Path("/proc", entry, "comm").read_text(encoding="utf-8", errors="ignore").strip()
            if not comm.startswith("postgres"):
                continue
            raw = Path("/proc", entry, "cmdline").read_bytes().replace(b"\x00", b" ").decode("utf-8", "ignore")
        except OSError:
            continue
        if target in raw or str(BASE) in raw:
            found.append((entry, raw.strip()))
    return found


def assert_clean_pg(label):
    check(not pg_running(), label + "：pg_ctl status 无运行实例")
    check(not Path(DATA, "postmaster.pid").exists(), label + "：无 postmaster.pid 残留")
    pids = postgres_pids()
    check(not pids, label + "：无残留 postgres 进程 " + repr(pids))


def direct_sql(sql, database="wizard_memory"):
    start_pg()
    try:
        proc = run_cmd(
            [PSQL, "-h", str(SOCKET), "-p", PORT, "-U", "postgres", "-d", database,
             "-v", "ON_ERROR_STOP=1", "-qAt", "-F", "\t", "-f", "-"],
            input_text=sql, timeout=30,
        )
        if proc.returncode != 0:
            raise RuntimeError("direct_sql failed: " + proc.stderr + proc.stdout)
        return proc.stdout
    finally:
        stop_pg()


def tool_env(extra=None):
    env = dict(os.environ)
    env.update({
        "WIZARD_GLOBAL_TOOLS": str(PRELOAD),
        "WIZARD_WORKSPACE_TOOLS": str(BASE / "workspace-tools"),
        "WIZARD_TOOL_CWD": str(BASE / "cwd"),
        "WMB_WORKSPACE_ID": "ws-real",
        "WMB_TASK_ID": "task-real",
        "WMB_PGDATA": str(DATA),
        "WMB_SOCKET_DIR": str(SOCKET),
        "WMB_PGPORT": PORT,
        "WMB_DB_USER": "postgres",
        "WMB_DATABASE": "wizard_memory",
        "WMB_PG_LOG": str(LOG),
        "WMB_SHM_LIB": str(BASE / "no-libwizard-shm.so"),
    })
    if extra:
        env.update(extra)
    return env


def wmb_tool(name, args, *, extra_env=None, timeout=120):
    proc = run_cmd(
        [sys.executable, "-B", str(WMB_TOOL), "run", name],
        env=tool_env(extra_env), input_text=json.dumps(args, ensure_ascii=False), timeout=timeout,
    )
    assert_clean_pg("memory_" + name.split("_")[-1])
    return proc.returncode, proc.stdout, proc.stderr


def tool_ok(name, args, *, extra_env=None):
    code, out, err = wmb_tool(name, args, extra_env=extra_env)
    combined = out + ("\n" + err if err else "")
    if code != 0:
        raise AssertionError("%s 失败 rc=%s args=%r out=%r err=%r" % (name, code, args, out, err))
    return combined


def tool_fail(name, args, *, extra_env=None):
    code, out, err = wmb_tool(name, args, extra_env=extra_env)
    if code == 0:
        raise AssertionError("%s 预期失败但成功 args=%r out=%r" % (name, args, out))
    return out + ("\n" + err if err else "")


def extract_ddl():
    src = PROVISION.read_text(encoding="utf-8")
    m = re.search(r"<<'SQL'\n(.*?)\nSQL\n", src, re.S)
    if not m:
        raise RuntimeError("ContainerProvision.kt 中未找到 SQL DDL")
    return m.group(1) + "\n"


def init_instance():
    global BASE, DATA, SOCKET, LOG
    LOG = BASE / "postgres.log"
    if (DATA / "postmaster.pid").exists() and pg_running():
        stop_pg()
    if BASE.exists():
        shutil.rmtree(BASE)
    (BASE / "cwd").mkdir(parents=True)
    (BASE / "workspace-tools").mkdir()
    SOCKET.mkdir(parents=True)
    print("[1] initdb 临时真实 PostgreSQL 实例 ...")
    proc = run_cmd([INITDB, "-D", str(DATA), "-U", "postgres", "--auth=trust", "--encoding=UTF8", "--locale=C"])
    check(proc.returncode == 0, "initdb 成功（PostgreSQL 真实实例，非 fake）")
    conf = DATA / "postgresql.conf"
    conf.write_text(
        conf.read_text(encoding="utf-8") + (
            "\n# wizard-memory local verification\nlisten_addresses = ''\nport = %s\n"
            "unix_socket_directories = '%s'\nshared_buffers = 16MB\nmax_connections = 20\n"
        ) % (PORT, SOCKET),
        encoding="utf-8",
    )
    start_pg()
    proc = run_cmd([PSQL, "-h", str(SOCKET), "-p", PORT, "-U", "postgres", "-d", "postgres",
                    "-v", "ON_ERROR_STOP=1", "-c", "CREATE DATABASE wizard_memory;"])
    check(proc.returncode == 0, "真实创建数据库 wizard_memory")
    ddl = BASE / "ddl.sql"
    ddl.write_text(extract_ddl(), encoding="utf-8")
    try:
        proc = run_cmd([PSQL, "-h", str(SOCKET), "-p", PORT, "-U", "postgres", "-d", "wizard_memory",
                        "-v", "ON_ERROR_STOP=1", "-f", str(ddl)], timeout=60)
        check(proc.returncode == 0, "应用 ContainerProvision.kt 真实 DDL（建表/索引/扩展）")
    finally:
        stop_pg()
    assert_clean_pg("初始化 DDL 后")
    ver = direct_sql("SELECT extversion FROM pg_extension WHERE extname='vector';").strip()
    check(ver == "0.8.7", "pgvector 扩展版本真实为 0.8.7")
    idx = direct_sql("SELECT indexdef FROM pg_indexes WHERE indexname='wizard_memories_embedding_idx';").strip()
    check("USING hnsw" in idx and "vector_cosine_ops" in idx, "HNSW 向量索引真实存在：" + idx[:80] + "...")
    typ = direct_sql("SELECT format_type(a.atttypid,a.atttypmod) FROM pg_attribute a JOIN pg_class t ON t.oid=a.attrelid "
                     "WHERE t.relname='wizard_memories' AND a.attname='embedding';").strip()
    check(typ == "vector(256)", "embedding 列真实类型为 vector(256)")


def section_schema():
    print("[2] memory_schema 真实系统目录报告 ...")
    out = tool_ok("memory_schema", {})
    check("【表 wizard_memories】" in out and "【表 wizard_memory_promotions】" in out, "schema 报告识别两张真实记忆表")
    check("- embedding：vector，非空" in out, "schema 报告识别 vector 列类型")
    check("向量列 embedding：维度 256" in out, "schema 报告解析 vector(256) 真实维度 256")
    check("wizard_memories_embedding_idx" in out and "USING hnsw" in out, "schema 报告识别 HNSW 索引")
    check("wizard_memony" not in out and "wizard_memory_promotions_status_idx" in out, "schema 报告识别提升表索引")
    check("vector 版本 0.8.7" in out and "plpgsql 版本 1.0" in out, "schema 报告识别已安装扩展版本")
    check("- scope：text，非空，默认 'workspace'::text" in out, "schema 报告识别列默认值")
    check("- content：text，非空" in out, "schema 报告识别列可空性")
    print("  [结论] memory_schema 真实目录解析全部通过")


def section_store_recent_status_delete():
    print("[3] memory_save / recent / status / delete 真实写读删 ...")
    out = tool_ok("memory_save", {"content": "用户喜欢喝美式咖啡，不加糖", "kind": "preference", "scope": "workspace"})
    check("已存入工作区记忆 #1" in out and "类型 preference" in out and "PostgreSQL 向量库已保存" in out,
          "store workspace 写入成功并输出原格式")

    out = tool_ok("memory_save", {"content": "用户喜欢喝美式咖啡，不加糖", "kind": "preference", "scope": "workspace"})
    check("已与已有工作区记忆 #1 合并强化" in out, "重复内容合并到同一工作区记忆 #1")
    row = direct_sql("SELECT count(*), max(access_count), max(round(importance::numeric,2)) FROM wizard_memories WHERE scope='workspace' AND scope_key='ws-real';").strip()
    check(row.startswith("1\t1\t0.83"), "合并后真实 DB 仅 1 条、access_count=1、importance 提升到 0.83: " + row)

    out = tool_ok("memory_save", {"content": "回答风格：简洁直接，先给结论", "kind": "preference", "scope": "global"})
    check("已存入全局（背景约束）记忆 #2" in out and "已经用户批准" in out, "store global 直接写入并带已批准提示")
    row = direct_sql("SELECT count(*) FROM wizard_memories WHERE scope='global' AND scope_key='global' AND content='回答风格：简洁直接，先给结论';").strip()
    check(row == "1", "真实 DB 全局作用域写入 1 条")

    out = tool_ok("memory_save", {"content": "本次对话验证真实 PostgreSQL 记忆检索", "kind": "fact", "scope": "conversation"})
    check("已存入对话记忆 #3" in out, "store conversation 在当前 WMB_TASK_ID 下写入成功")
    row = direct_sql("SELECT scope, scope_key, coalesce(parent_workspace_id,'') FROM wizard_memories WHERE id=3;").strip()
    check(row == "conversation\ttask-real\tws-real", "对话记忆真实归属 task-real/ws-real: " + row)

    out = tool_ok("memory_save", {"content": "工作区B的咖啡偏好：喜欢喝美式咖啡", "kind": "preference"},
                  extra_env={"WMB_WORKSPACE_ID": "ws-other", "WMB_TASK_ID": "task-other"})
    check("已存入工作区记忆 #4" in out, "另一工作区写入记忆 #4")
    out = tool_ok("memory_save", {"content": "其他对话的咖啡记录", "kind": "fact", "scope": "conversation"},
                  extra_env={"WMB_WORKSPACE_ID": "ws-real", "WMB_TASK_ID": "task-other"})
    check("已存入对话记忆 #5" in out, "同工作区另一任务写入对话记忆 #5")
    out = tool_ok("memory_save", {"content": "Wizard 项目记忆库使用 PostgreSQL 与 pgvector 存储向量", "kind": "conclusion"})
    check("已存入工作区记忆 #6" in out, "写入 pgvector 结论记忆 #6")
    out = tool_ok("memory_save", {"content": "下一步要完成 checkpoint 工作区迁移", "kind": "task"})
    check("已存入工作区记忆 #7" in out, "写入任务记忆 #7")
    out = tool_ok("memory_save", {"content": "用户偏好深色主题界面", "kind": "preference"})
    check("已存入工作区记忆 #8" in out, "写入待删除记忆 #8")

    out = tool_ok("memory_search", {"action": "recent", "limit": 10})
    check("最近" in out and "条记忆" in out, "recent 返回最近记忆列表")
    for needle in ("#1", "#2", "#3", "#6", "#7", "#8", "用户喜欢喝美式咖啡"):
        check(needle in out, "recent 当前上下文包含 " + needle)
    check("#4" not in out and "工作区B" not in out, "recent 隔离其他工作区记忆 #4")
    check("#5" not in out and "其他对话" not in out, "recent 隔离同工作区其他任务对话 #5")

    out = tool_ok("memory_search", {"action": "status"})
    check("对话级 1 条，工作区级 4 条，全局级 1 条；当前上下文可用 6 条，待审批全局提升 0 条。" in out,
          "status 真实统计 1/4/1、可用 6、待审批 0")
    check("容器记忆库已连接：PostgreSQL + pgvector。" in out, "status 输出容器记忆库连接文案")
    check("psql -h %s -p %s -U postgres -d wizard_memory" % (SOCKET, PORT) in out, "status 输出真实连接串")

    out = tool_fail("memory_review", {"action": "delete", "id": 4})
    check("没有找到编号为 4 的记忆，或它不属于当前工作区。" in out, "删除其他工作区记忆 #4 被拒绝并返回原文案")
    out = tool_fail("memory_review", {"action": "delete", "id": 5})
    check("没有找到编号为 5 的记忆，或它不属于当前工作区。" in out, "删除其他任务对话记忆 #5 被拒绝")
    out = tool_ok("memory_review", {"action": "delete", "id": 8})
    check("已删除记忆 #8" in out, "delete 当前工作区记忆 #8 成功")
    row = direct_sql("SELECT count(*) FROM wizard_memories WHERE id=8;").strip()
    check(row == "0", "真实 DB 中 #8 已删除")
    out = tool_fail("memory_review", {"action": "delete", "id": 8})
    check("没有找到编号为 8 的记忆" in out, "重复删除 #8 返回未找到")
    out = tool_ok("memory_search", {"action": "status"})
    check("对话级 1 条，工作区级 3 条，全局级 1 条；当前上下文可用 5 条，待审批全局提升 0 条。" in out,
          "删除后 status 真实统计 1/3/1、可用 5")
    print("  [结论] store/recent/status/delete 真实读写与作用域隔离全部通过")


def bullet_lines(out):
    return [line for line in out.splitlines() if line.startswith("• ")]


def section_search():
    print("[4] memory_search 真实向量+关键词排序与过滤 ...")
    out = tool_ok("memory_search", {"action": "search", "query": "美式咖啡", "limit": 10})
    bullets = bullet_lines(out)
    check(len(bullets) >= 1 and "用户喜欢喝美式咖啡，不加糖" in bullets[0], "中文查询『美式咖啡』首选工作区咖啡偏好记忆")
    check("#1" in bullets[0] and "[工作区" in bullets[0] and "preference]" in bullets[0], "搜索输出原格式含作用域/编号/kind")
    check("工作区B" not in out and "#4" not in out, "search 隔离其他工作区记忆 #4")
    check("其他对话" not in out and "#5" not in out, "search 隔离同工作区其他任务记忆 #5")
    check("检索留痕：" in out and "配额 对话" in out, "搜索输出包含三级配额 trace")

    out = tool_ok("memory_search", {"action": "search", "query": "Wizard PostgreSQL pgvector 向量存储", "limit": 10})
    bullets = bullet_lines(out)
    check(any("[工作区" in b and "#6" in b and "conclusion" in b and "Wizard 项目记忆库" in b for b in bullets),
          "中文+英文查询命中 pgvector 结论记忆 #6（综合分与关键词强匹配）")
    check("工作区#6=" in out and "pgvector" in out, "检索留痕显示 #6 向量+关键词命中")

    out = tool_ok("memory_search", {"action": "search", "query": "回答风格简洁直接", "limit": 10})
    check(any("[全局（背景约束）" in b and "#2" in b and "回答风格：简洁直接，先给结论" in b for b in bullet_lines(out)),
          "全局记忆强匹配命中 #2 并标记全局作用域")

    out = tool_ok("memory_search", {"action": "search", "query": "记忆 下一步 checkpoint", "kind": "task", "limit": 10})
    bullets = bullet_lines(out)
    check(len(bullets) >= 1 and "#7" in bullets[0] and "task]" in bullets[0], "kind=task 过滤命中 #7")
    check(all("· task]" in b for b in bullets), "kind=task 过滤结果全部为 task 类型")

    out = tool_ok("memory_search", {"action": "search", "query": "咖啡", "kind": "preference", "limit": 10})
    bullets = bullet_lines(out)
    check(len(bullets) >= 1 and any("#1" in b for b in bullets) and all("· preference]" in b for b in bullets),
          "kind=preference 过滤命中 #1 且全部为 preference")

    out = tool_ok("memory_search", {"action": "search", "query": "本次对话验证真实 PostgreSQL", "limit": 10})
    check(any("[对话" in b and "#3" in b for b in bullet_lines(out)), "当前任务上下文可检索对话级记忆 #3")
    out = tool_ok("memory_search", {"action": "search", "query": "本次对话验证真实 PostgreSQL", "limit": 10},
                  extra_env={"WMB_TASK_ID": "default"})
    check("#3" not in out, "WMB_TASK_ID=default 时不命中 task-real 的对话级记忆 #3")
    out = tool_ok("memory_search", {"action": "search", "query": "工作区B的咖啡偏好", "limit": 10},
                  extra_env={"WMB_WORKSPACE_ID": "ws-other", "WMB_TASK_ID": "task-other"})
    check(any("#4" in b and "工作区B" in b for b in bullet_lines(out)), "切换工作区 ws-other 后可检索 #4")

    out = tool_ok("memory_search", {"action": "search", "query": "记忆", "limit": 1})
    check("找到 1 条相关记忆" in out and len(bullet_lines(out)) == 1, "limit=1 只返回 1 条结果")
    out = tool_ok("memory_search", {"action": "search", "query": "美式咖啡", "min_score": 0.99, "limit": 10})
    check("没有找到相关记忆；可以降低 min_score 或换个关键词。" in out, "min_score=0.99 过滤低分结果并返回无结果提示")
    out = tool_ok("memory_search", {"action": "search", "query": "zzzz_nonexistent_token_98765", "limit": 5})
    check("没有找到相关记忆；可以降低 min_score 或换个关键词。" in out, "无关查询返回无结果提示")
    check("检索留痕：命中 无" in out, "无结果时仍输出检索留痕")
    print("  [结论] 真实向量/关键词排序、scope 隔离、kind 过滤、min_score/limit、中文查询、无结果全部通过")


def section_review():
    print("[5] memory_review pending/approve/keep_local/reject/delete 真实审批流 ...")
    direct_sql(
        "TRUNCATE wizard_memory_promotions RESTART IDENTITY;"
        "INSERT INTO wizard_memory_promotions(content,kind,importance,target_scope,source_conversation_id,promoted_from,status) VALUES "
        "('全局偏好：所有回答使用中文','preference',0.72,'global','task-real','task-source','pending'),"
        "('全局事实：项目名称是 Wizard MagicBox','fact',0.65,'global','task-real','task-source-2','pending'),"
        "('待丢弃的提升：无关测试内容','general',0.5,'global','','','pending'),"
        "('待留在工作区的提升：真实 PG 验证','conclusion',0.7,'global','','','pending'),"
        "('已经处理过的提升：不应出现在列表','fact',0.5,'global','','','approved');"
    )
    out = tool_ok("memory_search", {"action": "status"})
    check("待审批全局提升 4 条" in out, "真实 promotions 表存在 4 条待审批提升")

    out = tool_ok("memory_review", {"action": "pending", "limit": 5})
    check("待审批的全局记忆提升" in out, "pending 返回待审批标题")
    for needle in ("#4", "#3", "#2", "#1", "全局偏好：所有回答使用中文", "全局事实：项目名称是 Wizard MagicBox", "0.72"):
        check(needle in out, "pending 列表包含 " + needle)
    check("#5" not in out and "已经处理过的提升" not in out, "pending 不包含非 pending 记录 #5")

    out = tool_ok("memory_review", {"action": "approve", "id": 1})
    m = re.search(r"已处理待审批提升 #1：已写入全局（背景约束）记忆 #(\d+)。", out)
    check(m is not None, "approve #1 成功输出写入全局记忆编号")
    approved_id = m.group(1) if m else "?"
    row = direct_sql("SELECT status, decided_at IS NOT NULL FROM wizard_memory_promotions WHERE id=1;").strip()
    check(row == "approved\tt", "真实 DB 提升 #1 状态 approved 且 decided_at 已写入: " + row)
    row = direct_sql("SELECT scope, scope_key, kind, promoted_from, content FROM wizard_memories WHERE id=%s;" % approved_id).strip()
    check(row.startswith("global\tglobal\tpreference\ttask-source\t全局偏好：所有回答使用中文"), "approve 真实写入全局记忆并保留 promoted_from: " + row)
    out = tool_ok("memory_search", {"action": "search", "query": "所有回答使用中文", "limit": 10})
    check(any("[全局（背景约束）" in b and "全局偏好：所有回答使用中文" in b for b in bullet_lines(out)), "approve 后 search 可检索到全局偏好")

    out = tool_ok("memory_review", {"action": "keep_local", "id": 2})
    m = re.search(r"已处理待审批提升 #2：已写入工作区记忆 #(\d+)。", out)
    check(m is not None, "keep_local #2 成功输出写入工作区记忆编号")
    local_id = m.group(1) if m else "?"
    row = direct_sql("SELECT status, decided_at IS NOT NULL FROM wizard_memory_promotions WHERE id=2;").strip()
    check(row == "local\tt", "真实 DB 提升 #2 状态 local 且 decided_at 已写入: " + row)
    row = direct_sql("SELECT scope, scope_key, kind, promoted_from, content FROM wizard_memories WHERE id=%s;" % local_id).strip()
    check(row.startswith("workspace\tws-real\tfact\ttask-source-2\t全局事实：项目名称是 Wizard MagicBox"),
          "keep_local 写入当前工作区并保留 promoted_from: " + row)
    out = tool_ok("memory_search", {"action": "search", "query": "Wizard MagicBox", "limit": 10})
    check(any("[工作区" in b and "Wizard MagicBox" in b for b in bullet_lines(out)), "keep_local 后 search 可检索到工作区记忆")

    out = tool_ok("memory_review", {"action": "reject", "id": 3})
    check("已丢弃待审批提升 #3。" in out, "reject #3 成功返回丢弃文案")
    row = direct_sql("SELECT status, decided_at IS NOT NULL FROM wizard_memory_promotions WHERE id=3;").strip()
    check(row == "rejected\tt", "真实 DB 提升 #3 状态 rejected 且 decided_at 已写入: " + row)
    row = direct_sql("SELECT count(*) FROM wizard_memories WHERE content='待丢弃的提升：无关测试内容';").strip()
    check(row == "0", "reject 不写入任何记忆行")

    out = tool_fail("memory_review", {"action": "approve", "id": 999})
    check("没有找到编号为 999 的待审批提升，可能已经处理。" in out, "approve 不存在提升返回原文案")
    out = tool_fail("memory_review", {"action": "keep_local", "id": 999})
    check("没有找到编号为 999 的待审批提升，可能已经处理。" in out, "keep_local 不存在提升返回原文案")
    out = tool_fail("memory_review", {"action": "reject", "id": 999})
    check("没有找到编号为 999 的待审批提升，可能已经处理。" in out, "reject 不存在提升返回原文案")

    out = tool_ok("memory_review", {"action": "delete", "id": 7})
    check("已删除记忆 #7" in out, "review delete 当前工作区记忆 #7 成功")
    row = direct_sql("SELECT count(*) FROM wizard_memories WHERE id=7;").strip()
    check(row == "0", "真实 DB 中删除 #7 生效")
    out = tool_fail("memory_review", {"action": "delete", "id": 7})
    check("没有找到编号为 7 的记忆，或它不属于当前工作区。" in out, "重复删除 #7 返回原文案")

    out = tool_ok("memory_search", {"action": "status"})
    check("待审批全局提升 1 条" in out, "处理后真实待审批仅剩 1 条")
    out = tool_ok("memory_review", {"action": "pending", "limit": 10})
    check("#4" in out and "#1" not in out and "#2" not in out and "#3" not in out,
          "pending 剩余仅 #4 一条")
    print("  [结论] memory_review 待审批、approve/keep_local/reject/delete 与真实 DB 状态全部通过")


def load_memory_core():
    spec = importlib.util.spec_from_file_location("memory_core_real", PRELOAD / "memory_search" / "memory_core.py")
    mod = importlib.util.module_from_spec(spec)
    sys.modules["memory_core_real"] = mod
    spec.loader.exec_module(mod)
    return mod


def section_failures():
    print("[6] 真实失败路径与停库/超时清理 ...")
    # 已在运行的真实实例：工具应先 stop 再 start，最后停库
    start_pg()
    check(pg_running(), "手动启动真实 PG 后 pg_ctl status 为 running")
    out = tool_ok("memory_search", {"action": "status"})
    check("容器记忆库已连接" in out, "PG 已运行时 memory_search 仍先停后启并成功查询")
    assert_clean_pg("已有实例场景结束后")

    # 工具级失败：数据库不存在，wmb-tool 返回错误且 finally 停库
    out = tool_fail("memory_save", {"content": "真实失败路径", "scope": "workspace"},
                    extra_env={"WMB_DATABASE": "missing_db_real"})
    check("记忆库操作失败：" in out, "真实不存在的数据库导致 memory_save 返回记忆库操作失败前缀")
    check('database "missing_db_real" does not exist' in out, "真实 psql 错误文案透传")
    assert_clean_pg("数据库不存在失败后")

    # 直接调用工具核心的真实 run_query：错误 SQL / 超时（不使用 fake）
    core = load_memory_core()
    old_env = dict(os.environ)
    os.environ.update({
        "WMB_PGDATA": str(DATA), "WMB_SOCKET_DIR": str(SOCKET), "WMB_PGPORT": PORT,
        "WMB_DB_USER": "postgres", "WMB_DATABASE": "wizard_memory", "WMB_PG_LOG": str(LOG),
        "WMB_SHM_LIB": str(BASE / "no-libwizard-shm.so"),
    })
    try:
        cfg = core.pg_config()
        code, rows = core.execute_sql("SELECT * FROM definitely_missing_table_real;", timeout_ms=30000, config=cfg)
        check(code != 0 and any('relation "definitely_missing_table_real" does not exist' in r for r in rows),
              "真实错误 SQL 返回非零退出码并透传 PostgreSQL 错误: %r" % (rows,))
        assert_clean_pg("错误 SQL 后")

        code, rows = core.execute_sql("SELECT 1;", timeout_ms=30000, config=cfg)
        check((code, rows) == (0, ["1"]), "错误 SQL 停库后可重新启库执行 SELECT 1 成功")

        started = time.monotonic()
        code, output = core.run_query("SELECT pg_sleep(5);", tuple_only=True, timeout_ms=300, config=cfg)
        elapsed = time.monotonic() - started
        check(code == 124 and "超时" in output, "真实 pg_sleep 超时返回 124/超时提示: code=%s output=%r" % (code, output))
        check(elapsed < 3.0, "真实超时在预算附近返回（实际 %.2fs）" % elapsed)
        assert_clean_pg("超时后")

        code, rows = core.execute_sql("SELECT 2;", timeout_ms=30000, config=cfg)
        check((code, rows) == (0, ["2"]), "超时停库后可重新启库执行 SELECT 2 成功")
        assert_clean_pg("超时恢复查询后")
    finally:
        os.environ.clear()
        os.environ.update(old_env)
    print("  [结论] 失败 SQL、超时、数据库不存在与已有实例路径均干净停库")


def main():
    global BASE, DATA, SOCKET, LOG
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="/tmp/wmb-real-pg-verify")
    args = parser.parse_args()
    BASE = Path(args.base)
    DATA = BASE / "data"
    SOCKET = BASE / "socket"
    LOG = BASE / "postgres.log"
    print("真实 PostgreSQL 验证目录：" + str(BASE))
    try:
        init_instance()
        section_schema()
        section_store_recent_status_delete()
        section_search()
        section_review()
        section_failures()
    finally:
        try:
            if DATA.exists():
                stop_pg()
        except Exception as exc:
            print("清理停库异常：" + repr(exc), file=sys.stderr)
    assert_clean_pg("测试结束")
    print("\nREAL_PG_VERIFY_OK checks=%d pg_starts=%d pg_stops=%d base=%s" % (CHECKS, PG_STARTS, PG_STOPS, BASE))


if __name__ == "__main__":
    main()
