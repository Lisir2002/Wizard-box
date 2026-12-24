package com.wizard.wmb.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import com.wizard.wmb.ui.theme.LocalTokens
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 品牌萌宠「盒灵 · 墨墨」。
 *
 * 它住在 Wizard MagicBox 的魔盒里：盒盖是帽子，四芒星是天线，心口有一点棱彩星光。
 * 造型只用圆角方盒、短手短脚和一顶掀起的盒盖建立轮廓，保证在 48dp 头像到 200dp 主视觉
 * 之间都能认出来；深色主题只调节光晕与投影强度，不改变角色本身的配色。
 */
enum class MascotPose {
    /** 站立招手：关于页主视觉、欢迎与空状态 */
    Welcome,

    /** 从盒口探头：品牌介绍卡、陪伴式提示 */
    Peek,
}

private val InkTop = Color(0xFF3B3C5E)
private val InkBottom = Color(0xFF202137)
private val InkDeep = Color(0xFF17182A)
private val LidLight = Color(0xFFDCD2FF)
private val PrismViolet = Color(0xFF9B87F5)
private val PrismAzure = Color(0xFF72C7FF)
private val PrismWarm = Color(0xFFFFD48A)
private val CheekPink = Color(0xFFFF9DB8)
private val EyeWhite = Color(0xFFFDFCFF)

@Composable
fun WizardMascot(
    pose: MascotPose,
    modifier: Modifier = Modifier,
    animated: Boolean = true,
) {
    val t = LocalTokens.current
    val transition = rememberInfiniteTransition(label = "wizardMascot")
    val floatY by transition.animateFloat(
        initialValue = 0f,
        targetValue = -4.5f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "mascotFloat",
    )
    // 3.6 秒眨一次眼：用 0→1 的相位在最后 120ms 快速闭合再睁开
    val blink by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 3600
                0f at 0
                0f at 3220
                1f at 3310
                0f at 3400
                0f at 3600
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "mascotBlink",
    )
    val aura by transition.animateFloat(
        initialValue = 0.86f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(3100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "mascotAura",
    )
    val active = animated

    Canvas(
        modifier = modifier
            .aspectRatio(1f)
            .graphicsLayer { translationY = if (active) floatY else 0f },
    ) {
        val unit = size.minDimension / 200f
        withTransform({ scale(unit, unit, pivot = Offset.Zero) }) {
            val dark = t.isDark
            when (pose) {
                MascotPose.Welcome -> drawWelcomeMascot(
                    dark = dark,
                    eyeOpen = if (active) 1f - 0.9f * blink else 1f,
                    aura = if (active) aura else 1f,
                )

                MascotPose.Peek -> drawPeekMascot(
                    dark = dark,
                    eyeOpen = 1f,
                )
            }
        }
    }
}

private fun DrawScope.drawWelcomeMascot(dark: Boolean, eyeOpen: Float, aura: Float) {
    // 地面投影与身后的棱彩光晕：深色底上稍收一点，避免角色被光晕吃掉
    drawOval(
        color = Color.Black.copy(alpha = if (dark) 0.28f else 0.10f),
        topLeft = Offset(54f, 168f),
        size = Size(92f, 14f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                PrismViolet.copy(alpha = (if (dark) 0.22f else 0.15f) * aura),
                PrismViolet.copy(alpha = 0f),
            ),
            center = Offset(96f, 96f),
            radius = 88f,
        ),
        radius = 88f,
        center = Offset(96f, 96f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                PrismAzure.copy(alpha = (if (dark) 0.16f else 0.12f) * aura),
                PrismAzure.copy(alpha = 0f),
            ),
            center = Offset(122f, 116f),
            radius = 64f,
        ),
        radius = 64f,
        center = Offset(122f, 116f),
    )

    drawFloatingGlyphs(dark = dark, aura = aura)

    // 小短腿
    drawRoundRect(
        color = InkDeep,
        topLeft = Offset(70f, 164f),
        size = Size(22f, 16f),
        cornerRadius = CornerRadius(9f, 9f),
    )
    drawRoundRect(
        color = InkDeep,
        topLeft = Offset(108f, 164f),
        size = Size(22f, 16f),
        cornerRadius = CornerRadius(9f, 9f),
    )

    // 左手臂自然垂下，右手臂高举挥手
    rotate(degrees = -26f, pivot = Offset(64f, 126f)) {
        drawRoundRect(
            brush = Brush.verticalGradient(
                colors = listOf(InkTop, InkBottom),
                startY = 108f,
                endY = 154f,
            ),
            topLeft = Offset(54f, 108f),
            size = Size(18f, 40f),
            cornerRadius = CornerRadius(9f, 9f),
        )
    }
    rotate(degrees = 36f, pivot = Offset(138f, 118f)) {
        drawRoundRect(
            brush = Brush.verticalGradient(
                colors = listOf(InkTop, InkBottom),
                startY = 88f,
                endY = 140f,
            ),
            topLeft = Offset(130f, 88f),
            size = Size(18f, 44f),
            cornerRadius = CornerRadius(9f, 9f),
        )
        // 挥起的小手带一点棱彩高光，动作更明确
        drawCircle(
            color = PrismAzure.copy(alpha = 0.55f),
            radius = 4f,
            center = Offset(139f, 91f),
        )
    }

    // 方盒身体：圆角 26 的墨色小方盒
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(InkTop, InkBottom),
            startY = 82f,
            endY = 174f,
        ),
        topLeft = Offset(62f, 82f),
        size = Size(76f, 92f),
        cornerRadius = CornerRadius(26f, 26f),
    )
    // 身体边缘的细高光与心口星徽
    drawRoundRect(
        color = Color.White.copy(alpha = 0.11f),
        topLeft = Offset(63.5f, 83.5f),
        size = Size(73f, 89f),
        cornerRadius = CornerRadius(24.5f, 24.5f),
        style = Stroke(width = 1.6f),
    )
    drawPath(
        path = starPath(100f, 157f, 7.5f, 2.7f),
        brush = Brush.linearGradient(
            colors = listOf(PrismWarm, PrismViolet, PrismAzure),
            start = Offset(93f, 150f),
            end = Offset(108f, 164f),
        ),
    )

    // 掀起的盒盖帽子：略微倾斜，左亮右蓝
    rotate(degrees = -9f, pivot = Offset(100f, 82f)) {
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(PrismViolet, LidLight, PrismAzure),
                start = Offset(62f, 72f),
                end = Offset(140f, 86f),
            ),
            topLeft = Offset(62f, 69f),
            size = Size(76f, 16f),
            cornerRadius = CornerRadius(8f, 8f),
        )
        drawRoundRect(
            color = InkDeep.copy(alpha = 0.28f),
            topLeft = Offset(67f, 81f),
            size = Size(66f, 4f),
            cornerRadius = CornerRadius(2f, 2f),
        )
    }

    // 四芒星天线
    drawLine(
        color = Color(0xFFD6D1F5),
        start = Offset(101f, 69f),
        end = Offset(106f, 49f),
        strokeWidth = 2.2f,
        cap = StrokeCap.Round,
    )
    drawCircle(
        color = PrismWarm.copy(alpha = 0.24f * aura),
        radius = 13f,
        center = Offset(107f, 43f),
    )
    drawPath(
        path = starPath(107f, 43f, 8.2f, 3.1f),
        color = PrismWarm,
    )

    // 表情：眨眼时眼睛压扁成一条笑眼
    val eyeCenterY = 123f
    val eyeH = 15f * eyeOpen.coerceAtLeast(0.12f)
    listOf(83f, 117f).forEach { cx ->
        drawRoundRect(
            color = EyeWhite,
            topLeft = Offset(cx - 5.2f, eyeCenterY - eyeH / 2f),
            size = Size(10.4f, eyeH),
            cornerRadius = CornerRadius(5.2f, 5.2f),
        )
        if (eyeOpen > 0.45f) {
            drawCircle(color = InkDeep, radius = 2.7f, center = Offset(cx + 0.4f, eyeCenterY - 0.6f))
            drawCircle(color = EyeWhite, radius = 1.1f, center = Offset(cx + 1.2f, eyeCenterY - 1.7f))
        }
    }
    // 腮红
    drawCircle(color = CheekPink.copy(alpha = 0.38f), radius = 5.2f, center = Offset(70f, 137f))
    drawCircle(color = CheekPink.copy(alpha = 0.38f), radius = 5.2f, center = Offset(130f, 137f))
    // 小小的 ω 形嘴
    val mouth = Path().apply {
        moveTo(93f, 136f)
        quadraticBezierTo(96.5f, 140f, 100f, 136f)
        quadraticBezierTo(103.5f, 140f, 107f, 136f)
    }
    drawPath(
        path = mouth,
        color = EyeWhite.copy(alpha = 0.92f),
        style = Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

private fun DrawScope.drawPeekMascot(dark: Boolean, eyeOpen: Float) {
    // 投影与身后光晕
    drawOval(
        color = Color.Black.copy(alpha = if (dark) 0.28f else 0.10f),
        topLeft = Offset(42f, 172f),
        size = Size(116f, 15f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                PrismViolet.copy(alpha = if (dark) 0.20f else 0.13f),
                PrismViolet.copy(alpha = 0f),
            ),
            center = Offset(100f, 98f),
            radius = 80f,
        ),
        radius = 80f,
        center = Offset(100f, 98f),
    )

    drawSparkle(36f, 58f, 6f, PrismWarm.copy(alpha = 0.8f))
    drawSparkle(166f, 44f, 5f, PrismViolet.copy(alpha = 0.75f))
    drawSparkle(160f, 144f, 4f, PrismAzure.copy(alpha = 0.7f))

    // 向后掀开的盒盖：位于角色左后方
    rotate(degrees = -24f, pivot = Offset(58f, 74f)) {
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(PrismViolet, LidLight, PrismAzure),
                start = Offset(26f, 56f),
                end = Offset(90f, 90f),
            ),
            topLeft = Offset(28f, 58f),
            size = Size(62f, 18f),
            cornerRadius = CornerRadius(9f, 9f),
        )
        drawRoundRect(
            color = InkDeep.copy(alpha = 0.24f),
            topLeft = Offset(33f, 72f),
            size = Size(52f, 4f),
            cornerRadius = CornerRadius(2f, 2f),
        )
    }

    // 盒口内侧的暗面与棱彩光
    drawRoundRect(
        color = InkDeep,
        topLeft = Offset(42f, 88f),
        size = Size(116f, 62f),
        cornerRadius = CornerRadius(34f, 34f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(PrismAzure.copy(alpha = 0.34f), PrismViolet.copy(alpha = 0f)),
            center = Offset(100f, 112f),
            radius = 56f,
        ),
        radius = 56f,
        center = Offset(100f, 112f),
    )

    // 探出来的头和上半身
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(InkTop, InkBottom),
            startY = 78f,
            endY = 152f,
        ),
        topLeft = Offset(63f, 78f),
        size = Size(74f, 80f),
        cornerRadius = CornerRadius(28f, 28f),
    )
    drawLine(
        color = Color(0xFFD6D1F5),
        start = Offset(100f, 79f),
        end = Offset(104f, 62f),
        strokeWidth = 2.2f,
        cap = StrokeCap.Round,
    )
    drawPath(path = starPath(105f, 56f, 7.2f, 2.8f), color = PrismWarm)

    val eyeCenterY = 108f
    val eyeH = 14f * eyeOpen.coerceAtLeast(0.12f)
    listOf(84f, 116f).forEach { cx ->
        drawRoundRect(
            color = EyeWhite,
            topLeft = Offset(cx - 5f, eyeCenterY - eyeH / 2f),
            size = Size(10f, eyeH),
            cornerRadius = CornerRadius(5f, 5f),
        )
        if (eyeOpen > 0.45f) {
            drawCircle(color = InkDeep, radius = 2.6f, center = Offset(cx + 0.4f, eyeCenterY - 0.5f))
            drawCircle(color = EyeWhite, radius = 1.05f, center = Offset(cx + 1.2f, eyeCenterY - 1.6f))
        }
    }
    drawCircle(color = CheekPink.copy(alpha = 0.38f), radius = 5f, center = Offset(72f, 122f))
    drawCircle(color = CheekPink.copy(alpha = 0.38f), radius = 5f, center = Offset(128f, 122f))
    val mouth = Path().apply {
        moveTo(94f, 121f)
        quadraticBezierTo(97f, 125f, 100f, 121f)
        quadraticBezierTo(103f, 125f, 106f, 121f)
    }
    drawPath(
        path = mouth,
        color = EyeWhite.copy(alpha = 0.92f),
        style = Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )

    // 盒身前挡板，遮住身体下半部分形成「探头」关系
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(InkTop, InkBottom),
            startY = 116f,
            endY = 178f,
        ),
        topLeft = Offset(42f, 116f),
        size = Size(116f, 60f),
        cornerRadius = CornerRadius(22f, 22f),
    )
    // 盒口前沿高光
    drawLine(
        color = PrismViolet.copy(alpha = 0.75f),
        start = Offset(52f, 120f),
        end = Offset(148f, 120f),
        strokeWidth = 2.4f,
        cap = StrokeCap.Round,
    )
    drawRoundRect(
        color = Color.White.copy(alpha = if (dark) 0.16f else 0.35f),
        topLeft = Offset(44f, 122f),
        size = Size(112f, 52f),
        cornerRadius = CornerRadius(20f, 20f),
        style = Stroke(width = 1.4f),
    )
    // 搭在盒沿上的两只小手
    listOf(72f, 128f).forEach { cx ->
        drawOval(
            color = InkTop,
            topLeft = Offset(cx - 8f, 113f),
            size = Size(16f, 13f),
        )
        drawOval(
            color = PrismViolet.copy(alpha = 0.45f),
            topLeft = Offset(cx - 6.5f, 114f),
            size = Size(13f, 4f),
            style = Stroke(width = 1.2f),
        )
    }
    // 盒身的小星徽
    drawPath(
        path = starPath(100f, 151f, 7.5f, 2.6f),
        brush = Brush.linearGradient(
            colors = listOf(PrismWarm, PrismViolet, PrismAzure),
            start = Offset(93f, 144f),
            end = Offset(108f, 158f),
        ),
    )
}

/** 主视觉周围漂浮的三个小工具卡：地球、对话与四芒星，延续启动动画的「魔盒里装着工具」 */
private fun DrawScope.drawFloatingGlyphs(dark: Boolean, aura: Float) {
    val card = if (dark) Color(0xFF2B2C47) else Color(0xFFFFFFFF)
    val line = if (dark) Color(0xFFDCD9F3) else Color(0xFF4A4762)
    drawGlyphCard(30f, 56f, -12f, card, line, 0.86f) { cx, cy ->
        // 地球：圆 + 经纬线
        drawCircle(color = line, radius = 5f, center = Offset(cx, cy), style = Stroke(width = 1.5f))
        drawOval(
            color = line,
            topLeft = Offset(cx - 2.4f, cy - 5f),
            size = Size(4.8f, 10f),
            style = Stroke(width = 1.2f),
        )
        drawLine(color = line, start = Offset(cx - 5f, cy), end = Offset(cx + 5f, cy), strokeWidth = 1.2f)
    }
    drawGlyphCard(166f, 108f, 10f, card, line, 0.9f * aura.coerceAtMost(1f)) { cx, cy ->
        // 对话气泡
        val bubble = Path().apply {
            moveTo(cx - 5.5f, cy - 4.5f)
            lineTo(cx + 5.5f, cy - 4.5f)
            quadraticBezierTo(cx + 6.5f, cy - 4.5f, cx + 6.5f, cy - 3.5f)
            lineTo(cx + 6.5f, cy + 1.5f)
            quadraticBezierTo(cx + 6.5f, cy + 2.5f, cx + 5.5f, cy + 2.5f)
            lineTo(cx - 1f, cy + 2.5f)
            lineTo(cx - 4.5f, cy + 5.5f)
            lineTo(cx - 4f, cy + 2.5f)
            lineTo(cx - 5.5f, cy + 2.5f)
            quadraticBezierTo(cx - 6.5f, cy + 2.5f, cx - 6.5f, cy + 1.5f)
            lineTo(cx - 6.5f, cy - 3.5f)
            quadraticBezierTo(cx - 6.5f, cy - 4.5f, cx - 5.5f, cy - 4.5f)
            close()
        }
        drawPath(path = bubble, color = line, style = Stroke(width = 1.4f, join = StrokeJoin.Round))
    }
    drawGlyphCard(46f, 130f, 8f, card, line, 0.82f) { cx, cy ->
        // 四芒星
        drawPath(path = starPath(cx, cy, 5.8f, 2.1f), color = line, style = Stroke(width = 1.3f))
    }
}

private fun DrawScope.drawGlyphCard(
    x: Float,
    y: Float,
    rotation: Float,
    fill: Color,
    line: Color,
    alpha: Float,
    glyph: DrawScope.(cx: Float, cy: Float) -> Unit,
) {
    rotate(degrees = rotation, pivot = Offset(x + 12f, y + 12f)) {
        drawRoundRect(
            color = fill.copy(alpha = alpha),
            topLeft = Offset(x, y),
            size = Size(24f, 24f),
            cornerRadius = CornerRadius(8f, 8f),
        )
        drawRoundRect(
            color = PrismViolet.copy(alpha = 0.35f * alpha),
            topLeft = Offset(x, y),
            size = Size(24f, 24f),
            cornerRadius = CornerRadius(8f, 8f),
            style = Stroke(width = 1.2f),
        )
        glyph(x + 12f, y + 12f)
    }
}

private fun DrawScope.drawSparkle(cx: Float, cy: Float, radius: Float, color: Color) {
    drawCircle(color = color.copy(alpha = color.alpha * 0.18f), radius = radius * 1.8f, center = Offset(cx, cy))
    drawPath(path = starPath(cx, cy, radius, radius * 0.32f), color = color)
}

private fun starPath(cx: Float, cy: Float, outer: Float, inner: Float): Path {
    val path = Path()
    for (i in 0 until 8) {
        val r = if (i % 2 == 0) outer else inner
        val angle = (-PI / 2.0 + i * PI / 4.0)
        val x = cx + (cos(angle) * r).toFloat()
        val y = cy + (sin(angle) * r).toFloat()
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
    return path
}