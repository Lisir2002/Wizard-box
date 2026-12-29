package com.wizard.wmb.core.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicInteger

/** 测试专用：通过真实 Unix socket 直连 QEMU Guest Agent（WAG1），保持单条持久连接。 */
class QemuGuestBridge(agentSock: String) : AutoCloseable {
    private val channel: SocketChannel = SocketChannel.open(UnixDomainSocketAddress.of(agentSock))
    private val input: InputStream = Channels.newInputStream(channel)
    private val output = Channels.newOutputStream(channel)
    private val seq = AtomicInteger(1)

    private fun frame(type: Int, reqId: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(24 + payload.size)
            .put("WAG1".toByteArray()).put(1).put(type.toByte()).putShort(0)
            .putInt(reqId).putInt(0).putInt(0).putInt(payload.size).put(payload).array()

    private fun readExact(n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val read = input.read(buf, off, n - off)
            if (read < 0) error("guest agent socket closed")
            off += read
        }
        return buf
    }

    private fun readFrame(): Triple<Int, Int, ByteArray> {
        val hdr = ByteBuffer.wrap(readExact(24))
        val magic = ByteArray(4).also { hdr.get(it) }
        require(String(magic) == "WAG1") { "bad WAG magic" }
        hdr.get() // version
        val type = hdr.get().toInt() and 0xFF
        hdr.short
        val reqId = hdr.int
        hdr.int
        hdr.int
        val len = hdr.int
        return Triple(type, reqId, readExact(len))
    }

    init {
        output.write(frame(1, 1, "{\"protocol\":1,\"clientVersion\":\"tool-sweep\"}".toByteArray()))
        output.flush()
        val (type, _, _) = readFrame()
        require(type == 2) { "HELLO_ACK expected, got $type" }
    }

    @Synchronized
    fun request(method: String, params: JSONObject = JSONObject()): JSONObject {
        val id = seq.getAndIncrement()
        val req = JSONObject().put("method", method).put("params", params).toString().toByteArray()
        output.write(frame(3, id, req))
        output.flush()
        while (true) {
            val (type, reqId, payload) = readFrame()
            if (type != 4 || reqId != id) continue
            val obj = JSONObject(String(payload, Charsets.UTF_8))
            if (!obj.optBoolean("ok")) {
                error("$method failed: " + obj.optString("error") + " " + obj.optString("message"))
            }
            return obj.optJSONObject("result") ?: JSONObject()
        }
    }

    fun runShell(script: String, timeoutSec: Long = 30, cwd: String = "/root"): ToolOutcome {
        // Guest Agent 的 exec.run 不读取 cwd 参数，会继承 agent 进程的 / 目录；显式切到共享工作区。
        val wrapped = "cd '" + cwd.replace("'", "'\\''") + "' 2>/dev/null || exit 97\n" + script
        val res = request(
            "exec.run",
            JSONObject()
                .put("argv", JSONArray().put("/bin/sh").put("-lc").put(wrapped))
                .put("timeoutMs", timeoutSec * 1000L),
        )
        val stdout = res.optString("stdout")
        val stderr = res.optString("stderr")
        val exit = res.optInt("exitCode", 0)
        val raw = buildString {
            append(stdout)
            if (stderr.isNotBlank()) {
                if (isNotEmpty() && !endsWith("\n")) append('\n')
                append(stderr)
            }
        }
        val text = ApkOutputSupport.stripControlCodes(raw).trim()
        return ToolOutcome(text.ifEmpty { "（无输出）" }, isError = exit != 0)
    }

    override fun close() {
        runCatching { output.close() }
        runCatching { input.close() }
        runCatching { channel.close() }
    }
}
