package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class ApkPackageNamesTest {

    private fun shSyntaxOk(script: String): Boolean {
        val probe = File.createTempFile("apk-script", ".sh")
        return try {
            probe.writeText(script)
            val p = ProcessBuilder("/bin/sh", "-n", probe.absolutePath).redirectErrorStream(true).start()
            p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
        } finally {
            probe.delete()
        }
    }

    @Test
    fun 静态别名映射覆盖典型Alpine包名误区() {
        assertEquals(listOf("mariadb"), ApkPackageNames.aliasCandidates("mariadb-server"))
        assertEquals(listOf("mariadb"), ApkPackageNames.aliasCandidates("mysql-server"))
        assertTrue("mariadb" in ApkPackageNames.aliasCandidates("mysql"))
        assertEquals(listOf("mariadb-client"), ApkPackageNames.aliasCandidates("mysql-client"))
        assertEquals(listOf("php83"), ApkPackageNames.aliasCandidates("php83-cli"))
        assertEquals(listOf("php83"), ApkPackageNames.aliasCandidates("php83-json"))
        assertTrue("build-base" in ApkPackageNames.aliasCandidates("build-essential"))
    }

    @Test
    fun 解析脚本语法合法且覆盖候选与建议输出() {
        val script = ApkPackageNames.buildResolutionScript(listOf("mariadb-server", "htop"))
        assertTrue(shSyntaxOk(script))
        assertTrue(script.contains("apk info -e"))
        assertTrue(script.contains("search -q"))
        assertTrue(script.contains("## SUGGEST"))
    }

    @Test
    fun parseResolution自动纠正错名跳过无效包且不误杀有效包() {
        val output = buildString {
            appendLine("MISSING:mariadb-server")
            appendLine("FOUND:mariadb")
            appendLine("FOUND:htop")
            appendLine("MISSING:nonexistent-pkg-xyz999")
            appendLine("## SUGGEST")
            appendLine("SUGGEST:nonexistent-pkg-xyz999:")
        }
        val r = ApkPackageNames.parseResolution(output, listOf("mariadb-server", "htop", "nonexistent-pkg-xyz999"))
        assertEquals(listOf("mariadb", "htop"), r.toInstall)
        assertTrue(r.mappings.contains("mariadb-server" to "mariadb"))
        assertEquals(listOf("nonexistent-pkg-xyz999"), r.dropped.map { it.requested })
    }

    @Test
    fun parseResolution优先用索引存在的原名与别名候选顺序() {
        // 若原名本身就是有效索引包名（如 mariadb），即使有别名候选也优先保留原名
        val output = "FOUND:mariadb\nMISSING:mariadb-server\n"
        val r = ApkPackageNames.parseResolution(output, listOf("mariadb"))
        assertEquals(listOf("mariadb"), r.toInstall)
        assertTrue(r.mappings.isEmpty())
    }

    @Test
    fun containsApkMutation识别写操作不误伤普通命令() {
        assertTrue(ApkPackageNames.containsApkMutation("apk add curl"))
        assertTrue(ApkPackageNames.containsApkMutation("apk --no-progress add mariadb"))
        assertTrue(ApkPackageNames.containsApkMutation("apk update"))
        assertFalse(ApkPackageNames.containsApkMutation("apk info -e mariadb"))
        assertFalse(ApkPackageNames.containsApkMutation("echo hello world"))
        assertFalse(ApkPackageNames.containsApkMutation("cat /etc/apk/repositories"))
    }

    @Test
    fun wrapWithFlock转义单引号且可重复调用防重入() {
        val raw = "apk add curl && echo 'it'\\''s ok'"
        val wrapped = ApkPackageNames.wrapWithFlock(raw)
        assertTrue(wrapped.startsWith("flock /var/tmp/wizard-apk.lock /bin/sh -c "))
        assertTrue(shSyntaxOk(wrapped))
        assertEquals(wrapped, ApkPackageNames.wrapWithFlock(wrapped))
    }
}
