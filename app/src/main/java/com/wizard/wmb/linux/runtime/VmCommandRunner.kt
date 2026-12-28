package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/** QEMU Guest Agent 一次非交互命令的结果（stdout + stderr 合并按到达顺序）。 */
data class VmCommandResult(
    val exitCode: Int,
    val output: String,
    val truncated: Boolean = false,
    val failure: String? = null,
)

/**
 * 收集一个 [ExecSession] 的全部输出与退出码。
 *
 * 超时时会取消远端任务并返回可读的 failure，而不是无限挂起；
 * 输出按字节上限截断，避免长日志撑爆宿主内存。
 */
suspend fun collectQemuExec(
    session: ExecSession,
    timeoutMs: Long,
    outputCharLimit: Int = 512_000,
    onChunk: (suspend (String) -> Unit)? = null,
): VmCommandResult {
    val out = ByteArrayOutputStream()
    val maxBytes = outputCharLimit.coerceAtLeast(1024) * 4
    var truncated = false
    var exitCode: Int? = null
    var failure: String? = null
    val budgetMs = if (timeoutMs > 0) timeoutMs + 15_000L else DEFAULT_STREAM_TIMEOUT_MS
    val completed = withTimeoutOrNull(budgetMs) {
        session.events.collect { event ->
            when (event) {
                is ExecEvent.Started -> Unit
                is ExecEvent.Stdout -> {
                    if (!appendBounded(out, event.bytes, maxBytes)) truncated = true
                    if (!truncated) runCatching { onChunk?.invoke(String(event.bytes, Charsets.UTF_8)) }
                }
                is ExecEvent.Stderr -> {
                    if (!appendBounded(out, event.bytes, maxBytes)) truncated = true
                    if (!truncated) runCatching { onChunk?.invoke(String(event.bytes, Charsets.UTF_8)) }
                }
                is ExecEvent.Exited -> exitCode = event.exitCode
                is ExecEvent.Error -> failure = event.message
                is ExecEvent.OutputGap -> truncated = true
            }
        }
        true
    }
    val text = String(out.toByteArray(), Charsets.UTF_8)
    if (completed == null) {
        runCatching { session.cancel() }
        return VmCommandResult(
            exitCode = -1,
            output = text,
            truncated = truncated,
            failure = "命令执行超时（${timeoutMs}ms），已取消虚拟机内任务",
        )
    }
    if (failure != null) {
        return VmCommandResult(
            exitCode = exitCode ?: -1,
            output = text,
            truncated = truncated,
            failure = failure,
        )
    }
    if (exitCode == null) {
        return VmCommandResult(
            exitCode = -1,
            output = text,
            truncated = truncated,
            failure = "命令会话异常结束（没有返回退出码）",
        )
    }
    return VmCommandResult(
        exitCode = exitCode ?: -1,
        output = text,
        truncated = truncated,
    )
}

private fun appendBounded(out: ByteArrayOutputStream, bytes: ByteArray, maxBytes: Int): Boolean {
    if (bytes.isEmpty()) return true
    val remaining = maxBytes - out.size()
    if (remaining <= 0) return false
    if (bytes.size <= remaining) {
        out.write(bytes)
        return true
    }
    out.write(bytes, 0, remaining)
    return false
}

/** 在 QEMU 虚拟机里（必要时自动启动）执行一条非交互命令。 */
suspend fun runQemuCommand(
    manager: RuntimeManager,
    command: List<String>,
    workspaceId: String,
    timeoutMs: Long,
    outputCharLimit: Int = 512_000,
    onChunk: (suspend (String) -> Unit)? = null,
): Result<VmCommandResult> {
    val runtime = manager.ensureReady(RuntimeEngine.QEMU_VM)
        .getOrElse { return Result.failure(it) }
    val session = runtime.exec(
        ExecRequest(
            command = command,
            workspaceId = workspaceId,
            timeoutMs = timeoutMs,
            engine = EnginePreference.QEMU_VM,
        ),
    ).getOrElse { return Result.failure(it) }
    return Result.success(collectQemuExec(session, timeoutMs, outputCharLimit, onChunk))
}

private const val DEFAULT_STREAM_TIMEOUT_MS = 24L * 60 * 60 * 1000