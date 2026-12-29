package com.wizard.wmb.ui.overlay

import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatOverlayHardeningTest {

    private class FakeTarget : OverlayLifecycleTarget {
        override var lifecycleState: Lifecycle.State = Lifecycle.State.INITIALIZED
            private set
        val events = mutableListOf<String>()

        override fun attachSavedStateRegistry() {
            check(lifecycleState == Lifecycle.State.INITIALIZED) {
                "Restarter must be created only during owner's initialization stage"
            }
            events += "attach"
        }

        override fun restoreSavedStateRegistry() {
            check(!lifecycleState.isAtLeast(Lifecycle.State.STARTED)) {
                "performRestore cannot be called when owner is $lifecycleState"
            }
            events += "restore"
        }

        override fun moveLifecycleTo(state: Lifecycle.State) {
            check(lifecycleState != Lifecycle.State.DESTROYED)
            check(!(lifecycleState == Lifecycle.State.INITIALIZED && state == Lifecycle.State.DESTROYED)) {
                "no transition INITIALIZED -> DESTROYED"
            }
            events += "move:$state"
            lifecycleState = state
        }
    }

    @Test
    fun `生命周期宿主按 saved state 约束顺序创建并销毁`() {
        val target = FakeTarget()
        OverlayLifecycleSequencer.create(target)
        assertEquals(
            listOf("attach", "move:CREATED", "restore", "move:RESUMED"),
            target.events,
        )
        assertEquals(Lifecycle.State.RESUMED, target.lifecycleState)

        OverlayLifecycleSequencer.destroy(target)
        assertEquals(Lifecycle.State.DESTROYED, target.lifecycleState)
        assertEquals("move:DESTROYED", target.events.last())
    }

    @Test
    fun `未创建或已销毁的生命周期宿主不会非法跳转`() {
        val initialized = FakeTarget()
        OverlayLifecycleSequencer.destroy(initialized)
        assertTrue(initialized.events.isEmpty())
        assertEquals(Lifecycle.State.INITIALIZED, initialized.lifecycleState)

        val destroyed = FakeTarget().apply {
            OverlayLifecycleSequencer.create(this)
            OverlayLifecycleSequencer.destroy(this)
        }
        val before = destroyed.events.size
        OverlayLifecycleSequencer.destroy(destroyed)
        assertEquals(before, destroyed.events.size)
        assertEquals(Lifecycle.State.DESTROYED, destroyed.lifecycleState)
    }

    private class RecordingHost(
        private val showError: Throwable? = null,
        private val hideError: Throwable? = null,
    ) : ChatOverlayHost {
        val calls = mutableListOf<String>()
        override suspend fun showWindow(collapsed: Boolean, edge: ChatOverlayPolicy.SnapEdge, yRatio: Float) {
            calls += "show"
            showError?.let { throw it }
        }
        override suspend fun hideWindow() {
            calls += "hide"
            hideError?.let { throw it }
        }
        override suspend fun setCollapsed(collapsed: Boolean) { calls += "collapse" }
        override suspend fun setCaptureHidden(hidden: Boolean) { calls += "capture:$hidden" }
        override suspend fun setTouchable(touchable: Boolean) { calls += "touch:$touchable" }
    }

    @Test
    fun `宿主显示隐藏异常被隔离并返回给调用方记录`() = kotlinx.coroutines.runBlocking {
        val ok = RecordingHost()
        assertNull(OverlayHostGuard.show(ok, false, ChatOverlayPolicy.SnapEdge.End, 0.5f))
        assertNull(OverlayHostGuard.hide(ok))
        assertEquals(listOf("show", "hide"), ok.calls)

        val boom = IllegalStateException("ViewTreeLifecycleOwner not found from root")
        val broken = RecordingHost(showError = boom, hideError = boom)
        val showError = OverlayHostGuard.show(broken, false, ChatOverlayPolicy.SnapEdge.End, 0.5f)
        val hideError = OverlayHostGuard.hide(broken)
        assertNotNull(showError)
        assertNotNull(hideError)
        assertTrue(showError is IllegalStateException)
        assertTrue(hideError is IllegalStateException)
    }

    @Test
    fun `屏幕会话保持服务与失败重试退避策略`() {
        assertTrue(ChatOverlayPolicy.shouldKeepService(true, true, false, false))
        assertTrue("会话结束生成收尾仍保持服务", ChatOverlayPolicy.shouldKeepService(true, false, true, false))
        assertFalse("用户关闭后不保持", ChatOverlayPolicy.shouldKeepService(true, true, true, true))
        assertFalse("无权限不保持", ChatOverlayPolicy.shouldKeepService(false, true, true, false))
        assertFalse("普通对话不保持", ChatOverlayPolicy.shouldKeepService(true, false, false, false))

        assertTrue(ChatOverlayPolicy.canAttemptServiceStart(0))
        assertTrue(ChatOverlayPolicy.canAttemptServiceStart(3))
        assertFalse(ChatOverlayPolicy.canAttemptServiceStart(4))
        assertFalse(ChatOverlayPolicy.canAttemptServiceStart(5))

        assertEquals(1_500L, ChatOverlayPolicy.nextServiceRetryDelayMs(1))
        assertEquals(3_000L, ChatOverlayPolicy.nextServiceRetryDelayMs(2))
        assertEquals(6_000L, ChatOverlayPolicy.nextServiceRetryDelayMs(3))
        assertEquals(6_000L, ChatOverlayPolicy.nextServiceRetryDelayMs(4))
    }

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码文件：$path（cwd=${File(".").absolutePath}）")
    }

    @Test
    fun `窗口根容器在添加 ComposeView 与 WindowManager 之前设置 ViewTree owner`() {
        val src = source("src/main/java/com/wizard/wmb/ui/overlay/ChatOverlayService.kt")
        val lifecycleOnContainer = src.indexOf("createdContainer.setViewTreeLifecycleOwnerCompat(createdOwner)")
        val savedOnContainer = src.indexOf("createdContainer.setViewTreeSavedStateRegistryOwnerCompat(createdOwner)")
        val addComposeChild = src.indexOf("createdContainer.addView(composeView)")
        val addWindow = src.indexOf("windowManager.addView(createdContainer, params)")
        assertTrue("根容器需设置 ViewTreeLifecycleOwner", lifecycleOnContainer > 0)
        assertTrue("根容器需设置 ViewTreeSavedStateRegistryOwner", savedOnContainer > 0)
        assertTrue("LifecycleOwner 必须在 addView(composeView) 之前", lifecycleOnContainer < addComposeChild)
        assertTrue("SavedStateRegistryOwner 必须在 addView(composeView) 之前", savedOnContainer < addComposeChild)
        assertTrue("owner 必须在 WindowManager.addView 之前", lifecycleOnContainer < addWindow)
        assertTrue("owner 必须在 WindowManager.addView 之前", savedOnContainer < addWindow)
        assertTrue("窗口使用 lifecycle 顺序器", src.contains("OverlayLifecycleSequencer.create(target)"))
        assertTrue("销毁使用 lifecycle 顺序器", src.contains("OverlayLifecycleSequencer.destroy(target)"))
    }

    @Test
    fun `窗口创建失败清理资源后重新抛出且不吞根因`() {
        val src = source("src/main/java/com/wizard/wmb/ui/overlay/ChatOverlayService.kt")
        val showStart = src.indexOf("override suspend fun showWindow(")
        val hideStart = src.indexOf("override suspend fun hideWindow()", showStart)
        val showBody = src.substring(showStart, hideStart)
        val catchIdx = showBody.indexOf("catch (t: Throwable)")
        assertTrue("showWindow 需全链路 try/catch", catchIdx > 0)
        val catchBody = showBody.substring(catchIdx)
        val removeIdx = catchBody.indexOf("windowManager.removeViewImmediate(failedContainer)")
        val destroyIdx = catchBody.indexOf("owner?.destroy()")
        assertTrue("失败时需移除已添加窗口", removeIdx > 0)
        assertTrue("失败时需销毁生命周期宿主", destroyIdx > 0)
        assertTrue("清理顺序先移窗口再销毁 owner", removeIdx < destroyIdx)
        assertTrue("记录完整异常栈", catchBody.contains("WizardLogger.e(TAG, \"创建悬浮小窗窗口失败，已清理资源并保留前台服务\", t)"))
        assertTrue("清理后重新抛出交给控制器降级", catchBody.contains("throw t"))

        val hideBody = src.substring(hideStart)
        val hideRemove = hideBody.indexOf("windowManager.removeViewImmediate(container)")
        val hideDestroy = hideBody.indexOf("owner?.destroy()")
        assertTrue(hideRemove > 0 && hideDestroy > 0 && hideRemove < hideDestroy)
    }

    @Test
    fun `权限恢复与后台授权刷新路径齐全且服务失败会重试不卡死`() {
        val controller = source("src/main/java/com/wizard/wmb/ui/overlay/ChatOverlayController.kt")
        assertTrue(controller.contains("AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW"))
        assertTrue(controller.contains("startWatchingMode("))
        assertTrue(controller.contains("fun onActivityResumed()"))
        assertTrue(controller.contains("refreshPermission(\"activity_resumed\")"))
        assertTrue(controller.contains("onServiceStartFailed("))
        assertTrue(controller.contains("onServiceDestroyed("))
        assertTrue(controller.contains("scheduleServiceRetry("))
        assertTrue(controller.contains("ChatOverlayPolicy.canAttemptServiceStart(serviceStartFailures)"))
        assertTrue(controller.contains("OverlayHostGuard.show("))
        assertTrue(controller.contains("OverlayHostGuard.hide("))
        assertTrue(controller.contains("CoroutineExceptionHandler"))

        val app = source("src/main/java/com/wizard/wmb/WizardApp.kt")
        val resumed = app.substringAfter("override fun onActivityResumed(activity: android.app.Activity) {")
            .substringBefore("}")
        assertTrue(resumed.contains("chatOverlayController.onActivityResumed()"))

        val service = source("src/main/java/com/wizard/wmb/ui/overlay/ChatOverlayService.kt")
        assertTrue(service.contains("controller.onServiceStartFailed(this, reason, failure)"))
        assertTrue(service.contains("controller.onServiceDestroyed(this)"))
        assertTrue(service.contains("WizardLogger.e(TAG, \"悬浮小窗前台服务提升失败：\$reason\", failure)"))
        assertTrue(service.contains("CoroutineExceptionHandler"))
    }
}
