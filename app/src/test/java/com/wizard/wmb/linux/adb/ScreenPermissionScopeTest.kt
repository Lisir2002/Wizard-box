package com.wizard.wmb.linux.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 屏幕授权三档生效范围（本轮 / 对话页面 / 本工作区）、轮次图像清理与“先确认后生效”顺序的回归测试。
 *
 * 纯策略与临时目录清理直接执行；UI/管理器/提示词通过源码静态检查锁定关键约束，避免后续回退到
 * 「等待确认也发通知」「确认前抓帧」或固定「当前对话内有效」的旧语义。
 */
class ScreenPermissionScopeTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码文件：$path（cwd=${File(".").absolutePath}）")
    }

    private fun mainRoot(): File =
        listOf(File("src/main"), File("app/src/main")).firstOrNull { it.isDirectory }
            ?: error("找不到主源码目录（cwd=${File(".").absolutePath}）")

    private fun grant(
        scope: ScreenGrantScope,
        conversationId: String = "conv-a",
        workspaceId: String = "ws-a",
        mode: ScreenAccessMode = ScreenAccessMode.CONTROL,
        streamMode: ScreenStreamMode = ScreenStreamMode.CONTINUOUS,
        token: String = "turn-1",
        owner: String = conversationId,
        grantedAtMs: Long = 100L,
    ) = ScreenGrant(
        conversationId = conversationId,
        workspaceId = workspaceId,
        mode = mode,
        streamMode = streamMode,
        grantedAtMs = grantedAtMs,
        scope = scope,
        ownerConversationId = owner,
        turnToken = token,
    )

    @Test
    fun `三档范围判定与默认范围升级沿用当前范围`() {
        assertEquals(ScreenGrantScope.TURN, ScreenGrantPolicy.defaultScopeFor(null))
        val convGrant = grant(ScreenGrantScope.CONVERSATION, token = "turn-2")
        assertEquals(ScreenGrantScope.CONVERSATION, ScreenGrantPolicy.defaultScopeFor(convGrant))
        val wsGrant = grant(ScreenGrantScope.WORKSPACE, token = "turn-2")
        assertEquals(ScreenGrantScope.WORKSPACE, ScreenGrantPolicy.defaultScopeFor(wsGrant))

        // 首次申请默认本轮对话；升级权限档时默认沿用当前范围
        val first = ScreenAccessRequest(
            id = 1L,
            conversationId = "conv-a",
            action = "screen",
            requiredMode = ScreenAccessMode.VIEW,
            currentMode = ScreenAccessMode.NONE,
            defaultStreamMode = ScreenStreamMode.ON_DEMAND,
        )
        assertNull(first.currentScope)
        assertEquals(ScreenGrantScope.TURN, first.defaultScope)
        assertFalse(first.upgradeOnly)

        val upgrade = ScreenAccessRequest(
            id = 2L,
            conversationId = "conv-a",
            action = "tap",
            requiredMode = ScreenAccessMode.CONTROL,
            currentMode = ScreenAccessMode.VIEW,
            defaultStreamMode = ScreenStreamMode.CONTINUOUS,
            currentScope = ScreenGrantScope.CONVERSATION,
            defaultScope = ScreenGrantScope.CONVERSATION,
            turnToken = "turn-2",
        )
        assertTrue(upgrade.upgradeOnly)
        assertEquals(ScreenGrantScope.CONVERSATION, upgrade.defaultScope)
        assertEquals(ScreenGrantScope.CONVERSATION, ScreenGrantPolicy.resolveScope(upgrade, null))
        assertEquals(ScreenGrantScope.WORKSPACE, ScreenGrantPolicy.resolveScope(upgrade, ScreenGrantScope.WORKSPACE))

        // 本轮授权只在同一轮同一对话有效
        val turn = grant(ScreenGrantScope.TURN, token = "turn-1", mode = ScreenAccessMode.VIEW)
        assertTrue(ScreenGrantPolicy.canUse(turn, "conv-a", "ws-a", ScreenAccessMode.VIEW, "turn-1"))
        assertFalse(ScreenGrantPolicy.canUse(turn, "conv-a", "ws-a", ScreenAccessMode.CONTROL, "turn-1"))
        assertFalse("轮次令牌不匹配即过期", ScreenGrantPolicy.canUse(turn, "conv-a", "ws-a", ScreenAccessMode.VIEW, "turn-2"))
        assertFalse("本轮授权不能跨对话", ScreenGrantPolicy.canUse(turn, "conv-b", "ws-a", ScreenAccessMode.VIEW, "turn-1"))
        assertFalse(ScreenGrantPolicy.canUse(turn, "conv-a", "ws-b", ScreenAccessMode.VIEW, "turn-1"))

        // 对话页面授权仅归发起页对话；同一对话跨轮更新令牌后有效
        val conv = grant(ScreenGrantScope.CONVERSATION, token = "turn-2")
        assertTrue(ScreenGrantPolicy.canUse(conv, "conv-a", "ws-a", ScreenAccessMode.CONTROL, "turn-2"))
        assertFalse(ScreenGrantPolicy.canUse(conv, "conv-b", "ws-a", ScreenAccessMode.CONTROL, "turn-2"))
        assertFalse(ScreenGrantPolicy.canUse(conv, "conv-a", "ws-a", ScreenAccessMode.CONTROL, "turn-3"))
        assertFalse("暂停状态（令牌清空）不能直接使用", ScreenGrantPolicy.canUse(conv.copy(turnToken = ""), "conv-a", "ws-a", ScreenAccessMode.VIEW, "turn-2"))

        // 工作区授权同工作区跨对话复用，但换工作区/令牌失效后不可用
        val ws = grant(ScreenGrantScope.WORKSPACE, conversationId = "conv-a", owner = "conv-a", token = "turn-2")
        assertTrue(ScreenGrantPolicy.canUse(ws, "conv-b", "ws-a", ScreenAccessMode.CONTROL, "turn-2"))
        assertFalse(ScreenGrantPolicy.canUse(ws, "conv-b", "ws-b", ScreenAccessMode.CONTROL, "turn-2"))
        assertFalse(ScreenGrantPolicy.canUse(ws, "conv-b", "ws-a", ScreenAccessMode.CONTROL, "turn-9"))

        assertEquals("turn", ScreenGrantScope.TURN.wire)
        assertEquals("conversation", ScreenGrantScope.CONVERSATION.wire)
        assertEquals("workspace", ScreenGrantScope.WORKSPACE.wire)
        assertEquals(ScreenGrantScope.WORKSPACE, ScreenGrantScope.fromWire("WORKSPACE"))
        assertEquals(ScreenGrantScope.TURN, ScreenGrantScope.fromWire("unknown"))
        assertTrue(ScreenGrantScope.TURN.isDefault)
        assertFalse(ScreenGrantScope.WORKSPACE.isDefault)
    }

    @Test
    fun `轮次结束动作 对话页离开动作与下轮恢复符合三档生命周期`() {
        // TURN：轮次结束撤销授权，且不能跨轮恢复
        val turn = grant(ScreenGrantScope.TURN, token = "t1")
        assertEquals(ScreenTurnEndAction.REVOKE, ScreenGrantPolicy.turnEndAction(turn, "ws-a", "conv-a"))
        assertTrue(ScreenGrantPolicy.turnEndRequiresCleanup(ScreenTurnEndAction.REVOKE))
        assertFalse(ScreenGrantPolicy.canResumeOnTurnBegin(turn, "ws-a", "conv-a"))
        assertNull(ScreenGrantPolicy.resumeGrantForTurn(turn, "ws-a", "conv-a", "t2"))
        assertEquals(ScreenTurnEndAction.NONE, ScreenGrantPolicy.turnEndAction(turn, "ws-b", "conv-a"))
        assertFalse(ScreenGrantPolicy.turnEndRequiresCleanup(ScreenTurnEndAction.NONE))

        // CONVERSATION：每轮结束暂停并清理，但保留授权；同一对话页下一轮自动恢复
        val conv = grant(ScreenGrantScope.CONVERSATION, token = "t1")
        assertEquals(ScreenTurnEndAction.PAUSE, ScreenGrantPolicy.turnEndAction(conv, "ws-a", "conv-a"))
        assertTrue(ScreenGrantPolicy.turnEndRequiresCleanup(ScreenTurnEndAction.PAUSE))
        assertTrue(ScreenGrantPolicy.canResumeOnTurnBegin(conv, "ws-a", "conv-a"))
        assertFalse("对话页面授权不能给同工作区其他对话复用", ScreenGrantPolicy.canResumeOnTurnBegin(conv, "ws-a", "conv-b"))
        val resumedConv = ScreenGrantPolicy.resumeGrantForTurn(conv, "ws-a", "conv-a", "t2")!!
        assertEquals("t2", resumedConv.turnToken)
        assertEquals("conv-a", resumedConv.conversationId)
        assertEquals("conv-a", resumedConv.ownerConversationId)
        assertEquals(ScreenGrantScope.CONVERSATION, resumedConv.scope)
        assertTrue(ScreenGrantPolicy.canUse(resumedConv, "conv-a", "ws-a", ScreenAccessMode.VIEW, "t2"))
        assertFalse(ScreenGrantPolicy.canUse(resumedConv, "conv-a", "ws-a", ScreenAccessMode.VIEW, "t1"))

        // WORKSPACE：跨对话页复用并绑定当前对话，离开原对话页不误撤
        val ws = grant(ScreenGrantScope.WORKSPACE, conversationId = "conv-a", owner = "conv-a", token = "t1")
        assertEquals(ScreenTurnEndAction.PAUSE, ScreenGrantPolicy.turnEndAction(ws, "ws-a", "conv-a"))
        assertTrue(ScreenGrantPolicy.canResumeOnTurnBegin(ws, "ws-a", "conv-b"))
        val resumedWs = ScreenGrantPolicy.resumeGrantForTurn(ws, "ws-a", "conv-b", "t2")!!
        assertEquals("conv-b", resumedWs.conversationId)
        assertEquals("conv-a", resumedWs.ownerConversationId)
        assertEquals(ScreenGrantScope.WORKSPACE, resumedWs.scope)
        assertTrue(ScreenGrantPolicy.canUse(resumedWs, "conv-b", "ws-a", ScreenAccessMode.CONTROL, "t2"))
        assertFalse(ScreenGrantPolicy.canUse(resumedWs, "conv-b", "ws-b", ScreenAccessMode.CONTROL, "t2"))
        assertFalse("切换工作区后不能恢复", ScreenGrantPolicy.canResumeOnTurnBegin(ws, "ws-b", "conv-b"))
        assertNull(ScreenGrantPolicy.resumeGrantForTurn(ws, "ws-b", "conv-b", "t2"))

        // 离开对话页：只撤销属于该页的 CONVERSATION 授权；WORKSPACE 始终保留
        assertEquals(ScreenConversationCloseAction.REVOKE, ScreenGrantPolicy.conversationCloseAction(conv, "ws-a", "conv-a"))
        assertEquals(ScreenConversationCloseAction.NONE, ScreenGrantPolicy.conversationCloseAction(conv, "ws-a", "conv-b"))
        assertEquals(ScreenConversationCloseAction.KEEP_WORKSPACE, ScreenGrantPolicy.conversationCloseAction(ws, "ws-a", "conv-a"))
        assertEquals(ScreenConversationCloseAction.KEEP_WORKSPACE, ScreenGrantPolicy.conversationCloseAction(ws, "ws-a", "conv-b"))
        assertEquals(ScreenConversationCloseAction.KEEP_WORKSPACE, ScreenGrantPolicy.conversationCloseAction(resumedWs, "ws-a", "conv-b"))
    }

    @Test
    fun `每轮结束清理临时PNG只删屏幕帧文件不误删附件与生成图`() {
        val root = Files.createTempDirectory("wmb-screen-clean").toFile()
        try {
            val cacheDir = File(root, ScreenFrameFiles.RELATIVE_DIR).apply { mkdirs() }
            val frame1 = File(cacheDir, "frame_1.png").apply { writeText("frame-1") }
            val frame2 = File(cacheDir, "frame_999.png").apply { writeText("frame-999") }
            val keepInSameDir = File(cacheDir, "preview.png").apply { writeText("preview") }
            val otherCacheDir = File(root, ".wizard-cache/other").apply { mkdirs() }
            val generated = File(otherCacheDir, "frame_1.png").apply { writeText("generated-image") }
            val userAttachment = File(root, "attachments/user-upload.png").apply {
                parentFile?.mkdirs()
                writeText("user-attachment")
            }
            val historical = File(root, "history/old-chat-image.png").apply {
                parentFile?.mkdirs()
                writeText("historical")
            }
            val nestedDir = File(cacheDir, "nested").apply { mkdirs() }
            val nestedFrame = File(nestedDir, "frame_7.png").apply { writeText("nested") }

            assertTrue(ScreenFrameFiles.isFrameFile("frame_1.png"))
            assertTrue(ScreenFrameFiles.isFrameFile("frame_abc.png"))
            assertFalse(ScreenFrameFiles.isFrameFile("frame_.png"))
            assertFalse(ScreenFrameFiles.isFrameFile("preview.png"))
            assertFalse(ScreenFrameFiles.isFrameFile("xframe_1.png"))
            assertFalse(ScreenFrameFiles.isFrameFile("frame_1.jpg"))

            assertEquals(2, ScreenFrameFiles.cleanup(root))
            assertFalse(frame1.exists())
            assertFalse(frame2.exists())
            assertTrue("同目录非 frame_*.png 不能误删", keepInSameDir.exists())
            assertTrue("其他缓存/生成图片不能误删", generated.exists())
            assertTrue("用户附件不能误删", userAttachment.exists())
            assertTrue("历史附件不能误删", historical.exists())
            assertTrue("只扫描 adb-screen 目录下直接帧文件", nestedFrame.exists())

            // 异常中断/残留的临时 PNG 再次扫描也会被清理（幂等）
            val residue = File(cacheDir, "frame_1001.png").apply { writeText("residue") }
            assertEquals(1, ScreenFrameFiles.cleanup(root))
            assertFalse(residue.exists())
            assertEquals(0, ScreenFrameFiles.cleanup(root))
            assertEquals(0, ScreenFrameFiles.cleanup(null))

            val adb = source("src/main/java/com/wizard/wmb/linux/adb/AdbDeviceManager.kt")
            assertTrue("截图临时路径与清理规则必须一致", adb.contains("\".wizard-cache/adb-screen/frame_"))
            assertTrue(adb.contains("ScreenFrameFiles.cleanup(runtime.workDir(workspaceId))"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `源码检查等待确认阶段不发通知且确认前没有抓帧输入法或采样副作用`() {
        val notifier = source("src/main/java/com/wizard/wmb/linux/adb/AdbScreenNotifier.kt")
        assertTrue(notifier.contains("val active = state.activeMode != ScreenAccessMode.NONE"))
        val activePos = notifier.indexOf("val active = state.activeMode != ScreenAccessMode.NONE")
        val cancelPos = notifier.indexOf("if (!active) {", activePos)
        assertTrue("未真正生效（含 pending request）必须取消/不发通知", cancelPos > activePos)
        assertFalse("通知不能把 pending request 当作展示条件", notifier.contains("state.request"))
        assertFalse("不能出现等待确认通知文案", notifier.contains("等待确认："))
        assertFalse(notifier.contains("val pending ="))
        assertTrue("通知包含范围与自动删除说明", notifier.contains("state.scope.label") && notifier.contains("本轮采样图像在回答结束后自动删除"))
        assertTrue("轮次结束按授权是否保留更新通知", notifier.contains("本轮采样图像已清空，后台采样已暂停"))

        val adb = source("src/main/java/com/wizard/wmb/linux/adb/AdbDeviceManager.kt")
        val ensureStart = adb.indexOf("private suspend fun ensureScreenAccess(")
        val ensureEnd = adb.indexOf("private suspend fun awaitAutoReconnectBriefly(", ensureStart)
        assertTrue(ensureStart >= 0 && ensureEnd > ensureStart)
        val ensure = adb.substring(ensureStart, ensureEnd)
        assertTrue("申请阶段只发布确认请求并等待", ensure.contains("pendingScreen = pending") && ensure.contains("pending.deferred.await()"))
        assertFalse("确认前不能抓帧", ensure.contains("grabFrame("))
        assertFalse("确认前不能截屏", ensure.contains("captureFrameLocked("))
        assertFalse("确认前不能启动后台采样", ensure.contains("startBackgroundSampling("))
        assertTrue(ensure.contains("ScreenGrantPolicy.defaultScopeFor(current)"))
        assertTrue(ensure.contains("currentScope = current?.scope"))
        assertTrue("拒绝/超时/失效明确提示重新申请", ensure.contains("请重新发起权限申请"))

        val deviceStart = adb.indexOf("suspend fun deviceTool(args: JSONObject)")
        val deviceEnd = adb.indexOf("private suspend fun deviceStatusOutcome", deviceStart)
        val device = adb.substring(deviceStart, deviceEnd)
        val ensureCallPos = device.indexOf("when (val access = ensureScreenAccess(")
        val deniedPos = device.indexOf("is ScreenAccessOutcome.Denied -> return ToolOutcome")
        val grantedPos = device.indexOf("is ScreenAccessOutcome.Granted -> access.grant")
        val screenCallPos = device.indexOf("\"screen\" -> screenTool(args, grant)")
        assertTrue(ensureCallPos >= 0 && deniedPos > ensureCallPos && grantedPos > deniedPos && screenCallPos > grantedPos)
        assertFalse("Denied 分支前不能执行屏幕动作", device.substring(0, ensureCallPos).contains("screenTool("))

        val respondStart = adb.indexOf("fun respondScreenAccess(")
        val respondEnd = adb.indexOf("/** 用户显式停止屏幕会话", respondStart)
        val respond = adb.substring(respondStart, respondEnd)
        assertTrue(respond.contains("if (allow && mode != ScreenAccessMode.NONE && _state.value.enabled)"))
        val allowPos = respond.indexOf("if (allow && mode != ScreenAccessMode.NONE && _state.value.enabled)")
        val grantPos = respond.indexOf("val g = ScreenGrant(")
        assertTrue("只有确认允许分支才创建授权", grantPos > allowPos)
        assertTrue(respond.contains("ScreenGrantPolicy.resolveScope(p.request, scope)"))
        assertTrue(respond.contains("ownerConversationId = p.request.conversationId"))
        assertFalse("拒绝分支不能创建 ScreenGrant", respond.substring(0, allowPos).contains("ScreenGrant("))
        // 等待用户确认时绝不启动后台采样/输入法；startBackgroundSampling 只在 granted != null 分支
        val grantedBranch = respond.indexOf("if (granted != null)")
        val startSample = respond.indexOf("startBackgroundSampling(granted)")
        assertTrue(startSample > grantedBranch)
        assertFalse(respond.substring(0, grantedBranch).contains("startBackgroundSampling("))

        val dialog = source("src/main/java/com/wizard/wmb/ui/chat/ScreenAccessDialog.kt")
        assertTrue(dialog.contains("var selectedScope by remember(request.id) { mutableStateOf(request.defaultScope) }"))
        assertTrue(dialog.contains("ScreenGrantScope.entries.forEach"))
        assertTrue(dialog.contains("onClick = { onDecision(true, selectedMode, selectedStream, selectedScope) }"))
        assertTrue(dialog.contains("onClick = { onDecision(false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND, selectedScope) }"))
        assertTrue(dialog.contains("本轮采样图像在回答结束后自动删除"))
        assertTrue("确认按钮文案与当前选择可见", dialog.contains("当前选择：") && dialog.contains("（当前默认）"))
    }

    @Test
    fun `源码检查微信兼容读取点击开关只弹确认 确认前不写系统无障碍设置`() {
        val perm = source("src/main/java/com/wizard/wmb/ui/screens/profile/PermissionsScreen.kt")
        val switchStart = perm.indexOf("WizardSwitch(", perm.indexOf("微信兼容读取（无障碍）"))
        val switchEnd = perm.indexOf("Spacer(Modifier.height(8.dp))", switchStart)
        assertTrue(switchStart >= 0 && switchEnd > switchStart)
        val switchBlock = perm.substring(switchStart, switchEnd)
        assertTrue("开关状态绑定已生效状态", switchBlock.contains("checked = wechatA11yOn"))
        assertTrue("确认弹窗打开前开关保持关闭（不修改 wechatA11yOn）", switchBlock.contains("showWechatA11yConfirm = true"))
        assertFalse("点击开启不能提前 applyWechatA11y(true)", switchBlock.contains("applyWechatA11y(true)"))
        assertFalse("点击开启不能提前调用 setWechatA11yEnabled", switchBlock.contains("setWechatA11yEnabled"))

        val confirmStart = perm.indexOf("if (showWechatA11yConfirm)")
        val confirmEnd = perm.indexOf("private fun PermissionItemCard", confirmStart)
        assertTrue(confirmStart >= 0 && confirmEnd > confirmStart)
        val confirmBlock = perm.substring(confirmStart, confirmEnd)
        val confirmButtonPos = confirmBlock.indexOf("text = \"同意并开启\"")
        val applyPos = confirmBlock.indexOf("applyWechatA11y(true)")
        assertTrue(confirmButtonPos >= 0 && applyPos > confirmButtonPos)
        val cancelStart = confirmBlock.indexOf("text = \"取消\"")
        val confirmPartEnd = confirmBlock.indexOf("dismissButton")
        assertTrue(confirmButtonPos < confirmPartEnd && cancelStart > confirmPartEnd)
        val cancelBlock = confirmBlock.substring(confirmBlock.indexOf("dismissButton"))
        assertFalse("取消不能调用 applyWechatA11y", cancelBlock.contains("applyWechatA11y"))
        assertTrue(cancelBlock.contains("showWechatA11yConfirm = false"))

        val applyStart = perm.indexOf("val applyWechatA11y: (Boolean) -> Unit")
        val applyEnd = perm.indexOf("ProfileSubPage(", applyStart)
        val applyBlock = perm.substring(applyStart, applyEnd)
        assertTrue("真正写入只在 applyWechatA11y 中传参数", applyBlock.contains("setWechatA11yEnabled(enable)"))
        assertFalse("不能硬编码提前开启", applyBlock.contains("setWechatA11yEnabled(true)"))
        assertTrue("成功后再刷新开关状态", applyBlock.contains("wechatA11yEnabled = result.enabled"))
        assertTrue("失败时回读系统状态保持关闭", applyBlock.contains("wechatA11yEnabled = WechatA11ySettings.isEnabledInSystem(context)"))
        assertTrue(perm.contains("确认前开关保持关闭"))
        assertTrue(perm.contains("屏幕自动化授权与采样清理"))
    }

    @Test
    fun `源码检查轮次收尾统一入口与采样图不进入消息持久化`() {
        val vm = source("src/main/java/com/wizard/wmb/ui/vm/ChatViewModel.kt")
        assertTrue("每轮生成唯一轮次令牌", vm.contains("activeTurnToken = UUID.randomUUID().toString()"))
        val runRoundsStart = vm.indexOf("private suspend fun runRounds(")
        val runRoundsHead = vm.substring(runRoundsStart, runRoundsStart + 1400)
        assertTrue("runRounds 开始登记轮次令牌", runRoundsHead.contains("repo.adbDeviceManager.beginScreenTurn(workspaceId, conversationId, turnToken)"))
        assertTrue(vm.contains("private fun cleanupTurnScreen(reason: String)"))
        assertTrue(vm.contains("repo.adbDeviceManager.endScreenTurn(workspaceId, conversationId, token, reason)"))
        val stopStart = vm.indexOf("fun stop()")
        val stopEnd = vm.indexOf("fun respondApproval", stopStart)
        assertTrue("stop() 必须走轮次收尾", vm.substring(stopStart, stopEnd).contains("cleanupTurnScreen("))
        val finishStart = vm.indexOf("private fun finishLive(")
        val finishHead = vm.substring(finishStart, finishStart + 1800)
        assertTrue("finishLive 正常/停止/失败/取消都清理", finishHead.contains("cleanupTurnScreen("))
        val clearedStart = vm.indexOf("override fun onCleared()")
        val clearedEnd = vm.indexOf("private fun fallbackReplyContext", clearedStart)
        val clearedBlock = vm.substring(clearedStart, clearedEnd)
        assertTrue("onCleared 清理本轮采样", clearedBlock.contains("cleanupTurnScreen("))
        assertTrue("onCleared 只撤销属于本页的授权，不误撤工作区", clearedBlock.contains("closeConversationScreen("))
        assertFalse("onCleared 不能直接全量 revokeScreenAccess", clearedBlock.contains("revokeScreenAccess("))

        val msg = source("src/main/java/com/wizard/wmb/core/model/ChatMessage.kt")
        val opBlock = msg.substring(msg.indexOf("data class ChatOp("), msg.indexOf("sealed interface ChatBlock"))
        assertFalse("ChatOp 不保存采样图/EncodedMedia", opBlock.contains("EncodedMedia") || Regex("\\bmedia\\b").containsMatchIn(opBlock))
        val msgBlock = msg.substring(msg.indexOf("data class ChatMessage("), msg.indexOf("data class ChatAttachment("))
        assertFalse("ChatMessage 不保存采样图/base64", msgBlock.contains("EncodedMedia") || msgBlock.contains("base64"))
        val aiTool = source("src/main/java/com/wizard/wmb/core/model/AiTool.kt")
        assertTrue("AiToolResult.media 仅为本轮内存临时媒体，不写入持久化消息", aiTool.contains("本次工具结果携带的图片") && aiTool.contains("不写入持久化消息"))
        assertTrue(aiTool.contains("data class AiToolRound("))
        // toolRounds 是 runRounds 局部变量，只在一轮回答内存中回传模型；不会被持久化到消息库
        assertTrue(vm.contains("val toolRounds = mutableListOf<AiToolRound>()"))
        assertTrue(vm.contains("results += AiToolResult(call.id, call.name, outcome.output, outcome.isError, outcome.media)"))
        assertFalse("ChatOp 构造不能带媒体", Regex("ChatOp\\([^)]*media\\s*=", RegexOption.DOT_MATCHES_ALL).containsMatchIn(vm.substring(0, vm.indexOf("private fun finishLive("))))
    }

    @Test
    fun `源码检查三档生命周期实现 工作区失效与清理开关`() {
        val adb = source("src/main/java/com/wizard/wmb/linux/adb/AdbDeviceManager.kt")
        assertTrue(adb.contains("private val activeTurns = HashMap<String, String>()"))
        assertTrue(adb.contains("fun beginScreenTurn("))
        assertTrue(adb.contains("fun endScreenTurn("))
        assertTrue(adb.contains("fun closeConversationScreen("))
        assertTrue(adb.contains("fun onWorkspaceSwitched("))
        assertTrue(adb.contains("ScreenGrantPolicy.turnEndAction(g, workspaceId, conversationId)"))
        assertTrue(adb.contains("ScreenGrantPolicy.conversationCloseAction(screenGrant, workspaceId, conversationId)"))
        assertTrue(adb.contains("ScreenGrantPolicy.resumeGrantForTurn(g, workspaceId, conversationId, turnToken)"))
        assertTrue(adb.contains("onlyScope = ScreenGrantScope.CONVERSATION"))
        assertTrue(adb.contains("ownerConversationId = conversationId"))
        assertTrue("轮次结束必须暂停后台采样", adb.contains("stopBackgroundSampling()"))
        assertTrue("轮次结束必须清内存帧缓存", adb.contains("clearFrameCache()"))
        assertTrue("轮次结束必须扫描清理临时 PNG", adb.contains("cleanupScreenTempFiles(workspaceId)"))
        assertTrue("新一轮自动恢复采样", adb.contains("resumeBackgroundSampling(activeGrant)"))
        assertTrue("暂停状态进入通知/UI", adb.contains("samplingPaused = g != null && !turnActive"))
        assertTrue(adb.contains("turnCleared = g != null && turnClearedAtMs > 0L"))
        assertTrue(adb.contains("ownerConversationId = g?.ownerConversationId"))
        assertTrue("TURN 授权轮次结束清空", adb.contains("screenGrant = g.copy(turnToken = \"\")"))

        val repo = source("src/main/java/com/wizard/wmb/data/Repository.kt")
        assertTrue("切换工作区立即失效屏幕授权", repo.contains("adbDeviceManager.onWorkspaceSwitched()"))
        assertTrue("新建/删除工作区同样失效", repo.contains("adbDeviceManager.onWorkspaceSwitched(\"工作区已删除") || repo.contains("adbDeviceManager.onWorkspaceSwitched()"))
        assertTrue("断开/关闭设备控制仍全量撤销", adb.contains("revokeScreenInternal(null, \"设备控制已关闭，屏幕会话已结束\")"))
    }

    @Test
    fun `源码检查UI与提示词已更新三档范围且无旧固定文案`() {
        val main = mainRoot()
        val forbidden = listOf("当前对话内有效", "仅当前对话", "只在当前对话有效", "只对当前对话有效", "授权只在当前对话")
        val offenders = ArrayList<String>()
        main.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml") }.forEach { file ->
            val text = runCatching { file.readText() }.getOrNull().orEmpty()
            forbidden.forEach { phrase ->
                if (text.contains(phrase)) offenders += "${file.relativeTo(main)}: $phrase"
            }
        }
        assertTrue("主源码不得残留旧固定文案：$offenders", offenders.isEmpty())

        val dialog = source("src/main/java/com/wizard/wmb/ui/chat/ScreenAccessDialog.kt")
        assertTrue(dialog.contains("ScreenGrantScope.entries.forEach"))
        assertTrue(dialog.contains("权限生效范围"))
        assertTrue(dialog.contains("已清空本轮采样图像并暂停后台采样，等待下一轮自动恢复"))
        assertTrue(dialog.contains("本轮采样图像在回答结束后自动删除"))

        val device = source("src/main/java/com/wizard/wmb/ui/screens/profile/DeviceControlScreen.kt")
        assertTrue(device.contains("InfoRow(\"生效范围\""))
        assertTrue(device.contains("等待下一轮（本轮采样图像已清理"))
        assertTrue(device.contains("已清理本轮采样"))
        assertTrue(device.contains("scope = scope"))
        assertTrue(device.contains("屏幕授权、三档生效范围与双档权限"))
        assertTrue(device.contains("确认前不会抓帧"))

        val chat = source("src/main/java/com/wizard/wmb/ui/screens/ChatScreen.kt")
        assertTrue(chat.contains("onDecision = { allow, mode, streamMode, scope ->"))
        assertTrue(chat.contains("respondScreenAccess(request.id, allow, mode, streamMode, scope)"))

        val perm = source("src/main/java/com/wizard/wmb/ui/screens/profile/PermissionsScreen.kt")
        assertTrue(perm.contains("屏幕自动化授权与采样清理"))
        assertTrue(perm.contains("本轮对话（默认") && perm.contains("对话页面（") && perm.contains("本工作区（"))
        assertTrue(perm.contains("确认前不会抓帧"))

        val tool = source("src/main/java/com/wizard/wmb/core/agent/AgentTool.kt")
        assertTrue(tool.contains("权限生效范围（本轮对话，默认/对话页面/本工作区）"))
        assertTrue(tool.contains("每轮回答结束") && tool.contains("自动删除本轮采样图像"))
        assertTrue(tool.contains("确认前不会抓帧"))
        assertTrue(tool.contains("重新发起权限申请"))

        val prompt = source("src/main/java/com/wizard/wmb/core/agent/prompt/AgentPromptContributors.kt")
        assertTrue(prompt.contains("权限生效范围：本轮对话，默认/对话页面/本工作区"))
        assertTrue(prompt.contains("自动删除本轮采样图像并暂停后台采样"))
        assertTrue(prompt.contains("确认前不会抓帧"))

        val registry = source("src/main/java/com/wizard/wmb/core/agent/CodeModeRegistry.kt")
        assertTrue(registry.contains("权限生效范围（本轮对话，默认/对话页面/本工作区）"))
        assertTrue(registry.contains("每轮回答结束自动删除本轮采样图像"))
        assertTrue(registry.contains("确认前不抓帧"))

        val models = source("src/main/java/com/wizard/wmb/linux/adb/AdbScreenModels.kt")
        assertTrue(models.contains("enum class ScreenGrantScope"))
        assertTrue(models.contains("TURN(") && models.contains("CONVERSATION(") && models.contains("WORKSPACE("))
        assertTrue(models.contains("object ScreenGrantPolicy"))
        assertTrue(models.contains("object ScreenFrameFiles"))
    }
}
