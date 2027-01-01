package com.wizard.wmb.apple

import java.io.File
import kotlin.math.abs
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** perf10：Apple 面板满铺、配置向导令牌化与“选择后显式确认”契约。 */
class ApplePerf10ContractTest {

    private fun file(relative: String): File {
        val candidates = listOf(File(relative), File("app/$relative"), File("../$relative"))
        return candidates.firstOrNull { it.exists() } ?: error("找不到测试锚点文件: $relative")
    }

    private fun text(relative: String): String = file(relative).readText()

    private data class Display(val points: Int, val width: Int, val height: Int, val scale: Int)

    /** Reads PhoneDisplay's package-private result through reflection on the real JVM. */
    private fun display(requested: Int, quality: Int, shortSide: Int, longSide: Int,
                        navigation: Int, fillTall: Boolean = false): Display {
        val type = Class.forName("com.wizard.wmb.idroid.PhoneDisplay")
        val ctor = type.getDeclaredConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        ctor.isAccessible = true
        val instance = ctor.newInstance(requested, quality, false, shortSide, longSide, navigation, fillTall)
        fun field(name: String): Int {
            val f = type.getDeclaredField(name)
            f.isAccessible = true
            return f.getInt(instance)
        }
        return Display(field("points"), field("width"), field("height"), field("scale"))
    }

    /** PanelView full-bleed: rounding residual <= width/320, or a small bottom-nav seam <= width/32 per side. */
    private fun assertFillsPanel(display: Display, viewWidth: Int, viewHeight: Int, aboveNavigationBar: Boolean = false) {
        val aspect = display.width.toFloat() / display.height
        val fittedWidth = min(viewWidth.toFloat(), viewHeight * aspect)
        val fittedHeight = fittedWidth / aspect
        assertTrue("guest ${display.width}x${display.height} should fit inside $viewWidth x $viewHeight",
            fittedWidth <= viewWidth + 0.01f && fittedHeight <= viewHeight + 0.01f)
        val residual = abs(viewWidth / aspect - viewHeight)
        val rounding = residual <= viewWidth / 320f + 0.001f
        val seam = aboveNavigationBar && viewHeight < viewWidth * (844f / 390)
                && (viewWidth - fittedWidth) * 0.5f <= viewWidth / 32f + 0.001f
        assertTrue("guest ${display.width}x${display.height} leaves ${residual}px letterbox in " +
            "$viewWidth x $viewHeight (aspect=$aspect, fittedWidth=$fittedWidth)", rounding || seam)
    }

    @Test
    fun iPhone14预设在底部导航预留后保持原生最低比例并由面板吸收细缝() {
        val nav = 96
        val shortSide = 1080
        val longSide = 2400
        val d = display(-2, 3, shortSide, longSide, nav)
        assertEquals("仍保持 390pt 宽度", 390, d.points)
        assertEquals("ikernel 不允许低于原生 390x844@3 的最小高度", 844 * 3, d.height)
        assertFillsPanel(d, shortSide, longSide - nav, aboveNavigationBar = true)
    }

    @Test
    fun iPhone14全屏与未知尺寸行为正确() {
        val full = display(-2, 3, 1080, 2400, 0)
        assertFillsPanel(full, 1080, 2400)
        val unknown = display(-2, 3, 0, 0, 0)
        assertEquals(390, unknown.points)
        assertEquals(844 * 3, unknown.height)
    }

    @Test
    fun 各宽度档位和多分辨率竖屏都严格铺满可用区域() {
        val widths = intArrayOf(-1, 320, 346, 360, 390, 406, 460, 520)
        val panels = arrayOf(
            intArrayOf(1080, 2400, 105),
            intArrayOf(1080, 2340, 105),
            intArrayOf(1220, 2712, 120),
            intArrayOf(1440, 3200, 126),
            intArrayOf(720, 1600, 70),
            intArrayOf(1080, 2400, 0),
        )
        for (panel in panels) {
            val (shortSide, longSide, nav) = Triple(panel[0], panel[1], panel[2])
            for (width in widths) {
                val d = display(width, 3, shortSide, longSide, nav)
                assertFillsPanel(d, shortSide, longSide - nav, aboveNavigationBar = nav > 0)
            }
        }
    }

    @Test
    fun 配置向导不再使用硬编码颜色与局部自绘样式() {
        val setup = text("idroid/src/main/java/com/wizard/wmb/idroid/SetupActivity.java")
        for (token in listOf("WHITE", "GREY", "GREEN", "BLUE", "AMBER", "RED", "CARD ")) {
            assertFalse("SetupActivity 仍残留硬编码颜色别名 $token", setup.contains(token))
        }
        assertFalse(setup.contains("android.graphics.Color"))
        assertFalse(setup.contains("ColorStateList"))
        assertFalse(setup.contains("GradientDrawable"))
        assertFalse("spinner 应走 Ui 令牌", setup.contains("new ProgressBar"))
        assertTrue("设备选择卡统一用 Ui 令牌卡片", setup.contains("ui.choiceCard("))
        assertTrue("校验结论统一用 Ui.Verdict", setup.contains("Ui.Verdict."))
        assertTrue(setup.contains("ui.spinner("))
        val ui = text("idroid/src/main/java/com/wizard/wmb/idroid/Ui.java")
        assertTrue(ui.contains("enum Verdict"))
        assertTrue(ui.contains("choiceCard("))
        assertTrue(ui.contains("RADIUS_CARD"))
        assertTrue(ui.contains("ALPHA_DISABLED"))
    }

    @Test
    fun 配置向导点击系统只选中不切换或启动() {
        val setup = text("idroid/src/main/java/com/wizard/wmb/idroid/SetupActivity.java")
        assertTrue(setup.contains("selectedDevice"))
        val selectStart = setup.indexOf("private void selectDevice(Device d)")
        val selectEnd = setup.indexOf("private void confirmWelcomeSelection()")
        assertTrue(selectStart > 0 && selectEnd > selectStart)
        val select = setup.substring(selectStart, selectEnd)
        assertFalse("点击设备不能直接切换", select.contains("switchTo"))
        assertFalse("点击设备不能直接进入主界面", select.contains("startActivity"))
        assertFalse("点击设备不能直接启动", select.contains("MainActivity"))
        assertTrue(select.contains("selectedDevice = d"))
        assertTrue(select.contains("render()"))
        val confirmStart = selectEnd
        val confirmEnd = setup.indexOf("private void device()")
        val confirm = setup.substring(confirmStart, confirmEnd)
        assertTrue("只有主按钮确认后才切换", confirm.contains("Kernel.switchTo"))
        assertTrue("显式确认后才启动已配置系统", confirm.contains("MainActivity.class"))
        assertTrue("点击回调只走 selectDevice", setup.contains("v -> selectDevice(d)"))
        val settings = text("idroid/src/main/java/com/wizard/wmb/idroid/SettingsActivity.java")
        val switchStart = settings.indexOf("private void switchTo(Device d)")
        val switchBlock = settings.substring(switchStart, switchStart + 1800)
        assertTrue("设置页切换设备仍需确认对话框", switchBlock.contains("Dialogs.builder"))
        assertTrue(switchBlock.contains(".setPositiveButton"))
    }
}
