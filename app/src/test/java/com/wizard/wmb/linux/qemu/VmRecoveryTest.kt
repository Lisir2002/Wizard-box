package com.wizard.wmb.linux.qemu

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.zip.ZipFile

class VmRecoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun vmPaths(root: File): VmPaths {
        val rootDir = File(root, "linux-vm")
        return VmPaths(
            rootDir = rootDir,
            imagesDir = File(rootDir, "images"),
            disksDir = File(rootDir, "disks"),
            backupsDir = File(rootDir, "backups"),
            runDir = File(rootDir, "run"),
            logsDir = File(rootDir, "logs"),
            systemDisk = File(File(rootDir, "disks"), "system.ext4"),
            dataDisk = File(File(rootDir, "disks"), "data.ext4"),
        )
    }

    private fun b64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray())

    // ---------- job.attach 续传计划 ----------

    @Test
    fun `planStream replays whole tail for fresh attach without gap`() {
        val plan = JobAttachPlanner.planStream("abcdefgh".toByteArray(), startSeq = 10, consumed = 0, gapHint = false)
        assertEquals("abcdefgh", String(plan.replay))
        assertEquals(0L, plan.gapBytes)
        assertEquals(18L, plan.consumedAfter)
    }

    @Test
    fun `planStream trims already consumed prefix without duplicates`() {
        val plan = JobAttachPlanner.planStream("abcdefgh".toByteArray(), startSeq = 10, consumed = 13, gapHint = false)
        assertEquals("defgh", String(plan.replay))
        assertEquals(0L, plan.gapBytes)
        assertEquals(13L, plan.consumedBefore)
        assertEquals(18L, plan.consumedAfter)
    }

    @Test
    fun `planStream reports gap when buffer no longer covers consumed position`() {
        val plan = JobAttachPlanner.planStream("abcdefgh".toByteArray(), startSeq = 100, consumed = 40, gapHint = true)
        assertEquals("abcdefgh", String(plan.replay))
        assertEquals(60L, plan.gapBytes)
        assertEquals(108L, plan.consumedAfter)
    }

    @Test
    fun `planStream handles consumed at or past tail end`() {
        val atEnd = JobAttachPlanner.planStream("abc".toByteArray(), startSeq = 5, consumed = 8, gapHint = false)
        assertEquals(0, atEnd.replay.size)
        assertEquals(0L, atEnd.gapBytes)
        assertEquals(8L, atEnd.consumedAfter)

        val pastEnd = JobAttachPlanner.planStream("abc".toByteArray(), startSeq = 5, consumed = 20, gapHint = false)
        assertEquals(0, pastEnd.replay.size)
        assertEquals(20L, pastEnd.consumedAfter)
    }

    @Test
    fun `gateChunk drops duplicates trims overlap and reports gaps`() {
        val duplicate = JobAttachPlanner.gateChunk(consumed = 10, seq = 2, bytes = "1234".toByteArray())
        assertNull(duplicate)

        val overlap = JobAttachPlanner.gateChunk(consumed = 10, seq = 8, bytes = "ijklmn".toByteArray())!!
        assertEquals("klmn", String(overlap.bytes))
        assertEquals(0L, overlap.gapBytes)
        assertEquals(14L, overlap.consumedAfter)

        val gap = JobAttachPlanner.gateChunk(consumed = 10, seq = 15, bytes = "pq".toByteArray())!!
        assertEquals("pq", String(gap.bytes))
        assertEquals(5L, gap.gapBytes)
        assertEquals(17L, gap.consumedAfter)

        val legacy = JobAttachPlanner.gateChunk(consumed = 4, seq = -1, bytes = "ab".toByteArray())!!
        assertEquals("ab", String(legacy.bytes))
        assertEquals(6L, legacy.consumedAfter)
    }

    @Test
    fun `plan parses attach response streams tail and gap`() {
        val response = JSONObject()
            .put("job", JSONObject().put("jobId", "job-7").put("pid", 321).put("tty", true).put("state", "RUNNING"))
            .put("stdinStreamId", 11).put("stdoutStreamId", 12).put("stderrStreamId", 13)
            .put("stdoutTailBase64", b64("hello world"))
            .put("stdoutStartSeq", 5)
            .put("stdoutGap", false)
            .put("stderrTailBase64", b64("err"))
            .put("stderrStartSeq", 100)
            .put("stderrGap", true)
        val plan = JobAttachPlanner.plan(response, lastStdoutSeq = 8, lastStderrSeq = 20)
        assertEquals("job-7", plan.jobId)
        assertEquals(321, plan.pid)
        assertTrue(plan.tty)
        assertEquals("RUNNING", plan.state)
        assertNull(plan.exitCode)
        assertEquals(11, plan.stdinStreamId)
        assertEquals(12, plan.stdoutStreamId)
        assertEquals(13, plan.stderrStreamId)
        assertEquals("lo world", String(plan.stdout.replay))
        assertEquals(0L, plan.stdout.gapBytes)
        assertEquals("err", String(plan.stderr.replay))
        assertEquals(80L, plan.stderr.gapBytes)
    }

    @Test
    fun `plan collapses stderr stream onto stdout when guest shares pty`() {
        val response = JSONObject()
            .put("job", JSONObject().put("jobId", "job-9").put("pid", 1).put("tty", true).put("state", "EXITED").put("exitCode", 0))
            .put("stdinStreamId", 1).put("stdoutStreamId", 2).put("stderrStreamId", 2)
        val plan = JobAttachPlanner.plan(response, 0L, 0L)
        assertEquals(0, plan.stderrStreamId)
        assertEquals(0, plan.exitCode)
        assertEquals("EXITED", plan.state)
    }

    // ---------- 异常退出自动重启策略 ----------

    @Test
    fun `restart policy allows three attempts with exponential backoff in window`() {
        val policy = VmRestartPolicy()
        val t = 1_000_000L
        assertEquals(2_000L, policy.nextRestartDelayMs(t))
        assertEquals(4_000L, policy.nextRestartDelayMs(t + 1_000))
        assertEquals(8_000L, policy.nextRestartDelayMs(t + 2_000))
        assertNull(policy.nextRestartDelayMs(t + 3_000))
        assertEquals(3, policy.attemptsInWindow(t + 3_000))
    }

    @Test
    fun `restart policy expires old attempts outside sliding window`() {
        val policy = VmRestartPolicy(windowMs = 10_000L, baseDelayMs = 1_000L, maxDelayMs = 4_000L)
        val t = 100_000L
        assertEquals(1_000L, policy.nextRestartDelayMs(t))
        assertEquals(2_000L, policy.nextRestartDelayMs(t + 1_000))
        assertEquals(4_000L, policy.nextRestartDelayMs(t + 2_000))
        assertNull(policy.nextRestartDelayMs(t + 3_000))
        // 三次旧尝试全部滑出 10 秒窗口后，退避重新从第一档开始
        assertEquals(1_000L, policy.nextRestartDelayMs(t + 12_001))
        assertEquals(1, policy.attemptsInWindow(t + 12_001))
    }

    @Test
    fun `restart policy reset clears attempts and backoff caps at max`() {
        val policy = VmRestartPolicy(maxRestarts = 5, baseDelayMs = 10_000L, maxDelayMs = 25_000L)
        val t = 50_000L
        assertEquals(10_000L, policy.nextRestartDelayMs(t))
        assertEquals(20_000L, policy.nextRestartDelayMs(t + 1))
        assertEquals(25_000L, policy.nextRestartDelayMs(t + 2))
        assertEquals(25_000L, policy.nextRestartDelayMs(t + 3))
        policy.reset()
        assertEquals(0, policy.attemptsInWindow(t + 4))
        assertEquals(10_000L, policy.nextRestartDelayMs(t + 5))
    }

    // ---------- /proc 指标解析与采样 ----------

    @Test
    fun `parse statm and stat cpu ticks`() {
        assertEquals(25L * 4096L, HostProcMetrics.parseStatm("100 25 10 2 0 30 0"))
        assertNull(HostProcMetrics.parseStatm("garbage"))
        val stat = "1234 (libqemu-system-aarch64) S 1 2 3 4 5 6 7 8 9 10 100 50 0 0 20 0 1 0 1000 0"
        assertEquals(150L, HostProcMetrics.parseCpuTicks(stat))
        assertNull(HostProcMetrics.parseCpuTicks("no parenthesis"))
    }

    @Test
    fun `host process sampler computes cpu percent from tick delta`() {
        var now = 10_000L
        var ticks = 100L
        val sampler = HostProcessSampler(
            reader = { HostProcSample(rssBytes = 2048L, cpuTicks = ticks) },
            clock = { now },
        )
        val first = sampler.sample(42)
        assertEquals(2048L, first.rssBytes)
        assertNull(first.cpuPercent)

        ticks = 110L
        now = 10_500L
        val second = sampler.sample(42)
        // 10 ticks / 500ms = 20%
        assertNotNull(second.cpuPercent)
        assertEquals(20f, second.cpuPercent!!, 0.01f)

        val none = sampler.sample(null)
        assertNull(none.rssBytes)
        assertNull(none.cpuPercent)
    }

    // ---------- 崩溃记录与诊断导出 ----------

    @Test
    fun `diagnostics records crashes newest first and exports zip`() = runBlocking {
        val root = tmp.newFolder("diag")
        val paths = vmPaths(root).also {
            it.logsDir.mkdirs()
            it.diagnosticsDir.mkdirs()
        }
        File(paths.logsDir, "qemu.log").writeText("line1\nline2\n")
        File(paths.logsDir, "launch.txt").writeText("/libqemu-system-aarch64.so -machine virt\n")
        val diagnostics = VmDiagnostics(paths)

        val first = VmCrashInfo(
            atMs = 1000L,
            exitCode = 139,
            stateBefore = "Ready",
            uptimeMs = 5000L,
            attempt = 1,
            restartDelayMs = 2000L,
            message = "QEMU 进程异常退出（exit=139）",
            detail = "segfault",
        )
        val second = first.copy(atMs = 2000L, exitCode = 1, attempt = 2)
        assertTrue(diagnostics.recordCrash(first))
        assertTrue(diagnostics.recordCrash(second))

        val crashes = diagnostics.recentCrashes(10)
        assertEquals(2, crashes.size)
        assertEquals(2000L, crashes[0].atMs)
        assertEquals(1, crashes[0].exitCode)
        assertEquals(1000L, crashes[1].atMs)

        val exported = diagnostics.exportDiagnostics(
            JSONObject().put("state", "Ready").put("restartsInWindow", 2),
        ).getOrThrow()
        assertTrue(exported.isFile)
        assertTrue(exported.name.endsWith(".zip"))
        ZipFile(exported).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            assertTrue(names.contains("summary.json"))
            assertTrue(names.contains("crashes.jsonl"))
            assertTrue(names.contains("logs/qemu.log"))
            assertTrue(names.contains("logs/launch.txt"))
            val summary = JSONObject(zip.getInputStream(zip.getEntry("summary.json")).readBytes().toString(Charsets.UTF_8))
            assertEquals("Ready", summary.getString("state"))
            assertEquals(2, summary.getInt("restartsInWindow"))
            val lines = zip.getInputStream(zip.getEntry("crashes.jsonl")).readBytes().toString(Charsets.UTF_8).trim().lines()
            assertEquals(2, lines.size)
        }
    }

    @Test
    fun `runtime metrics json includes nullable and nested fields`() {
        val metrics = VmRuntimeMetrics(
            stateLabel = "运行中",
            pid = 4321,
            hostRssBytes = 1024L,
            hostCpuPercent = 12.5f,
            agentRttMs = 8L,
            restartsInWindow = 1,
            lastBoot = VmBootTimings(bootedAtMs = 100L, totalMs = 900L, kernelBootMs = 600L),
            lastCrash = VmCrashInfo(atMs = 50L, exitCode = 137, stateBefore = "Ready", attempt = 1),
        )
        val json = metrics.toJson()
        assertEquals("运行中", json.getString("state"))
        assertEquals(4321, json.getInt("pid"))
        assertEquals(8L, json.getLong("agentRttMs"))
        assertEquals(900L, json.getJSONObject("lastBoot").getLong("totalMs"))
        assertEquals(137, json.getJSONObject("lastCrash").getInt("exitCode"))
        assertFalse(json.has("unknown"))
    }
}