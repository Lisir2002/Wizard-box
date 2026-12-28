# QEMU 虚拟机系统层接口定义（当前实现）

> 对应代码：`app/src/main/java/com/wizard/wmb/linux/`（`qemu/`、`runtime/` 与 `LinuxSession` 等）。
> 应用只保留 QEMU 虚拟机一种引擎；旧 proot 接口已删除，`engine` 参数仅为调用兼容保留。

## 1. 包结构与分层

```text
com.wizard.wmb.linux
├─ LinuxSession / SessionTransport     终端会话事件抽象与传输回调
├─ RootfsStore                         系统镜像下载/校验/安装为 system.ext4
├─ WorkspaceStore / WorkspaceRuntimeDirs  工作区与运行时目录迁移
├─ MemoryDbProvision / MemoryDbRuntime 内置 PostgreSQL 19 + pgvector 记忆库脚本与执行
├─ SkillProvisioning                   wmb-skill 与预置技能投放
├─ qemu/
│   ├─ QemuVmRuntime                   LinuxRuntime 的唯一实现（状态机/启动/停止/心跳/自动重启/会话）
│   ├─ QemuLauncher                    QEMU 进程启动参数与进程句柄
│   ├─ QmpClient                       QMP UNIX socket 客户端
│   ├─ GuestAgentClient / GuestAgentProtocol  WAG 协议客户端与常量
│   ├─ VmSessionAttach                 job.attach 计划、流缺口与 seq 去重（纯函数）
│   ├─ VmRestartPolicy                 异常退出有限自动重启策略（纯逻辑）
│   ├─ VmMetrics                       VmBootTimings / VmCrashInfo / VmRuntimeMetrics / /proc 解析与采样
│   ├─ VmDiagnostics                   日志尾部、crashes.jsonl、诊断 zip 导出
│   ├─ VmImageManager (RootfsVmImageManager) / DataDiskLayout   VmPaths、manifest、系统盘与数据盘
│   ├─ WorkspaceShareManager           Android 9p 共享目录准备与权限检查
│   ├─ PortForwardManager (PersistentPortForwardManager)  端口规则持久化与 QMP hostfwd
│   └─ QemuPhase0Protocol / SparseFileCopy / QemuVmRuntime 辅助
└─ runtime/
    ├─ LinuxRuntime                    统一运行时接口（上层只依赖它）
    ├─ LinuxRuntimeHost                宿主门面：下载/安装、自动启动、工具与终端接线、保活
    ├─ RuntimeManager / DefaultRuntimeRouter  状态发布与引擎路由（仅 QEMU_VM）
    ├─ VmCommandRunner                 把 ExecSession 事件收集为 VmCommandResult
    ├─ RuntimeModels / RuntimePolicies 状态、配置、错误码、性能/共存策略、端口登记
    └─ VmKeepAliveService              后台保活前台服务（specialUse / linux_vm_keepalive）
```

## 2. 统一运行时接口（`LinuxRuntime`）

```kotlin
interface LinuxRuntime {
    val engine: RuntimeEngine                 // 仅 QEMU_VM
    val state: StateFlow<RuntimeState>

    suspend fun start(): Result<Unit>
    suspend fun stop(graceful: Boolean = true): Result<Unit>
    suspend fun restart(): Result<Unit>       // stop(graceful=true) 后 start()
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
```

`ExecRequest`/`PtyRequest` 的 `engine`/`EnginePreference` 参数保留但忽略，命令统一进入 QEMU 虚拟机。

### 2.1 状态与错误码

- `RuntimeState`：`NotInstalled` / `Stopped(sinceMs)` / `Preparing(phase, detail)` / `Booting(startedAtMs, elapsedMs)` / `Ready(startedAtMs, imageVersion, workspaceMode)` / `Degraded(reason, sinceMs)` / `Stopping(graceful)` / `Error(code, message, recoverable, detail)`。
- `PreparePhase`：`LOCKING`、`VERIFYING_IMAGES`、`CHECKING_DISKS`、`PREPARING_WORKSPACE`、`STARTING_QEMU`。
- `RuntimeErrorCode`：`IMAGE_MISSING`、`IMAGE_CORRUPT`、`DISK_FULL`、`DISK_ALLOC_FAILED`、`QEMU_LAUNCH_FAILED`、`QEMU_CRASHED`、`BOOT_TIMEOUT`、`AGENT_TIMEOUT`、`AGENT_DISCONNECTED`、`WORKSPACE_UNAVAILABLE`、`WORKSPACE_MOUNT_FAILED`、`STOPPED_BY_USER`、`HOST_KILLED`。

### 2.2 执行事件与会话

```kotlin
sealed interface ExecEvent {
    data class Started(val jobId: String, val pid: Int) : ExecEvent
    data class Stdout(val bytes: ByteArray) : ExecEvent
    data class Stderr(val bytes: ByteArray) : ExecEvent
    data class Exited(val exitCode: Int, val signal: Int? = null) : ExecEvent
    data class OutputGap(val stream: String, val lostBytes: Long) : ExecEvent
    data class Error(val code: String, val message: String) : ExecEvent
}
data class ExecExit(val exitCode: Int, val signal: Int? = null)

interface ExecSession {
    val id: String; val engine: RuntimeEngine; val jobId: String?
    val events: Flow<ExecEvent>
    suspend fun writeStdin(bytes: ByteArray); suspend fun closeStdin()
    suspend fun resize(cols: Int, rows: Int); suspend fun signal(signal: String)
    suspend fun awaitExit(): ExecExit; suspend fun cancel()
}
interface PtySession : ExecSession
```

`QemuExecSession` 额外提供恢复接口（实现 `ExecSession` / `PtySession`）：

| 成员 | 说明 |
| --- | --- |
| `isFinished(): Boolean` | 是否已终结（退出/失败） |
| `needsReattach(): Boolean` | 因 Agent 断线暂停、等待重新附着 |
| `suspend fun reattach(timeoutMs: Long = 10_000): Boolean` | 上报 `lastStdoutSeq/lastStderrSeq` 调 `job.attach`，补发环形缓冲数据（不足时发 `OutputGap`），重新订阅流并继续等待退出；`finished` 后返回 true |
| `fun fail(message: String)` | 运行时停止/崩溃时终结会话，发送 `Error` + `Exited(-1)` |

## 3. QemuVmRuntime

```kotlin
class QemuVmRuntime(
    configProvider: () -> RuntimeConfig,
    imageManager: RootfsVmImageManager,
    shareManager: WorkspaceShareManager,
    portManager: PersistentPortForwardManager,
    diagnostics: VmDiagnostics,
    policy: PerformancePolicy,
    coexistence: CoexistencePolicy,
    launcher: QemuLauncher,
    qmp: QmpClient,
    agent: GuestAgentClient,
    scope: CoroutineScope,
    registry: PortRegistry,
    metricsProvider: () -> RuntimeMetrics,
) : LinuxRuntime
```

除 `LinuxRuntime` 外新增/约定行为：

| API / 行为 | 说明 |
| --- | --- |
| `suspend fun refreshStatus()` | 校验已安装镜像/数据盘并刷新状态（`NotInstalled`/`Stopped`/`Error`） |
| `suspend fun metrics(): VmRuntimeMetrics` | 指标快照（见 3.3） |
| `suspend fun recentCrashes(limit: Int = 10): List<VmCrashInfo>` | 最近崩溃记录（按时间倒序） |
| `suspend fun dataDiskBytes(): Long` / `suspend fun resizeDataDisk(newSizeBytes: Long): Result<String>` | 查看/在线扩容数据盘 |
| `suspend fun setBalloon(targetBytes: Long)` / `pause()` / `resume()` | QMP 气球与暂停恢复（能力探测前置） |
| `attachJob(jobId)` | 已存在活跃会话则复用（detached 时先 reattach），否则 `job.attach(lastStdoutSeq=0)` 新建会话并登记 |
| 自动重启 | 非预期退出 → `VmRestartPolicy.nextRestartDelayMs()`（3 次/10 分钟、2s→4s→8s 封顶 30s）；`Preparing(STARTING_QEMU,"…自动重启（n/3）")` → 退避后 `doStart()`；超限/不可恢复错误 → `Error(QEMU_CRASHED …)`；用户 stop/start 取消重启并重置计数 |
| 心跳/恢复 | 5s 一次 `agent.ping` 并记录 RTT；连续 3 次失败 → `Degraded`；`agent.connect()` 重连成功 → `Ready` 并调用 `reattachSessions()`（重试 detached 会话） |
| 会话登记 | `startAgentExec`/`attachJob` 创建的 `QemuExecSession` 进入 `activeSessions: ConcurrentHashMap<jobId, QemuExecSession>`，结束回调自动移除；停止/崩溃/启动失败统一 `failActiveSessions(reason)` |

### 3.1 `QemuLauncher` / `QmpClient` / `GuestAgentClient`

```kotlin
interface QemuLauncher {
    fun buildSpec(config: RuntimeConfig, paths: VmPaths, extraArgs: List<String>, shareRoot: File): QemuLaunchSpec
    suspend fun start(spec: QemuLaunchSpec): QemuProcess
    suspend fun stop(process: QemuProcess, graceful: Boolean, timeoutMs: Long = 15_000)
}

interface QmpClient {
    suspend fun connect(socket: File, timeoutMs: Long = 5_000)
    suspend fun queryStatus(): QmpStatus               // { running, status }
    suspend fun setBalloon(bytes: Long)
    suspend fun addHostForward(rule: PortRule): Result<Unit>   // hostfwd_add hostAddr:hostPort-:guestPort
    suspend fun removeHostForward(rule: PortRule): Result<Unit>
    suspend fun pause(): Result<Unit>; suspend fun resume(): Result<Unit>
    suspend fun quit(); suspend fun close()
}

class GuestAgentClient {
    suspend fun connect(agentSocket: File, timeoutMs: Long = 10_000): JSONObject  // WAG HELLO/HELLO_ACK，返回 hello
    suspend fun ping(payload: String, timeoutMs: Long = 5_000): String
    suspend fun request(method: String, params: JSONObject? = null, timeoutMs: Long = 15_000): JSONObject
    suspend fun requestOk(method: String, params: JSONObject? = null, timeoutMs: Long = 15_000): JSONObject
    fun stream(streamId: Int): WagStreamInbox       // frames: Flow<WagStreamFrame>
    suspend fun writeStdin(streamId: Int, bytes: ByteArray)
    suspend fun close()
}
sealed interface WagStreamFrame {
    data class Data(val bytes: ByteArray, val seq: Long = 0L) : WagStreamFrame  // seq=流内字节偏移
    data object End : WagStreamFrame
    data class Error(val message: String) : WagStreamFrame
}
```

## 4. Guest Agent 协议（WAG）

### 4.1 传输与帧格式
- 传输：QEMU virtio-serial 端口 `org.wizard.agent` ↔ 宿主 `run/agent.sock` UNIX socket。
- 帧头（大端）：`magic/flags/type/seq/streamId/requestId/length` + payload（JSON 或原始字节）；常量见 `GuestAgentProtocol` / `WagProtocol`：
  - 类型：`HELLO(1)`、`HELLO_ACK(2)`、`REQUEST(3)`、`RESPONSE(4)`、`STREAM_DATA(5)`、`STREAM_END(6)`、`EVENT(7)`、`PING/PONG`。
  - 请求以自增 `requestId` 关联响应；响应 `ok=false` 时携带 `code/message`（如 `AGENT_DISCONNECTED`、`JOB_NOT_FOUND`）。

### 4.2 RPC 方法
| 分组 | 方法 |
| --- | --- |
| Agent | `agent.hello`、`agent.ping` |
| System | `system.info`、`system.syncClock`、`system.shutdown` |
| Exec | `exec.run`、`exec.start`、`exec.write`、`exec.resize`、`exec.signal` |
| Job | `job.list`、`job.status`、`job.attach`、`job.wait` |
| FS | `fs.stat`、`fs.list`、`fs.read`、`fs.write`、`fs.rename`、`fs.delete`、`fs.mkdir` |
| Service | `service.list`、`service.status`、`service.action`、`service.logs` |
| Package | `package.index`、`package.query` |
| Proc/Net | `proc.list`、`net.listen` |
| Share | `share.status`、`share.remount` |

### 4.3 会话、缓冲与重连（`job.attach`）
- job 输出通过 guest 侧 256KB 环形缓冲保存；`STREAM_DATA` 帧头 `seq` 为流内字节起始偏移。
- `job.attach` 请求：`{ "jobId": "...", "lastStdoutSeq": Long, "lastStderrSeq": Long }`；
- `job.attach` 响应：
  ```json
  {
    "job": {"jobId":"...","pid":123,"tty":false,"state":"RUNNING|EXITED","exitCode":0,"exitSignal":null,"argv":[],"cwd":"..."},
    "stdinStreamId": 1, "stdoutStreamId": 2, "stderrStreamId": 3,
    "stdoutTailBase64": "...", "stdoutStartSeq": 4096, "stdoutGap": false,
    "stderrTailBase64": "...", "stderrStartSeq": 0, "stderrGap": false
  }
  ```
- 宿主侧续传规则（`JobAttachPlanner`，纯函数可单测）：
  - `plan(response, lastStdoutSeq, lastStderrSeq)` → `JobAttachPlan`（含 `StreamReplayPlan(replay, gapBytes, consumedBefore, consumedAfter)`）；
  - `consumed == 0`：首次附着，补发整个 tail，无 gap；
  - `0 < consumed < startSeq`：环形缓冲已覆盖不到，`gapBytes = startSeq - consumed`，补发整个 tail（运行时先发 `OutputGap`）；
  - `startSeq <= consumed < endSeq`：只补发 `tail[consumed-startSeq..]`，无重复无丢失；
  - `consumed >= endSeq`：无补发，消费指针不回退；
  - 实时帧 `gateChunk(consumed, seq, bytes)`：裁剪已交付前缀、丢弃 `endSeq <= consumed` 的重复帧、`seq > consumed` 时上报缺口并接受新数据。
- 断线期间会话保持打开（`detached=true`）；心跳重连成功后运行时自动 `reattach()`；`JOB_NOT_FOUND` 时以提示错误终结会话。

## 5. 诊断与指标接口

```kotlin
data class VmBootTimings(
    val bootedAtMs: Long, val imagePrepareMs: Long, val dataDiskMs: Long, val workspaceMs: Long,
    val qemuSpawnMs: Long, val kernelBootMs: Long, val qmpConnectMs: Long,
    val agentHandshakeMs: Long, val dataLayoutMs: Long, val portRestoreMs: Long, val totalMs: Long,
)
data class VmCrashInfo(
    val atMs: Long, val exitCode: Int, val stateBefore: String, val uptimeMs: Long,
    val attempt: Int, val restartDelayMs: Long?, val message: String, val detail: String,
)
data class VmRuntimeMetrics(
    val stateLabel: String, val pid: Int?, val hostRssBytes: Long?, val hostCpuPercent: Float?,
    val guestMemoryTotalBytes: Long?, val guestMemoryAvailableBytes: Long?,
    val guestDiskDataUsedBytes: Long?, val guestDiskDataTotalBytes: Long?, val guestUptimeMs: Long?,
    val portRuleCount: Int, val activeSessionCount: Int,
    val agentRttMs: Long?, val restartsInWindow: Int,
    val lastBoot: VmBootTimings?, val lastCrash: VmCrashInfo?,
)
```

- `VmDiagnostics`：
  - `suspend fun logs(tail: Int = 200): List<RuntimeLogEntry>`；
  - `suspend fun recordCrash(info: VmCrashInfo): Boolean`（追加 `crashes.jsonl`，最多 50 条）；
  - `suspend fun recentCrashes(limit: Int = 10): List<VmCrashInfo>`；
  - `suspend fun exportDiagnostics(summaryExtra: JSONObject? = null): Result<File>` → `diagnostics/wmb-vm-diagnostics-<ts>.zip`，包含 `summary.json`、`manifest.json`、`port-rules.json`、`crashes.jsonl`、`logs/{qemu,serial,agent,launch}` 尾部。
- `HostProcMetrics` / `HostProcessSampler`：解析 `/proc/<pid>/statm`（RSS 页数）与 `/proc/<pid>/stat`（utime+stime ticks），按相邻采样时间差计算 CPU%。
- `VmRestartPolicy`：`nextRestartDelayMs(nowMs)`、`attemptsInWindow(nowMs)`、`history(nowMs)`、`reset()`；常量 `DEFAULT_MAX_RESTARTS=3`、`DEFAULT_WINDOW_MS=600_000`、`DEFAULT_BASE_DELAY_MS=2_000`、`DEFAULT_MAX_DELAY_MS=30_000`。

## 6. 宿主门面（`LinuxRuntimeHost`）关键接口

| 接口 | 说明 |
| --- | --- |
| `onAppStarted()` / `ensureProvisionedAsync()` / `ensureVmReady()` | 应用启动自动拉起 VM；未安装时保持下载入口；工具调用自动等待/启动 VM |
| `install()` / `cancelInstall()` / `refreshState()` | 系统镜像下载/升级（先停 VM、替换 system.ext4、再启动并初始化记忆库） |
| `startVm()` / `stopVm()` / `runSelfCheck()` | UI 与自检入口 |
| `syncBackgroundKeepAlive()` | 按 `qemu.state` 同步 `PARTIAL_WAKE_LOCK`（`wmb:qemu-vm`）与 `VmKeepAliveService`；状态收集器每次变化与 Activity 回前台调用 |
| `run(command, timeoutMs)` / `runUnprivileged(...)` / `openCommand(...)` / `openInteractive(...)` | 全部通过 `qemu.exec` 进入虚拟机执行 |
| `execRaw` / `writeBytes` / `readBytes` 等 | 经 Guest Agent `fs.*` 与 `exec` 访问 guest 文件 |
| `shutdown()` | 释放保活资源并关闭所有终端会话 |

`VmKeepAliveService`：`onStartCommand` 创建通知渠道 `wmb_vm_keepalive` 并 `startForeground(NOTIFICATION_ID=0x5721, notification, FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`（Android 14+ 带类型重载）；`onDestroy` 移除前台通知；`START_NOT_STICKY`。

## 7. 持久化模型

### 7.1 `files/linux-vm/` 目录
```text
manifest.json / port-rules.json / system.marker.json
images/<version>/...  disks/system.ext4  disks/data.ext4  backups/...
run/{qmp.sock,agent.sock,vm.pid}
logs/{launch.txt,qemu.log,serial.log,agent.log}
diagnostics/{crashes.jsonl,wmb-vm-diagnostics-<ts>.zip}
```
常量（`VmPathConstants`）：`ROOT_DIR="linux-vm"`、`DEFAULT_WORKSPACE_GUEST="/root"`、`HOSTSHARE_GUEST="/mnt/host"`、`DATA_MOUNT="/data"`、`AGENT_PORT_NAME="org.wizard.agent"`、`DATA_DISK_LABEL="wmb-data"`、`SYSTEM_DISK_LABEL="wmb-system"`。

### 7.2 `port-rules.json`
`[{ "id":"...", "proto":"tcp", "hostAddr":"127.0.0.1", "hostPort":18080, "guestPort":8080, "workspaceId":"default", "enabled":true }]`（`PortRule`）；启动时 `restoreAll()` 逐条 `qmp.addHostForward`，失败自动移除该条规则。

### 7.3 `crashes.jsonl`
每行一个 `VmCrashInfo` JSON：`atMs/exitCode/stateBefore/uptimeMs/attempt/restartDelayMs/message/detail`。

## 8. 测试与验证入口

- 单测（`app/src/test/java/com/wizard/wmb/linux/...`）：
  - `qemu/VmRecoveryTest`：`JobAttachPlanner` 补发/缺口/去重、`VmRestartPolicy` 上限与退避、`HostProcMetrics` 解析与采样、`VmDiagnostics` 崩溃记录与 zip 导出、`VmMetrics` JSON。
  - 既有 `QemuVmRuntimeTest` / `QmpClientTest` / `PortForwardManagerTest` 等保持通过。
- 构建验证：`JAVA_HOME=/home/user/jdk17 ANDROID_HOME=/home/user/Android/Sdk ./gradlew :app:testDebugUnitTest :app:assembleRelease`。