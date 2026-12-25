package com.wizard.wmb.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntSize
import com.wizard.wmb.ui.theme.LocalTokens
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 品牌萌宠「盒灵 · 墨墨」。
 *
 * 造型是一只见证「打开魔盒」的盒灵：方盒身体、两只由盒盖翘角化作的耳朵、
 * 四芒星天线、棱彩星徽与短手短脚。大头小身的比例和圆润的墨色轮廓保证在
 * 桌面图标、关于页主视觉和 48dp 头像之间都能一眼认出。
 *
 * 坐标系固定为 512×512，绘制内容与仓库 `design/mascot/` 下的源 SVG 保持同一套路径，
 * 这样应用图标和页内形象永远来自同一份设计稿。
 */
enum class MascotPose {
    /** 站立招手：关于页主视觉、欢迎与空状态 */
    Welcome,

    /** 从盒口探头：品牌介绍卡、陪伴式提示 */
    Peek,
}

/** 用户对墨墨做的动作，决定它的表情、粒子与气泡台词 */
enum class MascotReaction {
    /** 摸头或捏耳朵：眯眼笑、耳朵轻抖、冒出爱心 */
    HeadPat,

    /** 戳心口星徽或肚皮：眼冒星光、星屑炸开 */
    BellyPoke,

    /** 碰高举的小手：挥手回应、划出弧光 */
    Wave,
}

private val InkTop = Color(0xFF454773)
private val InkMid = Color(0xFF2B2C4E)
private val InkBottom = Color(0xFF1B1C32)
private val ArmTop = Color(0xFF3E4068)
private val ArmBottom = Color(0xFF22233D)
private val EarTop = Color(0xFF4A4C7C)
private val EarBottom = Color(0xFF262742)
private val InnerViolet = Color(0xFFC2B4FF)
private val InnerVioletDeep = Color(0xFF7A6BE0)
private val InnerAzure = Color(0xFFB4E7FF)
private val InnerAzureDeep = Color(0xFF55B2F2)
private val PrismViolet = Color(0xFF9B87F5)
private val PrismAzure = Color(0xFF72C7FF)
private val PrismWarm = Color(0xFFFFD48A)
private val WarmLight = Color(0xFFFFE6AF)
private val StarTip = Color(0xFFC9A2FF)
private val CheekPink = Color(0xFFFF9DB8)
private val EyeWhite = Color(0xFFFDFCFF)
private val InkDeep = Color(0xFF17182A)

@Composable
fun WizardMascot(
    pose: MascotPose,
    modifier: Modifier = Modifier,
    animated: Boolean = true,
    interactive: Boolean = false,
    onReact: ((MascotReaction) -> Unit)? = null,
) {
    val t = LocalTokens.current
    val haptics = LocalHapticFeedback.current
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
    // 3.6 秒眨一次眼：最后 120ms 快速闭合再睁开，眨眼时虹膜一起收成笑眼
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
    // 0..2π 的慢速相位：驱动呼吸、天线轻晃和目光游移，让静止状态也带着生命感
    val idleWave by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(4600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "mascotIdle",
    )

    // 目光跟随：默认回正，按住/拖动时看向指尖
    var lookTarget by remember { mutableStateOf(Offset.Zero) }
    val lookX by animateFloatAsState(
        targetValue = lookTarget.x,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "mascotLookX",
    )
    val lookY by animateFloatAsState(
        targetValue = lookTarget.y,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "mascotLookY",
    )

    // 互动反应：每次触发递增 nonce，重置同一条弹跳曲线，连续点也能立刻接上
    var reaction by remember { mutableStateOf<MascotReaction?>(null) }
    var reactionNonce by remember { mutableIntStateOf(0) }
    val burst = remember { Animatable(1f) }
    LaunchedEffect(reactionNonce) {
        if (reactionNonce == 0) return@LaunchedEffect
        burst.snapTo(0f)
        burst.animateTo(1f, tween(1050, easing = LinearOutSlowInEasing))
        reaction = null
    }

    val gestureModifier = if (interactive) {
        Modifier.pointerInput(pose) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val width = size.width.coerceAtLeast(1)
                val height = size.height.coerceAtLeast(1)
                fun gazeAt(point: Offset): Offset = Offset(
                    x = ((point.x / width - 0.5f) * 2f).coerceIn(-1f, 1f),
                    y = ((point.y / height - 0.5f) * 2f).coerceIn(-1f, 1f),
                )
                lookTarget = gazeAt(down.position)
                var moved = false
                var canceled = false
                var last = down.position
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    last = change.position
                    if (change.isConsumed) {
                        canceled = true
                        break
                    }
                    if ((last - down.position).getDistance() > viewConfiguration.touchSlop) {
                        moved = true
                        lookTarget = gazeAt(last)
                    }
                    if (!change.pressed) break
                }
                lookTarget = Offset.Zero
                if (canceled) return@awaitEachGesture
                val dx = last.x - down.position.x
                val dy = last.y - down.position.y
                // 竖向滑动交给页面滚动，不抢手势；只有原地点击或横向抚摸才触发反应
                if (moved && abs(dy) > abs(dx)) return@awaitEachGesture
                if (moved && abs(dx) < width * 0.08f) return@awaitEachGesture

                val nx = (down.position.x / width).coerceIn(0f, 1f)
                val ny = (last.y / height).coerceIn(0f, 1f)
                val kind = when {
                    nx > 0.66f && ny in 0.25f..0.72f -> MascotReaction.Wave
                    ny < 0.52f -> MascotReaction.HeadPat
                    else -> MascotReaction.BellyPoke
                }
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                reaction = kind
                reactionNonce++
                onReact?.invoke(kind)
            }
        }
    } else {
        Modifier
    }

    val dark = t.isDark
    val eyeOpen = if (animated) 1f - 0.9f * blink else 1f
    val power = if (animated) aura else 1f
    val idle = if (animated) idleWave else 0f
    val activeReaction = reaction
    val burstValue = if (activeReaction != null) burst.value else 1f
    val bounce = if (activeReaction != null) sin(burstValue * PI).toFloat().coerceAtLeast(0f) else 0f
    val happy = activeReaction != null && burstValue < 0.86f
    val breath = sin(idle).toFloat()
    // 手指没按着时，目光极轻微地左右游移，像在观察周围
    val gazeX = lookX + if (abs(lookX) < 0.05f) (sin(idle * 0.8) * 0.10).toFloat() else 0f
    val gazeY = lookY + if (abs(lookY) < 0.05f) (cos(idle * 0.65) * 0.06).toFloat() else 0f
    // 跟着指尖微微歪头；互动时叠一层短促的回弹
    val tilt = lookX * 2.4f + if (activeReaction != null) (sin(burstValue * PI * 2) * 3.2).toFloat() else 0f
    val scaleX = 1f + bounce * 0.055f - breath * 0.006f
    val scaleY = 1f - bounce * 0.065f + breath * 0.012f

    Canvas(
        modifier = modifier
            .then(gestureModifier)
            .aspectRatio(1f)
            .graphicsLayer { translationY = if (animated) floatY else 0f },
    ) {
        val unit = size.minDimension / 512f
        withTransform({ scale(unit, unit, pivot = Offset.Zero) }) {
            withTransform({
                scale(scaleX, scaleY, pivot = Offset(256f, 440f))
                rotate(tilt, pivot = Offset(256f, 360f))
            }) {
                when (pose) {
                    MascotPose.Welcome -> drawWelcomeMascot(
                        dark = dark,
                        eyeOpen = eyeOpen,
                        aura = power,
                        happy = happy,
                        gazeX = gazeX,
                        gazeY = gazeY,
                        idle = idle,
                        bounce = bounce,
                    )

                    MascotPose.Peek -> drawPeekMascot(
                        dark = dark,
                        eyeOpen = eyeOpen,
                        aura = power,
                        happy = happy,
                        gazeX = gazeX,
                        gazeY = gazeY,
                        idle = idle,
                        bounce = bounce,
                    )
                }
            }
            if (activeReaction != null) {
                drawReactionParticles(activeReaction, burstValue)
            }
        }
    }
}

private fun DrawScope.drawWelcomeMascot(
    dark: Boolean,
    eyeOpen: Float,
    aura: Float,
    happy: Boolean,
    gazeX: Float,
    gazeY: Float,
    idle: Float,
    bounce: Float,
) {
    // 地面投影与身后的棱彩光晕
    drawOval(
        color = Color(0xFF12121F).copy(alpha = if (dark) 0.32f else 0.18f),
        topLeft = Offset(142f, 432f),
        size = Size(228f, 28f),
    )
    drawCircle(
        brush = radialAura(
            color = PrismViolet,
            alpha = (if (dark) 0.30f else 0.28f) * aura,
        ),
        radius = 236f,
        center = Offset(232f, 248f),
    )
    drawCircle(
        brush = radialAura(
            color = PrismAzure,
            alpha = (if (dark) 0.24f else 0.22f) * aura,
        ),
        radius = 180f,
        center = Offset(318f, 318f),
    )

    drawFloatingGlyphs()

    // 小短腿
    drawRoundRect(color = InkDeep, topLeft = Offset(178f, 396f), size = Size(56f, 48f), cornerRadius = CornerRadius(24f, 24f))
    drawRoundRect(color = InkDeep, topLeft = Offset(278f, 396f), size = Size(56f, 48f), cornerRadius = CornerRadius(24f, 24f))
    drawOval(color = Color(0xFF3B3C5E).copy(alpha = 0.55f), topLeft = Offset(190f, 427f), size = Size(32f, 10f))
    drawOval(color = Color(0xFF3B3C5E).copy(alpha = 0.55f), topLeft = Offset(290f, 427f), size = Size(32f, 10f))

    // 左手臂自然垂下，右手高举挥手
    rotate(degrees = -25f, pivot = Offset(156f, 334f)) {
        drawRoundRect(
            brush = Brush.verticalGradient(listOf(ArmTop, ArmBottom), startY = 286f, endY = 384f),
            topLeft = Offset(132f, 286f),
            size = Size(48f, 98f),
            cornerRadius = CornerRadius(24f, 24f),
        )
        drawRoundRect(
            color = PrismViolet.copy(alpha = 0.45f),
            topLeft = Offset(132f, 350f),
            size = Size(48f, 12f),
            cornerRadius = CornerRadius(6f, 6f),
        )
        drawOval(color = Color(0xFFD4CCFF).copy(alpha = 0.35f), topLeft = Offset(142f, 359f), size = Size(28f, 14f))
    }
    rotate(degrees = 37f, pivot = Offset(360f, 286f)) {
        drawRoundRect(
            brush = Brush.verticalGradient(listOf(ArmTop, ArmBottom), startY = 228f, endY = 340f),
            topLeft = Offset(336f, 228f),
            size = Size(48f, 112f),
            cornerRadius = CornerRadius(24f, 24f),
        )
        drawRoundRect(
            color = PrismAzure.copy(alpha = 0.50f),
            topLeft = Offset(336f, 300f),
            size = Size(48f, 12f),
            cornerRadius = CornerRadius(6f, 6f),
        )
        drawOval(color = Color(0xFFCBE9FF).copy(alpha = 0.45f), topLeft = Offset(343f, 226f), size = Size(34f, 20f))
    }

    // 盒盖翘角化作的两只耳朵：左紫右蓝
    val earSwing = bounce * 7f
    rotate(degrees = -earSwing, pivot = Offset(196f, 174f)) {
        val leftEar = Path().apply {
            moveTo(180f, 186f)
            cubicTo(160f, 154f, 136f, 116f, 151f, 100f)
            cubicTo(170f, 81f, 213f, 105f, 250f, 150f)
            close()
        }
        drawPath(leftEar, brush = Brush.linearGradient(listOf(EarTop, EarBottom), start = Offset(140f, 96f), end = Offset(240f, 190f)))
        val leftInner = Path().apply {
            moveTo(178f, 166f)
            cubicTo(168f, 144f, 156f, 123f, 162f, 114f)
            cubicTo(173f, 104f, 199f, 123f, 226f, 153f)
            close()
        }
        drawPath(leftInner, brush = Brush.linearGradient(listOf(InnerVioletDeep, InnerViolet), start = Offset(160f, 160f), end = Offset(228f, 110f)))
    }
    rotate(degrees = earSwing, pivot = Offset(316f, 174f)) {
        val rightEar = Path().apply {
            moveTo(332f, 186f)
            cubicTo(352f, 154f, 376f, 116f, 361f, 100f)
            cubicTo(342f, 81f, 299f, 105f, 262f, 150f)
            close()
        }
        drawPath(rightEar, brush = Brush.linearGradient(listOf(EarTop, EarBottom), start = Offset(372f, 96f), end = Offset(272f, 190f)))
        val rightInner = Path().apply {
            moveTo(334f, 166f)
            cubicTo(344f, 144f, 356f, 123f, 350f, 114f)
            cubicTo(339f, 104f, 313f, 123f, 286f, 153f)
            close()
        }
        drawPath(rightInner, brush = Brush.linearGradient(listOf(InnerAzureDeep, InnerAzure), start = Offset(352f, 160f), end = Offset(284f, 110f)))
    }

    // 四芒星天线：静止时随风轻晃，被戳时弹一下
    val starSway = sin(idle).toFloat() * 3.5f
    val starCx = 266f + starSway
    val starScale = 1f + bounce * 0.18f
    drawCircle(
        brush = radialAura(color = PrismWarm, alpha = 0.55f),
        radius = 48f * starScale,
        center = Offset(starCx, 100f),
    )
    drawPath(
        path = Path().apply {
            moveTo(256f, 164f)
            cubicTo(256f, 146f, 260f, 128f, 264f + starSway, 112f)
        },
        color = Color(0xFFE4DFFF),
        style = Stroke(width = 6.5f, cap = StrokeCap.Round),
    )
    withTransform({
        scale(starScale, starScale, pivot = Offset(starCx, 101f))
        rotate(sin(idle).toFloat() * 4f, pivot = Offset(starCx, 101f))
    }) {
        drawPath(
            path = starPath(starCx, 101f, 33f, 12.2f),
            brush = Brush.linearGradient(
                listOf(WarmLight, PrismWarm, StarTip),
                start = Offset(240f + starSway, 72f),
                end = Offset(300f + starSway, 132f),
            ),
        )
        drawPath(
            path = starPath(starCx - 3f, 96f, 15f, 5.4f),
            color = Color(0xFFFFF4D6).copy(alpha = 0.85f),
        )
    }

    // 方盒身体与边缘高光
    drawRoundRect(
        brush = Brush.verticalGradient(listOf(InkTop, InkMid, InkBottom), startY = 156f, endY = 386f),
        topLeft = Offset(150f, 156f),
        size = Size(212f, 230f),
        cornerRadius = CornerRadius(66f, 66f),
    )
    drawOval(color = Color.White.copy(alpha = 0.07f), topLeft = Offset(176f, 180f), size = Size(108f, 52f))
    drawRoundRect(
        brush = Brush.linearGradient(
            colors = listOf(
                InnerViolet.copy(alpha = 0.62f),
                Color(0xFF8D8FBE).copy(alpha = 0.16f),
                PrismAzure.copy(alpha = 0.62f),
            ),
            start = Offset(150f, 156f),
            end = Offset(362f, 386f),
        ),
        topLeft = Offset(155f, 161f),
        size = Size(202f, 220f),
        cornerRadius = CornerRadius(61f, 61f),
        style = Stroke(width = 5f),
    )
    drawPath(
        path = Path().apply {
            moveTo(178f, 186f)
            cubicTo(182f, 222f, 180f, 276f, 186f, 322f)
        },
        color = Color(0xFFD9D1FF).copy(alpha = 0.20f),
        style = Stroke(width = 6f, cap = StrokeCap.Round),
    )

    // 心口星徽
    drawCircle(
        brush = radialAura(color = PrismWarm, alpha = 0.55f),
        radius = 34f,
        center = Offset(256f, 346f),
    )
    drawPath(
        path = starPath(256f, 346f, 26f, 9f),
        brush = Brush.linearGradient(
            listOf(Color(0xFFFFE0A6), Color(0xFFB4A0FF), Color(0xFF7FD2FF)),
            start = Offset(238f, 326f),
            end = Offset(274f, 366f),
        ),
    )
    drawPath(path = starPath(256f, 346f, 10f, 3.2f), color = Color.White.copy(alpha = 0.55f))

    drawMascotFace(
        eyeOpen = eyeOpen,
        eyeY = 264f,
        leftEyeX = 207f,
        rightEyeX = 305f,
        happy = happy,
        gazeX = gazeX,
        gazeY = gazeY,
    )

    // 腮红与小高光
    drawOval(color = CheekPink.copy(alpha = 0.42f), topLeft = Offset(151f, 293f), size = Size(42f, 22f))
    drawOval(color = CheekPink.copy(alpha = 0.42f), topLeft = Offset(319f, 293f), size = Size(42f, 22f))
    drawCircle(color = Color.White.copy(alpha = 0.35f), radius = 3.5f, center = Offset(168f, 300f))
    drawCircle(color = Color.White.copy(alpha = 0.35f), radius = 3.5f, center = Offset(336f, 300f))
}

private fun DrawScope.drawPeekMascot(
    dark: Boolean,
    eyeOpen: Float,
    aura: Float,
    happy: Boolean,
    gazeX: Float,
    gazeY: Float,
    idle: Float,
    bounce: Float,
) {
    drawOval(
        color = Color(0xFF12121F).copy(alpha = if (dark) 0.34f else 0.18f),
        topLeft = Offset(106f, 428f),
        size = Size(300f, 36f),
    )
    drawCircle(
        brush = radialAura(color = PrismViolet, alpha = (if (dark) 0.28f else 0.25f) * aura),
        radius = 230f,
        center = Offset(256f, 274f),
    )
    drawSparkle(112f, 138f, 10f, PrismWarm)
    drawSparkle(422f, 164f, 8f, InnerViolet)
    drawSparkle(436f, 382f, 7f, PrismAzure)
    drawSparkle(84f, 370f, 6f, PrismWarm)

    // 向后掀开的盒盖
    rotate(degrees = -24f, pivot = Offset(150f, 258f)) {
        drawRoundRect(
            brush = Brush.linearGradient(
                listOf(PrismViolet, Color(0xFFDCD2FF), PrismAzure),
                start = Offset(72f, 238f),
                end = Offset(200f, 276f),
            ),
            topLeft = Offset(72f, 238f),
            size = Size(128f, 38f),
            cornerRadius = CornerRadius(19f, 19f),
        )
        drawRoundRect(
            color = InkDeep.copy(alpha = 0.26f),
            topLeft = Offset(82f, 266f),
            size = Size(108f, 8f),
            cornerRadius = CornerRadius(4f, 4f),
        )
    }

    // 盒口内侧暗面与棱彩光
    drawRoundRect(color = InkDeep, topLeft = Offset(104f, 244f), size = Size(304f, 210f), cornerRadius = CornerRadius(76f, 76f))
    drawCircle(
        brush = radialAura(color = PrismAzure, alpha = 0.34f * aura),
        radius = 140f,
        center = Offset(256f, 304f),
    )

    // 探出来的墨墨：耳朵、天线、头
    val leftEar = Path().apply {
        moveTo(192f, 224f)
        cubicTo(176f, 196f, 154f, 162f, 168f, 148f)
        cubicTo(186f, 132f, 224f, 154f, 254f, 192f)
        close()
    }
    drawPath(leftEar, brush = Brush.linearGradient(listOf(EarTop, EarBottom), start = Offset(160f, 144f), end = Offset(250f, 226f)))
    val leftInner = Path().apply {
        moveTo(190f, 206f)
        cubicTo(182f, 186f, 172f, 168f, 177f, 160f)
        cubicTo(186f, 151f, 208f, 168f, 232f, 194f)
        close()
    }
    drawPath(leftInner, brush = Brush.linearGradient(listOf(InnerVioletDeep, InnerViolet), start = Offset(176f, 202f), end = Offset(234f, 156f)))
    val rightEar = Path().apply {
        moveTo(320f, 224f)
        cubicTo(336f, 196f, 358f, 162f, 344f, 148f)
        cubicTo(326f, 132f, 288f, 154f, 258f, 192f)
        close()
    }
    drawPath(rightEar, brush = Brush.linearGradient(listOf(EarTop, EarBottom), start = Offset(352f, 144f), end = Offset(262f, 226f)))
    val rightInner = Path().apply {
        moveTo(322f, 206f)
        cubicTo(330f, 186f, 340f, 168f, 335f, 160f)
        cubicTo(326f, 151f, 304f, 168f, 280f, 194f)
        close()
    }
    drawPath(rightInner, brush = Brush.linearGradient(listOf(InnerAzureDeep, InnerAzure), start = Offset(336f, 202f), end = Offset(278f, 156f)))

    drawCircle(brush = radialAura(color = PrismWarm, alpha = 0.5f), radius = 38f, center = Offset(258f, 126f))
    drawPath(
        path = Path().apply {
            moveTo(252f, 190f)
            cubicTo(252f, 174f, 254f, 160f, 256f, 146f)
        },
        color = Color(0xFFE4DFFF),
        style = Stroke(width = 6f, cap = StrokeCap.Round),
    )
    drawPath(
        path = starPath(258f, 122f, 27f, 10f),
        brush = Brush.linearGradient(listOf(WarmLight, PrismWarm, StarTip), start = Offset(232f, 96f), end = Offset(288f, 150f)),
    )

    drawRoundRect(
        brush = Brush.verticalGradient(listOf(InkTop, InkMid, InkBottom), startY = 188f, endY = 364f),
        topLeft = Offset(158f, 188f),
        size = Size(196f, 176f),
        cornerRadius = CornerRadius(60f, 60f),
    )
    drawRoundRect(
        brush = Brush.linearGradient(
            colors = listOf(InnerViolet.copy(alpha = 0.55f), Color(0xFF8D8FBE).copy(alpha = 0.14f), PrismAzure.copy(alpha = 0.55f)),
            start = Offset(158f, 188f),
            end = Offset(354f, 364f),
        ),
        topLeft = Offset(162f, 192f),
        size = Size(188f, 168f),
        cornerRadius = CornerRadius(56f, 56f),
        style = Stroke(width = 5f),
    )

    drawMascotFace(
        eyeOpen = eyeOpen,
        eyeY = 272f,
        leftEyeX = 207f,
        rightEyeX = 305f,
        irisScale = 0.94f,
        happy = happy,
        gazeX = gazeX,
        gazeY = gazeY,
    )
    drawOval(color = CheekPink.copy(alpha = 0.40f), topLeft = Offset(160f, 294f), size = Size(40f, 20f))
    drawOval(color = CheekPink.copy(alpha = 0.40f), topLeft = Offset(312f, 294f), size = Size(40f, 20f))

    // 盒身前挡板
    drawRoundRect(
        brush = Brush.verticalGradient(listOf(InkTop, InkMid, InkBottom), startY = 308f, endY = 454f),
        topLeft = Offset(100f, 308f),
        size = Size(312f, 146f),
        cornerRadius = CornerRadius(56f, 56f),
    )
    drawRoundRect(
        color = Color.White.copy(alpha = if (dark) 0.12f else 0.22f),
        topLeft = Offset(106f, 314f),
        size = Size(300f, 134f),
        cornerRadius = CornerRadius(52f, 52f),
        style = Stroke(width = 4f),
    )
    drawPath(
        path = Path().apply {
            moveTo(122f, 316f)
            lineTo(390f, 316f)
        },
        brush = Brush.linearGradient(
            listOf(PrismViolet.copy(alpha = 0.2f), PrismViolet, PrismAzure, PrismAzure.copy(alpha = 0.2f)),
            start = Offset(122f, 316f),
            end = Offset(390f, 316f),
        ),
        style = Stroke(width = 6f, cap = StrokeCap.Round),
    )
    // 两只搭在盒沿上的小手
    listOf(174f, 338f).forEach { cx ->
        drawOval(color = ArmTop, topLeft = Offset(cx - 19f, 296f), size = Size(38f, 26f))
        drawOval(
            color = InnerViolet.copy(alpha = 0.5f),
            topLeft = Offset(cx - 14f, 299f),
            size = Size(28f, 8f),
            style = Stroke(width = 2.4f),
        )
    }
    // 盒身上的星徽
    drawCircle(brush = radialAura(color = PrismWarm, alpha = 0.45f), radius = 30f, center = Offset(256f, 382f))
    drawPath(
        path = starPath(256f, 382f, 22f, 7.6f),
        brush = Brush.linearGradient(
            listOf(Color(0xFFFFE0A6), Color(0xFFB4A0FF), Color(0xFF7FD2FF)),
            start = Offset(238f, 364f),
            end = Offset(274f, 400f),
        ),
    )
    drawPath(path = starPath(256f, 382f, 8.5f, 2.8f), color = Color.White.copy(alpha = 0.5f))
}

/** 眼睛与嘴：普通状态是渐变虹膜 + ω 形嘴，被抚摸时切换成 ^ ^ 笑眼与开心张嘴 */
private fun DrawScope.drawMascotFace(
    eyeOpen: Float,
    eyeY: Float,
    leftEyeX: Float,
    rightEyeX: Float,
    irisScale: Float = 1f,
    happy: Boolean = false,
    gazeX: Float = 0f,
    gazeY: Float = 0f,
) {
    if (happy) {
        listOf(leftEyeX, rightEyeX).forEach { cx ->
            val arc = Path().apply {
                moveTo(cx - 17f, eyeY + 5f)
                quadraticBezierTo(cx, eyeY - 17f, cx + 17f, eyeY + 5f)
            }
            drawPath(
                path = arc,
                color = EyeWhite,
                style = Stroke(width = 6.5f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
        val centerX = (leftEyeX + rightEyeX) / 2f
        val mouthY = eyeY + 34f
        val mouth = Path().apply {
            moveTo(centerX - 19f, mouthY)
            quadraticBezierTo(centerX, mouthY + 27f, centerX + 19f, mouthY)
            close()
        }
        drawPath(mouth, color = EyeWhite.copy(alpha = 0.96f))
        drawOval(
            color = CheekPink.copy(alpha = 0.55f),
            topLeft = Offset(centerX - 8f, mouthY + 9f),
            size = Size(16f, 10f),
        )
        return
    }

    val eyeH = 52f * eyeOpen.coerceAtLeast(0.12f)
    listOf(leftEyeX, rightEyeX).forEach { cx ->
        drawRoundRect(
            color = EyeWhite,
            topLeft = Offset(cx - 19f, eyeY - eyeH / 2f),
            size = Size(38f, eyeH),
            cornerRadius = CornerRadius(19f, 19f),
        )
        if (eyeOpen > 0.45f) {
            val irisX = cx + gazeX * 7.5f
            val irisY = eyeY + 2f + gazeY * 5f
            drawCircle(
                brush = Brush.verticalGradient(
                    colors = listOf(Color(0xFF5B67D8), Color(0xFF8D7BF2), Color(0xFF7FD2FF)),
                    startY = irisY - 12.5f * irisScale,
                    endY = irisY + 12.5f * irisScale,
                ),
                radius = 12.5f * irisScale,
                center = Offset(irisX, irisY),
            )
            drawCircle(color = Color(0xFF191A2E), radius = 6f * irisScale, center = Offset(irisX, irisY + 2f))
            drawCircle(color = Color.White, radius = 5f * irisScale, center = Offset(irisX - 4.5f, irisY - 5.5f))
            drawCircle(color = Color.White.copy(alpha = 0.85f), radius = 2.2f * irisScale, center = Offset(irisX + 4.5f, irisY + 6f))
        }
    }
    val mouthY = eyeY + 35f
    val mouth = Path().apply {
        moveTo(leftEyeX + 31f, mouthY)
        quadraticBezierTo(leftEyeX + 40f, mouthY + 14f, leftEyeX + 49f, mouthY)
        quadraticBezierTo(leftEyeX + 58f, mouthY + 14f, leftEyeX + 67f, mouthY)
    }
    drawPath(
        path = mouth,
        color = EyeWhite.copy(alpha = 0.95f),
        style = Stroke(width = 6f, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

/** 互动粒子：摸头冒爱心、戳星徽炸出星屑、碰手划出弧光 */
private fun DrawScope.drawReactionParticles(reaction: MascotReaction, progress: Float) {
    if (progress >= 1f) return
    val fade = (1f - progress).coerceIn(0f, 1f)
    when (reaction) {
        MascotReaction.HeadPat -> {
            val hearts = listOf(
                Triple(182f, 188f, CheekPink),
                Triple(332f, 176f, PrismViolet),
                Triple(148f, 248f, PrismWarm),
                Triple(366f, 238f, PrismAzure),
            )
            hearts.forEachIndexed { index, (x, y, color) ->
                val p = ((progress * 1.25f) - index * 0.09f).coerceIn(0f, 1f)
                if (p <= 0f || p >= 1f) return@forEachIndexed
                val alpha = (1f - p).coerceIn(0f, 1f)
                val drift = (sin(p * PI * 2 + index * 1.2) * 12.0).toFloat()
                val scale = 0.62f + 0.42f * sin(p * PI).toFloat()
                drawPath(
                    path = heartPath(x + drift, y - p * 92f, 14f * scale),
                    color = color.copy(alpha = 0.9f * alpha),
                )
            }
        }

        MascotReaction.BellyPoke -> {
            drawCircle(
                color = PrismViolet.copy(alpha = 0.34f * fade),
                radius = 46f + progress * 86f,
                center = Offset(256f, 346f),
                style = Stroke(width = 2f + 4f * fade),
            )
            for (i in 0 until 6) {
                val p = ((progress * 1.35f) - i * 0.06f).coerceIn(0f, 1f)
                if (p <= 0f || p >= 1f) continue
                val angle = -PI * 0.92 + i * (PI * 1.84 / 5.0)
                val distance = 40f + p * 112f
                val x = 256f + (cos(angle) * distance).toFloat()
                val y = 346f + (sin(angle) * distance * 0.85).toFloat() - p * 26f
                val alpha = (1f - p).coerceIn(0f, 1f)
                val size = 10f + 10f * (1f - p)
                val color = when (i % 3) {
                    0 -> PrismWarm
                    1 -> PrismViolet
                    else -> PrismAzure
                }
                drawPath(
                    path = starPath(x, y, size, size * 0.32f),
                    color = color.copy(alpha = 0.95f * alpha),
                )
            }
        }

        MascotReaction.Wave -> {
            for (i in 0 until 3) {
                val p = ((progress * 1.4f) - i * 0.1f).coerceIn(0f, 1f)
                if (p <= 0f || p >= 1f) continue
                val alpha = (1f - p).coerceIn(0f, 1f)
                val radius = 30f + p * 48f
                drawArc(
                    color = PrismAzure.copy(alpha = 0.85f * alpha),
                    startAngle = -74f,
                    sweepAngle = 58f,
                    useCenter = false,
                    topLeft = Offset(386f - radius * 0.35f, 222f - radius * 0.5f),
                    size = Size(radius * 1.3f, radius * 1.3f),
                    style = Stroke(width = 2f + 5f * (1f - p), cap = StrokeCap.Round),
                )
            }
            repeat(3) { index ->
                val p = ((progress * 1.3f) - index * 0.08f).coerceIn(0f, 1f)
                if (p <= 0f || p >= 1f) return@repeat
                val alpha = (1f - p).coerceIn(0f, 1f)
                val x = 404f + p * 34f - index * 8f
                val y = 246f - p * 74f - index * 14f
                drawPath(
                    path = starPath(x, y, 9f * (1f - p * 0.4f), 3f),
                    color = PrismWarm.copy(alpha = 0.9f * alpha),
                )
            }
        }
    }
}

private fun heartPath(cx: Float, cy: Float, size: Float): Path = Path().apply {
    moveTo(cx, cy + size * 0.9f)
    cubicTo(cx - size * 1.4f, cy - size * 0.1f, cx - size * 0.85f, cy - size * 1.1f, cx, cy - size * 0.35f)
    cubicTo(cx + size * 0.85f, cy - size * 1.1f, cx + size * 1.4f, cy - size * 0.1f, cx, cy + size * 0.9f)
    close()
}

/** 主视觉周围漂浮的三个小工具卡：地球、对话与四芒星，延续启动动画的「魔盒里装着工具」 */
private fun DrawScope.drawFloatingGlyphs() {
    drawGlyphCard(x = 72f, y = 138f, size = 62f, rotation = -12f, alpha = 0.92f) { left, top, side ->
        val cx = left + side / 2f
        val cy = top + side / 2f
        drawCircle(color = Color(0xFF4A4762), radius = 13f, center = Offset(cx, cy), style = Stroke(width = 3.6f))
        drawOval(
            color = Color(0xFF4A4762),
            topLeft = Offset(cx - 6f, cy - 13f),
            size = Size(12f, 26f),
            style = Stroke(width = 2.8f),
        )
        drawLine(color = Color(0xFF4A4762), start = Offset(cx - 13f, cy), end = Offset(cx + 13f, cy), strokeWidth = 2.8f)
    }
    drawGlyphCard(x = 391f, y = 262f, size = 60f, rotation = 10f, alpha = 0.92f, accent = PrismAzure) { left, top, side ->
        val cx = left + side / 2f
        val cy = top + side / 2f
        val bubble = Path().apply {
            moveTo(cx - 14f, cy - 8f)
            lineTo(cx + 14f, cy - 8f)
            quadraticBezierTo(cx + 18f, cy - 8f, cx + 18f, cy - 4f)
            lineTo(cx + 18f, cy + 9f)
            quadraticBezierTo(cx + 18f, cy + 13f, cx + 14f, cy + 13f)
            lineTo(cx - 1f, cy + 13f)
            lineTo(cx - 10f, cy + 21f)
            lineTo(cx - 8f, cy + 13f)
            lineTo(cx - 14f, cy + 13f)
            quadraticBezierTo(cx - 18f, cy + 13f, cx - 18f, cy + 9f)
            lineTo(cx - 18f, cy - 4f)
            quadraticBezierTo(cx - 18f, cy - 8f, cx - 14f, cy - 8f)
            close()
        }
        drawPath(
            path = bubble,
            color = Color(0xFF4A4762),
            style = Stroke(width = 3.4f, join = StrokeJoin.Round),
        )
    }
    drawGlyphCard(x = 68f, y = 316f, size = 56f, rotation = 8f, alpha = 0.88f) { left, top, side ->
        val cx = left + side / 2f
        val cy = top + side / 2f
        drawPath(
            path = starPath(cx, cy, 20f, 7f),
            color = PrismViolet,
            style = Stroke(width = 3.2f, join = StrokeJoin.Round),
        )
    }
}

private fun DrawScope.drawGlyphCard(
    x: Float,
    y: Float,
    size: Float,
    rotation: Float,
    alpha: Float,
    accent: Color = PrismViolet,
    glyph: DrawScope.(left: Float, top: Float, side: Float) -> Unit,
) {
    rotate(degrees = rotation, pivot = Offset(x + size / 2f, y + size / 2f)) {
        drawRoundRect(
            color = Color.White.copy(alpha = alpha),
            topLeft = Offset(x, y),
            size = Size(size, size),
            cornerRadius = CornerRadius(size * 0.32f, size * 0.32f),
        )
        drawRoundRect(
            color = accent.copy(alpha = 0.42f),
            topLeft = Offset(x, y),
            size = Size(size, size),
            cornerRadius = CornerRadius(size * 0.32f, size * 0.32f),
            style = Stroke(width = 3f),
        )
        glyph(x, y, size)
    }
}

private fun DrawScope.drawSparkle(cx: Float, cy: Float, radius: Float, color: Color) {
    drawCircle(color = color.copy(alpha = 0.16f), radius = radius * 1.8f, center = Offset(cx, cy))
    drawPath(path = starPath(cx, cy, radius, radius * 0.32f), color = color)
}

private fun radialAura(color: Color, alpha: Float): Brush = Brush.radialGradient(
    colors = listOf(color.copy(alpha = alpha), color.copy(alpha = 0f)),
)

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