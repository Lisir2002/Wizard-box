package com.wizard.wmb.linux.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbScreenProtocolTest {

    @Test
    fun `截图命令走 exec-out 并解析回执`() {
        val cmd = AdbProtocol.screenCaptureCommand("10.0.2.2:45679", "/root/.wizard-cache/adb-screen/frame_1.png")
        assertTrue(cmd.contains("exec-out screencap -p"))
        assertTrue(cmd.contains("adb -s 10.0.2.2:45679"))
        assertTrue(cmd.contains("/root/.wizard-cache/adb-screen/frame_1.png"))
        val ok = AdbProtocol.parseScreenCaptureOutput("SCREEN_RC=0\nSCREEN_BYTES=123456\n")
        assertEquals(0, ok.exitCode)
        assertEquals(123456L, ok.bytes)
        assertEquals("", ok.error)
        val fail = AdbProtocol.parseScreenCaptureOutput("SCREEN_RC=1\nSCREEN_BYTES=0\nSCREEN_ERR=error: device offline\n")
        assertEquals(1, fail.exitCode)
        assertEquals(0L, fail.bytes)
        assertTrue(fail.error.contains("device offline"))
        assertTrue(AdbProtocol.isPng(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
        assertFalse(AdbProtocol.isPng("not png".toByteArray()))
    }

    @Test
    fun `触摸按键与直接文本命令受控生成`() {
        assertTrue(AdbProtocol.tapCommand("10.0.2.2:45679", 120, 340).contains("input tap 120 340"))
        assertTrue(AdbProtocol.swipeCommand("10.0.2.2:45679", 1, 2, 30, 40, 300).contains("input swipe 1 2 30 40 300"))
        assertTrue(AdbProtocol.longPressCommand("10.0.2.2:45679", 10, 20).contains("input swipe 10 20 10 20 700"))
        assertTrue(AdbProtocol.keyEventCommand("10.0.2.2:45679", 4).contains("input keyevent 4"))
        val direct = AdbProtocol.inputTextCommand("10.0.2.2:45679", "hi it's ok")
        assertTrue(direct.contains("input text"))
        assertTrue(direct.contains("hi%sit"))
        assertEquals("'a'\\''b'", AdbProtocol.shellQuote("a'b"))
        assertTrue(runCatching { AdbProtocol.inputTextCommand("10.0.2.2:45679", "中文") }.isFailure)
        assertTrue(runCatching { AdbProtocol.inputTextCommand("10.0.2.2:45679", "100%safe") }.isFailure)
    }

    @Test
    fun `UI 树命令与 XML 提取`() {
        val cmd = AdbProtocol.uiDumpCommand("10.0.2.2:45679")
        assertTrue(cmd.contains("uiautomator dump --compressed /data/local/tmp/wmb_ui.xml"))
        val full = AdbProtocol.uiDumpCommand("10.0.2.2:45679", AdbProtocol.UI_DUMP_STRATEGIES.first())
        assertTrue(full.contains("uiautomator dump /data/local/tmp/wmb_ui.xml"))
        assertFalse(full.contains("--compressed"))
        assertEquals(6, AdbProtocol.UI_DUMP_STRATEGIES.size)
        assertFalse(AdbProtocol.UI_DUMP_STRATEGIES.first().compressed)
        assertTrue(AdbProtocol.UI_DUMP_STRATEGIES.any { it.compressed && it.delayBeforeMs > 0 })
        assertTrue(AdbProtocol.UI_DUMP_STRATEGIES.any { it.key == "compressed_short_retry" && it.compressed && it.delayBeforeMs > 0 })
        assertTrue("持续动画场景需要足够退避", AdbProtocol.UI_DUMP_STRATEGIES.maxOf { it.delayBeforeMs } >= 900L)
        assertTrue(AdbProtocol.UI_DUMP_STRATEGIES.any { !it.compressed && it.delayBeforeMs > 0 })
        assertTrue(AdbProtocol.UI_DUMP_STRATEGIES.any { it.compressed && it.delayBeforeMs > 0 })
        assertTrue(AdbProtocol.UI_DUMP_STRATEGIES.map { it.key }.distinct().size == 6)
        assertEquals(1, AdbProtocol.parseUiDumpRc("DUMP_RC=1\nDUMP_MSG=ERROR: could not get idle state"))
        assertEquals("ERROR: could not get idle state", AdbProtocol.parseUiDumpDiagnostic("DUMP_RC=1\nDUMP_MSG=ERROR: could not get idle state\n"))
        val xml = AdbProtocol.extractUiXml("noise\n<hierarchy rotation=\"0\"><node text=\"a\"/></hierarchy>UI hierchary dumped to: /dev/tty")
        assertNotNull(xml)
        assertTrue(xml!!.startsWith("<hierarchy"))
        assertTrue(xml.endsWith("</hierarchy>"))
        assertNull(AdbProtocol.extractUiXml("uiautomator: could not get idle state"))
    }

    @Test
    fun `输入法信息命令解析默认与已启用列表`() {
        val cmd = AdbProtocol.imeInfoCommand("10.0.2.2:45679")
        assertTrue(cmd.contains("settings get secure default_input_method"))
        assertTrue(cmd.contains("ime list -a -s"))
        val latin = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
        val wizard = AdbProtocol.WIZARD_IME_COMPONENT
        val raw = buildString {
            append("__WMB_IME_DEFAULT__\n").append(latin).append('\n')
            append("__WMB_IME_ENABLED__\n").append(latin).append('\n').append(wizard).append('\n')
            append("__WMB_IME_ALL__\n").append(latin).append('\n').append(wizard).append('\n').append("com.foo/com.foo.Ime\n")
        }
        val info = AdbProtocol.parseImeInfo(raw)
        assertEquals(latin, info.defaultIme)
        assertEquals(listOf(latin, wizard), info.enabled)
        assertTrue(info.wizardInstalled)
        assertTrue(info.wizardEnabled)
        assertFalse(info.defaultIsWizard)
        assertEquals(latin, info.fallbackSystemIme())
        assertTrue(info.render().contains("默认输入法：$latin"))

        val stuck = AdbProtocol.parseImeInfo(
            "__WMB_IME_DEFAULT__\n$wizard\n__WMB_IME_ENABLED__\n$wizard\n__WMB_IME_ALL__\n$wizard\n$latin\n",
        )
        assertTrue(stuck.defaultIsWizard)
        assertEquals(latin, stuck.fallbackSystemIme())
        val onlyWizard = AdbProtocol.parseImeInfo(
            "__WMB_IME_DEFAULT__\n$wizard\n__WMB_IME_ENABLED__\n$wizard\n__WMB_IME_ALL__\n$wizard\n",
        )
        assertNull(onlyWizard.fallbackSystemIme())
        val empty = AdbProtocol.parseImeInfo("__WMB_IME_DEFAULT__\nnull\n__WMB_IME_ENABLED__\n__WMB_IME_ALL__\n")
        assertNull(empty.defaultIme)
        assertTrue(empty.defaultIme == null && empty.enabled.isEmpty() && empty.all.isEmpty())
    }

    @Test
    fun `输入法组件与广播命令`() {
        assertTrue(AdbProtocol.isWizardImeComponent(AdbProtocol.WIZARD_IME_COMPONENT))
        assertTrue(AdbProtocol.isWizardImeComponent("com.wizard.wmb/.linux.adb.WizardInputMethodService"))
        assertFalse(AdbProtocol.isWizardImeComponent("com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"))
        assertEquals("com.foo/com.foo.Ime", AdbProtocol.parseCurrentIme("com.foo/com.foo.Ime\n"))
        assertNull(AdbProtocol.parseCurrentIme("null\n"))
        assertEquals(
            listOf("com.wizard.wmb/.linux.adb.WizardInputMethodService", "com.foo/com.foo.Ime"),
            AdbProtocol.parseImeList("com.wizard.wmb/.linux.adb.WizardInputMethodService\ncom.foo/com.foo.Ime\ncom.foo/com.foo.Ime\n"),
        )
        val cmd = AdbProtocol.imeInputBroadcastCommand("10.0.2.2:45679", "abcdef123456", "5L2g5aW9", 3, true)
        assertTrue(cmd.contains("am broadcast -a ${AdbProtocol.ACTION_IME_INPUT}"))
        assertTrue(cmd.contains("--es token abcdef123456"))
        assertTrue(cmd.contains("--es b64 5L2g5aW9"))
        assertTrue(cmd.contains("--ei action 3"))
        assertTrue(cmd.contains("--ez clear true"))
        assertTrue(AdbProtocol.parseBroadcastResult("Broadcast completed: result=1, data=\"\""))
        assertFalse(AdbProtocol.parseBroadcastResult("Broadcast completed: result=0"))
        assertTrue(runCatching { AdbProtocol.imeInputBroadcastCommand("10.0.2.2:45679", "bad token", "YQ==") }.isFailure)
    }

    @Test
    fun `UI 树解析过滤布局密码打码并限制节点数`() {
        val xml = """
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.demo" content-desc="" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][1080,2400]">
                <node index="0" text="搜索&amp;发现" resource-id="com.demo:id/search" class="android.widget.EditText" package="com.demo" content-desc="" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="true" password="false" selected="false" bounds="[40,100][1040,220]" />
                <node index="1" text="secret123" resource-id="com.demo:id/pwd" class="android.widget.EditText" package="com.demo" content-desc="密码" clickable="true" enabled="true" focusable="true" focused="true" scrollable="false" long-clickable="false" password="true" selected="false" bounds="[40,240][1040,360]" />
                <node index="2" text="" resource-id="" class="android.view.View" package="com.demo" content-desc="" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,400][1080,500]" />
                <node index="3" text="登录" resource-id="com.demo:id/login" class="android.widget.Button" package="com.demo" content-desc="" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[40,1200][1040,1340]" />
              </node>
            </hierarchy>
        """.trimIndent()
        val snapshot = UiHierarchyParser.parse(xml)
        assertNotNull(snapshot)
        assertEquals(0, snapshot!!.rotation)
        assertEquals(3, snapshot.nodes.size)
        assertEquals("搜索&发现", snapshot.nodes[0].text)
        assertEquals("EditText", snapshot.nodes[0].simpleClass)
        assertEquals(UiRect(40, 100, 1040, 220), snapshot.nodes[0].bounds)
        assertTrue(snapshot.nodes[0].clickable)
        assertTrue(snapshot.nodes[0].editable)
        assertEquals("••••••", snapshot.nodes[1].text)
        assertTrue(snapshot.nodes[1].password)
        assertEquals("登录", snapshot.nodes[2].text)
        assertEquals(540, snapshot.nodes[2].bounds.centerX)
        assertEquals(1270, snapshot.nodes[2].bounds.centerY)
        val formatted = UiHierarchyParser.format(snapshot)
        assertTrue(formatted.contains("[0]"))
        assertTrue(formatted.contains("搜索&发现"))
        assertFalse(formatted.contains("secret123"))
        assertTrue(formatted.contains("bounds=[40,1200][1040,1340]"))

        val limited = UiHierarchyParser.parse(xml, maxNodes = 1)!!
        assertTrue(limited.truncated)
        assertEquals(1, limited.nodes.size)
        assertEquals(3, limited.totalMeaningful)
        assertNull(UiHierarchyParser.parse("not xml"))
        assertNull(UiHierarchyParser.parse("<hierarchy rotation=\"0\"></hierarchy>"))
    }

    @Test
    fun `设备动作权限与文本输入策略`() {
        assertEquals(ScreenAccessMode.VIEW, DeviceActionPolicy.requiredAccess("screen"))
        assertEquals(ScreenAccessMode.VIEW, DeviceActionPolicy.requiredAccess("ui"))
        assertEquals(ScreenAccessMode.CONTROL, DeviceActionPolicy.requiredAccess("tap"))
        assertEquals(ScreenAccessMode.CONTROL, DeviceActionPolicy.requiredAccess("scroll"))
        assertEquals(ScreenAccessMode.CONTROL, DeviceActionPolicy.requiredAccess("input_text"))
        assertEquals(ScreenAccessMode.NONE, DeviceActionPolicy.requiredAccess("status"))
        assertEquals(ScreenAccessMode.NONE, DeviceActionPolicy.requiredAccess("ime"))
        assertTrue(DeviceActionPolicy.isKnown("ime"))
        assertTrue(DeviceActionPolicy.isKnown("scroll"))
        assertEquals("up", DeviceActionPolicy.normalizeDirection("向上"))
        assertEquals("left", DeviceActionPolicy.normalizeDirection("LEFT"))
        assertNull(DeviceActionPolicy.normalizeDirection("diagonal"))
        assertTrue(ScreenAccessMode.CONTROL.allows(ScreenAccessMode.VIEW))
        assertFalse(ScreenAccessMode.VIEW.allows(ScreenAccessMode.CONTROL))
        assertEquals(4, DeviceActionPolicy.parseKey("back"))
        assertEquals(187, DeviceActionPolicy.parseKey("recents"))
        assertNull(DeviceActionPolicy.parseKey("power"))
        assertEquals(3, DeviceActionPolicy.parseEditorAction("search"))

        assertTrue(ScreenTextInput.directSupported("hello world 123"))
        assertFalse(ScreenTextInput.directSupported("你好"))
        assertFalse(ScreenTextInput.directSupported("line1\nline2"))
        assertFalse(ScreenTextInput.directSupported("literal %s"))
        assertEquals("hi%sthere", ScreenTextInput.directArg("hi there"))
        assertEquals("direct", ScreenTextInput.resolveMethod("auto", "hello", replace = false, editorAction = null))
        assertEquals("ime", ScreenTextInput.resolveMethod("auto", "你好", replace = false, editorAction = null))
        assertEquals("ime", ScreenTextInput.resolveMethod("auto", "hello", replace = true, editorAction = null))
        assertEquals("ime", ScreenTextInput.resolveMethod("auto", "hello", replace = false, editorAction = 3))
        assertNull(ScreenTextInput.resolveMethod("direct", "你好", replace = false, editorAction = null))
        assertEquals("direct", ScreenTextInput.resolveMethod("auto", "hello", false, null, "com.foo/com.foo.Ime"))
        assertEquals("ime", ScreenTextInput.resolveMethod("auto", "hello", false, null, AdbProtocol.WIZARD_IME_COMPONENT))
        assertEquals("direct", ScreenTextInput.resolveMethod("auto", "hello", false, null, null))
        assertEquals("你好", ScreenTextInput.decodeBase64(ScreenTextInput.base64("你好")))
    }

    @Test
    fun `触摸安全区避让与语义滚动轨迹`() {
        val w = 1080
        val h = 2400
        val dpi = 420
        val safe = ScreenGesturePolicy.safeBounds(w, h, dpi)!!
        assertTrue(safe.left > 0 && safe.top > 0 && safe.right < w && safe.bottom < h)
        val inside = ScreenGesturePolicy.clampPoint(540, 1200, w, h, dpi)
        assertFalse(inside.adjusted)
        assertEquals(540, inside.x)
        assertEquals(1200, inside.y)
        val leftEdge = ScreenGesturePolicy.clampPoint(5, 1200, w, h, dpi)
        assertTrue(leftEdge.adjusted)
        assertEquals(safe.left, leftEdge.x)
        assertTrue(leftEdge.note.contains("避让"))
        val bottomEdge = ScreenGesturePolicy.clampPoint(540, 2390, w, h, dpi)
        assertTrue(bottomEdge.adjusted)
        assertTrue(bottomEdge.y <= safe.bottom - 1)

        val up = ScreenGesturePolicy.scrollVector("up", w, h, dpi)!!
        assertEquals(up.x1, up.x2)
        assertTrue(up.y1 > up.y2)
        val down = ScreenGesturePolicy.scrollVector("down", w, h, dpi)!!
        assertTrue(down.y1 < down.y2)
        val left = ScreenGesturePolicy.scrollVector("left", w, h, dpi)!!
        assertTrue(left.x1 > left.x2)
        assertEquals(left.y1, left.y2)
        val right = ScreenGesturePolicy.scrollVector("right", w, h, dpi)!!
        assertTrue(right.x1 < right.x2)
        listOf(up, down, left, right).forEach { v ->
            assertTrue(v.x1 in safe.left until safe.right && v.x2 in safe.left until safe.right)
            assertTrue(v.y1 in safe.top until safe.bottom && v.y2 in safe.top until safe.bottom)
        }
        assertNull(ScreenGesturePolicy.scrollVector("bogus", w, h, dpi))
        assertNull(ScreenGesturePolicy.safeBounds(0, 0, dpi))
    }

    @Test
    fun `UI 树去重与文字查找增强`() {
        val xml = """
            <hierarchy rotation="0">
              <node text="登录" resource-id="com.demo:id/title" class="android.widget.TextView" package="com.demo" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[40,1200][1040,1340]" />
              <node text="登录" resource-id="com.demo:id/btn1" class="android.widget.Button" package="com.demo" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[40,1200][1040,1340]" />
              <node text="" resource-id="" class="android.widget.ImageView" package="com.demo" content-desc="搜索" clickable="true" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[900,80][1040,180]" />
              <node text="设置" resource-id="com.demo:id/settings" class="android.widget.TextView" package="com.demo" clickable="true" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[40,300][400,380]" />
            </hierarchy>
        """.trimIndent()
        val snap = UiHierarchyParser.parse(xml)!!
        // 同 bounds 同文本的两个节点去重为一个，并保留可点击的那个
        assertEquals(3, snap.nodes.size)
        assertEquals(3, snap.totalMeaningful)
        assertEquals("btn1", snap.nodes[0].resourceId.substringAfterLast('/'))
        assertTrue(snap.nodes[0].clickable)
        assertFalse(UiHierarchyParser.isSparse(snap))

        val found = UiHierarchyParser.lookup(snap, "登录")
        assertTrue(found is UiLookupResult.Found)
        assertEquals("Button", (found as UiLookupResult.Found).node.simpleClass)
        val byDesc = UiHierarchyParser.lookup(snap, "搜索")
        assertTrue(byDesc is UiLookupResult.Found)
        assertEquals(970, (byDesc as UiLookupResult.Found).node.bounds.centerX)
        assertTrue(UiHierarchyParser.lookup(snap, "不存在的文字") is UiLookupResult.NotFound)
        assertEquals(listOf("设置"), UiHierarchyParser.search(snap, "设置").map { it.text })

        val ambiguous = UiHierarchyParser.parse(
            """<hierarchy rotation="0">
               <node text="确定" class="android.widget.Button" bounds="[0,100][200,200]" clickable="true"/>
               <node text="确定" class="android.widget.Button" bounds="[300,100][500,200]" clickable="true"/>
               <node text="取消" class="android.widget.Button" bounds="[600,100][800,200]" clickable="true"/>
            </hierarchy>""",
        )!!
        val amb = UiHierarchyParser.lookup(ambiguous, "确定")
        assertTrue(amb is UiLookupResult.Ambiguous)
        assertEquals(2, (amb as UiLookupResult.Ambiguous).matches.size)

        val sparse = UiHierarchyParser.parse(
            "<hierarchy rotation=\"0\"><node text=\"\" class=\"android.view.View\" bounds=\"[0,0][100,100]\" clickable=\"true\"/></hierarchy>",
        )!!
        assertTrue(UiHierarchyParser.isSparse(sparse))
    }

    @Test
    fun `UI 树过滤本应用悬浮窗并保持索引连续`() {
        val xml = """
            <hierarchy rotation="0">
              <node index="0" text="微信" resource-id="com.tencent.mm:id/title" class="android.widget.TextView" package="com.tencent.mm" content-desc="" clickable="false" bounds="[0,100][1080,220]" />
              <node index="1" text="聊天" resource-id="com.tencent.mm:id/chat" class="android.widget.FrameLayout" package="com.tencent.mm" content-desc="" clickable="true" bounds="[0,220][1080,1200]" />
              <node index="2" text="悬浮小窗副本" resource-id="com.wizard.wmb:id/overlay" class="android.widget.TextView" package="com.wizard.wmb" content-desc="" clickable="true" bounds="[80,400][900,800]" />
              <node index="3" text="发送" resource-id="com.tencent.mm:id/send" class="android.widget.Button" package="com.tencent.mm" content-desc="发送消息" clickable="true" bounds="[900,2000][1060,2160]" />
            </hierarchy>
        """.trimIndent()
        val snap = UiHierarchyParser.parse(xml)!!
        assertEquals(3, snap.nodes.size)
        assertTrue(snap.nodes.none { it.packageName == UiHierarchyParser.SELF_PACKAGE })
        assertEquals(listOf(0, 1, 2), snap.nodes.map { it.index })
        assertEquals("微信", snap.nodes[0].text)
        assertEquals("发送", snap.nodes[2].text)
        val found = UiHierarchyParser.lookup(snap, "悬浮小窗副本")
        assertTrue(found is UiLookupResult.NotFound)

        val onlySelf = """
            <hierarchy rotation="0">
              <node index="0" text="悬浮小窗" class="android.widget.TextView" package="com.wizard.wmb" clickable="true" bounds="[0,0][300,200]" />
            </hierarchy>
        """.trimIndent()
        val selfSnap = UiHierarchyParser.parse(onlySelf)
        assertNotNull(selfSnap)
        assertTrue(selfSnap!!.nodes.isEmpty())
    }
}
