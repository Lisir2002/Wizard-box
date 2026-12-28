package com.wizard.wmb.linux.qemu

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** WAG1 Guest Agent 帧头（24 字节，大端），与 docs/qemu-vm-interfaces.md 一致。 */
data class WagFrameHeader(
    val version: Int = 1,
    val type: Int,
    val flags: Int = 0,
    val requestId: Int,
    val streamId: Int = 0,
    val seq: Int = 0,
    val payloadLength: Int,
)

object WagProtocol {
    const val MAGIC = "WAG1"
    const val VERSION = 1
    const val HEADER_BYTES = 24
    const val MAX_CONTROL_PAYLOAD = 1 shl 20

    const val TYPE_HELLO = 1
    const val TYPE_HELLO_ACK = 2
    const val TYPE_REQUEST = 3
    const val TYPE_RESPONSE = 4
    const val TYPE_PING = 8
    const val TYPE_PONG = 9

    fun encode(header: WagFrameHeader, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= MAX_CONTROL_PAYLOAD) { "payload too large: ${payload.size}" }
        val buf = ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(MAGIC.toByteArray(Charsets.US_ASCII))
        buf.put(header.version.toByte())
        buf.put(header.type.toByte())
        buf.putShort(header.flags.toShort())
        buf.putInt(header.requestId)
        buf.putInt(header.streamId)
        buf.putInt(header.seq)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    fun decodeHeader(bytes: ByteArray): WagFrameHeader {
        require(bytes.size == HEADER_BYTES) { "header must be $HEADER_BYTES bytes" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4)
        buf.get(magic)
        require(String(magic, Charsets.US_ASCII) == MAGIC) { "bad WAG1 magic" }
        val version = buf.get().toInt() and 0xff
        require(version == VERSION) { "unsupported WAG1 version $version" }
        val type = buf.get().toInt() and 0xff
        val flags = buf.short.toInt() and 0xffff
        val requestId = buf.int
        val streamId = buf.int
        val seq = buf.int
        val payloadLength = buf.int
        require(payloadLength in 0..MAX_CONTROL_PAYLOAD) { "invalid payload length $payloadLength" }
        return WagFrameHeader(version, type, flags, requestId, streamId, seq, payloadLength)
    }
}
