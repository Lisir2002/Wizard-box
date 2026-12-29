package com.wizard.wmb.ui.theme

import androidx.compose.ui.graphics.Color
import com.wizard.wmb.core.model.RunStatus
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** 单个运行状态的微渲染色：前景（图标/文字/描边）与弱填充底 */
data class RunStatusTone(
    val fg: Color,
    val fill: Color,
)

/** 六种结构化运行状态对应的微渲染色，随当前主题的纸面/底色/明暗推导 */
data class RunStatusColors(
    val success: RunStatusTone,
    val toolError: RunStatusTone,
    val scriptError: RunStatusTone,
    val timeout: RunStatusTone,
    val cancelled: RunStatusTone,
    val unknown: RunStatusTone,
) {
    fun tone(status: RunStatus): RunStatusTone = when (status) {
        RunStatus.Success -> success
        RunStatus.ToolError -> toolError
        RunStatus.ScriptError -> scriptError
        RunStatus.Timeout -> timeout
        RunStatus.Cancelled -> cancelled
        RunStatus.Unknown -> unknown
    }
}

/** 明亮主题的基准状态色（素笺主题与状态色相锚点） */
internal val LightRunStatusBase = RunStatusColors(
    success = RunStatusTone(Color(0xFF17854C), Color(0x1A17854C)),
    toolError = RunStatusTone(Color(0xFFC62F33), Color(0x1AC62F33)),
    scriptError = RunStatusTone(Color(0xFF8A5A3B), Color(0x1A8A5A3B)),
    timeout = RunStatusTone(Color(0xFF6F5D9E), Color(0x1A6F5D9E)),
    cancelled = RunStatusTone(Color(0xFF4A4F57), Color(0x144A4F57)),
    unknown = RunStatusTone(Color(0xFF666B73), Color(0x14666B73)),
)

/** 暗色主题的基准状态色（素笺主题与状态色相锚点） */
internal val DarkRunStatusBase = RunStatusColors(
    success = RunStatusTone(Color(0xFF1FA35F), Color(0x1F1FA35F)),
    toolError = RunStatusTone(Color(0xFFE5484D), Color(0x1FE5484D)),
    scriptError = RunStatusTone(Color(0xFFC08B63), Color(0x1FC08B63)),
    timeout = RunStatusTone(Color(0xFFB8A8E0), Color(0x1FB8A8E0)),
    cancelled = RunStatusTone(Color(0xFFA8ADB7), Color(0x1FA8ADB7)),
    unknown = RunStatusTone(Color(0xFF7A8089), Color(0x1F7A8089)),
)

/**
 * 按当前主题的纸面、底色、墨色与明暗极性推导微渲染状态色。
 *
 * 色相锚点固定（绿 / 朱砂红 / 赭石褐 / 雪青紫），不跟随主题强调色改变语义；
 * 只根据纸面明度校正前景亮度以保证 4.5:1 对比度，并在染纸主题中轻微收敛彩度、
 * 让弱填充底与当前纸面融合，避免在朱砂、竹青、墨玉等主题上发灰或过艳。
 */
internal fun deriveRunStatusColors(
    bg: Color,
    paper: Color,
    ink: Color,
    dark: Boolean,
    base: RunStatusColors,
): RunStatusColors {
    val tint = (paper.toOklch().c / 0.025f).coerceIn(0f, 1f)
    val chromaScale = 1f - 0.10f * tint

    fun adapt(tone: RunStatusTone): RunStatusTone {
        val source = tone.fg.toOklch()
        var l = source.l
        var chroma = (source.c * chromaScale).coerceAtLeast(0f)
        var candidate = oklchToColor(l, chroma, source.h)
        var steps = 0
        while (contrastRatio(candidate, paper) < 4.5f && steps < 80) {
            l = (l + if (dark) 0.008f else -0.008f).coerceIn(0.04f, 0.98f)
            candidate = oklchToColor(l, chroma, source.h)
            steps++
        }
        // 超出 sRGB 色域时逐步收敛彩度
        var gamutSteps = 0
        while (!inSrgbGamut(candidate) && gamutSteps < 20) {
            chroma *= 0.92f
            candidate = oklchToColor(l, chroma, source.h)
            gamutSteps++
        }
        val fill = mixColor(paper, candidate, if (dark) 0.16f else 0.12f)
        return RunStatusTone(fg = candidate, fill = fill)
    }

    val neutralFill = mixColor(bg, ink, if (dark) 0.10f else 0.05f)
    val cancelledFg = mixColor(ink, bg, if (dark) 0.30f else 0.34f)
    val unknownFg = mixColor(ink, bg, if (dark) 0.48f else 0.50f)
    return RunStatusColors(
        success = adapt(base.success),
        toolError = adapt(base.toolError),
        scriptError = adapt(base.scriptError),
        timeout = adapt(base.timeout),
        cancelled = RunStatusTone(fg = cancelledFg, fill = neutralFill),
        unknown = RunStatusTone(fg = unknownFg, fill = neutralFill),
    )
}

internal fun mixColor(from: Color, to: Color, fraction: Float): Color {
    val f = fraction.coerceIn(0f, 1f)
    return Color(
        red = from.red + (to.red - from.red) * f,
        green = from.green + (to.green - from.green) * f,
        blue = from.blue + (to.blue - from.blue) * f,
        alpha = 1f,
    )
}

internal fun contrastRatio(a: Color, b: Color): Float {
    val l1 = a.relativeLuminance()
    val l2 = b.relativeLuminance()
    val hi = maxOf(l1, l2)
    val lo = minOf(l1, l2)
    return (hi + 0.05f) / (lo + 0.05f)
}

/** sRGB 分量转线性光亮度（与 Compose Color.luminance 采用同一标准） */
private fun Color.relativeLuminance(): Float = 0.2126f * linear(red) + 0.7152f * linear(green) + 0.0722f * linear(blue)

private fun linear(c: Float): Float {
    val v = c.coerceIn(0f, 1f)
    return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
}

private fun encodeSrgb(v: Float): Float {
    val c = v.coerceIn(0f, 1f)
    return if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1f / 2.4f) - 0.055f
}

internal data class Oklch(val l: Float, val c: Float, val h: Float)

/** sRGB → OKLCH（h 为角度，0..360） */
internal fun Color.toOklch(): Oklch {
    val r = linear(red)
    val g = linear(green)
    val b = linear(blue)
    val l = 0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b
    val m = 0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b
    val s = 0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b
    val l_ = cbrt(l.toDouble()).toFloat()
    val m_ = cbrt(m.toDouble()).toFloat()
    val s_ = cbrt(s.toDouble()).toFloat()
    val okL = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_
    val okA = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_
    val okB = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_
    val c = kotlin.math.sqrt(okA * okA + okB * okB)
    var h = Math.toDegrees(kotlin.math.atan2(okB.toDouble(), okA.toDouble())).toFloat()
    if (h < 0f) h += 360f
    return Oklch(okL, c, h)
}

internal fun oklchToColor(l: Float, c: Float, h: Float): Color {
    val rad = Math.toRadians(h.toDouble())
    val a = (c * cos(rad)).toFloat()
    val b = (c * sin(rad)).toFloat()
    val l_ = l + 0.3963377774f * a + 0.2158037573f * b
    val m_ = l - 0.1055613458f * a - 0.0638541728f * b
    val s_ = l - 0.0894841775f * a - 1.2914855480f * b
    val l3 = l_ * l_ * l_
    val m3 = m_ * m_ * m_
    val s3 = s_ * s_ * s_
    val r = 4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3
    val g = -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3
    val bl = -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3
    return Color(encodeSrgb(r), encodeSrgb(g), encodeSrgb(bl), 1f)
}

private fun inSrgbGamut(color: Color): Boolean {
    // 反推回线性检查是否被 encode 截断：接近 0 或 1 的极端值视为可能越界
    val r = linear(color.red)
    val g = linear(color.green)
    val b = linear(color.blue)
    return r in 0.0001f..0.9999f && g in 0.0001f..0.9999f && b in 0.0001f..0.9999f
}
