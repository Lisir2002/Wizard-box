package com.wizard.wmb.ui.overlay

import com.wizard.wmb.ui.overlay.ChatOverlayPolicy.SessionEndAction
import com.wizard.wmb.ui.overlay.ChatOverlayPolicy.SnapEdge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatOverlayPolicyTest {

    @Test
    fun `仅退到后台且屏幕会话激活时自动显示`() {
        assertTrue(ChatOverlayPolicy.shouldAutoShow(true, true, false, false))
        assertFalse("前台不弹小窗", ChatOverlayPolicy.shouldAutoShow(true, true, true, false))
        assertFalse("无权限不显示", ChatOverlayPolicy.shouldAutoShow(false, true, false, false))
        assertFalse("会话未激活不显示", ChatOverlayPolicy.shouldAutoShow(true, false, false, false))
        assertFalse("用户关闭本次会话后不显示", ChatOverlayPolicy.shouldAutoShow(true, true, false, true))
    }

    @Test
    fun `屏幕会话自然结束生成中继续显示否则收起`() {
        assertEquals(SessionEndAction.Keep, ChatOverlayPolicy.onSessionEnded(generating = true))
        assertEquals(SessionEndAction.Hide, ChatOverlayPolicy.onSessionEnded(generating = false))
        assertEquals(600L, ChatOverlayController.SESSION_END_HIDE_DELAY_MS)
    }

    @Test
    fun `位置夹取尊重边距与系统安全区`() {
        assertEquals(12 to 64, ChatOverlayPolicy.clampPosition(-30, -20, 300, 200, 1080, 2400, 12, 52, 48))
        assertEquals(768 to 2140, ChatOverlayPolicy.clampPosition(2000, 3000, 300, 200, 1080, 2400, 12, 52, 48))
        assertEquals(12 to 200, ChatOverlayPolicy.clampPosition(200, 200, 1200, 300, 1080, 2400, 12, 52, 48))
    }

    @Test
    fun `拖动后吸附最近左右边缘`() {
        assertEquals(SnapEdge.Start, ChatOverlayPolicy.nearestEdge(40, 300, 1080, 12))
        assertEquals(SnapEdge.Start, ChatOverlayPolicy.nearestEdge(300, 300, 1080, 12))
        assertEquals(SnapEdge.End, ChatOverlayPolicy.nearestEdge(500, 300, 1080, 12))
        assertEquals(12, ChatOverlayPolicy.snappedX(SnapEdge.Start, 300, 1080, 12))
        assertEquals(768, ChatOverlayPolicy.snappedX(SnapEdge.End, 300, 1080, 12))
        assertEquals(12, ChatOverlayPolicy.snappedX(SnapEdge.End, 1200, 1080, 12))
    }

    @Test
    fun `悬浮窗 UI 状态默认收起并保留摘要`() {
        val state = ChatOverlayUiState()
        assertFalse(state.visible)
        assertFalse(state.collapsed)
        assertFalse(state.capturing)
        assertFalse(state.hasPermission)
    }
}
