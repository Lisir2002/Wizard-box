package com.wizard.wmb.linux.qemu

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 校验打进 rootfs 的 phase0 guest 脚本：语法合法、DNS 具备多 nameserver 兜底、
 * 数据盘布局不再覆盖已选 repositories。
 */
class GuestPhase0ScriptTest {

    private fun repoRoot(): File {
        val candidates = listOf(
            File("../scripts/qemu/phase0/init"),
            File("scripts/qemu/phase0/init"),
        )
        val initFile = candidates.firstOrNull { it.isFile } ?: error("找不到仓库根目录的 scripts/qemu/phase0/init")
        // init 位于 <root>/scripts/qemu/phase0/init，向上三级到 scripts，再取其父目录即仓库根
        val scriptsDir = initFile.parentFile?.parentFile?.parentFile ?: error("无法定位 scripts 目录")
        return scriptsDir.parentFile ?: error("无法定位仓库根目录")
    }

    private fun shSyntaxOk(script: File): Boolean {
        val p = ProcessBuilder("/bin/sh", "-n", script.absolutePath).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, TimeUnit.SECONDS)
        assertTrue("${script.name} 语法错误: $out", p.exitValue() == 0)
        return true
    }

    @Test
    fun phase0脚本语法合法且写入多DNS兜底() {
        val root = repoRoot()
        val init = File(root, "scripts/qemu/phase0/init")
        val guestSetup = File(root, "scripts/qemu/phase0/guest-rootfs/usr/local/sbin/wmb-guest-setup")
        val dataLayout = File(root, "scripts/qemu/phase0/guest-rootfs/usr/local/sbin/wmb-data-layout")
        listOf(init, guestSetup, dataLayout).forEach { assertTrue("脚本应存在: $it", it.isFile) }

        listOf(init, guestSetup, dataLayout).forEach { shSyntaxOk(it) }

        val dnsLine = "options timeout:2 attempts:3 rotate"
        listOf(init, guestSetup).forEach { script ->
            val text = script.readText()
            assertTrue("${script.name} 应首选 SLIRP DNS", text.contains("nameserver 10.0.2.3"))
            assertTrue("${script.name} 应兜底公共 DNS 223.5.5.5", text.contains("nameserver 223.5.5.5"))
            assertTrue("${script.name} 应兜底公共 DNS 8.8.8.8", text.contains("nameserver 8.8.8.8"))
            assertTrue("${script.name} 应配置解析重试轮换", text.contains(dnsLine))
            // 不应再出现单 nameserver 的旧写法
            assertFalseSingleDnsOnly(script.name, text)
        }
    }

    private fun assertFalseSingleDnsOnly(scriptName: String, text: String) {
        val oldSingleDns = Regex("printf\\s+'nameserver 10\\.0\\.2\\.3\\\\n'")
        val single = text.lineSequence().any { oldSingleDns.containsMatchIn(it) }
        assertTrue("$scriptName 不应保留仅写 10.0.2.3 的单 DNS 旧写法", !single)
    }

    @Test
    fun 数据盘布局脚本保留已选repositories() {
        val root = repoRoot()
        val dataLayout = File(root, "scripts/qemu/phase0/guest-rootfs/usr/local/sbin/wmb-data-layout")
        val text = dataLayout.readText()
        assertTrue("repositories 不应进入无条件刷新循环", !text.contains("arch keys repositories protected_paths.d"))
        assertTrue(
            "仅首次播种时才写入 repositories",
            text.contains("[ ! -s \"\$apk_data/repositories\" ]"),
        )
    }
}
