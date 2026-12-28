package com.wizard.wmb.linux.qemu

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.wizard.wmb.linux.runtime.PortRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

data class QmpStatus(val running: Boolean, val status: String)

interface QmpClient {
    suspend fun connect(socket: File, timeoutMs: Long = 5_000)
    suspend fun queryStatus(): QmpStatus
    suspend fun setBalloon(bytes: Long)
    /** 在线通知 QEMU 调整块设备容量（供数据盘扩容后 guest 立即识别新容量） */
    suspend fun blockResize(device: String, sizeBytes: Long): Result<Unit> =
        Result.failure(UnsupportedOperationException("QMP 客户端不支持 block_resize"))
    suspend fun addHostForward(rule: PortRule): Result<Unit>
    suspend fun removeHostForward(rule: PortRule): Result<Unit>
    suspend fun pause(): Result<Unit> = Result.failure(UnsupportedOperationException("QMP 客户端不支持 pause"))
    suspend fun resume(): Result<Unit> = Result.failure(UnsupportedOperationException("QMP 客户端不支持 resume"))
    suspend fun quit()
    suspend fun close()
}

/**
 * Android 本地 socket 上的 QMP 客户端。
 *
 * 所有命令串行执行并带超时；QMP JSON 在内部解析，不把原始字符串泄露给 UI。
 */
class AndroidQmpClient : QmpClient {
    private val mutex = Mutex()
    private var socket: LocalSocket? = null
    private var reader: BufferedReader? = null
    private var output: java.io.OutputStream? = null

    override suspend fun connect(socket: File, timeoutMs: Long) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                closeLocked()
                val deadline = System.currentTimeMillis() + timeoutMs
                var last: Throwable? = null
                while (System.currentTimeMillis() < deadline) {
                    val candidate = LocalSocket()
                    try {
                        candidate.connect(
                            LocalSocketAddress(socket.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM),
                        )
                        candidate.soTimeout = DEFAULT_COMMAND_TIMEOUT_MS.toInt()
                        val buffered = BufferedReader(InputStreamReader(candidate.inputStream, Charsets.UTF_8))
                        val greeting = buffered.readLine()
                            ?: throw IllegalStateException("QMP 连接未收到 greeting")
                        if (!greeting.contains("\"QMP\"")) {
                            throw IllegalStateException("QMP greeting 格式异常：$greeting")
                        }
                        this@AndroidQmpClient.socket = candidate
                        this@AndroidQmpClient.reader = buffered
                        this@AndroidQmpClient.output = candidate.outputStream
                        last = null
                        break
                    } catch (t: Throwable) {
                        last = t
                        runCatching { candidate.close() }
                        Thread.sleep(150)
                    }
                }
                if (this@AndroidQmpClient.socket == null) {
                    throw IllegalStateException("连接 QMP socket 失败：${last?.message}", last)
                }
                // 建连后必须先用 qmp_capabilities 进入命令模式
                executeLocked("qmp_capabilities", null)
                Unit
            }
        }
    }

    override suspend fun queryStatus(): QmpStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            val ret = executeLocked("query-status", JSONObject()) as? JSONObject
                ?: throw IllegalStateException("query-status 返回格式异常")
            QmpStatus(
                running = ret.optBoolean("running", false),
                status = ret.optString("status", "unknown"),
            )
        }
    }

    override suspend fun setBalloon(bytes: Long) = withContext(Dispatchers.IO) {
        require(bytes >= 0) { "balloon 目标不能为负数" }
        mutex.withLock {
            executeLocked("balloon", JSONObject().put("value", bytes))
            Unit
        }
    }

    override suspend fun blockResize(device: String, sizeBytes: Long): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(device.isNotBlank()) { "块设备名不能为空" }
            require(sizeBytes > 0) { "块设备容量必须大于 0" }
            mutex.withLock {
                executeLocked(
                    "block_resize",
                    JSONObject().put("device", device).put("size", sizeBytes),
                )
            }
            Unit
        }
    }

    override suspend fun addHostForward(rule: PortRule): Result<Unit> = withContext(Dispatchers.IO) {
        if (rule.hostAddr != "127.0.0.1") {
            return@withContext Result.failure(IllegalArgumentException("端口转发只允许绑定 127.0.0.1"))
        }
        runCatching {
            mutex.withLock {
                val result = hmpLocked(
                    "hostfwd_add net0 ${rule.proto}:${rule.hostAddr}:${rule.hostPort}-:${rule.guestPort}",
                )
                if (looksLikeFailure(result)) {
                    throw IllegalStateException("hostfwd_add 失败：$result")
                }
            }
        }
    }

    override suspend fun removeHostForward(rule: PortRule): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val result = hmpLocked("hostfwd_remove net0 ${rule.proto}:${rule.hostAddr}:${rule.hostPort}")
                if (looksLikeFailure(result)) {
                    throw IllegalStateException("hostfwd_remove 失败：$result")
                }
            }
        }
    }

    override suspend fun pause(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { mutex.withLock { executeLocked("stop", JSONObject()) } }.map { Unit }
    }

    override suspend fun resume(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { mutex.withLock { executeLocked("cont", JSONObject()) } }.map { Unit }
    }

    override suspend fun quit() = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching { executeLocked("quit", null) }
            Unit
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        mutex.withLock { closeLocked() }
    }

    private fun executeLocked(execute: String, arguments: JSONObject?): Any? {
        val out = output ?: throw IllegalStateException("QMP 未连接")
        val request = JSONObject().put("execute", execute)
        if (arguments != null) request.put("arguments", arguments)
        out.write((request.toString() + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
        val deadline = System.currentTimeMillis() + DEFAULT_COMMAND_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val line = reader?.readLine() ?: throw IllegalStateException("QMP 连接已关闭")
            val obj = JSONObject(line)
            if (obj.has("event")) continue
            if (obj.has("error")) {
                throw IllegalStateException("QMP $execute 失败：${obj.get("error")}")
            }
            return obj.opt("return")
        }
        throw IllegalStateException("QMP $execute 超时")
    }

    private fun hmpLocked(commandLine: String): String {
        val ret = executeLocked(
            "human-monitor-command",
            JSONObject().put("command-line", commandLine),
        )
        return when (ret) {
            null, JSONObject.NULL -> ""
            is String -> ret
            is JSONObject -> ret.optString("value", ret.toString())
            else -> ret.toString()
        }
    }

    private fun looksLikeFailure(result: String): Boolean {
        val text = result.lowercase()
        return text.contains("failed") || text.contains("error") || text.contains("invalid") ||
            text.contains("not found") || text.contains("could not")
    }

    private fun closeLocked() {
        runCatching { reader?.close() }
        runCatching { socket?.close() }
        reader = null
        output = null
        socket = null
    }

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MS = 10_000L
    }
}