package com.wizard.wmb.ui.overlay

import com.wizard.wmb.core.model.ChatLiveSnapshot
import com.wizard.wmb.linux.adb.ScreenAccessMode

/** 悬浮小窗服务渲染所需的完整状态。 */
data class ChatOverlayUiState(
    val visible: Boolean = false,
    val collapsed: Boolean = false,
    val snapshot: ChatLiveSnapshot = ChatLiveSnapshot(),
    val screenMode: ScreenAccessMode = ScreenAccessMode.NONE,
    val screenActive: Boolean = false,
    val capturing: Boolean = false,
    val hasPermission: Boolean = false,
    val chatActive: Boolean = false,
    val chatResultPending: Boolean = false,
    val showFailed: Boolean = false,
)

/** 悬浮窗承载宿主（由前台 Service 实现，Controller 通过它操作窗口）。 */
interface ChatOverlayHost {
    suspend fun showWindow(collapsed: Boolean, edge: ChatOverlayPolicy.SnapEdge, yRatio: Float)
    suspend fun hideWindow()
    suspend fun setCollapsed(collapsed: Boolean)
    suspend fun setCaptureHidden(hidden: Boolean)
    suspend fun setTouchable(touchable: Boolean)
}
