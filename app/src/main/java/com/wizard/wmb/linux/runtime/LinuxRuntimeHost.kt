package com.wizard.wmb.linux.runtime

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Base64
import androidx.core.content.ContextCompat
import com.wizard.wmb.core.agent.ApkPackageNames
import com.wizard.wmb.core.agent.ContainerFiles
import com.wizard.wmb.core.model.WorkspaceDefaults
import com.wizard.wmb.linux.LinuxEvent
import com.wizard.wmb.linux.LinuxSession
import com.wizard.wmb.linux.MemoryDbProvision
import com.wizard.wmb.linux.RootfsManifest
import com.wizard.wmb.linux.RootfsState
import com.wizard.wmb.linux.RootfsStore
import com.wizard.wmb.linux.RunResult
import com.wizard.wmb.linux.SessionTransport
import com.wizard.wmb.linux.WorkspaceContext
import com.wizard.wmb.linux.WorkspaceStore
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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 非交互 bash 命令 argv 拼装：启用 `pipefail`，保证管道中任一环节失败都返回非零退出码
 * （否则 `cmd ... 2>&1 | tail -5` 这类管道会永远返回 0，上层工具无法识别真实失败）。
 * Alpine 系统镜像已预装 bash。
 */
internal fun bashNonInteractiveArgv(command: String): List<String> =
    listOf("/bin/bash", "-o", "pipefail", "-lc", command)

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
 * 单一 QEMU 虚拟机宿主。
 *
 * 应用只保留 QEMU 一种运行引擎：系统镜像从 GitHub Release 下载并校验为
 * `system.ext4`，随应用启动自动拉起虚拟机；命令行、终端、后台任务、服务与
 * 内置 PostgreSQL 记忆库全部通过 Guest Agent 进入同一个虚拟机执行，
 * 工作区由应用私有目录经 9p 挂载为 guest 的 `/root`。
 */
class LinuxRuntimeHost(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val selfCheckBusy = AtomicBoolean(false)

    /** 单一系统镜像下载/安装器 */
    val rootfs: RootfsStore = RootfsStore(app)
    val workspaceStore: WorkspaceStore = WorkspaceStore(app)

    private val installScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var installJob: Job? = null
    @Volatile private var provisionJob: Job? = null
    private val provisionMutex = Mutex()
    private val curlMutex = Mutex()
    private val apkMutex = Mutex()
    private val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keepAliveLock = Any()
    private var vmWakeLock: PowerManager.WakeLock? = null
    private var keepAliveServiceStarted = false
    private var wakeLockRefreshJob: Job? = null
    @Volatile private var pausedForScreen = false
    @Volatile private var pausedForApple = false
    @Volatile private var appleSessionActive = false
    @Volatile private var applePriorityJob: Job? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> handleScreenOff()
                Intent.ACTION_SCREEN_ON -> handleScreenOn()
            }
        }
    }

    @Volatile private var provisionError: String? = null

    val config: RuntimeConfig = RuntimeConfig(
        workspaceId = "default",
        vcpu = 2,
        memoryMb = 2048,
        dataDiskSizeBytes = 8L * 1024 * 1024 * 1024,
        workspaceMode = WorkspaceShareMode.LOCAL,
        tbSizeMb = 256,
        autoStart = true,
    )

    val imageManager: RootfsVmImageManager = RootfsVmImageManager(app, rootfs)
    val portRegistry: DefaultPortRegistry = DefaultPortRegistry()
    val portManager: PersistentPortForwardManager
    val shareManager: AndroidWorkspaceShareManager
    val diagnostics: VmDiagnostics
    val qemu: QemuVmRuntime
    val router: DefaultRuntimeRouter
    val manager: RuntimeManager

    private val _selfCheck = MutableStateFlow<VmSelfCheckState>(VmSelfCheckState.Idle)
    val selfCheck: StateFlow<VmSelfCheckState> = _selfCheck.asStateFlow()

    val state: StateFlow<RootfsState> get() = rootfs.state

    private val _provisioned = MutableStateFlow(false)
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
    fun rootfsSizeBytes(): Long = rootfs.rootfsSizeBytes()
    fun manifest(): RootfsManifest? = rootfs.manifest()
    fun upgradePending(): Boolean = rootfs.upgradePending()
    fun isReady(): Boolean = rootfs.isInstalled()
    fun isProvisioned(): Boolean = _provisioned.value
    fun provisionError(): String? = provisionError
    fun hasCurl(): Boolean = rootfs.isInstalled()
    fun hasPython3(): Boolean = rootfs.isInstalled()

    fun refreshState() {
        rootfs.refreshState()
        if (!rootfs.isInstalled()) _provisioned.value = false
    }

    /**
     * 应用进程启动时调用：系统镜像已安装则自动启动虚拟机并完成记忆库初始化；
     * 未安装时保持环境页的下载入口，由用户点「下载并安装」。
     */
    fun onAppStarted() {
        refreshState()
        if (!rootfs.isInstalled()) return
        if (provisionJob?.isActive == true || installJob?.isActive == true) return
        provisionJob = scope.launch {
            try {
                bootAndProvisionGuarded()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                _provisioned.value = false
                provisionError = "启动虚拟机或初始化记忆库失败：" + (error.message ?: error.javaClass.simpleName)
                WizardLogger.w("LinuxRuntimeHost", provisionError ?: "启动失败", error)
            }
        }
    }

    fun install() {
        if (installJob?.isActive == true) return
        installJob = installScope.launch {
            try {
                workspaceStore.prepareAll()
                // 替换系统盘前先停掉虚拟机与正在进行的初始化，避免 QEMU 持有旧盘文件
                provisionJob?.cancel()
                provisionJob?.join()
                val stop = withTimeoutOrNull(45_000) { qemu.stop(graceful = true) }
                    ?: Result.failure(IllegalStateException("停止虚拟机超时"))
                if (stop.isFailure) {
                    provisionError = "升级前停止虚拟机失败：" + (stop.exceptionOrNull()?.message ?: "未知原因")
                    WizardLogger.w("LinuxRuntimeHost", provisionError ?: "停止虚拟机失败")
                    return@launch
                }
                val installed = rootfs.install()
                if (!installed) return@launch
                _provisioned.value = false
                provisionError = null
                provisionJob = scope.launch {
                    try {
                        bootAndProvisionGuarded()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Throwable) {
                        _provisioned.value = false
                        provisionError = "启动虚拟机或初始化记忆库失败：" + (error.message ?: error.javaClass.simpleName)
                        WizardLogger.w("LinuxRuntimeHost", provisionError ?: "启动失败", error)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                _provisioned.value = false
                provisionError = "环境安装失败：" + (error.message ?: error.javaClass.simpleName)
                WizardLogger.w("LinuxRuntimeHost", provisionError ?: "环境安装失败", error)
            }
        }
    }

    fun cancelInstall() {
        installJob?.cancel()
    }

    fun ensureProvisionedAsync() {
        if (installJob?.isActive == true) return
        if (!rootfs.isInstalled()) {
            refreshState()
            return
        }
        if (_provisioned.value) {
            refreshState()
            return
        }
        if (provisionJob?.isActive == true) return
        provisionJob = scope.launch {
            try {
                bootAndProvisionGuarded()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                _provisioned.value = false
                provisionError = "启动虚拟机或初始化记忆库失败：" + (error.message ?: error.javaClass.simpleName)
                WizardLogger.w("LinuxRuntimeHost", provisionError ?: "初始化失败", error)
            }
        }
    }

    /**
     * 供工具层与应用自启动共同等待虚拟机就绪：
     * - 已 Ready 直接返回；
     * - 正在 Preparing/Booting/Stopping（例如应用启动自启动或另一个工具触发）时等待状态收敛，
     *   而不是重复调用 start() 报「正在启动」；
     * - Stopped/Error/NotInstalled 时自动启动，启动失败返回明确原因。
     */
    suspend fun ensureVmReady(): Result<LinuxRuntime> {
        if (!rootfs.isInstalled()) {
            return Result.failure(IllegalStateException("本地 Linux 环境还没装好，请先在「Linux 环境」里下载安装。"))
        }
        val deadline = System.currentTimeMillis() + VM_READY_WAIT_MS
        while (true) {
            val current = qemu.state.value
            if (current is RuntimeState.Ready) {
                prepareVmForActivity()
                return Result.success(qemu)
            }
            if (current is RuntimeState.Preparing ||
                current is RuntimeState.Booting ||
                current is RuntimeState.Stopping
            ) {
                if (System.currentTimeMillis() >= deadline) {
                    return Result.failure(IllegalStateException(vmStateSummary(current)))
                }
                delay(120L)
                continue
            }
            val result = manager.ensureReady(RuntimeEngine.QEMU_VM)
            if (result.isSuccess) {
                prepareVmForActivity()
                return result
            }
            val after = qemu.state.value
            if ((after is RuntimeState.Preparing || after is RuntimeState.Booting) &&
                System.currentTimeMillis() < deadline
            ) {
                delay(120L)
                continue
            }
            return Result.failure(
                IllegalStateException(
                    result.exceptionOrNull()?.message?.let { "虚拟机启动失败：$it" }
                        ?: "虚拟机启动失败：${vmStateSummary(after)}",
                    result.exceptionOrNull(),
                ),
            )
        }
    }

    private fun vmStateSummary(state: RuntimeState): String = when (state) {
        is RuntimeState.Ready -> "虚拟机已就绪"
        is RuntimeState.Preparing -> "虚拟机正在准备：" + state.phase.label + (state.detail?.let { "（$it）" } ?: "")
        is RuntimeState.Booting -> "虚拟机内核启动中，请稍候"
        is RuntimeState.Stopping -> "虚拟机正在停止，请稍候"
        is RuntimeState.Stopped -> "虚拟机已停止"
        is RuntimeState.NotInstalled -> "虚拟机运行时尚未安装"
        is RuntimeState.Degraded -> "Guest Agent 连接异常：" + state.reason
        is RuntimeState.Error -> state.message
    }

    /**
     * 升级后首次启动的健康检查：只有虚拟机就绪且内置记忆库初始化/校验成功才确认升级；
     * 失败时停止 VM 并回滚到旧系统盘，避免新镜像反复启动失败把环境卡死。
     */
    private suspend fun bootAndProvisionGuarded(): Boolean {
        val ok = bootAndProvision()
        if (ok) {
            if (rootfs.hasPendingUpgrade()) {
                if (!rootfs.confirmUpgrade()) {
                    WizardLogger.w("LinuxRuntimeHost", "系统镜像已启动，但确认升级状态失败；保留旧盘备份以便重试")
                }
            }
            return true
        }
        if (rootfs.hasPendingUpgrade()) {
            val reason = provisionError ?: "未知原因"
            WizardLogger.w("LinuxRuntimeHost", "新系统镜像首次启动健康检查失败，准备回滚：$reason")
            runCatching { withTimeoutOrNull(20_000) { qemu.stop(graceful = false) } }
            val rolledBack = rootfs.rollbackPendingUpgrade()
            _provisioned.value = false
            if (rolledBack) {
                qemu.refreshStatus()
                provisionError = "新系统镜像启动或记忆库健康检查失败，已自动回滚到旧版本：$reason"
                WizardLogger.w("LinuxRuntimeHost", provisionError ?: "已自动回滚旧系统镜像")
            } else {
                provisionError = "新系统镜像健康检查失败，且回滚旧系统镜像失败：$reason"
                WizardLogger.e("LinuxRuntimeHost", provisionError ?: "回滚失败")
            }
        }
        return false
    }

    private suspend fun bootAndProvision(): Boolean {
        val ready = ensureVmReady()
        if (ready.isFailure) {
            val reason = ready.exceptionOrNull()?.message ?: "未知原因"
            provisionError = "虚拟机启动失败：" + reason
            _provisioned.value = false
            WizardLogger.w("LinuxRuntimeHost", provisionError ?: "虚拟机启动失败")
            return false
        }
        return provisionInVm()
    }

    /** 确保 guest 内的 PostgreSQL 记忆库已初始化；重复调用只做一次轻量探测。 */
    suspend fun ensureProvisioned(): Boolean {
        if (!rootfs.isInstalled()) {
            provisionError = "本地 Linux 环境还没装好"
            _provisioned.value = false
            return false
        }
        if (_provisioned.value) return true
        return try {
            bootAndProvisionGuarded()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            _provisioned.value = false
            provisionError = "初始化内置记忆库失败：" + (error.message ?: error.javaClass.simpleName)
            WizardLogger.w("LinuxRuntimeHost", provisionError ?: "初始化失败", error)
            false
        }
    }

    private suspend fun provisionInVm(): Boolean = provisionMutex.withLock {
        val manifest = rootfs.manifest()
        val runtimeVersion = manifest?.rootfsVersion.orEmpty()
        if (runtimeVersion.isBlank()) {
            provisionError = "环境清单缺少系统镜像版本号，无法校验记忆库状态"
            _provisioned.value = false
            return@withLock false
        }
        val ready = ensureVmReady()
        if (ready.isFailure) {
            val raw = ready.exceptionOrNull()?.message ?: "未知原因"
            provisionError = if (raw.startsWith("虚拟机")) raw else "虚拟机启动失败：" + raw
            _provisioned.value = false
            return@withLock false
        }
        if (isMemoryProvisionedInVm(runtimeVersion)) {
            provisionError = null
            _provisioned.value = true
            return@withLock true
        }
        WizardLogger.i("LinuxRuntimeHost", "开始在 QEMU 虚拟机内初始化 PostgreSQL 记忆库（$runtimeVersion）")
        // 开机即写入多 nameserver 兜底 DNS，避免后续 apk 探测/联网撞上瞬时解析失败。
        runCatching { runInternal(MemoryDbProvision.guestDnsScript(), 8_000L) }
        val prep = runCatching { ensureGuestSkills() }
        prep.exceptionOrNull()?.let { WizardLogger.w("LinuxRuntimeHost", "预置技能投放失败：" + (it.message ?: "未知原因")) }

        val prepareScript = """
            set -e
            if ! grep -q '^postgres:' /etc/group; then
              addgroup -S postgres >/dev/null 2>&1 || true
            fi
            if ! grep -q '^postgres:' /etc/passwd; then
              adduser -S -D -H -s /bin/sh -G postgres postgres >/dev/null 2>&1 || adduser -S -D -H -s /bin/sh postgres >/dev/null 2>&1 || true
            fi
            mkdir -p /var/lib/wizard /var/lib/wizard/pgdata /var/lib/wizard/run /var/lib/wizard/skills
            chown postgres:postgres /var/lib/wizard /var/lib/wizard/pgdata /var/lib/wizard/run
            chown -R postgres:postgres /var/lib/wizard/pgdata /var/lib/wizard/run
            chmod 0755 /var/lib/wizard /var/lib/wizard/run
            chmod 0700 /var/lib/wizard/pgdata
            echo __PREP_OK__
        """.trimIndent()
        val prepare = runInternal(prepareScript, 20_000L)
        if (prepare.exitCode != 0 || !prepare.output.contains("__PREP_OK__")) {
            return@withLock failProvisioning("准备记忆库目录失败：" + prepare.output.trim().takeLast(500))
        }
        val database = runAsPostgres(MemoryDbProvision.databaseInitScript(runtimeVersion), 150_000L)
        if (database.exitCode != 0 || !isMemoryProvisionedInVm(runtimeVersion)) {
            val detail = buildString {
                append("初始化内置 PostgreSQL 记忆库失败（退出码 ").append(database.exitCode).append("）")
                val tail = database.output.trim().takeLast(900)
                if (tail.isNotEmpty()) append("：").append(tail)
                else append("：未捕获到输出，请查看应用运行日志")
            }
            return@withLock failProvisioning(detail)
        }
        provisionError = null
        _provisioned.value = true
        WizardLogger.i("LinuxRuntimeHost", "QEMU 虚拟机 PostgreSQL 记忆库已就绪（环境 $runtimeVersion）")
        true
    }

    private fun failProvisioning(message: String): Boolean {
        provisionError = message.ifBlank { "内置记忆库初始化失败，请重试或查看运行日志" }
        _provisioned.value = false
        WizardLogger.w("LinuxRuntimeHost", provisionError ?: message)
        return false
    }

    private suspend fun isMemoryProvisionedInVm(runtimeVersion: String): Boolean {
        val result = runInternal(
            "printf 'schema=%s\\nruntime=%s\\n' \"\$(cat /var/lib/wizard/.provisioned 2>/dev/null)\" \"\$(cat /var/lib/wizard/.runtime 2>/dev/null)\"",
            12_000L,
        )
        if (result.exitCode != 0) return false
        val map = result.output.lineSequence()
            .mapNotNull { line ->
                val index = line.indexOf('=')
                if (index <= 0) null else line.substring(0, index).trim() to line.substring(index + 1).trim()
            }
            .toMap()
        return map["schema"] == MemoryDbProvision.SCHEMA_VERSION.toString() && map["runtime"] == runtimeVersion
    }

    private suspend fun ensureGuestSkills() {
        val toolBytes = runCatching { app.assets.open("skills/wmb-skill").use { it.readBytes() } }.getOrNull()
        if (toolBytes != null && toolBytes.isNotEmpty()) {
            runInternal("mkdir -p /usr/local/bin /var/lib/wizard/skills", 10_000L)
            qemu.writeBytes("/usr/local/bin/wmb-skill", toolBytes).getOrThrow()
            runInternal("chmod 0755 /usr/local/bin/wmb-skill", 10_000L)
        }
        val names = runCatching {
            app.assets.list("skills/preload")?.filter { it.isNotBlank() && it != "." && it != ".." }?.sorted().orEmpty()
        }.getOrDefault(emptyList())
        if (names.isEmpty()) return
        val seeded = runInternal("cat /var/lib/wizard/skills/.seeded 2>/dev/null || true", 8_000L).output
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
        for (name in names) {
            if (name in seeded) continue
            val targetRoot = "/var/lib/wizard/skills/$name"
            runInternal("mkdir -p " + ContainerFiles.quote(targetRoot), 8_000L)
            val files = collectAssetFiles("skills/preload/$name")
            val hasSkillMd = files.any { it.first == "SKILL.md" }
            if (!hasSkillMd) continue
            for ((relative, bytes) in files) {
                val target = targetRoot + "/" + relative
                val parent = target.substringBeforeLast('/', "")
                if (parent.isNotEmpty()) runInternal("mkdir -p " + ContainerFiles.quote(parent), 8_000L)
                qemu.writeBytes(target, bytes).getOrThrow()
            }
            runInternal(
                "printf '%s\\n' " + ContainerFiles.quote(name) + " >> /var/lib/wizard/skills/.seeded",
                8_000L,
            )
            WizardLogger.i("LinuxRuntimeHost", "已向虚拟机预置全局技能：$name")
        }
    }

    private fun collectAssetFiles(assetPath: String, prefix: String = ""): List<Pair<String, ByteArray>> {
        val children = runCatching { app.assets.list(assetPath)?.toList().orEmpty() }.getOrDefault(emptyList())
        if (children.isEmpty()) {
            val bytes = runCatching { app.assets.open(assetPath).use { it.readBytes() } }.getOrNull() ?: return emptyList()
            return listOf(relativePath(prefix, assetPath.substringAfterLast('/')) to bytes)
        }
        val result = mutableListOf<Pair<String, ByteArray>>()
        for (child in children) {
            if (child == "." || child == "..") continue
            val childAsset = "$assetPath/$child"
            val grandchildren = runCatching { app.assets.list(childAsset)?.toList().orEmpty() }.getOrDefault(emptyList())
            val childPrefix = relativePath(prefix, child)
            if (grandchildren.isEmpty()) {
                val bytes = runCatching { app.assets.open(childAsset).use { it.readBytes() } }.getOrNull() ?: continue
                result.add(childPrefix to bytes)
            } else {
                result.addAll(collectAssetFiles(childAsset, childPrefix))
            }
        }
        return result
    }

    private fun relativePath(prefix: String, name: String): String =
        if (prefix.isEmpty()) name else "$prefix/$name"

    suspend fun ensureCurl(): Boolean {
        if (!rootfs.isInstalled()) return false
        return true
    }

    suspend fun ensureReady(): Boolean {
        if (!rootfs.isInstalled()) return false
        return ensureProvisioned()
    }

    private suspend fun prepareApkMirrorLocked() {
        // 先兜底 resolv.conf：旧 rootfs 可能只写了 10.0.2.3，镜像探测与 apk 联网都依赖 DNS。
        runCatching { runInternal(MemoryDbProvision.guestDnsScript(), 8_000L) }
        // 读取 marker 首字段与当前 repositories；标记仍与源匹配时跳过探测，
        // repositories 被重置回官方源或镜像被改走时（marker 失效）才重新探测。
        val probe = runInternal(
            "awk 'NR==1{print ${'$'}1}' " + MemoryDbProvision.MIRROR_MARKER + " 2>/dev/null || true; " +
                "echo '---'; cat /etc/apk/repositories 2>/dev/null || true",
            8_000L,
        )
        if (probe.exitCode == 0) {
            val parts = probe.output.split("\n---\n", limit = 2)
            val marker = parts.getOrElse(0) { "" }.trim()
            val repos = parts.getOrElse(1) { "" }.trim()
            if (MemoryDbProvision.mirrorStillValid(marker, repos)) return
        }
        runCatching { runInternal(MemoryDbProvision.mirrorScript(), 60_000L) }
    }

    suspend fun run(command: String, timeoutMs: Long): RunResult =
        if (ApkPackageNames.containsApkMutation(command)) {
            apkMutex.withLock {
                prepareApkMirrorLocked()
                runInternal(ApkPackageNames.wrapWithFlock(command), timeoutMs)
            }
        } else {
            runInternal(command, timeoutMs)
        }

    /** 以 postgres 普通用户身份执行（记忆库脚本使用；PostgreSQL 拒绝 root 身份）。 */
    suspend fun runUnprivileged(command: String, timeoutMs: Long): RunResult =
        runInternal(asPostgresScript(command), timeoutMs)

    private fun asPostgresScript(command: String): String {
        val encoded = Base64.encodeToString(command.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "uid=\$(id -u postgres 2>/dev/null || echo 1000); gid=\$(id -g postgres 2>/dev/null || echo 1000); " +
            "printf '%s' '" + encoded + "' | base64 -d | { " +
            "if [ -x /bin/setpriv ]; then /bin/setpriv --reuid=\"\$uid\" --regid=\"\$gid\" --init-groups /bin/sh -s; " +
            "elif [ -x /usr/bin/setpriv ]; then /usr/bin/setpriv --reuid=\"\$uid\" --regid=\"\$gid\" --init-groups /bin/sh -s; " +
            "else su postgres -s /bin/sh -s; fi; }"
    }

    private suspend fun runAsPostgres(command: String, timeoutMs: Long): RunResult =
        runInternal(asPostgresScript(command), timeoutMs)

    private suspend fun runInternal(
        command: String,
        timeoutMs: Long,
        onOutput: (suspend (String) -> Unit)? = null,
        workspaceId: String? = null,
    ): RunResult = withContext(Dispatchers.IO) {
        if (!rootfs.isInstalled()) {
            return@withContext RunResult("本地 Linux 环境还没装好，请先在「Linux 环境」里下载安装。", 127)
        }
        val resolvedWorkspaceId = workspaceId ?: currentWorkspaceId()
        workspaceStore.prepare(resolvedWorkspaceId)
        val ready = ensureVmReady()
        if (ready.isFailure) {
            val reason = ready.exceptionOrNull()?.message ?: "虚拟机未就绪"
            return@withContext RunResult("虚拟机当前不可用：" + reason, 126)
        }
        val nonInteractiveCommand = "exec </dev/null; export PAGER=cat GIT_PAGER=cat GIT_TERMINAL_PROMPT=0; " + command
        val session = qemu.exec(
            ExecRequest(
                command = bashNonInteractiveArgv(nonInteractiveCommand),
                workspaceId = resolvedWorkspaceId,
                timeoutMs = null,
                engine = EnginePreference.QEMU_VM,
            ),
        ).getOrElse { error ->
            return@withContext RunResult("虚拟机命令执行失败：" + (error.message ?: error.javaClass.simpleName), 126)
        }
        val result = collectQemuExec(session, timeoutMs, outputCharLimit = 64_000, onChunk = onOutput)
        val output = if (result.failure != null && result.output.isBlank()) result.failure else result.output
        RunResult(output, result.exitCode, result.truncated)
    }

    suspend fun openCommand(
        command: String,
        capture: Boolean = false,
        fakeRoot: Boolean = true,
        keepAlive: Boolean = false,
    ): LinuxSession? {
        if (!rootfs.isInstalled()) return null
        val workspaceId = currentWorkspaceId()
        val effective = if (fakeRoot) command else asPostgresScript(command)
        val shellCommand = "exec </dev/null; export PAGER=cat GIT_PAGER=cat GIT_TERMINAL_PROMPT=0; " + effective
        return openGuestSession(
            command = listOf("/bin/bash", "-lc", shellCommand),
            cols = 120,
            rows = 40,
            capture = capture,
            workspaceId = workspaceId,
            tty = false,
        )
    }

    suspend fun openInteractive(cols: Int, rows: Int, workspaceId: String = activeWorkspaceId): LinuxSession? {
        if (!rootfs.isInstalled()) return null
        ensureProvisionedAsync()
        return openGuestSession(
            command = listOf("/bin/bash", "-l"),
            cols = cols,
            rows = rows,
            capture = false,
            workspaceId = workspaceId,
            tty = true,
        )
    }

    private suspend fun openGuestSession(
        command: List<String>,
        cols: Int,
        rows: Int,
        capture: Boolean,
        workspaceId: String,
        tty: Boolean,
    ): LinuxSession? {
        if (!rootfs.isInstalled()) return null
        workspaceStore.prepare(workspaceId)
        val ready = ensureVmReady().getOrElse { error ->
            WizardLogger.w("LinuxRuntimeHost", "打开虚拟机会话失败：" + (error.message ?: "虚拟机未就绪"))
            return null
        }
        val execSession = if (tty) {
            qemu.openPty(
                PtyRequest(
                    engine = RuntimeEngine.QEMU_VM,
                    workspaceId = workspaceId,
                    cols = cols.coerceAtLeast(20),
                    rows = rows.coerceAtLeast(4),
                    command = command,
                ),
            ).getOrElse { error ->
                WizardLogger.w("LinuxRuntimeHost", "创建虚拟机 PTY 失败：" + (error.message ?: "未知原因"))
                return null
            }
        } else {
            qemu.exec(
                ExecRequest(
                    command = command,
                    workspaceId = workspaceId,
                    tty = false,
                    timeoutMs = null,
                    engine = EnginePreference.QEMU_VM,
                ),
            ).getOrElse { error ->
                WizardLogger.w("LinuxRuntimeHost", "创建虚拟机命令会话失败：" + (error.message ?: "未知原因"))
                return null
            }
        }
        val id = "vm-session-" + sessionCounter.incrementAndGet()
        val linuxSession = LinuxSession(id, sessionTransport, LinuxSession.MODE_LOCAL, capture)
        sessionTransport.register(id, execSession, linuxSession)
        scope.launch(Dispatchers.IO) { pumpGuestSession(id, execSession, linuxSession) }
        return linuxSession
    }

    private suspend fun pumpGuestSession(id: String, execSession: ExecSession, linuxSession: LinuxSession) {
        try {
            execSession.events.collect { event ->
                when (event) {
                    is ExecEvent.Started -> Unit
                    is ExecEvent.Stdout -> linuxSession.deliver(LinuxEvent.Output(event.bytes))
                    is ExecEvent.Stderr -> linuxSession.deliver(LinuxEvent.Output(event.bytes))
                    is ExecEvent.Exited -> linuxSession.deliver(LinuxEvent.Exit(event.exitCode))
                    is ExecEvent.Error -> linuxSession.deliver(LinuxEvent.Failure(event.message))
                    is ExecEvent.OutputGap -> linuxSession.deliver(
                        LinuxEvent.Output("\n[输出过大，虚拟机已丢弃最早 ${event.lostBytes} 字节]\n".toByteArray()),
                    )
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            runCatching {
                linuxSession.deliver(LinuxEvent.Failure("读取虚拟机会话输出失败：" + (error.message ?: "未知原因")))
            }
        } finally {
            sessionTransport.unregister(id)
        }
    }

    /** 在 QEMU 虚拟机里（必要时自动启动）执行一条非交互命令，供工具层流式调用。 */
    suspend fun execVm(
        command: String,
        timeoutMs: Long,
        outputCharLimit: Int = 512_000,
        onChunk: (suspend (String) -> Unit)? = null,
    ): Result<VmCommandResult> {
        if (!rootfs.isInstalled()) {
            return Result.failure(IllegalStateException("本地 Linux 环境还没装好，请先在「Linux 环境」里下载安装。"))
        }
        val workspaceId = currentWorkspaceId()
        workspaceStore.prepare(workspaceId)
        ensureVmReady().getOrElse { return Result.failure(it) }
        // apk 变异命令必须与 [run] 走同一套前置流程：先主动探测/校验镜像源，再用 flock 串行，
        // 避免 apk_tool / shell 直连 execVm 时绕过 prepareApkMirrorLocked 用未配置源装包。
        val guardedCommand = if (ApkPackageNames.containsApkMutation(command)) {
            apkMutex.withLock {
                prepareApkMirrorLocked()
                ApkPackageNames.wrapWithFlock(command)
            }
        } else {
            command
        }
        val session = qemu.exec(
            ExecRequest(
                command = bashNonInteractiveArgv(guardedCommand),
                workspaceId = workspaceId,
                timeoutMs = timeoutMs,
                engine = EnginePreference.QEMU_VM,
            ),
        ).getOrElse { return Result.failure(it) }
        return Result.success(collectQemuExec(session, timeoutMs, outputCharLimit, onChunk))
    }

    fun startVm() {
        scope.launch {
            val result = qemu.start()
            result.exceptionOrNull()?.let { WizardLogger.w("LinuxRuntimeHost", "启动虚拟机失败：${it.message}", it) }
            if (result.isSuccess) ensureProvisionedAsync()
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
                            "echo wmb-phase1-ok; uname -r; echo uid=\$(id -u); echo rootfs=\$(stat -f -c %T / 2>/dev/null || echo unknown); cat /etc/wizard-vm-release 2>/dev/null | head -n 1; pwd; df -k /data 2>/dev/null | tail -n 1",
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

    /**
     * Apple 实验环境（:idroid）进入前台前调用：让出 2 vCPU/内存给 iOS 环境。
     * 虚拟机已就绪时通过 QMP 暂停 vCPU 并把 balloon 收到 768 MiB；正在启动时最多等待
     * 20 秒，就绪后立即暂停，避免 QEMU 启动过程与 iOS 首屏争抢 CPU。
     */
    fun onAppleEnvironmentForeground() {
        appleSessionActive = true
        if (applePriorityJob?.isActive == true) return
        applePriorityJob = scope.launch {
            val deadline = System.currentTimeMillis() + 20_000L
            while (appleSessionActive && qemu.state.value !is RuntimeState.Ready
                && System.currentTimeMillis() < deadline
            ) {
                delay(400)
            }
            if (!appleSessionActive || qemu.state.value !is RuntimeState.Ready) return@launch
            val paused = runCatching { qemu.suspendForAppleSession() }.getOrDefault(false)
            if (paused && qemu.isBackgroundPaused()) {
                pausedForApple = true
                runCatching { qemu.reclaimMemoryForPressure(768L) }
                syncBackgroundKeepAlive()
                WizardLogger.i("LinuxRuntimeHost", "Apple 环境前台：QMP 暂停 QEMU vCPU 并回收虚拟机内存")
            }
        }
    }

    /** MagicBox 回到前台（离开 Apple 环境）后恢复被 Apple 优先级暂停的 QEMU 虚拟机。 */
    fun onAppleEnvironmentLeft() {
        appleSessionActive = false
        applePriorityJob?.cancel()
        applePriorityJob = null
        if (!pausedForApple) return
        scope.launch {
            val resumed = runCatching { withTimeout(5_000) { qemu.resumeFromBackground() } }
                .getOrDefault(false)
            pausedForApple = false
            if (resumed) {
                runCatching { qemu.restoreMemoryBalloon() }
                WizardLogger.i("LinuxRuntimeHost", "MagicBox 回到前台：QMP 恢复 QEMU vCPU 与内存")
            } else {
                WizardLogger.w("LinuxRuntimeHost", "MagicBox 回到前台但恢复虚拟机超时，等待下一次交互重试")
            }
            syncBackgroundKeepAlive()
        }
    }

    private suspend fun prepareVmForActivity() {
        if (qemu.isBackgroundPaused() && !pausedForApple) {
            val resumed = runCatching { withTimeout(5_000) { qemu.resumeFromBackground() } }.getOrDefault(false)
            if (resumed) {
                pausedForScreen = false
                syncBackgroundKeepAlive()
                WizardLogger.i("LinuxRuntimeHost", "虚拟机已在交互前从息屏暂停恢复")
            }
        }
        if (!pausedForApple) runCatching { qemu.restoreMemoryBalloon() }
    }

    private fun handleScreenOff() {
        if (pausedForApple) return
        val state = qemu.state.value
        if (state !is RuntimeState.Ready || pausedForScreen) return
        if (qemu.hasActiveSessions()) {
            WizardLogger.i("LinuxRuntimeHost", "屏幕关闭但仍有活跃会话，暂不暂停虚拟机")
            return
        }
        scope.launch {
            if (qemu.state.value !is RuntimeState.Ready || qemu.hasActiveSessions()) return@launch
            val metrics = readMetrics()
            if (metrics.lowMemory) {
                runCatching { qemu.reclaimMemoryForPressure(768L) }
            }
            val paused = runCatching { qemu.suspendForBackground() }.getOrDefault(false)
            if (paused && qemu.isBackgroundPaused()) {
                pausedForScreen = true
                WizardLogger.i("LinuxRuntimeHost", "屏幕关闭且无活跃会话：QMP 暂停 vCPU 并释放保活")
                syncBackgroundKeepAlive()
            }
        }
    }

    private fun handleScreenOn() {
        if (pausedForApple) return
        if (!pausedForScreen && !qemu.isBackgroundPaused()) {
            syncBackgroundKeepAlive()
            return
        }
        scope.launch {
            val resumed = runCatching { withTimeout(5_000) { qemu.resumeFromBackground() } }.getOrDefault(false)
            if (resumed) {
                pausedForScreen = false
                WizardLogger.i("LinuxRuntimeHost", "屏幕点亮：QMP 恢复虚拟机并重新持有保活")
            }
            syncBackgroundKeepAlive()
        }
    }

    /**
     * 虚拟机后台保活：QEMU 处于 Preparing/Booting/Ready/Degraded 时持有
     * PARTIAL_WAKE_LOCK 并拉起前台保活服务；进入 Stopped/Error/NotInstalled 后立即释放。
     * 由状态收集器在每次状态变化时调用，Activity 回到前台时也会再同步一次。
     */
    fun syncBackgroundKeepAlive() {
        val active = when (val state = qemu.state.value) {
            is RuntimeState.Preparing, is RuntimeState.Booting, is RuntimeState.Ready, is RuntimeState.Degraded -> !pausedForScreen && !pausedForApple
            is RuntimeState.Stopping, is RuntimeState.Stopped, is RuntimeState.Error, is RuntimeState.NotInstalled -> false
        }
        synchronized(keepAliveLock) {
            if (active) {
                if (vmWakeLock?.isHeld != true) {
                    runCatching {
                        vmWakeLock = powerManager.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "wmb:qemu-vm",
                        ).apply {
                            setReferenceCounted(false)
                            acquire(WAKE_LOCK_TIMEOUT_MS)
                        }
                    }.onFailure { WizardLogger.w("LinuxRuntimeHost", "获取虚拟机 WakeLock 失败：${it.message}") }
                }
                startWakeLockRefreshLocked()
                if (!keepAliveServiceStarted) {
                    runCatching {
                        ContextCompat.startForegroundService(app, Intent(app, VmKeepAliveService::class.java))
                        keepAliveServiceStarted = true
                    }.onFailure { WizardLogger.w("LinuxRuntimeHost", "启动虚拟机保活服务失败：${it.message}") }
                }
            } else {
                releaseKeepAliveLocked()
            }
        }
    }

    private fun startWakeLockRefreshLocked() {
        if (wakeLockRefreshJob?.isActive == true) return
        wakeLockRefreshJob = scope.launch {
            while (true) {
                delay(WAKE_LOCK_REFRESH_MS)
                var stillActive = false
                synchronized(keepAliveLock) {
                    val lock = vmWakeLock
                    if (lock?.isHeld == true) {
                        runCatching { lock.acquire(WAKE_LOCK_TIMEOUT_MS) }
                        stillActive = true
                    }
                }
                if (!stillActive) break
            }
        }
    }

    private fun releaseKeepAliveLocked() {
        wakeLockRefreshJob?.cancel()
        wakeLockRefreshJob = null
        runCatching { if (vmWakeLock?.isHeld == true) vmWakeLock?.release() }
        vmWakeLock = null
        if (keepAliveServiceStarted) {
            keepAliveServiceStarted = false
            runCatching { app.stopService(Intent(app, VmKeepAliveService::class.java)) }
        }
    }

    fun shutdown() {
        synchronized(keepAliveLock) { releaseKeepAliveLocked() }
        sessionTransport.closeAll()
        // 显式关闭宿主时同步收口虚拟机；放到 IO scope 避免阻塞调用线程，
        // 优雅关机预算由 QemuVmRuntime.GRACEFUL_SHUTDOWN_MS 控制。
        scope.launch {
            runCatching { withTimeoutOrNull(25_000) { qemu.stop(graceful = true) } }
        }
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

    private inner class QemuSessionTransport : SessionTransport {
        private val entries = ConcurrentHashMap<String, SessionEntry>()
        // 单线程 FIFO 分发终端输入与 resize，保证快速连续键入不会因 IO 线程池乱序
        private val writeDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "wmb-vm-session-io").apply { isDaemon = true }
        }.asCoroutineDispatcher()

        fun register(id: String, exec: ExecSession, linux: LinuxSession) {
            entries[id] = SessionEntry(exec, linux)
        }

        fun unregister(id: String) {
            entries.remove(id)
        }

        fun closeAll() {
            entries.keys.toList().forEach { close(it) }
        }

        override fun write(id: String, data: ByteArray) {
            val entry = entries[id] ?: return
            scope.launch(writeDispatcher) { runCatching { entry.exec.writeStdin(data) } }
        }

        override fun resize(id: String, cols: Int, rows: Int) {
            val entry = entries[id] ?: return
            scope.launch(writeDispatcher) { runCatching { entry.exec.resize(cols, rows) } }
        }

        override fun close(id: String) {
            val entry = entries.remove(id) ?: return
            runCatching { entry.linux.deliver(LinuxEvent.Failure("会话已关闭")) }
            scope.launch(writeDispatcher) { runCatching { entry.exec.cancel() } }
        }
    }

    private class SessionEntry(val exec: ExecSession, val linux: LinuxSession)

    private val sessionTransport = QemuSessionTransport()
    private val sessionCounter = AtomicInteger(0)

    init {
        workspaceStore.prepareAll()
        val paths = imageManager.paths()
        portManager = PersistentPortForwardManager(paths.portRulesFile, portRegistry)
        shareManager = AndroidWorkspaceShareManager(app, workspaceStore)
        diagnostics = VmDiagnostics(paths)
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
        router = DefaultRuntimeRouter(mapOf(RuntimeEngine.QEMU_VM to qemu))
        manager = RuntimeManager(
            runtimes = mapOf(RuntimeEngine.QEMU_VM to qemu),
            router = router,
        )
        scope.launch {
            qemu.state.collect { state ->
                manager.publishState(RuntimeEngine.QEMU_VM, state)
                syncBackgroundKeepAlive()
            }
        }
        scope.launch { runCatching { qemu.refreshStatus() } }
        runCatching {
            ContextCompat.registerReceiver(
                app,
                screenReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { WizardLogger.w("LinuxRuntimeHost", "注册屏幕状态监听失败：${it.message}") }
    }
    private companion object {
        const val VM_READY_WAIT_MS = 180_000L
        const val WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
        const val WAKE_LOCK_REFRESH_MS = 5 * 60_000L
    }
}
