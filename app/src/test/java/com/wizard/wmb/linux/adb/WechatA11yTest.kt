package com.wizard.wmb.linux.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WechatA11yTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码文件：$path（cwd=${File(".").absolutePath}）")
    }

    // ---- 1. enabled_accessibility_services 字符串处理 ----

    @Test
    fun `无障碍服务列表追加去重且保留其他服务`() {
        val own = WechatA11ySettings.COMPONENT
        val otherA = "com.foo/.FooService"
        val otherB = "com.bar/com.bar.BarService"
        assertEquals(own, WechatA11ySettings.mergeEnabledServices(null))
        assertEquals(own, WechatA11ySettings.mergeEnabledServices(""))
        assertEquals(own, WechatA11ySettings.mergeEnabledServices("null"))
        assertEquals("$otherA:$otherB:$own", WechatA11ySettings.mergeEnabledServices("$otherA:$otherB"))
        assertEquals("$otherA:$otherB:$own", WechatA11ySettings.mergeEnabledServices("$otherA:null:$otherB:"))
        assertEquals("$otherA:$otherB:$own", WechatA11ySettings.mergeEnabledServices("$otherA:$otherB:$otherA"))
        // 已存在长/短组件写法时不重复追加，并规范化为标准组件名、保留其他服务
        assertEquals("$otherA:$own:$otherB", WechatA11ySettings.mergeEnabledServices("$otherA:$own:$otherB"))
        assertEquals("$otherA:$own:$otherB", WechatA11ySettings.mergeEnabledServices("$otherA:com.wizard.wmb/.SelectToSpeakService:$otherB"))
        assertEquals("$otherA:$own:$otherB", WechatA11ySettings.mergeEnabledServices("$otherA:com.wizard.wmb/.google.android.accessibility.selecttospeak.SelectToSpeakService:$otherB"))
        assertEquals("$own:$otherA", WechatA11ySettings.mergeEnabledServices("com.wizard.wmb/.SelectToSpeakService:$otherA:$own"))
        assertEquals("$otherA:$own", WechatA11ySettings.mergeEnabledServices("$otherA:$own:$own"))
    }

    @Test
    fun `短长组件名兼容识别与关闭仅移除自身`() {
        val own = WechatA11ySettings.COMPONENT
        assertTrue(WechatA11ySettings.isOwnComponent(own))
        assertTrue(WechatA11ySettings.isOwnComponent("com.wizard.wmb/.SelectToSpeakService"))
        assertTrue(WechatA11ySettings.isOwnComponent("com.wizard.wmb/.google.android.accessibility.selecttospeak.SelectToSpeakService"))
        assertTrue(WechatA11ySettings.isOwnComponent("com.wizard.wmb/SelectToSpeakService"))
        assertFalse(WechatA11ySettings.isOwnComponent("com.foo/.FooService"))
        assertFalse(WechatA11ySettings.isOwnComponent("com.wizard.wmb/.OtherService"))
        assertFalse(WechatA11ySettings.isOwnComponent("null"))
        assertFalse(WechatA11ySettings.isOwnComponent(""))

        val otherA = "com.foo/.FooService"
        val otherB = "com.bar/com.bar.BarService"
        assertEquals("$otherA:$otherB", WechatA11ySettings.removeOwnComponent("$otherA:$own:$otherB"))
        assertEquals("$otherA:$otherB", WechatA11ySettings.removeOwnComponent("$otherA:com.wizard.wmb/.SelectToSpeakService:$otherB"))
        assertEquals("$otherA", WechatA11ySettings.removeOwnComponent("com.wizard.wmb/.SelectToSpeakService:$otherA"))
        assertEquals("", WechatA11ySettings.removeOwnComponent(own))
        assertEquals("", WechatA11ySettings.removeOwnComponent(null))
        assertTrue(WechatA11ySettings.isOwnComponentEnabled("$otherA:$own"))
        assertTrue(WechatA11ySettings.isOwnComponentEnabled("com.wizard.wmb/.SelectToSpeakService"))
        assertFalse(WechatA11ySettings.isOwnComponentEnabled(otherA))
    }

    @Test
    fun `关闭时仅在列表为空才关闭 accessibility_enabled`() {
        assertFalse(WechatA11ySettings.accessibilityEnabledAfterDisable("")!!)
        assertFalse(WechatA11ySettings.accessibilityEnabledAfterDisable("null")!!)
        assertNull(WechatA11ySettings.accessibilityEnabledAfterDisable("com.foo/.FooService"))
        val serial = "10.0.2.2:45679"
        val own = WechatA11ySettings.COMPONENT
        val enableCmd = AdbProtocol.accessibilitySettingsWriteCommand(serial, "com.foo/.FooService:$own", true)
        assertTrue(enableCmd.contains("settings put secure enabled_accessibility_services"))
        assertTrue(enableCmd.contains("settings put secure accessibility_enabled 1"))
        assertTrue(
            "开启时先写服务列表再写 accessibility_enabled",
            enableCmd.indexOf("settings put secure enabled_accessibility_services") <
                enableCmd.indexOf("settings put secure accessibility_enabled 1"),
        )
        assertTrue(enableCmd.contains("com.foo/.FooService:$own"))
        val disableWithOther = AdbProtocol.accessibilitySettingsWriteCommand(serial, "com.foo/.FooService", null)
        assertTrue(disableWithOther.contains("settings put secure enabled_accessibility_services"))
        assertFalse("保留其他无障碍服务时不能误关 accessibility_enabled", disableWithOther.contains("settings put secure accessibility_enabled"))
        val disableEmpty = AdbProtocol.accessibilitySettingsWriteCommand(serial, "", false)
        assertTrue(disableEmpty.contains("settings put secure accessibility_enabled 0"))
    }

    @Test
    fun `ADB 无障碍读写命令与输出解析`() {
        val serial = "10.0.2.2:45679"
        val read = AdbProtocol.accessibilitySettingsReadCommand(serial)
        assertTrue(read.contains("settings get secure enabled_accessibility_services"))
        assertTrue(read.contains("settings get secure accessibility_enabled"))
        assertTrue(read.contains(AdbProtocol.A11Y_SERVICES_MARKER))
        assertTrue(read.contains(AdbProtocol.A11Y_ENABLED_MARKER))
        val own = WechatA11ySettings.COMPONENT
        val value = "com.foo/.FooService:$own"
        val write = AdbProtocol.accessibilitySettingsWriteCommand(serial, value, true)
        assertTrue("冒号值需放在单引号参数内传递", write.contains("'$value'"))
        assertTrue(write.contains("settings put secure accessibility_enabled 1"))

        val raw = "* daemon not running; starting now at tcp:5037\n" +
            "${AdbProtocol.A11Y_SERVICES_MARKER}\n$value\n" +
            "${AdbProtocol.A11Y_ENABLED_MARKER}\n1\n"
        val parsed = AdbProtocol.parseAccessibilitySettingsOutput(raw)
        assertNotNull(parsed)
        assertEquals(value, parsed!!.enabledServices)
        assertTrue(parsed.accessibilityEnabled)
        val nullParsed = AdbProtocol.parseAccessibilitySettingsOutput(
            "${AdbProtocol.A11Y_SERVICES_MARKER}\nnull\n${AdbProtocol.A11Y_ENABLED_MARKER}\n0\n",
        )!!
        assertNull(nullParsed.enabledServices)
        assertFalse(nullParsed.accessibilityEnabled)
        assertNull(AdbProtocol.parseAccessibilitySettingsOutput("no markers"))
        assertNull(AdbProtocol.parseAccessibilitySettingsOutput("${AdbProtocol.A11Y_SERVICES_MARKER}\na\n${AdbProtocol.A11Y_ENABLED_MARKER}\nweird\n"))
    }

    // ---- 2. 服务配置 / Manifest / ProGuard 静态校验 ----

    @Test
    fun `无障碍服务 Manifest 与配置 XML 静态校验`() {
        val manifest = source("src/main/AndroidManifest.xml")
        val start = manifest.indexOf("com.google.android.accessibility.selecttospeak.SelectToSpeakService")
        assertTrue(start > 0)
        val serviceStart = manifest.lastIndexOf("<service", start)
        val serviceEnd = manifest.indexOf("</service>", start)
        assertTrue(serviceStart in 0 until serviceEnd)
        val serviceBlock = manifest.substring(serviceStart, serviceEnd)
        assertTrue(serviceBlock.contains("android:name=\"com.google.android.accessibility.selecttospeak.SelectToSpeakService\""))
        assertTrue(serviceBlock.contains("android:permission=\"android.permission.BIND_ACCESSIBILITY_SERVICE\""))
        assertTrue(serviceBlock.contains("android:exported=\"true\""))
        assertTrue(serviceBlock.contains("<action android:name=\"android.accessibilityservice.AccessibilityService\" />"))
        assertTrue(serviceBlock.contains("android:name=\"android.accessibilityservice\""))
        assertTrue(serviceBlock.contains("android:resource=\"@xml/wechat_a11y_service\""))
        assertTrue(serviceBlock.contains("@string/wechat_a11y_service_label"))
        assertTrue(serviceBlock.contains("@string/wechat_a11y_service_description"))
        assertFalse("不能声明独立 process", serviceBlock.contains("android:process"))
        val strings = source("src/main/res/values/strings.xml")
        assertTrue(strings.contains("微信兼容界面读取"))

        val xml = source("src/main/res/xml/wechat_a11y_service.xml")
        assertTrue(xml.contains("android:canRetrieveWindowContent=\"true\""))
        assertTrue(xml.contains("android:accessibilityFeedbackType=\"feedbackSpoken\""))
        assertTrue(xml.contains("android:accessibilityEventTypes=\"typeWindowStateChanged|typeWindowContentChanged\""))
        assertTrue(
            xml.contains(
                "android:accessibilityFlags=\"flagDefault|flagReportViewIds|flagIncludeNotImportantViews|flagRetrieveInteractiveWindows\"",
            ),
        )
        assertTrue(xml.contains("android:packageNames=\"com.tencent.mm\""))
        assertFalse("只能监听微信，不能包含其他包名", xml.contains("packageNames=\"com.tencent.mm,") || xml.contains("packageNames=\"com.tencent.mm|"))
        assertTrue(xml.contains("android:notificationTimeout=\"50\""))
        assertFalse("不能声明 isAccessibilityTool=true", xml.contains("isAccessibilityTool=\"true\""))
        assertFalse(xml.contains("android:isAccessibilityTool"))
    }

    @Test
    fun `服务类 FQCN 与 R8 keep 规则保留`() {
        val service = source("src/main/java/com/google/android/accessibility/selecttospeak/SelectToSpeakService.kt")
        assertTrue(service.contains("package com.google.android.accessibility.selecttospeak"))
        assertTrue(service.contains("class SelectToSpeakService : AccessibilityService()"))
        assertTrue(service.contains("override fun onServiceConnected()"))
        assertTrue(service.contains("override fun onAccessibilityEvent("))
        assertTrue(service.contains("override fun onInterrupt()"))
        assertTrue(service.contains("override fun onDestroy()"))
        assertTrue(service.contains("rootInActiveWindow"))
        val proguard = source("proguard-rules.pro")
        assertTrue(proguard.contains("-keep class com.google.android.accessibility.selecttospeak.SelectToSpeakService { *; }"))
        val bridge = source("src/main/java/com/wizard/wmb/linux/adb/WechatA11yBridge.kt")
        assertTrue(bridge.contains("WECHAT_PACKAGE"))
        assertTrue(bridge.contains("isWithheld"))
        assertTrue(bridge.contains("REASON_WITHHELD"))
        assertTrue(bridge.contains("rootInActiveWindow") || service.contains("rootInActiveWindow"))
    }

    // ---- 3. 节点树构建 / 截断 / withheld ----

    @Test
    fun `withheld 判定严格匹配空根节点`() {
        assertTrue(WechatA11yTreeBuilder.isWithheld("", 0, UiRect(0, 0, 0, 0)))
        assertTrue(WechatA11yTreeBuilder.isWithheld(null, 0, UiRect(0, 0, 0, 0)))
        assertTrue(WechatA11yTreeBuilder.isWithheld("   ", 0, UiRect(10, 10, 10, 10)))
        assertFalse(WechatA11yTreeBuilder.isWithheld("android.widget.FrameLayout", 0, UiRect(0, 0, 1080, 2400)))
        assertFalse(WechatA11yTreeBuilder.isWithheld("android.widget.FrameLayout", 2, UiRect(0, 0, 1080, 2400)))
        assertFalse(WechatA11yTreeBuilder.isWithheld("", 1, UiRect(0, 0, 1080, 2400)))
    }

    @Test
    fun `无障碍节点构建复用过滤密码打码与 children 结构`() {
        val raw = listOf(
            A11yRawNode(0, "android.widget.FrameLayout", "", "根节点", "", "com.tencent.mm", UiRect(0, 0, 1080, 2400)),
            A11yRawNode(1, "android.widget.TextView", "微信", "标题", "", "com.tencent.mm", UiRect(0, 80, 1080, 180)),
            A11yRawNode(1, "android.widget.EditText", "secret123", "密码", "com.tencent.mm:id/pwd", "com.tencent.mm", UiRect(40, 240, 1040, 360), clickable = true, editable = true, password = true),
            A11yRawNode(1, "android.view.View", "", "", "", "com.tencent.mm", UiRect(0, 400, 1080, 500)),
            A11yRawNode(1, "android.widget.Button", "发送", "", "com.tencent.mm:id/send", "com.tencent.mm", UiRect(900, 2200, 1060, 2300), clickable = true, longClickable = true, checkable = false, checked = false, enabled = true, focusable = true, focused = false, selected = false),
            A11yRawNode(0, "android.widget.TextView", "自身悬浮窗", "", "", "com.wizard.wmb", UiRect(0, 0, 100, 100)),
        )
        val snapshot = WechatA11yTreeBuilder.build(raw, rawVisited = 9)
        assertNotNull(snapshot)
        snapshot!!
        assertEquals(9, snapshot.rawNodeCount)
        assertEquals(4, snapshot.totalMeaningful)
        assertEquals(4, snapshot.nodes.size)
        assertEquals(listOf(0, 1, 2, 3), snapshot.nodes.map { it.index })
        assertEquals("根节点", snapshot.nodes[0].contentDesc)
        assertEquals("微信", snapshot.nodes[1].text)
        assertEquals("••••••", snapshot.nodes[2].text)
        assertTrue(snapshot.nodes[2].password)
        assertTrue(snapshot.nodes[2].editable)
        assertEquals("发送", snapshot.nodes[3].text)
        assertTrue(snapshot.nodes[3].clickable)
        assertTrue(snapshot.nodes[3].longClickable)
        // 过滤空白布局节点后按深度栈恢复 children（TextView/EditText/Button 均为根的直接子节点）
        assertEquals(listOf(1, 2, 3), snapshot.nodes[0].children)
        assertTrue(snapshot.nodes[1].children.isEmpty())
        assertTrue(snapshot.nodes[2].children.isEmpty())
        assertNull(WechatA11yTreeBuilder.build(emptyList()))
    }

    @Test
    fun `无障碍节点树截断保留关键按钮且按原顺序重编号`() {
        val raw = ArrayList<A11yRawNode>()
        raw += A11yRawNode(0, "android.widget.FrameLayout", "", "", "", "com.tencent.mm", UiRect(0, 0, 1080, 2400))
        var y = 100
        for (i in 0 until 165) {
            raw += A11yRawNode(1, "android.widget.TextView", "普通文本$i", "", "", "com.tencent.mm", UiRect(0, y, 1080, y + 20))
            y += 22
        }
        raw += A11yRawNode(1, "android.widget.Button", "底部语音", "语音消息", "", "com.tencent.mm", UiRect(120, 2200, 280, 2300), clickable = true)
        raw += A11yRawNode(1, "android.widget.Button", "底部发送", "", "", "com.tencent.mm", UiRect(900, 2200, 1060, 2300), clickable = true)
        val snapshot = WechatA11yTreeBuilder.build(raw, maxNodes = 160)
        assertNotNull(snapshot)
        snapshot!!
        assertTrue(snapshot.truncated)
        assertEquals(160, snapshot.nodes.size)
        assertEquals(167, snapshot.totalMeaningful)
        assertEquals((0 until 160).toList(), snapshot.nodes.map { it.index })
        assertTrue(snapshot.nodes.any { it.text == "底部发送" && it.clickable })
        assertTrue(snapshot.nodes.any { it.text == "底部语音" && it.contentDesc == "语音消息" })
        val sendIndex = snapshot.nodes.indexOfFirst { it.text == "底部发送" }
        val voiceIndex = snapshot.nodes.indexOfFirst { it.text == "底部语音" }
        assertTrue(sendIndex >= 0 && voiceIndex >= 0)
        assertTrue("底部关键按钮保持原文档顺序", voiceIndex < sendIndex)
        assertNull(WechatA11yTreeBuilder.build(listOf(A11yRawNode(0, "android.widget.FrameLayout", "", "", "", "com.tencent.mm", UiRect(0, 0, 10, 10)))))
    }

    // ---- 4. 微信 UI 树来源策略与静态接入检查 ----

    @Test
    fun `前台包名解析与微信路由策略`() {
        val window = "mCurrentFocus=Window{1a2b3c u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}"
        assertEquals("com.tencent.mm", AdbProtocol.parseForegroundPackage(window))
        val activity = "  topResumedActivity=ActivityRecord{abc u0 com.foo.bar/.MainActivity t123}"
        assertEquals("com.foo.bar", AdbProtocol.parseForegroundPackage(activity))
        val focused = "mFocusedApp=ActivityRecord{abc u0 com.android.settings/.Settings t45}"
        assertEquals("com.android.settings", AdbProtocol.parseForegroundPackage(focused))
        assertNull(AdbProtocol.parseForegroundPackage("mCurrentFocus=null\nno package here"))
        val cmd = AdbProtocol.foregroundPackageCommand("10.0.2.2:45679")
        assertTrue(cmd.contains("dumpsys window"))
        assertTrue(cmd.contains("dumpsys activity activities"))

        assertEquals(UiTreePath.WECHAT_A11Y, WechatA11ySettings.selectUiTreePath("com.tencent.mm"))
        assertEquals(UiTreePath.ADB_UIAUTOMATOR, WechatA11ySettings.selectUiTreePath("com.foo"))
        assertEquals(UiTreePath.ADB_UIAUTOMATOR, WechatA11ySettings.selectUiTreePath(null))

        assertEquals(WechatA11yStatus.Disabled, WechatA11ySettings.statusFor(false, false))
        assertEquals(WechatA11ySettings.REASON_DISABLED, WechatA11ySettings.failureReason(WechatA11ySettings.statusFor(false, false)))
        assertEquals(WechatA11yStatus.EnabledNotConnected, WechatA11ySettings.statusFor(true, false))
        assertEquals(WechatA11ySettings.REASON_NOT_CONNECTED, WechatA11ySettings.failureReason(WechatA11ySettings.statusFor(true, false)))
        assertEquals(WechatA11yStatus.Connected, WechatA11ySettings.statusFor(true, true))
        assertEquals(WechatA11yStatus.Connected, WechatA11ySettings.statusFor(false, true))
        assertNull(WechatA11ySettings.failureReason(WechatA11yStatus.Connected))
    }

    @Test
    fun `源码检查微信走内置无障碍不误用 ADB 假树`() {
        val adb = source("src/main/java/com/wizard/wmb/linux/adb/AdbDeviceManager.kt")
        val dumpStart = adb.indexOf("private suspend fun dumpUiTree(")
        val loopPos = adb.indexOf("for (strategy in AdbProtocol.UI_DUMP_STRATEGIES)", dumpStart)
        val routePos = adb.indexOf("WechatA11ySettings.selectUiTreePath(foregroundPackage)", dumpStart)
        val branchPos = adb.indexOf("dumpWechatA11yUiTree()", routePos)
        assertTrue(dumpStart > 0 && loopPos > dumpStart && routePos > dumpStart && branchPos > routePos)
        assertTrue("必须先判断前台包名并决定来源，再进入 uiautomator 策略循环", routePos < loopPos && branchPos < loopPos)
        assertTrue(adb.contains("val foregroundPackage = detectForegroundPackage(grant, serialAt)"))
        val wechatDumpStart = adb.indexOf("private fun dumpWechatA11yUiTree()")
        val wechatDumpEnd = adb.indexOf("private fun storeUiSnapshot(", wechatDumpStart)
        val wechatDump = adb.substring(wechatDumpStart, wechatDumpEnd)
        assertFalse("微信路径不能走 uiautomator 循环/重试", wechatDump.contains("UI_DUMP_STRATEGIES"))
        assertTrue(wechatDump.contains("WechatA11ySettings.failureReason(status)"))
        assertTrue(wechatDump.contains("WechatA11yBridge.captureUiTree()"))
        assertTrue(wechatDump.contains("SOURCE_WECHAT_A11Y"))
        assertTrue(adb.contains("微信界面读取受限：请在 设置→权限管理 开启「微信兼容读取（无障碍）」"))
        assertTrue(adb.contains("reason=wechat_a11y_disabled"))
        assertTrue(adb.contains("reason=wechat_a11y_not_connected"))
        assertTrue(adb.contains("withheld/空树"))
        assertTrue(adb.contains("已跳过普通 uiautomator dump"))
        assertTrue(adb.contains("ui_source:") && adb.contains("dump.source"))
        assertTrue(adb.contains("微信界面已通过内置微信兼容无障碍服务读取"))

        val screenStart = adb.indexOf("private suspend fun screenTool(")
        val screenEnd = adb.indexOf("private data class UiDumpOutcome", screenStart)
        val screen = adb.substring(screenStart, screenEnd)
        assertTrue(screen.contains("dumpUiTree(grant, s)"))
        assertTrue(screen.contains("dump?.failureReason != null"))
        assertTrue(screen.contains("未能同步微信界面 UI 树"))
        assertTrue(screen.contains("未使用普通 uiautomator 假树"))
        assertTrue("微信读树失败仍返回截图", screen.contains("ToolOutcome(sb.toString(), media = collected.map { it.media })"))

        val uiStart = adb.indexOf("private suspend fun uiTool(")
        val uiEnd = adb.indexOf("// ---- 屏幕操作 ----", uiStart)
        val ui = adb.substring(uiStart, uiEnd)
        assertTrue(ui.contains("val wechatReason = dump.failureReason"))
        assertTrue(ui.contains("reason=\$wechatReason"))
        assertTrue(ui.contains("WechatA11ySettings.REASON_DISABLED"))
        assertTrue(ui.contains("WechatA11ySettings.REASON_NOT_CONNECTED"))
        assertTrue(ui.contains("WechatA11ySettings.REASON_WITHHELD"))
        assertTrue(ui.contains("不要凭截图目测坐标"))
        val failBranchEnd = ui.indexOf("// 失败视觉回退")
        val wechatFailBranch = ui.substring(ui.indexOf("if (wechatReason != null)"), failBranchEnd)
        assertFalse("微信结构化失败不能自动抓 ADB 截图猜坐标", wechatFailBranch.contains("grabFrame"))

        assertTrue(adb.contains("suspend fun setWechatA11yEnabled(enable: Boolean): WechatA11yToggleResult"))
        assertTrue(adb.contains("AdbProtocol.accessibilitySettingsReadCommand(activeSerial)"))
        assertTrue(adb.contains("AdbProtocol.accessibilitySettingsWriteCommand(activeSerial, next, accessibilityEnabled = true)"))
        assertTrue(adb.contains("WechatA11yBridge.disableSelf()"))
    }

    @Test
    fun `源码检查权限页二次确认与工具提示更新`() {
        val screen = source("src/main/java/com/wizard/wmb/ui/screens/profile/PermissionsScreen.kt")
        assertTrue(screen.contains("微信兼容读取（无障碍）"))
        assertTrue(screen.contains("showWechatA11yConfirm"))
        assertTrue(screen.contains("开启微信兼容读取（无障碍）？"))
        assertTrue(screen.contains("同意并开启"))
        assertTrue(screen.contains("拒绝") || screen.contains("取消"))
        assertTrue(screen.contains("读取微信界面控件与屏幕坐标"))
        assertTrue(screen.contains("仅监听微信 com.tencent.mm"))
        assertTrue(screen.contains("仅本机处理，不上传，不用于支付或密码页面"))
        assertTrue(screen.contains("SelectToSpeakService"))
        assertTrue(screen.contains("属于敏感无障碍权限"))
        assertTrue(screen.contains("前往系统无障碍设置"))
        assertTrue(screen.contains("setWechatA11yEnabled(enable)"))
        assertTrue(screen.contains("applyWechatA11y(true)"))
        assertTrue(screen.contains("applyWechatA11y(false)"))
        assertTrue(screen.contains("WechatA11ySettings.isEnabledInSystem(context)"))
        assertTrue(screen.contains("WechatA11yBridge.connected.collectAsState()"))

        val tool = source("src/main/java/com/wizard/wmb/core/agent/AgentTool.kt")
        assertTrue(tool.contains("微信（com.tencent.mm）界面优先走内置微信兼容无障碍抓树"))
        assertTrue(tool.contains("wechat_a11y_disabled/wechat_a11y_not_connected/wechat_a11y_withheld"))
        assertTrue(tool.contains("ui_source: \\\"wechat_a11y\\\"") || tool.contains("ui_source: \"wechat_a11y\""))
        val registry = source("src/main/java/com/wizard/wmb/core/agent/CodeModeRegistry.kt")
        assertTrue(registry.contains("微信（com.tencent.mm）界面优先走内置微信兼容无障碍抓树"))
        assertTrue(registry.contains("wechat_a11y_withheld"))
        val prompt = source("src/main/java/com/wizard/wmb/core/agent/prompt/AgentPromptContributors.kt")
        assertTrue(prompt.contains("微信（com.tencent.mm）界面优先走内置微信兼容无障碍抓树"))
        assertTrue(prompt.contains("wechat_a11y_disabled/wechat_a11y_not_connected/wechat_a11y_withheld"))
    }
}
