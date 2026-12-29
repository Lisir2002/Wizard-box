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
        private var restored = false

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
            restored = true
            events += "restore"
        }

        override fun moveLifecycleTo(state: Lifecycle.State) {
            check(lifecycleState != Lifecycle.State.DESTROYED)
            check(!(lifecycleState == Lifecycle.State.INITIALIZED && state == Lifecycle.State.DESTROYED)) {
                "no transition INITIALIZED -> DESTROYED"
            }
            // 模拟 androidx.savedstate 1.4.0：performAttach 注册的 observer 在 ON_CREATE 时消费已恢复状态
            check(!(state == Lifecycle.State.CREATED && !restored)) {
                "You can 'consumeRestoredStateForKey' only after the corresponding component has moved to the 'CREATED' state"
            }
            events += "move:$state"
            lifecycleState = state
        }
    }

    @Test
    fun `生命周期宿主按 saved state 1_4 约束顺序创建并销毁`() {
        val target = FakeTarget()
        OverlayLifecycleSequencer.create(target)
        assertEquals(
            listOf("attach", "restore", "move:CREATED", "move:RESUMED"),
            target.events,
        )
        assertEquals(Lifecycle.State.RESUMED, target.lifecycleState)

        OverlayLifecycleSequencer.destroy(target)
        assertEquals(Lifecycle.State.DESTROYED, target.lifecycleState)
        assertEquals("move:DESTROYED", target.events.last())
    }

    @Test
    fun `saved state 1_4 未恢复先进入 CREATED 会抛 consumeRestoredStateForKey 异常`() {
        val wrong = FakeTarget()
        wrong.attachSavedStateRegistry()
        val error = runCatching { wrong.moveLifecycleTo(Lifecycle.State.CREATED) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error is IllegalStateException)
        assertTrue(error!!.message.orEmpty().contains("consumeRestoredStateForKey"))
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
    fun `屏幕会话与活跃对话保持服务及失败重试退避策略`() {
        assertTrue(ChatOverlayPolicy.shouldKeepService(true, true, false, false))
        assertTrue("会话结束生成收尾仍保持服务", ChatOverlayPolicy.shouldKeepService(true, false, true, false))
        assertTrue("普通对话活跃也保持服务", ChatOverlayPolicy.shouldKeepService(true, false, false, false, chatNeedsOverlay = true))
        assertTrue("后台对话结果保持也保持服务", ChatOverlayPolicy.shouldKeepService(true, false, false, false, chatNeedsOverlay = true))
        assertFalse("用户关闭后不保持", ChatOverlayPolicy.shouldKeepService(true, true, true, true))
        assertFalse("无权限不保持", ChatOverlayPolicy.shouldKeepService(false, true, true, false))
        assertFalse("普通对话空闲不保持", ChatOverlayPolicy.shouldKeepService(true, false, false, false, chatNeedsOverlay = false))

        assertTrue(ChatOverlayPolicy.canAttemptServiceStart(0))
        assertTrue(ChatOverlayPolicy.canAttemptServiceStart(3))
        assertFalse(ChatOverlayPolicy.canAttemptServiceStart(4))
        assertFalse(ChatOverlayPolicy.canAttemptServiceStart(5))

        assertEquals(1_500L, ChatOverlayPolicy.nextServiceRetryDelayMs(1))
        assertEquals(3_000L, ChatOverlayPolicy.nextServiceRetryDelayMs(2))
        assertEquals(6_000L, ChatOverlayPolicy.nextServiceRetryDelayMs(3))
        assertEquals(6_000L, ChatOverlayPolicy.nextServiceRetryDelayMs(4))

        assertEquals(1_000L, ChatOverlayPolicy.nextShowRetryDelayMs(1))
        assertEquals(2_000L, ChatOverlayPolicy.nextShowRetryDelayMs(2))
        assertEquals(4_000L, ChatOverlayPolicy.nextShowRetryDelayMs(3))
        assertEquals(8_000L, ChatOverlayPolicy.nextShowRetryDelayMs(4))
    }

    @Test
    fun `活跃对话后台显示完成保持关闭抑制与前台不显示`() {
        // 普通对话活跃：后台显示，前台不显示
        assertTrue(ChatOverlayPolicy.shouldAutoShow(true, false, false, false, chatNeedsOverlay = true))
        assertFalse("前台不弹", ChatOverlayPolicy.shouldAutoShow(true, false, true, false, chatNeedsOverlay = true))
        assertFalse("无权限不显示", ChatOverlayPolicy.shouldAutoShow(false, false, false, false, chatNeedsOverlay = true))
        assertFalse("用户关闭不显示", ChatOverlayPolicy.shouldAutoShow(true, false, false, true, chatNeedsOverlay = true))
        assertFalse("普通对话空闲退出不显示", ChatOverlayPolicy.shouldAutoShow(true, false, false, false, chatNeedsOverlay = false))
        // 原有屏幕会话语义保持
        assertTrue(ChatOverlayPolicy.shouldAutoShow(true, true, false, false))
        assertFalse(ChatOverlayPolicy.shouldAutoShow(true, true, true, false))
        assertFalse(ChatOverlayPolicy.shouldAutoShow(false, true, false, false))
        assertFalse(ChatOverlayPolicy.shouldAutoShow(true, true, false, true))

        // 后台 Done/Error 保持结果；前台结束、用户关闭、非活跃转不保持
        assertTrue(
            ChatOverlayPolicy.shouldKeepChatResult(
                wasChatActive = true,
                chatActive = false,
                phase = com.wizard.wmb.core.model.LiveChatPhase.Done,
                appInForeground = false,
                userClosed = false,
            ),
        )
        assertTrue(
            ChatOverlayPolicy.shouldKeepChatResult(
                true, false, com.wizard.wmb.core.model.LiveChatPhase.Error, appInForeground = false, userClosed = false,
            ),
        )
        assertFalse(
            ChatOverlayPolicy.shouldKeepChatResult(
                true, false, com.wizard.wmb.core.model.LiveChatPhase.Done, appInForeground = true, userClosed = false,
            ),
        )
        assertFalse(
            ChatOverlayPolicy.shouldKeepChatResult(
                true, false, com.wizard.wmb.core.model.LiveChatPhase.Done, appInForeground = false, userClosed = true,
            ),
        )
        assertTrue("新一轮生成解除用户关闭", ChatOverlayPolicy.shouldResetUserClosed(false, true))
        assertFalse("持续活跃不重复解除关闭", ChatOverlayPolicy.shouldResetUserClosed(true, true))
        assertFalse(ChatOverlayPolicy.canRestoreVisibleAfterCapture(true, true, lastShowFailed = true))
        assertTrue(ChatOverlayPolicy.canRestoreVisibleAfterCapture(true, true, lastShowFailed = false))
        assertFalse(ChatOverlayPolicy.canRestoreVisibleAfterCapture(true, false, lastShowFailed = false))
    }

    @Test
    fun `源码检查对话后台显示结果保持与窗口重试链路`() {
        val controller = source("src/main/java/com/wizard/wmb/ui/overlay/ChatOverlayController.kt")
        assertTrue(controller.contains("ChatOverlayPolicy.isChatActive(lastSnapshot)"))
        assertTrue(controller.contains("chatResultPending = true"))
        assertTrue(controller.contains("scheduleChatResultTimeout()"))
        assertTrue(controller.contains("CHAT_RESULT_KEEP_TIMEOUT_MS"))
        assertTrue(controller.contains("ChatOverlayPolicy.shouldKeepChatResult("))
        assertTrue(controller.contains("ChatOverlayPolicy.shouldResetUserClosed("))
        assertTrue(controller.contains("scheduleShowRetry()"))
        assertTrue(controller.contains("chatNeedsOverlay = chatNeedsOverlay"))
        assertTrue(controller.contains("wantedVisible = true"))
        assertTrue(controller.contains("等待悬浮小窗宿主绑定后显示"))
        assertTrue(controller.contains("!wantedVisible || !isVisible"))
        assertTrue(controller.contains("ChatOverlayPolicy.canRestoreVisibleAfterCapture("))

        val service = source("src/main/java/com/wizard/wmb/ui/overlay/ChatOverlayService.kt")
        assertTrue(service.contains("对话进行中 · "))
        assertTrue(service.contains("退出应用后在悬浮窗查看对话流"))
        assertTrue(service.contains("对话已完成 · 退出应用后在悬浮窗查看结果"))
        assertTrue(service.contains("已显示对话结果 · "))
        assertTrue(service.contains("悬浮窗显示失败，正在自动重试"))
        assertTrue(service.contains("captureHidden = false"))
        assertTrue(service.contains("touchBlocked = false"))
        assertTrue(service.contains("createdContainer.visibility = View.VISIBLE"))
        assertTrue(service.contains("visibility=\${createdContainer.visibility} alpha=\${params.alpha}"))
        assertTrue(service.contains("windowAdded=\$windowAdded rootContainer=\${rootContainer != null}"))
    }

    @Test
    fun `前台服务提升契约与后台启动限制策略`() {
        assertTrue(ChatOverlayPolicy.canStartForegroundService(appInForeground = true, serviceRequested = false, hasHost = false))
        assertFalse(ChatOverlayPolicy.canStartForegroundService(appInForeground = false, serviceRequested = false, hasHost = false))
        assertFalse(ChatOverlayPolicy.canStartForegroundService(appInForeground = true, serviceRequested = true, hasHost = false))
        assertFalse(ChatOverlayPolicy.canStartForegroundService(appInForeground = true, serviceRequested = false, hasHost = true))

        val service = source("src/main/java/com/wizard/wmb/ui/overlay/ChatOverlayService.kt")
        val startIdx = service.indexOf("override fun onStartCommand(")
        assertTrue(startIdx > 0)
        val bodyStart = service.indexOf("{", startIdx)
        val promoteIdx = service.indexOf("promoteToForeground()", bodyStart)
        val actionIdx = service.indexOf("val action = intent?.action", bodyStart)
        val logIdx = service.indexOf("收到服务启动命令", bodyStart)
        val whenIdx = service.indexOf("when (intent?.action)", bodyStart)
        assertTrue("onStartCommand 必须先调用 promoteToForeground", promoteIdx > bodyStart)
        assertTrue("promote 必须在读取 action 之前", promoteIdx < actionIdx)
        assertTrue("promote 必须在日志之前", promoteIdx < logIdx)
        assertTrue("promote 必须在动作分发 before", promoteIdx < whenIdx)
        assertTrue(service.contains("if (!promoteToForeground())"))

        val promoteStart = service.indexOf("private fun promoteToForeground()")
        val promoteEnd = service.indexOf("private fun startForegroundSafe", promoteStart)
        val promoteBody = service.substring(promoteStart, promoteEnd)
        assertTrue(promoteBody.contains("buildMinimalNotification()"))
        assertTrue(promoteBody.contains("emergencyStopAfterForegroundFailure("))
        assertTrue(promoteBody.contains("startForegroundSafe(fullNotification)"))
        assertTrue(promoteBody.contains("startForegroundSafe(minimal)"))
        assertTrue(promoteBody.contains("catch (t: Throwable)"))

        val emergencyStart = service.indexOf("private fun emergencyStopAfterForegroundFailure")
        val emergencyEnd = service.indexOf("private fun attachHostIfNeeded", emergencyStart)
        val emergency = service.substring(emergencyStart, emergencyEnd)
        assertTrue(emergency.contains("stopForeground(STOP_FOREGROUND_REMOVE)"))
        assertTrue(emergency.contains("stopSelf()"))
        assertTrue(emergency.contains("controller.onServiceStartFailed"))

        val controller = source("src/main/java/com/wizard/wmb/ui/overlay/ChatOverlayController.kt")
        assertTrue(controller.contains("fun canStartServiceNow(): Boolean = appInForeground && startedActivities > 0"))
        assertTrue(controller.contains("ChatOverlayPolicy.canStartForegroundService(foregroundForService, serviceRequested, host != null)"))
        assertTrue(controller.contains("ChatOverlayPolicy.canStartForegroundService(canStartServiceNow(), serviceRequested, host != null)"))
        assertTrue(controller.contains("应用在后台，跳过启动悬浮小窗前台服务"))
        assertTrue(controller.contains("应用在后台且宿主未绑定，不发起新的前台服务启动"))
        assertTrue(controller.contains("分类=\$kind"))
        // 唯一启动入口在 ensureServiceStarted 内部
        assertEquals(1, controller.split("ChatOverlayService.start(appContext, intent)").size - 1)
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
        assertTrue(service.contains("controller.onServiceStartFailed(this, reason, cause)"))
        assertTrue(service.contains("controller.onServiceDestroyed(this)"))
        assertTrue(service.contains("使用完整通知调用 startForeground 失败，改用最小通知"))
        assertTrue(service.contains("提升悬浮小窗前台服务出现未预期异常，立即停止服务"))
        assertTrue(service.contains("CoroutineExceptionHandler"))
    }
}
