package com.wizard.wmb.ui.overlay

/**
 * 悬浮窗宿主调用的异常隔离层：窗口创建/移除失败只返回 Throwable 由调用方记录并走降级通知，
 * 不允许异常冒到主线程或协程根导致进程崩溃。
 */
internal object OverlayHostGuard {
    suspend fun show(
        host: ChatOverlayHost,
        collapsed: Boolean,
        edge: ChatOverlayPolicy.SnapEdge,
        yRatio: Float,
    ): Throwable? = try {
        host.showWindow(collapsed, edge, yRatio)
        null
    } catch (t: Throwable) {
        t
    }

    suspend fun hide(host: ChatOverlayHost): Throwable? = try {
        host.hideWindow()
        null
    } catch (t: Throwable) {
        t
    }
}
