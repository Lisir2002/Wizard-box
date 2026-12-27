package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 在真实 Alpine rootfs（通过本机 proot + 环境变量指定路径）中跑生产代码生成的命令。
 *
 * 运行方式：设置环境变量 WMB_PROOT_BIN（proot 可执行路径）和 WMB_ALPINE_ROOTFS（rootfs 目录）后执行单测；
 * 未配置环境变量时自动跳过，不影响普通离线单测。
 */
class RealAlpineRootfsTest {

    private val prootBin: String? = System.getenv("WMB_PROOT_BIN")
    private val rootfsDir: String? = System.getenv("WMB_ALPINE_ROOTFS")

    private fun ensureReady() {
        assumeTrue(prootBin != null && File(prootBin).canExecute())
        assumeTrue(rootfsDir != null && File(rootfsDir, "etc/alpine-release").isFile)
    }

    private fun runInAlpine(command: String, timeoutSec: Long = 180): Pair<Int, String> {
        val proot = prootBin!!
        val libDir = File(proot).parentFile!!.parentFile.resolve("lib/x86_64-linux-gnu").absolutePath
        val pb = ProcessBuilder(
            proot, "-0", "-R", rootfsDir, "-b", "/etc/resolv.conf",
            "-b", "/etc/ssl/certs:/etc/ssl/certs", "-w", "/root",
            "/bin/sh", "-lc", command,
        )
        pb.redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = libDir
        val proc = pb.start()
        val buf = StringBuilder()
        val reader = Thread {
            runCatching { proc.inputStream.bufferedReader().useLines { ls -> ls.forEach { synchronized(buf) { buf.append(it).append('\n') } } } }
        }.apply { isDaemon = true; start() }
        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return -999 to (synchronized(buf) { buf.toString() } + "\n[TIMED_OUT]")
        }
        reader.join(3000)
        return proc.exitValue() to synchronized(buf) { buf.toString() }
    }

    @Test
    fun 环境快检脚本在真实Alpine中执行并准确汇总() {
        ensureReady()
        val (code, raw) = runInAlpine(ApkEnvProbe.buildScript(listOf("php", "mariadb")))
        assertEquals("探针脚本在 Alpine 中失败: $raw", 0, code)
        assertFalse(raw.contains("§"))
        val summary = ApkEnvProbe.formatSummary(ApkOutputSupport.stripControlCodes(raw))
        assertTrue(summary, summary.contains("Alpine Linux"))
        assertTrue(summary, summary.contains("MariaDB/MySQL socket"))
        assertTrue("软件源应包含 v3.25", summary.contains("v3.25"))

        // 无过滤参数的全量快检同样一次成功
        val (code2, raw2) = runInAlpine(ApkEnvProbe.buildScript(emptyList()))
        assertEquals(0, code2)
        val summary2 = ApkEnvProbe.formatSummary(raw2)
        assertTrue(summary2.contains("环境快检（单次容器会话完成）"))
    }

    @Test
    fun 安装预检跳过已装包与本地索引缓存搜索真实生效() {
        ensureReady()
        runInAlpine("apk --no-progress update 2>&1")
        val checkScript = buildString {
            append("for p in curl zlib; do ")
            append("if apk info -e \"\$p\" >/dev/null 2>&1; then echo \"INSTALLED:\$p\"; fi; done")
        }
        fun installedNow(): List<String> {
            val (c, out) = runInAlpine(checkScript, 30)
            assertEquals(0, c)
            return out.lines().mapNotNull { l -> l.trim().removePrefix("INSTALLED:").takeIf { l.trim().startsWith("INSTALLED:") } }
        }

        val before = installedNow()
        val missing = listOf("curl", "zlib").filter { it !in before }
        if (missing.isNotEmpty()) {
            val (ic, iout) = runInAlpine("apk --no-progress add " + missing.joinToString(" ") + " 2>&1")
            assertEquals("安装失败: $iout", 0, ic)
        }
        // 第二次预检必须全部识别为已装（触发秒回不下载分支）
        assertEquals(setOf("curl", "zlib"), installedNow().toSet())

        // 本地索引缓存 search（不下载 APKINDEX）
        val start = System.currentTimeMillis()
        val (sc, sout) = runInAlpine("apk --no-progress search -q curl 2>&1", 30)
        val elapsed = System.currentTimeMillis() - start
        assertEquals(0, sc)
        assertTrue(sout.contains("curl"))
        println("APK local cached search elapsed=${elapsed}ms, result=${sout.trim().lines().take(3)}")
    }

    @Test
    fun 投毒world残留报错解析与repair保留版本约束修复全链路() = withWorldFileLock {
        ensureReady()
        val (_, originalWorld) = runInAlpine("cat /etc/apk/world")
        try {
            val cleanLines = originalWorld.lines().map { it.trim() }.filter { it.isNotEmpty() && it != "nonexistent-cli-pkg" && it != "nonexistent-json-pkg" && !it.startsWith("heal-poison-") }
            val poisoned = (cleanLines + listOf("nonexistent-cli-pkg", "nonexistent-json-pkg", "busybox>=1.0")).joinToString("\n", postfix = "\n")
            val writeCmds = ContainerFiles.writeCommands("/etc/apk/world", poisoned)
            val (wc, wout) = runInAlpine("set -e\n" + writeCmds.joinToString("\n"), 30)
            assertEquals("world 写入失败: $wout", 0, wc)

            // 1. 真实 apk 报错（非模拟文本）
            val (failCode, failRaw) = runInAlpine("apk --no-progress add --simulate mariadb 2>&1")
            assertTrue("world 含不存在包名应报错，实际输出: $failRaw", failCode != 0)
            val cleanOut = ApkOutputSupport.stripControlCodes(failRaw)
            val missingNames = ApkOutputSupport.missingPackageNames(cleanOut).toSet()
            val worldRefs = ApkOutputSupport.worldConstrainedPackages(cleanOut)
            println("REAL APK failure output:\n$cleanOut")
            assertTrue("应从真实 apk 报错解析出缺失包名，实际: $cleanOut", missingNames.containsAll(listOf("nonexistent-cli-pkg", "nonexistent-json-pkg")))
            assertTrue("应从 world[...] 解析出拖累来源: $worldRefs", worldRefs.contains("nonexistent-cli-pkg") && worldRefs.contains("nonexistent-json-pkg"))
            assertTrue(ApkOutputSupport.errorLines(cleanOut).firstOrNull()?.contains("ERROR: unable to select packages") == true)

            // 2. 生产纯函数 cleanWorldLines + 生产 ContainerFiles.writeCommands 清理并写回
            val currentWorldLines = readWorldLines()
            val worldKeys = currentWorldLines.map { ApkOutputSupport.worldLinePackageKey(it) }.toSet()
            val relevantMissing = missingNames.filter { it in worldKeys }.toSet()
            val (remaining, removed) = ApkOutputSupport.cleanWorldLines(currentWorldLines, relevantMissing)
            assertEquals(2, removed.size)
            assertTrue("版本约束行 busybox>=1.0 必须保留，实际剩余: $remaining", "busybox>=1.0" in remaining)
            cleanLines.forEach { assertTrue("原合法 world 行被误删: $it", it in remaining) }

            val content = remaining.joinToString("\n", postfix = "\n")
            val fixWrite = ContainerFiles.writeCommands("/etc/apk/world", content)
            val (rc, rout) = runInAlpine("set -e\n" + fixWrite.joinToString("\n"), 30)
            assertEquals("写回 world 失败: $rout", 0, rc)
            assertEquals(remaining.toSet(), readWorldLines().toSet())
            val (bc, _) = runInAlpine("cp /etc/apk/world /etc/apk/world.wizard-bak && test -s /etc/apk/world.wizard-bak", 20)
            assertEquals("world 备份写入失败", 0, bc)

            val (fixCode, fixOut) = runInAlpine("apk --no-progress fix 2>&1", 120)
            println("apk fix exit=$fixCode tail=${fixOut.lines().takeLast(4)}")

            // 3. 修复后再次模拟安装 mariadb 应直接成功（退出码 0），证明世界恢复可解析
            val (simCode, simOut) = runInAlpine("apk --no-progress add --simulate mariadb 2>&1", 120)
            assertEquals("清理残留后 mariadb 模拟安装仍失败: $simOut", 0, simCode)
            assertFalse(simOut.contains("no such package"))
        } finally {
            ContainerFiles.writeCommands("/etc/apk/world", originalWorld.trim() + "\n")
            runInAlpine(ContainerFiles.writeCommands("/etc/apk/world", originalWorld.trim() + "\n").joinToString("\n"), 30)
        }
    }

    private fun withWorldFileLock(block: () -> Unit) {
        val lockFile = java.io.File(System.getenv("WMB_ALPINE_ROOTFS") + ".world.lock")
        java.io.RandomAccessFile(lockFile, "rw").use { raf ->
            raf.channel.lock().use { block() }
        }
    }

    private fun readWorldLines(): List<String> {
        val (c, out) = runInAlpine("cat /etc/apk/world")
        assertEquals(0, c)
        return out.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.distinct()
    }
}
