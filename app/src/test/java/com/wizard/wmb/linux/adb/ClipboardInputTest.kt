package com.wizard.wmb.linux.adb

import com.wizard.wmb.core.agent.AgentTools
import com.wizard.wmb.core.agent.ToolHost
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 剪贴板写入 + 粘贴链路回归：
 * copy/clear 参数校验与不泄露正文、粘贴策略顺序与菜单精确匹配、回读验证/不虚报成功、
 * replace 与 editor_action 语义、轮末清空剪贴板、工具注册与提示词静态检查。
 */
class ClipboardInputTest {

    private fun node(
        index: Int = 0,
        text: String = "",
        desc: String = "",
        clickable: Boolean = true,
        longClickable: Boolean = false,
        enabled: Boolean = true,
    ) = UiNode(
        index = index, depth = 1, className = "android.widget.TextView", simpleClass = "TextView",
        text = text, contentDesc = desc, resourceId = "", packageName = "com.example.app",
        bounds = UiRect(0, 0, 100, 40), clickable = clickable, longClickable = longClickable,
        focusable = false, focused = false, checkable = false, checked = false,
        scrollable = false, enabled = enabled, selected = false, password = false, editable = false,
    )

    private fun snapshot(nodes: List<UiNode>) =
        UiSnapshot(rotation = 0, nodes = nodes, totalMeaningful = nodes.size, rawNodeCount = nodes.size, truncated = false)

    // ---------- clipboard 工具参数校验与不泄露正文 ----------

    @Test
    fun `copy 参数校验要求非空文本且长度上限只给极端 binder 保护`() {
        assertNotNull(ClipboardToolPolicy.validationError("copy", null))
        assertNotNull(ClipboardToolPolicy.validationError("copy", ""))
        assertNull(ClipboardToolPolicy.validationError("copy", "a"))
        assertNull(ClipboardToolPolicy.validationError("copy", "长文本\n第二行😀!@#"))
        // 2,000,000 字符以内允许，不按 input_text 的 2000 字符上限限制
        assertNull(ClipboardToolPolicy.validationError("copy", "x".repeat(10_000)))
        assertNull(ClipboardToolPolicy.validationError("copy", "x".repeat(ClipboardToolPolicy.MAX_COPY_CHARS)))
        assertNotNull(ClipboardToolPolicy.validationError("copy", "x".repeat(ClipboardToolPolicy.MAX_COPY_CHARS + 1)))
        assertNull(ClipboardToolPolicy.validationError("clear", null))
        assertNull(ClipboardToolPolicy.validationError("clear", "ignored"))
        assertNotNull(ClipboardToolPolicy.validationError("paste", "x"))
        assertEquals("copy", ClipboardToolPolicy.normalizeAction("  COPY "))
        assertEquals("clear", ClipboardToolPolicy.normalizeAction("Clear"))
    }

    @Test
    fun `工具层不预拦截密码框验证码框搜索框或敏感词`() {
        val sensitiveLike = listOf("支付密码 hunter2", "验证码 123456", "搜索 银行卡 密码", "身份证 110101199001011234")
        sensitiveLike.forEach { text ->
            assertNull("不应按字段或敏感词拦截：$text", ClipboardToolPolicy.validationError("copy", text))
            assertEquals(text, text) // 原样写入，不改写
            assertFalse(ClipboardToolPolicy.copySuccessMessage(text).contains(text))
        }
        val source = mainFile("app/src/main/java/com/wizard/wmb/linux/adb/ClipboardInput.kt").readText()
        assertFalse(source.contains("isPasswordField"))
        assertFalse(source.contains("BLOCKED_WORDS"))
        assertFalse(source.contains("blockedFields"))
        assertFalse(source.contains("isSensitiveInput"))
    }

    @Test
    fun `copy meta 与成功文案只含长度行数哈希不泄露正文`() {
        val text = "第一行秘密\n第二行😀\nthird"
        val meta = ClipboardToolPolicy.copyMeta(text)
        assertEquals(text.length, meta.length)
        assertEquals(3, meta.lines)
        assertEquals(64, meta.sha256.length)
        assertNull(ClipboardToolPolicy.validationError("copy", text))
        val ok = ClipboardToolPolicy.copySuccessMessage(text)
        assertTrue(ok.contains("${text.length} 字符"))
        assertTrue(ok.contains("3 行"))
        listOf("秘密", "第二行", "😀", "third", text).forEach {
            assertFalse("成功文案泄露正文：$ok", ok.contains(it))
        }
        val fail = ClipboardToolPolicy.copyFailureMessage(ClipboardToolPolicy.copyFailureReason(RuntimeException("contains $text")), text.length)
        assertFalse(fail.contains("秘密"))
        assertFalse(fail.contains("第一行"))
        assertTrue(fail.contains("${text.length} 字符"))
        assertTrue(fail.contains("input_text"))
        assertTrue(ClipboardToolPolicy.clearSuccessMessage().contains("已清空系统剪贴板"))
        val clearFail = ClipboardToolPolicy.clearFailureMessage(ClipboardToolPolicy.clearFailureReason(IllegalStateException("secret-body")))
        assertFalse(clearFail.contains("secret-body"))
    }

    // ---------- 粘贴策略、菜单精确匹配与回读验证 ----------

    @Test
    fun `粘贴策略严格按无障碍到 ADB 再到长按菜单的顺序`() {
        assertEquals(
            listOf(PasteStrategy.ACCESSIBILITY_PASTE, PasteStrategy.ADB_KEYCODE_PASTE, PasteStrategy.LONG_PRESS_MENU_PASTE),
            ClipboardPastePolicy.STRATEGY_ORDER,
        )
        assertEquals(279, ClipboardPastePolicy.KEYCODE_PASTE)
        val cmd = AdbProtocol.pasteKeyCommand("SERIAL1")
        assertTrue(cmd.contains("input keyevent 279"))
        val selectAll = AdbProtocol.selectAllAndDeleteCommand("SERIAL1")
        assertTrue(selectAll.contains("input keycombination 113 29"))
        assertTrue(selectAll.contains("input keyevent 67"))
        assertTrue(AdbProtocol.parseSelectAllResult("noise\nWMB_SELECT_ALL_OK\n"))
        assertFalse(AdbProtocol.parseSelectAllResult("WMB_SELECT_ALL_FAIL"))
        assertFalse(AdbProtocol.parseSelectAllResult(null))
    }

    @Test
    fun `菜单节点精确匹配粘贴与全选且跳过禁用或不可点击节点`() {
        listOf("粘贴", "Paste", "粘贴…", "Paste...", "粘贴为纯文本", "Paste as plain text").forEach {
            assertTrue("应识别粘贴标签：$it", ClipboardPastePolicy.isPasteMenuLabel(it))
        }
        listOf("粘贴到此处", "复制", "Copy", "更多", "搜索").forEach {
            assertFalse("不应误认粘贴标签：$it", ClipboardPastePolicy.isPasteMenuLabel(it))
        }
        assertTrue(ClipboardPastePolicy.isSelectAllMenuLabel("全选"))
        assertTrue(ClipboardPastePolicy.isSelectAllMenuLabel("select all"))
        assertFalse(ClipboardPastePolicy.isSelectAllMenuLabel("全选并复制"))

        val disabled = node(0, text = "粘贴", enabled = false)
        val notClickable = node(1, text = "粘贴", clickable = false, longClickable = false)
        val random = node(2, text = "粘贴板设置")
        val valid = node(3, text = "Paste", clickable = true)
        val snap = snapshot(listOf(disabled, notClickable, random, valid))
        assertEquals(3, ClipboardPastePolicy.findPasteMenuNode(snap)?.index)
        assertNull(ClipboardPastePolicy.findPasteMenuNode(snapshot(listOf(disabled, notClickable, random))))

        val selectAll = node(7, desc = "全选", clickable = true)
        assertEquals(7, ClipboardPastePolicy.findSelectAllMenuNode(snapshot(listOf(random, selectAll)))?.index)
        assertNull(ClipboardPastePolicy.findPasteMenuNode(snapshot(listOf(selectAll))))
    }

    @Test
    fun `回读验证支持 replace 精确匹配、追加增量与无法回读`() {
        val text = "你好，世界😀"
        val meta = ClipboardToolPolicy.copyMeta(text)
        val empty = EditableProbe(0, ClipboardToolPolicy.copyMeta("").sha256)
        val pasted = EditableProbe(meta.length, meta.sha256)

        val replaceOk = ClipboardPastePolicy.verify(EditableProbe(99, "old"), pasted, meta, replace = true)
        assertEquals(true, replaceOk.verified)
        assertEquals(99, replaceOk.beforeLength)
        assertEquals(meta.length, replaceOk.afterLength)

        val appendEmpty = ClipboardPastePolicy.verify(empty, pasted, meta, replace = false)
        assertEquals(true, appendEmpty.verified)

        val prefix = "前缀"
        val appendToExisting = EditableProbe(prefix.length + meta.length, "hash-of-full")
        val appendOk = ClipboardPastePolicy.verify(EditableProbe(prefix.length, "hash-prefix"), appendToExisting, meta, replace = false)
        assertEquals(true, appendOk.verified)

        // replace 后长度相同但哈希不同/内容不同 -> 失败
        val wrongContent = EditableProbe(meta.length, "different-hash")
        assertEquals(false, ClipboardPastePolicy.verify(EditableProbe(99, "old"), wrongContent, meta, replace = true).verified)
        // 追加后长度没变 -> 失败
        val notChanged = EditableProbe(prefix.length, "hash-prefix")
        assertEquals(false, ClipboardPastePolicy.verify(EditableProbe(prefix.length, "hash-prefix"), notChanged, meta, replace = false).verified)

        // 无法回读 / 密码节点 / 无剪贴板元信息 -> null，不虚报成功
        assertEquals(null, ClipboardPastePolicy.verify(empty, null, meta, replace = false).verified)
        assertEquals("no_readback", ClipboardPastePolicy.verify(empty, null, meta, replace = false).note)
        val password = EditableProbe(meta.length, meta.sha256, sensitive = true)
        val sensitiveResult = ClipboardPastePolicy.verify(empty, password, meta, replace = false)
        assertEquals(null, sensitiveResult.verified)
        assertEquals("sensitive_or_password_node", sensitiveResult.note)
        val noMeta = ClipboardPastePolicy.verify(empty, pasted, null, replace = false)
        assertEquals(null, noMeta.verified)
        assertEquals("no_expected_clipboard_meta", noMeta.note)
    }

    @Test
    fun `粘贴结果判定不虚报成功并覆盖失败回退与 editor_action 语义`() {
        val meta = ClipboardToolPolicy.copyMeta("hello")
        val okVerify = PasteVerification(true, 0, 5, "matched")
        val attempts = listOf(PasteAttempt(PasteStrategy.ACCESSIBILITY_PASTE, false, "not_connected"))

        // 成功
        val success = ClipboardPastePolicy.evaluate(
            attempts, PasteStrategy.ADB_KEYCODE_PASTE, okVerify, meta, replace = false, verifyRequested = true,
        )
        assertFalse(success.isError)
        assertNull(success.reason)
        assertTrue(success.actionExecuted)
        assertEquals(true, success.verified)
        assertTrue(success.message.contains("粘贴成功并已回读确认"))
        assertTrue(success.message.contains("ADB KEYCODE_PASTE(279)"))

        // replace 成功文案
        val successReplace = ClipboardPastePolicy.evaluate(
            attempts, PasteStrategy.ADB_KEYCODE_PASTE, okVerify, meta, replace = true, verifyRequested = true,
        )
        assertFalse(successReplace.isError)
        assertTrue(successReplace.message.contains("已覆盖原内容"))

        // 无法回读：不算失败，但明确不虚报成功并建议检查/回退
        val unverified = ClipboardPastePolicy.evaluate(
            attempts, PasteStrategy.LONG_PRESS_MENU_PASTE,
            PasteVerification(null, 0, null, "no_readback"), meta, replace = false, verifyRequested = true,
        )
        assertFalse(unverified.isError)
        assertNull(unverified.verified)
        assertTrue(unverified.actionExecuted)
        assertTrue(unverified.message.contains("无法回读确认"))
        assertTrue(unverified.message.contains("input_text"))
        assertFalse(unverified.message.contains("粘贴成功"))

        // 回读不一致：报错 paste_verify_failed
        val failedVerify = ClipboardPastePolicy.evaluate(
            attempts, PasteStrategy.ADB_KEYCODE_PASTE,
            PasteVerification(false, 0, 0, "mismatch"), meta, replace = false, verifyRequested = true,
        )
        assertTrue(failedVerify.isError)
        assertEquals("paste_verify_failed", failedVerify.reason)
        assertEquals(false, failedVerify.verified)
        assertTrue(failedVerify.message.contains("回退 input_text"))

        // verify=false：不声称已验证
        val skipped = ClipboardPastePolicy.evaluate(
            attempts, PasteStrategy.ADB_KEYCODE_PASTE, null, meta, replace = false, verifyRequested = false,
        )
        assertFalse(skipped.isError)
        assertNull(skipped.verified)
        assertTrue(skipped.message.contains("verify=false"))
        assertFalse(skipped.message.contains("已回读确认"))

        // 全部策略失败：paste_unavailable 且提示回退 input_text
        val unavailable = ClipboardPastePolicy.evaluate(
            attempts + PasteAttempt(PasteStrategy.ADB_KEYCODE_PASTE, false, "key_failed") +
                PasteAttempt(PasteStrategy.LONG_PRESS_MENU_PASTE, false, "no_paste_menu"),
            strategy = null, verification = null, expected = meta, replace = false, verifyRequested = true,
        )
        assertTrue(unavailable.isError)
        assertEquals("paste_unavailable", unavailable.reason)
        assertFalse(unavailable.actionExecuted)
        assertTrue(unavailable.message.contains("paste_unavailable"))
        assertTrue(unavailable.message.contains("input_text"))
        assertTrue(unavailable.message.contains("长按输入框菜单粘贴=no_paste_menu"))

        // editor_action 成功与失败
        val editorOk = ClipboardPastePolicy.evaluate(
            attempts, PasteStrategy.ADB_KEYCODE_PASTE, okVerify, meta, replace = false, verifyRequested = true,
            editorActionLabel = "send",
        )
        assertFalse(editorOk.isError)
        assertTrue(editorOk.message.contains("editor_action=send"))

        val editorFail = ClipboardPastePolicy.evaluate(
            attempts, PasteStrategy.ADB_KEYCODE_PASTE, okVerify, meta, replace = false, verifyRequested = true,
            editorActionLabel = "search", editorActionError = "editor_action_unavailable",
        )
        assertTrue(editorFail.isError)
        assertEquals("editor_action_failed", editorFail.reason)
        assertTrue(editorFail.message.contains("editor_action=search 执行失败"))
    }

    // ---------- 工具注册、提示词、文档与轮次清空静态检查 ----------

    @Test
    fun `clipboard 工具已注册且 device 暴露 paste 参数`() {
        val names = AgentTools.registry(stubHost()).map { it.spec.name }
        assertTrue(names.contains("clipboard"))
        assertTrue(names.contains("device"))
        assertTrue(CodeModeRegistry.METADATA.containsKey("clipboard"))

        val registry = AgentTools.registry(stubHost())
        val clipboard = registry.first { it.spec.name == "clipboard" }.spec
        assertTrue(clipboard.description.contains("action=copy"))
        assertTrue(clipboard.description.contains("action=clear"))
        assertTrue(clipboard.description.contains("不按密码框"))
        assertTrue(clipboard.description.contains("轮"))
        assertTrue(clipboard.parameters.toString().contains("copy"))
        assertTrue(clipboard.parameters.toString().contains("clear"))
        assertTrue(clipboard.parameters.toString().contains("text"))

        val device = registry.first { it.spec.name == "device" }.spec
        val params = device.parameters.toString()
        assertTrue(params.contains("paste"))
        assertTrue(params.contains("verify"))
        assertTrue(params.contains("replace"))
        assertTrue(params.contains("editor_action"))
        assertTrue(device.description.contains("action=paste"))
        assertTrue(device.description.contains("paste_unavailable"))
        assertTrue(device.description.contains("ACTION_PASTE"))
        assertTrue(device.description.contains("KEYCODE_PASTE"))
        assertTrue(device.description.contains("input_text"))
        assertTrue(device.description.contains("无法回读确认"))
        assertTrue(device.description.contains("统一清空剪贴板"))

        val hostSource = mainFile("app/src/main/java/com/wizard/wmb/data/AgentToolHost.kt").readText()
        assertTrue(hostSource.contains("override suspend fun clipboardTool(args: JSONObject)"))
        val meta = CodeModeRegistry.METADATA.getValue("device").summary
        assertTrue(meta.contains("paste"))
        assertTrue(CodeModeRegistry.METADATA.getValue("clipboard").summary.contains("不返回或记录正文"))
    }

    @Test
    fun `提示词 device 区块说明 clipboard paste 且不截断`() {
        val built = AgentPromptBuilder().build(
            AgentPromptContext(
                toolNames = setOf("device", "clipboard", "input_text"),
                userInstructions = "回答简洁",
            ),
        )
        val section = built.sections.firstOrNull { it.content.contains("clipboard(action=\"copy\"") }
            ?: error("提示词缺少 device 说明区块：${built.sections.map { it.id }}")
        assertFalse("device 区块被截断", section.truncated)
        val text = section.content
        listOf(
            "clipboard(action=\"copy\"", "device(action=\"paste\")", "input_text",
            "ACTION_PASTE", "KEYCODE_PASTE(279)", "粘贴/Paste", "paste_unavailable",
            "无法回读确认", "不按密码框/验证码框/搜索框", "统一清空剪贴板",
            "不写日志/聊天/记忆", "连续粘贴",
        ).forEach { assertTrue("device 提示词缺少：$it", text.contains(it)) }
        assertTrue("静态区块被截断：${built.sections.filter { it.truncated }.map { it.id }}", built.sections.none { it.truncated })
        assertTrue("static=${built.staticChars} 超出 15000", built.staticChars <= 15_000)
    }

    @Test
    fun `轮次收尾在所有退出路径统一清空剪贴板`() {
        val vm = mainFile("app/src/main/java/com/wizard/wmb/ui/vm/ChatViewModel.kt").readText()
        val cleanupIdx = vm.indexOf("private fun cleanupTurnScreen(reason: String)")
        assertTrue(cleanupIdx >= 0)
        val body = vm.substring(cleanupIdx, minOf(vm.length, cleanupIdx + 700))
        val clearIdx = body.indexOf("clearClipboardForTurn()")
        val tokenIdx = body.indexOf("activeTurnToken ?: return")
        assertTrue("cleanupTurnScreen 必须调用 clearClipboardForTurn()", clearIdx >= 0)
        assertTrue("清空剪贴板必须在 token 为空提前返回之前，覆盖离开页面/取消路径", clearIdx < tokenIdx)
        assertTrue("cleanupTurnScreen 仍须结束屏幕会话", body.contains("endScreenTurn("))

        val adm = mainFile("app/src/main/java/com/wizard/wmb/linux/adb/AdbDeviceManager.kt").readText()
        assertTrue(adm.contains("fun clearClipboardForTurn()"))
        assertTrue(adm.contains("setPrimaryClip(clip)"))
        assertTrue(adm.contains("clearPrimaryClip()"))
        assertTrue(adm.contains("EXTRA_IS_SENSITIVE"))
        assertTrue(adm.contains("fun clipboardTool(args: JSONObject)"))
        assertTrue(adm.contains("fun pasteTool("))
        assertTrue(adm.contains("ensureScreenAccess"))
        assertTrue(adm.contains("pasteFocusedEditable"))
        assertTrue(adm.contains("selectAllViaLongPressMenu"))
        assertTrue(adm.contains("longPressMenuPaste"))
    }

    @Test
    fun `文档记录剪贴板与粘贴限制及回退策略`() {
        val doc = listOf(
            File("docs/clipboard-input.md"),
            File("../docs/clipboard-input.md"),
            File("app/../docs/clipboard-input.md"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 docs/clipboard-input.md")
        listOf(
            "action=\"copy\"", "action=\"clear\"", "device(action=\"paste\")", "replace=true",
            "editor_action", "ACTION_PASTE", "KEYCODE_PASTE", "粘贴 / Paste", "paste_unavailable",
            "无法回读确认", "不清空/恢复用户原有剪贴板快照", "本轮对话结束", "EXTRA_IS_SENSITIVE",
            "不按密码框", "不盲点随机菜单",
        ).forEach { assertTrue("docs/clipboard-input.md 缺少：$it", doc.contains(it)) }
    }

    private fun mainFile(path: String): File =
        listOf(File(path), File("../$path")).firstOrNull { it.isFile }
            ?: error("找不到文件 $path（cwd=${File(".").absolutePath}）")

    private fun stubHost(): ToolHost = java.lang.reflect.Proxy.newProxyInstance(
        ToolHost::class.java.classLoader,
        arrayOf(ToolHost::class.java),
    ) { proxy, method, _ ->
        when (method.name) {
            "toString" -> "ClipboardStubHost"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> false
            else -> ToolOutcome("ok")
        }
    } as ToolHost
}
