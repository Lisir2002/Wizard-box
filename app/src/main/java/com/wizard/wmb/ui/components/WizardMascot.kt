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
import androidx.compose.ui.graphics.drawscope.clipPath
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
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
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

/** 当前表情：平静、被摸头的笑眼、被戳星徽的亮眼、挥手时的俏皮眨眼 */
private enum class MascotExpression { Calm, Pat, Poke, Wave }

private val InkTop = Color(0xFF454773)
private val InkMid = Color(0xFF2B2C4E)
private val InkBottom = Color(0xFF1B1C32)
private val ArmTop = Color(0xFF3E4068)
private val ArmMid = Color(0xFF33355A)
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
    showFloatingGlyphs: Boolean = true,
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
    val reacting = activeReaction != null && burstValue < 1f
    val bounce = if (activeReaction != null) sin(burstValue * PI).toFloat().coerceAtLeast(0f) else 0f
    // 包络 0→1→0 控制动作的进入与收回；beat 提供连续互动时的细碎摆动
    val reactionEnv = if (reacting) bounce else 0f
    val beat = if (reacting) sin(burstValue * PI * 3f).toFloat() else 0f
    val expression = when {
        !reacting -> MascotExpression.Calm
        activeReaction == MascotReaction.HeadPat -> MascotExpression.Pat
        activeReaction == MascotReaction.BellyPoke -> MascotExpression.Poke
        else -> MascotExpression.Wave
    }
    val breath = sin(idle).toFloat()
    // 手指没按着时，目光极轻微地左右游移，像在观察周围
    val gazeX = lookX + if (abs(lookX) < 0.05f) (sin(idle * 0.8) * 0.10).toFloat() else 0f
    val gazeY = lookY + if (abs(lookY) < 0.05f) (cos(idle * 0.65) * 0.06).toFloat() else 0f
    // 跟着指尖微微歪头；不同互动配合不同的身体重心与挤压方向
    val tilt = lookX * 2.4f +
        if (reacting) (sin(burstValue * PI * 2) * 3.2).toFloat() else 0f +
        if (reacting && activeReaction == MascotReaction.Wave) -(reactionEnv * 3.4f) else 0f
    val pokeSquash = if (reacting && activeReaction == MascotReaction.BellyPoke) reactionEnv else 0f
    val patSquash = if (reacting && activeReaction == MascotReaction.HeadPat) reactionEnv else 0f
    val scaleX = 1f + bounce * 0.050f - breath * 0.006f - pokeSquash * 0.032f + patSquash * 0.022f
    val scaleY = 1f - bounce * 0.060f + breath * 0.012f - pokeSquash * 0.034f + patSquash * 0.020f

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
                        expression = expression,
                        gazeX = gazeX,
                        gazeY = gazeY,
                        lookX = lookX,
                        idle = idle,
                        bounce = bounce,
                        burst = burstValue,
                        reaction = activeReaction,
                        reactionEnv = reactionEnv,
                        beat = beat,
                        showGlyphs = showFloatingGlyphs,
                    )

                    MascotPose.Peek -> drawPeekMascot(
                        dark = dark,
                        eyeOpen = eyeOpen,
                        aura = power,
                        expression = expression,
                        gazeX = gazeX,
                        gazeY = gazeY,
                        lookX = lookX,
                        idle = idle,
                        bounce = bounce,
                        burst = burstValue,
                        reaction = activeReaction,
                        reactionEnv = reactionEnv,
                        beat = beat,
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
    expression: MascotExpression,
    gazeX: Float,
    gazeY: Float,
    lookX: Float,
    idle: Float,
    bounce: Float,
    burst: Float,
    reaction: MascotReaction?,
    reactionEnv: Float,
    beat: Float,
    showGlyphs: Boolean,
) {
    val reacting = reaction != null && burst < 1f
    val breath = sin(idle).toFloat()

    // 地面投影与身后的棱彩光晕
    drawOval(
        color = Color(0xFF12121F).copy(alpha = if (dark) 0.30f else 0.16f),
        topLeft = Offset(138f, 446f),
        size = Size(236f, 28f),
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

    if (showGlyphs) drawFloatingGlyphs()

    // ---------- 四肢：短腿带脚掌与轻微重心变化 ----------
    val waveKick = if (reacting && reaction == MascotReaction.Wave) reactionEnv else 0f
    val pokeKick = if (reacting && reaction == MascotReaction.BellyPoke) reactionEnv else 0f
    val patTilt = if (reacting && reaction == MascotReaction.HeadPat) beat * reactionEnv else 0f
    val legLift = bounce * 3f
    drawMascotLeg(
        hip = Offset(204f, 374f),
        ankle = Offset(194f, 416f - legLift),
        toe = Offset(156f, 434f - legLift),
        kickDeg = waveKick * 8f + patTilt * 2.5f,
        isLeft = true,
        lift = waveKick * 2f,
    )
    drawMascotLeg(
        hip = Offset(308f, 374f),
        ankle = Offset(318f, 416f - legLift),
        toe = Offset(356f, 434f - legLift),
        kickDeg = -pokeKick * 16f - patTilt * 2.5f,
        isLeft = false,
        lift = pokeKick * 6f,
    )

    // ---------- 盒盖翘角化作的两只耳朵：随呼吸张开，被摸头时轻颤 ----------
    val earSwing = bounce * 6f + patTilt * 10f + (if (reacting && reaction == MascotReaction.Wave) reactionEnv * 3f else 0f)
    rotate(degrees = -earSwing + breath * 1.8f, pivot = Offset(196f, 174f)) {
        drawPath(LeftEarPath, brush = Brush.linearGradient(listOf(EarTop, EarBottom), start = Offset(140f, 96f), end = Offset(240f, 190f)))
        drawPath(LeftInnerEarPath, brush = Brush.linearGradient(listOf(InnerVioletDeep, InnerViolet), start = Offset(160f, 160f), end = Offset(228f, 110f)))
    }
    rotate(degrees = earSwing - breath * 1.8f, pivot = Offset(316f, 174f)) {
        drawPath(RightEarPath, brush = Brush.linearGradient(listOf(EarTop, EarBottom), start = Offset(372f, 96f), end = Offset(272f, 190f)))
        drawPath(RightInnerEarPath, brush = Brush.linearGradient(listOf(InnerAzureDeep, InnerAzure), start = Offset(352f, 160f), end = Offset(284f, 110f)))
    }

    // ---------- 四芒星天线：跟随视线与互动摆动 ----------
    val pokeBoost = if (reacting && reaction == MascotReaction.BellyPoke) reactionEnv else 0f
    val starSway = sin(idle).toFloat() * 3.5f - lookX * 4.5f + beat * 5f * reactionEnv
    val antennaScale = 1f + bounce * 0.10f + pokeBoost * 0.22f
    val antennaCenter = Offset(266f + starSway, 101f)
    drawCircle(
        brush = radialAura(color = PrismWarm, alpha = 0.50f + pokeBoost * 0.25f),
        radius = 48f * antennaScale,
        center = antennaCenter,
    )
    drawPath(
        path = Path().apply {
            moveTo(256f, 164f)
            cubicTo(256f, 146f, 260f, 128f, 265f + starSway, 114f)
        },
        color = Color(0xFFE4DFFF),
        style = Stroke(width = 6.5f, cap = StrokeCap.Round),
    )
    withTransform({
        scale(antennaScale, antennaScale, pivot = antennaCenter)
        rotate(sin(idle).toFloat() * 4f + beat * 4f * reactionEnv, pivot = antennaCenter)
    }) {
        drawPath(
            path = starPath(antennaCenter.x, antennaCenter.y, 33f, 12.2f),
            brush = Brush.linearGradient(
                listOf(WarmLight, PrismWarm, StarTip),
                start = Offset(240f + starSway, 72f),
                end = Offset(300f + starSway, 132f),
            ),
        )
        drawPath(
            path = starPath(antennaCenter.x - 3f, antennaCenter.y - 5f, 15f, 5.4f),
            color = Color(0xFFFFF4D6).copy(alpha = 0.85f),
        )
    }

    // ---------- 躯干：下腹更饱满的圆角盒身，带区隔明暗与腹部软垫 ----------
    drawPath(
        path = TorsoPath,
        brush = Brush.verticalGradient(listOf(InkTop, InkMid, InkBottom), startY = 154f, endY = 390f),
    )
    clipPath(TorsoPath) {
        // 左上受光与右侧冷光，给盒身一点体积
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color.White.copy(alpha = 0.09f), Color.Transparent),
                center = Offset(206f, 204f),
                radius = 116f,
            ),
            radius = 116f,
            center = Offset(206f, 204f),
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(PrismAzure.copy(alpha = 0.12f), Color.Transparent),
                center = Offset(334f, 382f),
                radius = 128f,
            ),
            radius = 128f,
            center = Offset(334f, 382f),
        )
        // 下腹软垫：承托心口星徽，也让躯干不再是一整块平面
        drawOval(color = Color.White.copy(alpha = 0.045f), topLeft = Offset(184f, 314f), size = Size(144f, 78f))
        drawOval(
            color = Color.White.copy(alpha = 0.085f),
            topLeft = Offset(184f, 314f),
            size = Size(144f, 78f),
            style = Stroke(width = 2f),
        )
        // 底部环境遮蔽
        drawOval(color = InkDeep.copy(alpha = 0.26f), topLeft = Offset(164f, 374f), size = Size(184f, 28f))
    }
    drawPath(
        path = TorsoPath,
        brush = Brush.linearGradient(
            colors = listOf(
                InnerViolet.copy(alpha = 0.58f),
                Color(0xFF8D8FBE).copy(alpha = 0.14f),
                PrismAzure.copy(alpha = 0.58f),
            ),
            start = Offset(152f, 154f),
            end = Offset(362f, 390f),
        ),
        style = Stroke(width = 5f),
    )
    drawPath(
        path = Path().apply {
            moveTo(178f, 188f)
            cubicTo(182f, 222f, 180f, 276f, 186f, 322f)
        },
        color = Color(0xFFD9D1FF).copy(alpha = 0.20f),
        style = Stroke(width = 6f, cap = StrokeCap.Round),
    )

    // ---------- 心口星徽 ----------
    val chest = Offset(256f, 346f)
    val chestScale = 1f + bounce * 0.07f + pokeBoost * 0.24f
    drawCircle(
        brush = radialAura(color = PrismWarm, alpha = 0.50f + pokeBoost * 0.35f),
        radius = 34f * chestScale,
        center = chest,
    )
    withTransform({ scale(chestScale, chestScale, pivot = chest) }) {
        drawPath(
            path = starPath(256f, 346f, 26f, 9f),
            brush = Brush.linearGradient(
                listOf(Color(0xFFFFE0A6), Color(0xFFB4A0FF), Color(0xFF7FD2FF)),
                start = Offset(238f, 326f),
                end = Offset(274f, 366f),
            ),
        )
        drawPath(path = starPath(256f, 346f, 10f, 3.2f), color = Color.White.copy(alpha = 0.55f))
    }

    // ---------- 表情 ----------
    drawMascotFace(
        eyeOpen = eyeOpen,
        eyeY = 264f,
        leftEyeX = 207f,
        rightEyeX = 305f,
        expression = expression,
        gazeX = gazeX,
        gazeY = gazeY,
    )
    val cheekAlpha = when (expression) {
        MascotExpression.Pat -> 0.58f
        MascotExpression.Poke -> 0.50f
        MascotExpression.Wave -> 0.48f
        MascotExpression.Calm -> 0.42f
    }
    drawOval(color = CheekPink.copy(alpha = cheekAlpha), topLeft = Offset(151f, 293f), size = Size(42f, 22f))
    drawOval(color = CheekPink.copy(alpha = cheekAlpha), topLeft = Offset(319f, 293f), size = Size(42f, 22f))
    drawCircle(color = Color.White.copy(alpha = 0.35f), radius = 3.5f, center = Offset(168f, 300f))
    drawCircle(color = Color.White.copy(alpha = 0.35f), radius = 3.5f, center = Offset(336f, 300f))

    // ---------- 双臂：两段式 IK 关节，随呼吸、视线与互动自然换姿 ----------
    val shoulderL = Offset(166f, 318f + breath * 1.2f)
    val shoulderR = Offset(346f, 318f + breath * 1.2f)
    val restLeft = Offset(142f + sin(idle * 0.9f) * 2.2f, 370f + breath * 2.4f + cos(idle * 0.7f) * 1.5f)
    val restRight = Offset(410f + sin(idle * 1.12f) * 7f, 250f + sin(idle * 1.12f + 0.7f) * 6f)
    val w = if (reacting) smoothStep(reactionEnv) else 0f
    var leftTarget = restLeft
    var rightTarget = restRight
    var leftRoll = sin(idle * 1.1f) * 4f
    var rightRoll = sin(idle * 1.12f - 0.4f) * 12f
    var leftScale = 0.92f
    var rightScale = 0.92f
    when (if (reacting) reaction else null) {
        MascotReaction.HeadPat -> {
            leftTarget = mixOffset(restLeft, Offset(180f, 294f + beat * 4f), w)
            rightTarget = mixOffset(restRight, Offset(332f, 294f - beat * 4f), w)
            leftRoll = mixFloat(leftRoll, -22f + beat * 8f, w)
            rightRoll = mixFloat(rightRoll, 22f - beat * 8f, w)
            leftScale = mixFloat(0.92f, 0.88f, w)
            rightScale = mixFloat(0.92f, 0.88f, w)
        }
        MascotReaction.BellyPoke -> {
            leftTarget = mixOffset(restLeft, Offset(198f, 360f + beat * 2f), w)
            rightTarget = mixOffset(restRight, Offset(314f, 358f - beat * 2f), w)
            leftRoll = mixFloat(leftRoll, -6f, w)
            rightRoll = mixFloat(rightRoll, 6f, w)
            leftScale = mixFloat(0.92f, 0.86f, w)
            rightScale = mixFloat(0.92f, 0.86f, w)
        }
        MascotReaction.Wave -> {
            rightTarget = mixOffset(restRight, Offset(418f + sin(burst * PI * 6f).toFloat() * 16f, 246f + beat * 7f), w)
            leftTarget = mixOffset(restLeft, Offset(130f, 362f), w)
            rightRoll = mixFloat(rightRoll, sin(burst * PI * 6f).toFloat() * 20f, w)
            rightScale = mixFloat(0.92f, 0.98f, w)
        }
        null -> Unit
    }
    drawMascotArm(
        shoulder = shoulderL,
        target = leftTarget,
        accent = InnerViolet,
        handRoll = leftRoll,
        handScale = leftScale,
        thumbSide = 1f,
        upper = 46f,
        fore = 44f,
        upperWidth = 37f,
        foreWidth = 30f,
    )
    drawMascotArm(
        shoulder = shoulderR,
        target = rightTarget,
        accent = InnerAzure,
        handRoll = rightRoll,
        handScale = rightScale,
        thumbSide = -1f,
        upper = 46f,
        fore = 44f,
        upperWidth = 37f,
        foreWidth = 30f,
    )
}

private fun DrawScope.drawPeekMascot(
    dark: Boolean,
    eyeOpen: Float,
    aura: Float,
    expression: MascotExpression,
    gazeX: Float,
    gazeY: Float,
    lookX: Float,
    idle: Float,
    bounce: Float,
    burst: Float,
    reaction: MascotReaction?,
    reactionEnv: Float,
    beat: Float,
) {
    val reacting = reaction != null && burst < 1f
    val breath = sin(idle).toFloat()

    drawOval(
        color = Color(0xFF12121F).copy(alpha = if (dark) 0.34f else 0.18f),
        topLeft = Offset(106f, 432f),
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

    // 向后掀开的盒盖，会跟着互动轻轻晃动
    val lidWobble = sin(idle) * 1.2f + (if (reacting) beat * reactionEnv * 4.5f else 0f)
    rotate(degrees = -24f + lidWobble, pivot = Offset(150f, 258f)) {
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
    val earSwing = bounce * 5f + (if (reacting && reaction == MascotReaction.HeadPat) beat * 10f * reactionEnv else 0f)
    rotate(degrees = -earSwing + breath * 1.4f, pivot = Offset(216f, 206f)) {
        drawPath(PeekLeftEarPath, brush = Brush.linearGradient(listOf(EarTop, EarBottom), start = Offset(160f, 144f), end = Offset(250f, 226f)))
        drawPath(PeekLeftInnerEarPath, brush = Brush.linearGradient(listOf(InnerVioletDeep, InnerViolet), start = Offset(176f, 202f), end = Offset(234f, 156f)))
    }
    rotate(degrees = earSwing - breath * 1.4f, pivot = Offset(296f, 206f)) {
        drawPath(PeekRightEarPath, brush = Brush.linearGradient(listOf(EarTop, EarBottom), start = Offset(352f, 144f), end = Offset(262f, 226f)))
        drawPath(PeekRightInnerEarPath, brush = Brush.linearGradient(listOf(InnerAzureDeep, InnerAzure), start = Offset(336f, 202f), end = Offset(278f, 156f)))
    }

    val pokeBoost = if (reacting && reaction == MascotReaction.BellyPoke) reactionEnv else 0f
    val starSway = sin(idle).toFloat() * 3f - lookX * 4f + beat * 4f * reactionEnv
    val antennaCenter = Offset(258f + starSway, 122f)
    drawCircle(brush = radialAura(color = PrismWarm, alpha = 0.50f + pokeBoost * 0.2f), radius = 38f, center = antennaCenter)
    drawPath(
        path = Path().apply {
            moveTo(252f, 190f)
            cubicTo(252f, 174f, 254f, 160f, 257f + starSway, 146f)
        },
        color = Color(0xFFE4DFFF),
        style = Stroke(width = 6f, cap = StrokeCap.Round),
    )
    withTransform({
        scale(1f + bounce * 0.08f + pokeBoost * 0.15f, 1f + bounce * 0.08f + pokeBoost * 0.15f, pivot = antennaCenter)
        rotate(sin(idle).toFloat() * 4f + beat * 4f * reactionEnv, pivot = antennaCenter)
    }) {
        drawPath(
            path = starPath(antennaCenter.x, antennaCenter.y, 27f, 10f),
            brush = Brush.linearGradient(listOf(WarmLight, PrismWarm, StarTip), start = Offset(232f, 96f), end = Offset(288f, 150f)),
        )
    }

    // 盒形头部（探出盒口的上半身）
    drawRoundRect(
        brush = Brush.verticalGradient(listOf(InkTop, InkMid, InkBottom), startY = 188f, endY = 364f),
        topLeft = Offset(158f, 188f),
        size = Size(196f, 176f),
        cornerRadius = CornerRadius(60f, 60f),
    )
    drawOval(color = Color.White.copy(alpha = 0.065f), topLeft = Offset(180f, 204f), size = Size(96f, 38f))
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
        expression = expression,
        gazeX = gazeX,
        gazeY = gazeY,
    )
    val cheekAlpha = when (expression) {
        MascotExpression.Pat -> 0.56f
        MascotExpression.Poke -> 0.48f
        MascotExpression.Wave -> 0.46f
        MascotExpression.Calm -> 0.40f
    }
    drawOval(color = CheekPink.copy(alpha = cheekAlpha), topLeft = Offset(160f, 294f), size = Size(40f, 20f))
    drawOval(color = CheekPink.copy(alpha = cheekAlpha), topLeft = Offset(312f, 294f), size = Size(40f, 20f))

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
    val starCenter = Offset(256f, 386f)
    val starScale = 1f + pokeBoost * 0.22f + bounce * 0.06f
    drawCircle(
        brush = radialAura(color = PrismWarm, alpha = 0.45f + pokeBoost * 0.3f),
        radius = 30f * starScale,
        center = starCenter,
    )
    withTransform({ scale(starScale, starScale, pivot = starCenter) }) {
        drawPath(
            path = starPath(256f, 386f, 22f, 7.6f),
            brush = Brush.linearGradient(
                listOf(Color(0xFFFFE0A6), Color(0xFFB4A0FF), Color(0xFF7FD2FF)),
                start = Offset(238f, 368f),
                end = Offset(274f, 404f),
            ),
        )
        drawPath(path = starPath(256f, 386f, 8.5f, 2.8f), color = Color.White.copy(alpha = 0.5f))
    }

    // 趴在盒沿上的双臂：手肘外撑、手掌搭沿；挥手时右手抬起，戳星徽时双手按到星徽两侧
    val shoulderL = Offset(160f, 342f + breath * 1.0f)
    val shoulderR = Offset(352f, 342f + breath * 1.0f)
    val tapL = maxOf(0f, sin(idle * 1.9f).toFloat()) * 3.5f
    val tapR = maxOf(0f, sin(idle * 1.9f + PI.toFloat()).toFloat()) * 3.5f
    val restLeft = Offset(186f, 304f - tapL)
    val restRight = Offset(326f, 304f - tapR)
    val w = if (reacting) smoothStep(reactionEnv) else 0f
    var leftTarget = restLeft
    var rightTarget = restRight
    var leftRoll = sin(idle * 1.6f).toFloat() * 5f
    var rightRoll = sin(idle * 1.6f + 0.6f).toFloat() * 5f
    var leftScale = 0.82f
    var rightScale = 0.82f
    when (if (reacting) reaction else null) {
        MascotReaction.HeadPat -> {
            leftTarget = mixOffset(restLeft, Offset(190f, 286f + beat * 4f), w)
            rightTarget = mixOffset(restRight, Offset(322f, 286f - beat * 4f), w)
            leftRoll = mixFloat(leftRoll, -18f + beat * 7f, w)
            rightRoll = mixFloat(rightRoll, 18f - beat * 7f, w)
            leftScale = mixFloat(0.82f, 0.82f, w)
            rightScale = mixFloat(0.82f, 0.82f, w)
        }
        MascotReaction.BellyPoke -> {
            leftTarget = mixOffset(restLeft, Offset(228f, 374f + beat * 2f), w)
            rightTarget = mixOffset(restRight, Offset(284f, 374f - beat * 2f), w)
            leftRoll = mixFloat(leftRoll, 24f, w)
            rightRoll = mixFloat(rightRoll, -24f, w)
            leftScale = mixFloat(0.82f, 0.86f, w)
            rightScale = mixFloat(0.82f, 0.86f, w)
        }
        MascotReaction.Wave -> {
            rightTarget = mixOffset(restRight, Offset(400f + sin(burst * PI * 6f).toFloat() * 14f, 274f + beat * 6f), w)
            rightRoll = mixFloat(rightRoll, sin(burst * PI * 6f).toFloat() * 20f, w)
            rightScale = mixFloat(0.82f, 0.94f, w)
        }
        null -> Unit
    }
    drawMascotArm(
        shoulder = shoulderL,
        target = leftTarget,
        accent = InnerViolet,
        handRoll = leftRoll,
        handScale = leftScale,
        thumbSide = 1f,
        upper = 32f,
        fore = 30f,
        upperWidth = 28f,
        foreWidth = 24f,
        shoulderShadow = true,
    )
    drawMascotArm(
        shoulder = shoulderR,
        target = rightTarget,
        accent = InnerAzure,
        handRoll = rightRoll,
        handScale = rightScale,
        thumbSide = -1f,
        upper = 32f,
        fore = 30f,
        upperWidth = 28f,
        foreWidth = 24f,
        shoulderShadow = true,
    )
}

/** 眼睛与嘴：平静是渐变虹膜 + ω 形嘴；摸头眯眼笑、戳星徽亮星眼、挥手俏皮眨眼 */
private fun DrawScope.drawMascotFace(
    eyeOpen: Float,
    eyeY: Float,
    leftEyeX: Float,
    rightEyeX: Float,
    irisScale: Float = 1f,
    expression: MascotExpression = MascotExpression.Calm,
    gazeX: Float = 0f,
    gazeY: Float = 0f,
) {
    val centerX = (leftEyeX + rightEyeX) / 2f
    if (expression == MascotExpression.Pat) {
        listOf(leftEyeX, rightEyeX).forEach { cx ->
            val arc = Path().apply {
                moveTo(cx - 17f, eyeY + 5f)
                quadraticBezierTo(cx, eyeY - 18f, cx + 17f, eyeY + 5f)
            }
            drawPath(
                path = arc,
                color = EyeWhite,
                style = Stroke(width = 6.5f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
        drawHappyMouth(centerX, eyeY + 32f, 20f, 25f)
        return
    }

    if (expression == MascotExpression.Poke) {
        val scale = irisScale * 1.08f
        listOf(leftEyeX, rightEyeX).forEach { cx ->
            drawRoundRect(
                color = EyeWhite,
                topLeft = Offset(cx - 20f, eyeY - 27f),
                size = Size(40f, 54f),
                cornerRadius = CornerRadius(20f, 20f),
            )
            val irisX = cx + gazeX * 6.5f
            val irisY = eyeY + 2f + gazeY * 4.5f
            drawCircle(
                brush = Brush.verticalGradient(
                    colors = listOf(Color(0xFF5B67D8), Color(0xFF8D7BF2), Color(0xFF7FD2FF)),
                    startY = irisY - 14f * scale,
                    endY = irisY + 14f * scale,
                ),
                radius = 14f * scale,
                center = Offset(irisX, irisY),
            )
            drawCircle(color = Color(0xFF191A2E), radius = 6.4f * scale, center = Offset(irisX, irisY + 2f))
            drawCircle(color = Color.White, radius = 5.4f * scale, center = Offset(irisX - 4.8f, irisY - 5.8f))
            drawCircle(color = Color.White.copy(alpha = 0.88f), radius = 2.4f * scale, center = Offset(irisX + 4.6f, irisY + 6.4f))
            drawPath(
                path = starPath(irisX - 4.6f, irisY - 5.4f, 6.2f, 2.1f),
                color = Color.White.copy(alpha = 0.95f),
            )
        }
        // 受惊又惊喜的小圆嘴
        drawOval(color = EyeWhite.copy(alpha = 0.96f), topLeft = Offset(centerX - 9f, eyeY + 32f), size = Size(18f, 22f))
        drawOval(color = InkMid.copy(alpha = 0.85f), topLeft = Offset(centerX - 4.5f, eyeY + 39f), size = Size(9f, 11f))
        drawOval(color = CheekPink.copy(alpha = 0.5f), topLeft = Offset(centerX - 4f, eyeY + 45f), size = Size(8f, 5f))
        return
    }

    val winkRight = expression == MascotExpression.Wave
    val blinkClosed = eyeOpen < 0.2f
    listOf(leftEyeX to false, rightEyeX to true).forEach { (cx, isRight) ->
        if (winkRight && isRight) {
            val arc = Path().apply {
                moveTo(cx - 17f, eyeY + 4f)
                quadraticBezierTo(cx, eyeY - 16f, cx + 17f, eyeY + 4f)
            }
            drawPath(
                path = arc,
                color = EyeWhite,
                style = Stroke(width = 6.5f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            return@forEach
        }
        if (blinkClosed) {
            val lid = Path().apply {
                moveTo(cx - 15f, eyeY)
                quadraticBezierTo(cx, eyeY + 9f, cx + 15f, eyeY)
            }
            drawPath(
                path = lid,
                color = EyeWhite,
                style = Stroke(width = 6f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            return@forEach
        }
        val eyeH = 52f * eyeOpen.coerceAtLeast(0.22f)
        drawRoundRect(
            color = EyeWhite,
            topLeft = Offset(cx - 19f, eyeY - eyeH / 2f),
            size = Size(38f, eyeH),
            cornerRadius = CornerRadius(19f, 19f),
        )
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

    if (winkRight) {
        drawHappyMouth(centerX, eyeY + 32f, 19f, 24f)
        return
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

/** 开心张嘴：白色口腔 + 粉色舌头 */
private fun DrawScope.drawHappyMouth(centerX: Float, topY: Float, halfWidth: Float, depth: Float) {
    val mouth = Path().apply {
        moveTo(centerX - halfWidth, topY)
        quadraticBezierTo(centerX, topY + depth * 1.08f, centerX + halfWidth, topY)
        close()
    }
    drawPath(mouth, color = EyeWhite.copy(alpha = 0.96f))
    drawOval(
        color = CheekPink.copy(alpha = 0.55f),
        topLeft = Offset(centerX - halfWidth * 0.42f, topY + depth * 0.42f),
        size = Size(halfWidth * 0.84f, depth * 0.42f),
    )
}

// ---------- 造型基础：静态路径只构建一次，逐帧复用 ----------

private val LeftEarPath = Path().apply {
    moveTo(180f, 186f)
    cubicTo(160f, 154f, 136f, 116f, 151f, 100f)
    cubicTo(170f, 81f, 213f, 105f, 250f, 150f)
    close()
}
private val LeftInnerEarPath = Path().apply {
    moveTo(178f, 166f)
    cubicTo(168f, 144f, 156f, 123f, 162f, 114f)
    cubicTo(173f, 104f, 199f, 123f, 226f, 153f)
    close()
}
private val RightEarPath = Path().apply {
    moveTo(332f, 186f)
    cubicTo(352f, 154f, 376f, 116f, 361f, 100f)
    cubicTo(342f, 81f, 299f, 105f, 262f, 150f)
    close()
}
private val RightInnerEarPath = Path().apply {
    moveTo(334f, 166f)
    cubicTo(344f, 144f, 356f, 123f, 350f, 114f)
    cubicTo(339f, 104f, 313f, 123f, 286f, 153f)
    close()
}
private val PeekLeftEarPath = Path().apply {
    moveTo(192f, 224f)
    cubicTo(176f, 196f, 154f, 162f, 168f, 148f)
    cubicTo(186f, 132f, 224f, 154f, 254f, 192f)
    close()
}
private val PeekLeftInnerEarPath = Path().apply {
    moveTo(190f, 206f)
    cubicTo(182f, 186f, 172f, 168f, 177f, 160f)
    cubicTo(186f, 151f, 208f, 168f, 232f, 194f)
    close()
}
private val PeekRightEarPath = Path().apply {
    moveTo(320f, 224f)
    cubicTo(336f, 196f, 358f, 162f, 344f, 148f)
    cubicTo(326f, 132f, 288f, 154f, 258f, 192f)
    close()
}
private val PeekRightInnerEarPath = Path().apply {
    moveTo(322f, 206f)
    cubicTo(330f, 186f, 340f, 168f, 335f, 160f)
    cubicTo(326f, 151f, 304f, 168f, 280f, 194f)
    close()
}

/** 圆角盒身：上肩略收、下腹更圆，避免上下一样宽的呆板矩形 */
private val TorsoPath = Path().apply {
    val topL = 155f
    val topR = 357f
    val top = 154f
    val bottom = 390f
    val bottomL = 150f
    val bottomR = 362f
    val topRr = 62f
    val bottomRr = 74f
    moveTo(topL + topRr, top)
    lineTo(topR - topRr, top)
    cubicTo(topR - topRr * 0.42f, top, topR, top + topRr * 0.42f, topR, top + topRr)
    lineTo(bottomR, bottom - bottomRr)
    cubicTo(bottomR, bottom - bottomRr * 0.42f, bottomR - bottomRr * 0.42f, bottom, bottomR - bottomRr, bottom)
    lineTo(bottomL + bottomRr, bottom)
    cubicTo(bottomL + bottomRr * 0.42f, bottom, bottomL, bottom - bottomRr * 0.42f, bottomL, bottom - bottomRr)
    lineTo(topL, top + topRr)
    cubicTo(topL, top + topRr * 0.42f, topL + topRr * 0.42f, top, topL + topRr, top)
    close()
}

private fun DrawScope.drawMascotLeg(
    hip: Offset,
    ankle: Offset,
    toe: Offset,
    kickDeg: Float,
    isLeft: Boolean,
    lift: Float,
) {
    val rotatedAnkle = if (kickDeg != 0f) rotatePoint(ankle, hip, kickDeg) else ankle
    val rotatedToe = if (kickDeg != 0f) rotatePoint(toe, hip, kickDeg) else toe
    val a = Offset(rotatedAnkle.x, rotatedAnkle.y - lift)
    val t = Offset(rotatedToe.x, rotatedToe.y - lift)

    // 短腿：从胯部自然落下的圆润胶囊，与脚掌共用同一墨色渐变
    drawCapsule(hip, a, 54f, Color(0xFF3A3C64), Color(0xFF23243C))
    // 脚掌：向前伸出的圆头短靴
    drawCapsule(a, t, 36f, Color(0xFF3B3D66), Color(0xFF1D1E33))
    // 脚面柔和高光与贴地阴影
    val shine = mixOffset(a, t, 0.58f)
    drawOval(
        color = Color(0xFF5A5D86).copy(alpha = 0.38f),
        topLeft = Offset(shine.x - 11f, shine.y - 6f),
        size = Size(22f, 11f),
    )
    val toeX = if (isLeft) minOf(a.x, t.x) + 6f else maxOf(a.x, t.x) - 38f
    drawOval(
        color = InkDeep.copy(alpha = 0.24f),
        topLeft = Offset(toeX, t.y + 14f),
        size = Size(34f, 8f),
    )
}

private data class ArmSolution(val elbow: Offset, val wrist: Offset)

/** 两段式手臂解析 IK：在可达范围内把手腕送到目标点，肘部始终朝身体外侧弯曲 */
private fun solveArm(shoulder: Offset, target: Offset, upper: Float, fore: Float): ArmSolution {
    val dx = target.x - shoulder.x
    val dy = target.y - shoulder.y
    val raw = hypot(dx, dy).coerceAtLeast(0.001f)
    val dist = raw.coerceIn(abs(upper - fore) + 6f, upper + fore - 1.5f)
    val base = atan2(dy, dx)
    val cosAngle = ((upper * upper + dist * dist - fore * fore) / (2f * upper * dist)).coerceIn(-1f, 1f)
    val alpha = acos(cosAngle)
    fun elbowAt(a: Float) = Offset(
        shoulder.x + cos(a) * upper,
        shoulder.y + sin(a) * upper,
    )
    val e1 = elbowAt(base + alpha)
    val e2 = elbowAt(base - alpha)
    // 肘尖偏向身体外侧，避免手臂折进躯干或挡住脸
    val elbow = if (abs(e1.x - 256f) >= abs(e2.x - 256f)) e1 else e2
    val wrist = Offset(
        shoulder.x + dx / raw * dist,
        shoulder.y + dy / raw * dist,
    )
    return ArmSolution(elbow, wrist)
}

private fun DrawScope.drawMascotArm(
    shoulder: Offset,
    target: Offset,
    accent: Color,
    handRoll: Float,
    handScale: Float,
    thumbSide: Float,
    upper: Float = 46f,
    fore: Float = 44f,
    upperWidth: Float = 44f,
    foreWidth: Float = 37f,
    shoulderShadow: Boolean = true,
) {
    val arm = solveArm(shoulder, target, upper, fore)
    val dirDeg = atan2(arm.wrist.y - arm.elbow.y, arm.wrist.x - arm.elbow.x) * 180f / PI.toFloat()

    // 肩窝轻阴影：让手臂看起来是从躯干侧边自然长出，而不是贴片
    if (shoulderShadow) {
        drawCircle(
            color = InkDeep.copy(alpha = 0.14f),
            radius = upperWidth * 0.52f,
            center = Offset(shoulder.x + thumbSide * -3f, shoulder.y + 3.5f),
        )
    }
    // 上臂与肘部
    drawCapsule(shoulder, arm.elbow, upperWidth, ArmTop, ArmMid)
    // 前臂
    drawCapsule(arm.elbow, arm.wrist, foreWidth, ArmMid, ArmBottom)
    // 腕部袖环：区分手掌与前臂，也让动作方向更清晰
    val cuff = mixOffset(arm.elbow, arm.wrist, 0.80f)
    withTransform({
        translate(cuff.x, cuff.y)
        rotate(dirDeg - 90f, pivot = Offset.Zero)
    }) {
        drawRoundRect(
            color = accent.copy(alpha = 0.42f),
            topLeft = Offset(-foreWidth * 0.5f, -4.5f),
            size = Size(foreWidth, 9f),
            cornerRadius = CornerRadius(4.5f, 4.5f),
        )
    }
    // 手套形手掌
    drawMascotHand(arm.wrist, dirDeg, handScale, handRoll, thumbSide, accent)
}

private fun DrawScope.drawMascotHand(
    wrist: Offset,
    directionDeg: Float,
    scale: Float,
    rollDeg: Float,
    thumbSide: Float,
    accent: Color,
) {
    val s = scale
    withTransform({
        translate(wrist.x, wrist.y)
        rotate(directionDeg - 90f + rollDeg, pivot = Offset.Zero)
    }) {
        // 拇指先画在掌根侧后方，再从掌侧探出，形成连指手套的剪影
        val thumbCenter = Offset(thumbSide * 14f * s, 14f * s)
        withTransform({ rotate(degrees = thumbSide * -34f, pivot = thumbCenter) }) {
            drawOval(
                color = Color(0xFF33355A),
                topLeft = Offset(thumbCenter.x - 7.5f * s, thumbCenter.y - 12f * s),
                size = Size(15f * s, 25f * s),
            )
        }
        // 手掌：腕部收窄、指尖圆润的连指手套
        val palm = Path().apply {
            moveTo(-12f * s, -9f * s)
            cubicTo(-19f * s, -2f * s, -20f * s, 15f * s, -16.5f * s, 27f * s)
            cubicTo(-13f * s, 38f * s, 13f * s, 38f * s, 16.5f * s, 27f * s)
            cubicTo(20f * s, 15f * s, 19f * s, -2f * s, 12f * s, -9f * s)
            close()
        }
        drawPath(
            path = palm,
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF3F416A), ArmBottom),
                start = Offset(-14f * s, -6f * s),
                end = Offset(14f * s, 34f * s),
            ),
        )
        // 掌面受光与指尖柔光
        drawOval(
            color = Color.White.copy(alpha = 0.10f),
            topLeft = Offset(-10f * s, -2f * s),
            size = Size(12f * s, 22f * s),
        )
        drawOval(
            color = accent.copy(alpha = 0.38f),
            topLeft = Offset(-9f * s, 22f * s),
            size = Size(18f * s, 8f * s),
        )
        // 一条很浅的掌心弧线，让手套有正反面
        drawPath(
            path = Path().apply {
                moveTo(-7f * s, 14f * s)
                quadraticBezierTo(0f, 18f * s, 7f * s, 14f * s)
            },
            color = Color.White.copy(alpha = 0.14f),
            style = Stroke(width = 2.2f * s, cap = StrokeCap.Round),
        )
    }
}

/** 圆头胶囊：局部坐标 +Y 从 from 指向 to，笔刷沿肢体方向自然过渡 */
private fun DrawScope.drawCapsule(
    from: Offset,
    to: Offset,
    width: Float,
    startColor: Color,
    endColor: Color,
) {
    val dx = to.x - from.x
    val dy = to.y - from.y
    val len = hypot(dx, dy)
    if (len < 0.5f) {
        drawCircle(color = startColor, radius = width * 0.5f, center = from)
        return
    }
    val angle = atan2(dy, dx) * 180f / PI.toFloat()
    withTransform({
        translate(from.x, from.y)
        rotate(angle - 90f, pivot = Offset.Zero)
    }) {
        val r = width * 0.5f
        drawRoundRect(
            brush = Brush.verticalGradient(
                colors = listOf(startColor, endColor),
                startY = -r,
                endY = len + r,
            ),
            topLeft = Offset(-r, -r),
            size = Size(width, len + width),
            cornerRadius = CornerRadius(r, r),
        )
    }
}

private fun rotatePoint(point: Offset, pivot: Offset, degrees: Float): Offset {
    val rad = degrees * PI.toFloat() / 180f
    val dx = point.x - pivot.x
    val dy = point.y - pivot.y
    return Offset(
        pivot.x + dx * cos(rad) - dy * sin(rad),
        pivot.y + dx * sin(rad) + dy * cos(rad),
    )
}

private fun mixOffset(a: Offset, b: Offset, t: Float): Offset {
    val f = t.coerceIn(0f, 1f)
    return Offset(a.x + (b.x - a.x) * f, a.y + (b.y - a.y) * f)
}

private fun mixFloat(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)

private fun smoothStep(t: Float): Float {
    val x = t.coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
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