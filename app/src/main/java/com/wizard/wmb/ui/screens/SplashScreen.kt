package com.wizard.wmb.ui.screens

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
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
import com.wizard.wmb.ui.components.MascotPose
import com.wizard.wmb.ui.components.WizardMascot
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.ColorTokens
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.appFontFamily
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin

/**
 * 冷启动品牌动画：只负责「打开魔盒 · 墨墨登场」的品牌仪式，不承载任何网络初始化。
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
                val scale = 1f - 0.018f * exit.value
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
            SplashStage(elapsedMs = elapsedMs, tokens = t)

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

/** 启动舞台：后景轨道 → 魔盒背板与盒盖 → 漂浮工具卡片 → 墨墨登场 → 盒身前景压住下半身。 */
@Composable
private fun SplashStage(elapsedMs: Float, tokens: ColorTokens) {
    val density = LocalDensity.current
    Box(modifier = Modifier.size(StageWidth, StageHeight)) {
        // 后景：缓慢旋转的细弧与中心柔光
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawStageBackdrop(tokens = tokens, elapsedMs = elapsedMs)
        }

        // 魔盒背板：盒口暗部、开盖、棱彩光雾与上浮光尘
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawMagicBoxBack(tokens = tokens, elapsedMs = elapsedMs)
        }

        // 漂浮工具卡片从盒口依次逸出，位于墨墨身后，不抢面部
        FloatingGlyphs(elapsedMs = elapsedMs, tokens = tokens)

        // 墨墨：带轻微回弹的弹出式登场，随后自然呼吸、眨眼与小幅摆动
        val popSeconds = (elapsedMs - POP_START) / 1000f * 0.72f
        if (elapsedMs > POP_START - 40f) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = MascotTop)
                    .size(MascotSize)
                    .graphicsLayer {
                        val spring = springSettle(popSeconds, stiffness = 7.2f, omega = 7.6f)
                        val appear = phase(elapsedMs, POP_START, POP_START + 200f)
                        translationY = (1f - spring) * 230.dp.toPx()
                        val s = 0.82f + 0.18f * spring
                        scaleX = s
                        scaleY = s
                        transformOrigin = TransformOrigin(0.5f, 0.78f)
                        alpha = appear.coerceIn(0f, 1f)
                    },
            ) {
                WizardMascot(
                    pose = MascotPose.Welcome,
                    modifier = Modifier.fillMaxSize(),
                    animated = true,
                    showFloatingGlyphs = false,
                )
            }
        }

        // 魔盒前景：圆角墨色盒身、棱彩口沿与星徽，压住墨墨下半身形成「从盒中探头」的层次
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawMagicBoxFront(tokens = tokens, elapsedMs = elapsedMs)
        }
    }
}

@Composable
private fun SplashBackdrop(elapsedMs: Float, tokens: ColorTokens) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(tokens.bgBase)
        // 轻微的纵向色温变化，避免大面积纯色显得扁
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    PrismViolet.copy(alpha = 0.035f),
                    Color.Transparent,
                    PrismAzure.copy(alpha = 0.03f),
                ),
                startY = 0f,
                endY = size.height,
            ),
        )
        val appear = phase(elapsedMs, 0f, 1100f)
        val drift = sin(elapsedMs / 4200f)
        val strength = if (tokens.isDark) 1f else 0.46f
        val violetCenter = Offset(
            x = size.width * 0.16f + drift * size.width * 0.04f,
            y = size.height * 0.16f - drift * size.width * 0.02f,
        )
        val violet = Brush.radialGradient(
            colors = listOf(
                PrismViolet.copy(alpha = 0.15f * appear * strength),
                PrismViolet.copy(alpha = 0.045f * appear * strength),
                Color.Transparent,
            ),
            center = violetCenter,
            radius = size.width * 1.05f,
        )
        drawCircle(brush = violet, radius = size.width * 1.05f, center = violetCenter)
        val azureCenter = Offset(
            x = size.width * 0.88f - drift * size.width * 0.03f,
            y = size.height * 0.78f + drift * size.width * 0.02f,
        )
        val azure = Brush.radialGradient(
            colors = listOf(
                PrismAzure.copy(alpha = 0.11f * appear * strength),
                PrismAzure.copy(alpha = 0.03f * appear * strength),
                Color.Transparent,
            ),
            center = azureCenter,
            radius = size.width * 0.95f,
        )
        drawCircle(brush = azure, radius = size.width * 0.95f, center = azureCenter)

        // 低密度星点，缓慢明灭，给留白一点呼吸感
        if (appear > 0f) {
            val starStrength = if (tokens.isDark) 1f else 0.45f
            StarSeeds.forEach { seed ->
                val twinkle = 0.5f + 0.5f * sin(elapsedMs / (640f * seed.speed) + seed.phase)
                val alpha = (0.08f + 0.30f * twinkle) * appear * starStrength
                drawCircle(
                    color = tokens.textPrimary.copy(alpha = alpha.coerceIn(0f, 1f)),
                    radius = seed.radiusDp.dp.toPx(),
                    center = Offset(size.width * seed.x, size.height * seed.y),
                )
            }
        }
    }
}

@Composable
private fun BoxScope.FloatingGlyphs(elapsedMs: Float, tokens: ColorTokens) {
    val density = LocalDensity.current
    val shape = RoundedCornerShape(11.dp)
    val specs = remember {
        listOf(
            GlyphSpec(WizardIcons.globe, targetX = 10f, targetY = 72f),
            GlyphSpec(WizardIcons.chat, targetX = 256f, targetY = 58f),
            GlyphSpec(WizardIcons.cube, targetX = 6f, targetY = 190f),
            GlyphSpec(WizardIcons.spark, targetX = 260f, targetY = 236f),
        )
    }
    specs.forEachIndexed { index, spec ->
        val start = GLYPH_START + index * 90f
        val raw = phase(elapsedMs, start, start + 1080f)
        val emerge = EaseOutQuint.transform(raw)
        if (emerge <= 0f) return@forEachIndexed
        val hoverTime = (elapsedMs - start - 1080f) / 1000f
        val hover = sin(hoverTime + index * 1.37f)
        val sway = cos(hoverTime * 0.82f + index * 0.9f)
        val tx = 150f + (spec.targetX - 150f) * emerge + sway * 2.2f * emerge
        val ty = 278f + (spec.targetY - 278f) * emerge + hover * 3.6f * emerge
        val rot = (1f - emerge) * -14f + hover * 2.4f * emerge
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .size(34.dp)
                .graphicsLayer {
                    translationX = with(density) { tx.dp.toPx() }
                    translationY = with(density) { ty.dp.toPx() }
                    scaleX = 0.42f + 0.58f * emerge
                    scaleY = 0.42f + 0.58f * emerge
                    rotationZ = rot
                    alpha = emerge * 0.94f
                }
                .clip(shape)
                .background(tokens.bgSurface.copy(alpha = 0.90f))
                .border(1.dp, tokens.border, shape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = spec.icon,
                contentDescription = null,
                tint = tokens.textPrimary.copy(alpha = 0.92f),
                modifier = Modifier.size(16.dp),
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
    val raw = phase(elapsedMs, WORDMARK_START, WORDMARK_START + 1150f)
    if (raw <= 0f) {
        Spacer(modifier = Modifier.height(38.dp))
        return
    }
    val p = EaseOutQuint.transform(raw)
    val tracking = 5.2f + (1.35f - 5.2f) * p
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
                translationY = (1f - p) * 13.dp.toPx()
                val s = 0.985f + 0.015f * p
                scaleX = s
                scaleY = s
                transformOrigin = TransformOrigin(0.5f, 0.5f)
            },
    )
}

@Composable
private fun BrandTagline(elapsedMs: Float, tokens: ColorTokens, family: FontFamily) {
    val raw = phase(elapsedMs, TAGLINE_START, TAGLINE_START + 1100f)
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
            letterSpacing = 2.5.sp,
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

/** 舞台后景：细弧轨道 + 墨墨弹出瞬间的一圈柔和光波。 */
private fun DrawScope.drawStageBackdrop(tokens: ColorTokens, elapsedMs: Float) {
    val appear = FastOutSlowInEasing.transform(phase(elapsedMs, 0f, 900f))
    if (appear <= 0f) return
    val strength = if (tokens.isDark) 1f else 0.58f
    val cx = 150.dp.toPx()
    val cy = 178.dp.toPx()
    val radius = 132.dp.toPx()

    // 中心柔光
    val haloCenter = Offset(cx, cy - 8.dp.toPx())
    val haloRadius = 162.dp.toPx()
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                PrismViolet.copy(alpha = 0.10f * appear * strength),
                PrismViolet.copy(alpha = 0.03f * appear * strength),
                Color.Transparent,
            ),
            center = haloCenter,
            radius = haloRadius,
        ),
        radius = haloRadius,
        center = haloCenter,
    )

    // 缓慢旋转的细弧，呼应「盒子里的宇宙」
    val rotation = elapsedMs / 44f
    val stroke = Stroke(width = 1.15.dp.toPx(), cap = StrokeCap.Round)
    drawArc(
        color = tokens.textTertiary.copy(alpha = 0.18f * appear),
        startAngle = rotation - 86f,
        sweepAngle = 58f,
        useCenter = false,
        topLeft = Offset(cx - radius, cy - radius),
        size = Size(radius * 2f, radius * 2f),
        style = stroke,
    )
    drawArc(
        color = PrismViolet.copy(alpha = 0.26f * appear * strength),
        startAngle = rotation + 92f,
        sweepAngle = 32f,
        useCenter = false,
        topLeft = Offset(cx - radius, cy - radius),
        size = Size(radius * 2f, radius * 2f),
        style = stroke,
    )
    drawArc(
        color = PrismAzure.copy(alpha = 0.20f * appear * strength),
        startAngle = rotation + 183f,
        sweepAngle = 17f,
        useCenter = false,
        topLeft = Offset(cx - radius, cy - radius),
        size = Size(radius * 2f, radius * 2f),
        style = stroke,
    )

    // 倾斜的椭圆轨道，增加纵深
    val orbitCenterY = cy + 6.dp.toPx()
    withTransform({
        rotate(degrees = -10f, pivot = Offset(cx, orbitCenterY))
    }) {
        val rx = 136.dp.toPx()
        val ry = 43.dp.toPx()
        drawOval(
            color = tokens.textTertiary.copy(alpha = 0.10f * appear),
            topLeft = Offset(cx - rx, orbitCenterY - ry),
            size = Size(rx * 2f, ry * 2f),
            style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round),
        )
    }

    // 墨墨探出时的柔和扩散环
    val pulseRaw = phase(elapsedMs, POP_START + 80f, POP_START + 1040f)
    if (pulseRaw > 0f && pulseRaw < 1f) {
        val pulse = FastOutSlowInEasing.transform(pulseRaw)
        val pulseRadius = (66f + 92f * pulse).dp.toPx()
        drawCircle(
            color = PrismViolet.copy(alpha = (1f - pulse) * 0.30f * strength),
            radius = pulseRadius,
            center = Offset(cx, 250.dp.toPx()),
            style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

/** 魔盒背板：闭合的盒盖、开启后的暗部与棱彩光雾、上扬光尘；被墨墨与盒身前景遮挡出层次。 */
private fun DrawScope.drawMagicBoxBack(tokens: ColorTokens, elapsedMs: Float) {
    val boxIn = EaseOutQuint.transform(phase(elapsedMs, SCENE_START, SCENE_START + 820f))
    if (boxIn <= 0f) return
    val lidOpen = springSettle(
        seconds = (elapsedMs - LID_START) / 1000f,
        stiffness = 7.0f,
        omega = 8.4f,
    )
    val energy = FastOutSlowInEasing.transform(phase(elapsedMs, LID_START + 120f, LID_START + 1520f))
    val strength = if (tokens.isDark) 1f else 0.58f

    val cx = 150.dp.toPx()
    val boxBottom = 350.dp.toPx()
    val boxEnterLift = 14.dp.toPx()

    withTransform({
        scale(boxIn, boxIn, pivot = Offset(cx, boxBottom))
        translate(left = 0f, top = (1f - boxIn) * boxEnterLift)
    }) {
        // 魔盒落地的柔和投影
        drawOval(
            color = tokens.textPrimary.copy(alpha = 0.055f * strength * boxIn),
            topLeft = Offset(cx - 106.dp.toPx(), 344.dp.toPx()),
            size = Size(212.dp.toPx(), 20.dp.toPx()),
        )

        // 盒口暗部：随开盖露出
        val opening = (lidOpen.coerceIn(0f, 1f) * energy).coerceIn(0f, 1f)
        if (opening > 0f) {
            drawRoundRect(
                color = InkDeep.copy(alpha = 0.95f * opening),
                topLeft = Offset(48.dp.toPx(), 230.dp.toPx()),
                size = Size(204.dp.toPx(), 108.dp.toPx()),
                cornerRadius = CornerRadius(42.dp.toPx()),
            )

            // 从盒口晕出的棱彩光雾
            val glowCenter = Offset(cx, 274.dp.toPx())
            val glowRadius = 116.dp.toPx()
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        PrismViolet.copy(alpha = 0.44f * opening * strength),
                        PrismAzure.copy(alpha = 0.22f * opening * strength),
                        Color.Transparent,
                    ),
                    center = glowCenter,
                    radius = glowRadius,
                ),
                radius = glowRadius,
                center = glowCenter,
            )

            // 向上漫开的光锥
            val beamTop = 54.dp.toPx()
            val beamBottom = 286.dp.toPx()
            val beam = Path().apply {
                moveTo(cx - 46.dp.toPx(), beamBottom)
                lineTo(cx - 92.dp.toPx(), beamTop)
                lineTo(cx + 92.dp.toPx(), beamTop)
                lineTo(cx + 46.dp.toPx(), beamBottom)
                close()
            }
            drawPath(
                path = beam,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        PrismViolet.copy(alpha = 0.11f * opening * strength),
                        PrismAzure.copy(alpha = 0.17f * opening * strength),
                        PrismViolet.copy(alpha = 0.07f * opening * strength),
                        Color.Transparent,
                    ),
                    startY = beamTop,
                    endY = beamBottom,
                ),
            )
        }

        // 盒盖：闭合时压在盒口，随后以轻微回弹向左上方翻开
        val lidShiftX = -24.dp.toPx() * lidOpen
        val lidShiftY = -18.dp.toPx() * lidOpen
        val lidPivot = Offset(100.dp.toPx(), 287.dp.toPx())
        withTransform({
            translate(left = lidShiftX, top = lidShiftY)
            rotate(degrees = -30f * lidOpen, pivot = lidPivot)
        }) {
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(InkTop, InkMid, InkBottom),
                    startX = 92.dp.toPx(),
                    endX = 208.dp.toPx(),
                ),
                topLeft = Offset(94.dp.toPx(), 259.dp.toPx()),
                size = Size(112.dp.toPx(), 28.dp.toPx()),
                cornerRadius = CornerRadius(14.dp.toPx()),
            )
            drawRoundRect(
                color = Color.White.copy(alpha = 0.14f),
                topLeft = Offset(94.dp.toPx(), 259.dp.toPx()),
                size = Size(112.dp.toPx(), 28.dp.toPx()),
                cornerRadius = CornerRadius(14.dp.toPx()),
                style = Stroke(width = 1.dp.toPx()),
            )
            // 盖沿棱彩高光
            drawLine(
                brush = Brush.linearGradient(
                    colors = listOf(
                        PrismViolet.copy(alpha = 0.95f),
                        PrismWarm.copy(alpha = 0.85f),
                        PrismAzure.copy(alpha = 0.95f),
                    ),
                    start = Offset(108.dp.toPx(), 264.dp.toPx()),
                    end = Offset(192.dp.toPx(), 264.dp.toPx()),
                ),
                start = Offset(108.dp.toPx(), 264.dp.toPx()),
                end = Offset(192.dp.toPx(), 264.dp.toPx()),
                strokeWidth = 2.2.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }

        // 细碎光尘从盒口两侧缓缓上浮（避开墨墨面部，只做侧缘点缀）
        if (energy > 0f) {
            val particles = listOf(
                Triple(PrismViolet, 0.2f, 1.05f),
                Triple(PrismAzure, 1.4f, 0.86f),
                Triple(PrismWarm, 2.5f, 1.18f),
                Triple(PrismViolet, 3.4f, 0.92f),
                Triple(PrismAzure, 4.5f, 1.12f),
                Triple(PrismWarm, 5.4f, 0.80f),
                Triple(PrismViolet, 6.2f, 1.00f),
                Triple(PrismAzure, 0.9f, 0.74f),
            )
            particles.forEachIndexed { index, (color, phaseOffset, spread) ->
                val cycle = (elapsedMs - (LID_START + 320f) + index * 280f) / 2700f
                val local = cycle - floor(cycle)
                val fade = sin(local * PI).toFloat().coerceAtLeast(0f)
                val driftX = cx + sin(phaseOffset + local * 2.4f) * (34f + local * 70f).dp.toPx() * spread
                val y = 282.dp.toPx() - local * 146.dp.toPx()
                val alpha = fade * energy * 0.56f
                val radius = (0.9f + local * 1.5f).dp.toPx()
                drawCircle(
                    color = color.copy(alpha = alpha.coerceIn(0f, 1f)),
                    radius = radius,
                    center = Offset(driftX, y),
                )
            }
        }
    }
}

/** 魔盒前景：圆角墨色盒身与棱彩口沿，承接从盒中探出的墨墨，与萌宠共用同一套造型语言。 */
private fun DrawScope.drawMagicBoxFront(tokens: ColorTokens, elapsedMs: Float) {
    val boxIn = EaseOutQuint.transform(phase(elapsedMs, SCENE_START, SCENE_START + 820f))
    if (boxIn <= 0f) return
    val strength = if (tokens.isDark) 1f else 0.62f
    val cx = 150.dp.toPx()
    val boxBottom = 350.dp.toPx()
    val boxEnterLift = 14.dp.toPx()

    withTransform({
        scale(boxIn, boxIn, pivot = Offset(cx, boxBottom))
        translate(left = 0f, top = (1f - boxIn) * boxEnterLift)
    }) {
        // 圆角墨色盒身
        drawRoundRect(
            brush = Brush.verticalGradient(
                colors = listOf(InkTop, InkMid, InkBottom),
                startY = 287.dp.toPx(),
                endY = boxBottom,
            ),
            topLeft = Offset(38.dp.toPx(), 287.dp.toPx()),
            size = Size(224.dp.toPx(), 63.dp.toPx()),
            cornerRadius = CornerRadius(32.dp.toPx()),
        )
        // 盒口内侧的一道暗影
        drawRoundRect(
            color = Color(0xFF101124).copy(alpha = 0.55f),
            topLeft = Offset(48.dp.toPx(), 285.dp.toPx()),
            size = Size(204.dp.toPx(), 9.dp.toPx()),
            cornerRadius = CornerRadius(4.5.dp.toPx()),
        )
        // 棱彩口沿
        drawLine(
            brush = Brush.linearGradient(
                colors = listOf(
                    PrismViolet.copy(alpha = 0.95f * strength),
                    PrismWarm.copy(alpha = 0.85f * strength),
                    PrismAzure.copy(alpha = 0.95f * strength),
                ),
                start = Offset(58.dp.toPx(), 291.5.dp.toPx()),
                end = Offset(242.dp.toPx(), 291.5.dp.toPx()),
            ),
            start = Offset(58.dp.toPx(), 291.5.dp.toPx()),
            end = Offset(242.dp.toPx(), 291.5.dp.toPx()),
            strokeWidth = 2.8.dp.toPx(),
            cap = StrokeCap.Round,
        )
        // 盒身高光线与描边
        drawRoundRect(
            color = Color.White.copy(alpha = 0.16f),
            topLeft = Offset(40.dp.toPx(), 289.dp.toPx()),
            size = Size(220.dp.toPx(), 59.dp.toPx()),
            cornerRadius = CornerRadius(30.dp.toPx()),
            style = Stroke(width = 1.1.dp.toPx()),
        )
        drawOval(
            color = Color.White.copy(alpha = 0.055f),
            topLeft = Offset(64.dp.toPx(), 299.dp.toPx()),
            size = Size(172.dp.toPx(), 12.dp.toPx()),
        )

        // 盒身保持干净，只用口沿与柔光承接墨墨；星徽留给墨墨心口作为唯一焦点
    }

    drawFrontSparks(elapsedMs = elapsedMs)
}

/** 墨墨弹出后从盒口逸出的前景亮点，压在盒沿附近增加空气感。 */
private fun DrawScope.drawFrontSparks(elapsedMs: Float) {
    val energy = FastOutSlowInEasing.transform(phase(elapsedMs, POP_START + 120f, POP_START + 1400f))
    if (energy <= 0f) return
    val cx = 150.dp.toPx()
    val sparks = listOf(
        Triple(PrismWarm, 0f, 96f),
        Triple(PrismViolet, 1.9f, 108f),
        Triple(PrismAzure, 3.8f, 102f),
        Triple(PrismWarm, 5.1f, 92f),
    )
    sparks.forEachIndexed { index, (color, phaseOffset, span) ->
        val cycle = (elapsedMs - POP_START + index * 420f) / 2400f
        val local = cycle - floor(cycle)
        val fade = sin(local * PI).toFloat().coerceAtLeast(0f)
        val side = if (index % 2 == 0) -1f else 1f
        val x = cx + side * (62f + sin(phaseOffset + local * 2f) * 16f).dp.toPx() * (span / 100f).coerceAtLeast(0.8f)
        val y = 286.dp.toPx() - local * 104.dp.toPx()
        drawCircle(
            color = color.copy(alpha = (fade * energy * 0.52f).coerceIn(0f, 1f)),
            radius = (1.0f + local * 1.2f).dp.toPx(),
            center = Offset(x, y),
        )
    }
}

/**
 * 二阶欠阻尼弹簧的归一化阶跃响应，0 → 1 并带一次自然回弹。
 * 使用闭式解直接由时间求值，跳过时无需中断任何协程动画。
 */
private fun springSettle(seconds: Float, stiffness: Float, omega: Float): Float {
    if (seconds <= 0f) return 0f
    val decay = exp(-stiffness * seconds)
    return 1f - decay * (cos(omega * seconds) + (stiffness / omega) * sin(omega * seconds))
}

private data class GlyphSpec(
    val icon: ImageVector,
    val targetX: Float,
    val targetY: Float,
)

private data class StarSeed(
    val x: Float,
    val y: Float,
    val radiusDp: Float,
    val phase: Float,
    val speed: Float,
)

private fun phase(ms: Float, start: Float, end: Float): Float =
    if (end <= start) 1f else ((ms - start) / (end - start)).coerceIn(0f, 1f)

private val EaseOutQuint = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

private val PrismViolet = Color(0xFF9B87F5)
private val PrismAzure = Color(0xFF72C7FF)
private val PrismWarm = Color(0xFFFFC58A)
private val InkTop = Color(0xFF454773)
private val InkMid = Color(0xFF2B2C4E)
private val InkBottom = Color(0xFF1B1C32)
private val InkDeep = Color(0xFF17182A)

private val StarSeeds = listOf(
    StarSeed(0.12f, 0.16f, 1.2f, 0.2f, 1.0f),
    StarSeed(0.28f, 0.09f, 0.9f, 1.7f, 1.3f),
    StarSeed(0.46f, 0.20f, 1.0f, 3.1f, 0.8f),
    StarSeed(0.68f, 0.07f, 1.1f, 4.4f, 1.1f),
    StarSeed(0.84f, 0.19f, 0.9f, 5.2f, 1.5f),
    StarSeed(0.93f, 0.36f, 1.1f, 2.4f, 0.9f),
    StarSeed(0.07f, 0.42f, 0.8f, 3.8f, 1.2f),
    StarSeed(0.18f, 0.62f, 1.0f, 0.9f, 0.85f),
    StarSeed(0.06f, 0.80f, 0.9f, 2.9f, 1.35f),
    StarSeed(0.92f, 0.66f, 0.9f, 1.2f, 1.0f),
    StarSeed(0.87f, 0.86f, 1.1f, 4.9f, 0.78f),
    StarSeed(0.72f, 0.92f, 0.8f, 3.5f, 1.25f),
    StarSeed(0.34f, 0.87f, 0.8f, 5.6f, 1.05f),
    StarSeed(0.52f, 0.95f, 0.9f, 2.1f, 0.92f),
    StarSeed(0.97f, 0.12f, 0.8f, 0.5f, 1.4f),
    StarSeed(0.61f, 0.55f, 0.7f, 4.1f, 1.18f),
)

private const val BRAND_NAME = "Wizard MagicBox"
private const val PREFS = "wizard_splash"
private const val KEY_INTRO_SEEN = "intro_seen"

/** 舞台节奏：盒体入场 → 开盖出光 → 墨墨弹出 → 工具卡逸出 → 字标与品牌语落定 */
private const val SCENE_START = 120f
private const val LID_START = 640f
private const val POP_START = 1180f
private const val GLYPH_START = 1760f
private const val WORDMARK_START = 2520f
private const val TAGLINE_START = 3700f

/** 首次启动略长，给品牌语留出呼吸；普通冷启动保持同一节奏 */
private const val FIRST_LAUNCH_MILLIS = 6000
private const val COLD_START_MILLIS = 5200
private const val EXIT_MILLIS = 380

private val StageWidth = 300.dp
private val StageHeight = 360.dp
private val MascotSize = 380.dp
private val MascotTop = 10.dp