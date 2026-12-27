package com.wizard.wmb.linux

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull

/** 会话里发生的事 */
sealed interface LinuxEvent {
    /** 有一段输出 */
    data class Output(val bytes: ByteArray) : LinuxEvent

    /** 程序退出了 */
    data class Exit(val code: Int) : LinuxEvent

    /** 出问题了 */
    data class Failure(val message: String) : LinuxEvent
}

/**
 * 环境里的一个会话。
 *
 * 终端页与命令执行共用这一套：写入走 stdin，输出从事件流里读，
 * 结束时带上退出码。
 *
 * 输出缓冲全部有上限：供命令执行取回的文本最多攒 [MAX_CAPTURE_CHARS] 个字符，
 * 事件通道容量有限，消费端跟不上时丢弃最早的一条输出，
 * 避免一次大输出把主进程内存撑爆。
 */
class LinuxSession internal constructor(
    val id: String,
    private val transport: SessionTransport,
    /** 这个会话跑在哪里：隔离进程还是宿主进程 */
    val mode: String = MODE_ISOLATED,
    /** 是否把输出同时攒成一份文本，供 waitFor 取回 */
    private val capture: Boolean = true,
) {

    /*
     * 事件放进有界通道而不是 SharedFlow：
     * 会话刚开时 shell 的启动输出就在路上，订阅者还没来得及收集，
     * 共享流没订阅时会直接丢掉这些事件，终端就会停在空屏。
     */
    private val eventChannel = Channel<LinuxEvent>(EVENT_BUFFER_CAPACITY)
    val events: Flow<LinuxEvent> = eventChannel.receiveAsFlow()

    private val finished = CompletableDeferred<Int>()
    private val collected = StringBuilder()
    private var pendingUtf8 = ByteArray(0)
    private var truncated = false

    /** 会话是否已经结束（正常退出、启动失败或已被关闭收尾） */
    fun isFinished(): Boolean = finished.isCompleted

    /** 往会话里写一段输入 */
    fun write(data: ByteArray) {
        transport.write(id, data)
    }

    /** 改终端尺寸 */
    fun resize(cols: Int, rows: Int) {
        transport.resize(id, cols, rows)
    }

    /** 关掉会话 */
    fun close() {
        eventChannel.close()
        transport.close(id)
    }

    /** 内部：把服务推来的事件分发出去 */
    internal fun deliver(event: LinuxEvent) {
        when (event) {
            is LinuxEvent.Output -> {
                if (capture) appendBounded(event.bytes)
                enqueue(event)
            }

            is LinuxEvent.Exit -> {
                finished.complete(event.code)
                eventChannel.trySend(event)
                eventChannel.close()
            }

            is LinuxEvent.Failure -> {
                // 启动失败等错误没有标准输出，把原因写进捕获文本，避免只显示“未捕获到输出”
                if (capture && event.message.isNotBlank()) {
                    synchronized(collected) {
                        if (collected.isEmpty()) collected.append(event.message)
                    }
                }
                finished.complete(-1)
                eventChannel.trySend(event)
                eventChannel.close()
            }
        }
    }

    /**
     * 攒取回文本时只保留前面的内容，超出上限后写一句省略提示。
     * 多字节 UTF-8 字符若被分块拆开，先暂存未凑齐的字节到下一块再解码，避免中文变 U+FFFD。
     */
    private fun appendBounded(bytes: ByteArray) {
        synchronized(collected) {
            if (truncated) return
            val merged = if (pendingUtf8.isEmpty()) bytes else pendingUtf8 + bytes
            val completeLen = completeUtf8PrefixLength(merged)
            pendingUtf8 = if (completeLen < merged.size) merged.copyOfRange(completeLen, merged.size) else ByteArray(0)
            if (completeLen <= 0) return
            val text = String(merged, 0, completeLen, Charsets.UTF_8)
            val remaining = MAX_CAPTURE_CHARS - collected.length
            if (text.length <= remaining) {
                collected.append(text)
            } else {
                if (remaining > 0) collected.append(text, 0, remaining)
                collected.append(TRUNCATED_NOTICE)
                truncated = true
            }
        }
    }

    /** 计算不以半截 UTF-8 多字节序列结尾的完整前缀字节数（末尾最多暂存 3 字节） */
    private fun completeUtf8PrefixLength(buf: ByteArray): Int {
        var i = buf.size - 1
        var cont = 0
        while (i >= 0 && cont < 4) {
            val b = buf[i].toInt() and 0xFF
            if ((b and 0xC0) == 0x80) {
                cont++
                i--
                continue
            }
            val expected = when {
                (b and 0x80) == 0 -> 1
                (b and 0xE0) == 0xC0 -> 2
                (b and 0xF0) == 0xE0 -> 3
                (b and 0xF8) == 0xF0 -> 4
                else -> 1
            }
            return if (expected > 1 && cont + 1 < expected) i else buf.size
        }
        return buf.size
    }

    /** 放事件：通道满了就丢掉最旧的一条，保证写入方永远不被卡住 */
    private fun enqueue(event: LinuxEvent) {
        if (eventChannel.trySend(event).isSuccess) return
        eventChannel.tryReceive()
        eventChannel.trySend(event)
    }

    /**
     * 等这次执行结束并收下输出。
     *
     * 超时按失败处理：把会话关掉，避免命令赖着不走。
     */
    suspend fun waitFor(timeoutMs: Long): RunResult {
        val code = withTimeoutOrNull(timeoutMs) { finished.await() }
        if (code == null) {
            transport.close(id)
        }
        val (text, cut) = synchronized(collected) { collected.toString() to truncated }
        return RunResult(text, code ?: -1, cut)
    }

    companion object {
        /** 跑在隔离进程里的会话 */
        const val MODE_ISOLATED = "isolated"

        /** 退回宿主进程执行的会话 */
        const val MODE_LOCAL = "local"

        /** 单次命令输出最多攒多少字符，供工具结果截断使用 */
        const val MAX_CAPTURE_CHARS = 64 * 1024

        /** 事件通道容量：按 8KB 读块估算最多缓存的输出量 */
        private const val EVENT_BUFFER_CAPACITY = 256

        private const val TRUNCATED_NOTICE = "\n…（输出过长，后续内容已省略）\n"
    }
}