package com.wizard.wmb.ui.overlay

/** 悬浮小窗的显示/收起策略（纯函数，便于 JVM 单测）。 */
object ChatOverlayPolicy {
    enum class SessionEndAction { Keep, Hide }
    enum class SnapEdge { Start, End }

    fun shouldAutoShow(
        hasPermission: Boolean,
        screenActive: Boolean,
        appInForeground: Boolean,
        userClosed: Boolean,
    ): Boolean = hasPermission && screenActive && !appInForeground && !userClosed

    /** 屏幕会话自然结束时：本轮还在生成就继续显示到结束，否则立即收起。 */
    fun onSessionEnded(generating: Boolean): SessionEndAction =
        if (generating) SessionEndAction.Keep else SessionEndAction.Hide

    /** 屏幕会话进行中或自然结束后的生成收尾阶段，都需要保持悬浮小窗前台服务。 */
    fun shouldKeepService(
        hasPermission: Boolean,
        screenActive: Boolean,
        sessionEndPending: Boolean,
        userClosed: Boolean,
    ): Boolean = hasPermission && !userClosed && (screenActive || sessionEndPending)

    /** 服务启动失败后的重试策略：最多尝试 4 次，退避 1.5s/3s/6s，避免服务失败后永久卡死或高频重启。 */
    const val MAX_SERVICE_START_ATTEMPTS = 4

    fun canAttemptServiceStart(failures: Int): Boolean = failures < MAX_SERVICE_START_ATTEMPTS

    fun nextServiceRetryDelayMs(failures: Int): Long = when {
        failures <= 1 -> 1_500L
        failures == 2 -> 3_000L
        else -> 6_000L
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