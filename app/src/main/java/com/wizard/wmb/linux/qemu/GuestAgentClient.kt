package com.wizard.wmb.linux.qemu

import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

sealed interface WagStreamFrame {
    data class Data(val bytes: ByteArray, val seq: Long = 0L) : WagStreamFrame
    data object End : WagStreamFrame
    data class Error(val message: String) : WagStreamFrame
}

/** 流结束时仍有因背压被丢弃的尾部数据字节；由 collector 转成 OutputGap 提示。 */
class WagStreamTailGap(val bytes: Long) : RuntimeException("stream tail dropped $bytes bytes")

/**
 * 单条输出流的有界收件箱：满时丢弃新的 Data 帧并记录丢弃字节，后续帧的 seq 跳变会自然产生
 * OutputGap；End/Error 总是关闭通道，保证消费者不会永久等待。上限约 128×64KB=8MB/流。
 */
class WagStreamInbox(maxFrames: Int = DEFAULT_MAX_FRAMES) {
    private val channel = Channel<WagStreamFrame>(maxFrames.coerceAtLeast(8))
    val frames: Flow<WagStreamFrame> = channel.receiveAsFlow()

    @Volatile var droppedFrames: Long = 0L
        private set
    @Volatile var droppedBytes: Long = 0L
        private set

    // 自上一次成功入队的 Data 之后丢弃的尾部字节数；若后续没有新的 Data，
    // End 时通过 close(cause) 交给 collector 生成 OutputGap，避免静默丢失尾部输出。
    private var pendingTailDroppedBytes: Long = 0L

    internal fun offer(frame: WagStreamFrame) {
        if (channel.isClosedForSend) return
        when (frame) {
            is WagStreamFrame.Data -> {
                if (channel.trySend(frame).isSuccess) {
                    pendingTailDroppedBytes = 0L
                } else {
                    droppedFrames++
                    droppedBytes += frame.bytes.size
                    pendingTailDroppedBytes += frame.bytes.size
                }
            }
            WagStreamFrame.End, is WagStreamFrame.Error -> {
                val tail = pendingTailDroppedBytes
                pendingTailDroppedBytes = 0L
                if (tail > 0) {
                    channel.close(WagStreamTailGap(tail))
                } else {
                    channel.trySend(frame)
                    channel.close()
                }
            }
        }
    }

    internal fun fail(message: String) {
        if (!channel.isClosedForSend) {
            val tail = pendingTailDroppedBytes
            pendingTailDroppedBytes = 0L
            if (tail > 0) {
                channel.close(WagStreamTailGap(tail))
            } else {
                channel.trySend(WagStreamFrame.Error(message))
                channel.close()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_FRAMES = 128
    }
}

/**
 * WAG1 Guest Agent 正式客户端。
 *
 * 单 socket 多路复用：控制请求按 requestId 关联；STREAM_DATA / STREAM_END 按 streamId 进入
 * 有界收件箱，消费过慢时丢帧并靠 seq 跳变产生 OutputGap，避免内存无限增长；
 * EVENT 进入 SharedFlow 供运行时监听。
 */
class GuestAgentClient {
    private var socket: LocalSocket? = null
    private var input: DataInputStream? = null
    private var output: java.io.OutputStream? = null
    private val writeLock = Any()
    private val requestSeq = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    private val pongWaiters = ConcurrentHashMap<Int, CompletableDeferred<String>>()
    private val streams = ConcurrentHashMap<Int, WagStreamInbox>()
    private val streamSeq = ConcurrentHashMap<Int, AtomicInteger>()

    @Volatile
    private var connected = false

    @Volatile
    private var closed = false

    /** 连接代际：每次 connect/close 递增，旧 readerLoop 不得影响新连接的 pending/streams。 */
    @Volatile
    private var generation = 0

    @Volatile
    var peerInfo: JSONObject? = null
        private set

    private val _events = MutableSharedFlow<JSONObject>(extraBufferCapacity = 64)
    val events: SharedFlow<JSONObject> = _events

    val isConnected: Boolean get() = connected && socket?.isConnected == true

    suspend fun connect(
        agentSocket: File,
        timeoutMs: Long = 10_000,
        helloTimeoutMs: Long = 10_000,
    ): JSONObject = withContext(Dispatchers.IO) {
        close()
        closed = false
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: Throwable? = null
        var candidate: LocalSocket? = null
        while (System.currentTimeMillis() < deadline) {
            val s = LocalSocket()
            try {
                s.connect(LocalSocketAddress(agentSocket.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                candidate = s
                last = null
                break
            } catch (t: Throwable) {
                last = t
                runCatching { s.close() }
                Thread.sleep(150)
            }
        }
        val connectedSocket = candidate
            ?: throw IllegalStateException("连接 Guest Agent socket 失败：${last?.message}", last)
        val inStream = DataInputStream(connectedSocket.inputStream)
        socket = connectedSocket
        input = inStream
        output = connectedSocket.outputStream
        connected = true
        val gen = generation + 1
        generation = gen
        Thread({ readerLoop(gen, inStream) }, "wmb-agent-reader").start()

        // 先做 WAG1 HELLO 帧握手，再调用 agent.hello 取详细能力
        val helloId = requestSeq.getAndIncrement()
        val helloDeferred = CompletableDeferred<JSONObject>()
        pending[helloId] = helloDeferred
        sendFrame(
            GuestAgentProtocol.TYPE_HELLO,
            helloId,
            JSONObject().put("protocol", GuestAgentProtocol.PROTOCOL_VERSION)
                .put("clientVersion", GuestAgentProtocol.CLIENT_VERSION)
                .toString().toByteArray(Charsets.UTF_8),
        )
        withTimeout(helloTimeoutMs) { helloDeferred.await() }
        val info = request(
            GuestAgentProtocol.METHOD_AGENT_HELLO,
            JSONObject().put("protocol", GuestAgentProtocol.PROTOCOL_VERSION)
                .put("clientVersion", GuestAgentProtocol.CLIENT_VERSION),
            timeoutMs = 10_000,
        )
        if (!info.optBoolean("ok", false)) {
            throw IllegalStateException("agent.hello 失败：${info.optJSONObject("error")}")
        }
        val result = info.optJSONObject("result") ?: JSONObject()
        if (result.optInt("protocol", 1) != GuestAgentProtocol.PROTOCOL_VERSION) {
            throw IllegalStateException("Guest Agent 协议版本不兼容：${result.optInt("protocol")}")
        }
        peerInfo = result
        result
    }

    suspend fun ping(payload: String, timeoutMs: Long = 5_000): String = withContext(Dispatchers.IO) {
        val id = requestSeq.getAndIncrement()
        val waiter = CompletableDeferred<String>()
        pongWaiters[id] = waiter
        try {
            sendFrame(GuestAgentProtocol.TYPE_PING, id, payload.toByteArray(Charsets.UTF_8))
            withTimeout(timeoutMs) { waiter.await() }
        } finally {
            pongWaiters.remove(id)
        }
    }

    suspend fun request(
        method: String,
        params: JSONObject = JSONObject(),
        timeoutMs: Long = 30_000,
    ): JSONObject = withContext(Dispatchers.IO) {
        if (!isConnected) throw IllegalStateException("Guest Agent 未连接")
        val id = requestSeq.getAndIncrement()
        val waiter = CompletableDeferred<JSONObject>()
        pending[id] = waiter
        try {
            val body = JSONObject().put("method", method).put("params", params).toString().toByteArray(Charsets.UTF_8)
            sendFrame(GuestAgentProtocol.TYPE_REQUEST, id, body)
            withTimeout(timeoutMs) { waiter.await() }
        } finally {
            pending.remove(id)
        }
    }

    /** 要求成功的 RPC；失败时抛出带错误码与信息的异常。 */
    suspend fun requestOk(
        method: String,
        params: JSONObject = JSONObject(),
        timeoutMs: Long = 30_000,
    ): JSONObject {
        val response = request(method, params, timeoutMs)
        if (!response.optBoolean("ok", false)) {
            val error = response.optJSONObject("error")
            val code = error?.optString("code").orEmpty().ifBlank { "RPC_ERROR" }
            val message = error?.optString("message").orEmpty().ifBlank { response.toString() }
            throw GuestAgentException(code, message)
        }
        return response.optJSONObject("result") ?: JSONObject()
    }

    fun stream(streamId: Int): WagStreamInbox =
        streams.computeIfAbsent(streamId) { WagStreamInbox() }

    /** 会话消费完某条输出流后释放收件箱；流 ID 单调递增不会再复用。 */
    fun releaseStream(streamId: Int) {
        if (streamId > 0) streams.remove(streamId)
    }

    /** 往 guest 的标准输入流写数据（流帧，flags=STDIN）。 */
    suspend fun writeStdin(streamId: Int, bytes: ByteArray) = withContext(Dispatchers.IO) {
        var offset = 0
        while (offset < bytes.size) {
            val len = minOf(GuestAgentProtocol.MAX_STREAM_PAYLOAD, bytes.size - offset)
            val chunk = bytes.copyOfRange(offset, offset + len)
            val seq = streamSeq.computeIfAbsent(streamId) { AtomicInteger(0) }.getAndIncrement()
            sendFrame(
                GuestAgentProtocol.TYPE_STREAM_DATA,
                requestId = 0,
                payload = chunk,
                flags = GuestAgentProtocol.FLAG_STDIN,
                streamId = streamId,
                seq = seq,
            )
            offset += len
        }
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        closed = true
        generation++
        connected = false
        failAll("Guest Agent 客户端已关闭")
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    private fun readerLoop(gen: Int, inStream: DataInputStream) {
        try {
            while (!closed && gen == generation) {
                val headerBytes = ByteArray(WagProtocol.HEADER_BYTES)
                inStream.readFully(headerBytes)
                val header = WagProtocol.decodeHeader(headerBytes)
                val payload = ByteArray(header.payloadLength)
                if (header.payloadLength > 0) inStream.readFully(payload)
                when (header.type) {
                    GuestAgentProtocol.TYPE_RESPONSE,
                    GuestAgentProtocol.TYPE_HELLO_ACK,
                    -> {
                        val obj = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrElse {
                            JSONObject().put("ok", false).put(
                                "error",
                                JSONObject().put("code", "INVALID_JSON").put("message", it.message ?: "invalid json"),
                            )
                        }
                        pending.remove(header.requestId)?.complete(obj)
                    }

                    GuestAgentProtocol.TYPE_PONG -> {
                        pongWaiters.remove(header.requestId)?.complete(String(payload, Charsets.UTF_8))
                    }

                    GuestAgentProtocol.TYPE_STREAM_DATA -> {
                        val seq = header.seq.toLong() and 0xffff_ffffL
                        stream(header.streamId).offer(WagStreamFrame.Data(payload, seq))
                    }

                    GuestAgentProtocol.TYPE_STREAM_END -> {
                        // End 先进入原收件箱；由 QemuExecSession 消费完毕后调用 releaseStream 移除，
                        // 避免极短命令的 End 早于 collectStream 启动时丢失结束帧。
                        stream(header.streamId).offer(WagStreamFrame.End)
                    }

                    GuestAgentProtocol.TYPE_EVENT -> {
                        runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull()?.let {
                            _events.tryEmit(it)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (!closed && gen == generation) failAll("Guest Agent 连接断开：${t.message ?: t.javaClass.simpleName}")
        } finally {
            if (gen == generation) connected = false
        }
    }

    private fun failAll(message: String) {
        val error = JSONObject().put("ok", false).put(
            "error",
            JSONObject().put("code", "AGENT_DISCONNECTED").put("message", message),
        )
        pending.values.forEach { it.complete(error) }
        pending.clear()
        pongWaiters.values.forEach { it.completeExceptionally(IllegalStateException(message)) }
        pongWaiters.clear()
        streams.values.forEach { it.fail(message) }
        streams.clear()
    }

    private fun sendFrame(
        type: Int,
        requestId: Int,
        payload: ByteArray,
        flags: Int = 0,
        streamId: Int = 0,
        seq: Int = 0,
    ) {
        val header = WagFrameHeader(
            type = type,
            flags = flags,
            requestId = requestId,
            streamId = streamId,
            seq = seq,
            payloadLength = payload.size,
        )
        val encoded = WagProtocol.encode(header, payload)
        synchronized(writeLock) {
            val out = output ?: throw IllegalStateException("Guest Agent 未连接")
            out.write(encoded)
            out.flush()
        }
    }
}

class GuestAgentException(val code: String, message: String) : IllegalStateException("$code: $message")