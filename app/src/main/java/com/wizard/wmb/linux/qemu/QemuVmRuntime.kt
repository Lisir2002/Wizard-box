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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64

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
    private var heartbeatJob: Job? = null
    private var exitWatcherJob: Job? = null
    private var activeConfig: RuntimeConfig = configProvider()
    private var activeImageVersion: String = "rootfs"
    private var lastReadyStartedAt: Long = 0L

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
        val requested = configProvider()
        _state.value = RuntimeState.Preparing(PreparePhase.LOCKING, "单实例检查")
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

        _state.value = RuntimeState.Preparing(PreparePhase.CHECKING_DISKS, "检查数据盘")
        imageManager.ensureDataDisk(requested.dataDiskSizeBytes)
            .getOrElse { throw VmStartException(RuntimeErrorCode.DISK_ALLOC_FAILED, "准备数据盘失败：${it.message}") }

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

        val paths = imageManager.paths()
        listOf(paths.runDir, paths.logsDir).forEach { it.mkdirs() }
        paths.qmpSocket.delete()
        paths.agentSocket.delete()
        paths.serialLog.delete()
        paths.qemuLog.delete()
        paths.pidFile.delete()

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
        val bootStartedAt = System.currentTimeMillis()
        val launched = try {
            launcher.start(spec)
        } catch (t: Throwable) {
            throw VmStartException(RuntimeErrorCode.QEMU_LAUNCH_FAILED, "QEMU 进程启动失败：${t.message}", logTail())
        }
        process = launched
        _state.value = RuntimeState.Booting(bootStartedAt, 0L)
        startExitWatcher(launched)

        waitForKernelReady(launched, bootStartedAt, paths)

        // QMP 建连与状态确认
        try {
            withTimeout(10_000) { qmp.connect(paths.qmpSocket, 8_000) }
            val qmpStatus = withTimeout(5_000) { qmp.queryStatus() }
            if (!qmpStatus.running) {
                throw VmStartException(RuntimeErrorCode.QEMU_LAUNCH_FAILED, "QEMU 已启动但未处于 running：${qmpStatus.status}")
            }
        } catch (t: VmStartException) {
            throw t
        } catch (t: Throwable) {
            throw VmStartException(RuntimeErrorCode.QEMU_LAUNCH_FAILED, "QMP 建连失败：${t.message}", logTail())
        }

        // Guest Agent 握手
        val hello = try {
            withTimeout(20_000) { agent.connect(paths.agentSocket, 10_000) }
        } catch (t: Throwable) {
            throw VmStartException(RuntimeErrorCode.AGENT_TIMEOUT, "Guest Agent 未就绪：${t.message}", logTail())
        }
        val workspaceMounted = hello.optBoolean("workspaceMounted", true)
        val dataMounted = hello.optBoolean("dataMounted", true)
        if (!workspaceMounted) {
            throw VmStartException(RuntimeErrorCode.WORKSPACE_MOUNT_FAILED, "guest 9p 共享工作区挂载失败", logTail())
        }
        ensureDataDiskMounted(dataMounted)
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

        val now = System.currentTimeMillis()
        lastReadyStartedAt = now
        _state.value = RuntimeState.Ready(
            startedAtMs = bootStartedAt,
            imageVersion = activeImageVersion,
            workspaceMode = effective.workspaceMode,
        )
        startHeartbeat()
        policy.onStateChanged(_state.value, metricsProvider())
        WizardLogger.i("QemuVmRuntime", "QEMU 虚拟机就绪：${now - bootStartedAt}ms，image=$activeImageVersion，mode=${effective.workspaceMode.id}")
    }

    /**
     * 1.3.0 数据盘模板最初没有写入 .wmb-data 标记，旧 Guest Agent 会把已挂载的 /data
     * 误报为 dataMounted=false。这里先在 guest 内确认 /data 确实在 /proc/mounts 中，
     * 再补齐两个数据布局标记并复核；初始镜像已装好的设备无需重新下载 196MB 系统盘。
     */
    private suspend fun ensureDataDiskMounted(reportedDataMounted: Boolean) {
        if (reportedDataMounted) return
        val script = "if ! grep -q ' /data ' /proc/mounts 2>/dev/null; then exit 42; fi; " +
            "mkdir -p /data || exit 43; " +
            "[ -f /data/.wmb-data ] || printf 'phase1\\n' > /data/.wmb-data || exit 44; " +
            "[ -f /data/.wmb-vm-data.json ] || printf '{\"format\":1,\"createdBy\":\"wmb-guest\"}\\n' > /data/.wmb-vm-data.json || exit 45; " +
            "echo data-marker-repaired"
        val result = runCatching {
            agent.requestOk(
                GuestAgentProtocol.METHOD_EXEC_RUN,
                JSONObject()
                    .put("argv", JSONArray().put("/bin/sh").put("-c").put(script))
                    .put("timeoutMs", 5_000),
                timeoutMs = 8_000,
            )
        }.getOrNull()
        if (result == null || result.optInt("exitCode", -1) != 0) {
            throw VmStartException(RuntimeErrorCode.DISK_ALLOC_FAILED, "guest 数据盘未挂载", logTail())
        }
        val info = runCatching {
            agent.requestOk(GuestAgentProtocol.METHOD_SYSTEM_INFO, timeoutMs = 5_000)
        }.getOrNull()
        if (info?.optBoolean("dataMounted", false) != true) {
            throw VmStartException(RuntimeErrorCode.DISK_ALLOC_FAILED, "guest 数据盘挂载状态确认失败", logTail())
        }
        WizardLogger.i("QemuVmRuntime", "已补齐 guest 数据盘缺失的元数据标记")
    }

    private suspend fun waitForKernelReady(launched: QemuProcess, bootStartedAt: Long, paths: VmPaths) {
        val deadline = System.currentTimeMillis() + BOOT_TIMEOUT_MS
        var readyLine: String? = null
        while (System.currentTimeMillis() < deadline) {
            val exit = launched.exitCodeFlow.value
            if (exit != null) {
                throw VmStartException(
                    RuntimeErrorCode.QEMU_CRASHED,
                    "QEMU 在启动阶段退出（exit=$exit）",
                    logTail(),
                )
            }
            val text = runCatching { if (paths.serialLog.isFile) paths.serialLog.readText() else "" }.getOrDefault("")
            readyLine = text.lineSequence().lastOrNull {
                it.startsWith("WMB_PHASE1_READY") || it.startsWith("WMB_PHASE0_READY")
            }
            if (readyLine != null) break
            _state.value = RuntimeState.Booting(bootStartedAt, System.currentTimeMillis() - bootStartedAt)
            delay(200)
        }
        val line = readyLine
            ?: throw VmStartException(RuntimeErrorCode.BOOT_TIMEOUT, "等待 guest 启动超时（${BOOT_TIMEOUT_MS / 1000}s）", logTail())
        val fields = line.split(" ").mapNotNull {
            val i = it.indexOf('=')
            if (i > 0) it.substring(0, i) to it.substring(i + 1) else null
        }.toMap()
        val hostMount = fields["host_mount"] ?: fields["workspace_mount"]
        if (hostMount != null && hostMount != "ok") {
            throw VmStartException(RuntimeErrorCode.WORKSPACE_MOUNT_FAILED, "guest 9p 挂载失败：$line", logTail())
        }
        val rootBind = fields["root_bind"]
        if (rootBind != null && rootBind != "ok" && rootBind != "skip") {
            throw VmStartException(RuntimeErrorCode.WORKSPACE_MOUNT_FAILED, "guest 工作区 bind 到 /root 失败：$line", logTail())
        }
        if (rootBind == "ok" && fields["share_mark"] != null && fields["share_mark"] != "ok") {
            throw VmStartException(RuntimeErrorCode.WORKSPACE_MOUNT_FAILED, "guest 共享工作区目录不可用：$line", logTail())
        }
        val dataMount = fields["data_mount"]
        if (dataMount != null && dataMount != "ok") {
            throw VmStartException(RuntimeErrorCode.DISK_ALLOC_FAILED, "guest 数据盘挂载失败：$line", logTail())
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            var failures = 0
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                val current = _state.value
                if (current !is RuntimeState.Ready && current !is RuntimeState.Degraded) break
                val ok = runCatching { agent.ping("hb", 4_000); true }.getOrDefault(false)
                if (ok) {
                    failures = 0
                    if (_state.value is RuntimeState.Degraded) {
                        _state.value = RuntimeState.Ready(
                            startedAtMs = lastReadyStartedAt,
                            imageVersion = activeImageVersion,
                            workspaceMode = activeConfig.workspaceMode,
                        )
                    }
                    continue
                }
                failures++
                if (failures >= 3 && _state.value is RuntimeState.Ready) {
                    _state.value = RuntimeState.Degraded("Guest Agent 心跳超时", System.currentTimeMillis())
                    WizardLogger.w("QemuVmRuntime", "Guest Agent 心跳连续超时，进入 Degraded 并尝试重连")
                }
                if (_state.value is RuntimeState.Degraded) {
                    val reconnected = runCatching {
                        agent.connect(imageManager.paths().agentSocket, 3_000)
                        true
                    }.getOrDefault(false)
                    if (reconnected) {
                        failures = 0
                        _state.value = RuntimeState.Ready(
                            startedAtMs = lastReadyStartedAt,
                            imageVersion = activeImageVersion,
                            workspaceMode = activeConfig.workspaceMode,
                        )
                        WizardLogger.i("QemuVmRuntime", "Guest Agent 重连成功，恢复 Ready")
                    }
                }
            }
        }
    }

    private fun startExitWatcher(launched: QemuProcess) {
        exitWatcherJob?.cancel()
        exitWatcherJob = scope.launch(Dispatchers.IO) {
            val code = launched.exitCodeFlow.first { it != null } ?: return@launch
            if (process !== launched) return@launch
            val current = _state.value
            if (current is RuntimeState.Stopping || current is RuntimeState.Stopped || current is RuntimeState.Error) return@launch
            _state.value = RuntimeState.Error(
                code = RuntimeErrorCode.QEMU_CRASHED,
                message = "QEMU 进程异常退出（exit=$code）",
                recoverable = true,
                detail = logTail(),
            )
            runCatching { agent.close() }
            runCatching { qmp.close() }
            releasePortLeases()
        }
    }

    private fun cleanupFailedStart() {
        heartbeatJob?.cancel()
        exitWatcherJob?.cancel()
        val p = process
        process = null
        scope.launch(Dispatchers.IO) {
            runCatching { agent.close() }
            runCatching { qmp.close() }
            if (p != null) runCatching { launcher.stop(p, graceful = false, timeoutMs = 3_000) }
            releasePortLeases()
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
        val current = _state.value
        if (current is RuntimeState.Stopped || current is RuntimeState.NotInstalled) {
            if (process != null) forceKillProcess()
            return@withLock Result.success(Unit)
        }
        _state.value = RuntimeState.Stopping(graceful)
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
        process = null
        val now = System.currentTimeMillis()
        _state.value = RuntimeState.Stopped(now)
        policy.onStateChanged(_state.value, metricsProvider())
        Result.success(Unit)
    }

    private suspend fun forceKillProcess() {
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
        val safeWorkspace = com.wizard.wmb.linux.WorkspaceStore.safeId(workspaceId)
        val guestCwd = shareManager.guestCwd(activeConfig.workspaceMode, RuntimeEngine.QEMU_VM, safeWorkspace)
        val resolvedCwd = when {
            cwd.isNullOrBlank() -> guestCwd
            cwd.startsWith("/") -> cwd
            else -> "$guestCwd/$cwd"
        }
        val argv = JSONArray()
        command.forEach { argv.put(it) }
        val envJson = JSONObject()
        env.forEach { (k, v) -> envJson.put(k, v) }
        val params = JSONObject()
            .put("argv", argv)
            .put("cwd", resolvedCwd)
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
        return QemuExecSession(
            client = agent,
            engine = RuntimeEngine.QEMU_VM,
            jobId = jobId,
            pid = pid,
            stdinStreamId = stdinId,
            stdoutStreamId = stdoutId,
            stderrStreamId = if (stdoutId == stderrId) 0 else stderrId,
            tty = tty,
            scope = scope,
        )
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

    override suspend fun attachJob(jobId: String): Result<ExecSession> =
        Result.failure(UnsupportedOperationException("Phase 1 暂不支持宿主重连后的任务附着，将在 Phase 2 实现"))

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

    override suspend fun listPorts(): List<PortRule> = portManager.list()

    override suspend fun addPortForward(request: PortForwardRequest): Result<PortRule> = runCatching {
        val rule = portManager.add(request, activeConfig).getOrThrow()
        if (_state.value is RuntimeState.Ready) {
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
        if (_state.value is RuntimeState.Ready) {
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
        if (raw.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(raw)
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
                .put("dataBase64", Base64.getEncoder().encodeToString(chunk))
                .put("append", append || !first)
                .put("truncate", !append && first)
            agent.requestOk(GuestAgentProtocol.METHOD_FS_WRITE, params, timeoutMs = 30_000)
            first = false
            offset += len
        }
    }

    override suspend fun logs(tail: Int): List<RuntimeLogEntry> = diagnostics.logs(tail)

    override suspend fun exportDiagnostics(): Result<File> = diagnostics.exportDiagnostics()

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
        const val GRACEFUL_SHUTDOWN_MS = 8_000L
        const val HEARTBEAT_INTERVAL_MS = 5_000L
    }
}

/**
 * QEMU Guest 内的一个执行会话：stdout/stderr 流帧 → ExecEvent；
 * 退出码来自 job.wait；支持 stdin、信号与窗口大小调整。
 */
class QemuExecSession(
    private val client: GuestAgentClient,
    override val engine: RuntimeEngine,
    override val jobId: String?,
    private val pid: Int,
    private val stdinStreamId: Int,
    private val stdoutStreamId: Int,
    private val stderrStreamId: Int,
    val tty: Boolean,
    private val scope: CoroutineScope,
) : PtySession {
    override val id: String = "qemu-" + (jobId ?: System.currentTimeMillis())
    private val channel = Channel<ExecEvent>(Channel.UNLIMITED)
    override val events: Flow<ExecEvent> = channel.receiveAsFlow()
    private val exitDeferred = kotlinx.coroutines.CompletableDeferred<ExecExit>()
    private val pumpJob: Job

    init {
        channel.trySend(ExecEvent.Started(jobId ?: id, pid))
        pumpJob = scope.launch(Dispatchers.IO) {
            try {
                val collectors = mutableListOf<Job>()
                if (stdoutStreamId > 0) {
                    collectors += launch {
                        client.stream(stdoutStreamId).frames.collect { frame ->
                            when (frame) {
                                is WagStreamFrame.Data -> channel.trySend(ExecEvent.Stdout(frame.bytes))
                                WagStreamFrame.End -> Unit
                                is WagStreamFrame.Error -> channel.trySend(ExecEvent.Error("STREAM_ERROR", frame.message))
                            }
                        }
                    }
                }
                if (stderrStreamId > 0 && stderrStreamId != stdoutStreamId) {
                    collectors += launch {
                        client.stream(stderrStreamId).frames.collect { frame ->
                            when (frame) {
                                is WagStreamFrame.Data -> channel.trySend(ExecEvent.Stderr(frame.bytes))
                                WagStreamFrame.End -> Unit
                                is WagStreamFrame.Error -> channel.trySend(ExecEvent.Error("STREAM_ERROR", frame.message))
                            }
                        }
                    }
                }
                collectors.forEach { it.join() }
                val waited = client.requestOk(
                    GuestAgentProtocol.METHOD_JOB_WAIT,
                    JSONObject().put("jobId", jobId ?: ""),
                    timeoutMs = JOB_WAIT_TIMEOUT_MS,
                )
                val exitCode = waited.optInt("exitCode", -1)
                val signal = if (waited.has("signal") && !waited.isNull("signal")) waited.optInt("signal") else null
                channel.trySend(ExecEvent.Exited(exitCode, signal))
                exitDeferred.complete(ExecExit(exitCode, signal))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                channel.trySend(ExecEvent.Error("EXEC_FAILED", t.message ?: t.javaClass.simpleName))
                exitDeferred.complete(ExecExit(-1))
            } finally {
                channel.close()
            }
        }
    }

    override suspend fun writeStdin(bytes: ByteArray) {
        if (stdinStreamId <= 0) return
        client.writeStdin(stdinStreamId, bytes)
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
        private const val JOB_WAIT_TIMEOUT_MS = 24L * 60 * 60 * 1000
    }
}