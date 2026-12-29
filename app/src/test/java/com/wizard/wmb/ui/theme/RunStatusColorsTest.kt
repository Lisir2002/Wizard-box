package com.wizard.wmb.ui.theme

import androidx.compose.ui.graphics.Color
import com.wizard.wmb.core.model.RunStatus
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class RunStatusColorsTest {

    private val semanticStatuses = listOf(
        RunStatus.Success,
        RunStatus.ToolError,
        RunStatus.ScriptError,
        RunStatus.Timeout,
    )

    private fun oklab(color: Color): Triple<Float, Float, Float> {
        val o = color.toOklch()
        val rad = Math.toRadians(o.h.toDouble())
        return Triple(o.l, (o.c * cos(rad)).toFloat(), (o.c * sin(rad)).toFloat())
    }

    private fun oklabDistance(a: Color, b: Color): Float {
        val (l1, a1, b1) = oklab(a)
        val (l2, a2, b2) = oklab(b)
        val dl = l1 - l2
        val da = a1 - a2
        val db = b1 - b2
        return sqrt(dl * dl + da * da + db * db)
    }

    private fun hueDistance(a: Float, b: Float): Float {
        val raw = abs(a - b) % 360f
        return minOf(raw, 360f - raw)
    }

    @Test
    fun 所有主题的状态色前景对纸面都满足四比五对比度且填充融合纸面() {
        val failures = mutableListOf<String>()
        ThemePalette.entries.forEach { palette ->
            listOf(true, false).forEach { dark ->
                val tokens = palette.tokens(dark)
                val tag = "${palette.name}/${if (dark) "dark" else "light"}"
                semanticStatuses.forEach { status ->
                    val tone = tokens.runStatus.tone(status)
                    val ratio = contrastRatio(tone.fg, tokens.bgSurface)
                    if (ratio < 4.5f) failures += "$tag $status 前景对比不足 $ratio"
                    if (tone.fill == tokens.bgSurface) failures += "$tag $status 填充没有着色"
                    if (oklabDistance(tone.fill, tokens.bgSurface) < 0.012f) {
                        failures += "$tag $status 填充过弱"
                    }
                    // 填充应当是纸面与前景的轻混合，不能盖住正文
                    if (contrastRatio(tone.fill, tokens.bgSurface) > 1.55f) {
                        failures += "$tag $status 填充过重"
                    }
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun 四种语义色在感知空间可区分且色相锚点不随主题漂移() {
        val failures = mutableListOf<String>()
        ThemePalette.entries.forEach { palette ->
            listOf(true, false).forEach { dark ->
                val tokens = palette.tokens(dark)
                val base = if (dark) DarkRunStatusBase else LightRunStatusBase
                val tag = "${palette.name}/${if (dark) "dark" else "light"}"
                for (i in semanticStatuses.indices) {
                    val statusA = semanticStatuses[i]
                    val toneA = tokens.runStatus.tone(statusA)
                    val baseHue = base.tone(statusA).fg.toOklch().h
                    val hueDrift = hueDistance(toneA.fg.toOklch().h, baseHue)
                    if (hueDrift > 8f) failures += "$tag $statusA 色相漂移 $hueDrift"
                    if (statusA == RunStatus.ToolError) {
                        // 工具错误必须保持红系，不被赭石或成功色同化
                        val red = tokens.runStatus.toolError.fg
                        if (red.red <= red.green || red.red <= red.blue) {
                            failures += "$tag 工具错误不是红系"
                        }
                    }
                    for (j in i + 1 until semanticStatuses.size) {
                        val statusB = semanticStatuses[j]
                        val toneB = tokens.runStatus.tone(statusB)
                        val distance = oklabDistance(toneA.fg, toneB.fg)
                        if (distance < 0.085f) {
                            failures += "$tag $statusA 与 $statusB 距离过近 $distance"
                        }
                    }
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun 中性取消与未知状态保持灰阶不抢语义色() {
        val failures = mutableListOf<String>()
        ThemePalette.entries.forEach { palette ->
            listOf(true, false).forEach { dark ->
                val tokens = palette.tokens(dark)
                val tag = "${palette.name}/${if (dark) "dark" else "light"}"
                listOf(RunStatus.Cancelled, RunStatus.Unknown).forEach { status ->
                    val tone = tokens.runStatus.tone(status)
                    val chroma = tone.fg.toOklch().c
                    if (chroma > 0.04f) failures += "$tag $status 不够中性 $chroma"
                    if (contrastRatio(tone.fg, tokens.bgSurface) < 3f) {
                        failures += "$tag $status 前景对比过低"
                    }
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
