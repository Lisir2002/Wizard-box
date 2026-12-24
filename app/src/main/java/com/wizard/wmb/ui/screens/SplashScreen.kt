package com.wizard.wmb.ui.screens

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.ColorTokens
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.appFontFamily
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * 冷启动品牌动画：只负责「打开魔盒」的品牌仪式，不承载任何网络初始化。
 *
 * - 独立计时，自动播完或用户点按任意处 / 返回 / 跳过按钮立即结束；
 * - 主界面已经在背后完成组合，动画淡出即进入，不等待线路或会话校验；
 * - 首次启动展示品牌语并略长，之后冷启动保持同一母题，热恢复不重播。
 */
@Composable
fun SplashScreen(
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val t = LocalTokens.current
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    val firstLaunch = remember { !prefs.getBoolean(KEY_INTRO_SEEN, false) }
    val autoDuration = if (firstLaunch) FIRST_LAUNCH_MILLIS else COLD_START_MILLIS

    val clock = remember { Animatable(0f) }
    val exit = remember { Animatable(0f) }
    var exiting by remember { mutableStateOf(false) }
    val elapsedMs = clock.value * autoDuration

    LaunchedEffect(Unit) {
        clock.animateTo(1f, tween(autoDuration, easing = LinearEasing))
        if (!exiting) exiting = true
    }
    LaunchedEffect(exiting) {
        if (!exiting) return@LaunchedEffect
        exit.animateTo(1f, tween(EXIT_MILLIS, easing = FastOutSlowInEasing))
        runCatching { prefs.edit().putBoolean(KEY_INTRO_SEEN, true).apply() }
        onFinished()
    }

    val skip: () -> Unit = { if (!exiting) exiting = true }
    BackHandler(enabled = !exiting, onBack = skip)
    val interaction = remember { MutableInteractionSource() }
    val family = appFontFamily()

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = 1f - exit.value
                val scale = 1f - 0.025f * exit.value
                scaleX = scale
                scaleY = scale
            }
            .background(t.bgBase)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = !exiting,
                onClick = skip,
            ),
    ) {
        SplashBackdrop(elapsedMs = elapsedMs, tokens = t)

        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(modifier = Modifier.size(StageWidth, StageHeight)) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawMagicBoxScene(tokens = t, elapsedMs = elapsedMs)
                }
                FloatingGlyphs(elapsedMs = elapsedMs, tokens = t)
            }

            Spacer(modifier = Modifier.height(WizardSpace.xs))
            BrandWordmark(elapsedMs = elapsedMs, tokens = t, family = family)
            if (firstLaunch) {
                Spacer(modifier = Modifier.height(10.dp))
                BrandTagline(elapsedMs = elapsedMs, tokens = t, family = family)
            }
        }

        SkipButton(
            visible = elapsedMs > 320f && !exiting,
            tokens = t,
            onSkip = skip,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 24.dp, bottom = 26.dp),
        )
    }
}

@Composable
private fun SplashBackdrop(elapsedMs: Float, tokens: ColorTokens) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(tokens.bgBase)
        val appear = phase(elapsedMs, 0f, 1200f)
        val drift = sin(elapsedMs / 3800f)
        val strength = if (tokens.isDark) 1f else 0.48f
        val violet = Brush.radialGradient(
            colors = listOf(
                PrismViolet.copy(alpha = 0.16f * appear * strength),
                PrismViolet.copy(alpha = 0.05f * appear * strength),
                Color.Transparent,
            ),
            center = androidx.compose.ui.geometry.Offset(
                x = size.width * 0.16f + drift * size.width * 0.04f,
                y = size.height * 0.16f - drift * size.width * 0.02f,
            ),
            radius = size.width * 1.05f,
        )
        drawCircle(
            brush = violet,
            radius = size.width * 1.05f,
            center = androidx.compose.ui.geometry.Offset(
                x = size.width * 0.16f + drift * size.width * 0.04f,
                y = size.height * 0.16f - drift * size.width * 0.02f,
            ),
        )
        val azure = Brush.radialGradient(
            colors = listOf(
                PrismAzure.copy(alpha = 0.11f * appear * strength),
                PrismAzure.copy(alpha = 0.03f * appear * strength),
                Color.Transparent,
            ),
            center = androidx.compose.ui.geometry.Offset(
                x = size.width * 0.88f - drift * size.width * 0.03f,
                y = size.height * 0.78f + drift * size.width * 0.02f,
            ),
            radius = size.width * 0.95f,
        )
        drawCircle(
            brush = azure,
            radius = size.width * 0.95f,
            center = androidx.compose.ui.geometry.Offset(
                x = size.width * 0.88f - drift * size.width * 0.03f,
                y = size.height * 0.78f + drift * size.width * 0.02f,
            ),
        )
    }
}

@Composable
private fun BoxScope.FloatingGlyphs(elapsedMs: Float, tokens: ColorTokens) {
    val density = LocalDensity.current
    val shape = RoundedCornerShape(12.dp)
    val specs = remember {
        listOf(
            GlyphSpec(WizardIcons.globe, targetX = 56f, targetY = 78f),
            GlyphSpec(WizardIcons.chat, targetX = 110f, targetY = 42f),
            GlyphSpec(WizardIcons.cube, targetX = 174f, targetY = 38f),
            GlyphSpec(WizardIcons.spark, targetX = 228f, targetY = 82f),
        )
    }
    specs.forEachIndexed { index, spec ->
        val start = 1760f + index * 95f
        val raw = phase(elapsedMs, start, start + 1260f)
        val emerge = EaseOutQuint.transform(raw)
        if (emerge <= 0f) return@forEachIndexed
        val hoverTime = (elapsedMs - start - 1260f) / 920f
        val hover = sin(hoverTime + index * 1.37f)
        val sway = cos(hoverTime * 0.82f + index * 0.9f)
        val tx = 140f + (spec.targetX - 140f) * emerge + sway * 1.6f * emerge
        val ty = 116f + (spec.targetY - 116f) * emerge + hover * 4.2f * emerge
        val rot = (1f - emerge) * -10f + hover * 2.2f * emerge
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .size(38.dp)
                .graphicsLayer {
                    translationX = with(density) { (tx - 140f).dp.toPx() }
                    translationY = with(density) { (ty - 19f).dp.toPx() }
                    scaleX = 0.66f + 0.34f * emerge
                    scaleY = 0.66f + 0.34f * emerge
                    rotationZ = rot
                    alpha = emerge * 0.96f
                }
                .clip(shape)
                .background(tokens.bgSurface.copy(alpha = 0.88f))
                .border(1.dp, tokens.border, shape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = spec.icon,
                contentDescription = null,
                tint = tokens.textPrimary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun BrandWordmark(
    elapsedMs: Float,
    tokens: ColorTokens,
    family: FontFamily,
) {
    val raw = phase(elapsedMs, 2720f, 4020f)
    if (raw <= 0f) {
        Spacer(modifier = Modifier.height(38.dp))
        return
    }
    val p = EaseOutQuint.transform(raw)
    val tracking = 4.6f + (1.25f - 4.6f) * p
    Text(
        text = BRAND_NAME,
        style = TextStyle(
            fontFamily = family,
            fontSize = 27.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = tracking.sp,
            lineHeight = 36.sp,
        ),
        color = tokens.textPrimary,
        maxLines = 1,
        softWrap = false,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = p
                translationY = (1f - p) * 12.dp.toPx()
            },
    )
}

@Composable
private fun BrandTagline(elapsedMs: Float, tokens: ColorTokens, family: FontFamily) {
    val raw = phase(elapsedMs, 3980f, 5060f)
    if (raw <= 0f) {
        Spacer(modifier = Modifier.height(22.dp))
        return
    }
    val p = EaseOutQuint.transform(raw)
    Text(
        text = "一盒万象 · 随取随用",
        style = TextStyle(
            fontFamily = family,
            fontSize = 13.sp,
            fontWeight = FontWeight.Normal,
            letterSpacing = 2.4.sp,
        ),
        color = tokens.textSecondary.copy(alpha = 0.9f),
        maxLines = 1,
        modifier = Modifier.graphicsLayer {
            alpha = p
            translationY = (1f - p) * 8.dp.toPx()
        },
    )
}

@Composable
private fun SkipButton(
    visible: Boolean,
    tokens: ColorTokens,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(280),
        label = "skipAlpha",
    )
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .graphicsLayer { this.alpha = alpha }
            .clip(RoundedCornerShape(50))
            .border(1.dp, tokens.border.copy(alpha = 0.9f), RoundedCornerShape(50))
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = visible && alpha > 0.2f,
                onClick = onSkip,
            )
            .padding(horizontal = 17.dp, vertical = 8.dp),
    ) {
        Text(
            text = "跳过",
            style = WizardType.captionLarge,
            color = tokens.textSecondary,
        )
    }
}

private fun DrawScope.drawMagicBoxScene(tokens: ColorTokens, elapsedMs: Float) {
    val width = size.width
    val cx = width / 2f
    val topY = size.height * 0.50f
    val halfW = width * 0.25f
    val halfH = width * 0.114f
    val bodyH = width * 0.207f

    val bodyProgress = FastOutSlowInEasing.transform(phase(elapsedMs, 180f, 1450f))
    val innerProgress = EaseOutQuint.transform(phase(elapsedMs, 760f, 1480f))
    val lidProgress = EaseOutQuint.transform(phase(elapsedMs, 1230f, 2400f))
    val energy = FastOutSlowInEasing.transform(phase(elapsedMs, 1380f, 2940f))
    val ringAppear = FastOutSlowInEasing.transform(phase(elapsedMs, 0f, 1100f))
    val strength = if (tokens.isDark) 1f else 0.56f

    val left = androidx.compose.ui.geometry.Offset(cx - halfW, topY)
    val right = androidx.compose.ui.geometry.Offset(cx + halfW, topY)
    val center = androidx.compose.ui.geometry.Offset(cx, topY + halfH)
    val leftBottom = androidx.compose.ui.geometry.Offset(cx - halfW, topY + bodyH)
    val rightBottom = androidx.compose.ui.geometry.Offset(cx + halfW, topY + bodyH)
    val centerBottom = androidx.compose.ui.geometry.Offset(cx, topY + halfH + bodyH)

    // 地面柔和投影，让悬浮的魔盒有重量感
    if (bodyProgress > 0.25f) {
        val shadowAppear = phase(bodyProgress, 0.25f, 1f)
        drawOval(
            color = tokens.textPrimary.copy(alpha = 0.055f * shadowAppear * strength),
            topLeft = androidx.compose.ui.geometry.Offset(cx - halfW * 1.05f, centerBottom.y + 4.dp.toPx()),
            size = androidx.compose.ui.geometry.Size(halfW * 2.1f, halfH * 0.34f),
        )
    }

    // 缓慢旋转的细弧线：呼应「盒子里的宇宙」
    if (ringAppear > 0f) {
        val ringCenter = androidx.compose.ui.geometry.Offset(cx, topY + bodyH * 0.45f)
        val radius = width * 0.40f
        val rotation = elapsedMs / 34f
        val stroke = Stroke(width = 1.1.dp.toPx(), cap = StrokeCap.Round)
        drawArc(
            color = tokens.textTertiary.copy(alpha = 0.20f * ringAppear),
            startAngle = rotation - 84f,
            sweepAngle = 62f,
            useCenter = false,
            topLeft = androidx.compose.ui.geometry.Offset(ringCenter.x - radius, ringCenter.y - radius),
            size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f),
            style = stroke,
        )
        drawArc(
            color = PrismViolet.copy(alpha = 0.22f * ringAppear * strength),
            startAngle = rotation + 96f,
            sweepAngle = 34f,
            useCenter = false,
            topLeft = androidx.compose.ui.geometry.Offset(ringCenter.x - radius, ringCenter.y - radius),
            size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f),
            style = stroke,
        )
        drawArc(
            color = PrismAzure.copy(alpha = 0.16f * ringAppear * strength),
            startAngle = rotation + 186f,
            sweepAngle = 18f,
            useCenter = false,
            topLeft = androidx.compose.ui.geometry.Offset(ringCenter.x - radius, ringCenter.y - radius),
            size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f),
            style = stroke,
        )
    }

    // 开盖后从盒口晕出的棱彩光雾
    if (energy > 0f) {
        val glowCenter = androidx.compose.ui.geometry.Offset(cx, topY - 24.dp.toPx() * lidProgress)
        val glowRadius = width * 0.58f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    PrismViolet.copy(alpha = 0.30f * energy * strength),
                    PrismAzure.copy(alpha = 0.14f * energy * strength),
                    Color.Transparent,
                ),
                center = glowCenter,
                radius = glowRadius,
            ),
            radius = glowRadius,
            center = glowCenter,
        )
        val beamTop = topY - halfH - 116.dp.toPx()
        val beam = Path().apply {
            moveTo(cx - halfW * 0.50f, topY + halfH * 0.52f)
            lineTo(cx - halfW * 0.94f, beamTop)
            lineTo(cx + halfW * 0.94f, beamTop)
            lineTo(cx + halfW * 0.50f, topY + halfH * 0.52f)
            close()
        }
        drawPath(
            path = beam,
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color.Transparent,
                    PrismViolet.copy(alpha = 0.10f * energy * strength),
                    PrismAzure.copy(alpha = 0.15f * energy * strength),
                    PrismViolet.copy(alpha = 0.05f * energy * strength),
                    Color.Transparent,
                ),
                startY = beamTop,
                endY = topY + halfH * 0.52f,
            ),
        )
        val opening = Path().apply {
            moveTo(cx, topY - halfH)
            lineTo(cx + halfW, topY)
            lineTo(cx, topY + halfH)
            lineTo(cx - halfW, topY)
            close()
        }
        drawPath(
            path = opening,
            brush = Brush.linearGradient(
                colors = listOf(
                    PrismViolet.copy(alpha = 0.42f * energy * strength),
                    PrismAzure.copy(alpha = 0.26f * energy * strength),
                    PrismWarm.copy(alpha = 0.14f * energy * strength),
                ),
                start = androidx.compose.ui.geometry.Offset(cx - halfW, topY - halfH),
                end = androidx.compose.ui.geometry.Offset(cx + halfW, topY + halfH),
            ),
        )
    }

    // 盒身线条：底部 U 形轮廓 + 中脊
    val silhouette = Path().apply {
        moveTo(left.x, left.y)
        lineTo(leftBottom.x, leftBottom.y)
        lineTo(centerBottom.x, centerBottom.y)
        lineTo(rightBottom.x, rightBottom.y)
        lineTo(right.x, right.y)
    }
    drawProgressedPath(
        path = silhouette,
        progress = bodyProgress,
        color = tokens.textPrimary.copy(alpha = 0.94f),
        strokeWidth = 1.7.dp.toPx(),
    )
    if (innerProgress > 0f) {
        val spine = Path().apply {
            moveTo(center.x, center.y)
            lineTo(centerBottom.x, centerBottom.y)
        }
        drawProgressedPath(
            path = spine,
            progress = innerProgress,
            color = tokens.textPrimary.copy(alpha = 0.86f),
            strokeWidth = 1.6.dp.toPx(),
        )
    }

    // 盒盖：先画盒盖再让符号浮出，保持在线条语言里
    val lidPath = Path().apply {
        moveTo(cx, topY - halfH)
        lineTo(cx + halfW, topY)
        lineTo(cx, topY + halfH)
        lineTo(cx - halfW, topY)
        close()
    }
    val lidLift = -27.dp.toPx() * lidProgress
    val lidRotate = -5.5f * lidProgress
    val lidStroke = FastOutSlowInEasing.transform(phase(elapsedMs, 480f, 1460f))
    withTransform({
        translate(left = 0f, top = lidLift)
        rotate(degrees = lidRotate, pivot = androidx.compose.ui.geometry.Offset(cx, topY))
    }) {
        drawPath(path = lidPath, color = tokens.bgSurface.copy(alpha = 0.97f))
        if (energy > 0f) {
            drawPath(
                path = lidPath,
                brush = Brush.linearGradient(
                    colors = listOf(
                        PrismViolet.copy(alpha = 0.11f * energy * strength),
                        PrismAzure.copy(alpha = 0.06f * energy * strength),
                    ),
                    start = androidx.compose.ui.geometry.Offset(cx - halfW, topY),
                    end = androidx.compose.ui.geometry.Offset(cx + halfW, topY),
                ),
            )
        }
        drawProgressedPath(
            path = lidPath,
            progress = lidStroke,
            color = tokens.textPrimary.copy(alpha = 0.94f),
            strokeWidth = 1.7.dp.toPx(),
        )
    }

    // 细碎光尘从盒口缓缓上浮
    if (energy > 0f) {
        val particles = listOf(
            Triple(PrismViolet, 0f, 0.42f),
            Triple(PrismAzure, 1.1f, 0.70f),
            Triple(PrismWarm, 2.3f, 0.55f),
            Triple(PrismViolet, 3.4f, 0.62f),
            Triple(PrismAzure, 4.5f, 0.48f),
            Triple(PrismWarm, 5.3f, 0.66f),
            Triple(PrismViolet, 6.1f, 0.52f),
        )
        particles.forEachIndexed { index, (color, phaseOffset, spread) ->
            val cycle = (elapsedMs - 1420f + index * 310f) / 2500f
            val local = cycle - floor(cycle)
            val fade = sin(local * PI).toFloat().coerceAtLeast(0f)
            val x = cx + sin(phaseOffset + local * 2.6f) * halfW * (0.45f + local * 0.95f) * spread * 2f
            val y = topY + halfH * 0.35f - local * 148.dp.toPx()
            val alpha = fade * energy * 0.60f
            val radius = (1.0f + local * 1.5f).dp.toPx()
            drawCircle(
                color = color.copy(alpha = alpha.coerceIn(0f, 1f)),
                radius = radius,
                center = androidx.compose.ui.geometry.Offset(x, y),
            )
        }
    }
}

private fun DrawScope.drawProgressedPath(
    path: Path,
    progress: Float,
    color: Color,
    strokeWidth: Float,
) {
    if (progress <= 0f) return
    val target = if (progress >= 0.999f) {
        path
    } else {
        val measure = PathMeasure()
        val partial = Path()
        measure.setPath(path, false)
        measure.getSegment(0f, measure.length * progress, partial, true)
        partial
    }
    drawPath(
        path = target,
        color = color,
        style = Stroke(
            width = strokeWidth,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        ),
    )
}

private data class GlyphSpec(
    val icon: ImageVector,
    val targetX: Float,
    val targetY: Float,
)

private fun phase(ms: Float, start: Float, end: Float): Float =
    if (end <= start) 1f else ((ms - start) / (end - start)).coerceIn(0f, 1f)

private val EaseOutQuint = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

private val PrismViolet = Color(0xFF9B87F5)
private val PrismAzure = Color(0xFF72C7FF)
private val PrismWarm = Color(0xFFFFC58A)

private const val BRAND_NAME = "Wizard MagicBox"
private const val PREFS = "wizard_splash"
private const val KEY_INTRO_SEEN = "intro_seen"

/** 首次启动略长，给品牌语留出呼吸；普通冷启动保持同一节奏 */
private const val FIRST_LAUNCH_MILLIS = 6000
private const val COLD_START_MILLIS = 5200
private const val EXIT_MILLIS = 380

private val StageWidth = 280.dp
private val StageHeight = 232.dp