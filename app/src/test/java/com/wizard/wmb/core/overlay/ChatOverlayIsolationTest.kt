package com.wizard.wmb.core.overlay

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatOverlayIsolationTest {

    private class FakeGate(var visible: Boolean = false) : ChatOverlayGate {
        override val isVisible: Boolean get() = visible
        val events = mutableListOf<String>()
        var captureHidden = false
        var touchPassThrough = false

        override suspend fun <T> withCaptureHidden(block: suspend () -> T): T {
            captureHidden = true
            events += "hide"
            try {
                return block()
            } finally {
                captureHidden = false
                events += "show"
            }
        }

        override suspend fun <T> withTouchPassThrough(block: suspend () -> T): T {
            touchPassThrough = true
            events += "touch-off"
            try {
                return block()
            } finally {
                touchPassThrough = false
                events += "touch-on"
            }
        }
    }

    @Test
    fun `默认 gate 直通且保持不可见`() = runTest {
        assertFalse(NoOpChatOverlayGate.isVisible)
        var captured = false
        var tapped = false
        assertEquals(7, NoOpChatOverlayGate.withCaptureHidden { captured = true; 7 })
        assertEquals("ok", NoOpChatOverlayGate.withTouchPassThrough { tapped = true; "ok" })
        assertTrue(captured)
        assertTrue(tapped)
        assertFalse(ChatOverlayIsolation.shouldPauseBackgroundSampling(NoOpChatOverlayGate))
    }

    @Test
    fun `采屏期间隐藏小窗并在结束后恢复`() = runTest {
        val gate = FakeGate(visible = true)
        val result = ChatOverlayIsolation.withCaptureHidden(gate) {
            assertTrue(gate.captureHidden)
            "frame"
        }
        assertEquals("frame", result)
        assertFalse(gate.captureHidden)
        assertEquals(listOf("hide", "show"), gate.events)
    }

    @Test
    fun `采屏异常时也恢复小窗`() = runTest {
        val gate = FakeGate(visible = true)
        val failure = runCatching {
            ChatOverlayIsolation.withCaptureHidden(gate) {
                assertTrue(gate.captureHidden)
                error("boom")
            }
        }
        assertTrue(failure.isFailure)
        assertFalse(gate.captureHidden)
        assertEquals(listOf("hide", "show"), gate.events)
    }

    @Test
    fun `触控命令期间小窗穿透并在结束后恢复`() = runTest {
        val gate = FakeGate(visible = true)
        val result = ChatOverlayIsolation.withTouchPassThrough(gate) {
            assertTrue(gate.touchPassThrough)
            "tapped"
        }
        assertEquals("tapped", result)
        assertFalse(gate.touchPassThrough)
        assertEquals(listOf("touch-off", "touch-on"), gate.events)
    }

    @Test
    fun `触控异常时也恢复可触摸`() = runTest {
        val gate = FakeGate(visible = true)
        val failure = runCatching {
            ChatOverlayIsolation.withTouchPassThrough(gate) {
                assertTrue(gate.touchPassThrough)
                error("adb failed")
            }
        }
        assertTrue(failure.isFailure)
        assertFalse(gate.touchPassThrough)
        assertEquals(listOf("touch-off", "touch-on"), gate.events)
    }

    @Test
    fun `小窗可见时暂停后台采样`() = runTest {
        val gate = FakeGate(visible = true)
        assertTrue(ChatOverlayIsolation.shouldPauseBackgroundSampling(gate))
        gate.visible = false
        assertFalse(ChatOverlayIsolation.shouldPauseBackgroundSampling(gate))
    }
}
