package com.wizard.wmb.linux.adb

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.multimodal.AndroidImageEncoder
import com.wizard.wmb.core.agent.multimodal.EncodedMedia
import com.wizard.wmb.core.agent.multimodal.MediaTier
import com.wizard.wmb.core.overlay.ChatOverlayGate
import com.wizard.wmb.core.overlay.ChatOverlayIsolation
import com.wizard.wmb.core.overlay.NoOpChatOverlayGate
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
import com.wizard.wmb.util.Base64Codec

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
    private val clipboardManager: ClipboardManager?
        get() = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    /** 仅保存最近一次由 clipboard 工具写入内容的长度/行数/哈希，用于粘贴后验证；不保存正文。 */
    @Volatile
    private var lastClipboardMeta: ClipboardCopyMeta? = null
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

    /** 每一轮 NSD 发现会话的编号；用于识别跨会话遗留的旧调试端点。 */
    @Volatile
    private var discoveryEpoch: Long = 1L

    /** 当前 connectEndpoint 所属的发现会话编号；0 表示没有可信端点。 */
    @Volatile
    private var connectEndpointEpoch: Long = 0L

    /** 重新发现期间的闸门：避免 finishAction 立刻重启发现导致旧端口再次被解析。 */
    @Volatile
    private var discoveryRefreshPending: Boolean = false
    private var discoveryRefreshJob: Job? = null

    // ---- 屏幕查看 / 操作会话（三档范围：本轮对话 / 对话页面 / 本工作区；全部仅存内存） ----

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
    /** 每个对话当前有效轮次的令牌；轮次结束后移除，避免上一轮迟到的回调影响新一轮。 */
    private val activeTurns = HashMap<String, String>()
    /** 最近一次轮次结束清理屏幕采样图像的时间戳；新一轮开始或授权撤销时清零。 */
    private var turnClearedAtMs: Long = 0L
    private var uiSnapshot: UiSnapshot? = null
    private var uiSnapshotConversationId: String? = null
    private val recentFrames = ArrayDeque<CapturedFrame>()
    private var recentFramesConversationId: String? = null

    @Volatile
    private var backgroundJob: Job? = null

    /** 对话悬浮小窗隔离 gate：默认直通实现，由 ChatOverlayController 在进程内注入。 */
    @Volatile
    var overlayGate: ChatOverlayGate = NoOpChatOverlayGate

    /** 悬浮小窗不可用时向屏幕会话通知提供的降级进度行（null 表示清除）。 */
    @Volatile
    private var screenLiveLine: String? = null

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
        val scope: ScreenGrantScope = ScreenGrantScope.TURN,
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
        refreshDiscovery()
    }

    /**
     * 停止当前 NSD 发现，丢弃旧会话端点，稍等系统服务重新广播后再开始发现。
     * 期间 updateDiscovery() 不重启，避免自动重连立刻复用过期端口。
     */
    private fun refreshDiscovery(delayMs: Long = 350L) {
        discoveryRefreshPending = true
        discoveryEpoch += 1L
        connectEndpointEpoch = 0L
        _state.update { it.copy(connectEndpoint = null) }
        discovery.stop()
        discoveryRefreshJob?.cancel()
        discoveryRefreshJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            discoveryRefreshPending = false
            updateDiscovery()
            if (autoReconnectWanted()) scheduleAutoReconnect()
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
        // 重新发现期间忽略旧会话残留的 connect 回调，只接受新一轮 start 后的解析结果。
        val acceptConnect = !discoveryRefreshPending
        connectEndpointEpoch = if (connect != null && acceptConnect) discoveryEpoch else 0L
        _state.update {
            it.copy(
                pairingEndpoint = pairing,
                connectEndpoint = if (acceptConnect) connect else null,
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
        if (discoveryRefreshPending) return
        if (shouldKeepDiscovery()) discovery.start() else discovery.stop()
    }

    /** 端点是否属于当前发现会话；旧会话/空会话的端点需要先重新发现。 */
    private fun hasFreshConnectEndpoint(endpoint: AdbEndpoint?): Boolean =
        AdbReconnectPolicy.isEndpointFresh(
            endpointPresent = endpoint != null,
            endpointEpoch = connectEndpointEpoch,
            currentEpoch = discoveryEpoch,
        )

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
                    // 密钥彻底缺失时 ensureAuthKeyLocked 已把 paired 置 false 并给出重配提示；
                    // 若只是备份恢复临时失败则保留配对状态，等待退避后重试。
                    return@withLock if (_state.value.paired) AutoReconnectAttempt.Wait else AutoReconnectAttempt.Stop
                }
                val endpoint = _state.value.connectEndpoint
                if (endpoint == null) {
                    updateDiscovery()
                    return@withLock AutoReconnectAttempt.Wait
                }
                if (!hasFreshConnectEndpoint(endpoint)) {
                    // 旧会话遗留端点：先重新发现再重连，避免死循环撞过期端口。
                    refreshDiscovery()
                    return@withLock AutoReconnectAttempt.Wait
                }
                connectTargetLocked(nsdTarget(endpoint))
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
                val encoded = Base64Codec.encodeToString(backupKey)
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
        // 保存失败时保持未对账状态，下次环境/重连检查会再尝试写入宿主私有备份
        authKeyReconciled = saved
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
                var connectEndpoint = _state.value.connectEndpoint?.takeIf { hasFreshConnectEndpoint(it) }
                var connectPort = manualConnectPort
                var waited = 0
                while (connectEndpoint == null && connectPort == null && waited < 12_000) {
                    delay(300)
                    waited += 300
                    if (!isActive(activeGen)) return
                    connectEndpoint = _state.value.connectEndpoint?.takeIf { hasFreshConnectEndpoint(it) }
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
                val discovered = _state.value.connectEndpoint
                if (manualConnectPort == null && discovered != null && !hasFreshConnectEndpoint(discovered)) {
                    refreshDiscovery()
                    _state.update {
                        it.copy(
                            error = "检测到调试端口来自旧会话，正在重新发现最新端口，请稍候再试。",
                            message = null,
                        )
                    }
                    return
                }
                val target = when {
                    manualConnectPort != null -> manualTarget(manualConnectPort)
                    discovered != null -> nsdTarget(discovered)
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
                    "连接 ${target.label} 失败：手机拒绝了本机保存的 ADB 密钥，配对授权可能已失效，请重新配对一次（之后重启应用会自动重连）",
                )
            } else {
                val staleRelay = AdbReconnectPolicy.isRelayUpstreamFailure(output)
                if (staleRelay) {
                    // 中继连不上上游端口（无线调试端口变化而 NSD 缓存过期）：丢弃旧端点并重新发现。
                    refreshDiscovery()
                }
                _state.update {
                    it.copy(
                        error = "连接 ${target.label} 失败：${output.ifBlank { "退出码 ${connect.exitCode}" }}" +
                            if (staleRelay) "（调试端口可能已变化，正在重新发现最新端口）" else "",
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
                            "连接 ${target.label} 失败：${output.ifBlank { entry?.state ?: "adb 未识别到设备" }}"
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

    // ---- 屏幕授权确认、轮次生命周期、撤销与状态 ----

    /**
     * 新一轮对话开始：登记轮次令牌；若授权范围可跨轮（对话页面 / 本工作区），
     * 更新轮次令牌并自动恢复后台采样（工作区范围同时绑定当前实际对话），同时清掉上一轮残留采样图。
     * 「本轮对话」授权不会跨轮继承；发现遗留的本轮授权或跨工作区授权立即撤销。
     */
    fun beginScreenTurn(workspaceId: String, conversationId: String, turnToken: String) {
        if (workspaceId.isBlank() || conversationId.isBlank() || turnToken.isBlank()) return
        var staleGrant: ScreenGrant? = null
        var resumed: ScreenGrant? = null
        synchronized(screenLock) {
            activeTurns[conversationId] = turnToken
            val g = screenGrant
            if (g != null) {
                if (g.workspaceId != workspaceId) {
                    staleGrant = g
                } else when (g.scope) {
                    ScreenGrantScope.TURN -> {
                        // 本轮授权不允许跨轮保留
                        if (g.turnToken != turnToken || g.ownerConversationId != conversationId || g.conversationId != conversationId) {
                            staleGrant = g
                        }
                    }
                    ScreenGrantScope.CONVERSATION, ScreenGrantScope.WORKSPACE -> {
                        val next = ScreenGrantPolicy.resumeGrantForTurn(g, workspaceId, conversationId, turnToken)
                        if (next != null) {
                            screenGrant = next
                            resumed = next
                        } else if (g.conversationId == conversationId || g.ownerConversationId == conversationId) {
                            staleGrant = g
                        }
                    }
                }
            }
        }
        if (staleGrant != null) {
            revokeScreenInternal(null, "切换工作区或授权已过期，屏幕会话已结束；可重新发起权限申请")
        }
        val activeGrant = resumed
        if (activeGrant != null) {
            clearFrameCache()
            cleanupScreenTempFiles(activeGrant.workspaceId)
            synchronized(screenLock) {
                if (screenGrant == activeGrant) {
                    uiSnapshot = null
                    uiSnapshotConversationId = null
                    turnClearedAtMs = 0L
                    syncScreenStateLocked { cur ->
                        cur.copy(lastFrameAtMs = 0L, frameCount = 0, lastError = null)
                    }
                }
            }
            resumeBackgroundSampling(activeGrant)
        }
    }

    /**
     * 一轮对话结束（正常完成、停止、失败、取消或离开页面）统一收尾：
     * - 取消本轮仍待确认的屏幕权限请求；
     * - 暂停/停止后台采样、清空内存帧缓存与工作区临时 PNG、清理 UI 快照和屏幕错误状态；
     * - 恢复可能仍在使用的内置输入法；
     * - 本轮范围授权立即撤销并取消通知；对话页面/工作区范围保留授权但进入等待下一轮状态并更新通知。
     */
    fun endScreenTurn(
        workspaceId: String,
        conversationId: String,
        turnToken: String,
        reason: String = "本轮对话结束",
    ) {
        var pendingToCancel: PendingScreenAccess? = null
        var cleanupNeeded = false
        var shouldRevokeTurn = false
        var shouldPausePersistent = false
        var hadIme = false
        var savedIme: String? = null
        var imeConv: String? = null
        var imeWs: String? = null
        synchronized(screenLock) {
            val registered = activeTurns[conversationId]
            if (registered != null && turnToken.isNotBlank() && registered != turnToken) {
                // 上一轮迟到的收尾不能影响正在进行的新一轮
                return
            }
            if (registered != null) activeTurns.remove(conversationId)
            val p = pendingScreen
            if (p != null && p.request.conversationId == conversationId && p.workspaceId == workspaceId) {
                pendingToCancel = p
                pendingScreen = null
            }
            val g = screenGrant
            when (ScreenGrantPolicy.turnEndAction(g, workspaceId, conversationId)) {
                ScreenTurnEndAction.REVOKE -> {
                    cleanupNeeded = true
                    shouldRevokeTurn = true
                    screenGrant = null
                    turnClearedAtMs = 0L
                    uiSnapshot = null
                    uiSnapshotConversationId = null
                }
                ScreenTurnEndAction.PAUSE -> {
                    cleanupNeeded = true
                    shouldPausePersistent = true
                    if (g != null) screenGrant = g.copy(turnToken = "")
                    turnClearedAtMs = System.currentTimeMillis()
                    uiSnapshot = null
                    uiSnapshotConversationId = null
                }
                ScreenTurnEndAction.NONE -> Unit
            }
            if (imeSessionActive && imeConversationId == conversationId) {
                hadIme = true
                savedIme = savedImeComponent
                imeConv = imeConversationId
                imeWs = workspaceId
                imeSessionActive = false
                imeConversationId = null
                savedImeComponent = null
            }
            if (cleanupNeeded || pendingToCancel != null || hadIme) {
                syncScreenStateLocked { cur ->
                    if (cleanupNeeded || shouldRevokeTurn) {
                        cur.copy(lastFrameAtMs = 0L, frameCount = 0, lastError = null)
                    } else {
                        cur
                    }
                }
            }
        }
        pendingToCancel?.deferred?.complete(
            ScreenDecision(
                false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND,
                "$reason，该屏幕授权请求已取消；可重新发起权限申请。",
            ),
        )
        if (cleanupNeeded) {
            stopBackgroundSampling()
            clearFrameCache()
            cleanupScreenTempFiles(workspaceId)
            screenLiveLine = null
        }
        if (hadIme || (shouldRevokeTurn && WizardImeBridge.hasActiveToken())) {
            restoreImeAfterScreenSession(
                workspaceId = imeWs ?: workspaceId,
                conversationId = imeConv ?: conversationId,
                savedIme = savedIme,
                hadIme = hadIme,
            )
        }
        if (cleanupNeeded) {
            synchronized(screenLock) {
                // 刷新暂停后的通知/状态；撤销时 activeMode 已为 NONE，会取消通知
                syncScreenStateLocked()
            }
        }
    }

    /** 停止生成等旧入口：按当前激活轮次走统一轮次收尾，不再直接撤销持久范围授权。 */
    fun stopScreenForConversation(conversationId: String, reason: String = "停止生成，本轮屏幕采样已结束") {
        endScreenTurnForConversation(conversationId, reason)
    }

    /** 按对话结束当前轮次：尽力找到该对话的活动轮次令牌与工作区后执行统一收尾。 */
    fun endScreenTurnForConversation(conversationId: String, reason: String = "本轮对话结束") {
        var workspaceId: String? = null
        var token: String? = null
        synchronized(screenLock) {
            token = activeTurns[conversationId]
            val g = screenGrant
            workspaceId = when {
                g != null && (g.conversationId == conversationId || g.ownerConversationId == conversationId) -> g.workspaceId
                pendingScreen?.request?.conversationId == conversationId -> pendingScreen?.workspaceId
                else -> null
            }
        }
        if (token == null && workspaceId == null) return
        endScreenTurn(workspaceId ?: runtime.activeWorkspaceId, conversationId, token ?: "", reason)
    }

    /**
     * 离开/销毁对话页：先结束该页可能仍在进行的轮次，再只撤销属于该页的「对话页面」授权；
     * 工作区授权保留（仅暂停采样并更新状态），不会误撤其他对话或工作区授权。
     */
    fun closeConversationScreen(workspaceId: String, conversationId: String, reason: String = "对话页已退出，屏幕授权已撤销") {
        val token = synchronized(screenLock) { activeTurns[conversationId] }
        if (token != null) endScreenTurn(workspaceId, conversationId, token, reason)
        cancelPendingForConversation(conversationId, reason)
        val action = synchronized(screenLock) {
            ScreenGrantPolicy.conversationCloseAction(screenGrant, workspaceId, conversationId)
        }
        when (action) {
            ScreenConversationCloseAction.REVOKE -> {
                revokeScreenInternal(
                    onlyConversation = conversationId,
                    reason = reason,
                    onlyScope = ScreenGrantScope.CONVERSATION,
                    ownerConversationId = conversationId,
                )
            }
            ScreenConversationCloseAction.KEEP_WORKSPACE,
            ScreenConversationCloseAction.NONE -> {
                restoreImeAsync(workspaceId, conversationId, reason)
            }
        }
    }

    /** 切换工作区：屏幕授权仅存内存且绑定工作区，切换即失效并清理干净。 */
    fun onWorkspaceSwitched(reason: String = "切换工作区，屏幕会话已失效") {
        revokeScreenInternal(null, reason)
    }

    private fun cancelPendingForConversation(conversationId: String, reason: String) {
        var pending: PendingScreenAccess? = null
        synchronized(screenLock) {
            val p = pendingScreen
            if (p != null && p.request.conversationId == conversationId) {
                pending = p
                pendingScreen = null
                syncScreenStateLocked()
            }
        }
        pending?.deferred?.complete(
            ScreenDecision(
                false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND,
                "$reason，该屏幕授权请求已取消；可重新发起权限申请。",
            ),
        )
    }

    /**
     * 用户在确认弹窗/设备控制页上做出选择。返回 false 表示该请求已失效（例如已超时、已被拒绝或设备已断开）。
     * 允许时按用户选择的权限档、采样方式与生效范围立即生效；确认前不会抓帧、开启输入法、启动采样或发通知。
     * 允许「仅查看」只会授予查看权限，不会自动升级为可操作。
     */
    fun respondScreenAccess(
        requestId: Long,
        allow: Boolean,
        mode: ScreenAccessMode,
        streamMode: ScreenStreamMode,
        scope: ScreenGrantScope? = null,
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
                val activeToken = activeTurns[p.request.conversationId]?.takeIf { it.isNotBlank() }
                    ?: p.request.turnToken.takeIf { it.isNotBlank() }.orEmpty()
                val g = ScreenGrant(
                    conversationId = p.request.conversationId,
                    workspaceId = p.workspaceId,
                    mode = mode,
                    streamMode = streamMode,
                    grantedAtMs = System.currentTimeMillis(),
                    scope = ScreenGrantPolicy.resolveScope(p.request, scope),
                    ownerConversationId = p.request.conversationId,
                    turnToken = activeToken,
                )
                screenGrant = g
                newGrant = g
                turnClearedAtMs = 0L
                if (previous == null || previous.conversationId != g.conversationId ||
                    previous.workspaceId != g.workspaceId || previous.scope != g.scope
                ) {
                    uiSnapshot = null
                    uiSnapshotConversationId = null
                }
                syncScreenStateLocked { cur ->
                    if (previous == null || previous.conversationId != g.conversationId || previous.workspaceId != g.workspaceId) {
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
        val action = pending?.request?.action ?: "屏幕动作"
        if (granted != null) {
            pending?.deferred?.complete(ScreenDecision(true, granted.mode, granted.streamMode, scope = granted.scope))
            val prev = oldGrant
            if (prev == null || prev.conversationId != granted.conversationId || prev.workspaceId != granted.workspaceId) {
                clearFrameCache()
                cleanupScreenTempFiles(granted.workspaceId)
            }
            if (prev != null && (prev.conversationId != granted.conversationId || prev.workspaceId != granted.workspaceId) &&
                (imeSessionActive || WizardImeBridge.hasActiveToken())
            ) {
                restoreImeAsync(prev.workspaceId, prev.conversationId, "屏幕会话切换")
            }
            stopBackgroundSampling()
            if (granted.streamMode.usesBackgroundSampling && isGrantActive(granted)) {
                startBackgroundSampling(granted)
            }
        } else {
            val reason = if (allow) {
                "设备控制未开启或当前无法授予屏幕权限，未执行 $action；可重新发起权限申请。"
            } else {
                "用户拒绝了屏幕访问请求，未执行 $action；可重新发起权限申请。"
            }
            pending?.deferred?.complete(ScreenDecision(false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND, reason))
        }
        return true
    }

    /** 用户显式停止屏幕会话（聊天横幅、设备控制页、通知栏动作、断开连接、切换工作区等）：任意范围授权都立即失效。 */
    fun revokeScreenAccess(reason: String = "用户停止了屏幕会话") {
        revokeScreenInternal(null, reason)
    }

    /** 只撤销指定对话的屏幕授权；用于模型主动结束会话等。 */
    fun revokeScreenAccessForConversation(conversationId: String, reason: String = "屏幕会话已结束") {
        revokeScreenInternal(conversationId, reason)
    }

    /** 设备控制页降级入口：保留当前授权范围与采样方式，只把「可操作」降为「仅查看」。 */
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
        stopBackgroundSampling()
        if (isGrantActive(g) && g.streamMode.usesBackgroundSampling) startBackgroundSampling(g)
    }

    private fun revokeScreenInternal(
        onlyConversation: String?,
        reason: String,
        onlyScope: ScreenGrantScope? = null,
        ownerConversationId: String? = null,
    ): Job? {
        var pending: PendingScreenAccess? = null
        var grant: ScreenGrant? = null
        var cleanupWorkspace: String? = null
        var hadIme = false
        var savedIme: String? = null
        var imeConv: String? = null
        var imeWs: String? = null
        synchronized(screenLock) {
            val p = pendingScreen
            if (p != null && (onlyConversation == null || p.request.conversationId == onlyConversation) &&
                (ownerConversationId == null || p.request.conversationId == ownerConversationId)
            ) {
                pending = p
                pendingScreen = null
            }
            val g = screenGrant
            val matches = g != null &&
                (onlyConversation == null || g.conversationId == onlyConversation || g.ownerConversationId == onlyConversation) &&
                (onlyScope == null || g.scope == onlyScope) &&
                (ownerConversationId == null || g.ownerConversationId == ownerConversationId)
            if (matches) {
                grant = g
                cleanupWorkspace = g!!.workspaceId
                screenGrant = null
                turnClearedAtMs = 0L
                uiSnapshot = null
                uiSnapshotConversationId = null
            }
            if ((pending != null || grant != null) && imeSessionActive &&
                (onlyConversation == null || imeConversationId == onlyConversation)
            ) {
                hadIme = true
                savedIme = savedImeComponent
                imeConv = imeConversationId
                imeWs = grant?.workspaceId ?: pending?.workspaceId
                imeSessionActive = false
                imeConversationId = null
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
        pending?.deferred?.complete(
            ScreenDecision(
                false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND,
                "$reason，该屏幕授权请求已取消；可重新发起权限申请。",
            ),
        )
        if (grant != null) {
            stopBackgroundSampling()
            clearFrameCache()
            cleanupScreenTempFiles(cleanupWorkspace ?: grant!!.workspaceId)
            screenLiveLine = null
        }
        var restoreJob: Job? = null
        if (hadIme || (grant != null && WizardImeBridge.hasActiveToken())) {
            WizardImeBridge.clearToken()
            val s = savedIme
            val serialAt = _state.value.serial
            val ws = imeWs ?: grant?.workspaceId
            val conv = imeConv ?: grant?.conversationId
            if (s != null && serialAt != null && ws != null && conv != null) {
                restoreJob = scope.launch {
                    runCatching { runAdbIn(ws, conv, AdbProtocol.imeSetCommand(serialAt, s), 8_000) }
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
        if (hadIme && s != null && serialAt != null) {
            scope.launch {
                runCatching { runAdbIn(workspaceId, conversationId, AdbProtocol.imeSetCommand(serialAt, s), 8_000) }
            }
        }
    }

    private fun restoreImeAfterScreenSession(
        workspaceId: String,
        conversationId: String,
        savedIme: String?,
        hadIme: Boolean,
    ) {
        val s = savedIme
        val serialAt = _state.value.serial
        if (s != null && serialAt != null && (hadIme || WizardImeBridge.hasActiveToken())) {
            scope.launch {
                runCatching { runAdbIn(workspaceId, conversationId, AdbProtocol.imeSetCommand(serialAt, s), 8_000) }
            }
        }
        if (hadIme || WizardImeBridge.hasActiveToken()) {
            WizardImeBridge.clearToken()
        }
    }

    private fun cleanupScreenTempFiles(workspaceId: String) {
        runCatching { ScreenFrameFiles.cleanup(runtime.workDir(workspaceId)) }
            .onFailure { WizardLogger.w("AdbDevice", "清理屏幕采样临时文件失败：${it.message}", it) }
    }

    private fun resumeBackgroundSampling(grant: ScreenGrant) {
        stopBackgroundSampling()
        if (!grant.streamMode.usesBackgroundSampling) return
        val s = _state.value
        if (!s.enabled || !s.connected) return
        if (!isGrantActive(grant)) return
        startBackgroundSampling(grant)
    }

    private fun syncScreenStateLocked(transform: (AdbScreenState) -> AdbScreenState = { it }) {
        _screenState.update { cur ->
            val g = screenGrant
            val p = pendingScreen
            val activeToken = g?.let { activeTurns[it.conversationId] }
            val turnActive = g != null && g.turnToken.isNotBlank() && activeToken == g.turnToken
            val base = cur.copy(
                request = p?.request,
                activeConversationId = g?.conversationId,
                activeMode = g?.mode ?: ScreenAccessMode.NONE,
                streamMode = g?.streamMode ?: ScreenStreamMode.ON_DEMAND,
                imeActive = imeSessionActive,
                scope = g?.scope ?: ScreenGrantScope.TURN,
                ownerConversationId = g?.ownerConversationId,
                turnActive = turnActive,
                samplingPaused = g != null && !turnActive,
                turnCleared = g != null && turnClearedAtMs > 0L,
                lastTurnClearedAtMs = if (g != null) turnClearedAtMs else 0L,
            )
            transform(base)
        }
        screenNotifier.update(_screenState.value, screenLiveLine)
    }

    /** 悬浮小窗不可用时，由 ChatOverlayController 设置通知栏降级进度行；传 null 清除。 */
    fun setScreenLiveLine(line: String?) {
        val next = line?.trim()?.takeIf { it.isNotEmpty() }
        if (screenLiveLine == next) return
        screenLiveLine = next
        runCatching { screenNotifier.update(_screenState.value, screenLiveLine) }
            .onFailure { WizardLogger.w("AdbDevice", "更新屏幕会话通知进度失败：${it.message}", it) }
    }

    private fun refreshScreenState() {
        synchronized(screenLock) { syncScreenStateLocked() }
    }

    private fun isGrantActiveLocked(grant: ScreenGrant): Boolean {
        val g = screenGrant ?: return false
        if (g != grant) return false
        return g.turnToken.isNotBlank() && activeTurns[g.conversationId] == g.turnToken
    }

    private fun isGrantActive(grant: ScreenGrant): Boolean = synchronized(screenLock) {
        isGrantActiveLocked(grant)
    }

    /**
     * 确保当前对话拥有执行动作所需的屏幕权限；没有或需要从仅查看升级到可操作时，
     * 挂起工具调用并向界面发布确认请求，等待用户选择权限档、采样方式与生效范围。
     * 确认前不做任何抓帧、输入法切换、后台采样或通知。
     */
    private suspend fun ensureScreenAccess(
        action: String,
        required: ScreenAccessMode,
        conversationId: String,
        workspaceId: String,
    ): ScreenAccessOutcome {
        var workspaceSwitched = false
        var rebound: ScreenGrant? = null
        synchronized(screenLock) {
            val g = screenGrant
            val activeToken = activeTurns[conversationId]
            if (g != null && g.workspaceId != workspaceId) {
                workspaceSwitched = true
            } else if (g != null && g.scope == ScreenGrantScope.WORKSPACE &&
                !activeToken.isNullOrBlank() && (g.conversationId != conversationId || g.turnToken != activeToken)
            ) {
                val next = g.copy(conversationId = conversationId, turnToken = activeToken)
                screenGrant = next
                rebound = next
                uiSnapshot = null
                uiSnapshotConversationId = null
            }
        }
        if (workspaceSwitched) {
            revokeScreenInternal(null, "切换工作区，屏幕授权已失效")
        }
        val reboundGrant = rebound
        if (reboundGrant != null) {
            stopBackgroundSampling()
            clearFrameCache()
            cleanupScreenTempFiles(reboundGrant.workspaceId)
            synchronized(screenLock) {
                if (screenGrant == reboundGrant) {
                    turnClearedAtMs = 0L
                    syncScreenStateLocked { cur ->
                        cur.copy(lastFrameAtMs = 0L, frameCount = 0, lastError = null)
                    }
                }
            }
            resumeBackgroundSampling(reboundGrant)
        }
        val existing = synchronized(screenLock) {
            val g = screenGrant
            val token = activeTurns[conversationId]
            if (ScreenGrantPolicy.canUse(g, conversationId, workspaceId, required, token)) g else null
        }
        if (existing != null) return ScreenAccessOutcome.Granted(existing)
        val current = synchronized(screenLock) {
            val g = screenGrant
            val token = activeTurns[conversationId]
            if (g == null || g.workspaceId != workspaceId) {
                null
            } else when (g.scope) {
                ScreenGrantScope.WORKSPACE -> g
                ScreenGrantScope.CONVERSATION -> if (g.ownerConversationId == conversationId) g else null
                ScreenGrantScope.TURN -> {
                    if (g.ownerConversationId == conversationId && g.conversationId == conversationId &&
                        !token.isNullOrBlank() && g.turnToken == token
                    ) g else null
                }
            }
        }
        val activeToken = synchronized(screenLock) { activeTurns[conversationId] ?: "" }
        val request = ScreenAccessRequest(
            id = requestSeq.incrementAndGet(),
            conversationId = conversationId,
            action = action,
            requiredMode = required,
            currentMode = current?.mode ?: ScreenAccessMode.NONE,
            defaultStreamMode = current?.streamMode ?: ScreenStreamMode.ON_DEMAND,
            currentScope = current?.scope,
            defaultScope = ScreenGrantPolicy.defaultScopeFor(current),
            turnToken = activeToken,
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
            ScreenDecision(
                false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND,
                "该屏幕授权请求已被新的屏幕请求替代，请重新发起权限申请。",
            ),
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
                "等待用户确认屏幕访问授权超时，未执行 $action。若仍需查看或操作屏幕，请重新发起权限申请。",
            )
        }
        if (!decision.allow) {
            return ScreenAccessOutcome.Denied(
                decision.reason.ifBlank { "用户拒绝了屏幕访问请求，未执行 $action；可重新发起权限申请。" },
            )
        }
        val grant = synchronized(screenLock) {
            val g = screenGrant
            val token = activeTurns[conversationId]
            if (ScreenGrantPolicy.canUse(g, conversationId, workspaceId, ScreenAccessMode.NONE, token)) g else null
        } ?: return ScreenAccessOutcome.Denied(
            "屏幕授权已失效（本轮已结束、已到期或被停止），未执行 $action；请重新发起权限申请。",
        )
        if (!grant.mode.allows(required)) {
            return ScreenAccessOutcome.Denied(
                "用户只授予了「仅查看」权限（生效范围：${grant.scope.label}），动作 $action 需要「可操作」权限，因此未执行。" +
                    "你可以继续使用 screen / ui 查看屏幕；如需操作请重新向用户发起升级授权申请，不要在没有重新征得用户同意的情况下尝试操作。",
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

    // ---- 模型 clipboard 工具入口 ----

    /**
     * clipboard(action=copy|clear)：原样写入/清空系统剪贴板。
     * 支持长文本、多行、中文、emoji 与符号；不按密码/验证码/搜索等字段类型预拦截，不做敏感词过滤。
     * 返回值、错误与日志只含长度/行数/原因，不返回或记录正文。
     */
    suspend fun clipboardTool(args: JSONObject): ToolOutcome {
        val action = ClipboardToolPolicy.normalizeAction(args.optString("action", ""))
        val text = if (args.has("text") && !args.isNull("text")) args.optString("text", "") else null
        ClipboardToolPolicy.validationError(action, text)?.let { return ToolOutcome(it, true) }
        return when (action) {
            ClipboardToolPolicy.ACTION_COPY -> withContext(Dispatchers.Main.immediate) { writeSystemClipboard(text!!) }
            ClipboardToolPolicy.ACTION_CLEAR -> withContext(Dispatchers.Main.immediate) { clearSystemClipboard() }
            else -> ToolOutcome("不支持的 clipboard action：$action", true)
        }
    }

    private fun writeSystemClipboard(text: String): ToolOutcome {
        val cm = clipboardManager
            ?: return ToolOutcome(ClipboardToolPolicy.copyFailureMessage("系统剪贴板服务不可用", text.length), true)
        return try {
            val clip = ClipData.newPlainText(CLIP_LABEL, text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    val extras = PersistableBundle()
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    clip.description.extras = extras
                }
            }
            val first = runCatching { cm.setPrimaryClip(clip) }
            if (first.isFailure) {
                // 某些 ROM 对带 extras 的 ClipData 或后台写入敏感标记处理异常：降级为普通纯文本再试一次
                cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
            }
            lastClipboardMeta = ClipboardToolPolicy.copyMeta(text)
            ToolOutcome(ClipboardToolPolicy.copySuccessMessage(text))
        } catch (t: Throwable) {
            lastClipboardMeta = null
            ToolOutcome(
                ClipboardToolPolicy.copyFailureMessage(ClipboardToolPolicy.copyFailureReason(t), text.length),
                true,
            )
        }
    }

    private fun clearSystemClipboard(): ToolOutcome {
        val cm = clipboardManager
            ?: return ToolOutcome(ClipboardToolPolicy.clearFailureMessage("系统剪贴板服务不可用"), true)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cleared = runCatching { cm.clearPrimaryClip() }
                if (cleared.isFailure) {
                    cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, ""))
                }
            } else {
                cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, ""))
            }
            lastClipboardMeta = null
            ToolOutcome(ClipboardToolPolicy.clearSuccessMessage())
        } catch (t: Throwable) {
            lastClipboardMeta = null
            ToolOutcome(ClipboardToolPolicy.clearFailureMessage(ClipboardToolPolicy.clearFailureReason(t)), true)
        }
    }

    /**
     * 每轮对话收尾统一清空剪贴板（正常完成/停止/失败/取消/离开页面都会经过 ChatViewModel.cleanupTurnScreen）。
     * 不读取、不保存、不恢复用户原剪贴板快照；失败只记录异常类型，不记录任何剪贴板正文。
     */
    fun clearClipboardForTurn() {
        val cm = clipboardManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip()
            } else {
                cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, ""))
            }
        }.onFailure {
            WizardLogger.w("AdbDevice", "轮次结束清理剪贴板失败：${ClipboardToolPolicy.clearFailureReason(it)}")
        }
        lastClipboardMeta = null
    }

    /** 粘贴后验证用：优先使用本轮 clipboard 工具写入的元信息；若可读则回退读取当前系统剪贴板摘要（不落盘/不输出正文）。 */
    private fun currentClipboardMetaForVerify(): ClipboardCopyMeta? {
        val stored = lastClipboardMeta
        if (stored != null) {
            val label = runCatching { clipboardManager?.primaryClipDescription?.label?.toString() }.getOrNull()
            if (label == null || label == CLIP_LABEL) return stored
        }
        return runCatching {
            val cm = clipboardManager ?: return@runCatching null
            val clip = cm.primaryClip ?: return@runCatching null
            if (clip.itemCount <= 0) return@runCatching null
            val item = clip.getItemAt(0)
            val text = item.text?.toString() ?: item.coerceToText(appContext)?.toString() ?: return@runCatching null
            ClipboardToolPolicy.copyMeta(text)
        }.getOrNull()
    }

    // ---- 模型 device 工具入口 ----

    /** 兼容旧调用：只带 action 时等价于没有额外参数。 */
    suspend fun deviceTool(action: String): ToolOutcome = deviceTool(JSONObject().put("action", action))

    /**
     * 模型 device 工具统一入口：status/info 查询连接与设备信息；screen/ui 需要「仅查看」权限；
     * tap/swipe/long_press/key/input_text/paste 需要「可操作」权限；未授权或需要升级时由模型向用户发起确认。
     * paste 把当前系统剪贴板粘贴到当前焦点输入框，可按可用性依次尝试无障碍 ACTION_PASTE、ADB KEYCODE_PASTE(279) 与长按菜单粘贴。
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
                "未知的 device action：$act。支持 status / info / ime / screen / ui / tap / swipe / scroll / long_press / key / input_text / paste / release。",
                true,
            )
        }
        when (act) {
            "status" -> return deviceStatusOutcome()
            "info" -> return deviceInfoOutcome()
            "ime" -> return deviceImeOutcome()
            "release" -> {
                val conv = currentCoroutineContext()[WorkspaceContext]?.taskId?.takeIf { it.isNotBlank() }
                if (conv != null) {
                    revokeScreenInternal(conv, "模型结束了屏幕会话")
                } else {
                    revokeScreenInternal(null, "模型结束了屏幕会话")
                }
                return ToolOutcome("已结束本次屏幕会话并撤销当前屏幕授权（含本轮/对话页面/本工作区范围）；如需再次看屏或操作，会重新向用户发起确认。")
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
            "ui" -> uiTool(args, grant)
            "tap" -> tapTool(args, grant)
            "swipe" -> swipeTool(args, grant)
            "scroll" -> scrollTool(args, grant)
            "long_press" -> longPressTool(args, grant)
            "key" -> keyTool(args, grant)
            "input_text" -> ChatOverlayIsolation.withTouchPassThrough(overlayGate) { inputTextTool(args, grant) }
            "paste" -> ChatOverlayIsolation.withTouchPassThrough(overlayGate) { pasteTool(args, grant) }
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
                        append("当前屏幕会话：${screenStateNow.activeMode.name.lowercase()} · ${screenStateNow.scope.label} · ${screenStateNow.streamMode.label}")
                        append(if (screenStateNow.turnActive) "（进行中，本轮采样图像在回答结束后自动删除）。" else "（本轮已结束：采样图像已清空、后台采样已暂停，下一轮在授权仍有效时自动恢复）。")
                    } else {
                        append("屏幕能力可用：screen / ui 查看画面与 UI 树（ui 支持 with_screen、节点过稀/失败自动附截图）；ime 查看默认输入法信息；tap / swipe / scroll / long_press / key / input_text / paste 操作屏幕，首次调用会向用户发起权限确认。")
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

    /** `device action=ime`：查看系统默认输入法、已启用/已安装输入法与内置自动化输入法状态。 */
    private suspend fun deviceImeOutcome(): ToolOutcome {
        if (!_state.value.connected) {
            refreshStatus(silent = false)
            if (!_state.value.connected) awaitAutoReconnectBriefly()
        }
        val s = _state.value
        val activeSerial = serial
        if (!s.connected || activeSerial == null) {
            val reason = s.error ?: s.message ?: if (s.paired) "正在自动重连已配对设备" else "尚未配对或未开启无线调试"
            val next = if (s.paired && s.enabled) {
                "已保存配对授权，应用会自动发现并重连；请确认系统「无线调试」已开启，无需重新配对。"
            } else {
                "请让用户打开「设置 → 设备控制」完成本机无线调试配对或重新连接后再试。"
            }
            return ToolOutcome("未连接，无法查询输入法信息。\n说明：$reason\n$next", true)
        }
        val ws = currentCoroutineContext()[WorkspaceContext]
        val r = runAdbIn(
            ws?.workspaceId ?: runtime.activeWorkspaceId,
            ws?.taskId ?: "device-ime",
            AdbProtocol.imeInfoCommand(activeSerial),
            10_000,
        )
        val raw = r.output
        if (!raw.contains("__WMB_IME_DEFAULT__")) {
            val detail = cleanOutput(raw).take(240).ifBlank { "退出码 ${r.exitCode}" }
            return ToolOutcome("查询输入法信息失败：$detail", true)
        }
        val info = AdbProtocol.parseImeInfo(raw)
        return ToolOutcome(info.render())
    }

    /**
     * 权限管理「微信兼容读取（无障碍）」开关：通过 App 自己的本机 ADB 桥读写 secure settings。
     * 只追加/移除本应用组件，完整保留其他无障碍服务；关闭时仅在剩余列表为空才关闭 accessibility_enabled，
     * 并调用 disableSelf 解绑服务。任何步骤失败都返回带原因与手动设置路径的结构化错误。
     */
    suspend fun setWechatA11yEnabled(enable: Boolean): WechatA11yToggleResult = withContext(Dispatchers.IO) {
        val manualHint = "请前往系统 设置 → 无障碍 → 已下载的服务 → 微信兼容界面读取 手动开启/关闭。"
        val s = _state.value
        if (!s.supported) {
            return@withContext WechatA11yToggleResult.Error(
                "unsupported",
                "当前系统不支持本机无线调试（需要 Android 11 及以上）；$manualHint",
            )
        }
        if (!s.enabled) {
            return@withContext WechatA11yToggleResult.Error(
                "device_control_disabled",
                "设备控制未开启：请先到 设置 → 设备控制 开启总开关并连接本机无线调试；$manualHint",
            )
        }
        if (!s.connected) {
            runCatching {
                refreshStatus(silent = true)
                awaitAutoReconnectBriefly()
            }
        }
        val activeSerial = serial
        val currentState = _state.value
        if (!currentState.connected || activeSerial == null) {
            val detail = currentState.error ?: currentState.message
            return@withContext WechatA11yToggleResult.Error(
                "adb_not_connected",
                "ADB 未连接${detail?.let { "（$it）" } ?: ""}：请先到 设置 → 设备控制 连接本机无线调试后再试；$manualHint",
            )
        }
        val read = runAdb(AdbProtocol.accessibilitySettingsReadCommand(activeSerial), 10_000)
        val readText = cleanOutput(read.output)
        if (commandFailed(read.exitCode, readText)) {
            return@withContext WechatA11yToggleResult.Error(
                "adb_read_failed",
                "读取系统无障碍设置失败：${readText.take(180).ifBlank { "退出码 ${read.exitCode}" }}；$manualHint",
            )
        }
        val current = AdbProtocol.parseAccessibilitySettingsOutput(read.output)
            ?: return@withContext WechatA11yToggleResult.Error(
                "adb_read_failed",
                "读取系统无障碍设置返回格式异常，可能被 ROM 限制；$manualHint",
            )
        if (enable) {
            val next = WechatA11ySettings.mergeEnabledServices(current.enabledServices)
            val write = runAdb(
                AdbProtocol.accessibilitySettingsWriteCommand(activeSerial, next, accessibilityEnabled = true),
                10_000,
            )
            val writeText = cleanOutput(write.output)
            if (commandFailed(write.exitCode, writeText)) {
                return@withContext WechatA11yToggleResult.Error(
                    "write_rejected",
                    "写入系统无障碍设置失败（可能被 ROM 拒绝）：${writeText.take(180).ifBlank { "退出码 ${write.exitCode}" }}；$manualHint",
                )
            }
            val verified = AdbProtocol.parseAccessibilitySettingsOutput(write.output)
            if (verified == null || !WechatA11ySettings.isOwnComponentEnabled(verified.enabledServices) || !verified.accessibilityEnabled) {
                return@withContext WechatA11yToggleResult.Error(
                    "write_not_effective",
                    "系统未接受微信兼容读取设置（已尝试通过 ADB 写入但校验未生效）；$manualHint",
                )
            }
            WechatA11yToggleResult.Success(
                enabled = true,
                enabledServices = verified.enabledServices.orEmpty(),
                accessibilityEnabled = true,
                message = "已开启微信兼容读取；系统绑定无障碍服务可能需要几秒，请保持微信在前台。",
            )
        } else {
            val remaining = WechatA11ySettings.removeOwnComponent(current.enabledServices)
            val accessibilityEnabled = WechatA11ySettings.accessibilityEnabledAfterDisable(remaining)
            val write = runAdb(
                AdbProtocol.accessibilitySettingsWriteCommand(activeSerial, remaining, accessibilityEnabled),
                10_000,
            )
            val writeText = cleanOutput(write.output)
            if (commandFailed(write.exitCode, writeText)) {
                return@withContext WechatA11yToggleResult.Error(
                    "write_rejected",
                    "移除系统无障碍设置失败（可能被 ROM 拒绝）：${writeText.take(180).ifBlank { "退出码 ${write.exitCode}" }}；$manualHint",
                )
            }
            val verified = AdbProtocol.parseAccessibilitySettingsOutput(write.output)
            if (verified == null || WechatA11ySettings.isOwnComponentEnabled(verified.enabledServices)) {
                return@withContext WechatA11yToggleResult.Error(
                    "write_not_effective",
                    "系统未接受关闭微信兼容读取的请求（校验仍存在本应用组件）；$manualHint",
                )
            }
            WechatA11yBridge.disableSelf()
            WechatA11yToggleResult.Success(
                enabled = false,
                enabledServices = verified.enabledServices.orEmpty(),
                accessibilityEnabled = verified.accessibilityEnabled,
                message = "已关闭微信兼容读取并解绑无障碍服务；其他无障碍服务保持不变。",
            )
        }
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
                    if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），本次看屏取消；请重新发起权限申请。", true)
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
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），本次截图已作废；请重新发起权限申请。", true)
        if (collected.isEmpty()) return ToolOutcome("未获取到屏幕画面，请稍后重试。", true)
        val first = collected.first()
        val withUi = when {
            args.has("with_ui") -> optBoolArg(args, "with_ui")
            args.has("withUi") -> optBoolArg(args, "withUi")
            else -> true
        }
        val sb = StringBuilder()
        sb.append("屏幕分辨率：${first.sourceWidth}x${first.sourceHeight}（屏幕像素）；本次返回 ${collected.size} 帧，$note。\n")
        val clock = java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        collected.forEachIndexed { index, frame ->
            val m = frame.media
            val formula = m.mapping?.formula() ?: "source_x = x, source_y = y"
            sb.append("帧 ${index + 1}：图片 ${m.width}x${m.height}，拍摄于 ${clock.format(java.util.Date(frame.timestampMs))}；坐标换算：$formula\n")
        }
        sb.append("用法（首选 UI 树）：默认已同步当前界面的结构化 UI 树，请优先按 UI 树节点编号 node 或 tap(text/desc) 操作，不要凭截图估算坐标；只有 UI 树稀疏/失败时才参考画面，并按上方换算公式换算坐标，点击后需返回 action=ui 确认结果。\n")
        if (withUi) {
            val s = serial
            val dump = if (s == null) null else runCatching { dumpUiTree(grant, s) }
                .onFailure { WizardLogger.w("AdbDevice", "screen 同步 UI 树失败：${it.message}", it) }
                .getOrNull()
            val snap = dump?.snapshot
            if (snap != null && isGrantActive(grant)) {
                storeUiSnapshot(grant, snap)
                val sparse = UiHierarchyParser.isSparse(snap)
                if (dump.strategy != null) {
                    sb.append("已同步当前界面 UI 树（获取方式：${dump.strategy}")
                    if (dump.attempts > 1) sb.append("，第 ${dump.attempts} 次尝试成功")
                    sb.append("；有效节点 ${snap.totalMeaningful} 个")
                    if (snap.truncated) sb.append("，已显示 ${snap.nodes.size} 个关键节点")
                    sb.append("）。")
                } else {
                    sb.append("已同步当前界面 UI 树（有效节点 ${snap.totalMeaningful} 个）。")
                }
                if (dump.source != null) {
                    sb.append("ui_source: \"${dump.source}\"。")
                }
                if (dump.failures.isNotEmpty()) {
                    sb.append("；此前尝试诊断：").append(dump.failures.joinToString("；").take(380))
                }
                sb.append('\n')
                if (sparse) {
                    sb.append("该应用 UI 树稀疏（仅 ${snap.nodes.size} 个有效节点），截图仅作辅助，不能靠目测坐标盲目点击；优先寻找可用文字/desc 节点，坐标点击后需返回 ui 确认结果。\n")
                } else {
                    sb.append("可直接用 node 编号或 tap(text=\"…\")/tap(desc=\"…\") 操作，不要凭截图估算坐标；操作后重新调用 action=ui 确认结果。\n")
                }
                sb.append(UiHierarchyParser.format(snap)).append('\n')
            } else {
                val detail = dump?.failures?.joinToString("；")?.take(380)?.ifBlank { null }
                    ?: "uiautomator 未返回界面树"
                val attempts = dump?.attempts ?: 0
                if (dump?.failureReason != null) {
                    sb.append("未能同步微信界面 UI 树：$detail；reason=${dump?.failureReason}。")
                    sb.append("未使用普通 uiautomator 假树，截图仅作辅助，不能靠目测坐标盲目点击；请按 reason 到 设置→权限管理 检查「微信兼容读取（无障碍）」，或稍后重试 device(action=\"ui\")。\n")
                } else {
                    sb.append("未能同步当前界面 UI 树：$detail（已尝试 $attempts 次 dump，含完整/压缩轮换与退避重试）。")
                    sb.append("截图仅作辅助，不能靠目测坐标盲目点击；优先寻找可用文字/desc 节点，或稍后重试 device(action=\"ui\")；坐标点击后需返回 ui 确认结果。\n")
                }
            }
        } else {
            sb.append("本次 with_ui=false 未同步 UI 树；仅用于观察画面/动效，交互操作前请先调用 device(action=\"ui\") 获取节点。\n")
        }
        sb.append("若画面全黑，目标应用可能启用了 FLAG_SECURE 禁止截屏；若界面在动，可传 frames=2~4 与 interval_ms 观察变化。")
        return ToolOutcome(sb.toString(), media = collected.map { it.media })
    }

    private data class UiDumpOutcome(
        val snapshot: UiSnapshot?,
        val strategy: String?,
        val failures: List<String>,
        val attempts: Int,
        val source: String? = null,
        val failureReason: String? = null,
    )

    /**
     * 获取 UI 树：完整（非压缩）uiautomator dump 优先，失败后依次压缩回退与延迟重试。
     * 每次尝试都从原始输出提取 hierarchy XML，并在解析成功且节点非空时结束。
     */
    private suspend fun dumpUiTree(grant: ScreenGrant, serialAt: String): UiDumpOutcome = ChatOverlayIsolation.withCaptureHidden(overlayGate) {
        // 微信：必须先判断前台包名，再决定来源。微信且服务可用时直接走内置无障碍，跳过 uiautomator；
        // 微信但服务未启用/未连接/限制时返回结构化 reason，绝不回退到普通 ADB dump 的混淆/空树。
        val foregroundPackage = detectForegroundPackage(grant, serialAt)
        if (WechatA11ySettings.selectUiTreePath(foregroundPackage) == UiTreePath.WECHAT_A11Y) {
            return@withCaptureHidden dumpWechatA11yUiTree()
        }
        val failures = ArrayList<String>()
        var attempts = 0
        var best: UiSnapshot? = null
        var bestStrategy: String? = null
        for (strategy in AdbProtocol.UI_DUMP_STRATEGIES) {
            if (!isGrantActive(grant)) break
            if (strategy.delayBeforeMs > 0) delay(strategy.delayBeforeMs)
            attempts++
            val r = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.uiDumpCommand(serialAt, strategy), 12_000)
            val xml = AdbProtocol.extractUiXml(r.output)
            if (xml != null) {
                val snap = UiHierarchyParser.parse(xml)
                if (snap != null && snap.nodes.isNotEmpty()) {
                    if (!UiHierarchyParser.isSparse(snap)) {
                        return@withCaptureHidden UiDumpOutcome(snap, strategy.label, failures, attempts, source = WechatA11ySettings.SOURCE_ADB_DUMP)
                    }
                    // 节点过稀时不立即放弃：换策略重试几次，择优返回并配合截图视觉回退
                    if (best == null || snap.nodes.size > best!!.nodes.size) {
                        best = snap
                        bestStrategy = strategy.label
                    }
                    failures += "${strategy.label}：节点过稀（${snap.nodes.size} 个有效节点）"
                    continue
                }
                failures += "${strategy.label}：XML 解析为空"
            } else {
                val diag = AdbProtocol.parseUiDumpDiagnostic(r.output)
                    .ifBlank { cleanOutput(r.output).take(160) }
                    .ifBlank { "退出码 ${r.exitCode}" }
                failures += "${strategy.label}：$diag"
            }
        }
        if (best != null) UiDumpOutcome(best, bestStrategy, failures, attempts, source = WechatA11ySettings.SOURCE_ADB_DUMP)
        else UiDumpOutcome(null, null, failures, attempts, source = WechatA11ySettings.SOURCE_ADB_DUMP)
    }

    private suspend fun detectForegroundPackage(grant: ScreenGrant, serialAt: String): String? = runCatching {
        val r = runAdbIn(
            grant.workspaceId,
            grant.conversationId,
            AdbProtocol.foregroundPackageCommand(serialAt),
            5_000,
        )
        if (commandFailed(r.exitCode, cleanOutput(r.output))) {
            null
        } else {
            AdbProtocol.parseForegroundPackage(r.output)
        }
    }.onFailure {
        WizardLogger.w("AdbDevice", "检测前台包名失败：${it.message}", it)
    }.getOrNull()

    private fun dumpWechatA11yUiTree(): UiDumpOutcome {
        val status = WechatA11ySettings.status(appContext)
        WechatA11ySettings.failureReason(status)?.let { reason ->
            val message = when (reason) {
                WechatA11ySettings.REASON_DISABLED ->
                    "微信界面读取受限：请在 设置→权限管理 开启「微信兼容读取（无障碍）」。reason=wechat_a11y_disabled"
                WechatA11ySettings.REASON_NOT_CONNECTED ->
                    "微信兼容读取已开启但无障碍服务尚未连接：请确认微信在前台并稍等几秒后重试，或到 设置→权限管理 关闭后重新开启。reason=wechat_a11y_not_connected"
                else -> "微信界面读取受限。reason=$reason"
            }
            return UiDumpOutcome(
                snapshot = null,
                strategy = null,
                failures = listOf(message),
                attempts = 0,
                source = WechatA11ySettings.SOURCE_WECHAT_A11Y,
                failureReason = reason,
            )
        }
        return when (val capture = WechatA11yBridge.captureUiTree()) {
            is WechatA11yCapture.Success -> UiDumpOutcome(
                snapshot = capture.snapshot,
                strategy = "微信兼容无障碍",
                failures = emptyList(),
                attempts = 1,
                source = WechatA11ySettings.SOURCE_WECHAT_A11Y,
            )
            is WechatA11yCapture.Failure -> UiDumpOutcome(
                snapshot = null,
                strategy = null,
                failures = listOf(capture.message),
                attempts = 1,
                source = WechatA11ySettings.SOURCE_WECHAT_A11Y,
                failureReason = capture.reason,
            )
        }
    }

    private fun storeUiSnapshot(grant: ScreenGrant, snapshot: UiSnapshot) {
        synchronized(screenLock) {
            if (isGrantActiveLocked(grant)) {
                uiSnapshot = snapshot
                uiSnapshotConversationId = grant.conversationId
            }
        }
    }

    private suspend fun uiTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），请重新发起权限申请。", true)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        val withScreen = optBoolArg(args, "with_screen") || optBoolArg(args, "withScreen") || optBoolArg(args, "attach_screen")
        val findQuery = args.optString("find", "").trim().ifEmpty { args.optString("query", "").trim() }
        val dump = dumpUiTree(grant, s)
        val snapshot = dump.snapshot
        if (snapshot == null) {
            val detail = dump.failures.joinToString("；").take(380).ifBlank { "uiautomator 未返回界面树" }
            val wechatReason = dump.failureReason
            if (wechatReason != null) {
                // 微信场景不拿 uiautomator 的混淆/空树当结果，也不自动给截图让模型猜坐标；
                // 直接返回结构化 reason 与可操作提示。
                val hint = when (wechatReason) {
                    WechatA11ySettings.REASON_DISABLED ->
                        "微信界面读取受限：请在 设置→权限管理 开启「微信兼容读取（无障碍）」"
                    WechatA11ySettings.REASON_NOT_CONNECTED ->
                        "微信兼容读取已开启但服务尚未连接：请确认微信在前台稍候，或到 设置→权限管理 关闭后重新开启"
                    WechatA11ySettings.REASON_WITHHELD ->
                        "微信界面读取受限（withheld/空树），可能命中微信版本限制"
                    else -> detail
                }
                return ToolOutcome(
                    "微信界面读取失败：$hint（reason=$wechatReason）。\n" +
                        "已跳过普通 uiautomator dump，避免把微信混淆/空树当真实结果；不要凭截图目测坐标。" +
                        "请按上述提示处理后在微信前台重新调用 device(action=\"ui\") 获取完整节点树，再使用 node/text/desc 操作。",
                    true,
                )
            }
            // 失败视觉回退：自动抓一帧当前画面，模型可结合截图判断界面
            return when (val frame = grabFrame(grant)) {
                is FrameResult.Ok -> {
                    val f = frame.frame
                    val formula = f.media.mapping?.formula() ?: "source_x = x, source_y = y"
                    ToolOutcome(
                        "获取 UI 树失败：$detail\n已尝试 ${dump.attempts} 次 dump（完整优先、压缩回退与延迟重试）。\n" +
                            "已自动附带当前屏幕截图（屏幕分辨率 ${f.sourceWidth}x${f.sourceHeight}；图片 ${f.media.width}x${f.media.height}；坐标换算：$formula）。\n" +
                            "该应用 UI 树暂不可用，截图仅作辅助，不能靠目测坐标盲目点击；请优先重试 action=ui 或寻找可用文字/desc 节点，坐标点击后需返回 ui 确认结果。",
                        media = listOf(f.media),
                    )
                }
                is FrameResult.Error -> ToolOutcome(
                    "获取 UI 树失败：$detail\n尝试自动附带截图也失败：${frame.message}\n可能原因：目标应用禁止 uiautomator dump、界面正在持续动画，或系统限制；可稍后重试，或改用 action=screen 截图查看画面。",
                    true,
                )
            }
        }
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），本次 UI 树已作废；请重新发起权限申请。", true)
        storeUiSnapshot(grant, snapshot)
        val size = screenSize(grant)?.let { "${it.first}x${it.second}" } ?: "未知"
        val sparse = UiHierarchyParser.isSparse(snapshot)
        val needScreen = withScreen || sparse
        var frame: CapturedFrame? = null
        var frameError: String? = null
        if (needScreen) {
            when (val r = grabFrame(grant)) {
                is FrameResult.Ok -> frame = r.frame
                is FrameResult.Error -> frameError = r.message
            }
        }
        val sb = StringBuilder()
        sb.append("屏幕分辨率：$size（屏幕像素）。")
        if (dump.strategy != null) {
            sb.append("UI 树获取方式：${dump.strategy}")
            if (dump.attempts > 1) sb.append("（第 ${dump.attempts} 次尝试成功）")
            sb.append("。")
        }
        if (dump.source != null) {
            sb.append("ui_source: \"${dump.source}\"。")
        }
        if (dump.failures.isNotEmpty()) {
            sb.append("\n此前尝试诊断：").append(dump.failures.joinToString("；").take(380))
        }
        if (dump.source == WechatA11ySettings.SOURCE_WECHAT_A11Y) {
            sb.append("\n微信界面已通过内置微信兼容无障碍服务读取（ui_source: \"wechat_a11y\"），节点树完整且 bounds 为真实屏幕像素；")
            sb.append("可直接按 node 编号或 tap(text/desc) 操作，不要凭截图估算坐标。\n")
        }
        sb.append("\n下面 bounds 即屏幕像素坐标；操作类动作可传 node 编号，也可用 tap(text=\"…\") 或 tap(desc=\"…\") 按界面文字/描述点击，scroll(direction=up/down/left/right) 语义滚动。\n")
        if (findQuery.isNotEmpty()) {
            val matches = UiHierarchyParser.search(snapshot, findQuery)
            if (matches.isEmpty()) {
                sb.append("未找到匹配「$findQuery」的节点（node 编号仍对应完整 UI 树；可去掉 find 查看全部）。\n")
                sb.append(UiHierarchyParser.format(snapshot))
            } else {
                sb.append(UiHierarchyParser.format(snapshot, only = matches, label = "匹配「$findQuery」的节点（${matches.size} 个，按匹配度排序；node 编号不变）"))
            }
        } else {
            sb.append(UiHierarchyParser.format(snapshot))
        }
        val media = ArrayList<EncodedMedia>(1)
        if (frame != null) {
            val reason = when {
                sparse && withScreen -> "节点过稀（${snapshot.nodes.size} 个有效节点）且 with_screen=true"
                sparse -> "节点过稀（仅 ${snapshot.nodes.size} 个有效节点，可能是自绘/游戏/受限界面）"
                else -> "with_screen=true"
            }
            val m = frame.media
            val formula = m.mapping?.formula() ?: "source_x = x, source_y = y"
            sb.append("\n已附带当前屏幕截图：$reason（屏幕分辨率 ${frame.sourceWidth}x${frame.sourceHeight}；图片 ${m.width}x${m.height}；坐标换算：$formula）。")
            if (sparse) {
                sb.append("该应用 UI 树稀疏，截图仅作辅助，不能靠目测坐标盲目点击；优先寻找可用文字/desc 节点，坐标点击后需返回 ui 确认结果。")
            } else {
                sb.append("截图仅用于确认画面效果，操作仍请优先使用上方 UI 树的 node/text/desc，不要凭截图估算坐标。")
            }
            media += m
        } else if (frameError != null) {
            sb.append("\n附带截图失败：$frameError（UI 树仍可使用）。")
        }
        return ToolOutcome(sb.toString(), media = media)
    }

    // ---- 屏幕操作 ----

    private suspend fun tapTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val point = when (val p = resolveTouchPoint(args, grant)) {
            is PointResult.Error -> return ToolOutcome(p.message, true)
            is PointResult.Ok -> p
        }
        validatePoint(point.x, point.y, grant)?.let { return ToolOutcome(it, true) }
        val adjusted = clampTouchPoint(grant, point.x, point.y)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        return runControlCommand(
            grant,
            AdbProtocol.tapCommand(s, adjusted.x, adjusted.y),
            "已点击${point.label}${clampNote(adjusted)}",
        )
    }

    private suspend fun swipeTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val duration = optIntArg(args, "duration_ms") ?: 300
        if (duration !in 50..5000) return ToolOutcome("滑动时长 duration_ms 必须在 50..5000 毫秒之间。", true)
        val x1 = optIntArg(args, "x1")
        val y1 = optIntArg(args, "y1")
        val x2 = optIntArg(args, "x2")
        val y2 = optIntArg(args, "y2")
        val direction = DeviceActionPolicy.normalizeDirection(
            args.optString("direction", "").ifBlank { args.optString("dir", "") },
        )
        val notes = ArrayList<String>()
        val path: SwipeVector
        if (x1 != null && y1 != null && x2 != null && y2 != null) {
            validatePoint(x1, y1, grant)?.let { return ToolOutcome(it, true) }
            validatePoint(x2, y2, grant)?.let { return ToolOutcome(it, true) }
            val c1 = clampTouchPoint(grant, x1, y1)
            val c2 = clampTouchPoint(grant, x2, y2)
            if (c1.adjusted) notes += "起点${c1.note}"
            if (c2.adjusted) notes += "终点${c2.note}"
            path = SwipeVector(c1.x, c1.y, c2.x, c2.y)
        } else if (direction != null) {
            val v = semanticScrollVector(grant, direction)
                ?: return ToolOutcome("无法按方向滑动：缺少屏幕分辨率。请改传 x1,y1,x2,y2 坐标，或先调用 action=info 获取分辨率后再试。", true)
            notes += "方向=$direction（${ScreenGesturePolicy.directionLabel(direction)}），已使用安全区内轨迹"
            path = v
        } else {
            return ToolOutcome("swipe 需要坐标 x1,y1,x2,y2（屏幕像素），或 direction=up/down/left/right 作为语义化滑动。", true)
        }
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        val success = buildString {
            append("已从 (${path.x1}, ${path.y1}) 滑动到 (${path.x2}, ${path.y2})，时长 ${duration}ms")
            if (notes.isNotEmpty()) append("；").append(notes.joinToString("；"))
        }
        return runControlCommand(grant, AdbProtocol.swipeCommand(s, path.x1, path.y1, path.x2, path.y2, duration), success)
    }

    private suspend fun scrollTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val direction = DeviceActionPolicy.normalizeDirection(
            args.optString("direction", "").ifBlank { args.optString("dir", "") },
        ) ?: return ToolOutcome(
            "scroll 需要 direction：up（手指向上滑，查看下方内容）/ down（手指向下滑，查看上方内容）/ left（手指向左滑，查看右侧内容）/ right（手指向右滑，查看左侧内容）。",
            true,
        )
        val duration = optIntArg(args, "duration_ms") ?: 300
        if (duration !in 50..5000) return ToolOutcome("滚动时长 duration_ms 必须在 50..5000 毫秒之间。", true)
        val v = semanticScrollVector(grant, direction)
            ?: return ToolOutcome("无法按方向滚动：缺少屏幕分辨率。请先调用 action=info 或 action=ui 获取分辨率后再试。", true)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        return runControlCommand(
            grant,
            AdbProtocol.swipeCommand(s, v.x1, v.y1, v.x2, v.y2, duration),
            "已按方向 $direction 滚动（${ScreenGesturePolicy.directionLabel(direction)}）：(${v.x1}, ${v.y1}) → (${v.x2}, ${v.y2})，时长 ${duration}ms，轨迹位于安全区内",
        )
    }

    private suspend fun semanticScrollVector(grant: ScreenGrant, direction: String): SwipeVector? {
        val size = screenSize(grant) ?: ensureScreenSize(grant) ?: return null
        val dpi = _state.value.device?.densityDpi ?: 0
        return ScreenGesturePolicy.scrollVector(direction, size.first, size.second, dpi)
    }

    /** 设备信息里缺少分辨率时，直接查询 wm size 作为语义滚动/安全区的尺寸依据。 */
    private suspend fun ensureScreenSize(grant: ScreenGrant): Pair<Int, Int>? {
        val s = serial ?: return null
        val r = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.shellScriptCommand(s, "wm size"), 6_000)
        val override = Regex("""Override size:\s*(\d+)x(\d+)""").find(r.output)
        val physical = Regex("""Physical size:\s*(\d+)x(\d+)""").find(r.output)
        val m = override ?: physical ?: return null
        val w = m.groupValues[1].toIntOrNull() ?: return null
        val h = m.groupValues[2].toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w to h else null
    }

    private suspend fun longPressTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        val point = when (val p = resolveTouchPoint(args, grant)) {
            is PointResult.Error -> return ToolOutcome(p.message, true)
            is PointResult.Ok -> p
        }
        validatePoint(point.x, point.y, grant)?.let { return ToolOutcome(it, true) }
        val adjusted = clampTouchPoint(grant, point.x, point.y)
        val duration = optIntArg(args, "duration_ms") ?: 700
        if (duration !in 300..3000) return ToolOutcome("长按时长 duration_ms 必须在 300..3000 毫秒之间。", true)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        return runControlCommand(
            grant,
            AdbProtocol.longPressCommand(s, adjusted.x, adjusted.y, duration),
            "已长按${point.label}${clampNote(adjusted)}，时长 ${duration}ms",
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
            return ToolOutcome("不支持的 method「$requestedMethod」。可用：auto（自动选择，结合默认输入法）/ direct（不切换输入法，仅 ASCII）/ ime（内置输入法，支持中文等任意文本与覆盖/编辑器动作）。", true)
        }
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        // 先查询系统默认输入法：auto 结合默认输入法选择输入方式；默认输入法异常遗留为内置输入法时走 ime 路径以便恢复
        val defaultIme = queryCurrentIme(grant, s)
        val method = ScreenTextInput.resolveMethod(requestedMethod, rawText, replace, editorAction, defaultIme)
            ?: return ToolOutcome(
                "当前输入无法使用 method=direct：直接输入仅支持可打印 ASCII、不能包含 %s，且不支持 replace 或 editor_action。请改用 method=ime 或 method=auto。",
                true,
            )
        // 解析输入框定位点（node）：内置输入法切换后重新点击以建立输入连接
        val node = optIntArg(args, "node")
        var focusPoint: PointResult.Ok? = null
        if (node != null) {
            val p = when (val r = resolveTouchPoint(JSONObject().put("node", node), grant)) {
                is PointResult.Error -> return ToolOutcome(r.message, true)
                is PointResult.Ok -> r
            }
            validatePoint(p.x, p.y, grant)?.let { return ToolOutcome(it, true) }
            val c = clampTouchPoint(grant, p.x, p.y)
            focusPoint = PointResult.Ok(c.x, c.y, p.label + clampNote(c))
        }
        if (method == "direct") {
            var prefix = ""
            if (focusPoint != null) {
                val tapResult = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.tapCommand(s, focusPoint.x, focusPoint.y), 12_000)
                val tapOut = cleanOutput(tapResult.output)
                if (commandFailed(tapResult.exitCode, tapOut)) {
                    return ToolOutcome("点击输入框${focusPoint.label}失败：${tapOut.ifBlank { "退出码 ${tapResult.exitCode}" }}", true)
                }
                invalidateUiSnapshot(grant.conversationId)
                prefix = "已先点击输入框${focusPoint.label}聚焦；"
                delay(180)
            }
            val r = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.inputTextCommand(s, rawText), 12_000)
            val out = cleanOutput(r.output)
            if (commandFailed(r.exitCode, out)) {
                if (requestedMethod == "auto") {
                    // 自动回退：直接输入失败时尝试内置输入法
                    val fallback = imeInput(grant, rawText, replace, editorAction, prefix, focusPoint, defaultIme, allowDirectFallback = false)
                    if (!fallback.isError) {
                        return ToolOutcome("ADB 直接输入失败（${out.ifBlank { "退出码 ${r.exitCode}" }}），已自动回退为内置输入法：\n${fallback.output}")
                    }
                    return ToolOutcome("直接输入失败：${out.ifBlank { "退出码 ${r.exitCode}" }}；回退内置输入法也失败：${fallback.output}", true)
                }
                return ToolOutcome("直接输入失败：${out.ifBlank { "退出码 ${r.exitCode}" }}。可改用 method=ime 输入任意文本。", true)
            }
            invalidateUiSnapshot(grant.conversationId)
            val imeNote = defaultIme?.let { "默认输入法：$it；按策略使用 ADB 直接输入。" } ?: "系统未设置默认输入法；ASCII 仍使用 ADB 直接输入。"
            return ToolOutcome("$imeNote ${prefix}已通过 ADB 直接输入 ${rawText.length} 个字符。\n界面内容可能已变化；如需继续按 node 操作，请重新调用 action=ui。")
        }
        return imeInput(grant, rawText, replace, editorAction, "", focusPoint, defaultIme, allowDirectFallback = requestedMethod == "auto")
    }

    /**
     * device(action="paste")：把当前系统剪贴板内容粘贴到当前焦点输入框。
     * 可选 node/text/desc/x,y 先定位并点击输入框；replace=true 先全选清空；
     * 按可用性依次尝试：① 无障碍 ACTION_PASTE（微信复用内置无障碍桥）② ADB KEYCODE_PASTE(279)
     * ③ 长按输入框后在 UI 树中精确查找「粘贴/Paste」节点点击；仍失败返回 paste_unavailable 并提示回退 input_text。
     * 不按密码框/验证码框/搜索框预拦截，是否输入敏感内容由模型按行为规范决定。
     */
    private suspend fun pasteTool(args: JSONObject, grant: ScreenGrant): ToolOutcome {
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），未执行粘贴；请重新发起权限申请。", true)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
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
        val verify = if (args.has("verify") && !args.isNull("verify")) optBoolArg(args, "verify") else true
        val hasLocator = optIntArg(args, "node") != null ||
            firstNonBlank(args, "target", "text", "desc", "description", "label") != null ||
            (optIntArg(args, "x") != null && optIntArg(args, "y") != null)
        var focusPoint: PointResult.Ok? = null
        var prefix = ""
        if (hasLocator) {
            val p = when (val r = resolveTouchPoint(args, grant)) {
                is PointResult.Error -> return ToolOutcome(r.message, true)
                is PointResult.Ok -> r
            }
            validatePoint(p.x, p.y, grant)?.let { return ToolOutcome(it, true) }
            val c = clampTouchPoint(grant, p.x, p.y)
            focusPoint = PointResult.Ok(c.x, c.y, "输入框")
            if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），未执行粘贴；请重新发起权限申请。", true)
            val tapRes = runAdbIn(
                grant.workspaceId,
                grant.conversationId,
                AdbProtocol.tapCommand(s, focusPoint.x, focusPoint.y),
                12_000,
            )
            val tapOut = cleanOutput(tapRes.output)
            if (commandFailed(tapRes.exitCode, tapOut)) {
                return ToolOutcome("点击输入框定位失败：${tapOut.ifBlank { "退出码 ${tapRes.exitCode}" }}", true)
            }
            invalidateUiSnapshot(grant.conversationId)
            delay(180)
            prefix = "已先点击输入框聚焦；"
        }
        val beforeProbe = if (verify) probeFocusedEditable(grant, s) else null
        val attempts = ArrayList<PasteAttempt>()
        var strategy: PasteStrategy? = null

        // 策略 1：Accessibility ACTION_PASTE（微信通过内置兼容无障碍桥尝试）
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），未执行粘贴；请重新发起权限申请。", true)
        val accessibility = WechatA11yBridge.pasteFocusedEditable(replace)
        if (accessibility.ok) {
            val chosen = PasteStrategy.ACCESSIBILITY_PASTE
            strategy = chosen
            attempts += PasteAttempt(chosen, true, accessibility.reason.ifBlank { "ok" })
        } else {
            attempts += PasteAttempt(
                PasteStrategy.ACCESSIBILITY_PASTE,
                false,
                accessibility.reason.ifBlank { "failed" },
            )
        }

        // 策略 2：ADB KEYCODE_PASTE（279）；replace 先尝试 Ctrl+A 全选删除，不支持时尝试长按菜单全选
        if (strategy == null) {
            var replaceReady = true
            if (replace) {
                val selectRes = runAdbIn(
                    grant.workspaceId,
                    grant.conversationId,
                    AdbProtocol.selectAllAndDeleteCommand(s),
                    12_000,
                )
                replaceReady = AdbProtocol.parseSelectAllResult(selectRes.output)
                if (!replaceReady) replaceReady = selectAllViaLongPressMenu(grant, s, focusPoint)
            }
            if (replaceReady) {
                val pasteRes = runAdbIn(
                    grant.workspaceId,
                    grant.conversationId,
                    AdbProtocol.pasteKeyCommand(s),
                    12_000,
                )
                val pasteOut = cleanOutput(pasteRes.output)
                if (!commandFailed(pasteRes.exitCode, pasteOut)) {
                    val chosen = PasteStrategy.ADB_KEYCODE_PASTE
                    strategy = chosen
                    attempts += PasteAttempt(chosen, true, "keyevent ${ClipboardPastePolicy.KEYCODE_PASTE}")
                } else {
                    attempts += PasteAttempt(
                        PasteStrategy.ADB_KEYCODE_PASTE,
                        false,
                        "keyevent_failed:" + pasteOut.take(80).ifBlank { "exit=${pasteRes.exitCode}" },
                    )
                }
            } else {
                attempts += PasteAttempt(PasteStrategy.ADB_KEYCODE_PASTE, false, "replace_unavailable")
            }
        }

        // 策略 3：长按输入框，在 UI 树中精确查找「粘贴/Paste」节点后点击
        if (strategy == null) {
            var replaceReady = true
            if (replace) replaceReady = selectAllViaLongPressMenu(grant, s, focusPoint)
            if (replaceReady) {
                if (longPressMenuPaste(grant, s, focusPoint)) {
                    val chosen = PasteStrategy.LONG_PRESS_MENU_PASTE
                    strategy = chosen
                    attempts += PasteAttempt(chosen, true, "menu_paste")
                } else {
                    attempts += PasteAttempt(PasteStrategy.LONG_PRESS_MENU_PASTE, false, "menu_or_paste_node_not_found")
                }
            } else {
                attempts += PasteAttempt(PasteStrategy.LONG_PRESS_MENU_PASTE, false, "replace_unavailable")
            }
        }

        if (strategy == null) {
            val failure = ClipboardPastePolicy.evaluate(
                attempts = attempts,
                strategy = null,
                verification = null,
                expected = null,
                replace = replace,
                verifyRequested = verify,
                editorActionLabel = actionLabel.ifBlank { null },
            )
            return ToolOutcome(prefix + failure.message, true)
        }

        invalidateUiSnapshot(grant.conversationId)
        delay(220)
        val afterProbe = if (verify) probeFocusedEditable(grant, s) else null
        val expected = currentClipboardMetaForVerify()
        val verification = if (verify) ClipboardPastePolicy.verify(beforeProbe, afterProbe, expected, replace) else null

        // 复用现有 input_text 的编辑器提交语义：通过内置输入法执行 InputConnection.performEditorAction
        var editorError: String? = null
        if (editorAction != null) {
            val defaultIme = queryCurrentIme(grant, s)
            val submit = imeInput(
                grant = grant,
                text = "",
                replace = false,
                editorAction = editorAction,
                prefix = "",
                focusPoint = null,
                defaultIme = defaultIme,
                allowDirectFallback = false,
            )
            if (submit.isError) {
                editorError = submit.output.lineSequence().firstOrNull()?.trim()?.take(120)
                    ?.takeIf { it.isNotBlank() } ?: "内置输入法提交失败"
            }
        }

        val outcome = ClipboardPastePolicy.evaluate(
            attempts = attempts,
            strategy = strategy,
            verification = verification,
            expected = expected,
            replace = replace,
            verifyRequested = verify,
            editorActionLabel = actionLabel.ifBlank { null },
            editorActionError = editorError,
        )
        return ToolOutcome(prefix + outcome.message, outcome.isError)
    }

    /** 回读当前焦点/可编辑输入框节点的长度与哈希（密码节点只标记不可读，不输出正文）。 */
    private suspend fun probeFocusedEditable(grant: ScreenGrant, serialAt: String): EditableProbe? {
        val snapshot = dumpUiTree(grant, serialAt).snapshot ?: return null
        val node = snapshot.nodes.firstOrNull { it.editable && it.focused }
            ?: snapshot.nodes.firstOrNull { it.editable }
            ?: return null
        if (node.password) return EditableProbe(node.text.length, "", sensitive = true)
        val text = node.text
        return EditableProbe(text.length, ClipboardToolPolicy.copyMeta(text).sha256, sensitive = false)
    }

    /** replace 兜底：长按输入框后只在 UI 树里点击明确的「全选/Select all」菜单节点，不盲点随机项。 */
    private suspend fun selectAllViaLongPressMenu(
        grant: ScreenGrant,
        serialAt: String,
        focusPoint: PointResult.Ok?,
    ): Boolean {
        if (!isGrantActive(grant)) return false
        val point = focusPoint ?: refocusEditablePoint(grant, serialAt) ?: return false
        val longRes = runAdbIn(
            grant.workspaceId,
            grant.conversationId,
            AdbProtocol.longPressCommand(serialAt, point.x, point.y, 700),
            12_000,
        )
        if (commandFailed(longRes.exitCode, cleanOutput(longRes.output))) return false
        delay(260)
        val snapshot = dumpUiTree(grant, serialAt).snapshot
        val node = snapshot?.let { ClipboardPastePolicy.findSelectAllMenuNode(it) }
        if (node == null) {
            invalidateUiSnapshot(grant.conversationId)
            return false
        }
        val c = clampTouchPoint(grant, node.bounds.centerX, node.bounds.centerY)
        val tapRes = runAdbIn(
            grant.workspaceId,
            grant.conversationId,
            AdbProtocol.tapCommand(serialAt, c.x, c.y),
            12_000,
        )
        invalidateUiSnapshot(grant.conversationId)
        val ok = !commandFailed(tapRes.exitCode, cleanOutput(tapRes.output))
        if (ok) delay(160)
        return ok
    }

    /** 长按输入框，等待菜单后只在 UI 树里精确查找并点击「粘贴/Paste」节点。 */
    private suspend fun longPressMenuPaste(
        grant: ScreenGrant,
        serialAt: String,
        focusPoint: PointResult.Ok?,
    ): Boolean {
        if (!isGrantActive(grant)) return false
        val point = focusPoint ?: refocusEditablePoint(grant, serialAt) ?: return false
        val longRes = runAdbIn(
            grant.workspaceId,
            grant.conversationId,
            AdbProtocol.longPressCommand(serialAt, point.x, point.y, 700),
            12_000,
        )
        if (commandFailed(longRes.exitCode, cleanOutput(longRes.output))) return false
        delay(280)
        val snapshot = dumpUiTree(grant, serialAt).snapshot
        val node = snapshot?.let { ClipboardPastePolicy.findPasteMenuNode(it) }
        if (node == null) {
            invalidateUiSnapshot(grant.conversationId)
            return false
        }
        val c = clampTouchPoint(grant, node.bounds.centerX, node.bounds.centerY)
        val tapRes = runAdbIn(
            grant.workspaceId,
            grant.conversationId,
            AdbProtocol.tapCommand(serialAt, c.x, c.y),
            12_000,
        )
        invalidateUiSnapshot(grant.conversationId)
        val ok = !commandFailed(tapRes.exitCode, cleanOutput(tapRes.output))
        if (ok) delay(160)
        return ok
    }

    private suspend fun queryCurrentIme(grant: ScreenGrant, serialAt: String): String? {
        val r = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.currentImeCommand(serialAt), 8_000)
        return AdbProtocol.parseCurrentIme(r.output)
    }

    /**
     * 内置输入法提交：
     * 1. 记录原系统输入法（当前默认若已是内置输入法则从已启用/已安装列表里选一个可恢复的系统输入法）；
     * 2. 启用并切换内置输入法，轮询确认默认输入法生效，再等待输入法服务绑定与系统分发输入连接；
     * 3. 无输入连接时重新点击输入框（node 指定或 UI 树中的可编辑节点）聚焦后重试；
     * 4. 广播提交文本，没有焦点/服务未就绪时重聚焦并最多重试 [IME_MAX_ATTEMPTS] 次；
     * 5. finally 中恢复原输入法并等待生效、清理令牌与会话状态；
     * 6. auto 模式下如果最终仍失败且为纯 ASCII 普通文本，自动回退到 ADB 直接输入。
     */
    private suspend fun imeInput(
        grant: ScreenGrant,
        text: String,
        replace: Boolean,
        editorAction: Int?,
        prefix: String,
        focusPoint: PointResult.Ok?,
        defaultIme: String?,
        allowDirectFallback: Boolean,
    ): ToolOutcome {
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），未执行输入；请重新发起权限申请。", true)
        var original = defaultIme?.takeIf { it.isNotBlank() && !AdbProtocol.isWizardImeComponent(it) }
        if (original == null) {
            // 当前没有可用默认输入法或默认已遗留为内置输入法：从已启用优先、已安装兜底的系统输入法里选一个恢复目标
            val infoRes = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeInfoCommand(s), 10_000)
            original = AdbProtocol.parseImeInfo(infoRes.output).fallbackSystemIme()
        }
        val token = WizardImeBridge.issueToken()
        synchronized(screenLock) {
            imeSessionActive = true
            imeConversationId = grant.conversationId
            savedImeComponent = original
            syncScreenStateLocked()
        }
        var failure: String? = null
        var success = false
        var retries = 0
        try {
            val enable = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeEnableCommand(s), 10_000)
            val enableOut = cleanOutput(enable.output)
            if (enable.exitCode != 0 || enableOut.contains("Unknown input method", true) || enableOut.contains("not found", true)) {
                failure = "启用内置输入法失败：${enableOut.ifBlank { "退出码 ${enable.exitCode}" }}"
            } else {
                val set = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeSetCommand(s), 10_000)
                val setOut = cleanOutput(set.output)
                if (set.exitCode != 0 || setOut.contains("Unknown input method", true) || setOut.contains("not found", true)) {
                    failure = "切换内置输入法失败：${setOut.ifBlank { "退出码 ${set.exitCode}" }}"
                } else if (!waitForWizardImeDefault(grant, s)) {
                    failure = "系统未能在限定时间内将默认输入法切换为内置输入法（当前默认：${queryCurrentIme(grant, s) ?: "null"}）"
                } else if (!waitForImeService(IME_SERVICE_WAIT_MS)) {
                    failure = "内置输入法服务未启动（系统未绑定 WizardInputMethodService）"
                }
            }
            if (failure == null) {
                var connected = waitForImeEditor(IME_EDITOR_WAIT_MS)
                if (!connected) {
                    // 输入法刚切换时焦点输入框可能尚未把输入连接交给新输入法：重新点击输入框聚焦
                    val refocus = focusPoint ?: refocusEditablePoint(grant, s)
                    if (refocus != null) {
                        retries++
                        runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.tapCommand(s, refocus.x, refocus.y), 12_000)
                        delay(180)
                        connected = waitForImeEditor(IME_EDITOR_WAIT_MS)
                    }
                }
                val command = AdbProtocol.imeInputBroadcastCommand(s, token, ScreenTextInput.base64(text), editorAction, replace)
                var attempt = 1
                while (attempt <= IME_MAX_ATTEMPTS) {
                    if (!isGrantActive(grant)) {
                        failure = "屏幕授权已结束（本轮已结束、已到期或被停止），未执行输入；请重新发起权限申请"
                        break
                    }
                    if (attempt > 1 && !WizardImeBridge.isEditorConnected()) {
                        val refocus = focusPoint ?: refocusEditablePoint(grant, s)
                        if (refocus != null) {
                            runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.tapCommand(s, refocus.x, refocus.y), 12_000)
                            delay(160)
                        }
                        waitForImeEditor(700)
                    }
                    val broadcast = runAdbIn(grant.workspaceId, grant.conversationId, command, 12_000)
                    if (broadcast.exitCode == 0 && AdbProtocol.parseBroadcastResult(broadcast.output)) {
                        success = true
                        break
                    }
                    val bridgeMsg = WizardImeBridge.lastResultMessage().takeIf { it.isNotBlank() && it != "ok" }
                    val retryable = bridgeMsg == null ||
                        bridgeMsg.contains("没有可输入的焦点") || bridgeMsg.contains("尚未就绪")
                    val detail = bridgeMsg
                        ?: cleanOutput(broadcast.output).take(200).ifBlank { "输入广播未返回成功结果" }
                    if (!retryable || attempt >= IME_MAX_ATTEMPTS) {
                        failure = "输入法输入失败：$detail"
                        break
                    }
                    retries++
                    delay(260)
                    attempt++
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failure = "内置输入法输入异常：${t.message ?: t.javaClass.simpleName}"
        } finally {
            withContext(NonCancellable) {
                if (original != null) {
                    // 兜底从已安装列表选出的系统输入法可能未启用，恢复前先确保 enabled 再设为默认
                    runCatching {
                        runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeEnableCommand(s, original), 8_000)
                    }
                    runCatching {
                        runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.imeSetCommand(s, original), 8_000)
                    }
                    // 等待恢复生效（最多约 800ms），避免下一次输入仍落到内置输入法
                    waitForImeDefault(grant, s, original, IME_RESTORE_WAIT_MS)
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
        if (success) {
            invalidateUiSnapshot(grant.conversationId)
            val suffix = buildString {
                if (replace) append("（覆盖原内容）")
                if (editorAction != null) append("并执行编辑器动作")
                if (retries > 0) append("，重试 $retries 次")
                append("；已恢复原输入法${original?.let { "：$it" } ?: "（未找到其他系统输入法，保持内置输入法）"}")
            }
            val imeHint = defaultIme?.let { "默认输入法 $it → 自动切换内置输入法提交" } ?: "未设置默认输入法 → 使用内置输入法提交"
            return ToolOutcome("${prefix}已通过内置输入法输入 ${text.length} 个字符$suffix（$imeHint）。\n界面内容可能已变化；如需继续按 node 操作，请重新调用 action=ui。")
        }
        val reason = failure ?: "输入法输入失败"
        if (allowDirectFallback && !replace && editorAction == null && ScreenTextInput.directSupported(text)) {
            val r = runAdbIn(grant.workspaceId, grant.conversationId, AdbProtocol.inputTextCommand(s, text), 12_000)
            val out = cleanOutput(r.output)
            if (!commandFailed(r.exitCode, out)) {
                invalidateUiSnapshot(grant.conversationId)
                return ToolOutcome("内置输入法输入未成功（$reason），已自动回退为 ADB 直接输入 ${text.length} 个 ASCII 字符。\n${prefix}界面内容可能已变化；如需继续按 node 操作，请重新调用 action=ui。")
            }
            return ToolOutcome("内置输入法输入失败：$reason；自动回退直接输入也失败：${out.ifBlank { "退出码 ${r.exitCode}" }}。请确认目标输入框已聚焦（可先 tap 输入框或传 node），再重试。", true)
        }
        return ToolOutcome("$reason。请确认目标输入框已聚焦（可先 tap 输入框或传 node），再重试；可用 action=ime 查看当前默认输入法与内置输入法状态。", true)
    }

    private suspend fun waitForWizardImeDefault(grant: ScreenGrant, serialAt: String): Boolean {
        val deadline = System.currentTimeMillis() + IME_SWITCH_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (AdbProtocol.isWizardImeComponent(queryCurrentIme(grant, serialAt))) return true
            delay(90)
        }
        return AdbProtocol.isWizardImeComponent(queryCurrentIme(grant, serialAt))
    }

    private suspend fun waitForImeDefault(grant: ScreenGrant, serialAt: String, expected: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val cur = queryCurrentIme(grant, serialAt)
            if (cur != null && cur.equals(expected, ignoreCase = true)) return true
            delay(100)
        }
        return false
    }

    private suspend fun waitForImeService(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (WizardImeBridge.isServiceAttached()) return true
            delay(60)
        }
        return WizardImeBridge.isServiceAttached()
    }

    private suspend fun waitForImeEditor(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (WizardImeBridge.isEditorConnected()) return true
            delay(60)
        }
        return WizardImeBridge.isEditorConnected()
    }

    /** 没有显式 node 时，从当前 UI 树里找聚焦/可编辑节点并重新点击聚焦；没有快照时先尝试 dump。 */
    private suspend fun refocusEditablePoint(grant: ScreenGrant, serialAt: String): PointResult.Ok? {
        var snap = currentUiSnapshot(grant.conversationId)
        if (snap == null) {
            val dump = dumpUiTree(grant, serialAt)
            val dumped = dump.snapshot
            if (dumped != null) {
                storeUiSnapshot(grant, dumped)
                snap = dumped
            }
        }
        val nodes = snap?.nodes ?: return null
        val candidate = nodes.firstOrNull { it.editable && it.focused }
            ?: nodes.firstOrNull { it.editable }
            ?: return null
        val adjusted = clampTouchPoint(grant, candidate.bounds.centerX, candidate.bounds.centerY)
        val snippet = candidate.text.ifBlank { candidate.contentDesc }.take(16).replace("\n", " ")
        return PointResult.Ok(
            adjusted.x,
            adjusted.y,
            "输入框节点 [${candidate.index}]${if (snippet.isNotBlank()) " \"$snippet\"" else ""}",
        )
    }

    private suspend fun runControlCommand(grant: ScreenGrant, command: String, successText: String): ToolOutcome {
        if (!isGrantActive(grant)) return ToolOutcome("屏幕授权已结束（本轮已结束、已到期或被停止），未执行操作；请重新发起权限申请。", true)
        val s = serial ?: return ToolOutcome(screenConnectionProblem() ?: "设备未连接。", true)
        val r = ChatOverlayIsolation.withTouchPassThrough(overlayGate) { runAdbIn(grant.workspaceId, grant.conversationId, command, 12_000) }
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

    /**
     * 解析点击/长按目标：node 编号 → 界面文字/描述匹配（text/desc/target/label）→ 明确坐标 x/y。
     * 按文字匹配时如果当前没有有效 UI 树快照，会先自动 dump 一次再查找。
     */
    private suspend fun resolveTouchPoint(args: JSONObject, grant: ScreenGrant): PointResult {
        val conversationId = grant.conversationId
        val node = optIntArg(args, "node")
        if (node != null) {
            val n = currentUiSnapshot(conversationId)?.nodes?.firstOrNull { it.index == node }
                ?: return PointResult.Error("没有找到节点编号 [$node]（或 UI 树已失效）。请先调用 action=ui 重新获取 UI 树，再传 node。")
            val snippet = n.text.ifBlank { n.contentDesc }.take(16).replace("\n", " ")
            return PointResult.Ok(
                n.bounds.centerX,
                n.bounds.centerY,
                "节点 [$node]（${n.simpleClass}${if (snippet.isNotBlank()) " \"$snippet\"" else ""}）中心 (${n.bounds.centerX}, ${n.bounds.centerY})",
            )
        }
        val query = firstNonBlank(args, "target", "text", "desc", "description", "label")
        if (query != null) {
            var snapshot = currentUiSnapshot(conversationId)
            var dumpError: String? = null
            if (snapshot == null) {
                val s = serial
                if (s == null) {
                    dumpError = screenConnectionProblem() ?: "设备未连接。"
                } else {
                    val dump = dumpUiTree(grant, s)
                    val dumped = dump.snapshot
                    if (dumped != null) {
                        storeUiSnapshot(grant, dumped)
                        snapshot = dumped
                    } else {
                        dumpError = dump.failures.joinToString("；").take(200).ifBlank { "未获取到 UI 树" }
                    }
                }
            }
            if (snapshot == null) {
                return PointResult.Error("按文字/描述点击需要当前 UI 树，但获取失败：${dumpError ?: "无可用 UI 树"}。可先调用 action=ui(with_screen=true) 查看界面后改用 node 或坐标。")
            }
            return when (val found = UiHierarchyParser.lookup(snapshot, query)) {
                is UiLookupResult.Found -> {
                    val n = found.node
                    val text = n.text.ifBlank { n.contentDesc }.take(20)
                    PointResult.Ok(
                        n.bounds.centerX,
                        n.bounds.centerY,
                        "匹配「$query」的节点 [${n.index}]（${n.simpleClass}${if (text.isNotBlank()) " \"$text\"" else ""}）中心 (${n.bounds.centerX}, ${n.bounds.centerY})",
                    )
                }
                is UiLookupResult.Ambiguous -> PointResult.Error(
                    "按「$query」匹配到多个同样匹配的节点，请改用更精确的文字或传 node 编号：" +
                        found.matches.joinToString("；") { n ->
                            "[${n.index}] ${n.simpleClass} text=\"${n.text.take(16)}\" desc=\"${n.contentDesc.take(16)}\" bounds=[${n.bounds.left},${n.bounds.top}][${n.bounds.right},${n.bounds.bottom}]"
                        },
                )
                is UiLookupResult.NotFound -> PointResult.Error(
                    "当前 UI 树中没有匹配「$query」的文字或描述。可先调用 action=ui(with_screen=true) 查看界面，或改用 node 编号/屏幕坐标；也可用 action=screen 截图视觉定位。",
                )
            }
        }
        val x = optIntArg(args, "x")
        val y = optIntArg(args, "y")
        if (x == null || y == null) {
            return PointResult.Error("缺少目标：请传 x 与 y（屏幕像素）、node 编号，或 text/desc 按界面文字或描述点击；也可先调用 action=ui 后传 node 编号。")
        }
        val snapshot = currentUiSnapshot(conversationId)
        val hint = if (snapshot == null) {
            "；当前没有有效 UI 快照，建议先调用 action=ui 后优先用 node 或 text/desc 操作"
        } else {
            val nearest = UiHierarchyParser.nearestNode(snapshot, x, y)
            if (nearest != null) {
                val snippet = nearest.text.ifBlank { nearest.contentDesc }.take(16).replace("\n", " ")
                "；坐标命中最近节点 [${nearest.index}] ${nearest.simpleClass}" +
                    (if (snippet.isNotBlank()) " \"$snippet\"" else "") +
                    "，若目标是该节点请优先改用 node=${nearest.index} 或 text/desc"
            } else {
                "；当前 UI 快照附近未命中节点，建议优先用 action=ui 的 node 或 text/desc 精确定位"
            }
        }
        return PointResult.Ok(x, y, " ($x, $y)$hint")
    }

    private fun firstNonBlank(args: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val v = args.optString(key, "").trim()
            if (v.isNotEmpty()) return v
        }
        return null
    }

    private fun currentUiSnapshot(conversationId: String): UiSnapshot? = synchronized(screenLock) {
        if (uiSnapshotConversationId == conversationId) uiSnapshot else null
    }

    /** 将触摸点避让到安全区，避免误触屏幕边缘的系统手势返回/回桌面。 */
    private fun clampTouchPoint(grant: ScreenGrant, x: Int, y: Int): TouchAdjustment {
        val size = screenSize(grant) ?: return TouchAdjustment(x, y, false, "")
        val dpi = _state.value.device?.densityDpi ?: 0
        return ScreenGesturePolicy.clampPoint(x, y, size.first, size.second, dpi)
    }

    private fun clampNote(adjusted: TouchAdjustment): String =
        if (adjusted.adjusted && adjusted.note.isNotBlank()) "（${adjusted.note}）" else ""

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

    /** 外部工具（如 app.open 切换前台应用）导致界面变化时，使旧的 UI 树快照失效。 */
    fun notifyExternalUiChanged() {
        synchronized(screenLock) {
            uiSnapshot = null
            uiSnapshotConversationId = null
        }
    }

    // ---- 截图抓帧、缓存与后台采样 ----

    private suspend fun grabFrame(grant: ScreenGrant): FrameResult {
        if (!isGrantActive(grant)) return FrameResult.Error("屏幕授权已结束（本轮已结束、已到期或被停止），请重新发起权限申请。")
        return frameMutex.withLock {
            if (!isGrantActive(grant)) return@withLock FrameResult.Error("屏幕授权已结束（本轮已结束、已到期或被停止），请重新发起权限申请。")
            val result = captureFrameLocked(grant)
            if (result is FrameResult.Ok) {
                if (!isGrantActive(grant)) return@withLock FrameResult.Error("屏幕授权已结束（本轮已结束、已到期或被停止），本次截图已作废；请重新发起权限申请。")
                rememberFrame(grant, result.frame)
            }
            result
        }
    }

    private suspend fun captureFrameLocked(grant: ScreenGrant): FrameResult = ChatOverlayIsolation.withCaptureHidden(overlayGate) {
        withContext(Dispatchers.IO) {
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
    }

    private fun isPngFile(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val header = ByteArray(8)
            input.read(header) == 8 && AdbProtocol.isPng(header)
        }
    }.getOrDefault(false)

    private fun rememberFrame(grant: ScreenGrant, frame: CapturedFrame) {
        if (!isGrantActive(grant)) return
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
                    isGrantActiveLocked(grant)
                }
                val snap = _state.value
                if (!stillActive || !snap.enabled || !snap.connected) break
                if (ChatOverlayIsolation.shouldPauseBackgroundSampling(overlayGate)) {
                    // 悬浮小窗正在显示时暂停后台常驻抓帧，避免频繁隐藏/恢复小窗造成闪烁；
                    // 模型按需调用 screen 仍会通过 withCaptureHidden 隐藏小窗后抓帧。
                    delay(BACKGROUND_SAMPLE_INTERVAL_MS)
                    continue
                }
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
        private const val CLIP_LABEL = "wizard_clipboard"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PAIRED = "paired"
        private const val SCREEN_ACCESS_TIMEOUT_MS = 10 * 60 * 1000L
        private const val BACKGROUND_SAMPLE_INTERVAL_MS = 1_000L
        private const val MAX_RECENT_FRAMES = 4
        private const val IME_SWITCH_WAIT_MS = 1_500L
        private const val IME_SERVICE_WAIT_MS = 2_000L
        private const val IME_EDITOR_WAIT_MS = 1_200L
        private const val IME_RESTORE_WAIT_MS = 800L
        private const val IME_MAX_ATTEMPTS = 3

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
