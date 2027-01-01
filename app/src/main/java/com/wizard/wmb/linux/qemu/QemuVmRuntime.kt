package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.runtime.CoexistencePolicy
import com.wizard.wmb.linux.runtime.DataKind
import com.wizard.wmb.linux.runtime.DataOwner
import com.wizard.wmb.linux.runtime.ExecEvent
import com.wizard.wmb.linux.runtime.ExecExit
import com.wizard.wmb.linux.runtime.ExecRequest
import com.wizard.wmb.linux.runtime.ExecSession
import com.wizard.wmb.linux.runtime.FileStat
import com.wizard.wmb.linux.runtime.JobInfo
import com.wizard.wmb.linux.runtime.JobState
import com.wizard.wmb.linux.runtime.LinuxRuntime
import com.wizard.wmb.linux.runtime.PackageProbeResult
import com.wizard.wmb.linux.runtime.PerformancePolicy
import com.wizard.wmb.linux.runtime.PortForwardRequest
import com.wizard.wmb.linux.runtime.PortOwnerKind
import com.wizard.wmb.linux.runtime.PortRegistry
import com.wizard.wmb.linux.runtime.PortRule
import com.wizard.wmb.linux.runtime.PreparePhase
import com.wizard.wmb.linux.runtime.ProcessInfo
import com.wizard.wmb.linux.runtime.PtyRequest
import com.wizard.wmb.linux.runtime.PtySession
import com.wizard.wmb.linux.runtime.ResourceController
import com.wizard.wmb.linux.runtime.RuntimeConfig
import com.wizard.wmb.linux.runtime.RuntimeEngine
import com.wizard.wmb.linux.runtime.RuntimeErrorCode
import com.wizard.wmb.linux.runtime.RuntimeInspection
import com.wizard.wmb.linux.runtime.RuntimeLogEntry
import com.wizard.wmb.linux.runtime.RuntimeMetrics
import com.wizard.wmb.linux.runtime.RuntimeState
import com.wizard.wmb.linux.runtime.ServiceAction
import com.wizard.wmb.linux.runtime.ServiceInfo
import com.wizard.wmb.linux.runtime.WorkspaceShareMode
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.io.RandomAccessFile
import com.wizard.wmb.util.Base64Codec
import java.util.concurrent.ConcurrentHashMap

/** 从 vm.pid 文本解析正整数 pid；非法内容返回 null，绝不把脏文件当成可 kill 的目标。 */
internal fun parseVmPid(text: String): Int? =
    text.trim().toIntOrNull()?.takeIf { it > 1 && it != Int.MAX_VALUE }

/** 通过 /proc/<pid>/cmdline 判断目标是否确实是 QEMU，避免 PID 复用后误杀其他进程。 */
internal fun looksLikeQemuCmdline(cmdline: String): Boolean {
    val normalized = cmdline.replace('\u0000', ' ').lowercase()
    return normalized.contains("libqemu-system-aarch64") || normalized.contains("qemu-system-aarch64")
}

private class VmStartException(
    val code: RuntimeErrorCode,
    message: String,
    val detail: String? = null,
) : IllegalStateException(message)

/**
 * QEMU 虚拟机运行时门面与状态机（Phase 1 系统层 MVP）。
 *
 * 状态：NotInstalled / Stopped / Preparing / Booting / Ready / Degraded / Stopping / Error。
 * 不直接向 UI 暴露 QMP / Guest Agent 细节；QEMU 是当前唯一运行引擎。
 */
class QemuVmRuntime(
    private val configProvider: () -> RuntimeConfig,
    private val imageManager: VmImageManager,
    private val shareManager: WorkspaceShareManager,
    private val portManager: PortForwardManager,
    private val diagnostics: VmDiagnostics,
    private val policy: PerformancePolicy,
    private val coexistence: CoexistencePolicy,
    private val launcher: QemuLauncher,
    private val qmp: QmpClient,
    private val agent: GuestAgentClient,
    private val scope: CoroutineScope,
    private val registry: PortRegistry? = null,
    private val metricsProvider: () -> RuntimeMetrics = { RuntimeMetrics() },
) : LinuxRuntime, ResourceController {

    override val engine: RuntimeEngine = RuntimeEngine.QEMU_VM
    private val _state = MutableStateFlow<RuntimeState>(RuntimeState.NotInstalled)
    override val state: StateFlow<RuntimeState> = _state.asStateFlow()

    private val opMutex = Mutex()
    private var process: QemuProcess? = null
    private var instanceLockChannel: FileChannel? = null
    private var instanceLock: FileLock? = null
    @Volatile private var backgroundPaused = false
    @Volatile private var memoryReclaimed = false
    private var heartbeatJob: Job? = null
    private var exitWatcherJob: Job? = null
    private var restartJob: Job? = null
    private var activeConfig: RuntimeConfig = configProvider()
    private var activeImageVersion: String = "rootfs"
    private var lastReadyStartedAt: Long = 0L

    /** VM 内所有 TCP 监听端口自动映射到本机 127.0.0.1 的发现引擎（零配置，无需用户手动添加）。 */
    private val autoPortEngine: AutoPortForwardEngine by lazy {
        AutoPortForwardEngine(
            backend = GuestAutoPortBackend(agent, qmp),
            portManager = portManager,
            runtimeConfig = { activeConfig },
            scope = scope,
            workspaceId = { activeConfig.workspaceId.ifBlank { "default" } },
            isVmReady = { _state.value is RuntimeState.Ready || _state.value is RuntimeState.Degraded },
            logger = { message -> WizardLogger.w("AutoPortForward", message) },
        )
    }

    /** 自动重启策略：3 次/10 分钟，指数退避。用户主动停止后关闭。 */
    private val restartPolicy = VmRestartPolicy()
    @Volatile private var autoRestartEnabled = false

    /** 活跃 Guest 会话；Guest Agent 重连后按 jobId 重新附着，恢复未完成的输出流。 */
    private val activeSessions = ConcurrentHashMap<String, QemuExecSession>()

    private val procSampler = HostProcessSampler()
    @Volatile private var lastBootTimings: VmBootTimings? = null
    @Volatile private var lastReadyGuestUptimeMs: Long = -1L
    @Volatile private var lastCrashInfo: VmCrashInfo? = null
    @Volatile private var lastHeartbeatRttMs: Long? = null

    /** 启动前调用一次，把初始状态从 NotInstalled 校正为 Stopped；不自动启动 VM。 */
    suspend fun refreshStatus() = withContext(Dispatchers.IO) {
        val status = imageManager.status()
        val current = _state.value
        if (!status.installed) {
            if (current is RuntimeState.NotInstalled || current is RuntimeState.Stopped) {
                _state.value = RuntimeState.NotInstalled
            }
        } else if (current is RuntimeState.NotInstalled) {
            activeImageVersion = status.activeVersion ?: "rootfs"
            _state.value = RuntimeState.Stopped(System.currentTimeMillis())
        }
    }

    override suspend fun start(): Result<Unit> = opMutex.withLock {
        if (_state.value is RuntimeState.Ready) return@withLock Result.success(Unit)
        if (_state.value is RuntimeState.Preparing || _state.value is RuntimeState.Booting) {
            return@withLock Result.failure(IllegalStateException("虚拟机正在启动，请稍候"))
        }
        if (process?.exitCodeFlow?.value == null && process != null) {
            return@withLock Result.failure(IllegalStateException("虚拟机进程仍在运行：${_state.value}"))
        }
        // 用户显式启动：清空自动重启计数与待执行的退避任务
        restartJob?.cancel()
        restartJob = null
        autoRestartEnabled = false
        restartPolicy.reset()
        try {
            doStart()
            Result.success(Unit)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            WizardLogger.w("QemuVmRuntime", "虚拟机启动失败：${t.message}", t)
            cleanupFailedStart()
            val code = (t as? VmStartException)?.code ?: RuntimeErrorCode.QEMU_LAUNCH_FAILED
            val detail = (t as? VmStartException)?.detail ?: logTail()
            _state.value = RuntimeState.Error(code, t.message ?: "虚拟机启动失败", recoverable = true, detail = detail)
            Result.failure(t)
        }
    }

    private suspend fun doStart() {
        val startedAt = System.currentTimeMillis()
        val requested = configProvider()
        _state.value = RuntimeState.Preparing(PreparePhase.LOCKING, "单实例检查")
        val paths = imageManager.paths()
        listOf(paths.runDir, paths.logsDir).forEach { it.mkdirs() }
        acquireInstanceLock(paths)
        // 孤儿 QEMU 可能仍占用磁盘/端口：拿到单实例锁后第一时间清理，避免后续准备步骤与旧进程冲突。
        reapOrphanQemu(paths)
        val status = imageManager.status()
        if (!status.installed) {
            _state.value = RuntimeState.Preparing(PreparePhase.VERIFYING_IMAGES, "准备单一 rootfs 与 QEMU 系统盘")
            imageManager.prepare { phase, done, total ->
                val detail = if (total > 0 && phase == ImageInstallPhase.DOWNLOADING) {
                    phase.label + " " + (done * 100 / total) + "%"
                } else {
                    phase.label
                }
                _state.value = RuntimeState.Preparing(PreparePhase.VERIFYING_IMAGES, detail)
            }.getOrElse { throw VmStartException(RuntimeErrorCode.IMAGE_MISSING, "准备 QEMU 运行时失败：${it.message}", logTail()) }
            activeImageVersion = imageManager.status().activeVersion ?: "rootfs"
        } else {
            activeImageVersion = status.activeVersion ?: "rootfs"
        }
        val imageReadyAt = System.currentTimeMillis()

        _state.value = RuntimeState.Preparing(PreparePhase.CHECKING_DISKS, "检查数据盘")
        imageManager.ensureDataDisk(requested.dataDiskSizeBytes)
            .getOrElse { throw VmStartException(RuntimeErrorCode.DISK_ALLOC_FAILED, "准备数据盘失败：${it.message}") }
        val dataDiskReadyAt = System.currentTimeMillis()

        _state.value = RuntimeState.Preparing(PreparePhase.PREPARING_WORKSPACE, requested.workspaceMode.label())
        when (val access = shareManager.checkAccess(requested.workspaceMode)) {
            ShareAccess.Available -> Unit
            is ShareAccess.Unavailable -> throw VmStartException(RuntimeErrorCode.WORKSPACE_UNAVAILABLE, access.reason)
        }
        shareManager.prepare(requested.workspaceMode)
            .getOrElse { throw VmStartException(RuntimeErrorCode.WORKSPACE_UNAVAILABLE, "工作区准备失败：${it.message}") }

        val metrics = metricsProvider()
        val tunedByPolicy = policy.beforeStart(requested, metrics)
        val effective = coexistence.adjustForCoexistence(tunedByPolicy, metrics)
        activeConfig = effective
        val workspaceReadyAt = System.currentTimeMillis()

        paths.qmpSocket.delete()
        paths.agentSocket.delete()
        paths.serialLog.delete()
        paths.qemuLog.delete()

        val shareRoot = shareManager.engineShareRoot(effective.workspaceMode, RuntimeEngine.QEMU_VM)
        val spec = launcher.buildSpec(effective, paths, emptyList(), shareRoot)
        File(paths.logsDir, "launch.txt").writeText(
            buildString {
                appendLine("startedAtMs=" + System.currentTimeMillis())
                appendLine("version=" + activeImageVersion)
                appendLine("workspaceMode=" + effective.workspaceMode.id)
                appendLine("workspaceRoot=" + shareRoot.absolutePath)
                appendLine(spec.argv.joinToString("\n"))
            },
        )
        _state.value = RuntimeState.Preparing(
            PreparePhase.STARTING_QEMU,
            "${effective.vcpu} vCPU · ${effective.memoryMb} MB",
        )
        val launchedAt = System.currentTimeMillis()
        val launched = try {
            launcher.start(spec)
        } catch (t: Throwable) {
            throw VmStartException(RuntimeErrorCode.QEMU_LAUNCH_FAILED, "QEMU 进程启动失败：${t.message}", logTail())
        }
        val spawnedAt = System.currentTimeMillis()
        process = launched
        runCatching { paths.pidFile.writeText(launched.pid.toString()) }
            .onFailure { WizardLogger.w("QemuVmRuntime", "写入 vm.pid 失败：${it.message}") }
        _state.value = RuntimeState.Booting(launchedAt, 0L)
        startExitWatcher(launched)

        // QMP 建连与状态确认
        val qmpStartedAt = System.currentTimeMillis()
        val qmpReadyAt = try {
            withTimeout(10_000) {
                qmp.connect(paths.qmpSocket, 8_000)
                val qmpStatus = withTimeout(5_000) { qmp.queryStatus() }
                if (!qmpStatus.running) {
                    throw VmStartException(RuntimeErrorCode.QEMU_LAUNCH_FAILED, "QEMU 已启动但未处于 running：${qmpStatus.status}")
                }
                System.currentTimeMillis()
            }
        } catch (t: VmStartException) {
            throw t
        } catch (t: Throwable) {
            throw VmStartException(RuntimeErrorCode.QEMU_LAUNCH_FAILED, "QMP 建连失败：${t.message}", logTail())
        }

        // 以 Guest Agent 握手作为唯一启动完成信号。serial.log 由 QEMU 启动阶段写入，
        // 实际设备上可能被宿主存储/调度拖到就绪后几十秒才可见；Guest Agent 的
        // virtio 端口一旦打开即可完成握手，不再让 guest 陪着等串口文件。
        val agentConnectStartedAt = System.currentTimeMillis()
        val hello = connectAgentForBoot(launched, paths.agentSocket, launchedAt, agentConnectStartedAt + BOOT_TIMEOUT_MS)
        val agentReadyAt = System.currentTimeMillis()
        lastReadyGuestUptimeMs = hello.optLong("uptimeMs", -1L)
        val workspaceMounted = hello.optBoolean("workspaceMounted", true)
        val dataMounted = hello.optBoolean("dataMounted", true)
        if (!workspaceMounted) {
            throw VmStartException(RuntimeErrorCode.WORKSPACE_MOUNT_FAILED, "guest 9p 共享工作区挂载失败", logTail())
        }
        // 快启成功时 guest 已在 Agent 就绪前完成数据盘 bind，但 boot=fast 只说明流程
        // 走过，不能证明挂载真实成功。直接向 guest 核对 /proc/mounts：完整则跳过
        // 宿主重建，缺失则执行幂等布局脚本兜底（兼容旧镜像与残留 /data/.wmb-layout）。
        if (dataMounted && guestDataLayoutHealthy()) {
            WizardLogger.i("QemuVmRuntime", "guest 数据盘 bind 布局已完整，跳过宿主重建")
        } else {
            prepareGuestDataDisk(dataMounted)
        }
        val dataLayoutReadyAt = System.currentTimeMillis()
        runCatching {
            agent.requestOk(
                GuestAgentProtocol.METHOD_SYSTEM_SYNC_CLOCK,
                JSONObject().put("utcMs", System.currentTimeMillis()),
                timeoutMs = 5_000,
            )
        }

        // 恢复持久化的端口转发规则
        val restored = portManager.restoreAll().getOrDefault(emptyList())
        for (rule in restored) {
            if (!rule.enabled) continue
            val added = qmp.addHostForward(rule)
            if (added.isFailure) {
                WizardLogger.w("QemuVmRuntime", "恢复端口转发失败：${rule.id} ${added.exceptionOrNull()?.message}")
                runCatching { portManager.remove(rule.id) }
            }
        }
        val portsRestoredAt = System.currentTimeMillis()

        val now = System.currentTimeMillis()
        lastReadyStartedAt = now
        lastBootTimings = VmBootTimings(
            bootedAtMs = now,
            imagePrepareMs = imageReadyAt - startedAt,
            dataDiskMs = dataDiskReadyAt - imageReadyAt,
            workspaceMs = workspaceReadyAt - dataDiskReadyAt,
            qemuSpawnMs = spawnedAt - launchedAt,
            kernelBootMs = (agentReadyAt - launchedAt).coerceAtLeast(0L),
            qmpConnectMs = (qmpReadyAt - qmpStartedAt).coerceAtLeast(0L),
            agentHandshakeMs = 0L,
            dataLayoutMs = (dataLayoutReadyAt - agentReadyAt).coerceAtLeast(0L),
            portRestoreMs = (portsRestoredAt - dataLayoutReadyAt).coerceAtLeast(0L),
            totalMs = now - startedAt,
        )
        lastHeartbeatRttMs = null
        autoRestartEnabled = true
        _state.value = RuntimeState.Ready(
            startedAtMs = launchedAt,
            imageVersion = activeImageVersion,
            workspaceMode = effective.workspaceMode,
        )
        startHeartbeat()
        autoPortEngine.start()
        policy.onStateChanged(_state.value, metricsProvider())
        WizardLogger.i("QemuVmRuntime", "QEMU 虚拟机就绪：${now - launchedAt}ms，image=$activeImageVersion，mode=${effective.workspaceMode.id}")
    }

    /**
     * 每次启动后重建数据盘持久化布局（MySQL/PostgreSQL/网站/配置/内置记忆库 bind mount），
     * 并兼容 1.3.0 旧数据盘模板缺少标记、旧 Guest Agent 误报 dataMounted=false 的情况。
     * 绑定挂载不跨重启保留，但数据保存在 /data，脚本幂等执行即可恢复。
     */
    private suspend fun prepareGuestDataDisk(reportedDataMounted: Boolean) {
        if (!reportedDataMounted) {
            WizardLogger.i("QemuVmRuntime", "guest 报告 dataMounted=false，执行数据盘修复与布局重建")
        }
        val result = runCatching {
            agent.requestOk(
                GuestAgentProtocol.METHOD_EXEC_RUN,
                JSONObject()
                    .put("argv", JSONArray().put("/bin/sh").put("-c").put(DataDiskLayout.SCRIPT))
                    .put("timeoutMs", 30_000),
                timeoutMs = 45_000,
            )
        }.getOrElse { error ->
            throw VmStartException(
                RuntimeErrorCode.DISK_ALLOC_FAILED,
                "guest 数据盘布局初始化失败：${error.message ?: error.javaClass.simpleName}",
                logTail(),
            )
        }
        val exitCode = result.optInt("exitCode", -1)
        if (exitCode != 0) {
            val detail = result.optString("stderr").ifBlank { result.optString("stdout") }.trim().takeLast(500)
            throw VmStartException(
                RuntimeErrorCode.DISK_ALLOC_FAILED,
                "guest 数据盘持久化目录挂载失败（退出码 $exitCode）" + if (detail.isNotEmpty()) "：$detail" else "",
                logTail(),
            )
        }
        val info = runCatching {
            agent.requestOk(GuestAgentProtocol.METHOD_SYSTEM_INFO, timeoutMs = 8_000)
        }.getOrNull()
        if (info?.optBoolean("dataMounted", false) != true) {
            throw VmStartException(RuntimeErrorCode.DISK_ALLOC_FAILED, "guest 数据盘挂载状态确认失败", logTail())
        }
        WizardLogger.i("QemuVmRuntime", "guest 数据盘持久化布局已就绪")
    }

    /**
     * 在 boot 超时窗口内反复尝试 Guest Agent 握手。QEMU 的 virtio-serial 在 guest
     * 打开端口前不会消费宿主发来的 HELLO（数据留在 socket 缓冲），所以连接越早越好；
     * 每次用短 hello 超时防止旧镜像/慢启动长时间卡死，同时保留 QEMU 崩溃感知。
     */
    private suspend fun connectAgentForBoot(
        launched: QemuProcess,
        agentSocket: File,
        bootStartedAt: Long,
        deadline: Long,
    ): JSONObject {
        var last: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            val exit = launched.exitCodeFlow.value
            if (exit != null) {
                throw VmStartException(
                    RuntimeErrorCode.QEMU_CRASHED,
                    "QEMU 在启动阶段退出（exit=$exit）",
                    logTail(),
                )
            }
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            val probeTimeout = minOf(AGENT_HELLO_PROBE_MS, remaining)
            try {
                return withTimeout(remaining) {
                    agent.connect(
                        agentSocket,
                        timeoutMs = minOf(2_000L, remaining),
                        helloTimeoutMs = probeTimeout,
                    )
                }
            } catch (t: TimeoutCancellationException) {
                last = t
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                last = t
            }
            runCatching { agent.close() }
            val now = System.currentTimeMillis()
            _state.value = RuntimeState.Booting(bootStartedAt, (now - bootStartedAt).coerceAtLeast(0L))
            delay(150)
        }
        throw VmStartException(
            RuntimeErrorCode.AGENT_TIMEOUT,
            "Guest Agent 未就绪：等待 ${BOOT_TIMEOUT_MS / 1000}s 超时" +
                (last?.message?.let { "（$it）" } ?: ""),
            logTail(),
        )
    }

    /** 校验 guest 当前 /proc/mounts 是否已完成数据盘 bind 布局。 */
    private suspend fun guestDataLayoutHealthy(): Boolean {
        val result = runCatching {
            agent.requestOk(
                GuestAgentProtocol.METHOD_EXEC_RUN,
                JSONObject()
                    .put("argv", JSONArray().put("/bin/sh").put("-c").put(DataDiskLayout.VERIFY_SCRIPT))
                    .put("timeoutMs", 8_000),
                timeoutMs = 12_000,
            )
        }.getOrNull() ?: return false
        if (result.optInt("exitCode", -1) == 0) return true
        val detail = result.optString("stdout").trim().take(300)
        if (detail.isNotEmpty()) {
            WizardLogger.i("QemuVmRuntime", "guest 数据盘 bind 布局不完整，准备重建：$detail")
        }
        return false
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            var failures = 0
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                val current = _state.value
                if (current !is RuntimeState.Ready && current !is RuntimeState.Degraded) break
                // 息屏低功耗暂停期间 vCPU 停止，guest 无法响应心跳；跳过探测避免误判 Degraded。
                if (backgroundPaused) {
                    failures = 0
                    continue
                }
                val pingStarted = System.currentTimeMillis()
                val ok = runCatching { agent.ping("hb", 4_000); true }.getOrDefault(false)
                if (ok) {
                    failures = 0
                    lastHeartbeatRttMs = System.currentTimeMillis() - pingStarted
                    if (_state.value is RuntimeState.Degraded) {
                        _state.value = RuntimeState.Ready(
                            startedAtMs = lastReadyStartedAt,
                            imageVersion = activeImageVersion,
                            workspaceMode = activeConfig.workspaceMode,
                        )
                        replayManualPortRules()
                        reattachSessions()
                    } else if (hasDetachedSessions()) {
                        // 上一次断线期间恢复失败的会话在后续心跳里继续重试
                        reattachSessions()
                    }
                    continue
                }
                failures++
                if (failures >= 3 && _state.value is RuntimeState.Ready) {
                    _state.value = RuntimeState.Degraded("Guest Agent 心跳超时", System.currentTimeMillis())
                    WizardLogger.w("QemuVmRuntime", "Guest Agent 心跳连续超时，进入 Degraded 并尝试重连")
                }
                if (_state.value is RuntimeState.Degraded) {
                    val connectStarted = System.currentTimeMillis()
                    val reconnected = runCatching {
                        agent.connect(imageManager.paths().agentSocket, 3_000)
                        true
                    }.getOrDefault(false)
                    if (reconnected) {
                        failures = 0
                        lastHeartbeatRttMs = System.currentTimeMillis() - connectStarted
                        _state.value = RuntimeState.Ready(
                            startedAtMs = lastReadyStartedAt,
                            imageVersion = activeImageVersion,
                            workspaceMode = activeConfig.workspaceMode,
                        )
                        replayManualPortRules()
                        reattachSessions()
                        WizardLogger.i("QemuVmRuntime", "Guest Agent 重连成功，恢复 Ready")
                    }
                }
            }
        }
    }

    private fun hasDetachedSessions(): Boolean = activeSessions.values.any { it.needsReattach() }

    /** Guest Agent 重连后按已消费 seq 重新附着仍然存活的 job，补齐断线期间丢失的输出。 */
    private suspend fun reattachSessions() {
        val sessions = activeSessions.values.toList()
        if (sessions.isEmpty()) return
        var restored = 0
        for (session in sessions) {
            val jobId = session.jobId ?: continue
            if (!session.needsReattach()) continue
            val ok = runCatching { session.reattach() }.getOrElse { error ->
                if ((error as? GuestAgentException)?.code == "JOB_NOT_FOUND") {
                    session.fail("Guest Agent 重连后未找到任务 $jobId，任务已随旧连接丢失")
                } else {
                    WizardLogger.w("QemuVmRuntime", "重新附着会话 $jobId 失败：${error.message ?: error.javaClass.simpleName}")
                }
                false
            }
            if (ok) restored++
        }
        if (restored > 0) WizardLogger.i("QemuVmRuntime", "Guest Agent 重连后已恢复 $restored/${sessions.size} 个会话")
    }

    private fun failActiveSessions(reason: String) {
        val sessions = activeSessions.values.toList()
        activeSessions.clear()
        sessions.forEach { runCatching { it.fail(reason) } }
    }

    private fun releaseActiveSessions() {
        activeSessions.clear()
    }

    private fun startExitWatcher(launched: QemuProcess) {
        exitWatcherJob?.cancel()
        exitWatcherJob = scope.launch(Dispatchers.IO) {
            val code = launched.exitCodeFlow.first { it != null } ?: return@launch
            if (process !== launched) return@launch
            val current = _state.value
            if (current is RuntimeState.Stopping || current is RuntimeState.Stopped || current is RuntimeState.Error) return@launch
            process = null
            heartbeatJob?.cancel()
            autoPortEngine.stop()
            runCatching { agent.close() }
            runCatching { qmp.close() }
            releasePortLeases()
            deletePidFile()
            releaseInstanceLock()
            backgroundPaused = false
            memoryReclaimed = false
            failActiveSessions("QEMU 进程异常退出（exit=$code）")
            handleUnexpectedExit(code, current)
        }
    }

    /**
     * QEMU 在运行期非预期退出：写入崩溃诊断记录，按 [VmRestartPolicy] 做有限自动重启；
     * 超过窗口上限或遇到不可恢复错误时进入 ERROR 并给出原因，不再无限重启。
     */
    private suspend fun handleUnexpectedExit(exitCode: Int, stateBefore: RuntimeState) {
        val now = System.currentTimeMillis()
        val detail = logTail().takeLast(1500)
        val uptimeMs = if (lastReadyStartedAt > 0L) (now - lastReadyStartedAt).coerceAtLeast(0L) else 0L
        if (!autoRestartEnabled) {
            val crash = VmCrashInfo(
                atMs = now,
                exitCode = exitCode,
                stateBefore = stateDescription(stateBefore),
                uptimeMs = uptimeMs,
                attempt = 0,
                restartDelayMs = null,
                message = "QEMU 进程异常退出（exit=$exitCode）",
                detail = detail,
            )
            lastCrashInfo = crash
            runCatching { diagnostics.recordCrash(crash) }
            _state.value = RuntimeState.Error(
                code = RuntimeErrorCode.QEMU_CRASHED,
                message = "QEMU 进程异常退出（exit=$exitCode）",
                recoverable = true,
                detail = detail,
            )
            return
        }
        val delayMs = restartPolicy.nextRestartDelayMs(now)
        val attempt = restartPolicy.attemptsInWindow(now)
        val crash = VmCrashInfo(
            atMs = now,
            exitCode = exitCode,
            stateBefore = stateDescription(stateBefore),
            uptimeMs = uptimeMs,
            attempt = attempt,
            restartDelayMs = delayMs,
            message = "QEMU 进程异常退出（exit=$exitCode）",
            detail = detail,
        )
        lastCrashInfo = crash
        runCatching { diagnostics.recordCrash(crash) }
        if (delayMs == null) {
            val limitMinutes = restartPolicy.windowMs / 60_000L
            _state.value = RuntimeState.Error(
                code = RuntimeErrorCode.QEMU_CRASHED,
                message = "QEMU 进程异常退出（exit=$exitCode），${limitMinutes} 分钟内已自动重启 ${restartPolicy.maxRestarts} 次，停止自动重启",
                recoverable = false,
                detail = detail,
            )
            WizardLogger.e("QemuVmRuntime", "QEMU 异常退出（exit=$exitCode），自动重启次数已达上限，停止重启")
            return
        }
        WizardLogger.w(
            "QemuVmRuntime",
            "QEMU 异常退出（exit=$exitCode），${delayMs}ms 后自动重启（第 $attempt/${restartPolicy.maxRestarts} 次）",
        )
        val seconds = String.format(java.util.Locale.US, "%.1f", delayMs / 1000.0)
        _state.value = RuntimeState.Preparing(
            PreparePhase.STARTING_QEMU,
            "QEMU 异常退出（exit=$exitCode），${seconds} 秒后自动重启（$attempt/${restartPolicy.maxRestarts}）",
        )
        scheduleAutoRestart(delayMs)
    }

    private fun scheduleAutoRestart(delayMs: Long) {
        restartJob?.cancel()
        restartJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            val result = opMutex.withLock {
                val current = _state.value
                if (!autoRestartEnabled || process != null ||
                    current !is RuntimeState.Preparing || current.phase != PreparePhase.STARTING_QEMU
                ) {
                    return@withLock null
                }
                try {
                    doStart()
                    Result.success(Unit)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (t: Throwable) {
                    WizardLogger.w("QemuVmRuntime", "自动重启失败：${t.message}", t)
                    cleanupFailedStart()
                    Result.failure(t)
                }
            } ?: return@launch
            if (result.isFailure) {
                val error = result.exceptionOrNull() ?: return@launch
                val code = (error as? VmStartException)?.code ?: RuntimeErrorCode.QEMU_LAUNCH_FAILED
                val message = error.message ?: "自动重启失败"
                if (!autoRestartEnabled || code in FATAL_AUTO_RESTART_CODES) {
                    _state.value = RuntimeState.Error(code, "自动重启失败：$message", recoverable = true, detail = logTail())
                    return@launch
                }
                handleRestartFailure(code, message)
            }
        }
    }

    private suspend fun handleRestartFailure(code: RuntimeErrorCode, message: String) {
        val now = System.currentTimeMillis()
        val delayMs = restartPolicy.nextRestartDelayMs(now)
        val attempt = restartPolicy.attemptsInWindow(now)
        if (delayMs == null || !autoRestartEnabled) {
            val limitMinutes = restartPolicy.windowMs / 60_000L
            _state.value = RuntimeState.Error(
                code = code,
                message = "自动重启失败：$message；${limitMinutes} 分钟内已自动重启 ${restartPolicy.maxRestarts} 次，停止自动重启",
                recoverable = true,
                detail = logTail(),
            )
            WizardLogger.e("QemuVmRuntime", "自动重启失败且已达上限：$message")
            return
        }
        WizardLogger.w("QemuVmRuntime", "自动重启失败（$message），${delayMs}ms 后重试（第 $attempt/${restartPolicy.maxRestarts} 次）")
        val seconds = String.format(java.util.Locale.US, "%.1f", delayMs / 1000.0)
        _state.value = RuntimeState.Preparing(
            PreparePhase.STARTING_QEMU,
            "自动重启失败（${message.take(80)}），${seconds} 秒后重试（$attempt/${restartPolicy.maxRestarts}）",
        )
        scheduleAutoRestart(delayMs)
    }

    private suspend fun cleanupFailedStart() {
        heartbeatJob?.cancel()
        exitWatcherJob?.cancel()
        autoPortEngine.stop()
        val p = process
        process = null
        failActiveSessions("虚拟机启动失败")
        runCatching { agent.close() }
        runCatching { qmp.close() }
        if (p != null) runCatching { launcher.stop(p, graceful = false, timeoutMs = 3_000) }
        releasePortLeases()
        deletePidFile()
        releaseInstanceLock()
        backgroundPaused = false
        memoryReclaimed = false
    }

    /**
     * 心跳/Agent 重连后重放持久化的手动端口规则：先确保 QMP 可用（必要时重连），
     * 再按 remove→add 幂等重放，覆盖 QMP 连接曾断开或降级期间新增的手动规则。
     */
    private suspend fun replayManualPortRules() {
        val manual = runCatching { portManager.list() }.getOrDefault(emptyList())
            .filter { it.enabled && it.source == com.wizard.wmb.linux.runtime.PortRuleSource.MANUAL }
        if (manual.isEmpty()) return
        val qmpAlive = runCatching { qmp.queryStatus(); true }.getOrDefault(false)
        if (!qmpAlive) {
            val connected = runCatching { qmp.connect(imageManager.paths().qmpSocket, 3_000); true }.getOrDefault(false)
            if (!connected) {
                WizardLogger.w("QemuVmRuntime", "重连后 QMP 不可用，暂不能重放 ${manual.size} 条手动端口规则")
                return
            }
        }
        for (rule in manual) {
            runCatching { qmp.removeHostForward(rule) }
            val added = qmp.addHostForward(rule)
            if (added.isFailure) {
                WizardLogger.w("QemuVmRuntime", "重放手动端口失败 ${rule.id}（${rule.hostPort}→${rule.guestPort}）：${added.exceptionOrNull()?.message}")
            }
        }
    }

    private suspend fun releasePortLeases() {
        val reg = registry ?: return
        val rules = runCatching { portManager.list() }.getOrDefault(emptyList())
        for (rule in rules) {
            val lease = reg.findByHostPort(rule.hostPort, rule.proto) ?: continue
            if (lease.engine == RuntimeEngine.QEMU_VM && lease.ownerKind == PortOwnerKind.QEMU_HOSTFWD) {
                runCatching { reg.release(lease.id) }
            }
        }
    }

    override suspend fun stop(graceful: Boolean): Result<Unit> = opMutex.withLock {
        // 用户主动停止：取消待执行的自动重启并清空重启计数，避免与停机竞态
        autoRestartEnabled = false
        restartJob?.cancel()
        restartJob = null
        restartPolicy.reset()
        val current = _state.value
        if (current is RuntimeState.Stopped || current is RuntimeState.NotInstalled) {
            autoPortEngine.stop()
            if (process != null) forceKillProcess()
            failActiveSessions("虚拟机已停止")
            deletePidFile()
            releaseInstanceLock()
            backgroundPaused = false
            memoryReclaimed = false
            return@withLock Result.success(Unit)
        }
        _state.value = RuntimeState.Stopping(graceful)
        autoPortEngine.stop()
        heartbeatJob?.cancel()
        val p = process
        if (p != null && p.exitCodeFlow.value == null) {
            if (graceful) {
                runCatching {
                    agent.requestOk(
                        GuestAgentProtocol.METHOD_SYSTEM_SHUTDOWN,
                        JSONObject().put("reboot", false),
                        timeoutMs = 4_000,
                    )
                }
                withTimeoutOrNull(GRACEFUL_SHUTDOWN_MS) { p.exitCodeFlow.first { it != null } }
            }
            if (p.exitCodeFlow.value == null) {
                runCatching { withTimeout(2_000) { qmp.quit() } }
                runCatching { launcher.stop(p, graceful = true, timeoutMs = 5_000) }
            } else {
                runCatching { launcher.stop(p, graceful = false, timeoutMs = 2_000) }
            }
        }
        forceKillProcess()
        runCatching { agent.close() }
        runCatching { qmp.close() }
        releasePortLeases()
        failActiveSessions("虚拟机已停止")
        process = null
        deletePidFile()
        releaseInstanceLock()
        backgroundPaused = false
        memoryReclaimed = false
        lastHeartbeatRttMs = null
        val now = System.currentTimeMillis()
        _state.value = RuntimeState.Stopped(now)
        policy.onStateChanged(_state.value, metricsProvider())
        Result.success(Unit)
    }

    private fun acquireInstanceLock(paths: VmPaths) {
        releaseInstanceLock()
        paths.runDir.mkdirs()
        val lockFile = File(paths.runDir, "vm.lock")
        // FileChannel.open(Path, …) 是 API 26+；Android 7 用 RandomAccessFile 创建读写通道
        val channel = RandomAccessFile(lockFile, "rw").channel
        val lock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        } catch (t: Throwable) {
            runCatching { channel.close() }
            throw VmStartException(RuntimeErrorCode.QEMU_LAUNCH_FAILED, "无法检查虚拟机单实例锁：${t.message}")
        }
        if (lock == null) {
            runCatching { channel.close() }
            throw VmStartException(RuntimeErrorCode.QEMU_LAUNCH_FAILED, "另一个 Wizard MagicBox 进程正在运行虚拟机")
        }
        instanceLockChannel = channel
        instanceLock = lock
    }

    private fun releaseInstanceLock() {
        runCatching { instanceLock?.release() }
        runCatching { instanceLockChannel?.close() }
        instanceLock = null
        instanceLockChannel = null
    }

    private fun deletePidFile() {
        runCatching { imageManager.paths().pidFile.delete() }
    }

    private fun isQemuProcessAlive(pid: Int, procRoot: File = File("/proc")): Boolean {
        val cmdline = runCatching {
            File(procRoot, "$pid/cmdline").readBytes().toString(Charsets.UTF_8)
        }.getOrNull() ?: return false
        return looksLikeQemuCmdline(cmdline)
    }

    /** 清理上一次应用进程强杀遗留的 QEMU：校验 cmdline 后 TERM→KILL，绝不误杀被复用的 PID。 */
    private suspend fun reapOrphanQemu(paths: VmPaths) {
        val pid = runCatching { paths.pidFile.takeIf { it.isFile }?.readText().orEmpty() }
            .getOrDefault("")
            .let(::parseVmPid)
        if (pid != null && pid != android.os.Process.myPid() && isQemuProcessAlive(pid)) {
            WizardLogger.w("QemuVmRuntime", "发现上次遗留的 QEMU 进程 $pid，先终止孤儿实例再启动")
            runCatching { android.system.Os.kill(pid, android.system.OsConstants.SIGTERM) }
            var waited = 0L
            while (waited < 2_000L && isQemuProcessAlive(pid)) {
                delay(50L)
                waited += 50L
            }
            if (isQemuProcessAlive(pid)) {
                WizardLogger.w("QemuVmRuntime", "孤儿 QEMU $pid 未响应 TERM，发送 KILL")
                runCatching { android.system.Os.kill(pid, android.system.OsConstants.SIGKILL) }
                var killWait = 0L
                while (killWait < 1_000L && isQemuProcessAlive(pid)) {
                    delay(50L)
                    killWait += 50L
                }
            }
        }
        paths.pidFile.delete()
    }

    fun hasActiveSessions(): Boolean = activeSessions.isNotEmpty()
    fun isBackgroundPaused(): Boolean = backgroundPaused

    /** 息屏且没有活跃会话时暂停 vCPU；不停止 QEMU、不释放进程。 */
    suspend fun suspendForBackground(): Boolean {
        if (_state.value !is RuntimeState.Ready) return false
        if (hasActiveSessions()) return false
        if (backgroundPaused) return true
        return qmp.pause().onSuccess { backgroundPaused = true }.isSuccess
    }

    suspend fun resumeFromBackground(): Boolean {
        if (!backgroundPaused) return true
        return qmp.resume().onSuccess { backgroundPaused = false }.isSuccess
    }

    /**
     * Apple 实验环境进入前台时暂停 QEMU vCPU，让 :idroid 独占 CPU/GPU 调度与前台 cpuset；
     * 有活跃会话时不打断（避免冻结正在运行的任务），不停止 QEMU、不丢进程状态。
     */
    suspend fun suspendForAppleSession(): Boolean {
        if (_state.value !is RuntimeState.Ready) return false
        if (backgroundPaused) return true
        if (hasActiveSessions()) return false
        return qmp.pause().onSuccess { backgroundPaused = true }.isSuccess
    }

    /** 宿主低内存时把 balloon 吹到较低目标；真正回收由 guest 气球驱动完成。 */
    suspend fun reclaimMemoryForPressure(targetMb: Long): Boolean {
        if (_state.value !is RuntimeState.Ready) return false
        val ceiling = activeConfig.memoryMb.coerceAtLeast(512).toLong()
        val targetBytes = targetMb.coerceIn(512L, ceiling) * 1024L * 1024L
        val fullBytes = ceiling * 1024L * 1024L
        if (targetBytes >= fullBytes) return false
        return setBalloon(targetBytes).onSuccess { memoryReclaimed = true }.isSuccess
    }

    /** 有交互任务前把之前回收的 balloon 放回配置内存。 */
    suspend fun restoreMemoryBalloon(): Boolean {
        if (!memoryReclaimed || _state.value !is RuntimeState.Ready) return false
        val fullBytes = activeConfig.memoryMb.coerceAtLeast(512).toLong() * 1024L * 1024L
        return setBalloon(fullBytes).onSuccess { memoryReclaimed = false }.isSuccess
    }

    private suspend fun prepareForActivity() {
        if (backgroundPaused) runCatching { resumeFromBackground() }
        if (memoryReclaimed) runCatching { restoreMemoryBalloon() }
    }

    private suspend fun forceKillProcess() {
        autoPortEngine.stop()
        val p = process ?: return
        if (p.exitCodeFlow.value == null) {
            runCatching { launcher.stop(p, graceful = false, timeoutMs = 2_000) }
        }
    }

    override suspend fun exec(request: ExecRequest): Result<ExecSession> = withContext(Dispatchers.IO) {
        try {
            if (_state.value !is RuntimeState.Ready) {
                throw IllegalStateException("虚拟机未就绪：${stateDescription(_state.value)}")
            }
            prepareForActivity()
            val session = startAgentExec(
                command = request.command,
                workspaceId = request.workspaceId,
                cwd = request.cwd,
                env = request.env,
                tty = request.tty,
                cols = request.cols,
                rows = request.rows,
                timeoutMs = request.timeoutMs,
            )
            Result.success(session)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun openPty(request: PtyRequest): Result<PtySession> = withContext(Dispatchers.IO) {
        try {
            if (_state.value !is RuntimeState.Ready) {
                throw IllegalStateException("虚拟机未就绪：${stateDescription(_state.value)}")
            }
            prepareForActivity()
            val session = startAgentExec(
                command = request.command,
                workspaceId = request.workspaceId,
                cwd = request.cwd,
                env = request.env,
                tty = true,
                cols = request.cols,
                rows = request.rows,
                timeoutMs = null,
            )
            Result.success(session)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun startAgentExec(
        command: List<String>,
        workspaceId: String,
        cwd: String?,
        env: Map<String, String>,
        tty: Boolean,
        cols: Int,
        rows: Int,
        timeoutMs: Long?,
    ): PtySession {
        require(command.isNotEmpty()) { "command 不能为空" }
        val rawWorkspace = workspaceId.ifBlank { "default" }
        val safeWorkspace = com.wizard.wmb.linux.WorkspaceStore.safeId(rawWorkspace)
        shareManager.prepareWorkspace(safeWorkspace).getOrElse { error ->
            throw IllegalStateException("工作区目录准备失败：" + (error.message ?: error.javaClass.simpleName))
        }
        // 每条命令在独立 mount namespace 执行：/root = 当前工作区，/mnt/host 被隐藏，避免读到其他工作区
        val wrappedCommand = WorkspaceIsolation.wrap(
            command = command,
            exportSource = shareManager.workspaceExportSource(safeWorkspace),
            cwd = cwd,
        )
        val argv = JSONArray()
        wrappedCommand.forEach { argv.put(it) }
        val envJson = JSONObject()
        env.forEach { (k, v) -> envJson.put(k, v) }
        val params = JSONObject()
            .put("argv", argv)
            .put("cwd", "/root")
            .put("workspaceId", safeWorkspace)
            .put("env", envJson)
            .put("tty", tty)
            .put("cols", cols.coerceAtLeast(20))
            .put("rows", rows.coerceAtLeast(4))
        if (timeoutMs != null && timeoutMs > 0) params.put("timeoutMs", timeoutMs)

        val result = agent.requestOk(
            GuestAgentProtocol.METHOD_EXEC_START,
            params,
            timeoutMs = 30_000,
        )
        val jobId = result.optString("jobId").ifBlank { throw IllegalStateException("agent 未返回 jobId") }
        val pid = result.optInt("pid", 0)
        val stdinId = result.optInt("stdinStreamId", 0)
        val stdoutId = result.optInt("stdoutStreamId", 0)
        val stderrId = result.optInt("stderrStreamId", 0)
        val session = QemuExecSession(
            client = agent,
            engine = RuntimeEngine.QEMU_VM,
            jobId = jobId,
            pid = pid,
            initialStdinStreamId = stdinId,
            initialStdoutStreamId = stdoutId,
            initialStderrStreamId = if (stdoutId == stderrId) 0 else stderrId,
            tty = tty,
            scope = scope,
            onFinished = { finishedJobId -> activeSessions.remove(finishedJobId) },
        )
        activeSessions[jobId] = session
        return session
    }

    override suspend fun listJobs(): List<JobInfo> {
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) return emptyList()
        val result = runCatching { agent.requestOk(GuestAgentProtocol.METHOD_JOB_LIST) }.getOrNull() ?: return emptyList()
        val array = result.optJSONArray("jobs") ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                add(parseJob(obj))
            }
        }
    }

    private fun parseJob(obj: JSONObject): JobInfo {
        val argv = obj.optJSONArray("argv")?.let { arr ->
            buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
        } ?: emptyList()
        val state = when (obj.optString("state").uppercase()) {
            "EXITED" -> JobState.EXITED
            "FAILED" -> JobState.FAILED
            "CANCELLED" -> JobState.CANCELLED
            else -> JobState.RUNNING
        }
        val exit = obj.opt("exitCode")
        return JobInfo(
            jobId = obj.optString("jobId"),
            engine = RuntimeEngine.QEMU_VM,
            workspaceId = obj.optString("workspaceId", "default"),
            command = argv,
            cwd = obj.optString("cwd", "/root"),
            pid = obj.optInt("pid", 0),
            tty = obj.optBoolean("tty", false),
            startedAtMs = obj.optLong("startedAtMs", 0),
            state = state,
            exitCode = if (exit == null || exit == JSONObject.NULL) null else obj.optInt("exitCode"),
        )
    }

    override suspend fun attachJob(jobId: String): Result<ExecSession> = runCatching {
        if (jobId.isBlank()) throw IllegalArgumentException("jobId 不能为空")
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) {
            throw IllegalStateException("虚拟机未就绪：${stateDescription(_state.value)}")
        }
        val existing = activeSessions[jobId]
        if (existing != null && !existing.isFinished()) {
            // 已经附着且存活的会话：Agent 刚重连时先尝试补传断线期间输出，再返回同一会话
            if (existing.needsReattach()) existing.reattach()
            existing
        } else {
            val session = QemuExecSession.attach(
                client = agent,
                engine = RuntimeEngine.QEMU_VM,
                jobId = jobId,
                scope = scope,
                onFinished = { finishedJobId -> activeSessions.remove(finishedJobId) },
            )
            activeSessions[jobId] = session
            session
        }
    }

    override suspend fun signalJob(jobId: String, signal: String): Result<Unit> = runCatching {
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) {
            throw IllegalStateException("虚拟机未就绪")
        }
        agent.requestOk(
            GuestAgentProtocol.METHOD_EXEC_SIGNAL,
            JSONObject().put("jobId", jobId).put("signal", signal),
            timeoutMs = 10_000,
        )
        Unit
    }

    override suspend fun inspect(): RuntimeInspection = withContext(Dispatchers.IO) {
        val current = _state.value
        val readyLike = current is RuntimeState.Ready || current is RuntimeState.Degraded
        val info = if (readyLike) {
            runCatching { withTimeout(5_000) { agent.requestOk(GuestAgentProtocol.METHOD_SYSTEM_INFO, timeoutMs = 5_000) } }.getOrNull()
        } else {
            null
        }
        val ports = runCatching { portManager.list() }.getOrDefault(emptyList())
        RuntimeInspection(
            engine = RuntimeEngine.QEMU_VM,
            state = current,
            imageVersion = info?.optString("imageVersion")?.takeIf { it.isNotBlank() } ?: activeImageVersion,
            dataFormatVersion = info?.optInt("dataFormatVersion", 1) ?: 1,
            startedAtMs = when (current) {
                is RuntimeState.Ready -> current.startedAtMs
                is RuntimeState.Booting -> current.startedAtMs
                is RuntimeState.Degraded -> lastReadyStartedAt.takeIf { it > 0 }
                else -> null
            },
            uptimeMs = info?.optLong("uptimeMs", 0)?.takeIf { it > 0 },
            memoryTotalBytes = info?.optLong("memoryTotalBytes", 0)?.takeIf { it > 0 },
            memoryAvailableBytes = info?.optLong("memoryAvailableBytes", 0)?.takeIf { it > 0 },
            diskSystemBytes = info?.optLong("diskSystemTotalBytes", 0)?.takeIf { it > 0 },
            diskDataUsedBytes = info?.optLong("diskDataUsedBytes", 0)?.takeIf { it >= 0 && info.has("diskDataUsedBytes") },
            diskDataTotalBytes = info?.optLong("diskDataTotalBytes", 0)?.takeIf { it > 0 },
            workspaceMode = when (current) {
                is RuntimeState.Ready -> current.workspaceMode
                else -> activeConfig.workspaceMode
            },
            workspaceMounted = info?.optBoolean("workspaceMounted", false) ?: false,
            ports = ports,
            lastError = current as? RuntimeState.Error,
        )
    }

    override suspend fun listServices(): List<ServiceInfo> {
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) return emptyList()
        val result = runCatching { agent.requestOk(GuestAgentProtocol.METHOD_SERVICE_LIST, timeoutMs = 8_000) }.getOrNull()
            ?: return emptyList()
        val array = result.optJSONArray("services") ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                add(parseService(obj))
            }
        }
    }

    private fun parseService(obj: JSONObject): ServiceInfo = ServiceInfo(
        engine = RuntimeEngine.QEMU_VM,
        name = obj.optString("name"),
        running = obj.optBoolean("running", false),
        autoStart = obj.optBoolean("autoStart", false),
        detail = obj.optString("detail").takeIf { it.isNotBlank() },
    )

    override suspend fun serviceAction(name: String, action: ServiceAction): Result<ServiceInfo> = runCatching {
        val result = agent.requestOk(
            GuestAgentProtocol.METHOD_SERVICE_ACTION,
            JSONObject().put("name", name).put("action", action.name),
            timeoutMs = 30_000,
        )
        val svc = result.optJSONObject("service")
            ?: throw IllegalStateException("agent 未返回服务信息")
        parseService(svc)
    }

    /** 被用户移除且持久抑制的自动映射服务端口，供 UI 展示“恢复自动映射”入口。 */
    suspend fun suppressedAutoPorts(): Set<Int> = autoPortEngine.suppressedPorts()

    suspend fun clearAutoPortSuppression(servicePort: Int) {
        autoPortEngine.unsuppress(servicePort)
        refreshAutoPortsNow()
    }

    /** 立即对账一次自动端口映射（供 port 工具与最终答复校验在服务刚启动时拿到最新规则） */
    suspend fun refreshAutoPortsNow() {
        val state = _state.value
        if (state is RuntimeState.Ready || state is RuntimeState.Degraded) {
            runCatching { autoPortEngine.reconcileOnce() }
        }
    }

    override suspend fun listPorts(): List<PortRule> = portManager.list()

    override suspend fun addPortForward(request: PortForwardRequest): Result<PortRule> = runCatching {
        val rule = portManager.add(request, activeConfig).getOrThrow()
        if (request.source == com.wizard.wmb.linux.runtime.PortRuleSource.MANUAL) {
            // 用户显式添加同端口手动规则意味着重新允许该端口对外映射
            runCatching { autoPortEngine.unsuppress(rule.servicePort) }
        }
        val state = _state.value
        if (state is RuntimeState.Ready || state is RuntimeState.Degraded) {
            qmp.addHostForward(rule).getOrElse { error ->
                runCatching { portManager.remove(rule.id) }
                throw error
            }
        }
        rule
    }

    override suspend fun removePortForward(id: String): Result<Unit> = runCatching {
        val rule = portManager.list().firstOrNull { it.id == id }
            ?: throw NoSuchElementException("端口规则不存在：$id")
        if (rule.source == com.wizard.wmb.linux.runtime.PortRuleSource.AUTO) {
            // 先持久化抑制，发现引擎不会再把该端口加回；抑制后并发对账也可能已移除同一规则，
            // 因此后续删除以“最终不存在”为准，QMP 清理失败只记日志不阻断用户操作。
            autoPortEngine.suppress(rule.servicePort)
            if (_state.value is RuntimeState.Ready || _state.value is RuntimeState.Degraded) {
                qmp.removeHostForward(rule).onFailure {
                    WizardLogger.w("QemuVmRuntime", "移除自动映射 QMP hostfwd 失败 ${rule.id}：${it.message}")
                }
            }
            runCatching { portManager.remove(id) }
            return@runCatching
        }
        if (_state.value is RuntimeState.Ready || _state.value is RuntimeState.Degraded) {
            qmp.removeHostForward(rule).getOrThrow()
        }
        portManager.remove(id).getOrThrow()
        Unit
    }

    override suspend fun probePackage(name: String): PackageProbeResult {
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) {
            return PackageProbeResult(name, RuntimeEngine.QEMU_VM, false, source = null)
        }
        val result = runCatching {
            agent.requestOk(GuestAgentProtocol.METHOD_PACKAGE_QUERY, JSONObject().put("name", name), timeoutMs = 8_000)
        }.getOrNull()
        return PackageProbeResult(
            name = name,
            engine = RuntimeEngine.QEMU_VM,
            installed = result?.optBoolean("installed", false) ?: false,
            version = result?.optString("version")?.takeIf { it.isNotBlank() },
            source = result?.optString("source")?.takeIf { it.isNotBlank() } ?: "guest-index",
        )
    }

    override suspend fun probeProcess(pattern: String): List<ProcessInfo> {
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) return emptyList()
        val result = runCatching {
            agent.requestOk(GuestAgentProtocol.METHOD_PROC_LIST, JSONObject().put("pattern", pattern), timeoutMs = 8_000)
        }.getOrNull() ?: return emptyList()
        val array = result.optJSONArray("processes") ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                add(
                    ProcessInfo(
                        pid = obj.optInt("pid", 0),
                        ppid = obj.optInt("ppid", 0),
                        name = obj.optString("name"),
                        command = obj.optString("command"),
                    ),
                )
            }
        }
    }

    override suspend fun probeListening(port: Int, proto: String): Boolean {
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) return false
        val result = runCatching {
            agent.requestOk(
                GuestAgentProtocol.METHOD_NET_LISTEN,
                JSONObject().put("port", port).put("proto", proto),
                timeoutMs = 5_000,
            )
        }.getOrNull() ?: return false
        return result.optBoolean("listening", false)
    }

    override suspend fun stat(path: String): FileStat? {
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) return null
        val result = runCatching {
            agent.requestOk(GuestAgentProtocol.METHOD_FS_STAT, JSONObject().put("path", path), timeoutMs = 8_000)
        }.getOrNull() ?: return null
        val stat = result.optJSONObject("stat") ?: return null
        return parseFileStat(stat)
    }

    private fun parseFileStat(obj: JSONObject): FileStat = FileStat(
        path = obj.optString("path"),
        name = obj.optString("name"),
        isDirectory = obj.optBoolean("isDirectory", false),
        isSymlink = obj.optBoolean("isSymlink", false),
        size = obj.optLong("size", 0),
        mode = if (obj.has("mode")) obj.optInt("mode") else null,
        modifiedAtMs = if (obj.has("modifiedAtMs")) obj.optLong("modifiedAtMs") else null,
    )

    override suspend fun list(path: String): List<FileStat> {
        if (_state.value !is RuntimeState.Ready && _state.value !is RuntimeState.Degraded) return emptyList()
        val result = runCatching {
            agent.requestOk(GuestAgentProtocol.METHOD_FS_LIST, JSONObject().put("path", path), timeoutMs = 15_000)
        }.getOrNull() ?: return emptyList()
        val array = result.optJSONArray("entries") ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { add(parseFileStat(it)) }
            }
        }
    }

    override suspend fun readBytes(path: String, offset: Long, limit: Int): Result<ByteArray> = runCatching {
        val result = agent.requestOk(
            GuestAgentProtocol.METHOD_FS_READ,
            JSONObject().put("path", path).put("offset", offset).put("limit", limit),
            timeoutMs = 30_000,
        )
        val raw = result.optString("dataBase64")
        if (raw.isEmpty()) ByteArray(0) else Base64Codec.decode(raw)
    }

    override suspend fun writeBytes(path: String, bytes: ByteArray, append: Boolean): Result<Unit> = runCatching {
        var offset = 0
        val chunkSize = 256 * 1024
        if (bytes.isEmpty()) {
            agent.requestOk(
                GuestAgentProtocol.METHOD_FS_WRITE,
                JSONObject().put("path", path).put("dataBase64", "").put("append", append).put("truncate", !append),
                timeoutMs = 15_000,
            )
            return@runCatching
        }
        var first = true
        while (offset < bytes.size) {
            val len = minOf(chunkSize, bytes.size - offset)
            val chunk = bytes.copyOfRange(offset, offset + len)
            val params = JSONObject()
                .put("path", path)
                .put("dataBase64", Base64Codec.encodeToString(chunk))
                .put("append", append || !first)
                .put("truncate", !append && first)
            agent.requestOk(GuestAgentProtocol.METHOD_FS_WRITE, params, timeoutMs = 30_000)
            first = false
            offset += len
        }
    }

    override suspend fun logs(tail: Int): List<RuntimeLogEntry> = diagnostics.logs(tail)

    override suspend fun exportDiagnostics(): Result<File> = withContext(Dispatchers.IO) {
        val guestExtra = collectGuestDiagnostics()
        diagnostics.exportDiagnostics(diagnosticsSummary(), guestExtra)
    }

    /** 导出时尽量抓取 guest 启动日志；Agent 不可用不影响宿主诊断包导出。 */
    private suspend fun collectGuestDiagnostics(): Map<String, String> {
        if (!agent.isConnected) return emptyMap()
        val script = """
echo '=== /run/wmb-mounts ==='
cat /run/wmb-mounts 2>/dev/null
echo '=== /run/wmb-fast-boot.log ==='
tail -n 120 /run/wmb-fast-boot.log 2>/dev/null
echo '=== /run/wmb-data-layout.log ==='
tail -n 120 /run/wmb-data-layout.log 2>/dev/null
echo '=== /run/openrc-bg.log ==='
tail -n 200 /run/openrc-bg.log 2>/dev/null
echo '=== /var/log/wmb-agent.log ==='
tail -n 120 /var/log/wmb-agent.log 2>/dev/null
echo '=== dmesg tail ==='
dmesg 2>/dev/null | tail -n 120
echo '=== ps ==='
ps 2>/dev/null
""".trimIndent()
        val result = runCatching {
            withTimeout(6_000) {
                agent.requestOk(
                    GuestAgentProtocol.METHOD_EXEC_RUN,
                    JSONObject()
                        .put("argv", JSONArray().put("/bin/sh").put("-c").put(script))
                        .put("timeoutMs", 5_000),
                    timeoutMs = 6_000,
                )
            }
        }.getOrNull() ?: return emptyMap()
        val out = result.optString("stdout")
        if (out.isBlank()) return emptyMap()
        return mapOf("logs/guest-boot.log" to out.takeLast(96 * 1024))
    }

    /** 运行时指标快照：宿主 QEMU 进程占用、guest 内存/磁盘、端口、活跃会话、心跳延迟与重启信息。 */
    suspend fun metrics(): VmRuntimeMetrics = withContext(Dispatchers.IO) {
        val current = _state.value
        val readyLike = current is RuntimeState.Ready || current is RuntimeState.Degraded
        val info = if (readyLike) {
            runCatching {
                withTimeout(3_000) { agent.requestOk(GuestAgentProtocol.METHOD_SYSTEM_INFO, timeoutMs = 3_000) }
            }.getOrNull()
        } else {
            null
        }
        val usage = procSampler.sample(process?.pid)
        val ports = runCatching { portManager.list() }.getOrDefault(emptyList())
        VmRuntimeMetrics(
            stateLabel = stateDescription(current),
            pid = process?.pid?.takeIf { it > 0 },
            hostRssBytes = usage.rssBytes,
            hostCpuPercent = usage.cpuPercent,
            guestMemoryTotalBytes = info?.optLong("memoryTotalBytes", 0L)?.takeIf { it > 0L },
            guestMemoryAvailableBytes = info?.optLong("memoryAvailableBytes", 0L)?.takeIf { it > 0L },
            guestDiskDataUsedBytes = info?.optLong("diskDataUsedBytes", 0L)?.takeIf { it > 0L || info.has("diskDataUsedBytes") },
            guestDiskDataTotalBytes = info?.optLong("diskDataTotalBytes", 0L)?.takeIf { it > 0L },
            guestUptimeMs = info?.optLong("uptimeMs", 0L)?.takeIf { it > 0L },
            portRuleCount = ports.size,
            activeSessionCount = activeSessions.size,
            agentRttMs = lastHeartbeatRttMs,
            restartsInWindow = restartPolicy.attemptsInWindow(),
            lastBoot = lastBootTimings,
            lastCrash = lastCrashInfo,
        )
    }

    suspend fun recentCrashes(limit: Int = 10): List<VmCrashInfo> = diagnostics.recentCrashes(limit)

    private suspend fun diagnosticsSummary(): JSONObject {
        val metrics = runCatching { withTimeout(4_000) { metrics() } }.getOrNull()
        return JSONObject().apply {
            put("state", stateDescription(_state.value))
            put("imageVersion", activeImageVersion)
            put("workspaceMode", activeConfig.workspaceMode.id)
            put("pid", process?.pid ?: JSONObject.NULL)
            put("autoRestartEnabled", autoRestartEnabled)
            put("restartAttemptsInWindow", restartPolicy.attemptsInWindow())
            if (metrics != null) put("metrics", metrics.toJson())
            lastBootTimings?.let { put("lastBoot", it.toJson()) }
            if (lastReadyGuestUptimeMs >= 0L) put("guestReadyUptimeMs", lastReadyGuestUptimeMs)
            lastCrashInfo?.let { put("lastCrash", it.toJson()) }
        }
    }

    /** 当前数据盘文件容量（字节），用于扩容 UI 展示 */
    suspend fun dataDiskBytes(): Long = imageManager.status().dataDiskBytes

    /**
     * 扩展数据盘并在虚拟机运行时尝试在线生效：
     * 1. 扩大宿主数据盘文件；
     * 2. QMP block_resize 通知 QEMU 更新块设备容量；
     * 3. guest 内直接对 /data 设备执行 resize2fs（ext4 支持在线扩容）。
     * 在线步骤失败不视为致命：文件已扩大，下次启动 initramfs 会自动 resize2fs。
     */
    suspend fun resizeDataDisk(newSizeBytes: Long): Result<String> = opMutex.withLock {
        val current = imageManager.status().dataDiskBytes
        if (newSizeBytes <= current) {
            return@withLock Result.failure(IllegalArgumentException("目标容量必须大于当前数据盘容量"))
        }
        imageManager.resizeDataDisk(newSizeBytes).getOrElse { return@withLock Result.failure(it) }
        val targetText = newSizeBytes.toString()
        if (_state.value !is RuntimeState.Ready) {
            return@withLock Result.success("数据盘已扩展到 $targetText 字节，虚拟机下次启动时会自动扩展文件系统。")
        }
        val qmpResult = runCatching { qmp.blockResize("data", newSizeBytes).getOrThrow() }
        if (qmpResult.isFailure) {
            val reason = qmpResult.exceptionOrNull()?.message ?: "未知原因"
            WizardLogger.w("QemuVmRuntime", "QMP block_resize 失败，将在下次启动时生效：$reason")
            return@withLock Result.success(
                "数据盘已扩展到 $targetText 字节，但热更新块设备容量失败（$reason）；重启虚拟机后会自动扩展文件系统。",
            )
        }
        val script = "dev=\$(awk '\$2==\"/data\"{print \$1}' /proc/mounts | head -n1); " +
            "[ -n \"\$dev\" ] || { echo data-device-not-found; exit 41; }; " +
            "resize2fs \"\$dev\" 2>&1"
        val guestResult = runCatching {
            val result = agent.requestOk(
                GuestAgentProtocol.METHOD_EXEC_RUN,
                JSONObject()
                    .put("argv", JSONArray().put("/bin/sh").put("-c").put(script))
                    .put("timeoutMs", 30_000),
                timeoutMs = 40_000,
            )
            val exitCode = result.optInt("exitCode", -1)
            if (exitCode != 0) {
                error(result.optString("stderr").ifBlank { result.optString("stdout") }.trim().takeLast(300))
            }
            result.optString("stdout").trim()
        }
        if (guestResult.isFailure) {
            val reason = guestResult.exceptionOrNull()?.message ?: "未知原因"
            WizardLogger.w("QemuVmRuntime", "guest 在线 resize2fs 失败，将在下次启动时生效：$reason")
            return@withLock Result.success(
                "数据盘已扩展到 $targetText 字节，但在线扩展文件系统失败（$reason）；重启虚拟机后会自动扩展文件系统。",
            )
        }
        Result.success("数据盘已在线扩容到 $targetText 字节，文件系统已同步扩展。")
    }

    override suspend fun setBalloon(targetBytes: Long): Result<Unit> = runCatching {
        if (_state.value !is RuntimeState.Ready) throw IllegalStateException("虚拟机未就绪")
        qmp.setBalloon(targetBytes)
    }

    override suspend fun pause(): Result<Unit> = runCatching { qmp.pause().getOrThrow() }

    override suspend fun resume(): Result<Unit> = runCatching { qmp.resume().getOrThrow() }

    private fun logTail(): String = runCatching {
        val paths = imageManager.paths()
        buildString {
            if (paths.serialLog.isFile) {
                appendLine("[serial]")
                appendLine(paths.serialLog.readText().takeLast(2000))
            }
            if (paths.qemuLog.isFile) {
                appendLine("[qemu]")
                appendLine(paths.qemuLog.readText().takeLast(2000))
            }
        }.trim()
    }.getOrDefault("")

    private fun stateDescription(state: RuntimeState): String = when (state) {
        is RuntimeState.Error -> "${state.code}：${state.message}"
        is RuntimeState.Preparing -> "准备中 ${state.phase.label}"
        is RuntimeState.Booting -> "启动中"
        RuntimeState.NotInstalled -> "未安装"
        is RuntimeState.Stopped -> "已停止"
        is RuntimeState.Ready -> "就绪"
        is RuntimeState.Degraded -> "降级：${state.reason}"
        is RuntimeState.Stopping -> "停止中"
    }

    private fun WorkspaceShareMode.label(): String = "统一工作区（应用私有，9p 挂载到虚拟机）"

    companion object {
        const val BOOT_TIMEOUT_MS = 90_000L
        private const val AGENT_HELLO_PROBE_MS = 4_000L
        // guest wmb-clean-shutdown 会并行停止最多 5s 的服务、等待后台 OpenRC 最多 5s，
        // 再做两次正常 umount + sync；宿主宽限必须覆盖整段预算，避免数据库/文件系统被强杀。
        const val GRACEFUL_SHUTDOWN_MS = 20_000L
        const val HEARTBEAT_INTERVAL_MS = 5_000L
        private val FATAL_AUTO_RESTART_CODES = setOf(
            RuntimeErrorCode.IMAGE_MISSING,
            RuntimeErrorCode.IMAGE_CORRUPT,
            RuntimeErrorCode.DISK_ALLOC_FAILED,
            RuntimeErrorCode.WORKSPACE_UNAVAILABLE,
            RuntimeErrorCode.WORKSPACE_MOUNT_FAILED,
        )
    }
}

/**
 * QEMU Guest 内的一个执行会话：stdout/stderr 流帧 → ExecEvent；
 * 退出码来自 job.wait；支持 stdin、信号与窗口大小调整。
 *
 * Guest Agent 断线时不立即终结会话：保留已消费的流字节位置等待运行时重连，
 * 重连后通过 job.attach 补齐环形缓冲中的缺失输出并继续接收实时流。
 */
class QemuExecSession(
    private val client: GuestAgentClient,
    override val engine: RuntimeEngine,
    override val jobId: String?,
    private val pid: Int,
    initialStdinStreamId: Int,
    initialStdoutStreamId: Int,
    initialStderrStreamId: Int,
    val tty: Boolean,
    private val scope: CoroutineScope,
    initialAttach: JobAttachPlan? = null,
    private val onFinished: (String?) -> Unit = {},
) : PtySession {
    override val id: String = "qemu-" + (jobId ?: System.currentTimeMillis())
    // 有界事件通道：消费方过慢时 pump 在 send 处挂起，反向阻塞有界 WAG 收件箱并触发 seq 缺口提示，
    // 不让高输出任务把宿主堆撑爆。128 帧≈最多 8MB/会话。
    private val channel = Channel<ExecEvent>(EXEC_EVENT_CAPACITY)
    override val events: Flow<ExecEvent> = channel.receiveAsFlow()
    private val exitDeferred = CompletableDeferred<ExecExit>()

    private val stateLock = Any()
    @Volatile private var stdinStreamId = initialStdinStreamId
    @Volatile private var stdoutStreamId = initialStdoutStreamId
    @Volatile private var stderrStreamId = if (initialStderrStreamId == initialStdoutStreamId) 0 else initialStderrStreamId
    private var stdoutConsumed = 0L
    private var stderrConsumed = 0L
    @Volatile private var finished = false
    @Volatile private var detached = false
    @Volatile private var pumpJob: Job? = null
    private val pumpMutex = Mutex()

    init {
        channel.trySend(ExecEvent.Started(jobId ?: id, pid))
        if (jobId == null) {
            finish(-1, null, "agent 未返回 jobId")
        } else {
            pumpJob = scope.launch(Dispatchers.IO) { runPump(initialAttach) }
        }
    }

    fun isFinished(): Boolean = finished

    /** 会话因 Guest Agent 断线暂停、等待重新附着。 */
    fun needsReattach(): Boolean = !finished && detached

    /**
     * Guest Agent 重连后重新附着到 guest 内仍存活的 job：
     * 上报已消费 seq，补发环形缓冲里缺失的输出（不足时上报 OutputGap），然后继续等待退出。
     */
    suspend fun reattach(timeoutMs: Long = 10_000): Boolean = pumpMutex.withLock {
        if (finished) return@withLock true
        val id = jobId ?: return@withLock false
        val stdoutSeq: Long
        val stderrSeq: Long
        synchronized(stateLock) {
            stdoutSeq = stdoutConsumed
            stderrSeq = stderrConsumed
        }
        val response = client.requestOk(
            GuestAgentProtocol.METHOD_JOB_ATTACH,
            JSONObject()
                .put("jobId", id)
                .put("lastStdoutSeq", stdoutSeq)
                .put("lastStderrSeq", stderrSeq),
            timeoutMs = timeoutMs,
        )
        val plan = JobAttachPlanner.plan(response, stdoutSeq, stderrSeq)
        val old = pumpJob
        pumpJob = null
        detached = false
        old?.cancel()
        runCatching { old?.join() }
        if (finished) return@withLock true
        pumpJob = scope.launch(Dispatchers.IO) { runPump(plan) }
        true
    }

    /** 虚拟机停止或崩溃时终结会话：上报错误与退出码，避免上游永久等待。 */
    fun fail(message: String) {
        if (finished) return
        pumpJob?.cancel()
        finish(-1, null, message)
    }

    private suspend fun CoroutineScope.runPump(initial: JobAttachPlan?) {
        val collectors = mutableListOf<Job>()
        try {
            if (initial != null) applyAttachPlan(initial)
            val outId = stdoutStreamId
            val errId = stderrStreamId
            if (outId > 0) collectors += launch { collectStream(outId, stdout = true) }
            if (errId > 0 && errId != outId) collectors += launch { collectStream(errId, stdout = false) }
            val waited = client.requestOk(
                GuestAgentProtocol.METHOD_JOB_WAIT,
                JSONObject().put("jobId", jobId ?: ""),
                timeoutMs = JOB_WAIT_TIMEOUT_MS,
            )
            // job.wait 响应可能先于最后一批 STREAM_DATA/STREAM_END 到达，短暂等待收集器排空
            if (collectors.isNotEmpty()) {
                withTimeoutOrNull(STREAM_DRAIN_TIMEOUT_MS) { collectors.forEach { it.join() } }
            }
            val exitCode = waited.optInt("exitCode", -1)
            val signal = if (waited.has("signal") && !waited.isNull("signal")) waited.optInt("signal") else null
            finish(exitCode, signal, null)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            if (isAgentDisconnected(t)) {
                // 不关闭通道：等待运行时重连后调用 reattach 恢复输出
                detached = true
            } else {
                finish(-1, null, t.message ?: t.javaClass.simpleName)
            }
        } finally {
            collectors.forEach { it.cancel() }
        }
    }

    private fun applyAttachPlan(plan: JobAttachPlan) {
        stdinStreamId = plan.stdinStreamId
        stdoutStreamId = plan.stdoutStreamId
        stderrStreamId = plan.stderrStreamId
        emitReplay("stdout", plan.stdout) { chunk -> channel.trySend(ExecEvent.Stdout(chunk)) }
        emitReplay("stderr", plan.stderr) { chunk -> channel.trySend(ExecEvent.Stderr(chunk)) }
    }

    private fun emitReplay(stream: String, plan: StreamReplayPlan, emit: (ByteArray) -> Unit) {
        if (plan.gapBytes > 0) channel.trySend(ExecEvent.OutputGap(stream, plan.gapBytes))
        if (plan.replay.isNotEmpty()) emit(plan.replay)
        synchronized(stateLock) {
            if (stream == "stdout") {
                stdoutConsumed = maxOf(stdoutConsumed, plan.consumedAfter)
            } else {
                stderrConsumed = maxOf(stderrConsumed, plan.consumedAfter)
            }
        }
    }

    private suspend fun collectStream(streamId: Int, stdout: Boolean) {
        try {
            client.stream(streamId).frames.collect { frame ->
                when (frame) {
                    is WagStreamFrame.Data -> {
                        val chunk = synchronized(stateLock) {
                            val consumed = if (stdout) stdoutConsumed else stderrConsumed
                            val gated = JobAttachPlanner.gateChunk(consumed, frame.seq, frame.bytes)
                            if (gated != null) {
                                if (stdout) stdoutConsumed = gated.consumedAfter else stderrConsumed = gated.consumedAfter
                            }
                            gated
                        }
                        if (chunk != null) {
                            if (chunk.gapBytes > 0) {
                                channel.send(ExecEvent.OutputGap(if (stdout) "stdout" else "stderr", chunk.gapBytes))
                            }
                            if (chunk.bytes.isNotEmpty()) {
                                if (stdout) channel.send(ExecEvent.Stdout(chunk.bytes))
                                else channel.send(ExecEvent.Stderr(chunk.bytes))
                            }
                        }
                    }

                    WagStreamFrame.End -> Unit
                    is WagStreamFrame.Error -> return@collect
                }
            }
        } catch (tail: WagStreamTailGap) {
            if (tail.bytes > 0) {
                runCatching { channel.send(ExecEvent.OutputGap(if (stdout) "stdout" else "stderr", tail.bytes)) }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // 读取流失败：由同一 pump 里的 job.wait 判断是断线（可恢复）还是会话失败
        } finally {
            client.releaseStream(streamId)
        }
    }

    private fun isAgentDisconnected(t: Throwable): Boolean {
        if (t is GuestAgentException) return t.code == "AGENT_DISCONNECTED"
        val message = t.message ?: return false
        return message.contains("Guest Agent 未连接") ||
            message.contains("Guest Agent 客户端已关闭") ||
            message.contains("Guest Agent 连接断开")
    }

    private fun finish(exitCode: Int, signal: Int?, errorMessage: String?) {
        synchronized(stateLock) {
            if (finished) return
            finished = true
        }
        if (errorMessage != null) channel.trySend(ExecEvent.Error("EXEC_FAILED", errorMessage))
        channel.trySend(ExecEvent.Exited(exitCode, signal))
        exitDeferred.complete(ExecExit(exitCode, signal))
        channel.close()
        onFinished(jobId)
    }

    override suspend fun writeStdin(bytes: ByteArray) {
        val id = stdinStreamId
        if (id <= 0) return
        client.writeStdin(id, bytes)
    }

    override suspend fun closeStdin() {
        runCatching {
            client.request(
                GuestAgentProtocol.METHOD_EXEC_WRITE,
                JSONObject().put("jobId", jobId ?: "").put("eof", true),
                timeoutMs = 5_000,
            )
        }
    }

    override suspend fun resize(cols: Int, rows: Int) {
        if (!tty || jobId == null) return
        runCatching {
            client.requestOk(
                GuestAgentProtocol.METHOD_EXEC_RESIZE,
                JSONObject().put("jobId", jobId).put("cols", cols).put("rows", rows),
                timeoutMs = 5_000,
            )
        }
    }

    override suspend fun signal(signal: String) {
        if (jobId == null) return
        client.requestOk(
            GuestAgentProtocol.METHOD_EXEC_SIGNAL,
            JSONObject().put("jobId", jobId).put("signal", signal),
            timeoutMs = 5_000,
        )
    }

    override suspend fun awaitExit(): ExecExit = exitDeferred.await()

    override suspend fun cancel() {
        runCatching { signal("TERM") }
        val exited = withTimeoutOrNull(2_000) { exitDeferred.await() }
        if (exited == null) runCatching { signal("KILL") }
    }

    companion object {
        private const val EXEC_EVENT_CAPACITY = 128
        private const val JOB_WAIT_TIMEOUT_MS = 24L * 60 * 60 * 1000
        private const val STREAM_DRAIN_TIMEOUT_MS = 1_500L

        /** 重新附着到 Guest 内已有的 job：首次附着没有历史消费位置，直接补发环形缓冲内容。 */
        suspend fun attach(
            client: GuestAgentClient,
            engine: RuntimeEngine,
            jobId: String,
            scope: CoroutineScope,
            onFinished: (String?) -> Unit = {},
            timeoutMs: Long = 10_000,
        ): QemuExecSession {
            val response = client.requestOk(
                GuestAgentProtocol.METHOD_JOB_ATTACH,
                JSONObject()
                    .put("jobId", jobId)
                    .put("lastStdoutSeq", 0L)
                    .put("lastStderrSeq", 0L),
                timeoutMs = timeoutMs,
            )
            val plan = JobAttachPlanner.plan(response, 0L, 0L)
            return QemuExecSession(
                client = client,
                engine = engine,
                jobId = jobId,
                pid = plan.pid,
                initialStdinStreamId = plan.stdinStreamId,
                initialStdoutStreamId = plan.stdoutStreamId,
                initialStderrStreamId = plan.stderrStreamId,
                tty = plan.tty,
                scope = scope,
                initialAttach = plan,
                onFinished = onFinished,
            )
        }
    }
}
