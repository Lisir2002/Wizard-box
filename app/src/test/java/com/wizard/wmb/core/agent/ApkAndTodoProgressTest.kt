package com.wizard.wmb.core.agent

import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import com.wizard.wmb.core.model.AiToolSpec
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkAndTodoProgressTest {

    @Test
    fun apk进度条与ANSI噪声被清洗但ERROR行完整保留() {
        val raw = "\u001B[1A\u001B[K( 12/40) Downloading mariadb-10.11 [34%]\r( 25/40) Downloading php83 [99%]\r" +
            "\u001B[32mInstalling packages...\u001B[0m\n" +
            "ERROR: unable to select packages:\n" +
            "  php83-cli (no such package):\n" +
            "    required by: world[php83-cli]\n" +
            "2 errors\n"
        val clean = ApkOutputSupport.stripControlCodes(raw)
        assertFalse(clean.contains("\u001B"))
        assertFalse(clean.contains("34%"))
        assertTrue(clean.contains("ERROR: unable to select packages:"))
        assertTrue(clean.endsWith("2 errors"))

        assertEquals(listOf("php83-cli"), ApkOutputSupport.missingPackageNames(clean))
        assertEquals(setOf("php83-cli"), ApkOutputSupport.worldConstrainedPackages(clean))
        assertEquals(1, ApkOutputSupport.errorLines(clean).size)
    }

    @Test
    fun 失败输出保头尾截断不漏掉尾部ERROR行() {
        val body = "head-start\n" + "progress noise line\n".repeat(2_000) + "ERROR: unable to select packages\n2 errors"
        val clipped = ApkOutputSupport.clipHeadTail(body, 1_000, preferTail = true)
        assertTrue(clipped.startsWith("head-start"))
        assertTrue(clipped.endsWith("2 errors"))
        assertTrue(clipped.contains("ERROR: unable to select packages"))
        assertTrue(clipped.length < 1_200)
    }

    @Test
    fun 截断的todo文本解析返回null而完整参数仍还原全量清单() {
        val items = (1..6).map { i ->
            TodoItem("第 $i 步：配置容器 Linux 环境与验证 MariaDB 数据库连接池读写及索引一致性（持续压测确认稳定）", if (i == 1) "completed" else if (i == 2) "in_progress" else "pending")
        }
        val fullRendered = "任务清单已更新。\n" + TodoList.render(items, "逐步推进")
        assertTrue(fullRendered.length > 400)
        val lastStart = fullRendered.indexOf("6. [pending]")
        assertTrue(lastStart > 0)
        val cut = fullRendered.take(lastStart + "6. [pending]".length)
        assertNull("截断后的文本绝不能解析成残缺清单", TodoList.parseRendered(cut))
        assertNotNull(TodoList.parseRendered(fullRendered))

        // 参数里的完整 items 优先于被截断的 output
        val argsJson = org.json.JSONObject()
            .put("action", "write")
            .put("explanation", "逐步推进")
            .put("items", org.json.JSONArray().apply {
                items.forEach { item -> put(org.json.JSONObject().put("content", item.content).put("status", item.status)) }
            }).toString()
        val op = ChatOp(
            id = "inner-1",
            name = "todo",
            state = ChatOpState.Done,
            args = argsJson,
            output = cut,
        )
        val state = TodoResolver.stateForOp(op)
        assertNotNull(state)
        assertEquals(6, state!!.items.size)
        assertEquals("completed", state.items[0].status)
        assertEquals("in_progress", state.items[1].status)
    }

    @Test
    fun 工具说明与提示词明确Alpine包管理与修复动作() {
        val host = java.lang.reflect.Proxy.newProxyInstance(
            ToolHost::class.java.classLoader,
            arrayOf(ToolHost::class.java),
        ) { _, method, _ ->
            when (method.returnType) {
                ToolOutcome::class.java -> ToolOutcome("ok")
                List::class.java -> emptyList<Any>()
                else -> null
            }
        } as ToolHost
        val allTools = AgentTools.registry(host)
        val shell = allTools.first { it.spec.name == "shell" }
        val apk = allTools.first { it.spec.name == "apk_tool" }
        assertTrue(shell.spec.description.contains("Alpine Linux"))
        assertTrue(shell.spec.description.contains("严禁 apt"))
        val actionEnum = apk.spec.parameters.getJSONObject("properties").getJSONObject("action").getJSONArray("enum")
        val values = (0 until actionEnum.length()).map { actionEnum.optString(it) }
        assertTrue("repair" in values)
        assertTrue("check" in values)
        assertFalse(apk.requiresApproval(org.json.JSONObject().put("action", "check")))
        assertTrue(apk.requiresApproval(org.json.JSONObject().put("action", "repair")))
        assertFalse(apk.requiresApproval(org.json.JSONObject().put("action", "search")))

        val prompt = com.wizard.wmb.core.agent.prompt.AgentPromptBuilder(
            staticBudgetChars = 30_000,
            dynamicBudgetChars = 20_000,
        ).build(
            AgentPromptContext(
                toolNames = setOf("shell", "apk_tool", "todo", "math_calc"),
            ),
        )
        assertTrue(prompt.staticText.contains("Alpine Linux"))
        assertTrue(prompt.staticText.contains("严禁 apt"))
        assertTrue(prompt.staticText.contains("php83-cli"))
        assertTrue(prompt.staticText.contains("apk_tool(action:\"repair\")"))
        assertTrue(prompt.staticText.contains("tools.todo"))
        assertTrue(prompt.staticText.contains("立即重写完整 items"))
        assertTrue(prompt.staticText.contains("apk_tool(action:\"check\""))
        assertTrue(prompt.staticText.contains("合并成一次"))
    }

    @Test
    fun 环境快检脚本白名单过滤与单次输出排版() {
        val tokens = listOf("php", "mariadb", "bad;touch /tmp/pwn", "\$(id)")
        val cmds = ApkEnvProbe.selectCommands(tokens)
        assertTrue("php" in cmds && "php-fpm83" in cmds)
        assertTrue("mariadbd" in cmds && "mariadb" in cmds)
        assertTrue(cmds.none { it.contains(";") || it.contains("$") || it.contains(" ") })

        val script = ApkEnvProbe.buildScript(tokens)
        assertFalse(script.contains("§"))
        assertFalse(script.contains("bad;touch"))
        assertTrue(script.contains("## PKGS"))
        assertFalse("快检不再使用 pidof 子进程循环，进程由宿主按 UID 扫描", script.contains("pidof"))
        assertFalse("快检不再执行二进制 --version", script.contains("--version"))
        assertTrue("版本信息直接读本地包数据库", script.contains("/lib/apk/db/installed"))
        assertTrue("包数据库用单次 awk 读取，避免 335 包环境下 proot shell 逐字节 read 超时", script.contains("awk '/^P:/"))
        assertFalse("proot 下禁止按字节 read 慢循环", script.contains("read -n"))
        assertFalse("快检脚本不再在 shell 里逐行 read 整个包数据库", script.contains("done < /lib/apk/db/installed"))
        assertFalse("快检脚本不包含反引号子命令", script.contains("`"))
        assertTrue(script.contains("/run/mysqld/mysqld.sock"))

        val sample = """
            ## OS
            Alpine Linux 3.21.0
            ARCH aarch64
            ## REPOS
            https://mirrors.tuna.tsinghua.edu.cn/alpine/v3.21/main
            ## DISK
            /dev/loop0  10G  4G  6G  40% /
            ## CMDS
            OK php | /usr/bin/php83 | PHP 8.3.15 (cli)
            NO composer
            ## PKGS
            PKG_OK php83 | php83-8.3.15-r0
            PKG_NO php83-cli
            ## PROCS
            RUN mariadbd | 1234
            SOCK_MYSQL READY
        """.trimIndent()
        val summary = ApkEnvProbe.formatSummary(sample)
        assertTrue(summary.contains("Alpine Linux 3.21.0"))
        assertTrue(summary.contains("php -> /usr/bin/php83"))
        assertTrue(summary.contains("未找到命令（1）：composer"))
        assertTrue(summary.contains("未装 1 个（php83-cli）"))
        assertTrue(summary.contains("mariadbd(pid 1234)"))
        assertTrue(summary.contains("已就绪 /run/mysqld/mysqld.sock"))
    }

    @Test
    fun 探针脚本通过POSIX语法检查且默认预算包含Alpine提示() {
        for (filter in listOf(emptyList(), listOf("php", "mariadb"))) {
            val f = java.io.File.createTempFile("apk_probe_", ".sh")
            try {
                f.writeText(ApkEnvProbe.buildScript(filter))
                val proc = ProcessBuilder("sh", "-n", f.absolutePath).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().readText()
                assertTrue("sh -n 失败: $out", proc.waitFor() == 0)
            } finally {
                f.delete()
            }
        }
        val builder = com.wizard.wmb.core.agent.prompt.AgentPromptBuilder()
        val staticText = builder.build(
            AgentPromptContext(toolNames = setOf("shell", "apk_tool", "todo")),
        ).staticText
        assertTrue("默认预算下 Alpine 基线提示仍存在: length=" + staticText.length, staticText.contains("严禁 apt/dpkg"))
    }

    @Test
    fun 环境快检版本化命令提示与宿主UID进程扫描准确() {
        val sample = """
            ## OS
            Alpine Linux v3.25
            ## REPOS
            https://dl-cdn.alpinelinux.org/alpine/v3.25/main
            ## DISK
            Filesystem Size Used Avail Use% Mounted on
            /dev/loop0 10G 4G 6G 40% /
            ## CMDS
            OK php83 | /usr/bin/php83 | 版本 8.3.38-r0
            OK mariadbd | /usr/bin/mariadbd | 版本 11.8.10-r0
            NO php
            NO mariadb
            ## PKGS
            PKG_OK php | php83-8.3.38-r0
            PKG_OK mariadb | mariadb-11.8.10-r0
            ## PROCS
            SOCK_MYSQL NO
        """.trimIndent()
        val summary = ApkEnvProbe.formatSummary(sample, hostProcesses = listOf("mariadbd(pid 777)"), elapsedMs = 640L)
        assertTrue(summary, summary.contains("php83 -> /usr/bin/php83（版本 8.3.38-r0）"))
        assertTrue(summary, summary.contains("php 无同名软链接，但可直接调用已安装的版本化命令：php83"))
        assertTrue(summary, summary.contains("mariadb 客户端命令缺失（客户端在 mariadb-client 包）"))
        assertTrue(summary, summary.contains("mariadbd(pid 777)"))
        assertTrue(summary, summary.contains("6.00G") == false && summary.contains("6G"))
        assertTrue(summary, summary.contains("0.64 秒"))

        // 模拟 /proc 目录结构验证 UID 过滤与 comm 匹配（不依赖真实 Android）
        val root = java.nio.file.Files.createTempDirectory("fake_proc").toFile()
        try {
            fun mkProc(pid: String, uid: Int, comm: String) {
                val d = java.io.File(root, pid).apply { mkdirs() }
                java.io.File(d, "status").writeText("Name:\t$comm\nUid:\t$uid\t$uid\t$uid\t$uid\n")
                java.io.File(d, "comm").writeText("$comm\n")
            }
            mkProc("101", 10500, "mariadbd")
            mkProc("102", 10500, "php-fpm83")
            mkProc("103", 10501, "nginx")
            mkProc("104", 10500, "sh")
            val found = ApkEnvProbe.probeHostServiceProcesses(root, appUid = 10500)
            assertTrue("应只找到本 UID 的服务进程：" + found, found == listOf("mariadbd(pid 101)", "php-fpm83(pid 102)"))
        } finally {
            root.deleteRecursively()
        }
    }

}
