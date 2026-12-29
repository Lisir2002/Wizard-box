package com.wizard.wmb.ui.overlay

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import com.wizard.wmb.MainActivity
import com.wizard.wmb.core.model.ChatLiveSnapshot
import com.wizard.wmb.core.model.LiveChatPhase
import com.wizard.wmb.core.overlay.ChatOverlayGate
import com.wizard.wmb.data.ChatLiveFeed
import com.wizard.wmb.linux.adb.AdbDeviceManager
import com.wizard.wmb.linux.adb.AdbScreenState
import com.wizard.wmb.linux.adb.ScreenAccessMode
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.system.ChatOverlayPermission
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 对话悬浮小窗的进程级控制器：
 * - 监听屏幕会话与实时对话摘要，决定何时显示/收起悬浮窗；
 * - 绑定前台服务承载窗口；
 * - 实现 [ChatOverlayGate]，在采屏/触控期间隔离小窗。
 *
 * 所有状态变更都在主线程串行执行；采屏 gate 从 ADB 的 IO 协程调用，
 * 通过主线程切回窗口线程操作 View。
 */
class ChatOverlayController(
    context: Context,
    private val adb: AdbDeviceManager,
    private val feed: ChatLiveFeed,
) : ChatOverlayGate {
    private val appContext = context.applicationContext
    private val prefs = ChatOverlayPrefs(appContext)
    private val coroutineErrorHandler = CoroutineExceptionHandler { _, t ->
        WizardLogger.e(TAG, "悬浮小窗控制器协程未捕获异常", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + coroutineErrorHandler)
    private val captureMutex = Mutex()

    private val _uiState = MutableStateFlow(
        ChatOverlayUiState(collapsed = prefs.collapsed),
    )
    val uiState: StateFlow<ChatOverlayUiState> = _uiState.asStateFlow()

    private var startedActivities = 0
    private var appInForeground = false
    private var userClosed = false
    private var sessionEndPending = false
    private var sessionEndJob: Job? = null
    private var chatWasActive = false
    private var chatResultPending = false
    private var chatResultTimeoutJob: Job? = null
    private var showRetryJob: Job? = null
    private var showFailures = 0
    private var wasScreenActive = false
    private var lastSessionConversationId: String? = null
    private var lastScreenState = AdbScreenState()
    private var lastSnapshot = ChatLiveSnapshot()
    private var permissionGranted = ChatOverlayPermission.isGranted(appContext)
    private var serviceRequested = false
    private var serviceStartFailures = 0
    private var serviceRetryJob: Job? = null
    private var permissionOpListener: AppOpsManager.OnOpChangedListener? = null

    @Volatile
    private var wantedVisible = false

    @Volatile
    private var host: ChatOverlayHost? = null

    @Volatile
    private var captureInFlight = false

    @Volatile
    override var isVisible: Boolean = false
        private set

    private var syncing = false
    private var syncAgain = false
    private var lastFallbackLine: String? = null
    private var lastShowFailed = false

    init {
        adb.overlayGate = this
        registerPermissionObserver()
        scope.launch {
            combine(adb.screenState, feed.snapshot) { screen, snapshot -> screen to snapshot }
                .collect { (screen, snapshot) ->
                    try {
                        onState(screen, snapshot)
                    } catch (t: Throwable) {
                        WizardLogger.e(TAG, "处理屏幕/对话状态失败", t)
                    }
                }
        }
    }

    // ---- 权限变化监听与 Activity 前后台 ----

    private fun registerPermissionObserver() {
        runCatching {
            val ops = appContext.getSystemService(AppOpsManager::class.java) ?: return@runCatching
            val listener = object : AppOpsManager.OnOpChangedListener {
                override fun onOpChanged(op: String?, packageName: String?) {
                    if (!packageName.isNullOrEmpty() && packageName != appContext.packageName) return
                    scope.launch { refreshPermission("appops:${op.orEmpty()}") }
                }
            }
            ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, appContext.packageName, listener)
            permissionOpListener = listener
            WizardLogger.i(TAG, "已注册悬浮窗权限变化监听")
        }.onFailure {
            WizardLogger.w(TAG, "注册悬浮窗权限监听失败，将依赖界面恢复刷新：${it.message}", it)
        }
    }

    /** 系统悬浮窗权限变化（系统设置页切换授权、AppOps 回调、返回界面恢复）后刷新状态并同步窗口。 */
    private fun refreshPermission(trigger: String) {
        val granted = ChatOverlayPermission.isGranted(appContext)
        val changed = granted != permissionGranted
        permissionGranted = granted
        if (changed) {
            WizardLogger.i(TAG, "悬浮窗权限变化：granted=$granted（$trigger）")
            if (granted) resetServiceRetry()
        }
        requestSync()
    }

    fun onActivityStarted() {
        startedActivities += 1
        if (startedActivities == 1) onAppForegrounded()
    }

    /** 从系统权限页返回等场景：onActivityStarted 可能只在首次进入触发，恢复时必须再核对权限。 */
    fun onActivityResumed() {
        appInForeground = startedActivities > 0
        refreshPermission("activity_resumed")
    }

    fun onActivityStopped() {
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
        if (startedActivities == 0) {
            scope.launch {
                // 配置变更/页面切换会短暂停掉 Activity，稍等确认真的退到后台再弹小窗
                delay(260)
                if (startedActivities == 0) onAppBackgrounded()
            }
        }
    }

    private fun onAppForegrounded() {
        appInForeground = true
        permissionGranted = ChatOverlayPermission.isGranted(appContext)
        resetServiceRetry()
        resetShowRetry()
        sessionEndJob?.cancel()
        sessionEndJob = null
        sessionEndPending = false
        clearChatResultPending()
        WizardLogger.i(TAG, "应用回到前台，悬浮窗权限=$permissionGranted")
        requestSync()
    }

    private fun onAppBackgrounded() {
        appInForeground = false
        permissionGranted = ChatOverlayPermission.isGranted(appContext)
        WizardLogger.i(
            TAG,
            "应用退到后台：权限=$permissionGranted，屏幕会话=${lastScreenState.activeMode != ScreenAccessMode.NONE}，" +
                "对话活跃=${ChatOverlayPolicy.isChatActive(lastSnapshot)}，结果保持=$chatResultPending，" +
                "服务已请求=$serviceRequested，宿主=${host != null}，窗口可见=$isVisible",
        )
        requestSync()
    }

    // ---- 状态汇聚 ----

    private fun onState(screen: AdbScreenState, snapshot: ChatLiveSnapshot) {
        val active = screen.activeMode != ScreenAccessMode.NONE
        val chatActive = ChatOverlayPolicy.isChatActive(snapshot)
        val wasChatActive = chatWasActive
        if (active) {
            val conversationId = screen.activeConversationId
            if (!wasScreenActive || (conversationId != null && conversationId != lastSessionConversationId)) {
                userClosed = false
                sessionEndPending = false
                sessionEndJob?.cancel()
                sessionEndJob = null
            }
            wasScreenActive = true
            lastSessionConversationId = conversationId
            permissionGranted = ChatOverlayPermission.isGranted(appContext)
            if (ChatOverlayPolicy.shouldKeepService(
                    permissionGranted,
                    screenActive = true,
                    sessionEndPending = sessionEndPending,
                    userClosed = userClosed,
                    chatNeedsOverlay = chatActive || chatResultPending,
                )
            ) {
                ensureServiceStarted("screen_active")
            }
        } else if (wasScreenActive) {
            wasScreenActive = false
            lastSessionConversationId = null
            if (userClosed) {
                sessionEndPending = false
            } else if (ChatOverlayPolicy.onSessionEnded(snapshot.generating) == ChatOverlayPolicy.SessionEndAction.Keep) {
                sessionEndPending = true
            } else {
                sessionEndPending = false
            }
        } else if (sessionEndPending && !snapshot.generating) {
            scheduleSessionEndHide()
        }
        if (chatActive) {
            if (ChatOverlayPolicy.shouldResetUserClosed(wasChatActive, chatActive)) {
                // 新的一轮对话生成开始：解除本轮关闭抑制与上一轮完成结果保持
                userClosed = false
                clearChatResultPending()
            }
            chatResultPending = false
            permissionGranted = ChatOverlayPermission.isGranted(appContext)
            if (ChatOverlayPolicy.shouldKeepService(
                    permissionGranted,
                    screenActive = active,
                    sessionEndPending = sessionEndPending,
                    userClosed = userClosed,
                    chatNeedsOverlay = true,
                )
            ) {
                ensureServiceStarted("chat_active")
            }
        } else if (wasChatActive) {
            // 后台自然结束（Done/Error）：保持小窗显示结果，直到用户返回/关闭或应用回到前台
            if (ChatOverlayPolicy.shouldKeepChatResult(
                    wasChatActive = wasChatActive,
                    chatActive = chatActive,
                    phase = snapshot.phase,
                    appInForeground = appInForeground,
                    userClosed = userClosed,
                )
            ) {
                chatResultPending = true
                scheduleChatResultTimeout()
                WizardLogger.i(TAG, "对话在后台结束（${snapshot.phase.label}），保持悬浮小窗展示结果")
            } else {
                chatResultPending = false
            }
        }
        chatWasActive = chatActive
        lastScreenState = screen
        lastSnapshot = snapshot
        requestSync()
    }

    private fun clearChatResultPending() {
        chatResultPending = false
        cancelChatResultTimeout()
    }

    private fun cancelChatResultTimeout() {
        chatResultTimeoutJob?.cancel()
        chatResultTimeoutJob = null
    }

    private fun scheduleChatResultTimeout() {
        cancelChatResultTimeout()
        chatResultTimeoutJob = scope.launch {
            delay(CHAT_RESULT_KEEP_TIMEOUT_MS)
            chatResultTimeoutJob = null
            if (chatResultPending && !ChatOverlayPolicy.isChatActive(lastSnapshot)) {
                WizardLogger.i(TAG, "对话结果保持超时，自动收起悬浮小窗")
                chatResultPending = false
                requestSync()
            }
        }
    }

    private fun scheduleSessionEndHide() {
        if (sessionEndJob?.isActive == true) return
        sessionEndJob = scope.launch {
            delay(SESSION_END_HIDE_DELAY_MS)
            if (sessionEndPending && !lastSnapshot.generating) {
                sessionEndPending = false
                requestSync()
            }
        }
    }

    private fun requestSync() {
        if (syncing) {
            syncAgain = true
            return
        }
        scope.launch {
            syncing = true
            try {
                do {
                    syncAgain = false
                    try {
                        syncWindowNow()
                    } catch (t: Throwable) {
                        WizardLogger.e(TAG, "同步悬浮小窗状态失败", t)
                    }
                } while (syncAgain)
            } finally {
                syncing = false
            }
        }
    }

    private suspend fun syncWindowNow() {
        val hasPermission = ChatOverlayPermission.isGranted(appContext)
        permissionGranted = hasPermission
        val active = lastScreenState.activeMode != ScreenAccessMode.NONE
        val chatActive = ChatOverlayPolicy.isChatActive(lastSnapshot)
        val chatNeedsOverlay = chatActive || chatResultPending
        val keepForSession = ChatOverlayPolicy.shouldKeepService(
            hasPermission = hasPermission,
            screenActive = active,
            sessionEndPending = sessionEndPending,
            userClosed = userClosed,
            chatNeedsOverlay = chatNeedsOverlay,
        )
        if (!keepForSession) {
            hideWindowIfNeeded("无需保持对话/屏幕会话")
            resetShowRetry()
            if (serviceRequested) stopOverlayService()
            cancelServiceRetry()
            lastShowFailed = false
            updateFallbackLine()
            publishUiState()
            return
        }
        if (ChatOverlayPolicy.canStartForegroundService(canStartServiceNow(), serviceRequested, host != null)) {
            ensureServiceStarted("sync")
        } else if (!serviceRequested && host == null) {
            WizardLogger.i(
                TAG,
                "应用在后台且宿主未绑定，不发起新的前台服务启动，仅保留已有服务/通知降级（sync）",
            )
        }
        val shouldShow = ChatOverlayPolicy.shouldAutoShow(
            hasPermission = hasPermission,
            screenActive = active || sessionEndPending,
            appInForeground = appInForeground,
            userClosed = userClosed,
            chatNeedsOverlay = chatNeedsOverlay,
        )
        if (!shouldShow) {
            hideWindowIfNeeded("应用在前台或用户已关闭")
            resetShowRetry()
            lastShowFailed = false
        } else {
            wantedVisible = true
            val activeHost = host
            if (activeHost == null) {
                WizardLogger.i(
                    TAG,
                    "等待悬浮小窗宿主绑定后显示：chatActive=$chatActive chatResult=$chatResultPending " +
                        "screenActive=$active serviceRequested=$serviceRequested",
                )
            } else if (isVisible) {
                resetShowRetry()
                lastShowFailed = false
            } else if (!captureInFlight) {
                val error = OverlayHostGuard.show(activeHost, prefs.collapsed, prefs.edge, prefs.yRatio)
                if (error == null) {
                    isVisible = true
                    lastShowFailed = false
                    resetShowRetry()
                    WizardLogger.i(TAG, "悬浮小窗已显示（chatActive=$chatActive chatResult=$chatResultPending）")
                } else {
                    isVisible = false
                    lastShowFailed = true
                    showFailures += 1
                    WizardLogger.e(TAG, "显示悬浮小窗失败（第 $showFailures 次，保留前台服务并自动重试）", error)
                    scheduleShowRetry()
                }
            }
        }
        updateFallbackLine()
        publishUiState()
    }

    private suspend fun hideWindowIfNeeded(reason: String) {
        if (!wantedVisible && !isVisible) return
        val activeHost = host
        if (activeHost != null) {
            OverlayHostGuard.hide(activeHost)?.let {
                WizardLogger.w(TAG, "收起悬浮小窗失败（$reason）：${it.message}", it)
            }
        }
        wantedVisible = false
        isVisible = false
        WizardLogger.i(TAG, "悬浮小窗已收起（$reason）")
    }

    private fun resetShowRetry() {
        showRetryJob?.cancel()
        showRetryJob = null
        showFailures = 0
    }

    private fun scheduleShowRetry() {
        if (showRetryJob?.isActive == true) return
        val delayMs = ChatOverlayPolicy.nextShowRetryDelayMs(showFailures)
        WizardLogger.i(TAG, "${delayMs}ms 后重试显示悬浮小窗（已失败 $showFailures 次）")
        showRetryJob = scope.launch {
            delay(delayMs)
            showRetryJob = null
            requestSync()
        }
    }

    private fun ensureServiceStarted(reason: String) {
        if (serviceRequested || host != null) {
            if (host != null) serviceRequested = true
            return
        }
        if (serviceRetryJob?.isActive == true) return
        val foregroundForService = canStartServiceNow()
        if (!ChatOverlayPolicy.canStartForegroundService(foregroundForService, serviceRequested, host != null)) {
            WizardLogger.w(
                TAG,
                "应用在后台，跳过启动悬浮小窗前台服务（$reason，foreground=$foregroundForService，" +
                    "appInForeground=$appInForeground，startedActivities=$startedActivities，" +
                    "serviceRequested=$serviceRequested，host=${host != null}），保留已有服务/通知降级",
            )
            return
        }
        if (!ChatOverlayPolicy.canAttemptServiceStart(serviceStartFailures)) {
            WizardLogger.w(TAG, "悬浮小窗前台服务已连续失败 $serviceStartFailures 次，暂停尝试（$reason）")
            return
        }
        val intent = Intent(appContext, ChatOverlayService::class.java)
            .setAction(ChatOverlayService.ACTION_PREPARE)
        WizardLogger.i(
            TAG,
            "准备启动悬浮小窗前台服务（$reason，foreground=$appInForeground，" +
                "startedActivities=$startedActivities，第 ${serviceStartFailures + 1} 次尝试）",
        )
        runCatching { ChatOverlayService.start(appContext, intent) }
            .onSuccess {
                serviceRequested = true
                WizardLogger.i(TAG, "已请求启动悬浮小窗前台服务（$reason）")
            }
            .onFailure { t ->
                serviceRequested = false
                val kind = classifyServiceStartFailure(t)
                WizardLogger.e(
                    TAG,
                    "启动悬浮小窗前台服务失败（$reason，分类=$kind，foreground=$appInForeground，" +
                        "serviceRequested=$serviceRequested，host=${host != null}）",
                    t,
                )
                noteServiceFailure("启动前台服务异常（$reason/$kind）")
            }
    }

    /** 只有应用确实在前台且有活跃 Activity 时才允许新起前台服务，避免退后台瞬间的 260ms 窗口触发后台启动限制。 */
    private fun canStartServiceNow(): Boolean = appInForeground && startedActivities > 0

    private fun classifyServiceStartFailure(t: Throwable): String = when {
        t is SecurityException -> "安全/权限限制"
        t.javaClass.simpleName.contains("ForegroundServiceStartNotAllowed") -> "Android 12+ 后台启动前台服务受限"
        t is IllegalStateException -> "服务启动状态异常"
        else -> "其他异常"
    }

    private fun stopOverlayService() {
        serviceRequested = false
        runCatching { appContext.stopService(Intent(appContext, ChatOverlayService::class.java)) }
            .onFailure { WizardLogger.w(TAG, "停止悬浮小窗服务失败：${it.message}", it) }
    }

    private fun resetServiceRetry() {
        serviceRetryJob?.cancel()
        serviceRetryJob = null
        serviceStartFailures = 0
    }

    private fun cancelServiceRetry() {
        serviceRetryJob?.cancel()
        serviceRetryJob = null
    }

    private fun serviceWantedNow(): Boolean {
        val active = lastScreenState.activeMode != ScreenAccessMode.NONE
        return ChatOverlayPolicy.shouldKeepService(
            hasPermission = ChatOverlayPermission.isGranted(appContext),
            screenActive = active,
            sessionEndPending = sessionEndPending,
            userClosed = userClosed,
            chatNeedsOverlay = ChatOverlayPolicy.isChatActive(lastSnapshot) || chatResultPending,
        )
    }

    /** 服务启动/提升前台失败：记录原因，保持通知栏降级，按退避重试避免永久卡死。 */
    private fun noteServiceFailure(reason: String) {
        serviceRequested = false
        val attempt = serviceStartFailures + 1
        WizardLogger.w(TAG, "悬浮小窗前台服务不可用（第 $attempt 次）：$reason")
        serviceStartFailures = attempt
        lastShowFailed = true
        updateFallbackLine()
        if (ChatOverlayPolicy.canAttemptServiceStart(serviceStartFailures) && serviceWantedNow()) {
            scheduleServiceRetry(reason)
        } else if (serviceWantedNow()) {
            WizardLogger.e(TAG, "对话/屏幕会话仍在进行，悬浮小窗服务多次失败，已降级为通知栏进度显示")
        }
    }

    private fun scheduleServiceRetry(reason: String) {
        if (serviceRetryJob?.isActive == true) return
        val delayMs = ChatOverlayPolicy.nextServiceRetryDelayMs(serviceStartFailures)
        WizardLogger.i(TAG, "${delayMs}ms 后重试启动悬浮小窗服务（$reason）")
        serviceRetryJob = scope.launch {
            delay(delayMs)
            serviceRetryJob = null
            if (!serviceWantedNow()) return@launch
            ensureServiceStarted("retry#$serviceStartFailures")
            requestSync()
        }
    }

    /** 服务在提升前台/绑定宿主时失败，主动回报控制器以进入退避重试与降级通知。 */
    fun onServiceStartFailed(instance: ChatOverlayHost, reason: String, cause: Throwable? = null) {
        if (host != null && host !== instance) return
        host = null
        isVisible = false
        wantedVisible = false
        resetShowRetry()
        if (cause != null) {
            WizardLogger.e(TAG, "悬浮小窗服务启动失败：$reason", cause)
        } else {
            WizardLogger.w(TAG, "悬浮小窗服务启动失败：$reason")
        }
        noteServiceFailure("服务启动失败：$reason")
        requestSync()
    }

    /** 服务销毁（无论是否已成功绑定宿主）都重置宿主状态；若会话仍需小窗则安排重试。 */
    fun onServiceDestroyed(instance: ChatOverlayHost) {
        if (host != null && host !== instance) {
            WizardLogger.w(TAG, "忽略旧悬浮小窗服务销毁回调")
            return
        }
        val hadHost = host === instance
        val retryPending = serviceRetryJob?.isActive == true
        host = null
        isVisible = false
        wantedVisible = false
        serviceRequested = false
        resetShowRetry()
        WizardLogger.i(TAG, "悬浮小窗服务已销毁（hadHost=$hadHost, retryPending=$retryPending）")
        if (serviceWantedNow() && !retryPending) {
            noteServiceFailure("前台服务被销毁")
        } else if (!serviceWantedNow()) {
            lastShowFailed = false
        }
        updateFallbackLine()
        publishUiState()
        requestSync()
    }

    private fun updateFallbackLine() {
        val active = lastScreenState.activeMode != ScreenAccessMode.NONE
        val fallback = active && (!permissionGranted || !serviceRequested || host == null || lastShowFailed)
        val line = if (fallback) {
            val snapshot = lastSnapshot
            buildString {
                append(snapshot.phase.label)
                snapshot.toolSummary?.takeIf { it.isNotBlank() && it != snapshot.phase.label }?.let {
                    append(" · ").append(it.take(28))
                }
                if (snapshot.elapsedMs >= 1000L) {
                    append(" · ").append(snapshot.elapsedMs / 1000L).append("s")
                }
            }
        } else {
            null
        }
        if (line != lastFallbackLine) {
            lastFallbackLine = line
            adb.setScreenLiveLine(line)
        }
    }

    private fun publishUiState() {
        val visible = wantedVisible && isVisible && host != null && !captureInFlight
        _uiState.value = ChatOverlayUiState(
            visible = visible,
            collapsed = prefs.collapsed,
            snapshot = lastSnapshot,
            screenMode = lastScreenState.activeMode,
            screenActive = lastScreenState.activeMode != ScreenAccessMode.NONE || sessionEndPending,
            capturing = captureInFlight,
            hasPermission = permissionGranted,
            chatActive = ChatOverlayPolicy.isChatActive(lastSnapshot),
            chatResultPending = chatResultPending,
            showFailed = lastShowFailed && wantedVisible && !isVisible,
        )
    }

    // ---- 宿主回调与用户动作 ----

    fun attachHost(host: ChatOverlayHost) {
        resetServiceRetry()
        resetShowRetry()
        this.host = host
        serviceRequested = true
        serviceStartFailures = 0
        lastShowFailed = false
        WizardLogger.i(TAG, "悬浮小窗服务已绑定宿主")
        publishUiState()
        requestSync()
    }

    fun detachHost(host: ChatOverlayHost) {
        onServiceDestroyed(host)
    }

    fun toggleCollapse() {
        prefs.collapsed = !prefs.collapsed
        publishUiState()
        val collapsed = prefs.collapsed
        scope.launch {
            val activeHost = host
            if (wantedVisible && activeHost != null) {
                runCatching { activeHost.setCollapsed(collapsed) }
                    .onFailure { WizardLogger.w(TAG, "切换悬浮小窗形态失败：${it.message}", it) }
            }
        }
    }

    fun onWindowMoved(edge: ChatOverlayPolicy.SnapEdge, yRatio: Float) {
        prefs.edge = edge
        prefs.yRatio = yRatio
    }

    fun returnToApp() {
        appInForeground = true
        clearChatResultPending()
        scope.launch {
            hideWindowIfNeeded("返回应用")
            requestSync()
        }
        val intent = Intent(appContext, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        runCatching { appContext.startActivity(intent) }
            .onFailure {
                appInForeground = false
                WizardLogger.w(TAG, "从悬浮小窗返回应用失败：${it.message}", it)
                requestSync()
            }
    }

    fun stopScreenSession() {
        userClosed = true
        sessionEndPending = false
        sessionEndJob?.cancel()
        sessionEndJob = null
        clearChatResultPending()
        adb.revokeScreenAccess("用户从小窗停止了屏幕会话")
        requestSync()
    }

    /** 用户主动关闭本次小窗：当前屏幕会话期间不再自动弹出，直到新会话开始。 */
    fun closeOverlay() {
        userClosed = true
        sessionEndPending = false
        sessionEndJob?.cancel()
        sessionEndJob = null
        clearChatResultPending()
        resetShowRetry()
        requestSync()
    }

    // ---- ChatOverlayGate：模型采屏与触控隔离 ----

    override suspend fun <T> withCaptureHidden(block: suspend () -> T): T {
        val activeHost = host
        if (activeHost == null || !wantedVisible || !isVisible) return block()
        return captureMutex.withLock {
            val lockedHost = host
            if (lockedHost == null || !wantedVisible || !isVisible) return@withLock block()
            captureInFlight = true
            isVisible = false
            publishUiState()
            try {
                runCatching { lockedHost.setCaptureHidden(true) }
                    .onFailure { WizardLogger.w(TAG, "隐藏悬浮小窗用于采屏失败：${it.message}", it) }
                block()
            } finally {
                withContext(NonCancellable) {
                    runCatching { lockedHost.setCaptureHidden(false) }
                        .onFailure { WizardLogger.w(TAG, "恢复悬浮小窗显示失败：${it.message}", it) }
                    captureInFlight = false
                    // 只有窗口确实曾显示、仍被需要且宿主未变时才恢复可见，不能把未真正显示的窗口误标为可见
                    isVisible = ChatOverlayPolicy.canRestoreVisibleAfterCapture(
                        wantedVisible = wantedVisible,
                        sameHost = host === lockedHost,
                        lastShowFailed = lastShowFailed,
                    )
                    publishUiState()
                }
            }
        }
    }

    override suspend fun <T> withTouchPassThrough(block: suspend () -> T): T {
        val activeHost = host
        if (activeHost == null || !wantedVisible) return block()
        runCatching { activeHost.setTouchable(false) }
            .onFailure { WizardLogger.w(TAG, "悬浮小窗触控穿透设置失败：${it.message}", it) }
        return try {
            block()
        } finally {
            withContext(NonCancellable) {
                runCatching { activeHost.setTouchable(true) }
                    .onFailure { WizardLogger.w(TAG, "恢复悬浮小窗触控失败：${it.message}", it) }
            }
        }
    }

    companion object {
        private const val TAG = "ChatOverlayController"
        internal const val SESSION_END_HIDE_DELAY_MS = 600L
        internal const val CHAT_RESULT_KEEP_TIMEOUT_MS = 5 * 60 * 1000L
    }
}
