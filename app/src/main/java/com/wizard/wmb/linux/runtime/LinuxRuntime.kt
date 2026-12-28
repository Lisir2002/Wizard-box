package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * QEMU 虚拟机运行引擎的统一门面（应用已移除 proot-rs 极速模式）。
 *
 * 上层工具、终端与任务只依赖本接口，不直接接触 proot 或 QMP / Guest Agent。
 */
interface LinuxRuntime {
    val engine: RuntimeEngine
    val state: StateFlow<RuntimeState>

    suspend fun start(): Result<Unit>
    suspend fun stop(graceful: Boolean = true): Result<Unit>
    suspend fun restart(): Result<Unit> = stop(graceful = true).fold(
        onSuccess = { start() },
        onFailure = { Result.failure(it) },
    )

    suspend fun exec(request: ExecRequest): Result<ExecSession>
    suspend fun openPty(request: PtyRequest): Result<PtySession>

    suspend fun listJobs(): List<JobInfo>
    suspend fun attachJob(jobId: String): Result<ExecSession>
    suspend fun signalJob(jobId: String, signal: String = "TERM"): Result<Unit>

    suspend fun inspect(): RuntimeInspection

    suspend fun listServices(): List<ServiceInfo>
    suspend fun serviceAction(name: String, action: ServiceAction): Result<ServiceInfo>

    suspend fun listPorts(): List<PortRule>
    suspend fun addPortForward(request: PortForwardRequest): Result<PortRule>
    suspend fun removePortForward(id: String): Result<Unit>

    suspend fun probePackage(name: String): PackageProbeResult
    suspend fun probeProcess(pattern: String): List<ProcessInfo>
    suspend fun probeListening(port: Int, proto: String = "tcp"): Boolean

    suspend fun stat(path: String): FileStat?
    suspend fun list(path: String): List<FileStat>
    suspend fun readBytes(path: String, offset: Long = 0, limit: Int = -1): Result<ByteArray>
    suspend fun writeBytes(path: String, bytes: ByteArray, append: Boolean = false): Result<Unit>

    suspend fun logs(tail: Int = 200): List<RuntimeLogEntry>
    suspend fun exportDiagnostics(): Result<File>
}