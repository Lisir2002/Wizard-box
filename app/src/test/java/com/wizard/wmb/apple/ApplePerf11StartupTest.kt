package com.wizard.wmb.apple

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * perf11: PhoneDisplay must only emit --phone-display specs accepted by the shipped
 * libikernel.so's configure_display(). The validator below mirrors the arm64 binary:
 * scale is 2/3, width must be one of {320,346,360,390,406,460,520}*scale, height must be
 * an even number of points, >= the native stock minimum (844/390 even-rounded per width)
 * and <= the 22.5:9 ceiling. Violating it makes ikernel print usage and exit status 2.
 */
class ApplePerf11StartupTest {

    private data class Display(val points: Int, val width: Int, val height: Int, val scale: Int) {
        val spec get() = "${width}x${height}@$scale"
    }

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

    private fun assertNativeAccepts(d: Display) {
        val spec = d.spec
        val match = Regex("^(\\d{1,4})x(\\d{1,4})@(\\d)\$").matchEntire(spec)
            ?: error("ikernel sscanf(%4ux%4u@%1u) rejects '$spec'")
        val w = match.groupValues[1].toInt()
        val h = match.groupValues[2].toInt()
        val s = match.groupValues[3].toInt()
        assertTrue("ikernel rejects scale $s in '$spec'", s == 2 || s == 3)
        val widths = intArrayOf(320, 346, 360, 390, 406, 460, 520)
        val p = widths.firstOrNull { it * s == w }
            ?: error("ikernel rejects width $w at ${s}x in '$spec'")
        // Native arm64 configure_display(): q = ((p*422+195)>>1) / 195; min = 2*q*s.
        val q = ((p * 422 + 195) shr 1) / 195
        val minHeight = 2 * q * s
        // Native max even height points = ((p*5+2)>>1) & ~1, times scale.
        val maxHeight = (((p * 5 + 2) shr 1) and -2) * s
        assertEquals("height must be an even point count (2*scale): '$spec'", 0, h % (2 * s))
        assertTrue("height $h is below native stock minimum $minHeight: '$spec'", h >= minHeight)
        assertTrue("height $h is above native 22.5:9 maximum $maxHeight: '$spec'", h <= maxHeight)
        assertEquals("spec must be canonical '%ux%u@%u'", "${w}x${h}@$s", spec)
    }

    @Test
    fun 所有设备宽度分辨率与导航预留都生成ikernel接受的规格() {
        val widths = intArrayOf(-2, -1, 320, 346, 360, 390, 406, 460, 520)
        val panels = arrayOf(
            intArrayOf(1080, 2340, 96),
            intArrayOf(1080, 2400, 96),
            intArrayOf(1080, 2400, 105),
            intArrayOf(1220, 2712, 120),
            intArrayOf(1440, 3200, 126),
            intArrayOf(720, 1600, 70),
            intArrayOf(1080, 2400, 0),
            intArrayOf(720, 1600, 0),
        )
        for (panel in panels) {
            val (shortSide, longSide, nav) = Triple(panel[0], panel[1], panel[2])
            for (width in widths) for (quality in intArrayOf(2, 3)) {
                val d = display(width, quality, shortSide, longSide, nav)
                assertNativeAccepts(d)
            }
        }
    }

    @Test
    fun 截图分辨率下iPhone14规格不再是低于原生下限的2496() {
        val d = display(-2, 3, 1080, 2400, 96)
        assertEquals("1170x2532@3", d.spec)
        assertNativeAccepts(d)
        // 旧 perf10 产生的 1170x2496@3 在原生二进制中是非法值（低于 stock minimum）。
        val stock = ((390 * 422 + 195) shr 1) / 195
        assertEquals(2532, 2 * stock * 3)
        assertTrue(2496 < 2 * stock * 3)
    }

    @Test
    fun 自动宽度与全屏沉浸扩展仍满足原生上下限() {
        val auto = display(-1, 3, 1080, 2400, 96)
        assertEquals(360, auto.points)
        assertNativeAccepts(auto)
        val tall = display(-2, 3, 1080, 2400, 0, fillTall = true)
        assertNativeAccepts(tall)
        assertTrue(tall.height > 844 * 3)
        // 22.5:9 ceiling for every width, including the iPhone 14 preset.
        for (width in intArrayOf(-2, -1, 320, 346, 360, 390, 406, 460, 520)) {
            val max = display(width, 3, 1080, 2700, 0, fillTall = true)
            assertNativeAccepts(max)
        }
    }

    @Test
    fun 失败页对ikernel参数拒绝给出诊断引导() {
        fun file(relative: String): File {
            val candidates = listOf(File(relative), File("app/$relative"), File("../$relative"))
            return candidates.firstOrNull { it.exists() } ?: error("找不到 $relative")
        }
        val kernel = file("idroid/src/main/java/com/wizard/wmb/idroid/Kernel.java").readText()
        assertTrue(kernel.contains("usage: ikernel"))
        assertTrue(kernel.contains("R.string.status_failed_usage"))
        val zh = file("idroid/src/main/res/values-zh/strings.xml").readText()
        assertTrue(zh.contains("启动与诊断"))
        assertTrue(zh.contains("电源键"))
        val binary = file("idroid/src/main/jniLibs/arm64-v8a/libikernel.so").readBytes()
        val marker = "%4ux%4u@%1u".toByteArray()
        assertTrue("libikernel 应包含 configure_display 的 sscanf 格式",
            (0..binary.size - marker.size).any { i -> marker.indices.all { binary[i + it] == marker[it] } })
    }
}
