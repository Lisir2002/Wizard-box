package com.wizard.wmb.linux.runtime

import android.app.ActivityManager
import android.content.Context
import com.wizard.wmb.linux.LinuxEnv
import com.wizard.wmb.linux.proot.ProotRsRuntime
import com.wizard.wmb.linux.qemu.AndroidQemuLauncher
import com.wizard.wmb.linux.qemu.AndroidQmpClient
import com.wizard.wmb.linux.qemu.AndroidWorkspaceShareManager
import com.wizard.wmb.linux.qemu.BundledVmImageManager
import com.wizard.wmb.linux.qemu.GuestAgentClient
import com.wizard.wmb.linux.qemu.PersistentPortForwardManager
import com.wizard.wmb.linux.qemu.QemuVmRuntime
import com.wizard.wmb.linux.qemu.VmDiagnostics
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

sealed interface VmSelfCheckState {
    data object Idle : VmSelfCheckState
    data class Running(val stage: String, val detail: String? = null) : VmSelfCheckState
    data class Passed(val result: VmSelfCheckResult) : VmSelfCheckState
    data class Failed(val stage: String, val message: String, val detail: String? = null) : VmSelfCheckState
}

data class VmSelfCheckResult(
    val bootMs: Long,
    val execMs: Long,
    val kernel: String,
    val imageVersion: String,
    val workspaceMode: WorkspaceShareMode,
    val workspacePath: String,
    val vcpu: Int,
    val memoryMb: Int,
    val memoryTotalBytes: Long,
    val memoryAvailableBytes: Long,
    val diskDataTotalBytes: Long,
    val diskDataUsedBytes: Long,
    val execStdout: String,
    val fsRoundTripOk: Boolean,
)

/**
 * 双引擎宿主装配：同一个进程里同时持有 proot-rs 极速模式与 QEMU 虚拟机，
 * 两者状态机完全独立、可同时存活；按 [RuntimeRouter] 的任务类别或显式选择路由。
 *
 * Phase 1 只把正式 QemuVmRuntime 接入 Linux 环境页做启停与自检，不改动现有工具默认执行路径。
 */
class LinuxRuntimeHost(
    context: Context,
    private val linuxEnv: LinuxEnv,
) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val selfCheckBusy = AtomicBoolean(false)

    val config: RuntimeConfig = RuntimeConfig(
        workspaceId = "default",
        vcpu = 2,
        memoryMb = 2048,
        dataDiskSizeBytes = 8L * 1024 * 1024 * 1024,
        workspaceMode = WorkspaceShareMode.LOCAL,
        tbSizeMb = 256,
    )

    val imageManager: BundledVmImageManager = BundledVmImageManager(app)
    val portRegistry: DefaultPortRegistry = DefaultPortRegistry()
    val portManager: PersistentPortForwardManager
    val shareManager: AndroidWorkspaceShareManager
    val diagnostics: VmDiagnostics
    val proot: ProotRsRuntime
    val qemu: QemuVmRuntime
    val router: DefaultRuntimeRouter
    val manager: RuntimeManager

    private val _selfCheck = MutableStateFlow<VmSelfCheckState>(VmSelfCheckState.Idle)
    val selfCheck: StateFlow<VmSelfCheckState> = _selfCheck.asStateFlow()

    init {
        val paths = imageManager.paths()
        portManager = PersistentPortForwardManager(paths.portRulesFile, portRegistry)
        shareManager = AndroidWorkspaceShareManager(app) { workspaceId -> linuxEnv.workDir(workspaceId) }
        diagnostics = VmDiagnostics(paths)
        proot = ProotRsRuntime(linuxEnv, scope, File(app.filesDir, "linux-vm/diagnostics/proot"))
        qemu = QemuVmRuntime(
            configProvider = { config },
            imageManager = imageManager,
            shareManager = shareManager,
            portManager = portManager,
            diagnostics = diagnostics,
            policy = DefaultPerformancePolicy(),
            coexistence = DefaultCoexistencePolicy(),
            launcher = AndroidQemuLauncher(
                binaryDir = File(app.applicationInfo.nativeLibraryDir),
                homeDir = app.filesDir,
                tmpDir = app.cacheDir,
            ),
            qmp = AndroidQmpClient(),
            agent = GuestAgentClient(),
            scope = scope,
            registry = portRegistry,
            metricsProvider = { readMetrics() },
        )
        router = DefaultRuntimeRouter(
            mapOf(
                RuntimeEngine.PROOT_RS to proot,
                RuntimeEngine.QEMU_VM to qemu,
            ),
        )
        manager = RuntimeManager(
            runtimes = mapOf(
                RuntimeEngine.PROOT_RS to proot,
                RuntimeEngine.QEMU_VM to qemu,
            ),
            router = router,
        )
        scope.launch { proot.state.collect { manager.publishState(RuntimeEngine.PROOT_RS, it) } }
        scope.launch { qemu.state.collect { manager.publishState(RuntimeEngine.QEMU_VM, it) } }
        scope.launch { runCatching { qemu.refreshStatus() } }
    }

    fun startVm() {
        scope.launch {
            val result = qemu.start()
            result.exceptionOrNull()?.let {
                WizardLogger.w("LinuxRuntimeHost", "启动虚拟机失败：${it.message}", it)
            }
        }
    }

    fun stopVm(graceful: Boolean = true) {
        scope.launch {
            val result = qemu.stop(graceful)
            result.exceptionOrNull()?.let {
                WizardLogger.w("LinuxRuntimeHost", "停止虚拟机失败：${it.message}", it)
            }
        }
    }

    fun runSelfCheck() {
        if (!selfCheckBusy.compareAndSet(false, true)) return
        scope.launch {
            var stage = "启动虚拟机"
            try {
                _selfCheck.value = VmSelfCheckState.Running(stage)
                val startedAt = System.currentTimeMillis()
                qemu.start().getOrThrow()
                val bootMs = System.currentTimeMillis() - startedAt

                stage = "执行命令与流式回传"
                _selfCheck.value = VmSelfCheckState.Running(stage, "uname / df / 退出码")
                val execStartedAt = System.currentTimeMillis()
                val session = qemu.exec(
                    ExecRequest(
                        command = listOf(
                            "/bin/sh", "-c",
                            "echo wmb-phase1-ok; uname -r; echo uid=$(id -u); echo rootfs=$(stat -f -c %T / 2>/dev/null || echo unknown); cat /etc/wizard-vm-release 2>/dev/null | head -n 1; pwd; df -k /data 2>/dev/null | tail -n 1",
                        ),
                        workspaceId = "default",
                        cwd = "/root",
                        timeoutMs = 15_000,
                        engine = EnginePreference.QEMU_VM,
                    ),
                ).getOrThrow()
                val events = withTimeout(25_000) { session.events.toList() }
                val execMs = System.currentTimeMillis() - execStartedAt
                val stdoutBytes = java.io.ByteArrayOutputStream()
                var exitCode: Int? = null
                var error: String? = null
                events.forEach { event ->
                    when (event) {
                        is ExecEvent.Stdout -> stdoutBytes.write(event.bytes)
                        is ExecEvent.Exited -> exitCode = event.exitCode
                        is ExecEvent.Error -> error = event.message
                        else -> Unit
                    }
                }
                val stdout = stdoutBytes.toString(Charsets.UTF_8.name())
                if (error != null) throw IllegalStateException("exec 失败：$error")
                if (exitCode != 0 || !stdout.contains("wmb-phase1-ok")) {
                    throw IllegalStateException("exec 校验失败（exit=$exitCode）：${stdout.take(300)}")
                }
                val kernel = stdout.lineSequence().drop(1).firstOrNull()?.trim().orEmpty()

                stage = "文件系统往返校验"
                _selfCheck.value = VmSelfCheckState.Running(stage, "/tmp/wmb-selfcheck.txt")
                val probeBytes = "wmb-phase1-fs-ok".toByteArray()
                qemu.writeBytes("/tmp/wmb-selfcheck.txt", probeBytes).getOrThrow()
                val readBack = qemu.readBytes("/tmp/wmb-selfcheck.txt", 0, 128).getOrThrow()
                val fsOk = readBack.contentEquals(probeBytes)
                if (!fsOk) throw IllegalStateException("fs 往返内容不一致：${readBack.size} bytes")

                stage = "读取运行时状态"
                _selfCheck.value = VmSelfCheckState.Running(stage)
                val inspection = qemu.inspect()
                val result = VmSelfCheckResult(
                    bootMs = bootMs,
                    execMs = execMs,
                    kernel = kernel.ifBlank { "Linux" },
                    imageVersion = inspection.imageVersion ?: imageManager.status().activeVersion.orEmpty(),
                    workspaceMode = inspection.workspaceMode,
                    workspacePath = shareManager.engineShareRoot(inspection.workspaceMode, RuntimeEngine.QEMU_VM).absolutePath,
                    vcpu = config.vcpu,
                    memoryMb = config.memoryMb,
                    memoryTotalBytes = inspection.memoryTotalBytes ?: 0L,
                    memoryAvailableBytes = inspection.memoryAvailableBytes ?: 0L,
                    diskDataTotalBytes = inspection.diskDataTotalBytes ?: 0L,
                    diskDataUsedBytes = inspection.diskDataUsedBytes ?: 0L,
                    execStdout = stdout.trim(),
                    fsRoundTripOk = fsOk,
                )
                _selfCheck.value = VmSelfCheckState.Passed(result)
                WizardLogger.i(
                    "LinuxRuntimeHost",
                    "QEMU 自检通过：boot=${bootMs}ms exec=${execMs}ms image=${result.imageVersion}",
                )
            } catch (t: Throwable) {
                WizardLogger.w("LinuxRuntimeHost", "QEMU 自检失败（$stage）：${t.message}", t)
                _selfCheck.value = VmSelfCheckState.Failed(
                    stage = stage,
                    message = t.message ?: t.javaClass.simpleName,
                    detail = runCatching { qemu.logs(40).joinToString("\n") { it.message } }.getOrDefault("").takeLast(1500),
                )
            } finally {
                selfCheckBusy.set(false)
            }
        }
    }

    fun resetSelfCheck() {
        if (!selfCheckBusy.get()) _selfCheck.value = VmSelfCheckState.Idle
    }

    private fun readMetrics(): RuntimeMetrics = runCatching {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        RuntimeMetrics(
            freeMemoryBytes = info.availMem,
            totalMemoryBytes = info.totalMem,
            lowMemory = info.lowMemory,
            runningHeavyTasks = if (qemu.state.value is RuntimeState.Ready) 1 else 0,
        )
    }.getOrDefault(RuntimeMetrics())
}