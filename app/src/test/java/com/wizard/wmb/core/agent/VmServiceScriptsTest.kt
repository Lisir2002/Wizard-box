package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

class VmServiceScriptsTest {

    private fun shSyntaxOk(script: String): Boolean {
        val probe = File.createTempFile("mariadb-init", ".sh")
        return try {
            probe.writeText(script)
            val p = ProcessBuilder("/bin/sh", "-n", probe.absolutePath).redirectErrorStream(true).start()
            p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
        } finally {
            probe.delete()
        }
    }

    @Test
    fun 初始化脚本语法正确且含幂等残留清理与目录校验标记() {
        val script = VmServiceScripts.buildMariadbInitScript()
        assertTrue(shSyntaxOk(script))
        assertTrue(script.contains("__INIT_SKIPPED__"))
        assertTrue(script.contains("__INIT_OK__"))
        assertTrue(script.contains("__INIT_FAILED__"))
        assertTrue(script.contains("/var/lib/mysql/mysql"))
        assertTrue(script.contains("rm -rf /var/lib/mysql/*"))
        assertTrue(script.contains(VmServiceScripts.INIT_LOG))
        assertTrue(script.contains("mariadb-install-db"))
        assertTrue(script.contains("mysql_install_db"))
    }

    @Test
    fun 初始化结果双重判断退出码与标记() {
        val ok = VmServiceScripts.parseMariadbInitResult(0, "noise\n__INIT_OK__\n")
        assertEquals(VmServiceScripts.MariadbInitOutcome.Ok, ok)

        val skipped = VmServiceScripts.parseMariadbInitResult(0, "__INIT_SKIPPED__\n")
        assertEquals(VmServiceScripts.MariadbInitOutcome.Skipped, skipped)

        val failed = VmServiceScripts.parseMariadbInitResult(13, "__INIT_FAILED__\nINIT_TOOL_MISSING: no installer")
        assertTrue(failed is VmServiceScripts.MariadbInitOutcome.Failed)
        failed as VmServiceScripts.MariadbInitOutcome.Failed
        assertEquals(13, failed.exitCode)
        assertTrue(failed.detail.contains("INIT_TOOL_MISSING"))

        val dirMissing = VmServiceScripts.parseMariadbInitResult(14, "__INIT_FAILED__\nINIT_DIR_MISSING: /var/lib/mysql/mysql 系统表目录未生成")
        assertTrue(dirMissing is VmServiceScripts.MariadbInitOutcome.Failed)
        dirMissing as VmServiceScripts.MariadbInitOutcome.Failed
        assertEquals(14, dirMissing.exitCode)

        // 退出码 0 但缺少成功标记：视为失败
        val noMarker = VmServiceScripts.parseMariadbInitResult(0, "some plain output")
        assertTrue(noMarker is VmServiceScripts.MariadbInitOutcome.Failed)

        // 退出码非 0：即使带成功标记也视为失败
        val badExit = VmServiceScripts.parseMariadbInitResult(1, "__INIT_OK__")
        assertTrue(badExit is VmServiceScripts.MariadbInitOutcome.Failed)
    }

    @Test
    fun 健康检查优先mariadbAdmin不存在才回退mysqladmin() {
        val script = VmServiceScripts.buildMariadbReadyScript(30)
        assertTrue(shSyntaxOk(script))
        val mariadbAdminPos = script.indexOf("mariadb-admin")
        val mysqladminPos = script.indexOf("mysqladmin")
        assertTrue(mariadbAdminPos >= 0)
        assertTrue(mysqladminPos > mariadbAdminPos)
        assertTrue(script.contains("command -v mariadb-admin"))
        assertTrue(script.contains("elif command -v mysqladmin"))
        assertTrue(script.contains("--connect-timeout=2"))
        assertTrue(script.contains("READY"))
        assertTrue(script.contains("NOT_READY"))
    }

    @Test
    fun apk_tool描述为QEMU虚拟机OpenRC口径且禁止手写初始化命令() {
        val host = Proxy.newProxyInstance(
            ToolHost::class.java.classLoader,
            arrayOf(ToolHost::class.java),
        ) { _, _, _ -> ToolOutcome("ok") } as ToolHost
        val tool = AgentTools.registry(host).first { it.spec.name == "apk_tool" }
        val desc = tool.spec.description
        assertTrue(desc.contains("QEMU"))
        assertTrue(desc.contains("OpenRC"))
        assertTrue(desc.contains("apk_tool(action='service', packages='mariadb')"))
        assertTrue(desc.contains("mariadb-install-db"))
        assertFalse(desc.contains("容器无 openrc"))
        assertFalse(desc.contains("绕过 openrc"))
        assertFalse(desc.contains("直起 mariadbd"))
    }
}
