# QEMU 虚拟机系统层接口定义（草案）

- 状态：设计草案 v0.1（2026-12-28）
- 说明：本文只定义接口与协议，不包含实现代码；包路径为拟新增位置，Phase 0/1 落地时再创建。
- 关联文档：[QEMU 虚拟机系统层设计](qemu-vm-system-design.md)

## 1. 包结构与分层

拟新增：

```text
app/src/main/java/com/wizard/wmb/linux/runtime/
  LinuxRuntime.kt          统一运行时接口与模型
  RuntimeModels.kt         State/Error/Config/Exec/Service/Port/Probe 模型
  PerformancePolicy.kt     资源策略钩子（GPU/热调度前置接口）

app/src/main/java/com/wizard/wmb/linux/proot/
  ProotRsRuntime.kt        proot-rs 对 LinuxRuntime 的适配（包装现有 LinuxEnvHost/LinuxEnvService）

app/src/main/java/com/wizard/wmb/linux/qemu/
  QemuVmRuntime.kt         QEMU 运行时门面与状态机
  QemuLauncher.kt          参数构建与子进程管理
  QmpClient.kt             QMP socket 客户端
  GuestAgentClient.kt      guest agent 客户端与重连
  GuestAgentProtocol.kt    帧格式、类型、RPC 常量
  VmImageManager.kt        镜像组件、系统盘、数据盘、升级回滚
  WorkspaceShareManager.kt 共享目录准备、权限与路径映射
  PortForwardManager.kt    hostfwd 规则与持久化
  VmDiagnostics.kt         日志、启动耗时、诊断包
```

现有 `LinuxEnvHost`、`LinuxEnvClient`、`LinuxEnvService` 保留，由 `ProotRsRuntime` 包装并逐步把现有工具调用迁移到 `LinuxRuntime`；不要在 QEMU 实现里直接调用 `LinuxEnvHost`。

## 2. 统一运行时接口

```kotlin
package com.wizard.wmb.linux.runtime

interface LinuxRuntime {
    val engine: RuntimeEngine
    val state: StateFlow<RuntimeState>

    suspend fun start(): Result<Unit>
    suspend fun stop(graceful: Boolean = true): Result<Unit>
    suspend fun restart(): Result<Unit>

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

enum class RuntimeEngine(val id: String, val label: String) {
    PROOT_RS("proot-rs", "极速模式"),
    QEMU_VM("qemu-vm", "虚拟机模式"),
}
```

### 2.1 状态

```kotlin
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

enum class PreparePhase(val label: String) {
    LOCKING("检查运行实例"),
    VERIFYING_IMAGES("校验系统镜像"),
    CHECKING_DISKS("检查数据盘"),
    PREPARING_WORKSPACE("准备共享工作区"),
    STARTING_QEMU("启动虚拟机"),
}

enum class WorkspaceShareMode(val id: String) {
    SHARED("shared"),  // Documents/WizardMagicBox，需要公共目录权限
    LOCAL("local"),    // /root 位于数据盘，不依赖公共目录
}
```

`RuntimeErrorCode` 取值与设计文档状态机一致：`IMAGE_MISSING`、`IMAGE_CORRUPT`、`DISK_FULL`、`DISK_ALLOC_FAILED`、`QEMU_LAUNCH_FAILED`、`QEMU_CRASHED`、`BOOT_TIMEOUT`、`AGENT_TIMEOUT`、`AGENT_DISCONNECTED`、`WORKSPACE_UNAVAILABLE`、`WORKSPACE_MOUNT_FAILED`、`STOPPED_BY_USER`、`HOST_KILLED`。

### 2.2 配置

```kotlin
data class RuntimeConfig(
    val workspaceId: String = "default",
    val vcpu: Int = 2,
    val memoryMb: Int = 2048,
    val dataDiskSizeBytes: Long = 8L * 1024 * 1024 * 1024,
    val workspaceMode: WorkspaceShareMode = WorkspaceShareMode.SHARED,
    val tbSizeMb: Int? = null,          // Phase 0 调参，null 用 QEMU 默认
    val autoStart: Boolean = false,      // VM 不在 App 启动时自启
)
```

`RuntimeConfig` 由设置层生成，`PerformancePolicy` 可在启动前调整；QEMU 的 vCPU/内存属于启动参数，运行中只通过 balloon 调整内存。

### 2.3 执行、PTY 与 Job

```kotlin
data class ExecRequest(
    val command: List<String>,
    val workspaceId: String = "default",
    val cwd: String? = null,             // null 表示该 workspace 的根
    val env: Map<String, String> = emptyMap(),
    val tty: Boolean = false,
    val cols: Int = 120,
    val rows: Int = 32,
    val timeoutMs: Long? = null,
)

data class PtyRequest(
    val workspaceId: String = "default",
    val cwd: String? = null,
    val env: Map<String, String> = emptyMap(),
    val cols: Int = 120,
    val rows: Int = 32,
    val command: List<String> = listOf("/bin/bash", "-l"),
)

interface ExecSession {
    val id: String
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
```

约定：

- 默认工作区 `default` 的根目录是 guest `/root`；其他 `workspaceId` 映射到 `/mnt/host/workspaces/<workspaceId>`；`cwd` 为 null 时使用对应根目录，并设置对应的 `HOME`；
- `command` 是 argv 列表，shell 命令由调用方显式传 `["/bin/sh","-c", script]`；
- `ExecSession.events` 为冷流或单订阅流，会话内按产生顺序分发；宿主断开重连后通过 `attachJob` 继续接收缓冲输出，缓冲不足时发 `OutputGap`；
- `exec` 超时不依赖客户端计时器，guest agent 负责在超时后向进程组发 SIGTERM/SIGKILL 并返回退出信息。

### 2.4 探测、服务、端口与文件

```kotlin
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
    val ports: List<PortRule>,
    val lastError: RuntimeState.Error?,
)

data class ServiceInfo(
    val name: String,
    val running: Boolean,
    val autoStart: Boolean,
    val detail: String? = null,
)

enum class ServiceAction { START, STOP, RESTART }

data class PortRule(
    val id: String,
    val proto: String,          // "tcp" | "udp"
    val hostAddr: String = "127.0.0.1",
    val hostPort: Int,
    val guestPort: Int,
    val workspaceId: String = "default",
    val enabled: Boolean = true,
)

data class PortForwardRequest(
    val guestPort: Int,
    val proto: String = "tcp",
    val preferredHostPort: Int? = null,
    val workspaceId: String = "default",
)

data class PackageProbeResult(
    val name: String,
    val installed: Boolean,
    val version: String? = null,
    val source: String? = null, // "guest-index" | "host-fast-path"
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
    val mode: Int?,
    val modifiedAtMs: Long?,
)

data class RuntimeLogEntry(
    val timestampMs: Long,
    val source: String,   // qemu | serial | agent | runtime
    val level: String,    // info | warn | error
    val message: String,
)
```

## 3. QEMU 实现门面

```kotlin
class QemuVmRuntime(
    private val context: Context,
    private val imageManager: VmImageManager,
    private val shareManager: WorkspaceShareManager,
    private val portManager: PortForwardManager,
    private val diagnostics: VmDiagnostics,
    private val policy: PerformancePolicy,
    private val launcher: QemuLauncher,
    private val qmp: QmpClient,
    private val agent: GuestAgentClient,
) : LinuxRuntime {
    override val engine = RuntimeEngine.QEMU_VM
    override val state: StateFlow<RuntimeState>
    // 其余方法实现 LinuxRuntime；不直接暴露 QMP/agent 细节给上层
}
```

### 3.1 QemuLauncher

```kotlin
data class QemuLaunchSpec(
    val executable: File,
    val argv: List<String>,
    val env: Map<String, String>,
    val qmpSocket: File,
    val agentSocket: File,
    val serialLog: File,
    val workingDir: File,
)

interface QemuLauncher {
    fun buildSpec(
        config: RuntimeConfig,
        paths: VmPaths,
        portRules: List<PortRule>,
    ): QemuLaunchSpec

    suspend fun start(spec: QemuLaunchSpec): QemuProcess
    suspend fun stop(process: QemuProcess, graceful: Boolean, timeoutMs: Long = 15_000)
}

data class QemuProcess(
    val pid: Int,
    val startedAtMs: Long,
    val exitCodeFlow: StateFlow<Int?>,
    val stderrTail: StateFlow<String>,
)
```

`buildSpec` 为纯函数，Phase 0 可脱离 Android UI 对参数做单测/快照测试；任何路径、端口、内存变化都通过参数生成，不允许在运行时拼 shell 字符串。

### 3.2 QmpClient

```kotlin
data class QmpStatus(val running: Boolean, val status: String)

interface QmpClient {
    suspend fun connect(socket: File, timeoutMs: Long = 5_000)
    suspend fun queryStatus(): QmpStatus
    suspend fun setBalloon(bytes: Long)
    suspend fun addHostForward(rule: PortRule): Result<Unit>
    suspend fun removeHostForward(rule: PortRule): Result<Unit>
    suspend fun quit()
    suspend fun close()
}
```

QMP 命令基线：

| 操作 | QMP/ HMP 命令 | 说明 |
| --- | --- | --- |
| 建连 | `qmp_capabilities` | 连接后必须先协商 |
| 查询状态 | `query-status` | 确认 `running`/`paused` |
| 内存回收 | `balloon` | 配合 `virtio-balloon-device` |
| 动态端口转发 | `human-monitor-command` → `hostfwd_add` / `hostfwd_remove` | 绑定 `net0`，默认 `127.0.0.1` |
| 强退 | `quit` | 优雅关机超时后的兜底 |

QMP JSON 在 `QmpClient` 内部解析，不把原始字符串泄露给 UI；所有命令有超时和错误码。

## 4. Guest Agent 协议

### 4.1 传输与帧格式

传输：QEMU virtio-serial chardev socket `<run>/agent.sock` ↔ guest `/dev/virtio-ports/org.wizard.agent`。

帧头固定 24 字节，大端：

| 偏移 | 长度 | 字段 | 说明 |
| --- | --- | --- | --- |
| 0 | 4 | magic | `WAG1` |
| 4 | 1 | version | 当前为 1 |
| 5 | 1 | type | 见下表 |
| 6 | 2 | flags | 位标志；`0x0001` 表示流帧来自宿主到 guest（stdin） |
| 8 | 4 | requestId | 请求关联 ID，0 用于事件 |
| 12 | 4 | streamId | 流 ID，0 用于纯控制帧 |
| 16 | 4 | seq | 流字节序号（从 0 开始），控制帧为 0 |
| 20 | 4 | payloadLen | 负载长度上限：控制 1MiB，流帧 64KiB |

| type | 名称 | 说明 |
| --- | --- | --- |
| 1 | `HELLO` | 宿主/agent 握手 |
| 2 | `HELLO_ACK` | 握手确认 |
| 3 | `REQUEST` | JSON RPC 请求 |
| 4 | `RESPONSE` | JSON RPC 响应 |
| 5 | `STREAM_DATA` | 二进制流数据（stdout/stderr/PTY/stdin） |
| 6 | `STREAM_END` | 流结束 |
| 7 | `EVENT` | 服务/任务/共享状态事件 |
| 8 | `PING` | 心跳 |
| 9 | `PONG` | 心跳回复 |

JSON 控制帧负载为 UTF-8：

```json
// REQUEST
{"method":"exec.start","params":{"argv":["/bin/sh","-c","pwd"],"workspaceId":"default","tty":false}}
// RESPONSE
{"ok":true,"result":{"jobId":"j_...","stdinStreamId":11,"stdoutStreamId":12,"stderrStreamId":13,"pid":123}}
// 错误响应
{"ok":false,"error":{"code":"INVALID_PARAMS","message":"..."}}
```

### 4.2 RPC 方法

| 方法 | 参数 | 返回/说明 |
| --- | --- | --- |
| `agent.hello` | `protocol`, `clientVersion` | `agentVersion`, `protocol`, `capabilities`, `bootId`, `imageVersion`, `dataFormatVersion` |
| `agent.ping` | `nonce` | `nonce`, `monotonicMs` |
| `system.info` | — | uptime、内存、负载、磁盘、IPv4、共享挂载、数据盘挂载、镜像/数据版本 |
| `system.syncClock` | `utcMs` | 设置 guest 时钟 |
| `system.shutdown` | `reboot` | 优雅停服后 `poweroff`/`reboot` |
| `exec.start` | `argv`, `cwd`, `workspaceId`, `env`, `tty`, `cols`, `rows`, `timeoutMs` | `jobId`, `pid`, `stdinStreamId`, `stdoutStreamId`, `stderrStreamId` |
| `exec.write` | `jobId`, 数据（小输入可 base64；大流量走流帧） | `accepted` |
| `exec.resize` | `jobId`, `cols`, `rows` | `ok` |
| `exec.signal` | `jobId`, `signal` | `ok` |
| `job.list` | — | `JobInfo[]` |
| `job.status` | `jobId` | `JobInfo` |
| `job.attach` | `jobId`, `lastStdoutSeq`, `lastStderrSeq` | 重新打开流并从环形缓冲区续传；不足时返回 `gap` |
| `fs.stat` / `fs.list` | `path` | `FileStat` / `FileStat[]` |
| `fs.read` / `fs.write` | `path`, `offset`/`data` | 小文件控制通道传输，大文件走流 |
| `fs.rename` / `fs.delete` / `fs.mkdir` | 路径参数 | `ok` |
| `service.list` / `service.status` | — / `name` | `ServiceInfo` / `ServiceInfo` |
| `service.action` | `name`, `START|STOP|RESTART` | `ServiceInfo` |
| `service.logs` | `name`, `tail` | `lines` |
| `package.index` | `refresh: bool` | 包名→版本映射；默认返回缓存 |
| `package.query` | `name` | `PackageProbeResult` |
| `proc.list` | `pattern?` | `ProcessInfo[]` |
| `net.listen` | `port`, `proto` | `listening: bool` |
| `share.status` | — | `mode`, `mounted`, `hostRoot`, `target` |
| `share.remount` | `workspaceId` | `ok` / `error` |

事件示例：`agent.ready`、`job.exit`、`service.exit`、`share.changed`、`disk.low`。

### 4.3 会话、缓冲与重连

- 每个 job 保留 `stdout/stderr/PTY` 输出环形缓冲，默认 256KB/流，记录起始 `seq`；服务端发送 `STREAM_DATA` 时递增 `seq`；
- 宿主重连后调用 `agent.hello`，再 `job.list` / `job.attach`；若请求的 `seq` 早于缓冲区起点，返回 `gap` 并让上层发 `OutputGap`，不静默丢数据；
- 文件/命令输出超过缓冲时允许后端丢弃最旧数据，但必须在状态里体现；
- 心跳：宿主空闲每 5s 发 `PING`，连续 3 次未收到 `PONG` 进入 `DEGRADED` 并重连；
- 默认超时：连接握手 10s、启动等待 agent 60s（Phase 0 实测后调整）、普通 RPC 30s、关机等待 15s。

## 5. 组件接口

### 5.1 VmImageManager

```kotlin
data class VmPaths(
    val rootDir: File,          // files/linux-vm
    val imagesDir: File,
    val disksDir: File,
    val backupsDir: File,
    val runDir: File,
    val logsDir: File,
    val systemDisk: File,       // disks/system-<version>.ext4
    val dataDisk: File,         // disks/data.ext4
)

enum class ImageInstallPhase { DOWNLOADING, VERIFYING, STAGING, COMMITTING }

interface VmImageManager {
    suspend fun status(): VmImageStatus
    suspend fun install(
        manifest: QemuVmManifest,
        onProgress: (phase: ImageInstallPhase, doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<VmInstallResult>
    suspend fun upgrade(manifest: QemuVmManifest, onProgress: (ImageInstallPhase) -> Unit): Result<Unit>
    suspend fun rollbackToPrevious(): Result<Unit>
    suspend fun ensureDataDisk(sizeBytes: Long): Result<Unit>
    suspend fun resizeDataDisk(newSizeBytes: Long): Result<Unit>
    fun paths(): VmPaths
}

data class QemuVmManifest(
    val version: String,
    val alpine: String,
    val qemuVersion: String,
    val kernel: VmAsset,
    val initramfs: VmAsset,
    val system: VmAsset,
    val dataTemplateSizeBytes: Long = 8L * 1024 * 1024 * 1024,
)

data class VmAsset(val url: String, val mirrors: List<String> = emptyList(), val sha256: String, val size: Long)

data class VmImageStatus(
    val installed: Boolean,
    val activeVersion: String?,
    val previousVersion: String?,
    val dataDiskExists: Boolean,
    val dataDiskBytes: Long,
    val dataFormatVersion: Int?,
)
```

`ensureDataDisk` 只创建宿主侧稀疏文件，ext4 格式化由 guest 首次启动完成；宿主侧升级必须保留 `data.ext4`，除非用户明确选择“彻底重置虚拟机”。

### 5.2 WorkspaceShareManager

```kotlin
interface WorkspaceShareManager {
    fun sharedRoot(): File             // Documents/WizardMagicBox
    fun defaultWorkspaceDir(): File    // Documents/WizardMagicBox/workspace
    fun workspaceDir(workspaceId: String): File
    suspend fun checkAccess(mode: WorkspaceShareMode): ShareAccess
    suspend fun prepare(mode: WorkspaceShareMode): Result<Unit>
    fun guestCwd(workspaceId: String): String  // default -> /root，其它 -> /mnt/host/workspaces/<id>
}

sealed interface ShareAccess {
    data object Available : ShareAccess
    data class PermissionRequired(val reason: String) : ShareAccess
    data class Unavailable(val reason: String) : ShareAccess
}
```

### 5.3 PortForwardManager

```kotlin
interface PortForwardManager {
    suspend fun list(): List<PortRule>
    suspend fun add(request: PortForwardRequest, runtimeConfig: RuntimeConfig): Result<PortRule>
    suspend fun remove(id: String): Result<Unit>
    suspend fun restoreAll(): Result<List<PortRule>>
    fun previewUrl(rule: PortRule): String   // http://127.0.0.1:<hostPort>
}
```

规则持久化到 `files/linux-vm/port-rules.json`；添加时先尝试 `preferredHostPort`，冲突则从临时端口段选择并返回实际端口；宿主监听地址固定 `127.0.0.1`。

### 5.4 PerformancePolicy 与资源控制

```kotlin
interface PerformancePolicy {
    suspend fun beforeStart(requested: RuntimeConfig, metrics: RuntimeMetrics): RuntimeConfig
    suspend fun onStateChanged(state: RuntimeState, metrics: RuntimeMetrics)
}

data class RuntimeMetrics(
    val hostCpuLoad: Float? = null,
    val qemuRssBytes: Long? = null,
    val freeMemoryBytes: Long? = null,
    val thermalHeadroom: Float? = null,
    val batteryPercent: Int? = null,
)

interface ResourceController {
    suspend fun setBalloon(targetBytes: Long): Result<Unit>
    suspend fun pause(): Result<Unit>
    suspend fun resume(): Result<Unit>
}
```

当前 `DefaultPerformancePolicy` 原样返回 `RuntimeConfig` 并只记录指标；GPU 识别、热感知、线程优先级和动态降载在独立阶段实现，不修改 Guest Agent 协议和磁盘布局。

## 6. 持久化模型

### 6.1 `files/linux-vm/manifest.json`

```json
{
  "activeSystemVersion": "1.0.0",
  "previousSystemVersion": null,
  "kernelSha256": "...",
  "initramfsSha256": "...",
  "systemSha256": "...",
  "dataFormatVersion": 1,
  "installedAtMs": 0
}
```

### 6.2 `files/linux-vm/port-rules.json`

```json
[
  {
    "id": "pf_...",
    "proto": "tcp",
    "hostAddr": "127.0.0.1",
    "hostPort": 18080,
    "guestPort": 8080,
    "workspaceId": "default",
    "enabled": true
  }
]
```

### 6.3 宿主目录常量

```kotlin
object VmPathConstants {
    const val ROOT_DIR = "linux-vm"
    const val SHARED_DOCUMENTS_DIR = "WizardMagicBox"        // /sdcard/Documents/WizardMagicBox
    const val DEFAULT_WORKSPACE_GUEST = "/root"
    const val HOSTSHARE_GUEST = "/mnt/host"
    const val DATA_MOUNT = "/data"
    const val AGENT_PORT_NAME = "org.wizard.agent"
}
```

## 7. 待 Phase 0 验证后定稿的参数

| 项 | 初始值 | 定稿依据 |
| --- | --- | --- |
| guest 启动等待超时 | 60s | 真机冷启动耗时 |
| vCPU / 内存默认 | 2 / 2048MB | CPU/内存/热实测 |
| `tb-size` | QEMU 默认 | 翻译缓存命中与内存占用实测 |
| QEMU/内核版本 | 待选型 | 真机稳定性、W^X/16KB 页兼容 |
| data 盘默认大小 | 8GB 稀疏 | 安装体积与用户存储 |
| 9p vs virtiofs | 第一版 9p | 公共目录挂载兼容性与性能实测 |
| QMP hostfwd 具体语法 | 待实测 | QEMU 版本 HMP/QMP 行为 |