package com.wizard.wmb.linux

import com.wizard.wmb.linux.runtime.LinuxRuntimeHost
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 记忆库 PostgreSQL 的常驻运行时。
 *
 * 旧实现在每条记忆 SQL 前后都用 pg_ctl 冷启动、关库：在 proot 下每次都要付出数秒到数十秒的启动成本，
 * 真机繁忙时直接撞 60 秒超时（表现为「记忆库操作失败：退出码 -1」）。
 * 这里改成：
 * - 第一次查询失败（连接不上）时，用一条长会话前台拉起 PostgreSQL 并等待 pg_isready；
 * - 之后的读写只执行一条 psql，连接复用同一个常驻进程；
 * - 连接异常（进程被系统回收、会话退出）时自动重启一次并重试；
 * - 空闲超过 [IDLE_STOP_MS] 自动结束常驻会话，避免一直占用内存与唤醒资源；
 * - 启动/重试全部在互斥锁内串行，防止并发请求重复拉起多个实例。
 *
 * 常驻进程作为普通容器用户运行（postgres 拒绝 root 身份），数据仍在 rootfs 的
 * /var/lib/wizard/pgdata，仅监听 /tmp 下的本机 Unix socket。
 */
internal class MemoryDbRuntime(private val linux: LinuxRuntimeHost) {

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var session: LinuxSession? = null

    private var idleJob: Job? = null

    @Volatile
    private var lastUsedAt: Long = 0L

    /**
     * 执行一条记忆库 SQL。
     *
     * 首次失败且疑似数据库未运行时自动拉起常驻服务并重试一次；其余 SQL 错误原样返回。
     */
    suspend fun query(sqlText: String, tupleOnly: Boolean, timeoutMs: Long): RunResult {
        val first = runPsql(sqlText, tupleOnly, timeoutMs)
        if (first.exitCode == 0 || !looksDisconnected(first.output)) {
            if (first.exitCode == 0) touch()
            return first
        }
        WizardLogger.i("MemoryDb", "记忆库连接不可用，准备拉起常驻 PostgreSQL：" + first.output.trim().take(180))
        val error = ensureServerRunning()
        if (error != null) {
            return RunResult("记忆库启动失败：" + error, 1)
        }
        val retry = runPsql(sqlText, tupleOnly, timeoutMs)
        if (retry.exitCode == 0) touch()
        return retry
    }

    /** 空闲时提前回收常驻会话；应用服务销毁时由服务侧统一关闭 */
    fun stopNow() {
        idleJob?.cancel()
        idleJob = null
        val current = session
        session = null
        if (current != null) runCatching { current.close() }
    }

    private suspend fun runPsql(sqlText: String, tupleOnly: Boolean, timeoutMs: Long): RunResult =
        linux.runUnprivileged(MemoryDbProvision.psqlQueryScript(sqlText, tupleOnly), timeoutMs)

    /** 确保常驻 PostgreSQL 已启动且可连接；返回 null 表示成功，否则返回失败原因 */
    private suspend fun ensureServerRunning(): String? {
        var reason: String? = null
        val ok = withTimeoutOrNull(START_TIMEOUT_MS) {
            mutex.withLock {
                if (session != null && probeAlive()) {
                    scheduleIdleStopLocked()
                    return@withLock true
                }
                stopSessionLocked()
                if (!startSessionLocked()) {
                    reason = "无法打开容器会话（隔离服务不可用或环境未就绪）"
                    return@withLock false
                }
                if (waitReady()) {
                    scheduleIdleStopLocked()
                    return@withLock true
                }
                val logTail = serverLogTail()
                reason = "常驻进程未在 " + (START_READY_TIMEOUT_MS / 1000) + " 秒内就绪" +
                    if (logTail.isBlank()) "" else "：" + logTail
                stopSessionLocked()
                false
            }
        }
        return when {
            ok == true -> null
            reason != null -> reason
            else -> "启动记忆库超时（" + (START_TIMEOUT_MS / 1000) + " 秒）"
        }
    }

    private suspend fun probeAlive(): Boolean {
        val current = session ?: return false
        if (current.isFinished()) return false
        return runCatching {
            linux.runUnprivileged(MemoryDbProvision.pingServerScript(), PING_TIMEOUT_MS).exitCode == 0
        }.getOrDefault(false)
    }

    private suspend fun startSessionLocked(): Boolean {
        val started = linux.openCommand(
            command = MemoryDbProvision.memoryServerCommand(),
            capture = false,
            fakeRoot = false,
        )
        session = started
        return started != null
    }

    private suspend fun waitReady(): Boolean {
        val deadline = System.currentTimeMillis() + START_READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val current = session
            if (current == null || current.isFinished()) return false
            val ping = runCatching {
                linux.runUnprivileged(MemoryDbProvision.pingServerScript(), PING_TIMEOUT_MS)
            }.getOrNull()
            if (ping?.exitCode == 0) return true
            delay(READY_POLL_INTERVAL_MS)
        }
        return false
    }

    private suspend fun serverLogTail(): String = runCatching {
        linux.runUnprivileged("tail -n 20 /var/lib/wizard/postgres.log 2>/dev/null || true", PING_TIMEOUT_MS)
            .output.trim().take(600)
    }.getOrDefault("")

    private fun stopSessionLocked() {
        idleJob?.cancel()
        idleJob = null
        val current = session
        session = null
        if (current != null) runCatching { current.close() }
    }

    /** 记录最近使用时间并重置空闲回收定时器（调用时已确保常驻会话在运行） */
    private suspend fun touch() {
        lastUsedAt = System.currentTimeMillis()
        mutex.withLock {
            if (session != null) scheduleIdleStopLocked()
        }
    }

    private fun scheduleIdleStopLocked() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_STOP_MS)
            mutex.withLock {
                val current = session
                if (current != null && System.currentTimeMillis() - lastUsedAt >= IDLE_STOP_MS - 500L) {
                    WizardLogger.i("MemoryDb", "记忆库空闲 " + (IDLE_STOP_MS / 1000) + " 秒，停止常驻 PostgreSQL 会话")
                    stopSessionLocked()
                }
            }
        }
    }

    /** 判断 psql 失败输出是否属于「数据库没在跑/连接断开」这类可通过重启恢复的错误 */
    private fun looksDisconnected(output: String): Boolean =
        disconnectMarkers.any { output.contains(it, ignoreCase = true) }

    private companion object {
        const val START_TIMEOUT_MS = 45_000L
        const val START_READY_TIMEOUT_MS = 25_000L
        const val PING_TIMEOUT_MS = 8_000L
        const val READY_POLL_INTERVAL_MS = 300L
        const val IDLE_STOP_MS = 120_000L

        val disconnectMarkers = listOf(
            "could not connect to server",
            "connection refused",
            "connection to server on socket",
            "could not send startup packet",
            "server closed the connection unexpectedly",
            "the database system is starting up",
            "the database system is shutting down",
            "terminating connection due to administrator command",
            "no connection to the server",
        )
    }
}