package com.wizard.wmb.ui.overlay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.wizard.wmb.MainActivity
import com.wizard.wmb.R
import com.wizard.wmb.util.NotificationCompatUtil
import com.wizard.wmb.WizardApp
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.ui.theme.Appearance
import com.wizard.wmb.ui.theme.LocalAppFont
import com.wizard.wmb.ui.theme.LocalFontScale
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.ThemeMode
import com.wizard.wmb.ui.theme.WizardTheme
import com.wizard.wmb.ui.theme.readAppearance
import com.wizard.wmb.ui.theme.tokens
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * 对话悬浮小窗前台服务：承载 TYPE_APPLICATION_OVERLAY 窗口与 Compose 内容，
 * 同时提供通知栏动作（返回应用 / 停止屏幕会话 / 关闭小窗）。
 *
 * 服务在屏幕会话激活且应用仍在前台时预启动待命，退到后台再显示窗口，
 * 避免 Android 12+ 的后台启动前台服务限制。
 */
class ChatOverlayService : Service(), ChatOverlayHost {
    private lateinit var controller: ChatOverlayController
    private val coroutineErrorHandler = CoroutineExceptionHandler { _, t ->
        WizardLogger.e(TAG, "悬浮小窗服务协程未捕获异常", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + coroutineErrorHandler)
    private val windowManager: WindowManager by lazy { getSystemService(WindowManager::class.java) }
    private var notificationJob: Job? = null
    private var foregroundStarted = false
    private var lastNotificationText: String? = null
    private var hostAttached = false

    private var rootContainer: DraggableOverlayContainer? = null
    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentCollapsed = false
    private var dragX = 0f
    private var dragY = 0f
    private var captureHidden = false
    private var touchBlocked = false
    private var clamping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        WizardLogger.i(TAG, "悬浮小窗服务创建")
        controller = (application as WizardApp).container.repository.chatOverlayController
        runCatching { ensureNotificationChannel() }
            .onFailure { WizardLogger.e(TAG, "创建悬浮小窗通知渠道失败", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 契约优先：只要服务被 startForegroundService 拉起，无论 action 是 PREPARE/DISMISS/STOP_SCREEN/null，
        // 第一件事必须先调用 startForeground()，不能先做日志或分发动作导致 FGS 超时崩溃。
        if (!promoteToForeground()) {
            return START_NOT_STICKY
        }
        val action = intent?.action ?: "null"
        WizardLogger.i(TAG, "收到服务启动命令 action=$action startId=$startId")
        when (intent?.action) {
            ACTION_DISMISS -> {
                controller.closeOverlay()
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_STOP_SCREEN -> {
                controller.stopScreenSession()
                return START_NOT_STICKY
            }
            else -> {
                val attach = runCatching { attachHostIfNeeded() }
                attach.exceptionOrNull()?.let { t ->
                    val reason = t.message ?: t.javaClass.simpleName
                    WizardLogger.e(TAG, "绑定悬浮小窗宿主失败：$reason", t)
                    runCatching { controller.onServiceStartFailed(this, reason, t) }
                        .onFailure { WizardLogger.e(TAG, "回报宿主绑定失败状态异常", it) }
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        WizardLogger.i(TAG, "悬浮小窗服务销毁（hostAttached=$hostAttached, foreground=$foregroundStarted）")
        notificationJob?.cancel()
        notificationJob = null
        hostAttached = false
        runCatching { controller.onServiceDestroyed(this) }
            .onFailure { WizardLogger.e(TAG, "通知控制器服务销毁失败", it) }
        scope.cancel()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onFailure { WizardLogger.w(TAG, "停止前台通知失败：${it.message}", it) }
        foregroundStarted = false
        super.onDestroy()
    }

    // ---- 前台通知 ----

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "对话悬浮小窗",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
    }

    /**
     * 极简、绝不向调用方抛异常的前台提升路径：
     * 完整通知 → 最小通知兜底 → 仍失败则捕获完整异常并立即 stopForeground + stopSelf，避免留下 FGS 超时。
     */
    private fun promoteToForeground(): Boolean {
        if (foregroundStarted) return true
        return try {
            val ui = runCatching { controller.uiState.value }.getOrElse { ChatOverlayUiState() }
            runCatching { ensureNotificationChannel() }
                .onFailure { WizardLogger.w(TAG, "提升前台前确保通知渠道失败：${it.message}", it) }
            val fullNotification = runCatching { buildNotification(ui) }
                .onFailure { WizardLogger.e(TAG, "构建悬浮小窗完整前台通知失败，改用最小通知", it) }
                .getOrNull()
            if (fullNotification != null) {
                val startError = startForegroundSafe(fullNotification)
                if (startError == null) {
                    foregroundStarted = true
                    lastNotificationText = runCatching { notificationText(ui) }.getOrDefault(MINIMAL_NOTIFICATION_TEXT)
                    WizardLogger.i(TAG, "悬浮小窗前台服务已就绪")
                    return true
                }
                WizardLogger.e(TAG, "使用完整通知调用 startForeground 失败，改用最小通知", startError)
            }
            val minimal = runCatching { buildMinimalNotification() }
                .onFailure { WizardLogger.e(TAG, "构建悬浮小窗最小前台通知失败", it) }
                .getOrNull()
            if (minimal != null) {
                val minimalError = startForegroundSafe(minimal)
                if (minimalError == null) {
                    foregroundStarted = true
                    lastNotificationText = MINIMAL_NOTIFICATION_TEXT
                    WizardLogger.i(TAG, "悬浮小窗前台服务已使用最小通知启动")
                    return true
                }
                WizardLogger.e(TAG, "使用最小通知调用 startForeground 仍失败，立即停止服务避免 FGS 超时崩溃", minimalError)
                emergencyStopAfterForegroundFailure(
                    "最小通知 startForeground 失败：${minimalError.message ?: minimalError.javaClass.simpleName}",
                    minimalError,
                )
                return false
            }
            WizardLogger.e(TAG, "无法构建任何前台通知，立即停止服务避免 FGS 超时崩溃")
            emergencyStopAfterForegroundFailure("无法构建前台通知", null)
            false
        } catch (t: Throwable) {
            WizardLogger.e(TAG, "提升悬浮小窗前台服务出现未预期异常，立即停止服务", t)
            emergencyStopAfterForegroundFailure("提升前台未预期异常：${t.message ?: t.javaClass.simpleName}", t)
            false
        }
    }

    private fun startForegroundSafe(notification: Notification): Throwable? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }.exceptionOrNull()

    /** 最小可用通知：不依赖 controller 状态、Action 或自定义图标，仅保证前台服务契约。 */
    private fun buildMinimalNotification(): Notification =
        NotificationCompatUtil.builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setContentTitle("Wizard 对话小窗")
            .setContentText(MINIMAL_NOTIFICATION_TEXT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
            .build()

    private fun emergencyStopAfterForegroundFailure(reason: String, cause: Throwable?) {
        foregroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onFailure { WizardLogger.w(TAG, "失败后停止前台通知异常：${it.message}", it) }
        runCatching { controller.onServiceStartFailed(this, reason, cause) }
            .onFailure { WizardLogger.w(TAG, "回报悬浮小窗服务启动失败异常：${it.message}", it) }
        runCatching { stopSelf() }
            .onFailure { WizardLogger.w(TAG, "失败后停止服务异常：${it.message}", it) }
    }

    private fun attachHostIfNeeded() {
        if (hostAttached) return
        hostAttached = true
        controller.attachHost(this)
        notificationJob = scope.launch {
            controller.uiState.collect { updateNotification(it) }
        }
    }

    private fun detachHost() {
        if (!hostAttached) return
        hostAttached = false
        controller.detachHost(this)
    }

    private fun updateNotification(ui: ChatOverlayUiState) {
        if (!foregroundStarted) return
        val text = notificationText(ui)
        if (text == lastNotificationText) return
        lastNotificationText = text
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(ui))
        }.onFailure { WizardLogger.w(TAG, "更新悬浮小窗通知失败：${it.message}", it) }
    }

    private fun notificationText(ui: ChatOverlayUiState): String {
        val snapshot = ui.snapshot
        val shown = ui.visible || ui.capturing
        val chatRunning = ui.chatActive || snapshot.generating
        return when {
            shown && ui.collapsed -> "已折叠为胶囊 · ${snapshot.phase.label} · 点击展开"
            shown -> buildString {
                append(if (chatRunning) "正在显示对话流 · " else "已显示对话结果 · ").append(snapshot.phase.label)
                snapshot.toolSummary?.takeIf { it.isNotBlank() && it != snapshot.phase.label }?.let {
                    append(" · ").append(it.take(18))
                }
            }
            ui.showFailed -> "悬浮窗显示失败，正在自动重试 · ${snapshot.phase.label} · 点击返回应用"
            ui.chatActive -> buildString {
                append("对话进行中 · ").append(snapshot.phase.label)
                snapshot.toolSummary?.takeIf { it.isNotBlank() && it != snapshot.phase.label }?.let {
                    append(" · ").append(it.take(18))
                }
                append(" · 退出应用后在悬浮窗查看对话流")
            }
            ui.chatResultPending -> "对话已完成 · 退出应用后在悬浮窗查看结果"
            ui.screenActive -> "屏幕会话进行中 · 退出应用后在悬浮窗查看对话流"
            else -> "对话悬浮小窗待命 · 退出应用后在悬浮窗查看对话流"
        }
    }

    private fun buildNotification(ui: ChatOverlayUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openPending = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPending = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, ChatOverlayService::class.java).setAction(ACTION_STOP_SCREEN),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissPending = PendingIntent.getService(
            this,
            REQ_DISMISS,
            Intent(this, ChatOverlayService::class.java).setAction(ACTION_DISMISS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_stat_tunnel)
        return NotificationCompatUtil.builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setLargeIcon(Icon.createWithResource(this, R.drawable.ic_momo_avatar))
            .setContentTitle("Wizard 对话小窗")
            .setContentText(notificationText(ui))
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(icon, "返回应用", openPending).build())
            .addAction(Notification.Action.Builder(icon, "停止屏幕会话", stopPending).build())
            .addAction(Notification.Action.Builder(icon, "关闭小窗", dismissPending).build())
            .build()
    }

    // ---- ChatOverlayHost：窗口承载 ----

    override suspend fun showWindow(
        collapsed: Boolean,
        edge: ChatOverlayPolicy.SnapEdge,
        yRatio: Float,
    ) = withContext(Dispatchers.Main.immediate) {
        if (rootContainer != null) {
            // 已存在窗口时重置所有可能残留的采屏隐藏/触控穿透状态，确保显示的是可见窗口
            captureHidden = false
            touchBlocked = false
            val existing = rootContainer
            val existingParams = layoutParams
            if (existing != null && existingParams != null) {
                existing.visibility = View.VISIBLE
                existingParams.alpha = 1f
                existingParams.flags = existingParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                runCatching { windowManager.updateViewLayout(existing, existingParams) }
                    .onFailure { WizardLogger.w(TAG, "重置悬浮小窗可见状态失败：${it.message}", it) }
                WizardLogger.i(
                    TAG,
                    "悬浮小窗已存在，已重置为可见：rootContainer=${rootContainer != null} " +
                        "visibility=${existing.visibility} alpha=${existingParams.alpha} x=${existingParams.x} y=${existingParams.y}",
                )
            }
            setCollapsedInternal(collapsed)
            return@withContext
        }
        var owner: OverlayLifecycleOwner? = null
        var container: DraggableOverlayContainer? = null
        var windowAdded = false
        try {
            currentCollapsed = collapsed
            captureHidden = false
            touchBlocked = false
            val bounds = screenBounds()
            val safe = safeInsets()
            val margin = dp(MARGIN_DP)
            val width = estimateWidth(collapsed)
            val height = estimateHeight(collapsed)
            val x = ChatOverlayPolicy.snappedX(edge, width, bounds.width(), margin)
            val minY = margin + safe.top
            val maxY = (bounds.height() - height - margin - safe.bottom).coerceAtLeast(minY)
            val y = minY + ((maxY - minY) * yRatio.coerceIn(0f, 1f)).toInt()
            val params = WindowManager.LayoutParams(
                if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT else dp(CARD_WIDTH_DP),
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
                this.alpha = 1f
            }
            val createdOwner = OverlayLifecycleOwner()
            owner = createdOwner
            createdOwner.create()
            val createdContainer = DraggableOverlayContainer(this@ChatOverlayService).also {
                it.visibility = View.VISIBLE
            }
            container = createdContainer
            // AndroidComposeView.onAttachedToWindow 会通过 WindowRecomposer 从窗口根 View 向上查找
            // ViewTreeLifecycleOwner / ViewTreeSavedStateRegistryOwner；必须设在 WindowManager 添加的根容器上。
            createdContainer.setViewTreeLifecycleOwnerCompat(createdOwner)
            createdContainer.setViewTreeSavedStateRegistryOwnerCompat(createdOwner)
            createdContainer.dragEnabled = true
            createdContainer.onDragStart = {
                val p = layoutParams
                if (p != null) {
                    dragX = p.x.toFloat()
                    dragY = p.y.toFloat()
                }
            }
            createdContainer.onDragBy = { dx, dy -> moveBy(dx, dy) }
            createdContainer.onDragEnd = { snapAndPersist() }
            createdContainer.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                    createdContainer.post { clampCurrentWindow(snap = false, persist = false) }
                }
            }
            val composeView = ComposeView(this@ChatOverlayService).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                )
                setViewTreeLifecycleOwnerCompat(createdOwner)
                setViewTreeSavedStateRegistryOwnerCompat(createdOwner)
                setContent {
                    val appearance = remember {
                        runCatching { readAppearance(applicationContext) }
                            .getOrElse { Appearance() }
                    }
                    val systemDark = isSystemInDarkTheme()
                    val dark = when (appearance.mode) {
                        ThemeMode.Dark -> true
                        ThemeMode.Light -> false
                        ThemeMode.System -> systemDark
                    }
                    val tokens = remember(appearance.palette, dark) { appearance.palette.tokens(dark) }
                    WizardTheme {
                        val density = LocalDensity.current
                        CompositionLocalProvider(
                            LocalDensity provides Density(density = density.density, fontScale = 1f),
                            LocalTokens provides tokens,
                            LocalAppFont provides appearance.fontId,
                            LocalFontScale provides appearance.scale,
                        ) {
                            val ui by controller.uiState.collectAsState()
                            if (ui.collapsed) {
                                ChatOverlayPill(
                                    snapshot = ui.snapshot,
                                    onClick = { controller.toggleCollapse() },
                                )
                            } else {
                                ChatOverlayCard(
                                    snapshot = ui.snapshot,
                                    screenMode = ui.screenMode,
                                    capturing = ui.capturing,
                                    onReturn = { controller.returnToApp() },
                                    onCollapse = { controller.toggleCollapse() },
                                    onStopScreen = { controller.stopScreenSession() },
                                    onClose = { controller.closeOverlay() },
                                )
                            }
                        }
                    }
                }
            }
            createdContainer.addView(composeView)
            layoutParams = params
            val added = runCatching { windowManager.addView(createdContainer, params) }
            val addError = added.exceptionOrNull()
            if (addError != null) {
                throw addError
            }
            windowAdded = true
            createdContainer.visibility = View.VISIBLE
            rootContainer = createdContainer
            layoutParams = params
            lifecycleOwner = createdOwner
            container = null
            owner = null
            WizardLogger.i(
                TAG,
                "悬浮小窗窗口已添加到 WindowManager：windowAdded=$windowAdded rootContainer=${rootContainer != null} " +
                    "x=${params.x} y=${params.y} width=${params.width} height=${params.height} " +
                    "visibility=${createdContainer.visibility} alpha=${params.alpha} flags=${params.flags} " +
                    "captureHidden=$captureHidden touchBlocked=$touchBlocked",
            )
            createdContainer.post { clampCurrentWindow(snap = false, persist = false) }
        } catch (t: Throwable) {
            WizardLogger.e(TAG, "创建悬浮小窗窗口失败，已清理资源并保留前台服务", t)
            val failedContainer = container
            if (failedContainer != null) {
                if (windowAdded) {
                    runCatching { windowManager.removeViewImmediate(failedContainer) }
                        .onFailure { WizardLogger.w(TAG, "清理悬浮窗根容器失败：${it.message}", it) }
                } else {
                    runCatching { failedContainer.removeAllViews() }
                }
            }
            rootContainer = null
            layoutParams = null
            captureHidden = false
            touchBlocked = false
            runCatching { owner?.destroy() }
                .onFailure { WizardLogger.w(TAG, "销毁悬浮窗生命周期宿主失败：${it.message}", it) }
            lifecycleOwner = null
            throw t
        }
    }

    override suspend fun hideWindow() = withContext(Dispatchers.Main.immediate) {
        val container = rootContainer ?: return@withContext
        val owner = lifecycleOwner
        rootContainer = null
        layoutParams = null
        captureHidden = false
        touchBlocked = false
        runCatching { windowManager.removeViewImmediate(container) }
            .onFailure { WizardLogger.w(TAG, "移除悬浮小窗失败：${it.message}", it) }
        runCatching { owner?.destroy() }
            .onFailure { WizardLogger.w(TAG, "销毁悬浮窗生命周期宿主失败：${it.message}", it) }
        lifecycleOwner = null
        WizardLogger.i(TAG, "悬浮小窗窗口已移除")
    }

    override suspend fun setCollapsed(collapsed: Boolean) = withContext(Dispatchers.Main.immediate) {
        setCollapsedInternal(collapsed)
    }

    private fun setCollapsedInternal(collapsed: Boolean) {
        if (currentCollapsed == collapsed && rootContainer == null) return
        currentCollapsed = collapsed
        val container = rootContainer ?: return
        val params = layoutParams ?: return
        val bounds = screenBounds()
        val margin = dp(MARGIN_DP)
        val oldWidth = container.width.takeIf { it > 0 } ?: estimateWidth(!collapsed)
        val left = params.x
        val edge = ChatOverlayPolicy.nearestEdge(left, oldWidth, bounds.width(), margin)
        params.width = if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT else dp(CARD_WIDTH_DP)
        params.x = ChatOverlayPolicy.snappedX(edge, estimateWidth(collapsed), bounds.width(), margin)
        runCatching { windowManager.updateViewLayout(container, params) }
            .onFailure { WizardLogger.w(TAG, "调整悬浮小窗宽度失败：${it.message}") }
        container.post { clampCurrentWindow(snap = true, persist = true) }
    }

    override suspend fun setCaptureHidden(hidden: Boolean) = withContext(Dispatchers.Main.immediate) {
        val container = rootContainer ?: return@withContext
        val params = layoutParams ?: return@withContext
        captureHidden = hidden
        if (hidden) {
            container.visibility = View.INVISIBLE
            params.alpha = 0f
        } else {
            container.visibility = View.VISIBLE
            params.alpha = 1f
        }
        runCatching { windowManager.updateViewLayout(container, params) }
            .onFailure { WizardLogger.w(TAG, "切换悬浮小窗采屏隐藏失败：${it.message}", it) }
        if (hidden) {
            // 等两帧窗口合成，确保截屏与 UI dump 看不到小窗残留
            repeat(HIDE_WAIT_FRAMES) { awaitFrame() }
        }
    }

    override suspend fun setTouchable(touchable: Boolean) = withContext(Dispatchers.Main.immediate) {
        val container = rootContainer ?: return@withContext
        val params = layoutParams ?: return@withContext
        touchBlocked = !touchable
        params.flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager.updateViewLayout(container, params) }
            .onFailure { WizardLogger.w(TAG, "切换悬浮小窗触控穿透失败：${it.message}", it) }
    }

    // ---- 拖动、贴边与安全区 ----

    private fun moveBy(dx: Float, dy: Float) {
        val container = rootContainer ?: return
        val params = layoutParams ?: return
        val bounds = screenBounds()
        val safe = safeInsets()
        val margin = dp(MARGIN_DP)
        val width = container.width.takeIf { it > 0 } ?: estimateWidth(currentCollapsed)
        val height = container.height.takeIf { it > 0 } ?: estimateHeight(currentCollapsed)
        val minX = margin
        val maxX = (bounds.width() - width - margin).coerceAtLeast(minX)
        val minY = margin + safe.top
        val maxY = (bounds.height() - height - margin - safe.bottom).coerceAtLeast(minY)
        dragX = (dragX + dx).coerceIn(minX.toFloat(), maxX.toFloat())
        dragY = (dragY + dy).coerceIn(minY.toFloat(), maxY.toFloat())
        val nx = dragX.toInt()
        val ny = dragY.toInt()
        if (nx != params.x || ny != params.y) {
            params.x = nx
            params.y = ny
            runCatching { windowManager.updateViewLayout(container, params) }
        }
    }

    private fun snapAndPersist() {
        clampCurrentWindow(snap = true, persist = true)
    }

    private fun clampCurrentWindow(snap: Boolean, persist: Boolean) {
        if (clamping) return
        val container = rootContainer ?: return
        val params = layoutParams ?: return
        clamping = true
        try {
            val bounds = screenBounds()
            val safe = safeInsets()
            val margin = dp(MARGIN_DP)
            val width = container.width.takeIf { it > 0 } ?: estimateWidth(currentCollapsed)
            val height = container.height.takeIf { it > 0 } ?: estimateHeight(currentCollapsed)
            val minX = margin
            val maxX = (bounds.width() - width - margin).coerceAtLeast(minX)
            val minY = margin + safe.top
            val maxY = (bounds.height() - height - margin - safe.bottom).coerceAtLeast(minY)
            var nx = params.x.coerceIn(minX, maxX)
            var ny = params.y.coerceIn(minY, maxY)
            if (snap) {
                val edge = ChatOverlayPolicy.nearestEdge(nx, width, bounds.width(), margin)
                nx = ChatOverlayPolicy.snappedX(edge, width, bounds.width(), margin)
                val ratio = if (maxY > minY) {
                    ((ny - minY).toFloat() / (maxY - minY).toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                if (persist) controller.onWindowMoved(edge, ratio)
            }
            if (nx != params.x || ny != params.y) {
                params.x = nx
                params.y = ny
                runCatching { windowManager.updateViewLayout(container, params) }
            }
        } finally {
            clamping = false
        }
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun screenBounds(): Rect {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            Rect(metrics.bounds)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    private data class SafeInsets(val top: Int, val bottom: Int)

    private fun safeInsets(): SafeInsets {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = windowManager.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            SafeInsets(insets.top, insets.bottom)
        } else {
            val resources = resources
            val statusId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val navId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            val top = if (statusId > 0) resources.getDimensionPixelSize(statusId) else dp(24)
            val bottom = if (navId > 0) resources.getDimensionPixelSize(navId) else 0
            SafeInsets(top, bottom)
        }
    }

    private fun estimateWidth(collapsed: Boolean): Int =
        dp(if (collapsed) PILL_WIDTH_DP else CARD_WIDTH_DP)

    private fun estimateHeight(collapsed: Boolean): Int =
        dp(if (collapsed) PILL_HEIGHT_DP else CARD_ESTIMATE_HEIGHT_DP)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private suspend fun awaitFrame() {
        suspendCancellableCoroutine<Unit> { cont ->
            val callback = Choreographer.FrameCallback {
                if (cont.isActive) cont.resume(Unit)
            }
            Choreographer.getInstance().postFrameCallback(callback)
            cont.invokeOnCancellation { Choreographer.getInstance().removeFrameCallback(callback) }
        }
    }

    private fun View.setViewTreeLifecycleOwnerCompat(owner: LifecycleOwner) {
        this.setViewTreeLifecycleOwner(owner)
    }

    private fun View.setViewTreeSavedStateRegistryOwnerCompat(owner: SavedStateRegistryOwner) {
        this.setViewTreeSavedStateRegistryOwner(owner)
    }

    companion object {
        const val ACTION_PREPARE = "com.wizard.wmb.action.CHAT_OVERLAY_PREPARE"
        const val ACTION_DISMISS = "com.wizard.wmb.action.CHAT_OVERLAY_DISMISS"
        const val ACTION_STOP_SCREEN = "com.wizard.wmb.action.CHAT_OVERLAY_STOP_SCREEN"
        const val CHANNEL_ID = "wmb_chat_overlay"
        const val NOTIFICATION_ID = 0x0ADF

        private const val TAG = "ChatOverlayService"
        private const val MINIMAL_NOTIFICATION_TEXT = "对话悬浮小窗运行中"
        private const val REQ_OPEN = 0x0AE0
        private const val REQ_STOP = 0x0AE1
        private const val REQ_DISMISS = 0x0AE2
        private const val MARGIN_DP = 12
        private const val CARD_WIDTH_DP = 300
        private const val CARD_ESTIMATE_HEIGHT_DP = 340
        private const val PILL_WIDTH_DP = 68
        private const val PILL_HEIGHT_DP = 40
        private const val HIDE_WAIT_FRAMES = 2

        fun start(context: Context, intent: Intent) {
            ContextCompat.startForegroundService(context, intent)
        }
    }
}

/** 悬浮窗自建生命周期宿主：挂在 WindowManager 根容器上供 WindowRecomposer 查找。 */
private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = savedController.savedStateRegistry

    private val target = object : OverlayLifecycleTarget {
        override val lifecycleState: Lifecycle.State get() = registry.currentState
        override fun attachSavedStateRegistry() {
            savedController.performAttach()
        }
        override fun restoreSavedStateRegistry() {
            savedController.performRestore(null)
        }
        override fun moveLifecycleTo(state: Lifecycle.State) {
            registry.currentState = state
        }
    }

    fun create() {
        OverlayLifecycleSequencer.create(target)
    }

    fun destroy() {
        OverlayLifecycleSequencer.destroy(target)
    }
}

/**
 * 无感拖动容器：不拦截点击（交给 Compose 按钮），移动超过系统阈值后才接管为拖动。
 */
@SuppressLint("ClickableViewAccessibility")
private class DraggableOverlayContainer(context: Context) : FrameLayout(context) {
    var dragEnabled: Boolean = true
    var onDragStart: (() -> Unit)? = null
    var onDragBy: ((Float, Float) -> Unit)? = null
    var onDragEnd: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!dragEnabled) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawX = downRawX
                lastRawY = downRawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (!dragging && dx * dx + dy * dy > touchSlop * touchSlop) {
                    dragging = true
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                    onDragStart?.invoke()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!dragEnabled) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawX = downRawX
                lastRawY = downRawY
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    dragging = true
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                    return true
                }
                val dx = ev.rawX - lastRawX
                val dy = ev.rawY - lastRawY
                lastRawX = ev.rawX
                lastRawY = ev.rawY
                if (dx != 0f || dy != 0f) onDragBy?.invoke(dx, dy)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    onDragEnd?.invoke()
                } else {
                    performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
