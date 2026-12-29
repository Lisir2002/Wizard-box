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
        val xml = AdbProtocol.extractUiXml("noise\n<hierarchy rotation=\"0\"><node text=\"a\"/></hierarchy>UI hierchary dumped to: /dev/tty")
        assertNotNull(xml)
        assertTrue(xml!!.startsWith("<hierarchy"))
        assertTrue(xml.endsWith("</hierarchy>"))
        assertNull(AdbProtocol.extractUiXml("uiautomator: could not get idle state"))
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
        assertEquals(ScreenAccessMode.CONTROL, DeviceActionPolicy.requiredAccess("input_text"))
        assertEquals(ScreenAccessMode.NONE, DeviceActionPolicy.requiredAccess("status"))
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
        assertEquals("你好", ScreenTextInput.decodeBase64(ScreenTextInput.base64("你好")))
    }
}