package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 在真实 Alpine 3.25 rootfs + proot 上验证：
 * 1. 包名解析脚本对真实软件源索引的 FOUND/MISSING 判定与错名纠正；
 * 2. BusyBox flock 跨多个独立 proot 进程的真实互斥（防止并发 apk 抢锁）。
 */
class ApkPackageNamesProotTest {

    private fun envOrNull(k: String) = System.getenv(k)?.takeIf { it.isNotBlank() }

    private fun runInAlpine(script: String, timeoutSec: Long = 60): Pair<Int, String> {
        val proot = envOrNull("WMB_PROOT_BIN") ?: error("no proot")
        val rootfs = envOrNull("WMB_ALPINE_ROOTFS") ?: error("no rootfs")
        val libDir = File(proot).parentFile?.parentFile?.let { File(it, "lib/x86_64-linux-gnu") }
        val pb = ProcessBuilder(proot, "-r", rootfs, "-0", "-b", "/dev", "-b", "/proc", "-b", "/etc/resolv.conf", "-b", "/etc/ssl/certs:/etc/ssl/certs", "-w", "/tmp", "/bin/sh", "-c", script)
            .redirectErrorStream(true)
        pb.environment()["PROOT_NO_SECCOMP"] = "1"
        if (libDir != null && libDir.isDirectory) {
            pb.environment()["LD_LIBRARY_PATH"] = libDir.absolutePath
        }
        val p = pb.start()
        val text = StringBuilder()
        val reader = Thread {
            p.inputStream.bufferedReader().forEachLine { line -> synchronized(text) { text.appendLine(line) } }
        }
        reader.isDaemon = true
        reader.start()
        val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) p.destroyForcibly()
        reader.join(3000)
        return (if (finished) p.exitValue() else -1) to synchronized(text) { text.toString() }
    }

    @Test
    fun 真实Alpine索引自动纠正错包名并跳过不存在的包() {
        val rootfs = envOrNull("WMB_ALPINE_ROOTFS")
        assumeTrue(rootfs != null && File(rootfs, "etc/alpine-release").isFile)

        val requested = listOf("mariadb-server", "htop", "definitely-not-a-real-pkg-xyz999")
        val (code, out) = runInAlpine(ApkPackageNames.buildResolutionScript(requested), 90)
        assertEquals("脚本执行失败：$out", 0, code)
        val r = ApkPackageNames.parseResolution(out, requested)
        assertTrue("mariadb 应在待装列表：$r out=$out", "mariadb" in r.toInstall)
        assertTrue("htop 应在待装或已装列表：$r", "htop" in r.toInstall || "htop" in r.alreadyInstalled)
        assertFalse("错包名 mariadb-server 不得直接装入", "mariadb-server" in r.toInstall)
        assertFalse("不存在的包不得装入", "definitely-not-a-real-pkg-xyz999" in r.toInstall)
        assertEquals(listOf("definitely-not-a-real-pkg-xyz999"), r.dropped.map { it.requested })
        assertTrue(r.mappings.any { it.first == "mariadb-server" && it.second == "mariadb" })
    }

    @Test
    fun flock跨多个独立proot进程严格串行化() {
        val rootfs = envOrNull("WMB_ALPINE_ROOTFS")
        assumeTrue(rootfs != null && File(rootfs, "etc/alpine-release").isFile)

        val marker = "/tmp/wmb-flock-order.txt"
        runInAlpine("rm -f $marker", 15)
        val taskA = Thread {
            runInAlpine(
                ApkPackageNames.wrapWithFlock("echo A_start >> $marker; sleep 2; echo A_end >> $marker"),
                30,
            )
        }
        val taskB = Thread {
            Thread.sleep(200)
            runInAlpine(
                ApkPackageNames.wrapWithFlock("echo B_start >> $marker; sleep 1; echo B_end >> $marker"),
                30,
            )
        }
        taskA.start()
        taskB.start()
        taskA.join(40_000)
        taskB.join(40_000)

        val (_, catOut) = runInAlpine("cat $marker; rm -f $marker /var/tmp/wizard-apk.lock", 15)
        val lines = catOut.lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals("flock 未互斥，出现交错输出：$lines", listOf("A_start", "A_end", "B_start", "B_end"), lines)
    }
    private fun runInRootfs(rootfsPath: String, script: String, timeoutSec: Long = 60): Pair<Int, String> {
        val proot = envOrNull("WMB_PROOT_BIN") ?: error("no proot")
        val libDir = File(proot).parentFile?.parentFile?.let { File(it, "lib/x86_64-linux-gnu") }
        val pb = ProcessBuilder(proot, "-r", rootfsPath, "-0", "-b", "/dev", "-b", "/proc", "-b", "/etc/resolv.conf", "-b", "/etc/ssl/certs:/etc/ssl/certs", "-w", "/tmp", "/bin/sh", "-c", script)
            .redirectErrorStream(true)
        pb.environment()["PROOT_NO_SECCOMP"] = "1"
        if (libDir != null && libDir.isDirectory) {
            pb.environment()["LD_LIBRARY_PATH"] = libDir.absolutePath
        }
        val p = pb.start()
        val text = StringBuilder()
        val reader = Thread {
            p.inputStream.bufferedReader().forEachLine { line -> synchronized(text) { text.appendLine(line) } }
        }
        reader.isDaemon = true
        reader.start()
        val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) p.destroyForcibly()
        reader.join(3000)
        return (if (finished) p.exitValue() else -1) to synchronized(text) { text.toString() }
    }

    @Test
    fun 真实Alpine安装MariaDB并用生产预检与守护脚本完整拉起验证() {
        assumeTrue(System.getenv("WMB_RUN_DB_E2E") == "1")
        val rootfs = envOrNull("WMB_ALPINE_ROOTFS")!!
        val dst = File(File(rootfs).parentFile, "alpine-mariadb-e2e-copy").absolutePath
        val dstDir = File(dst)
        dstDir.deleteRecursively()
        val cp = ProcessBuilder("cp", "-a", rootfs, dst).redirectErrorStream(true).start()
        assertEquals(0, cp.waitFor())

        val proot = envOrNull("WMB_PROOT_BIN")!!
        val libDir = File(proot).parentFile?.parentFile?.let { File(it, "lib/x86_64-linux-gnu") }
        var daemonProc: Process? = null
        try {
            val (preCode, preOut) = runInRootfs(dst, ContainerServiceSpec.buildMariaPrecheckScript(), 30)
            assertEquals("未装库时预检应 exit 10：" + preOut, 10, preCode)
            assertTrue(preOut, preOut.contains("NEED_PKG:mariadb"))

            val (addCode, addOut) = runInRootfs(dst, "apk --no-progress --wait 30 add mariadb mariadb-client 2>&1", 240)
            assertEquals("mariadb 安装失败：" + addOut.takeLast(1500), 0, addCode)

            val (initCode, initOut) = runInRootfs(dst, ContainerServiceSpec.buildMariaPrecheckScript(), 120)
            assertEquals("初始化失败：" + initOut, 0, initCode)
            assertTrue("应输出 INIT_OK：" + initOut, initOut.contains("INIT_OK"))

            val daemonPb = ProcessBuilder(
                proot, "-r", dst, "-0", "-b", "/dev", "-b", "/proc", "-b", "/etc/resolv.conf", "-b", "/etc/ssl/certs:/etc/ssl/certs", "-w", "/tmp",
                "/bin/sh", "-c", ContainerServiceSpec.mariaDaemonCommand(),
            ).redirectErrorStream(true)
            daemonPb.environment()["PROOT_NO_SECCOMP"] = "1"
            if (libDir != null && libDir.isDirectory) {
                daemonPb.environment()["LD_LIBRARY_PATH"] = libDir.absolutePath
            }
            val proc = daemonPb.start()
            daemonProc = proc
            val daemonLog = StringBuilder()
            Thread {
                runCatching { proc.inputStream.bufferedReader().forEachLine { l -> synchronized(daemonLog) { daemonLog.appendLine(l) } } }
            }.apply { isDaemon = true; start() }

            var ready = false
            val deadline = System.currentTimeMillis() + 30_000L
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(1000)
                val (_, rOut) = runInRootfs(dst, ContainerServiceSpec.mariaReadyScript(), 15)
                if (ContainerServiceSpec.isReadyOutput(rOut)) { ready = true; break }
            }
            assertTrue("MariaDB 30秒内未 ping 就绪。守护进程日志：\n" + synchronized(daemonLog) { daemonLog.toString() }, ready)
            val (waitCode, waitOut) = runInRootfs(dst, ContainerServiceSpec.mariaWaitReadyScript(10), 15)
            assertEquals("单次会话 mariaWaitReadyScript 应退出码 0：" + waitOut, 0, waitCode)
            assertTrue("mariaWaitReadyScript 应输出 READY：" + waitOut, ContainerServiceSpec.isReadyOutput(waitOut))

            val (verCode, verOut) = runInRootfs(dst, ContainerServiceSpec.mariaVersionScript(), 20)
            assertEquals("版本查询失败：" + verOut, 0, verCode)
            assertTrue("版本输出应含 MariaDB：" + verOut, verOut.contains("MariaDB", ignoreCase = true))
            val (_, tcpOut) = runInRootfs(dst, "mariadb -h 127.0.0.1 -P 3306 -uroot -N -e 'SELECT 1;' 2>/dev/null", 20)
            assertTrue("TCP 空密码 root 应返回 1：" + tcpOut, tcpOut.trim().endsWith("1"))
            runInRootfs(dst, ContainerServiceSpec.markAuthReadyScript(), 15)
            val (_, againOut) = runInRootfs(dst, ContainerServiceSpec.buildMariaPrecheckScript(), 30)
            assertTrue("已运行时预检应返回 ALREADY_RUNNING：" + againOut, againOut.contains("ALREADY_RUNNING"))
            println("MARIADB_E2E_OK version=" + verOut.trim())
        } finally {
            runCatching { runInRootfs(dst, "mariadb-admin --socket=/run/mysqld/mysqld.sock shutdown >/dev/null 2>&1 || killall mariadbd >/dev/null 2>&1 || true", 20) }
            Thread.sleep(2000)
            runCatching { daemonProc?.destroyForcibly() }
            dstDir.deleteRecursively()
        }
    }
}
