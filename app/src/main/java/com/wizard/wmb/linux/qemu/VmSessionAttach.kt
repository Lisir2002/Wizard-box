package com.wizard.wmb.linux.qemu

import org.json.JSONObject
import com.wizard.wmb.util.Base64Codec

/** 单条输出流在重新附着后的补发计划。 */
data class StreamReplayPlan(
    val replay: ByteArray,
    val gapBytes: Long,
    val consumedBefore: Long,
    val consumedAfter: Long,
)

/**
 * `job.attach` 响应解析后的重连快照。
 * guest 的 seq 是流内字节偏移，环形缓冲为最近 256KB；宿主上报已消费位置后，
 * 能从缓冲补齐就直接续传，补不齐则先补发缺口之后的全部数据并上报 OutputGap。
 */
data class JobAttachPlan(
    val jobId: String,
    val pid: Int,
    val tty: Boolean,
    val state: String,
    val exitCode: Int?,
    val stdinStreamId: Int,
    val stdoutStreamId: Int,
    val stderrStreamId: Int,
    val stdout: StreamReplayPlan,
    val stderr: StreamReplayPlan,
)

/** 单条实时流帧在按 seq 去重后的结果。bytes 为空表示仅存在序号缺口需要上报。 */
data class StreamChunk(
    val bytes: ByteArray,
    val gapBytes: Long,
    val consumedAfter: Long,
)

object JobAttachPlanner {

    fun plan(response: JSONObject, lastStdoutSeq: Long, lastStderrSeq: Long): JobAttachPlan {
        val job = response.optJSONObject("job") ?: JSONObject()
        val stdoutTail = decodeBase64(response.optString("stdoutTailBase64"))
        val stderrTail = decodeBase64(response.optString("stderrTailBase64"))
        val stdoutStart = response.optLong("stdoutStartSeq", 0L)
        val stderrStart = response.optLong("stderrStartSeq", 0L)
        val stdoutPlan = planStream(
            tail = stdoutTail,
            startSeq = stdoutStart,
            consumed = lastStdoutSeq,
            gapHint = response.optBoolean("stdoutGap", false),
        )
        val stderrPlan = planStream(
            tail = stderrTail,
            startSeq = stderrStart,
            consumed = lastStderrSeq,
            gapHint = response.optBoolean("stderrGap", false),
        )
        val exit = job.opt("exitCode")
        val exitCode = if (exit == null || exit == JSONObject.NULL) null else job.optInt("exitCode")
        val stdoutId = response.optInt("stdoutStreamId", 0)
        val stderrId = response.optInt("stderrStreamId", 0)
        return JobAttachPlan(
            jobId = job.optString("jobId").ifBlank { response.optString("jobId") },
            pid = job.optInt("pid", 0),
            tty = job.optBoolean("tty", false),
            state = job.optString("state", "RUNNING"),
            exitCode = exitCode,
            stdinStreamId = response.optInt("stdinStreamId", 0),
            stdoutStreamId = stdoutId,
            stderrStreamId = if (stderrId == stdoutId) 0 else stderrId,
            stdout = stdoutPlan,
            stderr = stderrPlan,
        )
    }

    /**
     * 计算重新附着时需要补发的数据。
     *
     * @param tail 环形缓冲区尾部快照
     * @param startSeq tail 第一字节在流中的字节偏移
     * @param consumed 宿主已经交付给上游的字节偏移（0 表示首次附着、没有历史消费位置）
     * @param gapHint guest 根据上报位置判断的缺口标记，用于交叉校验
     */
    fun planStream(tail: ByteArray, startSeq: Long, consumed: Long, gapHint: Boolean): StreamReplayPlan {
        val endSeq = startSeq + tail.size
        if (consumed <= 0L) {
            return StreamReplayPlan(
                replay = tail,
                gapBytes = 0L,
                consumedBefore = 0L,
                consumedAfter = endSeq,
            )
        }
        if (consumed < startSeq) {
            return StreamReplayPlan(
                replay = tail,
                gapBytes = startSeq - consumed,
                consumedBefore = consumed,
                consumedAfter = endSeq,
            )
        }
        if (consumed >= endSeq) {
            // 宿主已读位置不早于缓冲末尾，没有可补发内容；保留消费指针避免回退。
            return StreamReplayPlan(
                replay = ByteArray(0),
                gapBytes = 0L,
                consumedBefore = consumed,
                consumedAfter = maxOf(consumed, endSeq),
            )
        }
        val offset = (consumed - startSeq).toInt().coerceIn(0, tail.size)
        val replay = if (offset == 0) tail else tail.copyOfRange(offset, tail.size)
        return StreamReplayPlan(
            replay = replay,
            gapBytes = 0L,
            consumedBefore = consumed,
            consumedAfter = endSeq,
        )
    }

    /**
     * 实时流帧去重/缺口计算：
     * - 帧尾不超过 consumed 的重复数据直接丢弃（attach 快照与实时帧重叠时不会重复输出）；
     * - 与 consumed 部分重叠的帧裁剪掉已交付前缀；
     * - seq 越过 consumed 时记录缺口字节数。
     */
    fun gateChunk(consumed: Long, seq: Long?, bytes: ByteArray): StreamChunk? {
        if (bytes.isEmpty()) return null
        if (seq == null || seq < 0L) {
            return StreamChunk(bytes, 0L, consumed + bytes.size)
        }
        val endSeq = seq + bytes.size
        if (endSeq <= consumed) return null
        val gap = if (seq > consumed) seq - consumed else 0L
        val skip = if (consumed > seq) (consumed - seq).toInt().coerceIn(0, bytes.size) else 0
        val payload = when {
            skip <= 0 -> bytes
            skip >= bytes.size -> ByteArray(0)
            else -> bytes.copyOfRange(skip, bytes.size)
        }
        if (payload.isEmpty() && gap == 0L) return null
        return StreamChunk(payload, gap, maxOf(consumed, endSeq))
    }

    private fun decodeBase64(raw: String): ByteArray =
        if (raw.isEmpty()) ByteArray(0) else runCatching { Base64Codec.decode(raw) }.getOrDefault(ByteArray(0))
}