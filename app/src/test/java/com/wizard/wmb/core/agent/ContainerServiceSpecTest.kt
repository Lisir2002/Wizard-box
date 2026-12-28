package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class ContainerServiceSpecTest {

    private fun shSyntaxOk(script: String): Boolean {
        val probe = File.createTempFile("svc-script", ".sh")
        return try {
            probe.writeText(script)
            val p = ProcessBuilder("/bin/sh", "-n", probe.absolutePath).redirectErrorStream(true).start()
            p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
        } finally {
            probe.delete()
        }
    }

    @Test
    fun canonicalService识别MariaDB相关别名与包名() {
        assertEquals("mariadb", ContainerServiceSpec.canonicalService("mariadb"))
        assertEquals("mariadb", ContainerServiceSpec.canonicalService("mariadb-server mysql"))
        assertEquals("mariadb", ContainerServiceSpec.canonicalService("mysqld"))
        assertNull(ContainerServiceSpec.canonicalService("php83"))
        assertNull(ContainerServiceSpec.canonicalService("nginx"))
    }

    @Test
    fun MariaDB预检守护进程与就绪脚本均通过sh语法检查() {
        val precheck = ContainerServiceSpec.buildMariaPrecheckScript()
        assertTrue(shSyntaxOk(precheck))
        assertTrue(precheck.contains("mariadb-install-db"))
        assertTrue(precheck.contains("ALREADY_RUNNING"))
        assertTrue(precheck.contains("NEED_PKG:"))
        assertTrue(precheck.contains("STALE_PID_SOCKET_CLEANED"))
        assertTrue(precheck.contains("kill -0"))
        val stale = ContainerServiceSpec.cleanStaleMariaFilesScript()
        assertTrue(shSyntaxOk(stale))
        assertTrue(stale.contains("STALE_CLEANED"))
        assertTrue(stale.contains("mariadb-admin"))
        assertTrue(stale.contains("rm -f /run/mysqld/mysqld.pid"))

        val daemon = ContainerServiceSpec.mariaDaemonCommand()
        assertTrue(shSyntaxOk(daemon))
        assertTrue(daemon.contains("mariadbd"))
        assertTrue(daemon.contains("exec "))

        assertTrue(shSyntaxOk(ContainerServiceSpec.mariaReadyScript()))
        assertTrue(shSyntaxOk(ContainerServiceSpec.mariaWaitReadyScript(30)))
        assertTrue(ContainerServiceSpec.mariaReadyScript().contains("--connect-timeout=2"))
        assertTrue(ContainerServiceSpec.buildMariaPrecheckScript().contains("--connect-timeout=3"))
        assertTrue(ContainerServiceSpec.isReadyOutput("noise\nREADY\n"))
        assertTrue(!ContainerServiceSpec.isReadyOutput("ERROR 2002"))
    }

    @Test
    fun 启动成功回报包含job标识与不要走init的提示() {
        val msg = ContainerServiceSpec.parseReadyServiceMessage("job-7 已启动", "mariadb  Ver 10.11", false)
        assertTrue(msg.contains("job-7"))
        assertTrue(msg.contains("mariadb"))
        assertTrue(msg.contains("rc-service") || msg.contains("openrc"))
    }

    @Test
    fun 经验记忆四要素格式与摘要提取() {
        val content = ExperienceMemory.buildContent(
            topic = "MariaDB 安装与服务启动",
            environment = "Alpine 3.25 精简容器",
            symptom = "apk add mariadb-server 报 no such package，rc-service 无法启动",
            rootCause = "Alpine 服务端包名是 mariadb；容器未运行 openrc/init；/var/lib/mysql 需先 mariadb-install-db 初始化",
            solution = "apk_tool(install, mariadb) 后调 apk_tool(service, mariadb)，或直接 mariadbd 后台运行再 mariadb-admin ping",
        )
        assertTrue(content.startsWith("【排障经验·MariaDB 安装与服务启动】"))
        assertTrue(content.contains("根因（已验证）"))
        assertTrue(content.contains("已验证解法"))
        assertFalse(content.contains("\n"))
        assertTrue(ExperienceMemory.workspaceDraft(content).kind == ExperienceMemory.KIND)
        assertTrue(MemoryRanking.isAllowedKind("experience"))
        assertEquals("experience", MemoryRanking.normalizeKind("experience", content))
        assertEquals("experience", MemoryRanking.normalizeKind("", content))
        assertEquals("experience", MemoryRanking.normalizeKindFilter("experience"))

        val recalled = buildString {
            appendLine("搜索到 3 条记忆：")
            appendLine("• [工作区 · #1 · 综合 0.8 · 向量 0.7 · experience] $content")
            appendLine("普通说明行忽略")
            appendLine("• [工作区 · #2 · experience] 第二条经验")
        }
        val summary = ExperienceMemory.summarizeRecalled(recalled, maxItems = 2)
        assertEquals(2, summary.size)
        assertTrue(summary[0].startsWith("【排障经验"))
        assertEquals("第二条经验", summary[1])
    }

    private fun assertFalse(cond: Boolean) = assertTrue(!cond)
}
