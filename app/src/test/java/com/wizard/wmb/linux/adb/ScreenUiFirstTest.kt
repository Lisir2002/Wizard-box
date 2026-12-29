package com.wizard.wmb.linux.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ScreenUiFirstTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码文件：$path（cwd=${File(".").absolutePath}）")
    }

    @Test
    fun `UI 树截断优先保留底部按钮与可点击节点并保持文档顺序`() {
        val xml = buildString {
            append("<hierarchy rotation=\"0\">")
            var y = 0
            for (i in 0 until 165) {
                append("<node text=\"普通文本$i\" class=\"android.widget.TextView\" package=\"com.tencent.mm\" ")
                append("clickable=\"false\" bounds=\"[0,$y][1080,${y + 20}]\"/>")
                y += 22
            }
            append("<node text=\"\" content-desc=\"更多\" class=\"android.widget.ImageView\" package=\"com.tencent.mm\" ")
            append("clickable=\"true\" bounds=\"[980,40][1060,120]\"/>")
            append("<node text=\"底部发送\" class=\"android.widget.Button\" package=\"com.tencent.mm\" ")
            append("clickable=\"true\" bounds=\"[900,2200][1060,2300]\"/>")
            append("<node text=\"底部语音\" content-desc=\"语音消息\" class=\"android.widget.Button\" package=\"com.tencent.mm\" ")
            append("clickable=\"true\" bounds=\"[120,2200][280,2300]\"/>")
            append("<node text=\"底部加号\" class=\"android.widget.Button\" package=\"com.tencent.mm\" ")
            append("clickable=\"true\" long-clickable=\"true\" bounds=\"[40,2200][100,2300]\"/>")
            append("</hierarchy>")
        }
        val snap = UiHierarchyParser.parse(xml, maxNodes = 160)
        assertNotNull(snap)
        snap!!
        assertTrue(snap.truncated)
        assertEquals(160, snap.nodes.size)
        assertEquals(169, snap.totalMeaningful)
        assertEquals((0 until 160).toList(), snap.nodes.map { it.index })
        assertTrue("底部发送按钮不能因文档序截断丢失", snap.nodes.any { it.text == "底部发送" && it.clickable })
        assertTrue(snap.nodes.any { it.text == "底部语音" && it.contentDesc == "语音消息" })
        assertTrue(snap.nodes.any { it.text == "底部加号" && it.longClickable })
        assertTrue("content-desc 可点击节点应保留", snap.nodes.any { it.contentDesc == "更多" && it.clickable })
        // 底部关键节点按原文档顺序保留
        val order = listOf("更多", "底部发送", "底部语音", "底部加号").map { marker ->
            snap.nodes.indexOfFirst { it.contentDesc == marker || it.text == marker }
        }
        assertTrue(order.all { it >= 0 })
        assertEquals(order.sorted(), order)
    }

    @Test
    fun `坐标点击最近节点提示不改变坐标语义`() {
        val snap = UiHierarchyParser.parse(
            """<hierarchy rotation="0">
               <node text="标题" class="android.widget.TextView" package="com.tencent.mm" bounds="[0,80][1080,180]" clickable="false"/>
               <node text="" content-desc="更多" class="android.widget.ImageView" package="com.tencent.mm" bounds="[960,80][1060,180]" clickable="true"/>
               <node text="发送" class="android.widget.Button" package="com.tencent.mm" bounds="[900,2100][1060,2200]" clickable="true"/>
            </hierarchy>""",
        )!!
        val hit = UiHierarchyParser.nearestNode(snap, 980, 2150)
        assertNotNull(hit)
        assertEquals("发送", hit!!.text)
        val icon = UiHierarchyParser.nearestNode(snap, 1000, 120)
        assertNotNull(icon)
        assertEquals("更多", icon!!.contentDesc)
        assertNull("超出提示半径返回 null", UiHierarchyParser.nearestNode(snap, 500, 1000))
    }

    @Test
    fun `dump 策略轮换完整与压缩并覆盖持续动画退避`() {
        val strategies = AdbProtocol.UI_DUMP_STRATEGIES
        assertEquals(6, strategies.size)
        assertFalse(strategies.first().compressed)
        assertTrue(strategies.any { it.key == "compressed_short_retry" && it.compressed && it.delayBeforeMs > 0 })
        assertTrue(strategies.any { !it.compressed && it.delayBeforeMs >= 300 })
        assertTrue(strategies.maxOf { it.delayBeforeMs } >= 900)
        assertTrue(strategies.count { it.compressed } >= 3)
        val shortRetry = strategies.first { it.key == "compressed_short_retry" }
        val cmd = AdbProtocol.uiDumpCommand("10.0.2.2:45679", shortRetry)
        assertTrue(cmd.contains("uiautomator dump --compressed"))
    }

    @Test
    fun `源码检查 screen 默认同步 UI 树且 UI 树失败不影响截图返回`() {
        val adb = source("src/main/java/com/wizard/wmb/linux/adb/AdbDeviceManager.kt")
        val screenStart = adb.indexOf("private suspend fun screenTool(")
        val screenEnd = adb.indexOf("private data class UiDumpOutcome", screenStart)
        val screen = adb.substring(screenStart, screenEnd)
        assertTrue("screen 需支持 with_ui 且默认 true", screen.contains("args.has(\"with_ui\")") && screen.contains("else -> true"))
        assertTrue("screen 抓帧后调用 dumpUiTree", screen.contains("dumpUiTree(grant, s)"))
        assertTrue("screen 同步后写入 UI 快照", screen.contains("storeUiSnapshot(grant, snap)"))
        assertTrue(screen.contains("已同步当前界面 UI 树"))
        assertTrue(screen.contains("可直接用 node 编号"))
        assertTrue(screen.contains("不要凭截图估算坐标"))
        assertTrue(screen.contains("不能靠目测坐标盲目点击"))
        assertTrue(screen.contains("with_ui=false 未同步 UI 树"))
        assertTrue("UI dump 失败时仍保留已抓取画面返回", screen.contains("ToolOutcome(sb.toString(), media = collected.map { it.media })"))
        assertTrue("screen 主提示要求首选 UI 树", screen.contains("用法（首选 UI 树）"))

        val uiStart = adb.indexOf("private suspend fun uiTool(")
        val uiEnd = adb.indexOf("// ---- 屏幕操作 ----", uiStart)
        val ui = adb.substring(uiStart, uiEnd)
        assertTrue(ui.contains("该应用 UI 树稀疏，截图仅作辅助"))
        assertTrue(ui.contains("优先寻找可用文字/desc 节点，坐标点击后需返回 ui 确认结果"))
        assertTrue(ui.contains("不能靠目测坐标盲目点击"))
        assertTrue("坐标点击附带最近节点提示", adb.contains("UiHierarchyParser.nearestNode(snapshot, x, y)"))
        assertTrue(adb.contains("若目标是该节点请优先改用 node="))
        assertFalse("节点过稀不能提前停止尝试剩余策略", adb.contains("sparseAttempts >= 3"))
    }

    @Test
    fun `源码检查工具描述与提示词确立 UI 树优先`() {
        val tool = source("src/main/java/com/wizard/wmb/core/agent/AgentTool.kt")
        assertTrue(tool.contains("看界面/找按钮/判断当前页面一律首选 action=ui"))
        assertTrue(tool.contains("不要习惯性用 screen 截图代替 UI 树"))
        assertTrue(tool.contains("禁止凭截图目测像素坐标点击"))
        assertTrue(tool.contains("with_ui=true 会同时同步当前 UI 树"))
        assertTrue(tool.contains("\"with_ui\""))

        val registry = source("src/main/java/com/wizard/wmb/core/agent/CodeModeRegistry.kt")
        assertTrue(registry.contains("看界面/找按钮/判断当前页面一律首选 ui"))
        assertTrue(registry.contains("默认 with_ui=true 会同步当前 UI 树"))
        assertTrue(registry.contains("不要习惯性用 screen 代替 ui"))

        val prompt = source("src/main/java/com/wizard/wmb/core/agent/prompt/AgentPromptContributors.kt")
        assertTrue(prompt.contains("看界面/找按钮/判断当前页面一律先 device"))
        assertTrue(prompt.contains("禁止习惯性用 screen 截图代替 UI 树"))
        assertTrue(prompt.contains("默认 with_ui=true 会在抓帧后同步当前 UI 树"))
        assertTrue(prompt.contains("不要凭截图目测像素坐标点击"))
    }
}
