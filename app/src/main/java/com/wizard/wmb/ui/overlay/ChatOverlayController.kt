package com.wizard.wmb.ui.overlay

import android.content.Context
import android.content.Intent
import com.wizard.wmb.MainActivity
import com.wizard.wmb.core.model.ChatLiveSnapshot
import com.wizard.wmb.core.overlay.ChatOverlayGate
import com.wizard.wmb.data.ChatLiveFeed
import com.wizard.wmb.linux.adb.AdbDeviceManager
import com.wizard.wmb.linux.adb.AdbScreenState
import com.wizard.wmb.linux.adb.ScreenAccessMode
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.system.ChatOverlayPermission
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
 * 通过主线程 handler 切回窗口线程操作 View。
 */
class ChatOverlayController(
    context: Context,
    private val adb: AdbDeviceManager,
    private val feed: ChatLiveFeed,
) : ChatOverlayGate {
    private val appContext = context.applicationContext
    private val prefs = ChatOverlayPrefs(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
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
    private var wasScreenActive = false
    private var lastSessionConversationId: String? = null
    private var lastScreenState = AdbScreenState()
    private var lastSnapshot = ChatLiveSnapshot()
    private var permissionGranted = ChatOverlayPermission.isGranted(appContext)
    private var serviceRequested = false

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

    init {
        adb.overlayGate = this
        scope.launch {
            combine(adb.screenState, feed.snapshot) { screen, snapshot -> screen to snapshot }
                .collect { (screen, snapshot) -> onState(screen, snapshot) }
        }
    }

    // ---- Activity 前后台 ----

    fun onActivityStarted() {
        startedActivities += 1
        if (startedActivities == 1) onAppForegrounded()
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
        sessionEndJob?.cancel()
        sessionEndJob = null
        sessionEndPending = false
        requestSync()
    }

    private fun onAppBackgrounded() {
        appInForeground = false
        permissionGranted = ChatOverlayPermission.isGranted(appContext)
        requestSync()
    }

    // ---- 状态汇聚 ----

    private fun onState(screen: AdbScreenState, snapshot: ChatLiveSnapshot) {
        val active = screen.activeMode != ScreenAccessMode.NONE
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
            if (permissionGranted && appInForeground && !userClosed) ensureServiceStarted()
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
        lastScreenState = screen
        lastSnapshot = snapshot
        requestSync()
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
                    syncWindowNow()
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
        val keepForSession = hasPermission && !userClosed && (active || sessionEndPending)
        if (!keepForSession) {
            if (wantedVisible || isVisible) {
                try {
                    host?.hideWindow()
                } catch (t: Throwable) {
                    WizardLogger.w(TAG, "隐藏悬浮小窗失败：${t.message}")
                }
                wantedVisible = false
                isVisible = false
            }
            if (serviceRequested) stopOverlayService()
            updateFallbackLine()
            publishUiState()
            return
        }
        if (appInForeground && !serviceRequested) ensureServiceStarted()
        val shouldShow = ChatOverlayPolicy.shouldAutoShow(
            hasPermission = hasPermission,
            screenActive = true,
            appInForeground = appInForeground,
            userClosed = userClosed,
        )
        if (!shouldShow) {
            if (wantedVisible) {
                try {
                    host?.hideWindow()
                } catch (t: Throwable) {
                    WizardLogger.w(TAG, "收起悬浮小窗失败：${t.message}")
                }
                wantedVisible = false
                isVisible = false
            }
        } else {
            wantedVisible = true
            val activeHost = host
            if (activeHost != null && !isVisible && !captureInFlight) {
                try {
                    activeHost.showWindow(prefs.collapsed, prefs.edge, prefs.yRatio)
                    isVisible = true
                } catch (t: Throwable) {
                    WizardLogger.w(TAG, "显示悬浮小窗失败：${t.message}")
                    isVisible = false
                }
            }
        }
        updateFallbackLine()
        publishUiState()
    }

    private fun ensureServiceStarted() {
        if (serviceRequested) return
        val intent = Intent(appContext, ChatOverlayService::class.java)
            .setAction(ChatOverlayService.ACTION_PREPARE)
        val ok = runCatching { ChatOverlayService.start(appContext, intent) }
            .onFailure { WizardLogger.w(TAG, "启动悬浮小窗服务失败：${it.message}") }
            .isSuccess
        if (ok) serviceRequested = true
    }

    private fun stopOverlayService() {
        serviceRequested = false
        runCatching { appContext.stopService(Intent(appContext, ChatOverlayService::class.java)) }
    }

    private fun updateFallbackLine() {
        val active = lastScreenState.activeMode != ScreenAccessMode.NONE
        val fallback = active && (!permissionGranted || !serviceRequested || host == null)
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
        )
    }

    // ---- 宿主回调与用户动作 ----

    fun attachHost(host: ChatOverlayHost) {
        this.host = host
        serviceRequested = true
        publishUiState()
        requestSync()
    }

    fun detachHost(host: ChatOverlayHost) {
        if (this.host !== host) return
        this.host = null
        isVisible = false
        serviceRequested = false
        publishUiState()
        if (wantedVisible) requestSync()
    }

    fun toggleCollapse() {
        prefs.collapsed = !prefs.collapsed
        publishUiState()
        val collapsed = prefs.collapsed
        scope.launch {
            val activeHost = host
            if (wantedVisible && activeHost != null) {
                try {
                    activeHost.setCollapsed(collapsed)
                } catch (t: Throwable) {
                    WizardLogger.w(TAG, "切换悬浮小窗形态失败：${t.message}")
                }
            }
        }
    }

    fun onWindowMoved(edge: ChatOverlayPolicy.SnapEdge, yRatio: Float) {
        prefs.edge = edge
        prefs.yRatio = yRatio
    }

    fun returnToApp() {
        appInForeground = true
        scope.launch {
            if (wantedVisible || isVisible) {
                try {
                    host?.hideWindow()
                } catch (t: Throwable) {
                    WizardLogger.w(TAG, "返回应用时收起小窗失败：${t.message}")
                }
                wantedVisible = false
                isVisible = false
            }
            requestSync()
        }
        val intent = Intent(appContext, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        runCatching { appContext.startActivity(intent) }
            .onFailure {
                appInForeground = false
                WizardLogger.w(TAG, "从悬浮小窗返回应用失败：${it.message}")
                requestSync()
            }
    }

    fun stopScreenSession() {
        userClosed = true
        sessionEndPending = false
        sessionEndJob?.cancel()
        sessionEndJob = null
        adb.revokeScreenAccess("用户从小窗停止了屏幕会话")
        requestSync()
    }

    /** 用户主动关闭本次小窗：当前屏幕会话期间不再自动弹出，直到新会话开始。 */
    fun closeOverlay() {
        userClosed = true
        sessionEndPending = false
        sessionEndJob?.cancel()
        sessionEndJob = null
        requestSync()
    }

    // ---- ChatOverlayGate：模型采屏与触控隔离 ----

    override suspend fun <T> withCaptureHidden(block: suspend () -> T): T {
        val activeHost = host
        if (activeHost == null || !wantedVisible) return block()
        return captureMutex.withLock {
            val lockedHost = host
            if (lockedHost == null || !wantedVisible) return@withLock block()
            captureInFlight = true
            isVisible = false
            publishUiState()
            try {
                lockedHost.setCaptureHidden(true)
                block()
            } finally {
                withContext(NonCancellable) {
                    try {
                        lockedHost.setCaptureHidden(false)
                    } catch (t: Throwable) {
                        WizardLogger.w(TAG, "恢复悬浮小窗显示失败：${t.message}")
                    }
                    captureInFlight = false
                    isVisible = wantedVisible && host === lockedHost
                    publishUiState()
                }
            }
        }
    }

    override suspend fun <T> withTouchPassThrough(block: suspend () -> T): T {
        val activeHost = host
        if (activeHost == null || !wantedVisible) return block()
        try {
            activeHost.setTouchable(false)
        } catch (t: Throwable) {
            WizardLogger.w(TAG, "悬浮小窗触控穿透设置失败：${t.message}")
        }
        return try {
            block()
        } finally {
            withContext(NonCancellable) {
                try {
                    activeHost.setTouchable(true)
                } catch (t: Throwable) {
                    WizardLogger.w(TAG, "恢复悬浮小窗触控失败：${t.message}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "ChatOverlayController"
        internal const val SESSION_END_HIDE_DELAY_MS = 600L
    }
}
