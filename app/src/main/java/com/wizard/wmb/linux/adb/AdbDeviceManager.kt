package com.wizard.wmb.linux.adb

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.multimodal.AndroidImageEncoder
import com.wizard.wmb.core.agent.multimodal.EncodedMedia
import com.wizard.wmb.core.agent.multimodal.MediaTier
import com.wizard.wmb.linux.WorkspaceContext
import com.wizard.wmb.linux.runtime.LinuxRuntimeHost
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** 设备控制页与模型工具共享的单机无线调试状态。 */
data class AdbDeviceState(
    val supported: Boolean = true,
    /** 设备控制总开关；默认关闭，关闭时不发现、不中继、不响应模型工具。 */
    val enabled: Boolean = false,
    val paired: Boolean = false,
    val busy: Boolean = false,
    val action: String? = null,
    /** guest 内是否已具备可执行的 adb；null 表示正在检查或检查失败。 */
    val environmentReady: Boolean? = null,
    /** 当前已安装的 Linux 环境版本（未安装为 null）。 */
    val installedVersion: String? = null,
    /** 清单要求的目标环境版本。 */
    val targetVersion: String? = null,
    val connected: Boolean = false,
    val serial: String? = null,
    val device: AdbDeviceInfo? = null,
    val pairingEndpoint: AdbEndpoint? = null,
    val connectEndpoint: AdbEndpoint? = null,
    val localIpv4: String? = null,
    val message: String? = null,
    val error: String? = null,
)

/**
 * 本机无线调试连接管理：
 * - 宿主持有 NSD 发现与 127.0.0.1 回环中继；
 * - QEMU guest 内的官方 adb 通过 10.0.2.2:中继端口完成配对、连接与设备信息查询；
 * - 私钥保存在数据盘持久化的 /root/.adb 中，不离开应用私有目录。
 */
class AdbDeviceManager(
    context: Context,
    private val runtime: LinuxRuntimeHost,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("wmb_adb_device", Context.MODE_PRIVATE)
    private val notifier = AdbPairNotifier(appContext)
    private val screenNotifier = AdbScreenNotifier(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private val authKeyBackup = AdbAuthKeyBackup(File(appContext.filesDir, "adb_auth"))

    private val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    private val _state = MutableStateFlow(
        AdbDeviceState(
            supported = supported,
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            paired = prefs.getBoolean(KEY_PAIRED, false),
            localIpv4 = null,
        ),
    )
    val state: StateFlow<AdbDeviceState> = _state.asStateFlow()

    @Volatile
    private var pageActive = false

    /** 是否已经发出过配对通知；用于只更新用户主动唤出的通知，不在纯页面输入时打扰。 */
    @Volatile
    private var notificationActive = false

    /** 每次开关变化递增，用来让关闭前已启动的异步操作尽快失效。 */
    @Volatile
    private var generation = 0L

    @Volatile
    private var relay: LoopbackTcpRelay? = null

    @Volatile
    private var serial: String? = null

    /** 后台自动重连单飞任务：应用重启/页面关闭后仍使用已保存密钥自动发现并重连。 */
    @Volatile
    private var autoReconnectJob: Job? = null

    @Volatile
    private var autoReconnectWake: CompletableDeferred<Unit>? = null

    /** 用户主动点了“断开连接”后，在本次进程中不再自动重连；重新开启/进入页面/重启应用会解除。 */
    @Volatile
    private var manualDisconnected = false

    /** 当前 guest 环境是否已完成一次 ADB 密钥对账（主副本与宿主私有备份）。 */
    @Volatile
    private var authKeyReconciled = false

    private val discovery = AdbNsdDiscovery(
        appContext,
        onChanged = { pairing, connect -> onDiscoveryChanged(pairing, connect) },
        onError = { msg ->
            if (pageActive) _state.update { it.copy(error = it.error ?: msg) }
        },
    )

    // ---- 屏幕查看 / 操作会话（当前对话内有效，全部仅存内存） ----

    private val encoder = AndroidImageEncoder()
    private val requestSeq = AtomicLong(0)
    private val frameSeq = AtomicLong(0)
    private val frameMutex = Mutex()
    private val screenLock = Any()
    private val frameCacheLock = Any()
    private val _screenState = MutableStateFlow(AdbScreenState())
    val screenState: StateFlow<AdbScreenState> = _screenState.asStateFlow()

    private var screenGrant: ScreenGrant? = null
    private var pendingScreen: PendingScreenAccess? = null
    private var uiSnapshot: UiSnapshot? = null
    private var uiSnapshotConversationId: String? = null
    private val recentFrames = ArrayDeque<CapturedFrame>()
    private var recentFramesConversationId: String? = null

    @Volatile
    private var backgroundJob: Job? = null

    @Volatile
    private var imeSessionActive: Boolean = false
    private var imeConversationId: String? = null
    private var savedImeComponent: String? = null

    private data class PendingScreenAccess(
        val request: ScreenAccessRequest,
        val workspaceId: String,
        val deferred: CompletableDeferred<ScreenDecision>,
    )

    private data class ScreenDecision(
        val allow: Boolean,
        val mode: ScreenAccessMode,
        val streamMode: ScreenStreamMode,
        val reason: String = "",
    )

    private sealed interface ScreenAccessOutcome {
        data class Granted(val grant: ScreenGrant) : ScreenAccessOutcome
        data class Denied(val message: String) : ScreenAccessOutcome
    }

    private data class CapturedFrame(
        val media: EncodedMedia,
        val timestampMs: Long,
        val sourceWidth: Int,
        val sourceHeight: Int,
    )

    private sealed interface FrameResult {
        data class Ok(val frame: CapturedFrame) : FrameResult
        data class Error(val message: String) : FrameResult
    }

    private sealed interface PointResult {
        data class Ok(val x: Int, val y: Int, val label: String) : PointResult
        data class Error(val message: String) : PointResult
    }

    init {
        instance = this
        // 应用进程重启后屏幕授权已全部失效，清掉上一次进程可能遗留的屏幕会话通知
        screenNotifier.cancel()
        // 读取一次本机地址用于 UI 提示；调用方随后可再次刷新
        runCatching {
            val locals = discovery.localIpv4Addresses()
            _state.update { it.copy(localIpv4 = locals.firstOrNull()) }
        }
    }

    /**
     * 应用进程启动入口：若设备控制已开启且曾经配对成功，立即在后台恢复 NSD 发现并自动重连。
     * 只复用已保存的主机密钥，绝不会自动重新配对或弹配对码输入；用户主动断开时不会触发。
     */
    fun onAppStarted() {
        if (!supported) return
        manualDisconnected = false
        val s = _state.value
        if (!s.enabled) return
        authKeyReconciled = false
        updateDiscovery()
        if (s.paired) scheduleAutoReconnect()
    }

    /** 设备控制总开关。关闭时立刻停止发现、关闭中继与通知，并断开当前连接（保留配对密钥）。 */
    fun setEnabled(enabled: Boolean) {
        if (!supported || _state.value.enabled == enabled) return
        if (!enabled) {
            generation++
            stopAutoReconnect()
            manualDisconnected = false
            authKeyReconciled = false
            val imeRestore = revokeScreenInternal(null, "设备控制已关闭，屏幕会话已结束")
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            discovery.stop()
            notificationActive = false
            notifier.cancel()
            val oldSerial = serial
            // 正在恢复内置输入法时先保留回环中继，等恢复命令发出后再关闭
            if (imeRestore == null) closeRelay()
            serial = null
            _state.update {
                it.copy(
                    enabled = false,
                    busy = false,
                    action = null,
                    connected = false,
                    serial = null,
                    device = null,
                    pairingEndpoint = null,
                    connectEndpoint = null,
                    error = null,
                    message = null,
                )
            }
            // 清理 adb server 侧的旧连接；若之前有操作在跑，等它释放互斥后再收尾
            scope.launch {
                if (imeRestore != null) withTimeoutOrNull(2_500) { imeRestore.join() }
                opMutex.withLock {
                    if (oldSerial != null) runCatching { runAdb(AdbProtocol.disconnectCommand(oldSerial), 6_000) }
                    if (!_state.value.enabled) {
                        closeRelay()
                        serial = null
                        _state.update {
                            it.copy(
                                busy = false,
                                action = null,
                                connected = false,
                                serial = null,
                                device = null,
                                pairingEndpoint = null,
                                connectEndpoint = null,
                            )
                        }
                    }
                }
            }
            return
        }
        generation++
        manualDisconnected = false
        authKeyReconciled = false
        prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        _state.update { it.copy(enabled = true, error = null, message = null, environmentReady = null) }
        updateDiscovery()
        if (pageActive) {
            scope.launch { refreshStatus(silent = true) }
        }
        if (_state.value.paired) scheduleAutoReconnect()
    }

    /** 设备控制页进入：启动 NSD 发现并刷新当前连接状态；开关关闭时只记录页面状态。 */
    fun onPageOpened() {
        pageActive = true
        if (!supported) return
        runCatching {
            _state.update { it.copy(localIpv4 = discovery.localIpv4Addresses().firstOrNull()) }
        }
        if (!_state.value.enabled) return
        manualDisconnected = false
        updateDiscovery()
        scope.launch {
            refreshStatus(silent = true)
        }
        if (_state.value.paired) scheduleAutoReconnect()
    }

    /** 设备控制页离开：不在配对/连接中时停止 NSD 发现并收起配对通知，连接本身保持。 */
    fun onPageClosed() {
        pageActive = false
        if (!_state.value.busy) {
            notificationActive = false
            notifier.cancel()
            updateDiscovery()
            if (autoReconnectWanted()) scheduleAutoReconnect()
        }
    }

    /** Linux 环境升级完成后重新检查 guest adb 并刷新状态。 */
    fun refreshEnvironment() {
        if (!supported || !_state.value.enabled) return
        scope.launch { refreshStatus(silent = true) }
    }

    /** 重新开始 NSD 发现，用于用户刚打开无线调试或配对对话框后刷新端点。 */
    fun restartDiscovery() {
        if (!supported || !_state.value.enabled) return
        discovery.stop()
        scope.launch {
            delay(350)
            updateDiscovery()
            wakeAutoReconnect()
        }
    }

    fun openWirelessDebuggingSettings() {
        if (supported && _state.value.enabled) {
            // 用户即将去系统配对对话框，顺手把通知栏配对码入口挂出来
            val posted = notifier.showPrompt()
            if (posted) notificationActive = true
        }
        val intents = listOf(
            Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"),
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        )
        for (intent in intents) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
    }

    /** 主动在通知栏展示配对码输入入口。 */
    fun showPairingNotification() {
        if (!supported || !_state.value.enabled) return
        val posted = notifier.showPrompt()
        notificationActive = posted
        _state.update {
            if (posted) {
                it.copy(error = null, message = "已发送到通知栏，下拉通知栏即可直接输入 6 位配对码")
            } else {
                it.copy(error = "无法在通知栏输入配对码：请先在「设置 → 权限管理」开启通知权限")
            }
        }
    }

    /** 从通知栏 RemoteInput 收到配对码。 */
    private fun submitPairCodeFromNotification(raw: String?) {
        if (!supported || !_state.value.enabled) {
            notificationActive = false
            notifier.cancel()
            return
        }
        if (_state.value.busy) return
        val code = AdbProtocol.sanitizePairCode(raw)
        if (!AdbProtocol.safePairCode(code)) {
            _state.update { it.copy(error = "配对码应为 6 位数字") }
            notificationActive = true
            notifier.showError("配对码应为 6 位数字")
            return
        }
        notificationActive = true
        scope.launch { pair(code) }
    }

    private fun onDiscoveryChanged(pairing: AdbEndpoint?, connect: AdbEndpoint?) {
        _state.update {
            it.copy(
                pairingEndpoint = pairing,
                connectEndpoint = connect,
                localIpv4 = discovery.localIpv4Addresses().firstOrNull() ?: it.localIpv4,
            )
        }
        // 页面开启且刚发现系统配对服务时，自动把通知栏配对码入口挂出来
        if (pairing != null && pageActive && _state.value.enabled &&
            _state.value.environmentReady == true && !_state.value.busy && !notificationActive
        ) {
            val posted = notifier.showPrompt("已发现系统配对服务，直接在通知栏输入 6 位配对码即可配对。")
            if (posted) notificationActive = true
        }
        if (connect != null) {
            // 系统广播的新调试端口立即唤醒自动重连，避免被页面关闭或上一次 busy 吞掉。
            if (autoReconnectWanted()) {
                scheduleAutoReconnect()
                wakeAutoReconnect()
            }
        }
    }

    // ---- 已配对设备的后台持久化自动重连 ----

    private fun autoReconnectWanted(): Boolean {
        val s = _state.value
        return AdbReconnectPolicy.shouldAutoReconnect(
            enabled = supported && s.enabled,
            paired = s.paired,
            connected = s.connected,
            manualDisconnected = manualDisconnected,
            environmentMissing = s.environmentReady == false,
        )
    }

    private fun shouldKeepDiscovery(): Boolean {
        val s = _state.value
        return AdbReconnectPolicy.shouldKeepDiscovery(
            pageActive = pageActive,
            enabled = supported && s.enabled,
            paired = s.paired,
            connected = s.connected,
            manualDisconnected = manualDisconnected,
            environmentMissing = s.environmentReady == false,
        )
    }

    private fun updateDiscovery() {
        if (shouldKeepDiscovery()) discovery.start() else discovery.stop()
    }

    private fun stopAutoReconnect() {
        autoReconnectWake?.complete(Unit)
        autoReconnectWake = null
        autoReconnectJob?.cancel()
        autoReconnectJob = null
    }

    private fun wakeAutoReconnect() {
        autoReconnectWake?.complete(Unit)
    }

    /**
     * 启动后台自动重连循环。页面是否可见不影响它：只要开关开启、已配对且没有手动断开，
     * 就会等待虚拟机就绪、检查持久密钥，并在 NSD 发现调试端口后静默连接。
     */
    private fun scheduleAutoReconnect() {
        if (!autoReconnectWanted()) return
        if (autoReconnectJob?.isActive == true) {
            wakeAutoReconnect()
            return
        }
        autoReconnectJob = scope.launch {
            var backoffMs = 1_500L
            while (isActive && autoReconnectWanted()) {
                val result = attemptAutoReconnectOnce()
                if (result != AutoReconnectAttempt.Wait) break
                waitAutoReconnect(backoffMs)
                backoffMs = AdbReconnectPolicy.nextBackoffMs(backoffMs)
            }
        }
    }

    private suspend fun waitAutoReconnect(delayMs: Long) {
        val gate = CompletableDeferred<Unit>()
        autoReconnectWake = gate
        try {
            withTimeoutOrNull(delayMs) { gate.await() }
        } finally {
            if (autoReconnectWake === gate) autoReconnectWake = null
        }
    }

    private enum class AutoReconnectAttempt { Connected, Wait, Stop }

    private suspend fun attemptAutoReconnectOnce(): AutoReconnectAttempt {
        if (!autoReconnectWanted()) return AutoReconnectAttempt.Stop
        return opMutex.withLock {
            val s = _state.value
            if (!autoReconnectWanted() || s.busy) {
                return@withLock if (autoReconnectWanted()) AutoReconnectAttempt.Wait else AutoReconnectAttempt.Stop
            }
            _state.update { it.copy(busy = true, action = "正在自动重连已配对设备…") }
            try {
                if (!ensureEnvironmentLocked()) {
                    return@withLock if (_state.value.environmentReady == false) {
                        AutoReconnectAttempt.Stop
                    } else {
                        AutoReconnectAttempt.Wait
                    }
                }
                if (!ensureAuthKeyLocked()) {
                    invalidatePairedLocked("本机保存的 ADB 配对密钥不存在或已损坏，请重新配对；重新配对后重启应用会自动重连。")
                    return@withLock AutoReconnectAttempt.Stop
                }
                val endpoint = _state.value.connectEndpoint
                if (endpoint == null) {
                    updateDiscovery()
                    return@withLock AutoReconnectAttempt.Wait
                }
                connectTargetLocked(nsdTarget(endpoint), auto = true)
                val now = _state.value
                when {
                    now.connected -> AutoReconnectAttempt.Connected
                    !now.paired -> AutoReconnectAttempt.Stop
                    else -> AutoReconnectAttempt.Wait
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                WizardLogger.w("AdbDevice", "自动重连失败：${e.message}", e)
                AutoReconnectAttempt.Wait
            } finally {
                finishAction()
            }
        }
    }

    /**
     * 对账 guest 数据盘密钥与宿主私有备份：
     * - 宿主有备份：以备份为准；guest 缺失或不一致时先停 adb server 再恢复，随后下一次连接会重载同一把密钥；
     * - 宿主无备份但 guest 有密钥：首次升级场景，立即备份；
     * - 两边都没有：配对信息失效，提示重新配对一次。
     */
    private suspend fun ensureAuthKeyLocked(): Boolean {
        if (authKeyReconciled) return true
        val exported = runAdb(AdbProtocol.adbKeyExportCommand(), 15_000)
        val guestKey = AdbProtocol.parseExportedAdbKey(exported.output)
        val backupKey = authKeyBackup.read()
        if (backupKey != null) {
            if (guestKey == null || !guestKey.contentEquals(backupKey)) {
                // adb server 会把密钥缓存在内存，必须先停掉再恢复，否则新连接仍用旧/新生成的密钥。
                runCatching { runAdb(AdbProtocol.killServerCommand(), 8_000) }
                val encoded = java.util.Base64.getEncoder().encodeToString(backupKey)
                val restore = runAdb(AdbProtocol.adbKeyRestoreCommand(encoded), 12_000)
                val restored = restore.exitCode == 0 && restore.output.contains("__WMB_ADBKEY_RESTORED__")
                if (!restored) {
                    WizardLogger.w("AdbDevice", "恢复 ADB 密钥失败：${cleanOutput(restore.output).take(160)}")
                    return false
                }
                WizardLogger.i("AdbDevice", "已从应用私有备份恢复 ADB 密钥")
            } else {
                runCatching { runAdb(AdbProtocol.adbKeySyncCommand(), 8_000) }
            }
            authKeyReconciled = true
            return true
        }
        if (guestKey != null && guestKey.isNotEmpty()) {
            if (!authKeyBackup.save(guestKey)) {
                WizardLogger.w("AdbDevice", "写入 ADB 密钥私有备份失败，将继续使用数据盘密钥")
            }
            runCatching { runAdb(AdbProtocol.adbKeySyncCommand(), 8_000) }
            authKeyReconciled = true
            return true
        }
        if (_state.value.paired) {
            invalidatePairedLocked("本机保存的 ADB 配对密钥不存在或已损坏，请重新配对；重新配对后重启应用会自动重连。")
        }
        authKeyReconciled = true
        return false
    }

    /** 配对成功后立刻导出密钥到宿主私有备份并确保数据盘落盘。 */
    private suspend fun backupGuestAdbKeyLocked(): Boolean {
        val exported = runAdb(AdbProtocol.adbKeyExportCommand(), 15_000)
        val key = AdbProtocol.parseExportedAdbKey(exported.output)
        if (key == null) {
            WizardLogger.w("AdbDevice", "配对成功但未能读取 ADB 密钥用于备份：${cleanOutput(exported.output).take(160)}")
            return false
        }
        val saved = authKeyBackup.save(key)
        if (!saved) WizardLogger.w("AdbDevice", "保存 ADB 密钥私有备份失败，将继续使用数据盘密钥")
        authKeyReconciled = true
        return saved
    }

    private fun invalidatePairedLocked(message: String) {
        prefs.edit().putBoolean(KEY_PAIRED, false).apply()
        _state.update { it.copy(paired = false, error = message) }
    }

    private data class Target(val candidates: List<AdbEndpoint>, val label: String)

    private fun nsdTarget(endpoint: AdbEndpoint): Target =
        Target((listOf(endpoint) + localHostTargets(endpoint.port)).distinctBy { it.address }, endpoint.address)

    private fun manualTarget(port: Int): Target {
        val hosts = ArrayList<String>()
        hosts += "127.0.0.1"
        hosts += discovery.localIpv4Addresses()
        val candidates = hosts.distinct().map { AdbEndpoint(it, port) }
        return Target(candidates, "本机端口 $port")
    }

    private fun localHostTargets(port: Int): List<AdbEndpoint> {
        val hosts = LinkedHashSet<String>()
        hosts += "127.0.0.1"
        hosts += discovery.localIpv4Addresses()
        return hosts.map { AdbEndpoint(it, port) }
    }

    /** 刷新连接状态；silent=true 时用于页面首次进入，不覆盖用户正在看的提示。 */
    suspend fun refreshStatus(silent: Boolean = false) {
        if (!supported) return
        opMutex.withLock {
            if (!_state.value.enabled) return
            if (_state.value.busy && silent) return
            _state.update {
                it.copy(busy = true, action = "正在检查连接状态…", error = if (silent) it.error else null)
            }
            try {
                if (ensureEnvironmentLocked()) {
                    refreshStatusLocked(forceInfo = false)
                }
            } catch (e: Exception) {
                WizardLogger.w("AdbDevice", "刷新状态失败：${e.message}", e)
                _state.update { it.copy(error = "检查连接状态失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
        updateDiscovery()
        if (autoReconnectWanted()) scheduleAutoReconnect()
    }

    /**
     * 检查设备控制所需的 Linux 环境：版本需与清单一致，且 guest 内确实存在可执行的 adb。
     * 旧版环境直接标记 environmentReady=false 交给页面展示升级入口，不把 shell 报错抛给用户。
     */
    private suspend fun ensureEnvironmentLocked(): Boolean {
        val installedReady = runtime.isReady()
        val installed = if (installedReady) runtime.rootfsVersion().takeIf { it.isNotBlank() && it != "—" } else null
        val target = runtime.manifest()?.rootfsVersion?.takeIf { it.isNotBlank() }
        val versionsOk = installedReady &&
            (target == null || installed == target) &&
            !runtime.upgradePending()
        if (!versionsOk) {
            _state.update {
                it.copy(
                    environmentReady = false,
                    installedVersion = installed,
                    targetVersion = target,
                    connected = false,
                    device = null,
                    error = null,
                )
            }
            return false
        }
        if (_state.value.environmentReady == true) {
            _state.update { it.copy(installedVersion = installed, targetVersion = target) }
            if (!authKeyReconciled) ensureAuthKeyLocked()
            return true
        }
        val probe = runAdb(AdbProtocol.probeCommand(), 20_000)
        if (probe.exitCode == 0 && AdbProtocol.probeSucceeded(probe.output)) {
            _state.update {
                it.copy(
                    environmentReady = true,
                    installedVersion = installed,
                    targetVersion = target,
                    error = null,
                )
            }
            if (!authKeyReconciled) ensureAuthKeyLocked()
            return true
        }
        if (AdbProtocol.adbUnavailable(probe.exitCode, probe.output)) {
            _state.update {
                it.copy(
                    environmentReady = false,
                    installedVersion = installed,
                    targetVersion = target,
                    connected = false,
                    device = null,
                    error = null,
                )
            }
            return false
        }
        val detail = cleanOutput(probe.output).ifBlank { "退出码 ${probe.exitCode}" }
        _state.update {
            it.copy(
                environmentReady = null,
                installedVersion = installed,
                targetVersion = target,
                error = "检查 Linux 环境失败：$detail",
            )
        }
        return false
    }

    private fun refreshEnvironmentSnapshot() {
        authKeyReconciled = false
        revokeScreenInternal(null, "Linux 环境不可用，屏幕会话已结束")
        val installed = if (runtime.isReady()) runtime.rootfsVersion().takeIf { it.isNotBlank() && it != "—" } else null
        val target = runtime.manifest()?.rootfsVersion?.takeIf { it.isNotBlank() }
        _state.update {
            it.copy(
                environmentReady = false,
                installedVersion = installed,
                targetVersion = target,
                connected = false,
                device = null,
                error = null,
            )
        }
    }

    private fun environmentProblemMessage(): String {
        val s = _state.value
        val target = s.targetVersion ?: "含 adb 的版本"
        return when {
            s.installedVersion == null -> "尚未安装 Linux 环境，需要安装 $target（内置 adb）"
            s.environmentReady == false -> "当前 Linux 环境 ${s.installedVersion} 缺少 adb，需要升级到 $target"
            else -> "Linux 环境缺少可用的 adb"
        }
    }

    private suspend fun refreshStatusLocked(forceInfo: Boolean) {
        val r = runAdb(AdbProtocol.devicesCommand(), 25_000)
        if (r.exitCode != 0) {
            if (AdbProtocol.adbUnavailable(r.exitCode, r.output)) {
                refreshEnvironmentSnapshot()
                return
            }
            val msg = cleanOutput(r.output).ifBlank { "退出码 ${r.exitCode}" }
            _state.update { it.copy(error = "读取 adb 设备列表失败：$msg", connected = false) }
            return
        }
        val entries = AdbProtocol.parseDevices(r.output)
        val currentSerial = serial
        val entry = currentSerial?.let { s -> entries.firstOrNull { it.serial == s } }
        val activeRelay = relay
        if (activeRelay == null || entry == null) {
            // 中继端口已不存在或 adb server 已丢失连接：先撤销屏幕会话并尽量恢复内置输入法，再清理旧中继
            val imeRestore = revokeScreenInternal(null, "设备连接已断开，屏幕会话已结束")
            if (imeRestore != null) withTimeoutOrNull(1_500) { imeRestore.join() }
            if (activeRelay != null && currentSerial != null) {
                runCatching { runAdb(AdbProtocol.disconnectCommand(currentSerial), 8_000) }
            }
            closeRelay()
            serial = null
            _state.update {
                it.copy(connected = false, serial = null, device = null)
            }
            return
        }
        when (entry.state) {
            "device" -> {
                _state.update { it.copy(connected = true, serial = currentSerial, error = null) }
                if (forceInfo || _state.value.device == null) queryInfoLocked(currentSerial)
            }
            "unauthorized" -> {
                revokeScreenInternal(null, "设备等待重新授权，屏幕会话已结束")
                _state.update {
                    it.copy(
                        connected = false,
                        serial = currentSerial,
                        error = "已连上调试端口，但等待手机授权：请查看手机上的「允许调试」弹窗并点击允许，然后点“刷新状态”",
                    )
                }
            }
            "offline" -> {
                revokeScreenInternal(null, "设备离线，屏幕会话已结束")
                _state.update {
                    it.copy(connected = false, serial = currentSerial, error = "设备处于 offline 状态，请点“断开”后重新连接")
                }
            }
            else -> {
                revokeScreenInternal(null, "设备连接异常，屏幕会话已结束")
                _state.update { it.copy(connected = false, serial = currentSerial, error = "设备状态：${entry.state}") }
            }
        }
    }

    /** 配对码配对：发现配对端口 → guest adb pair → 自动发现调试端口并连接。 */
    suspend fun pair(code: String, manualPairPort: Int? = null, manualConnectPort: Int? = null) {
        if (!supported) {
            _state.update { it.copy(error = "需要 Android 11 及以上系统才支持无线调试配对") }
            return
        }
        val trimmed = code.trim()
        if (!AdbProtocol.safePairCode(trimmed)) {
            _state.update { it.copy(error = "配对码应为 6 位数字") }
            if (notificationActive) notifier.showError("配对码应为 6 位数字")
            return
        }
        if (!_state.value.enabled) return
        opMutex.withLock {
            if (!_state.value.enabled) return
            if (_state.value.busy) return
            val activeGen = generation
            _state.update { it.copy(busy = true, action = "正在配对设备…", error = null, message = null) }
            try {
                if (!ensureEnvironmentLocked()) {
                    val envMissing = _state.value.environmentReady == false
                    val msg = if (envMissing) environmentProblemMessage() else (_state.value.error ?: "Linux 环境暂不可用")
                    if (envMissing) _state.update { it.copy(error = msg) }
                    if (notificationActive) notifier.showError(msg)
                    return
                }
                if (notificationActive) notifier.showBusy()

                // 通知栏输入可能发生在 NSD 刚启动时，给配对服务广播留一点发现时间
                if (manualPairPort == null && _state.value.pairingEndpoint == null) {
                    discovery.start()
                    _state.update { it.copy(action = "正在查找系统配对服务…") }
                    var waited = 0
                    while (_state.value.pairingEndpoint == null && waited < 3_500) {
                        delay(200)
                        waited += 200
                        if (!isActive(activeGen)) return
                    }
                }
                val endpoint = when {
                    manualPairPort != null -> null
                    _state.value.pairingEndpoint != null -> _state.value.pairingEndpoint
                    else -> null
                }
                val target = when {
                    manualPairPort != null -> Target(localHostTargets(manualPairPort), "本机端口 $manualPairPort")
                    endpoint != null -> nsdTarget(endpoint)
                    else -> {
                        val msg = "尚未发现配对服务：请先在系统无线调试页打开「使用配对码配对设备」并保持对话框，等待 1–2 秒；若仍找不到，可在下方填写配对端口。"
                        _state.update { it.copy(error = msg) }
                        if (notificationActive) notifier.showError(msg)
                        return
                    }
                }
                _state.update { it.copy(action = "正在配对设备…") }
                var pairRelay: LoopbackTcpRelay? = null
                val pairResult = try {
                    pairRelay = LoopbackTcpRelay(target.candidates)
                    runAdb(AdbProtocol.pairCommand(pairRelay.localPort, trimmed), 30_000)
                } catch (e: Exception) {
                    val msg = "配对接入失败：${e.message ?: "无法建立本地中继"}"
                    _state.update { it.copy(error = msg) }
                    if (notificationActive) notifier.showError(msg)
                    return
                } finally {
                    runCatching { pairRelay?.close() }
                }
                if (!isActive(activeGen)) return
                val pairOutput = cleanOutput(pairResult.output)
                if (pairResult.exitCode != 0 || !AdbProtocol.pairSucceeded(pairOutput)) {
                    if (AdbProtocol.adbUnavailable(pairResult.exitCode, pairResult.output)) {
                        refreshEnvironmentSnapshot()
                        val msg = environmentProblemMessage()
                        if (notificationActive) notifier.showError(msg)
                        return
                    }
                    val detail = pairOutput.ifBlank { "退出码 ${pairResult.exitCode}" }
                    _state.update { it.copy(error = "配对失败：$detail") }
                    if (notificationActive) notifier.showError(detail)
                    return
                }
                // 配对成功后立刻把主机密钥刷入数据盘并在宿主私有目录留一份备份；
                // 应用进程随后被重启/杀掉也不需要重新配对。
                manualDisconnected = false
                runCatching { runAdb(AdbProtocol.adbKeySyncCommand(), 8_000) }
                backupGuestAdbKeyLocked()
                prefs.edit().putBoolean(KEY_PAIRED, true).apply()
                notificationActive = false
                notifier.cancel()
                _state.update {
                    it.copy(
                        paired = true,
                        error = null,
                        message = "配对成功，已保存授权，正在查找调试端口并连接…",
                    )
                }
                // 配对服务关闭后，连接服务通常已由系统广播；稍等 NSD 回调拿到最新端口
                var connectEndpoint = _state.value.connectEndpoint
                var connectPort = manualConnectPort
                var waited = 0
                while (connectEndpoint == null && connectPort == null && waited < 12_000) {
                    delay(300)
                    waited += 300
                    if (!isActive(activeGen)) return
                    connectEndpoint = _state.value.connectEndpoint
                }
                if (!isActive(activeGen)) return
                val connectTarget = when {
                    connectEndpoint != null -> nsdTarget(connectEndpoint)
                    connectPort != null -> manualTarget(connectPort)
                    else -> null
                }
                if (connectTarget == null) {
                    _state.update {
                        it.copy(message = "配对成功。暂未发现调试连接端口，请稍候点击“连接设备”，或手动填写调试端口。")
                    }
                    return
                }
                connectTargetLocked(connectTarget)
            } catch (e: Exception) {
                if (isActive(activeGen)) {
                    WizardLogger.w("AdbDevice", "配对失败：${e.message}", e)
                    _state.update { it.copy(error = "配对失败：${e.message ?: "未知错误"}") }
                    if (notificationActive) notifier.showError(e.message ?: "未知错误")
                }
            } finally {
                finishAction()
            }
        }
    }

    /** 连接已发现或手动指定调试端口。 */
    suspend fun connect(manualConnectPort: Int? = null) {
        if (!supported) {
            _state.update { it.copy(error = "需要 Android 11 及以上系统才支持无线调试") }
            return
        }
        if (!_state.value.enabled) return
        manualDisconnected = false
        opMutex.withLock {
            if (!_state.value.enabled || _state.value.busy) return
            _state.update { it.copy(busy = true, action = "正在连接设备…", error = null, message = null) }
            try {
                if (!ensureEnvironmentLocked()) {
                    if (_state.value.environmentReady == false) {
                        _state.update { it.copy(error = environmentProblemMessage()) }
                    }
                    return
                }
                val target = when {
                    manualConnectPort != null -> manualTarget(manualConnectPort)
                    _state.value.connectEndpoint != null -> nsdTarget(_state.value.connectEndpoint!!)
                    else -> {
                        _state.update {
                            it.copy(
                                error = "尚未发现调试连接端口：请确认系统无线调试已开启，点“刷新发现”，或手动填写调试端口。",
                            )
                        }
                        return
                    }
                }
                connectTargetLocked(target)
            } catch (e: Exception) {
                WizardLogger.w("AdbDevice", "连接失败：${e.message}", e)
                _state.update { it.copy(error = "连接失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
    }

    private suspend fun connectTarget(target: Target, auto: Boolean) {
        opMutex.withLock {
            val s = _state.value
            if (!s.enabled || s.environmentReady != true || s.busy || s.connected) return
            if (auto) {
                _state.update { it.copy(busy = true, action = "正在重连已配对设备…") }
            } else {
                _state.update { it.copy(busy = true, action = "正在连接设备…", error = null, message = null) }
            }
            try {
                connectTargetLocked(target)
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        error = if (auto) null else "连接失败：${e.message ?: "未知错误"}",
                        message = if (auto) it.message else it.message,
                    )
                }
            } finally {
                finishAction()
            }
        }
    }

    private suspend fun connectTargetLocked(target: Target) {
        if (!_state.value.enabled || _state.value.environmentReady != true) return
        // 连接新端点前先撤销屏幕会话，再关闭旧中继与旧连接
        val imeRestore = revokeScreenInternal(null, "设备正在切换连接，屏幕会话已结束")
        if (imeRestore != null) withTimeoutOrNull(2_500) { imeRestore.join() }
        val oldSerial = serial
        if (oldSerial != null) runCatching { runAdb(AdbProtocol.disconnectCommand(oldSerial), 6_000) }
        closeRelay()
        serial = null
        val newRelay = LoopbackTcpRelay(target.candidates)
        relay = newRelay
        val newSerial = "10.0.2.2:${newRelay.localPort}"
        serial = newSerial
        val connect = runAdb(AdbProtocol.connectCommand(newRelay.localPort), 30_000)
        val output = cleanOutput(connect.output)
        val looksOk = connect.exitCode == 0 && AdbProtocol.connectSucceeded(output)
        if (!looksOk && (AdbProtocol.connectFailed(output) || connect.exitCode != 0)) {
            closeRelay()
            serial = null
            if (AdbProtocol.connectAuthRejected(output)) {
                invalidatePairedLocked(
                    "连接 $target.label 失败：手机拒绝了本机保存的 ADB 密钥，配对授权可能已失效，请重新配对一次（之后重启应用会自动重连）",
                )
            } else {
                _state.update {
                    it.copy(
                        error = "连接 $target.label 失败：${output.ifBlank { "退出码 ${connect.exitCode}" }}",
                    )
                }
            }
            return
        }
        // adb connect 返回后给 TLS 握手与授权确认一点时间
        var entry: AdbDeviceEntry? = null
        for (attempt in 0 until 8) {
            delay(if (attempt == 0) 350 else 500)
            val list = runAdb(AdbProtocol.devicesCommand(), 15_000)
            entry = AdbProtocol.parseDevices(list.output).firstOrNull { it.serial == newSerial }
            if (entry != null && entry.state != "offline" && entry.state != "connecting") break
        }
        when (entry?.state) {
            "device" -> {
                _state.update {
                    it.copy(
                        connected = true,
                        serial = newSerial,
                        error = null,
                        message = "已连接本机设备",
                        device = null,
                    )
                }
                queryInfoLocked(newSerial)
                _state.update { it.copy(message = null) }
            }
            "unauthorized" -> {
                _state.update {
                    it.copy(
                        connected = false,
                        serial = newSerial,
                        error = "已连上调试端口，但等待手机授权：请查看手机上的「允许调试」弹窗并点击允许，然后点“刷新状态”",
                    )
                }
            }
            else -> {
                closeRelay()
                serial = null
                _state.update {
                    it.copy(
                        connected = false,
                        serial = null,
                        error = if (entry == null && looksOk) {
                            "已建立调试端口中继，但 guest adb 尚未识别到设备（$output）；请点“刷新状态”或重新连接"
                        } else {
                            "连接 $target.label 失败：${output.ifBlank { entry?.state ?: "adb 未识别到设备" }}"
                        },
                    )
                }
            }
        }
    }

    private suspend fun queryInfoLocked(activeSerial: String) {
        val r = runAdb(AdbProtocol.infoCommand(activeSerial), 25_000)
        if (r.exitCode != 0) {
            if (AdbProtocol.adbUnavailable(r.exitCode, r.output)) {
                refreshEnvironmentSnapshot()
                return
            }
            _state.update {
                it.copy(error = "读取设备信息失败：${cleanOutput(r.output).ifBlank { "退出码 ${r.exitCode}" }}")
            }
            return
        }
        val info = AdbProtocol.parseDeviceInfo(r.output)
        if (info.model.isBlank() && info.androidVersion.isBlank() && info.resolution.isBlank()) {
            _state.update {
                it.copy(error = "读取设备信息失败：adb shell 未返回有效的设备属性")
            }
            return
        }
        _state.update { it.copy(device = info, connected = true, error = null) }
    }

    /** 重新读取已连接设备的型号、系统、分辨率、电量等信息。 */
    suspend fun refreshInfo() {
        if (!supported || !_state.value.enabled) return
        opMutex.withLock {
            if (!_state.value.enabled || _state.value.busy) return
            if (!ensureEnvironmentLocked()) return
            val activeSerial = serial ?: _state.value.serial
            if (activeSerial == null || relay == null) {
                refreshStatusLocked(forceInfo = false)
                return
            }
            _state.update { it.copy(busy = true, action = "正在读取设备信息…", error = null) }
            try {
                refreshStatusLocked(forceInfo = true)
            } catch (e: Exception) {
                _state.update { it.copy(error = "读取设备信息失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
    }

    /** 断开当前 adb 连接（保留配对密钥，下次仍可直接连接）。 */
    suspend fun disconnect() {
        if (!supported || !_state.value.enabled) return
        manualDisconnected = true
        stopAutoReconnect()
        opMutex.withLock {
            if (_state.value.busy) return
            val imeRestore = revokeScreenInternal(null, "设备已断开连接，屏幕会话已结束")
            _state.update { it.copy(busy = true, action = "正在断开连接…", error = null) }
            try {
                if (imeRestore != null) withTimeoutOrNull(2_500) { imeRestore.join() }
                val oldSerial = serial
                if (oldSerial != null) runCatching { runAdb(AdbProtocol.disconnectCommand(oldSerial), 8_000) }
                closeRelay()
                serial = null
                _state.update {
                    it.copy(
                        connected = false,
                        serial = null,
                        device = null,
                        error = null,
                        message = "已断开连接，配对密钥仍保留",
                    )
                }
            } finally {
                finishAction()
            }
        }
    }

    /** 清除本机保存的 ADB 密钥并停止 adb server，之后需要重新配对。 */
    suspend fun forgetAuthorization() {
        if (!supported) return
        manualDisconnected = false
        stopAutoReconnect()
        opMutex.withLock {
            if (_state.value.busy) return
            val imeRestore = revokeScreenInternal(null, "ADB 授权已清除，屏幕会话已结束")
            _state.update { it.copy(busy = true, action = "正在清除 ADB 授权…", error = null) }
            try {
                if (imeRestore != null) withTimeoutOrNull(2_500) { imeRestore.join() }
                val oldSerial = serial
                if (oldSerial != null) runCatching { runAdb(AdbProtocol.disconnectCommand(oldSerial), 6_000) }
                closeRelay()
                serial = null
                notificationActive = false
                notifier.cancel()
                runCatching { runAdb(AdbProtocol.killServerCommand(), 8_000) }
                runAdb(AdbProtocol.forgetKeysCommand(), 10_000)
                authKeyBackup.clear()
                authKeyReconciled = true
                prefs.edit().putBoolean(KEY_PAIRED, false).apply()
                _state.update {
                    it.copy(
                        paired = false,
                        connected = false,
                        serial = null,
                        device = null,
                        error = null,
                        message = "已清除本机 ADB 密钥，下次连接需要重新配对",
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = "清除 ADB 授权失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
    }

    // ---- 屏幕授权确认、撤销与状态 ----

    /**
     * 用户在确认弹窗/设备控制页上做出选择。返回 false 表示该请求已失效（例如已超时、已被拒绝或设备已断开）。
     * 允许时按用户选择的权限档与采样方式立即生效；允许「仅查看」只会授予查看权限，不会自动升级为可操作。
     */
    fun respondScreenAccess(
        requestId: Long,
        allow: Boolean,
        mode: ScreenAccessMode,
        streamMode: ScreenStreamMode,
    ): Boolean {
        var pending: PendingScreenAccess? = null
        var newGrant: ScreenGrant? = null
        var oldGrant: ScreenGrant? = null
        synchronized(screenLock) {
            val p = pendingScreen
            if (p == null || p.request.id != requestId) return false
            pendingScreen = null
            pending = p
            if (allow && mode != ScreenAccessMode.NONE && _state.value.enabled) {
                val previous = screenGrant
                oldGrant = previous
                val g = ScreenGrant(
                    conversationId = p.request.conversationId,
                    workspaceId = p.workspaceId,
                    mode = mode,
                    streamMode = streamMode,
                    grantedAtMs = System.currentTimeMillis(),
                )
                screenGrant = g
                newGrant = g
                if (previous == null || previous.conversationId != g.conversationId) {
                    uiSnapshot = null
                    uiSnapshotConversationId = null
                }
                syncScreenStateLocked { cur ->
                    if (previous == null || previous.conversationId != g.conversationId) {
                        cur.copy(lastFrameAtMs = 0L, frameCount = 0, lastError = null)
                    } else {
                        cur
                    }
                }
            } else {
                syncScreenStateLocked()
            }
        }
        val granted = newGrant
        if (granted != null) {
            pending?.deferred?.complete(ScreenDecision(true, granted.mode, granted.streamMode))
            val prev = oldGrant
            if (prev == null || prev.conversationId != granted.conversationId) {
                clearFrameCache()
            }
            if (prev != null && prev.conversationId != granted.conversationId &&
                (imeSessionActive || WizardImeBridge.hasActiveToken())
            ) {
                restoreImeAsync(prev.workspaceId, prev.conversationId, "屏幕会话切换")
            }
            stopBackgroundSampling()
            if (granted.streamMode.usesBackgroundSampling) startBackgroundSampling(granted)
        } else {
            val reason = if (allow) "设备控制未开启或当前无法授予屏幕权限" else "用户拒绝了屏幕访问请求"
            pending?.deferred?.complete(ScreenDecision(false, ScreenAccessMode.NONE, streamMode, reason))
        }
        return true
    }

    /** 用户显式停止屏幕会话（聊天横幅、设备控制页、通知栏动作、断开连接、停止生成等）。 */
    fun revokeScreenAccess(reason: String = "用户停止了屏幕会话") {
        revokeScreenInternal(null, reason)
    }

    /** 只撤销指定对话的屏幕授权；用于停止生成、模型主动结束会话等。 */
    fun revokeScreenAccessForConversation(conversationId: String, reason: String = "屏幕会话已结束") {
        revokeScreenInternal(conversationId, reason)
    }

    /** 聊天页停止生成时调用：仅当当前活动/待确认的屏幕会话属于该对话时才撤销。 */
    fun stopScreenForConversation(conversationId: String) {
        revokeScreenInternal(conversationId, "停止生成，屏幕会话已结束并撤销授权")
    }

    /** 设备控制页降级入口：保留当前会话与采样方式，只把「可操作」降为「仅查看」。 */
    fun downgradeActiveScreenToView() {
        var downgraded: ScreenGrant? = null
        synchronized(screenLock) {
            val g = screenGrant ?: return
            if (g.mode != ScreenAccessMode.CONTROL) return
            val next = g.copy(mode = ScreenAccessMode.VIEW, grantedAtMs = System.currentTimeMillis())
            screenGrant = next
            downgraded = next
            syncScreenStateLocked()
        }
        val g = downgraded ?: return
        // 授权标识变化后，让后台采样协程改用新的授权记录重新启动
        stopBackgroundSampling()
        if (g.streamMode.usesBackgroundSampling) startBackgroundSampling(g)
    }

    private fun revokeScreenInternal(onlyConversation: String?, reason: String): Job? {
        var pending: PendingScreenAccess? = null
        var grant: ScreenGrant? = null
        var hadIme = false
        var savedIme: String? = null
        synchronized(screenLock) {
            val p = pendingScreen
            if (p != null && (onlyConversation == null || p.request.conversationId == onlyConversation)) {
                pending = p
                pendingScreen = null
            }
            val g = screenGrant
            if (g != null && (onlyConversation == null || g.conversationId == onlyConversation)) {
                grant = g
                screenGrant = null
                uiSnapshot = null
                uiSnapshotConversationId = null
            }
            if (grant != null && imeSessionActive &&
                (onlyConversation == null || imeConversationId == onlyConversation)
            ) {
                hadIme = true
                imeSessionActive = false
                imeConversationId = null
                savedIme = savedImeComponent
                savedImeComponent = null
            }
            if (pending != null || grant != null || hadIme) {
                syncScreenStateLocked { cur ->
                    if (grant != null) {
                        cur.copy(lastFrameAtMs = 0L, frameCount = 0, lastError = null)
                    } else {
                        cur
                    }
                }
            }
        }
        pending?.deferred?.complete(ScreenDecision(false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND, reason))
        if (grant != null) {
            stopBackgroundSampling()
            clearFrameCache()
        }
        var restoreJob: Job? = null
        if (hadIme || (grant != null && WizardImeBridge.hasActiveToken())) {
            WizardImeBridge.clearToken()
            val s = savedIme
            val serialAt = _state.value.serial
            val workspaceId = grant?.workspaceId
            val conversationId = grant?.conversationId
            if (hadIme && s != null && serialAt != null && workspaceId != null && conversationId != null) {
                restoreJob = scope.launch {
                    runCatching { runAdbIn(workspaceId, conversationId, AdbProtocol.imeSetCommand(serialAt, s), 8_000) }
                }
            }
        }
        return restoreJob
    }

    private fun restoreImeAsync(workspaceId: String, conversationId: String, reason: String) {
        var hadIme = false
        var saved: String? = null
        synchronized(screenLock) {
            if (imeSessionActive && imeConversationId == conversationId) {
                hadIme = true
                imeSessionActive = false
                imeConversationId = null
                saved = savedImeComponent
                savedImeComponent = null
            }
            if (hadIme) syncScreenStateLocked()
        }
        if (!hadIme && !WizardImeBridge.hasActiveToken()) return
        WizardImeBridge.clearToken()
        val s = saved
        val serialAt = _state.value.serial
        if (s != null && serialAt != null) {
            scope.launch {
                runCatching { runAdbIn(workspaceId, conversationId, AdbProtocol.imeSetCommand(serialAt, s), 8_000) }
            }
        }
    }

    private fun syncScreenStateLocked(transform: (AdbScreenState) -> AdbScreenState = { it }) {
        _screenState.update { cur ->
            val g = screenGrant
            val p = pendingScreen
            val base = cur.copy(
                request = p?.request,
                activeConversationId = g?.conversationId,
                activeMode = g?.mode ?: ScreenAccessMode.NONE,
                streamMode = g?.streamMode ?: ScreenStreamMode.ON_DEMAND,
                imeActive = imeSessionActive,
            )
            transform(base)
        }
        screenNotifier.update(_screenState.value)
    }

    private fun refreshScreenState() {
        synchronized(screenLock) { syncScreenStateLocked() }
    }

    private fun isGrantActive(grant: ScreenGrant): Boolean = synchronized(screenLock) {
        val g = screenGrant
        g != null && g.conversationId == grant.conversationId &&
            g.workspaceId == grant.workspaceId && g.grantedAtMs == grant.grantedAtMs
    }

    /**
     * 确保当前对话拥有执行动作所需的屏幕权限；没有或需要从仅查看升级到可操作时，
     * 挂起工具调用并向界面发布确认请求，等待用户选择权限档与采样方式。
     */
    private suspend fun ensureScreenAccess(
        action: String,
        required: ScreenAccessMode,
        conversationId: String,
        workspaceId: String,
    ): ScreenAccessOutcome {
        val existing = synchronized(screenLock) {
            val g = screenGrant
            if (g != null && g.conversationId == conversationId && g.workspaceId == workspaceId && g.mode.allows(required)) g else null
        }
        if (existing != null) return ScreenAccessOutcome.Granted(existing)
        val current = synchronized(screenLock) {
            val g = screenGrant
            if (g != null && g.conversationId == conversationId && g.workspaceId == workspaceId) g else null
        }
        val request = ScreenAccessRequest(
            id = requestSeq.incrementAndGet(),
            conversationId = conversationId,
            action = action,
            requiredMode = required,
            currentMode = current?.mode ?: ScreenAccessMode.NONE,
            defaultStreamMode = current?.streamMode ?: ScreenStreamMode.ON_DEMAND,
        )
        val pending = PendingScreenAccess(request, workspaceId, CompletableDeferred())
        var superseded: PendingScreenAccess? = null
        synchronized(screenLock) {
            val old = pendingScreen
            if (old != null) {
                superseded = old
                pendingScreen = null
            }
            pendingScreen = pending
            syncScreenStateLocked()
        }
        superseded?.deferred?.complete(
            ScreenDecision(false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND, "该授权请求已被新的屏幕请求替代，请重新发起"),
        )
        val decision = try {
            withTimeoutOrNull(SCREEN_ACCESS_TIMEOUT_MS) { pending.deferred.await() }
        } finally {
            synchronized(screenLock) {
                if (pendingScreen === pending) {
                    pendingScreen = null
                    syncScreenStateLocked()
                }
            }
        }
        if (decision == null) {
            return ScreenAccessOutcome.Denied(
                "等待用户确认屏幕访问授权超时。若仍需查看或操作屏幕，请在用户回到对话后重新发起请求。",
            )
        }
        if (!decision.allow) {
            return ScreenAccessOutcome.Denied(decision.reason.ifBlank { "用户拒绝了屏幕访问请求，未执行 $action。" })
        }
        val grant = synchronized(screenLock) {
            val g = screenGrant
            if (g != null && g.conversationId == conversationId && g.workspaceId == workspaceId) g else null
        } ?: return ScreenAccessOutcome.Denied("屏幕授权已失效，请重新发起请求。")
        if (!grant.mode.allows(required)) {
            return ScreenAccessOutcome.Denied(
                "用户只授予了「仅查看」权限，动作 $action 需要「可操作」权限，因此未执行。" +
                    "你可以继续使用 screen / ui 查看屏幕；不要在没有重新征得用户同意的情况下尝试操作。",
            )
        }
        return ScreenAccessOutcome.Granted(grant)
    }

    /** 模型调用时若已保存配对授权且尚未连上，短暂等待后台自动重连完成再判断，避免首次调用回落为未连接。 */
    private suspend fun awaitAutoReconnectBriefly(timeoutMs: Long = 4_500) {
        if (!autoReconnectWanted()) return
        scheduleAutoReconnect()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val now = _state.value
            if (now.connected || !autoReconnectWanted()) return
            delay(150)
        }
    }

    private fun screenConnectionProblem(): String? {
        val s = _state.value
        if (!s.enabled) {
            return "设备控制未开启。请让用户打开「设置 → 设备控制」并开启「启用设备控制」开关，再连接本机无线调试。"
        }
        if (s.environmentReady == false) {
            return "设备控制暂不可用：${environmentProblemMessage()}。请让用户打开「设置 → 设备控制」完成 Linux 环境升级/安装后再试。"
        }
        if (!s.connected || serial == null || relay == null) {
            val reason = s.error ?: s.message ?: if (s.paired) "正在自动重连已配对设备" else "尚未配对或未开启无线调试"
            return if (s.paired && s.enabled) {
                "设备尚未连接（已保存配对授权，会自动重连）：$reason。请让用户确认系统「无线调试」处于开启状态；无需重新配对，若长时间仍未连接可到「设置 → 设备控制」查看。"
            } else {
                "设备尚未连接：$reason。请让用户打开「设置 → 设备控制」完成本机无线调试配对或重新连接设备后再试。"
            }
        }
        return null
    }

    // ---- 模型 device 工具入口 ----

    /** 兼容旧调用：只带 action 时等价于没有额外参数。 */
    suspend fun deviceTool(action: String): ToolOutcome = deviceTool(JSONObject().put("action", action))

    /**
     * 模型 device 工具统一入口：status/info 查询连接与设备信息；screen/ui 需要「仅查看」权限；
     * tap/swipe/long_press/key/input_text 需要「可操作」权限；未授权或需要升级时由模型向用户发起确认。
     */
    suspend fun deviceTool(args: JSONObject): ToolOutcome {
        if (!supported) {
            return ToolOutcome("当前系统版本低于 Android 11，不支持无线调试配对与连接。", true)
        }
        if (!_state.value.enabled) {
            return ToolOutcome(
                "设备控制未开启。请让用户打开「设置 → 设备控制」并开启「启用设备控制」开关，再开启系统无线调试完成配对。",
            )
        }
        val act = DeviceActionPolicy.normalize(args.optString("action", "status"))
        if (!DeviceActionPolicy.isKnown(act)) {
            return ToolOutcome(
                "未知的 device action：$act。支持 status / info / screen / ui / tap / swipe / long_press / key / input_text / release。",
                true,
            )
        }
        when (act) {
            "status" -> return deviceStatusOutcome()
            "info" -> return deviceInfoOutcome()
            "release" -> {
                val conv = currentCoroutineContext()[WorkspaceContext]?.taskId?.takeIf { it.isNotBlank() }
                if (conv != null) {
                    revokeScreenInternal(conv, "模型结束了屏幕会话")
                } else {
                    revokeScreenInternal(null, "模型结束了屏幕会话")
                }
                return ToolOutcome("已结束本次屏幕会话并撤销该对话的屏幕授权；如需再次看屏或操作，会重新向用户发起确认。")
            }
        }
        if (!_state.value.connected) awaitAutoReconnectBriefly()
        val connectionProblem = screenConnectionProblem()
        if (connectionProblem != null) return ToolOutcome(connectionProblem, true)
        val ws = currentCoroutineContext()[WorkspaceContext]
        val conversationId = ws?.taskId?.takeIf { it.isNotBlank() } ?: "default"
        val workspaceId = ws?.workspaceId ?: runtime.activeWorkspaceId
        val required = DeviceActionPolicy.requiredAccess(act)
        val grant = when (val access = ensureScreenAccess(act, required, conversationId, workspaceId)) {
            is ScreenAccessOutcome.Denied -> return ToolOutcome(access.message, true)
            is ScreenAccessOutcome.Granted -> access.grant
        }
        return when (act) {
            "screen" -> screenTool(args, grant)
            "ui" -> uiTool(grant)
            "tap" -> tapTool(args, grant)
            "swipe" -> swipeTool(args, grant)
            "long_press" -> longPressTool(args, grant)
            "key" -> keyTool(args, grant)
            "input_text" -> inputTextTool(args, grant)
            else -> ToolOutcome("不支持的 device action：$act", true)
        }
    }

    private suspend fun deviceStatusOutcome(): ToolOutcome {
        refreshStatus(silent = false)
        if (!_state.value.connected) awaitAutoReconnectBriefly()
        val s = _state.value
        if (s.environmentReady == false) {
            return ToolOutcome(
                "设备控制暂不可用：${environmentProblemMessage()}。请让用户打开「设置 → 设备控制」，点击「升级 Linux 环境」或「安装 Linux 环境」后再试。",
            )
        }
        val guidance = if (s.paired) {
            "已保存配对授权，应用会自动发现并重连本机无线调试；请让用户确认系统「无线调试」处于开启状态，无需重新配对。"
        } else {
            "若需连接：请让用户打开「设置 → 设备控制」，开启系统无线调试并完成配对码配对（只支持本机无线调试，不支持局域网其他设备）。"
        }
        if (s.connected) {
            val info = s.device
            val header = "状态：已连接本机设备" + if (info != null) "（${info.displayName()}）" else ""
            val body = info?.render()
            return ToolOutcome(
                buildString {
                    appendLine(header)
                    if (!body.isNullOrBlank()) appendLine(body)
                    val screenStateNow = _screenState.value
                    if (screenStateNow.activeMode != ScreenAccessMode.NONE) {
                        append("当前屏幕会话：${screenStateNow.activeMode.name.lowercase()}（${screenStateNow.streamMode.label}）。")
                    } else {
                        append("屏幕能力可用：screen / ui 查看画面与 UI 树；tap / swipe / long_press / key / input_text 操作屏幕，首次调用会向用户发起权限确认。")
                    }
                },
            )
        }
        val reason = s.error ?: s.message ?: "尚未配对或未开启无线调试"
        return ToolOutcome("状态：未连接\n说明：$reason\n$guidance")
    }

    private suspend fun deviceInfoOutcome(): ToolOutcome {
        if (_state.value.connected) {
            refreshInfo()
        } else {
            refreshStatus(silent = false)
            if (!_state.value.connected) awaitAutoReconnectBriefly()
        }
        val s = _state.value
        if (s.environmentReady == false) {
            return ToolOutcome(
                "设备控制暂不可用：${environmentProblemMessage()}。请让用户打开「设置 → 设备控制」点击升级 / 安装 Linux 环境后再试。",
                false,
            )
        }
        val info = s.device
        if (s.connected && info != null) {
            return ToolOutcome(
                "连接状态：已连接\n" + info.render() + "\n\n" +
                    "数据来源：QEMU 虚拟机内 adb 通过宿主回环中继读取本机设备属性（只读）。",
            )
        }
        val reason = s.error ?: s.message ?: if (s.paired) "正在自动重连已配对设备" else "尚未配对或未开启无线调试"
        val next = if (s.paired && s.enabled) {
            "已保存配对授权，应用会自动发现并重连；请确认系统「无线调试」已开启，无需重新配对。"
        } else {
            "请让用户打开「设置 → 设备控制」完成本机无线调试配对。"
        }
        return ToolOutcome("未连接，无法读取设备信息。\n说明：$reason\n$next", false)
    }

    // ---- 屏幕画面流 ----

    private suspend fun screenTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val framesWanted = (optIntArg(args, "frames") ?: 1).coerceIn(1, 4)
        val intervalMs = (optIntArg(args, "interval_ms") ?: 350).coerceIn(150, 1500)
        val collected = ArrayList<CapturedFrame>(framesWanted)
        var note: String
        when {
            framesWanted > 1 && grant.streamMode.supportsOnDemandBurst -> {
                note = "实时短序列（${grant.streamMode.label}，帧间隔 ${intervalMs} ms）"
                var failure: String? = null
                for (i in 0 until framesWanted) {
                    if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束，本次看屏取消。", true)
                    when (val r = grabFrame(grant)) {
                        is FrameResult.Error -> {
                            failure = r.message
                            break
                        }
                        is FrameResult.Ok -> collected += r.frame
                    }
                    if (i < framesWanted - 1) delay(intervalMs.toLong())
                }
                if (failure != null) {
                    if (collected.isEmpty()) return ToolOutcome(failure, true)
                    note += "；第 ${collected.size + 1} 帧抓取失败（$failure），仅返回前 ${collected.size} 帧"
                }
            }
            framesWanted > 1 -> {
                val cached = cachedFrames(grant, framesWanted)
                if (cached.isNotEmpty()) {
                    collected += cached
                    note = "常驻低频模式返回最近 ${cached.size} 帧缓存（非实时短序列；需要实时连续帧请在下次授权时选择「混合采样」）"
                } else {
                    when (val r = grabFrame(grant)) {
                        is FrameResult.Error -> return ToolOutcome(r.message, true)
                        is FrameResult.Ok -> {
                            collected += r.frame
                            note = "常驻低频模式暂无缓存帧，已实时抓取 1 帧"
                        }
                    }
                }
            }
            else -> {
                val cached = if (grant.streamMode.usesBackgroundSampling) freshCachedFrame(grant, 2_000L) else null
                if (cached != null) {
                    collected += cached
                    val age = (System.currentTimeMillis() - cached.timestampMs).coerceAtLeast(0L)
                    note = "常驻低频最新缓存帧（约 $age ms 前采样）"
                } else {
                    when (val r = grabFrame(grant)) {
                        is FrameResult.Error -> return ToolOutcome(r.message, true)
                        is FrameResult.Ok -> {
                            collected += r.frame
                            note = "实时抓帧"
                        }
                    }
                }
            }
        }
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束，本次截图已作废。", true)
        if (collected.isEmpty()) return ToolOutcome("未获取到屏幕画面，请稍后重试。", true)
        val first = collected.first()
        val sb = StringBuilder()
        sb.append("屏幕分辨率：${first.sourceWidth}x${first.sourceHeight}（屏幕像素）；本次返回 ${collected.size} 帧，$note。\n")
        val clock = java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        collected.forEachIndexed { index, frame ->
            val m = frame.media
            val formula = m.mapping?.formula() ?: "source_x = x, source_y = y"
            sb.append("帧 ${index + 1}：图片 ${m.width}x${m.height}，拍摄于 ${clock.format(java.util.Date(frame.timestampMs))}；坐标换算：$formula\n")
        }
        sb.append("用法：tap / swipe / long_press 直接传屏幕像素坐标；若根据图片像素估算位置，请按上面的公式换算。")
        sb.append("若画面全黑，目标应用可能启用了 FLAG_SECURE 禁止截屏；若界面在动，可传 frames=2~4 与 interval_ms 观察变化。")
        return ToolOutcome(sb.toString(), media = collected.map { it.media })
    }

    private suspend fun uiTool(grant: ScreenGrant): ToolOutcome {
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束，请重新发起请求。", true)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        val r = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.uiDumpCommand(s), 15_000)
        val xml = AdbProtocol.extractUiXml(r.output)
        if (r.exitCode != 0 || xml == null) {
            val detail = cleanOutput(r.output).take(220).ifBlank { "uiautomator 未返回界面树（退出码 ${r.exitCode}）" }
            return ToolOutcome(
                "获取 UI 树失败：$detail\n可能原因：目标应用禁止 uiautomator dump、界面正在持续动画，或系统限制；可稍后重试，或改用 action=screen 截图查看画面。",
                true,
            )
        }
        val snapshot = UiHierarchyParser.parse(xml)
        if (snapshot == null || snapshot.nodes.isEmpty()) {
            return ToolOutcome("UI 树为空：当前界面没有可读取的节点；可改用 action=screen 截图查看画面。", true)
        }
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束，本次 UI 树已作废。", true)
        synchronized(screenLock) {
            if (screenGrant?.conversationId == grant.conversationId) {
                uiSnapshot = snapshot
                uiSnapshotConversationId = grant.conversationId
            }
        }
        val size = screenSize(grant)?.let { "${it.first}x${it.second}" } ?: "未知"
        val sb = StringBuilder()
        sb.append("屏幕分辨率：$size（屏幕像素）。下面 bounds 即屏幕像素坐标；操作类动作可传 node 编号。\n")
        sb.append(UiHierarchyParser.format(snapshot))
        return ToolOutcome(sb.toString())
    }

    // ---- 屏幕操作 ----

    private suspend fun tapTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val point = when (val p = resolveTouchPoint(args, grant.conversationId)) {
            is PointResult.Error -> return ToolOutcome(p.message, true)
            is PointResult.Ok -> p
        }
        validatePoint(point.x, point.y, grant)?.let { return ToolOutcome(it, true) }
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        return runControlCommand(grant, AdbProtocol.tapCommand(s, point.x, point.y), "已点击${point.label}")
    }

    private suspend fun swipeTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val x1 = optIntArg(args, "x1")
        val y1 = optIntArg(args, "y1")
        val x2 = optIntArg(args, "x2")
        val y2 = optIntArg(args, "y2")
        if (x1 == null || y1 == null || x2 == null || y2 == null) {
            return ToolOutcome("swipe 需要起点与终点坐标：x1, y1, x2, y2（屏幕像素）。", true)
        }
        val duration = optIntArg(args, "duration_ms") ?: 300
        if (duration !in 50..5000) return ToolOutcome("滑动时长 duration_ms 必须在 50..5000 毫秒之间。", true)
        validatePoint(x1, y1, grant)?.let { return ToolOutcome(it, true) }
        validatePoint(x2, y2, grant)?.let { return ToolOutcome(it, true) }
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        return runControlCommand(
            grant,
            AdbProtocol.swipeCommand(s, x1, y1, x2, y2, duration),
            "已从 ($x1, $y1) 滑动到 ($x2, $y2)，时长 ${duration}ms",
        )
    }

    private suspend fun longPressTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val point = when (val p = resolveTouchPoint(args, grant.conversationId)) {
            is PointResult.Error -> return ToolOutcome(p.message, true)
            is PointResult.Ok -> p
        }
        validatePoint(point.x, point.y, grant)?.let { return ToolOutcome(it, true) }
        val duration = optIntArg(args, "duration_ms") ?: 700
        if (duration !in 300..3000) return ToolOutcome("长按时长 duration_ms 必须在 300..3000 毫秒之间。", true)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        return runControlCommand(
            grant,
            AdbProtocol.longPressCommand(s, point.x, point.y, duration),
            "已长按${point.label}，时长 ${duration}ms",
        )
    }

    private suspend fun keyTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val rawKey = args.optString("key", "").trim().lowercase(Locale.ROOT)
        val code = DeviceActionPolicy.parseKey(rawKey)
            ?: return ToolOutcome(
                "未知按键「$rawKey」。可用按键：${DeviceActionPolicy.KEY_CODES.keys.sorted().joinToString(" / ")}。",
                true,
            )
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        return runControlCommand(grant, AdbProtocol.keyEventCommand(s, code), "已按键 $rawKey")
    }

    private suspend fun inputTextTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val rawText = if (args.isNull("text")) "" else args.optString("text", "")
        val replace = optBoolArg(args, "replace") || optBoolArg(args, "clear")
        val actionLabel = args.optString("editor_action", "").trim().lowercase(Locale.ROOT)
        val editorAction = if (actionLabel.isEmpty()) {
            null
        } else {
            DeviceActionPolicy.parseEditorAction(actionLabel)
                ?: return ToolOutcome(
                    "不支持的 editor_action「$actionLabel」。可用：${DeviceActionPolicy.IME_EDITOR_ACTIONS.keys.sorted().joinToString(" / ")}。",
                    true,
                )
        }
        if (rawText.isEmpty() && !replace && editorAction == null) {
            return ToolOutcome("缺少 text：请提供要输入的文本（或设置 replace=true 清空输入框，或提供 editor_action）。", true)
        }
        if (rawText.length > ScreenTextInput.MAX_TEXT_CHARS) {
            return ToolOutcome("文本过长（${rawText.length} 字符），最多支持 ${ScreenTextInput.MAX_TEXT_CHARS} 字符；请分段输入。", true)
        }
        val requestedMethod = args.optString("method", "auto").trim().lowercase(Locale.ROOT).ifEmpty { "auto" }
        if (requestedMethod !in setOf("auto", "direct", "ime")) {
            return ToolOutcome("不支持的 method「$requestedMethod」。可用：auto（自动选择）/ direct（不切换输入法，仅 ASCII）/ ime（内置输入法，支持中文等任意文本与覆盖/编辑器动作）。", true)
        }
        val method = ScreenTextInput.resolveMethod(requestedMethod, rawText, replace, editorAction)
            ?: return ToolOutcome(
                "当前输入无法使用 method=direct：直接输入仅支持可打印 ASCII、不能包含 %s，且不支持 replace 或 editor_action。请改用 method=ime 或 method=auto。",
                true,
            )
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        var prefix = ""
        val node = optIntArg(args, "node")
        if (node != null) {
            val p = when (val r = resolveTouchPoint(JSONObject().put("node", node), grant.conversationId)) {
                is PointResult.Error -> return ToolOutcome(r.message, true)
                is PointResult.Ok -> r
            }
            validatePoint(p.x, p.y, grant)?.let { return ToolOutcome(it, true) }
            val tapResult = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.tapCommand(s, p.x, p.y), 12_000)
            val tapOut = cleanOutput(tapResult.output)
            if (commandFailed(tapResult.exitCode, tapOut)) {
                return ToolOutcome("点击输入框${p.label}失败：${tapOut.ifBlank { "退出码 ${tapResult.exitCode}" }}", true)
            }
            invalidateUiSnapshot(grant.conversationId)
            prefix = "已先点击输入框${p.label}聚焦；"
            delay(180)
        }
        val result = if (method == "direct") {
            val r = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.inputTextCommand(s, rawText), 12_000)
            val out = cleanOutput(r.output)
            if (commandFailed(r.exitCode, out)) {
                ToolOutcome("直接输入失败：${out.ifBlank { "退出码 ${r.exitCode}" }}。可改用 method=ime 输入任意文本。", true)
            } else {
                invalidateUiSnapshot(grant.conversationId)
                ToolOutcome("${prefix}已通过 ADB 直接输入 ${rawText.length} 个字符。\n界面内容可能已变化；如需继续按 node 操作，请重新调用 action=ui。")
            }
        } else {
            imeInput(grant, rawText, replace, editorAction, prefix)
        }
        return result
    }

    private suspend fun imeInput(
        grant: ScreenGrant,
        text: String,
        replace: Boolean,
        editorAction: Int?,
        prefix: String,
    ): ToolOutcome {
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        val currentIme = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.currentImeCommand(s), 8_000)
        val original = AdbProtocol.parseCurrentIme(currentIme.output)
        var saved = original?.takeIf { !AdbProtocol.isWizardImeComponent(it) }
        if (saved == null) {
            val list = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeListCommand(s), 8_000)
            saved = AdbProtocol.parseImeList(list.output).firstOrNull { !AdbProtocol.isWizardImeComponent(it) }
        }
        val token = WizardImeBridge.issueToken()
        synchronized(screenLock) {
            imeSessionActive = true
            imeConversationId = grant.conversationId
            savedImeComponent = saved
            syncScreenStateLocked()
        }
        try {
            val enable = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeEnableCommand(s), 10_000)
            val enableOut = cleanOutput(enable.output)
            if (enable.exitCode != 0 || enableOut.contains("Unknown input method", true) || enableOut.contains("not found", true)) {
                return ToolOutcome("启用内置输入法失败：${enableOut.ifBlank { "退出码 ${enable.exitCode}" }}", true)
            }
            val set = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeSetCommand(s), 10_000)
            val setOut = cleanOutput(set.output)
            if (set.exitCode != 0 || setOut.contains("Unknown input method", true) || setOut.contains("not found", true)) {
                return ToolOutcome("切换内置输入法失败：${setOut.ifBlank { "退出码 ${set.exitCode}" }}", true)
            }
            // 等系统绑定输入法服务
            delay(240)
            val command = AdbProtocol.imeInputBroadcastCommand(s, token, ScreenTextInput.base64(text), editorAction, replace)
            var broadcast = runAdbIn(grant.workspaceId, grant.conversationId, command, 12_000)
            var ok = broadcast.exitCode == 0 && AdbProtocol.parseBroadcastResult(broadcast.output)
            if (!ok) {
                // 输入框焦点刚建立时偶发连接未就绪，短暂等待后重试一次
                delay(300)
                broadcast = runAdbIn(grant.workspaceId, grant.conversationId, command, 12_000)
                ok = broadcast.exitCode == 0 && AdbProtocol.parseBroadcastResult(broadcast.output)
            }
            if (!ok) {
                val bridgeMsg = WizardImeBridge.lastResultMessage().takeIf { it.isNotBlank() && it != "ok" }
                val detail = bridgeMsg ?: cleanOutput(broadcast.output).take(200).ifBlank { "输入广播未返回成功结果" }
                return ToolOutcome("输入法输入失败：$detail。请确认目标输入框已聚焦（可先 tap 输入框或传 node），再重试。", true)
            }
            invalidateUiSnapshot(grant.conversationId)
            val suffix = buildString {
                if (replace) append("（覆盖原内容）")
                if (editorAction != null) append("并执行编辑器动作")
            }
            return ToolOutcome("${prefix}已通过内置输入法输入 ${text.length} 个字符$suffix。\n界面内容可能已变化；如需继续按 node 操作，请重新调用 action=ui。")
        } finally {
            withContext(NonCancellable) {
                if (saved != null) {
                    runCatching {
                        runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeSetCommand(s, saved), 8_000)
                    }
                }
                WizardImeBridge.clearToken()
                savedImeComponent = null
                synchronized(screenLock) {
                    if (imeConversationId == grant.conversationId) {
                        imeSessionActive = false
                        imeConversationId = null
                    }
                    syncScreenStateLocked()
                }
            }
        }
    }

    private suspend fun runControlCommand(grant: ScreenGrant, command: String, successText: String): ToolOutcome {
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束，未执行操作。", true)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        val r = runAdbIn(grant.workspaceId, grant.conversationId, command, 12_000)
        val out = cleanOutput(r.output)
        if (commandFailed(r.exitCode, out)) {
            return ToolOutcome("操作失败：${out.ifBlank { "退出码 ${r.exitCode}" }}", true)
        }
        invalidateUiSnapshot(grant.conversationId)
        return ToolOutcome(
            buildString {
                append(successText).append("。\n")
                if (out.isNotBlank()) append("设备输出：").append(out).append('\n')
                append("界面可能已变化；如需继续按 node 操作，请重新调用 action=ui 获取最新 UI 树；如需确认效果，请调用 action=screen。")
            },
        )
    }

    private fun commandFailed(exitCode: Int, output: String): Boolean =
        exitCode != 0 || output.contains("Error:", true) || output.contains("Exception", true) ||
            output.contains("SecurityException", true)

    private fun resolveTouchPoint(args: JSONObject, conversationId: String): PointResult {
        val node = optIntArg(args, "node")
        if (node != null) {
            val n = synchronized(screenLock) {
                if (uiSnapshotConversationId == conversationId) {
                    uiSnapshot?.nodes?.firstOrNull { it.index == node }
                } else {
                    null
                }
            } ?: return PointResult.Error("没有找到节点编号 [$node]（或 UI 树已失效）。请先调用 action=ui 重新获取 UI 树，再传 node。")
            val snippet = n.text.ifBlank { n.contentDesc }.take(16).replace("\n", " ")
            return PointResult.Ok(
                n.bounds.centerX,
                n.bounds.centerY,
                "节点 [$node]（${n.simpleClass}${if (snippet.isNotBlank()) " \"$snippet\"" else ""}）中心 (${n.bounds.centerX}, ${n.bounds.centerY})",
            )
        }
        val x = optIntArg(args, "x")
        val y = optIntArg(args, "y")
        if (x == null || y == null) {
            return PointResult.Error("缺少坐标：请传 x 与 y（屏幕像素），或先调用 action=ui 后传 node 编号。")
        }
        return PointResult.Ok(x, y, " ($x, $y)")
    }

    private fun validatePoint(x: Int, y: Int, grant: ScreenGrant): String? {
        if (x < 0 || y < 0) return "坐标不能为负数：($x, $y)。"
        val size = screenSize(grant)
        if (size != null && (x >= size.first || y >= size.second)) {
            return "坐标 ($x, $y) 超出屏幕范围 ${size.first}x${size.second}；请使用屏幕像素坐标（不是缩放后的图片像素坐标）。"
        }
        return null
    }

    private fun screenSize(grant: ScreenGrant): Pair<Int, Int>? {
        DeviceActionPolicy.parseResolution(_state.value.device?.resolution)?.let { return it }
        synchronized(frameCacheLock) {
            if (recentFramesConversationId == grant.conversationId) {
                recentFrames.lastOrNull()?.let { return it.sourceWidth to it.sourceHeight }
            }
        }
        return null
    }

    private fun invalidateUiSnapshot(conversationId: String) {
        synchronized(screenLock) {
            if (uiSnapshotConversationId == conversationId) {
                uiSnapshot = null
                uiSnapshotConversationId = null
            }
        }
    }

    // ---- 截图抓帧、缓存与后台采样 ----

    private suspend fun grabFrame(grant: ScreenGrant): FrameResult {
        if (!isGrantActive(grant)) return FrameResult.Error("屏幕授权已结束，请重新发起请求。")
        return frameMutex.withLock {
            if (!isGrantActive(grant)) return@withLock FrameResult.Error("屏幕授权已结束，请重新发起请求。")
            val result = captureFrameLocked(grant)
            if (result is FrameResult.Ok) {
                if (!isGrantActive(grant)) return@withLock FrameResult.Error("屏幕授权已结束，本次截图已作废。")
                rememberFrame(grant, result.frame)
            }
            result
        }
    }

    private suspend fun captureFrameLocked(grant: ScreenGrant): FrameResult = withContext(Dispatchers.IO) {
        val s = _state.value
        val activeSerial = serial
        if (!s.enabled || !s.connected || activeSerial == null) {
            return@withContext FrameResult.Error("设备连接已断开，请重新连接后再试。")
        }
        val seq = frameSeq.incrementAndGet()
        val relative = ".wizard-cache/adb-screen/frame_$seq.png"
        val guestPath = "/root/$relative"
        val hostFile = File(runtime.workDir(grant.workspaceId), relative)
        hostFile.parentFile?.mkdirs()
        val r = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.screenCaptureCommand(activeSerial, guestPath), 15_000)
        val status = AdbProtocol.parseScreenCaptureOutput(r.output)
        val out = cleanOutput(r.output)
        try {
            if (r.exitCode != 0 || (status.exitCode != null && status.exitCode != 0)) {
                val detail = status.error.ifBlank { out.ifBlank { "退出码 ${status.exitCode ?: r.exitCode}" } }
                return@withContext FrameResult.Error("截屏失败：$detail")
            }
            if (!hostFile.isFile && status.bytes > 0) {
                // 9p 写入回执可能有极短延迟
                delay(60)
            }
            if (!hostFile.isFile) {
                return@withContext FrameResult.Error("截屏命令已执行，但工作区没有生成截图文件（工作区挂载可能异常）")
            }
            if (!isPngFile(hostFile)) {
                val hint = status.error.ifBlank { out.take(180) }.ifBlank { "写入 ${hostFile.length()} 字节，不是 PNG 图像" }
                return@withContext FrameResult.Error("截屏失败：未获得有效 PNG 图像（$hint）")
            }
            val encoded = encoder.encodeStoredFile(hostFile, "adb_screen_${grant.conversationId}_$seq", "screen_$seq.png", MediaTier.ORIGINAL)
                ?: return@withContext FrameResult.Error("截图文件无法解码为有效图像")
            val media = encoded.copy(ephemeralKey = "adb-screen:${grant.conversationId}")
            val sourceWidth = encoded.mapping?.sourceWidth ?: encoded.width
            val sourceHeight = encoded.mapping?.sourceHeight ?: encoded.height
            FrameResult.Ok(CapturedFrame(media, System.currentTimeMillis(), sourceWidth, sourceHeight))
        } finally {
            runCatching { hostFile.delete() }
        }
    }

    private fun isPngFile(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val header = ByteArray(8)
            input.read(header) == 8 && AdbProtocol.isPng(header)
        }
    }.getOrDefault(false)

    private fun rememberFrame(grant: ScreenGrant, frame: CapturedFrame) {
        synchronized(frameCacheLock) {
            if (recentFramesConversationId != grant.conversationId) {
                recentFrames.clear()
                recentFramesConversationId = grant.conversationId
            }
            recentFrames.addLast(frame)
            while (recentFrames.size > MAX_RECENT_FRAMES) recentFrames.removeFirst()
        }
        _screenState.update {
            it.copy(
                lastFrameAtMs = frame.timestampMs,
                frameCount = it.frameCount + 1,
                lastError = null,
            )
        }
    }

    private fun cachedFrames(grant: ScreenGrant, max: Int): List<CapturedFrame> {
        synchronized(frameCacheLock) {
            if (recentFramesConversationId != grant.conversationId || recentFrames.isEmpty()) return emptyList()
            val count = minOf(max, recentFrames.size)
            return recentFrames.subList(recentFrames.size - count, recentFrames.size).toList()
        }
    }

    private fun freshCachedFrame(grant: ScreenGrant, maxAgeMs: Long): CapturedFrame? {
        synchronized(frameCacheLock) {
            if (recentFramesConversationId != grant.conversationId) return null
            val last = recentFrames.lastOrNull() ?: return null
            val age = System.currentTimeMillis() - last.timestampMs
            return if (age in 0..maxAgeMs) last else null
        }
    }

    private fun clearFrameCache() {
        synchronized(frameCacheLock) {
            recentFrames.clear()
            recentFramesConversationId = null
        }
    }

    private fun startBackgroundSampling(grant: ScreenGrant) {
        backgroundJob?.cancel()
        backgroundJob = scope.launch {
            while (isActive) {
                val stillActive = synchronized(screenLock) {
                    val g = screenGrant
                    g != null && g.conversationId == grant.conversationId &&
                        g.workspaceId == grant.workspaceId && g.streamMode == grant.streamMode
                }
                val snap = _state.value
                if (!stillActive || !snap.enabled || !snap.connected) break
                val result = grabFrame(grant)
                if (result is FrameResult.Error) {
                    if (result.message.startsWith("屏幕授权已结束") || result.message.startsWith("设备连接已断开")) break
                    if (_state.value.enabled && _state.value.connected) {
                        _screenState.update { it.copy(lastError = result.message.take(160)) }
                    }
                }
                delay(BACKGROUND_SAMPLE_INTERVAL_MS)
            }
        }
    }

    private fun stopBackgroundSampling() {
        backgroundJob?.cancel()
        backgroundJob = null
    }

    private fun optIntArg(args: JSONObject, key: String): Int? {
        if (!args.has(key) || args.isNull(key)) return null
        return when (val raw = args.opt(key)) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    private fun optBoolArg(args: JSONObject, key: String): Boolean {
        if (!args.has(key) || args.isNull(key)) return false
        return when (val raw = args.opt(key)) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw.trim().equals("true", ignoreCase = true) || raw.trim() == "1"
            else -> false
        }
    }

    private suspend fun runAdbIn(
        workspaceId: String,
        conversationId: String,
        command: String,
        timeoutMs: Long,
    ): com.wizard.wmb.linux.RunResult = withContext(WorkspaceContext(workspaceId, conversationId)) {
        runAdb(command, timeoutMs)
    }

    private suspend fun runAdb(command: String, timeoutMs: Long): com.wizard.wmb.linux.RunResult {
        return try {
            runtime.run(command, timeoutMs)
        } catch (e: Exception) {
            com.wizard.wmb.linux.RunResult("执行 adb 命令失败：${e.message ?: "未知错误"}", 126)
        }
    }

    private fun cleanOutput(raw: String): String {
        return raw.lineSequence()
            .map { it.trimEnd() }
            .filter { line ->
                val t = line.trim()
                t.isNotEmpty() && !t.startsWith("* daemon") && !t.startsWith("adb server version") &&
                    !t.startsWith("* daemon not running")
            }
            .joinToString("\n")
            .trim()
            .take(800)
    }

    private fun closeRelay() {
        val old = relay
        relay = null
        runCatching { old?.close() }
    }

    private fun isActive(gen: Long): Boolean = _state.value.enabled && generation == gen

    private fun finishAction() {
        _state.update { it.copy(busy = false, action = null) }
        updateDiscovery()
        if (autoReconnectWanted()) {
            scheduleAutoReconnect()
            wakeAutoReconnect()
        }
    }

    companion object {
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PAIRED = "paired"
        private const val SCREEN_ACCESS_TIMEOUT_MS = 10 * 60 * 1000L
        private const val BACKGROUND_SAMPLE_INTERVAL_MS = 1_000L
        private const val MAX_RECENT_FRAMES = 4

        @Volatile
        private var instance: AdbDeviceManager? = null

        /** 通知栏接收器入口：读取配对码并交给当前进程内的管理器。 */
        internal fun submitCodeFromNotification(raw: String?) {
            instance?.submitPairCodeFromNotification(raw)
        }

        /** 通知栏「停止屏幕会话」入口。 */
        internal fun stopScreenFromNotification() {
            instance?.revokeScreenAccess("用户从通知栏停止了屏幕会话")
        }
    }
}
