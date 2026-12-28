package com.wizard.wmb.linux.runtime

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import com.wizard.wmb.core.agent.ApkPackageNames
import com.wizard.wmb.core.model.WorkspaceDefaults
import com.wizard.wmb.linux.MemoryDbProvision
import com.wizard.wmb.linux.LinuxEvent
import com.wizard.wmb.linux.LinuxSession
import com.wizard.wmb.linux.ProotFastShell
import com.wizard.wmb.linux.RootfsManifest
import com.wizard.wmb.linux.RootfsState
import com.wizard.wmb.linux.RootfsStore
import com.wizard.wmb.linux.RootfsUpgrade
import com.wizard.wmb.linux.RunResult
import com.wizard.wmb.linux.SkillProvisioning
import com.wizard.wmb.linux.WorkspaceContext
import com.wizard.wmb.linux.WorkspaceStore
import com.wizard.wmb.linux.proot.ProotRsRuntime
import com.wizard.wmb.linux.qemu.AndroidQemuLauncher
import com.wizard.wmb.linux.qemu.AndroidQmpClient
import com.wizard.wmb.linux.qemu.AndroidWorkspaceShareManager
import com.wizard.wmb.linux.qemu.GuestAgentClient
import com.wizard.wmb.linux.qemu.PersistentPortForwardManager
import com.wizard.wmb.linux.qemu.QemuVmRuntime
import com.wizard.wmb.linux.qemu.RootfsVmImageManager
import com.wizard.wmb.linux.qemu.VmDiagnostics
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 * 新框架统一宿主。
 *
 * 顶层只持有这一套系统：一份从 GitHub Release 安装的 rootfs 包、一份应用私有统一工作区。
 * 极速模式由 [ProotFastShell] 直接执行 proot-rs；QEMU 虚拟机从同一 rootfs 生成持久系统盘后启动。
 * 两者默认看到同一份 `/root` 工作区，不再有旧 proot LinuxEnv 容器框架。
 */
class LinuxRuntimeHost(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val selfCheckBusy = AtomicBoolean(false)

    /** 单一 rootfs 包与 VM 运行时资源清单（均指向 GitHub Release） */
    val rootfs: RootfsStore = RootfsStore(app)
    val workspaceStore: WorkspaceStore = WorkspaceStore(app)
    private val fastShell = ProotFastShell(app, rootfs, workspaceStore)

    private val installScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var installJob: Job? = null
    private var toolingJob: Job? = null
    private val provisionMutex = Mutex()
    private val curlMutex = Mutex()
    private val apkMutex = Mutex()

    @Volatile private var provisionError: String? = null
    @Volatile private var curlInstallFailed = false
    @Volatile private var pythonInstallFailed = false
    @Volatile private var pythonError: String? = null
    @Volatile private var rootfsSwapping = false

    val config: RuntimeConfig = RuntimeConfig(
        workspaceId = "default",
        vcpu = 2,
        memoryMb = 2048,
        dataDiskSizeBytes = 8L * 1024 * 1024 * 1024,
        workspaceMode = WorkspaceShareMode.LOCAL,
        tbSizeMb = 256,
    )

    val imageManager: RootfsVmImageManager = RootfsVmImageManager(app, rootfs) { dest, label, sizeBytes, sourceDir ->
        buildExt4(dest, label, sizeBytes, sourceDir)
    }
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

    val state: StateFlow<RootfsState> get() = rootfs.state

    private val _provisioned = MutableStateFlow(isProvisioned())
    val provisioned: StateFlow<Boolean> = _provisioned.asStateFlow()

    @Volatile
    var activeWorkspaceId: String = WorkspaceDefaults.DEFAULT_ID
        private set

    fun setActiveWorkspace(workspaceId: String) {
        activeWorkspaceId = workspaceId.ifBlank { WorkspaceDefaults.DEFAULT_ID }
    }

    fun workDir(workspaceId: String = activeWorkspaceId): File = workspaceStore.workspaceDir(workspaceId)
    val workDir: File get() = workspaceStore.workspaceDir(activeWorkspaceId)
    fun workspaceTmpDir(workspaceId: String = activeWorkspaceId): File = workspaceStore.tmpDir(workspaceId)
    fun workspaceDirectory(workspaceId: String): File = workspaceStore.workspaceDir(workspaceId)
    fun deleteWorkspaceData(workspaceId: String) = workspaceStore.deleteWorkspace(workspaceId)

    private suspend fun currentWorkspaceId(): String =
        currentCoroutineContext()[WorkspaceContext]?.workspaceId ?: activeWorkspaceId

    fun rootfsVersion(): String = rootfs.rootfsVersion()
    fun rootfsDirectory(): File = rootfs.rootfsDir
    fun rootfsSizeBytes(): Long = rootfs.rootfsSizeBytes()
    fun manifest(): RootfsManifest? = rootfs.manifest()
    fun upgradePending(): Boolean = rootfs.upgradePending()
    fun isReady(): Boolean = rootfs.isInstalled()
    fun isProvisioned(): Boolean {
        val version = rootfs.manifest()?.rootfsVersion ?: return false
        return rootfs.isInstalled() && MemoryDbProvision.isProvisioned(rootfs.rootfsDir, version)
    }
    fun provisionError(): String? = provisionError
    fun hasCurl(): Boolean = File(rootfs.rootfsDir, "usr/bin/curl").isFile
    fun hasPython3(): Boolean = File(rootfs.rootfsDir, "usr/bin/python3").isFile
    fun pythonDiagnostic(): String? = pythonError

    fun refreshState() {
        rootfs.refreshState()
        val provisionedNow = isProvisioned().also { _provisioned.value = it }
        if (rootfs.isInstalled() && provisionedNow) ensureToolingAsync()
        if (!provisionedNow && rootfs.isInstalled() && rootfs.state.value is RootfsState.Ready) {
            WizardLogger.w(
                "LinuxRuntimeHost",
                "环境状态与记忆库标记不一致：" +
                    MemoryDbProvision.provisionStatus(rootfs.rootfsDir, rootfs.manifest()?.rootfsVersion.orEmpty()),
            )
        }
    }

    fun install() {
        if (installJob?.isActive == true) return
        installJob = installScope.launch {
            try {
                workspaceStore.prepareAll()
                val upgrading = rootfs.isInstalled() && rootfs.upgradePending()
                if (upgrading) {
                    WizardLogger.i("LinuxRuntimeHost", "检测到 rootfs 升级，先停止极速模式内的数据库服务")
                    val stopped = runCatching {
                        runUnprivileged(MemoryDbProvision.stopRuntimeServicesScript(), 45_000L)
                    }.getOrNull()
                    if (stopped == null || stopped.exitCode != 0) {
                        WizardLogger.w(
                            "LinuxRuntimeHost",
                            "升级前停止数据库服务未正常完成（exit=" + (stopped?.exitCode ?: "异常") +
                                "）：" + (stopped?.output?.trim()?.takeLast(300) ?: "无输出，将继续按快照校验保护数据"),
                        )
                    }
                    rootfsSwapping = true
                }
                val installed = try {
                    rootfs.install()
                } finally {
                    rootfsSwapping = false
                }
                if (!installed) return@launch
                rootfs.markProvisioning()
                val provisioned = ensureProvisioned()
                _provisioned.value = provisioned
                if (provisioned) {
                    rootfs.markReady()
                } else {
                    rootfs.markProvisionFailed(provisionError ?: "内置记忆库初始化失败，请重试或查看运行日志")
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                markProvisionException(error)
            }
        }
    }

    fun cancelInstall() {
        installJob?.cancel()
    }

    private fun markProvisionException(error: Throwable) {
        _provisioned.value = false
        val message = "内置记忆库初始化失败：" + (error.message ?: error.javaClass.simpleName)
        provisionError = message
        WizardLogger.w("LinuxRuntimeHost", message, error)
        rootfs.markProvisionFailed(message)
    }

    fun ensureProvisionedAsync() {
        if (installJob?.isActive == true) return
        if (!rootfs.isInstalled()) {
            refreshState()
            return
        }
        if (isProvisioned()) {
            refreshState()
            ensureToolingAsync()
            return
        }
        installJob = scope.launch {
            try {
                rootfs.markProvisioning()
                val provisioned = ensureProvisioned()
                _provisioned.value = provisioned
                if (provisioned) rootfs.markReady()
                else rootfs.markProvisionFailed(provisionError ?: "内置记忆库初始化失败，请重试或查看运行日志")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                markProvisionException(error)
            }
        }
    }

    suspend fun ensurePython3(): Boolean {
        if (!rootfs.isInstalled()) return false
        if (hasPython3()) {
            pythonError = null
            return true
        }
        if (pythonInstallFailed) return false
        return curlMutex.withLock {
            if (hasPython3()) return@withLock true
            if (pythonInstallFailed) return@withLock false
            rootfs.prepareDirs()
            prepareContainerDns()
            WizardLogger.i("LinuxRuntimeHost", "为极速模式补充 Python 3 运行时（供技能脚本使用）")
            val result = apkMutex.withLock {
                prepareApkMirrorLocked()
                runInternal(
                    command = "apk add --no-cache python3 >/var/lib/wizard/apk-python.log 2>&1 || { tail -n 20 /var/lib/wizard/apk-python.log; exit 1; }",
                    timeoutMs = 240_000L,
                    fakeRoot = true,
                )
            }
            if (result.exitCode == 0 && hasPython3()) {
                pythonError = null
                true
            } else {
                pythonInstallFailed = true
                val logTail = rootfsTail("var/lib/wizard/apk-python.log", maxLines = 20, maxChars = 600)
                val repos = rootfsTail("etc/apk/repositories", maxLines = 6, maxChars = 260).replace("\n", " ")
                val detail = buildString {
                    append("容器 Python 3 安装失败（退出码 ").append(result.exitCode)
                    val outputTail = result.output.trim().takeLast(500)
                    if (outputTail.isNotEmpty()) append("：").append(outputTail)
                    if (logTail.isNotEmpty() && !outputTail.contains(logTail.takeLast(80))) {
                        append("；apk-python.log 尾部：").append(logTail.takeLast(300))
                    }
                    if (repos.isNotEmpty()) append("；软件源：").append(repos)
                }.take(1000)
                pythonError = detail
                WizardLogger.w("LinuxRuntimeHost", detail)
                false
            }
        }
    }

    fun ensureToolingAsync() {
        if (toolingJob?.isActive == true) return
        if (!rootfs.isInstalled()) return
        toolingJob = scope.launch {
            try {
                ensurePython3()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                WizardLogger.w("LinuxRuntimeHost", "Python 3 运行环境检查异常：" + (error.message ?: "未知原因"))
            }
        }
    }

    suspend fun ensureCurl(): Boolean {
        if (!rootfs.isInstalled()) return false
        if (hasCurl()) return true
        if (curlInstallFailed) return false
        return curlMutex.withLock {
            if (hasCurl()) return@withLock true
            if (curlInstallFailed) return@withLock false
            rootfs.prepareDirs()
            prepareContainerDns()
            WizardLogger.i("LinuxRuntimeHost", "为容器补充 HTTP 客户端 curl")
            val result = apkMutex.withLock {
                prepareApkMirrorLocked()
                runInternal(
                    command = "apk add --no-cache curl >/var/lib/wizard/apk-curl.log 2>&1 || { tail -n 20 /var/lib/wizard/apk-curl.log; exit 1; }",
                    timeoutMs = 180_000L,
                    fakeRoot = true,
                )
            }
            if (result.exitCode == 0 && hasCurl()) {
                true
            } else {
                curlInstallFailed = true
                WizardLogger.w("LinuxRuntimeHost", "安装 curl 失败，将使用 busybox wget 兜底：" + result.output.take(400))
                false
            }
        }
    }

    suspend fun ensureReady(): Boolean {
        val ready = if (rootfs.isInstalled()) {
            rootfs.prepareDirs()
            true
        } else {
            rootfs.install()
        }
        if (!ready) return false
        if (isProvisioned()) {
            ensureToolingAsync()
            if (rootfs.state.value !is RootfsState.Ready) rootfs.markReady()
            return true
        }
        rootfs.markProvisioning()
        val provisioned = ensureProvisioned()
        _provisioned.value = provisioned
        if (provisioned) rootfs.markReady() else rootfs.markProvisionFailed(provisionError ?: "内置记忆库初始化失败")
        return provisioned
    }

    suspend fun runApk(
        command: String,
        timeoutMs: Long,
        onOutput: (suspend (String) -> Unit)? = null,
    ): RunResult = apkMutex.withLock {
        prepareApkMirrorLocked()
        runInternal(ApkPackageNames.wrapWithFlock(command), timeoutMs, fakeRoot = true, onOutput = onOutput)
    }

    private suspend fun prepareApkMirrorLocked() {
        val marker = File(rootfs.rootfsDir, MemoryDbProvision.MIRROR_MARKER.removePrefix("/"))
        if (marker.isFile) return
        runCatching { runInternal(MemoryDbProvision.mirrorScript(), 60_000L, fakeRoot = true) }
    }

    private fun rootfsTail(relativePath: String, maxLines: Int = 40, maxChars: Int = 1000): String {
        val file = File(rootfs.rootfsDir, relativePath.removePrefix("/"))
        if (!file.isFile) return ""
        return runCatching {
            file.readLines().takeLast(maxLines).joinToString("\n").trim().takeLast(maxChars)
        }.getOrDefault("")
    }

    private fun packageFailureDetail(result: RunResult): String {
        val outputTail = result.output.trim().takeLast(800)
        val logTail = rootfsTail("var/lib/wizard/apk.log", maxLines = 40, maxChars = 1000)
        val repos = rootfsTail("etc/apk/repositories", maxLines = 6, maxChars = 400).replace("\n", " ")
        return buildString {
            append("安装 PostgreSQL 组件失败（退出码 ").append(result.exitCode)
            if (outputTail.isNotEmpty()) append("：").append(outputTail) else if (logTail.isNotEmpty()) append("：").append(logTail)
            if (outputTail.isNotEmpty() && logTail.isNotEmpty()) {
                val tailKey = logTail.takeLast(120)
                if (tailKey.isNotBlank() && !outputTail.contains(tailKey)) append("；apk.log 尾部：").append(logTail.takeLast(500))
            }
            if (repos.isNotEmpty()) append("；软件源：").append(repos)
        }.take(1400)
    }

    suspend fun ensureProvisioned(): Boolean {
        if (!rootfs.isInstalled()) {
            provisionError = "本地 Linux 环境还没装好"
            return false
        }
        val runtimeVersion = rootfs.manifest()?.rootfsVersion.orEmpty()
        if (runtimeVersion.isBlank()) {
            provisionError = "环境清单缺少 rootfs 版本号，无法校验记忆库状态"
            return false
        }
        rootfs.prepareDirs()
        val shimSource = File(app.applicationInfo.nativeLibraryDir, "libriolu_shm.so")
        if (MemoryDbProvision.installShim(rootfs.rootfsDir, shimSource)) {
            WizardLogger.i("LinuxRuntimeHost", "已安装容器共享内存兼容库")
        }
        if (SkillProvisioning.installTool(app.assets, rootfs.rootfsDir)) {
            WizardLogger.i("LinuxRuntimeHost", "已更新容器技能工具 wmb-skill")
        }
        ensurePython3()
        if (isProvisioned()) {
            val seeded = SkillProvisioning.seedPreloaded(app.assets, rootfs.rootfsDir)
            if (seeded > 0) WizardLogger.i("LinuxRuntimeHost", "已预装 $seeded 个全局技能")
            _provisioned.value = true
            rootfs.commitUpgrade()
            return true
        }
        return provisionMutex.withLock {
            if (isProvisioned()) {
                _provisioned.value = true
                rootfs.commitUpgrade()
                return@withLock true
            }
            rootfs.prepareDirs()
            if (!MemoryDbProvision.ensureContainerUser(rootfs.rootfsDir, app.applicationInfo.uid)) {
                return@withLock failProvisioning("无法在 rootfs 内写入容器用户条目")
            }
            val seeded = SkillProvisioning.seedPreloaded(app.assets, rootfs.rootfsDir)
            if (seeded > 0) WizardLogger.i("LinuxRuntimeHost", "已预装 $seeded 个全局技能")
            RootfsUpgrade.pgVersionError(rootfs.rootfsDir, MemoryDbProvision.BUNDLED_PG_MAJOR)?.let { message ->
                provisionError = message
                return@withLock false
            }
            val missing = MemoryDbProvision.missingBundledComponents(rootfs.rootfsDir)
            if (missing.isEmpty()) {
                if (!MemoryDbProvision.isHostDirectoryReady(rootfs.rootfsDir, app.applicationInfo.uid)) {
                    return@withLock failProvisioning("容器用户与目录准备失败")
                }
            } else {
                WizardLogger.w("LinuxRuntimeHost", "当前环境包缺少内置组件：" + missing.joinToString("、") + "，尝试 apk 兼容安装")
                if (!installFallbackPackages()) return@withLock false
            }
            val database = runInternal(
                command = MemoryDbProvision.databaseInitScript(runtimeVersion),
                timeoutMs = 150_000L,
                fakeRoot = false,
            )
            if (database.exitCode != 0 || !MemoryDbProvision.isProvisioned(rootfs.rootfsDir, runtimeVersion)) {
                val detail = provisioningFailureDetail(database, "初始化内置 PostgreSQL 记忆库失败", runtimeVersion)
                return@withLock failProvisioning(detail)
            }
            provisionError = null
            _provisioned.value = true
            rootfs.commitUpgrade()
            WizardLogger.i("LinuxRuntimeHost", "容器 PostgreSQL 记忆库已就绪（环境 $runtimeVersion）")
            true
        }
    }

    private suspend fun installFallbackPackages(): Boolean {
        val packages = apkMutex.withLock {
            prepareApkMirrorLocked()
            runInternal(MemoryDbProvision.packageScript(app.applicationInfo.uid), 300_000L, fakeRoot = true)
        }
        if (packages.exitCode == 0 && MemoryDbProvision.hasPostgresRuntime(rootfs.rootfsDir)) return true
        WizardLogger.w("LinuxRuntimeHost", packageFailureDetail(packages))
        val repositories = rootfsTail("etc/apk/repositories", maxLines = 6, maxChars = 300)
        if (repositories.isNotEmpty() && !repositories.contains(MemoryDbProvision.OFFICIAL_REPOS)) {
            runCatching { runInternal(MemoryDbProvision.officialRepositoriesScript(), 30_000L, fakeRoot = true) }
            val retry = apkMutex.withLock {
                runInternal(MemoryDbProvision.packageScript(app.applicationInfo.uid), 300_000L, fakeRoot = true)
            }
            if (retry.exitCode == 0 && MemoryDbProvision.hasPostgresRuntime(rootfs.rootfsDir)) return true
        }
        failProvisioning(packageFailureDetail(packages) + "；缺失组件：" + MemoryDbProvision.missingBundledComponents(rootfs.rootfsDir).joinToString("、"))
        return false
    }

    private fun provisioningFailureDetail(result: RunResult, title: String, runtimeVersion: String): String {
        val outputTail = result.output.trim().takeLast(800)
        val initdbTail = rootfsTail("var/lib/wizard/initdb.log", maxLines = 30, maxChars = 600)
        val postgresTail = rootfsTail("var/lib/wizard/postgres.log", maxLines = 20, maxChars = 400)
        val schema = MemoryDbProvision.markerSchema(rootfs.rootfsDir)
        val runtime = MemoryDbProvision.runtimeMarker(rootfs.rootfsDir).ifBlank { "无" }
        val runtimeUid = app.applicationInfo.uid
        return buildString {
            append(title).append("（退出码 ").append(result.exitCode)
            append("；schema=").append(schema).append("，环境记录=").append(runtime)
            append("，目标环境=").append(runtimeVersion)
            append("；当前 uid=").append(runtimeUid).append("）")
            when {
                outputTail.isNotEmpty() -> append("：").append(outputTail)
                initdbTail.isNotEmpty() -> append("：").append(initdbTail)
                postgresTail.isNotEmpty() -> append("：").append(postgresTail)
                else -> append("：未捕获到输出，请查看运行日志")
            }
        }.take(1500)
    }

    private fun failProvisioning(message: String): Boolean {
        val base = message.ifBlank { "内置记忆库初始化失败，请重试或查看运行日志" }
        _provisioned.value = false
        val rolledBack = runCatching { rootfs.rollbackUpgrade() }.getOrDefault(false)
        provisionError = if (rolledBack) base + "；已回滚到升级前的环境与记忆数据，原数据未受影响" else base
        WizardLogger.w("LinuxRuntimeHost", provisionError ?: base)
        return false
    }

    suspend fun run(command: String, timeoutMs: Long): RunResult =
        if (ApkPackageNames.containsApkMutation(command)) {
            apkMutex.withLock {
                prepareApkMirrorLocked()
                runInternal(ApkPackageNames.wrapWithFlock(command), timeoutMs, fakeRoot = true)
            }
        } else {
            runInternal(command, timeoutMs, fakeRoot = true)
        }

    suspend fun runUnprivileged(command: String, timeoutMs: Long): RunResult =
        runInternal(command, timeoutMs, fakeRoot = false)

    private suspend fun runInternal(
        command: String,
        timeoutMs: Long,
        fakeRoot: Boolean,
        onOutput: (suspend (String) -> Unit)? = null,
        workspaceId: String? = null,
    ): RunResult = withContext(Dispatchers.IO) {
        if (!rootfs.isInstalled()) {
            return@withContext RunResult("本地 Linux 环境还没装好，请先在「Linux 环境」里下载安装。", 127)
        }
        val resolvedWorkspaceId = workspaceId ?: currentWorkspaceId()
        if (!rootfs.prepareDirs() || !workspaceStore.prepare(resolvedWorkspaceId)) {
            return@withContext RunResult("环境目录准备失败", 126)
        }
        prepareContainerDns()
        val nonInteractiveCommand = "exec </dev/null; export PAGER=cat GIT_PAGER=cat GIT_TERMINAL_PROMPT=0; " + command
        val session = open(
            argv = listOf("/bin/sh", "-lc", nonInteractiveCommand),
            cols = 120,
            rows = 40,
            capture = true,
            fakeRoot = fakeRoot,
            workspaceId = resolvedWorkspaceId,
        ) ?: return@withContext RunResult("极速引擎当前不可用，命令未执行。", 126)
        try {
            coroutineScope {
                val collector = onOutput?.let { callback ->
                    launch(Dispatchers.IO) {
                        session.events.collect { event ->
                            if (event is LinuxEvent.Output) callback(String(event.bytes, Charsets.UTF_8))
                        }
                    }
                }
                try {
                    session.waitFor(timeoutMs)
                } finally {
                    collector?.cancel()
                }
            }
        } finally {
            session.close()
        }
    }

    private fun prepareContainerDns() {
        val servers = mutableListOf<String>()
        runCatching {
            val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = manager?.activeNetwork
            manager?.getLinkProperties(network)?.dnsServers?.forEach { address ->
                val raw = address.hostAddress?.substringBefore('%')?.trim()
                if (!raw.isNullOrEmpty()) servers.add(raw)
            }
        }
        val chosen = servers.distinct().take(4).ifEmpty { listOf("223.5.5.5", "1.1.1.1") }
        val text = chosen.joinToString("\n", postfix = "\n") { "nameserver $it" }
        runCatching {
            rootfs.resolvConfFile.writeText(text)
            rootfs.resolvConfFile.setReadable(true, false)
        }
    }

    suspend fun openCommand(
        command: String,
        capture: Boolean = false,
        fakeRoot: Boolean = true,
        keepAlive: Boolean = false,
    ): LinuxSession? {
        if (!rootfs.isInstalled()) return null
        val workspaceId = currentWorkspaceId()
        return open(
            argv = listOf("/bin/sh", "-lc", "export PAGER=cat GIT_PAGER=cat GIT_TERMINAL_PROMPT=0; " + command),
            cols = 120,
            rows = 40,
            capture = capture,
            fakeRoot = fakeRoot,
            workspaceId = workspaceId,
        )
    }

    suspend fun openInteractive(cols: Int, rows: Int, workspaceId: String = activeWorkspaceId): LinuxSession? {
        if (!rootfs.isInstalled()) return null
        ensureProvisionedAsync()
        return open(listOf("/bin/sh", "-l"), cols, rows, capture = false, workspaceId = workspaceId)
    }

    private suspend fun open(
        argv: List<String>,
        cols: Int,
        rows: Int,
        capture: Boolean,
        fakeRoot: Boolean = true,
        workspaceId: String? = null,
        extraBinds: List<String> = emptyList(),
        timeoutGuard: Boolean = true,
    ): LinuxSession? = withContext(Dispatchers.IO) {
        if (rootfsSwapping) {
            WizardLogger.w("LinuxRuntimeHost", "rootfs 正在替换，暂不打开新的容器会话")
            return@withContext null
        }
        val resolvedWorkspaceId = workspaceId ?: currentWorkspaceId()
        if (!rootfs.prepareDirs() || !workspaceStore.prepare(resolvedWorkspaceId)) return@withContext null
        prepareContainerDns()
        fastShell.open(
            argv = argv,
            cols = cols,
            rows = rows,
            capture = capture,
            fakeRoot = fakeRoot,
            workspaceId = resolvedWorkspaceId,
            extraBinds = extraBinds,
        )
    }

    /** 由同一 rootfs 生成 VM 持久系统盘（mke2fs -d 直接填充 rootfs 内容）或空数据盘 */
    suspend fun buildExt4(
        dest: File,
        label: String,
        sizeBytes: Long,
        sourceDir: File?,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(rootfs.isInstalled()) { "请先安装 rootfs 环境包" }
            require(sizeBytes > 0) { "镜像大小无效" }
            val mke2fs = File(rootfs.rootfsDir, "sbin/mke2fs")
            require(mke2fs.isFile) { "当前 rootfs 包缺少 mke2fs，请升级到包含 OpenRC/e2fsprogs 的新版环境包" }
            dest.parentFile?.mkdirs()
            dest.delete()
            val outDir = dest.parentFile ?: error("输出目录不存在")
            File(rootfs.rootfsDir, "mnt/wmb-out").mkdirs()
            File(rootfs.rootfsDir, "mnt/wmb-src").mkdirs()
            val sizeKb = (sizeBytes / 1024L).coerceAtLeast(1024L)
            val guestOut = "/mnt/wmb-out/" + dest.name
            val script = if (sourceDir != null) {
                "set -e; rm -f " + guestOut + "; /sbin/mke2fs -q -t ext4 -F -L '" + label +
                    "' -d /mnt/wmb-src " + guestOut + " " + sizeKb + "k"
            } else {
                "set -e; rm -f " + guestOut + "; /sbin/mke2fs -q -t ext4 -F -L '" + label +
                    "' " + guestOut + " " + sizeKb + "k"
            }
            val binds = buildList {
                add(outDir.absolutePath + ":/mnt/wmb-out")
                if (sourceDir != null) add(sourceDir.absolutePath + ":/mnt/wmb-src")
            }
            val session = open(
                argv = listOf("/bin/sh", "-lc", script),
                cols = 120,
                rows = 40,
                capture = true,
                fakeRoot = true,
                workspaceId = WorkspaceDefaults.DEFAULT_ID,
                extraBinds = binds,
                timeoutGuard = false,
            ) ?: error("极速引擎不可用，无法生成 ext4 系统盘")
            try {
                val result = session.waitFor(600_000L)
                if (result.exitCode != 0 || !dest.isFile || dest.length() <= 0L) {
                    error("mke2fs 生成 ${dest.name} 失败（exit=${result.exitCode}）：" + result.output.takeLast(500))
                }
                WizardLogger.i("LinuxRuntimeHost", "ext4 镜像已生成：${dest.name}（${dest.length()} 字节，label=$label）")
            } finally {
                session.close()
            }
        }
    }

    fun startVm() {
        scope.launch {
            val result = qemu.start()
            result.exceptionOrNull()?.let { WizardLogger.w("LinuxRuntimeHost", "启动虚拟机失败：${it.message}", it) }
        }
    }

    fun stopVm(graceful: Boolean = true) {
        scope.launch {
            val result = qemu.stop(graceful)
            result.exceptionOrNull()?.let { WizardLogger.w("LinuxRuntimeHost", "停止虚拟机失败：${it.message}", it) }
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
                WizardLogger.i("LinuxRuntimeHost", "QEMU 自检通过：boot=${bootMs}ms exec=${execMs}ms image=${result.imageVersion}")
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

    fun syncBackgroundKeepAlive() = Unit

    fun shutdown() {
        fastShell.closeAll()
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

    init {
        workspaceStore.prepareAll()
        val paths = imageManager.paths()
        portManager = PersistentPortForwardManager(paths.portRulesFile, portRegistry)
        shareManager = AndroidWorkspaceShareManager(app, workspaceStore)
        diagnostics = VmDiagnostics(paths)
        proot = ProotRsRuntime(this, scope, File(app.filesDir, "linux-vm/diagnostics/proot"))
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
            mapOf(RuntimeEngine.PROOT_RS to proot, RuntimeEngine.QEMU_VM to qemu),
        )
        manager = RuntimeManager(
            runtimes = mapOf(RuntimeEngine.PROOT_RS to proot, RuntimeEngine.QEMU_VM to qemu),
            router = router,
        )
        scope.launch { proot.state.collect { manager.publishState(RuntimeEngine.PROOT_RS, it) } }
        scope.launch { qemu.state.collect { manager.publishState(RuntimeEngine.QEMU_VM, it) } }
        scope.launch { runCatching { qemu.refreshStatus() } }
    }
}
