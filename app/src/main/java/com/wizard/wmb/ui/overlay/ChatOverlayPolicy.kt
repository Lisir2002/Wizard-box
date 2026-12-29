package com.wizard.wmb.ui.overlay

import com.wizard.wmb.core.model.ChatLiveSnapshot
import com.wizard.wmb.core.model.LiveChatPhase

/** 悬浮小窗的显示/收起策略（纯函数，便于 JVM 单测）。 */
object ChatOverlayPolicy {
    enum class SessionEndAction { Keep, Hide }
    enum class SnapEdge { Start, End }

    /** 对话活跃：正在生成，或处于思考/输出/工具执行/等待用户阶段（Idle/Done/Error 不算活跃）。 */
    fun isChatActive(snapshot: ChatLiveSnapshot): Boolean = snapshot.generating || when (snapshot.phase) {
        LiveChatPhase.Thinking,
        LiveChatPhase.Streaming,
        LiveChatPhase.Tool,
        LiveChatPhase.WaitingUser,
        -> true
        LiveChatPhase.Idle,
        LiveChatPhase.Done,
        LiveChatPhase.Error,
        -> false
    }

    /** 后台展示条件：已授权、用户未关闭本轮、且屏幕会话或对话小窗需要在后台展示。 */
    fun shouldAutoShow(
        hasPermission: Boolean,
        screenActive: Boolean,
        appInForeground: Boolean,
        userClosed: Boolean,
        chatNeedsOverlay: Boolean = false,
    ): Boolean = hasPermission && (screenActive || chatNeedsOverlay) && !appInForeground && !userClosed

    /** 从非活跃进入活跃（新一轮对话生成开始）时解除上一轮的用户关闭抑制。 */
    fun shouldResetUserClosed(wasChatActive: Boolean, chatActive: Boolean): Boolean =
        !wasChatActive && chatActive

    /** 对话在后台自然结束（Done/Error）且用户未关闭时，保持小窗展示结果。 */
    fun shouldKeepChatResult(
        wasChatActive: Boolean,
        chatActive: Boolean,
        phase: LiveChatPhase,
        appInForeground: Boolean,
        userClosed: Boolean,
    ): Boolean = wasChatActive && !chatActive && !appInForeground && !userClosed &&
        (phase == LiveChatPhase.Done || phase == LiveChatPhase.Error)

    /** 采屏隔离收尾：只有窗口仍被需要、宿主未变且显示未失败时才恢复 isVisible。 */
    fun canRestoreVisibleAfterCapture(
        wantedVisible: Boolean,
        sameHost: Boolean,
        lastShowFailed: Boolean,
    ): Boolean = wantedVisible && sameHost && !lastShowFailed

    /** 屏幕会话自然结束时：本轮还在生成就继续显示到结束，否则立即收起。 */
    fun onSessionEnded(generating: Boolean): SessionEndAction =
        if (generating) SessionEndAction.Keep else SessionEndAction.Hide

    /**
     * 前台服务保持条件：屏幕会话进行中、会话结束后的生成收尾、对话活跃或对话结果保持中，
     * 都需要保持悬浮小窗前台服务；前台阶段也会预启动以便退后台立即显示。
     */
    fun shouldKeepService(
        hasPermission: Boolean,
        screenActive: Boolean,
        sessionEndPending: Boolean,
        userClosed: Boolean,
        chatNeedsOverlay: Boolean = false,
    ): Boolean = hasPermission && !userClosed && (screenActive || sessionEndPending || chatNeedsOverlay)

    /**
     * 是否允许调用 ContextCompat.startForegroundService 启动悬浮小窗服务：
     * 只在应用前台预启动，且当前没有已请求/已绑定的服务；后台缺宿主时禁止新起前台服务，
     * 避免 Android 12+ 后台启动限制与 FGS 超时崩溃，只保留已有服务/通知降级。
     */
    fun canStartForegroundService(
        appInForeground: Boolean,
        serviceRequested: Boolean,
        hasHost: Boolean,
    ): Boolean = appInForeground && !serviceRequested && !hasHost

    /** 服务启动失败后的重试策略：最多尝试 4 次，退避 1.5s/3s/6s，避免服务失败后永久卡死或高频重启。 */
    const val MAX_SERVICE_START_ATTEMPTS = 4

    fun canAttemptServiceStart(failures: Int): Boolean = failures < MAX_SERVICE_START_ATTEMPTS

    fun nextServiceRetryDelayMs(failures: Int): Long = when {
        failures <= 1 -> 1_500L
        failures == 2 -> 3_000L
        else -> 6_000L
    }

    /** 窗口显示失败（宿主已绑定）后的退避重试间隔：1s/2s/4s/8s 封顶，只要仍应显示就不只停留在通知降级。 */
    fun nextShowRetryDelayMs(failures: Int): Long = when {
        failures <= 1 -> 1_000L
        failures == 2 -> 2_000L
        failures == 3 -> 4_000L
        else -> 8_000L
    }

    fun clampPosition(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        screenWidth: Int,
        screenHeight: Int,
        margin: Int,
        topInset: Int = 0,
        bottomInset: Int = 0,
    ): Pair<Int, Int> {
        val maxX = (screenWidth - width - margin).coerceAtLeast(margin)
        val minY = margin + topInset.coerceAtLeast(0)
        val maxY = (screenHeight - height - margin - bottomInset.coerceAtLeast(0)).coerceAtLeast(minY)
        return x.coerceIn(margin, maxX) to y.coerceIn(minY, maxY)
    }

    fun nearestEdge(x: Int, width: Int, screenWidth: Int, margin: Int): SnapEdge {
        val center = x + width / 2
        return if (center <= screenWidth / 2) SnapEdge.Start else SnapEdge.End
    }

    fun snappedX(edge: SnapEdge, width: Int, screenWidth: Int, margin: Int): Int = when (edge) {
        SnapEdge.Start -> margin
        SnapEdge.End -> (screenWidth - width - margin).coerceAtLeast(margin)
    }
}