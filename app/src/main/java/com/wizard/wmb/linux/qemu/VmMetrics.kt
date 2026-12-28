package com.wizard.wmb.linux.qemu

import org.json.JSONObject
import java.io.File

/** 最近一次成功启动的各阶段耗时（毫秒）。 */
data class VmBootTimings(
    val bootedAtMs: Long = 0L,
    val imagePrepareMs: Long = 0L,
    val dataDiskMs: Long = 0L,
    val workspaceMs: Long = 0L,
    val qemuSpawnMs: Long = 0L,
    val kernelBootMs: Long = 0L,
    val qmpConnectMs: Long = 0L,
    val agentHandshakeMs: Long = 0L,
    val dataLayoutMs: Long = 0L,
    val portRestoreMs: Long = 0L,
    val totalMs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("bootedAtMs", bootedAtMs)
        .put("imagePrepareMs", imagePrepareMs)
        .put("dataDiskMs", dataDiskMs)
        .put("workspaceMs", workspaceMs)
        .put("qemuSpawnMs", qemuSpawnMs)
        .put("kernelBootMs", kernelBootMs)
        .put("qmpConnectMs", qmpConnectMs)
        .put("agentHandshakeMs", agentHandshakeMs)
        .put("dataLayoutMs", dataLayoutMs)
        .put("portRestoreMs", portRestoreMs)
        .put("totalMs", totalMs)
}

/** 一次异常退出的诊断记录。 */
data class VmCrashInfo(
    val atMs: Long = 0L,
    val exitCode: Int = -1,
    val stateBefore: String = "",
    val uptimeMs: Long = 0L,
    val attempt: Int = 0,
    val restartDelayMs: Long? = null,
    val message: String = "",
    val detail: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("atMs", atMs)
        .put("exitCode", exitCode)
        .put("stateBefore", stateBefore)
        .put("uptimeMs", uptimeMs)
        .put("attempt", attempt)
        .put("restartDelayMs", restartDelayMs ?: JSONObject.NULL)
        .put("message", message)
        .put("detail", detail)

    companion object {
        fun fromJson(obj: JSONObject): VmCrashInfo = VmCrashInfo(
            atMs = obj.optLong("atMs", 0L),
            exitCode = obj.optInt("exitCode", -1),
            stateBefore = obj.optString("stateBefore"),
            uptimeMs = obj.optLong("uptimeMs", 0L),
            attempt = obj.optInt("attempt", 0),
            restartDelayMs = if (obj.has("restartDelayMs") && !obj.isNull("restartDelayMs")) obj.optLong("restartDelayMs") else null,
            message = obj.optString("message"),
            detail = obj.optString("detail"),
        )
    }
}

/** 宿主进程侧的采样结果。 */
data class HostProcessUsage(
    val rssBytes: Long? = null,
    val cpuPercent: Float? = null,
)

data class HostProcSample(
    val rssBytes: Long? = null,
    val cpuTicks: Long? = null,
)

/** 运行时指标快照：状态、宿主侧 QEMU 进程占用、guest 内存/磁盘、端口、心跳与重启信息。 */
data class VmRuntimeMetrics(
    val stateLabel: String = "",
    val pid: Int? = null,
    val hostRssBytes: Long? = null,
    val hostCpuPercent: Float? = null,
    val guestMemoryTotalBytes: Long? = null,
    val guestMemoryAvailableBytes: Long? = null,
    val guestDiskDataUsedBytes: Long? = null,
    val guestDiskDataTotalBytes: Long? = null,
    val guestUptimeMs: Long? = null,
    val portRuleCount: Int = 0,
    val activeSessionCount: Int = 0,
    val agentRttMs: Long? = null,
    val restartsInWindow: Int = 0,
    val lastBoot: VmBootTimings? = null,
    val lastCrash: VmCrashInfo? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("state", stateLabel)
        .put("pid", pid ?: JSONObject.NULL)
        .put("hostRssBytes", hostRssBytes ?: JSONObject.NULL)
        .put("hostCpuPercent", hostCpuPercent ?: JSONObject.NULL)
        .put("guestMemoryTotalBytes", guestMemoryTotalBytes ?: JSONObject.NULL)
        .put("guestMemoryAvailableBytes", guestMemoryAvailableBytes ?: JSONObject.NULL)
        .put("guestDiskDataUsedBytes", guestDiskDataUsedBytes ?: JSONObject.NULL)
        .put("guestDiskDataTotalBytes", guestDiskDataTotalBytes ?: JSONObject.NULL)
        .put("guestUptimeMs", guestUptimeMs ?: JSONObject.NULL)
        .put("portRuleCount", portRuleCount)
        .put("activeSessionCount", activeSessionCount)
        .put("agentRttMs", agentRttMs ?: JSONObject.NULL)
        .put("restartsInWindow", restartsInWindow)
        .put("lastBoot", lastBoot?.toJson() ?: JSONObject.NULL)
        .put("lastCrash", lastCrash?.toJson() ?: JSONObject.NULL)
}

/** `/proc/<pid>` 读取与解析：宿主只能读自己进程的 stat/statm，均按 100Hz tick 计算 CPU。 */
object HostProcMetrics {

    fun read(pid: Int): HostProcSample? {
        if (pid <= 0) return null
        val statm = runCatching { File("/proc/$pid/statm").readText() }.getOrNull()
        val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull()
        val rss = statm?.let { parseStatm(it) }
        val ticks = stat?.let { parseCpuTicks(it) }
        if (rss == null && ticks == null) return null
        return HostProcSample(rss, ticks)
    }

    fun parseStatm(text: String, pageSizeBytes: Long = 4096L): Long? {
        val parts = text.trim().split(Regex("\\s+"))
        val pages = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return pages * pageSizeBytes
    }

    fun parseCpuTicks(text: String): Long? {
        val close = text.lastIndexOf(')')
        if (close < 0 || close >= text.length - 1) return null
        val fields = text.substring(close + 1).trim().split(Regex("\\s+"))
        // ')' 之后从第 3 个字段（state）开始；utime 是第 14 字段、stime 是第 15 字段。
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
        return utime + stime
    }
}

/**
 * 采样宿主侧 QEMU 进程 RSS 与瞬时 CPU 占用。
 * CPU% 通过相邻两次采样的 tick 差除以时间差计算；首次采样只有 RSS。
 */
class HostProcessSampler(
    private val reader: (Int) -> HostProcSample? = { HostProcMetrics.read(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private var lastPid = 0
    private var lastTicks = 0L
    private var lastAtMs = 0L

    fun sample(pid: Int?): HostProcessUsage {
        if (pid == null || pid <= 0) return HostProcessUsage()
        val sample = runCatching { reader(pid) }.getOrNull() ?: return HostProcessUsage()
        val now = clock()
        var cpuPercent: Float? = null
        val ticks = sample.cpuTicks
        if (ticks != null && lastPid == pid && lastAtMs > 0L && now > lastAtMs && ticks >= lastTicks) {
            val deltaTicks = ticks - lastTicks
            // USER_HZ 固定 100：1 tick = 10ms CPU 时间；CPU% = deltaTicks / deltaMs * 1000 / 100 * 100？等价 deltaTicks*1000/deltaMs。
            cpuPercent = (deltaTicks * 1000f) / (now - lastAtMs).toFloat()
        }
        lastPid = pid
        lastTicks = ticks ?: 0L
        lastAtMs = now
        return HostProcessUsage(rssBytes = sample.rssBytes, cpuPercent = cpuPercent)
    }
}