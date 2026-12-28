package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.flow.Flow

/** 唯一运行引擎：QEMU 虚拟机。 */
enum class RuntimeEngine(val id: String, val label: String) {
    QEMU_VM("qemu-vm", "虚拟机模式"),
}

enum class EnginePreference(val id: String) {
    AUTO("auto"),
    QEMU_VM("qemu-vm"),
}

enum class TaskClass(val id: String) {
    FAST_COMMAND("fast-command"),
    CPU_BOUND_CLI("cpu-bound-cli"),
    LONG_JOB("long-job"),
    SERVICE("service"),
    FULL_LINUX("full-linux"),
    PACKAGE_INSTALL("package-install"),
    EXPLICIT("explicit"),
}

enum class WorkspaceShareMode(val id: String) {
    /** Documents/WizardMagicBox，需要公共目录权限，两个引擎共享同一工作区 */
    SHARED("shared"),

    /** 两个引擎各自使用本地私有工作区，不依赖公共目录（Phase 1 默认） */
    LOCAL("local"),
}

enum class PreparePhase(val label: String) {
    LOCKING("检查运行实例"),
    VERIFYING_IMAGES("校验系统镜像"),
    CHECKING_DISKS("检查数据盘"),
    PREPARING_WORKSPACE("准备共享工作区"),
    STARTING_QEMU("启动虚拟机"),
}

sealed interface RuntimeState {
    data object NotInstalled : RuntimeState
    data class Stopped(val sinceMs: Long) : RuntimeState
    data class Preparing(val phase: PreparePhase, val detail: String? = null) : RuntimeState
    data class Booting(val startedAtMs: Long, val elapsedMs: Long) : RuntimeState
    data class Ready(
        val startedAtMs: Long,
        val imageVersion: String,
        val workspaceMode: WorkspaceShareMode,
    ) : RuntimeState

    data class Degraded(val reason: String, val sinceMs: Long) : RuntimeState
    data class Stopping(val graceful: Boolean) : RuntimeState
    data class Error(
        val code: RuntimeErrorCode,
        val message: String,
        val recoverable: Boolean = false,
        val detail: String? = null,
    ) : RuntimeState
}

enum class RuntimeErrorCode {
    IMAGE_MISSING,
    IMAGE_CORRUPT,
    DISK_FULL,
    DISK_ALLOC_FAILED,
    QEMU_LAUNCH_FAILED,
    QEMU_CRASHED,
    BOOT_TIMEOUT,
    AGENT_TIMEOUT,
    AGENT_DISCONNECTED,
    WORKSPACE_UNAVAILABLE,
    WORKSPACE_MOUNT_FAILED,
    STOPPED_BY_USER,
    HOST_KILLED,
}

data class RuntimeConfig(
    val workspaceId: String = "default",
    val vcpu: Int = 2,
    val memoryMb: Int = 2048,
    val dataDiskSizeBytes: Long = 8L * 1024 * 1024 * 1024,
    val workspaceMode: WorkspaceShareMode = WorkspaceShareMode.SHARED,
    val tbSizeMb: Int? = null,
    val autoStart: Boolean = false,
)

data class ExecRequest(
    val command: List<String>,
    val workspaceId: String = "default",
    val cwd: String? = null,
    val env: Map<String, String> = emptyMap(),
    val tty: Boolean = false,
    val cols: Int = 120,
    val rows: Int = 32,
    val timeoutMs: Long? = null,
    val engine: EnginePreference = EnginePreference.AUTO,
)

data class PtyRequest(
    val engine: RuntimeEngine,
    val workspaceId: String = "default",
    val cwd: String? = null,
    val env: Map<String, String> = emptyMap(),
    val cols: Int = 120,
    val rows: Int = 32,
    val command: List<String> = listOf("/bin/bash", "-l"),
)

interface ExecSession {
    val id: String
    val engine: RuntimeEngine
    val jobId: String?
    val events: Flow<ExecEvent>

    suspend fun writeStdin(bytes: ByteArray)
    suspend fun closeStdin()
    suspend fun resize(cols: Int, rows: Int)
    suspend fun signal(signal: String)
    suspend fun awaitExit(): ExecExit
    suspend fun cancel()
}

interface PtySession : ExecSession

sealed interface ExecEvent {
    data class Started(val jobId: String, val pid: Int) : ExecEvent
    data class Stdout(val bytes: ByteArray) : ExecEvent
    data class Stderr(val bytes: ByteArray) : ExecEvent
    data class Exited(val exitCode: Int, val signal: Int? = null) : ExecEvent
    data class OutputGap(val stream: String, val lostBytes: Long) : ExecEvent
    data class Error(val code: String, val message: String) : ExecEvent
}

data class ExecExit(val exitCode: Int, val signal: Int? = null)

data class JobInfo(
    val jobId: String,
    val engine: RuntimeEngine,
    val workspaceId: String,
    val command: List<String>,
    val cwd: String,
    val pid: Int,
    val tty: Boolean,
    val startedAtMs: Long,
    val state: JobState,
    val exitCode: Int? = null,
)

enum class JobState { RUNNING, EXITED, FAILED, CANCELLED }

data class RuntimeInspection(
    val engine: RuntimeEngine,
    val state: RuntimeState,
    val imageVersion: String?,
    val dataFormatVersion: Int?,
    val startedAtMs: Long?,
    val uptimeMs: Long?,
    val memoryTotalBytes: Long?,
    val memoryAvailableBytes: Long?,
    val diskSystemBytes: Long?,
    val diskDataUsedBytes: Long?,
    val diskDataTotalBytes: Long?,
    val workspaceMode: WorkspaceShareMode,
    val workspaceMounted: Boolean,
    val ports: List<PortRule> = emptyList(),
    val lastError: RuntimeState.Error? = null,
)

data class ServiceInfo(
    val engine: RuntimeEngine,
    val name: String,
    val running: Boolean,
    val autoStart: Boolean,
    val detail: String? = null,
)

enum class ServiceAction { START, STOP, RESTART }

/** 端口规则来源：MANUAL 为用户/模型手动添加的兼容规则，AUTO 为自动发现引擎维护的默认映射。 */
enum class PortRuleSource { MANUAL, AUTO }

data class PortRule(
    val id: String,
    val engine: RuntimeEngine = RuntimeEngine.QEMU_VM,
    val proto: String,
    val hostAddr: String = "127.0.0.1",
    val hostPort: Int,
    /** QEMU hostfwd 指向的 guest 端口；回环中继规则此值为中继端口，与服务真实端口见 [servicePort]。 */
    val guestPort: Int,
    val workspaceId: String = "default",
    val enabled: Boolean = true,
    val source: PortRuleSource = PortRuleSource.MANUAL,
    /** 虚拟机内服务真实监听端口（UI 展示与一键打开用；手动规则默认等于 [guestPort]）。 */
    val servicePort: Int = guestPort,
)

data class PortForwardRequest(
    val guestPort: Int,
    val proto: String = "tcp",
    val preferredHostPort: Int? = null,
    val workspaceId: String = "default",
    val source: PortRuleSource = PortRuleSource.MANUAL,
    val servicePort: Int? = null,
)

data class PackageProbeResult(
    val name: String,
    val engine: RuntimeEngine,
    val installed: Boolean,
    val version: String? = null,
    val source: String? = null,
)

data class ProcessInfo(
    val pid: Int,
    val ppid: Int,
    val name: String,
    val command: String,
)

data class FileStat(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val size: Long,
    val mode: Int? = null,
    val modifiedAtMs: Long? = null,
)

data class RuntimeLogEntry(
    val timestampMs: Long,
    val source: String,
    val level: String,
    val message: String,
)

data class RouteRequest(
    val taskClass: TaskClass,
    val workspaceId: String = "default",
    val engine: EnginePreference = EnginePreference.AUTO,
    val allowAutoStart: Boolean = true,
)

data class RouteDecision(
    val engine: RuntimeEngine,
    val reason: String,
    val autoStart: Boolean = false,
)

data class RoutedResult<T>(
    val engine: RuntimeEngine,
    val routeReason: String,
    val value: T,
)

/** 宿主侧资源快照；GPU/热调度在后续阶段接入，当前仅供双活策略与诊断使用。 */
data class RuntimeMetrics(
    val hostCpuLoad: Float? = null,
    val qemuRssBytes: Long? = null,
    val freeMemoryBytes: Long? = null,
    val thermalHeadroom: Float? = null,
    val batteryPercent: Int? = null,
    val totalMemoryBytes: Long? = null,
    val lowMemory: Boolean = false,
    val runningHeavyTasks: Int = 0,
)

enum class WorkspaceLockMode { READ, WRITE, EXCLUSIVE }

enum class DataKind { MEMORY_DATABASE, USER_PROJECT_SERVICE, SYSTEM_PACKAGE_DB }

enum class DataOwner { QEMU_VM }

enum class PortOwnerKind { QEMU_HOSTFWD, SERVICE_PREVIEW }

data class PortLease(
    val id: String,
    val engine: RuntimeEngine,
    val ownerKind: PortOwnerKind,
    val workspaceId: String,
    val proto: String,
    val hostAddr: String = "127.0.0.1",
    val hostPort: Int,
    val guestPort: Int? = null,
    val acquiredAtMs: Long = System.currentTimeMillis(),
)