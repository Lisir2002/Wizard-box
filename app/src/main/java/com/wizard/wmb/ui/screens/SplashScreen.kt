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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.shadow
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.R
import com.wizard.wmb.ui.theme.ColorTokens
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.appFontFamily
import kotlin.math.PI
import kotlin.math.sin

/**
 * 冷启动品牌动画：应用图标居中淡入落位 + 品牌字标，不承载任何网络初始化。
 *
 * - 纯 Compose 图标首帧即绘制，无需等待 3D 模型加载；
 * - 主界面已经在背后完成组合，淡出后立即进入，不等待线路或会话校验。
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

    val clock = remember { Animatable(0f) }
    val exit = remember { Animatable(0f) }
    var exiting by remember { mutableStateOf(false) }
    var sceneStarted by remember { mutableStateOf(false) }
    val elapsedMs = clock.value * SPLASH_ANIMATION_MILLIS

    LaunchedEffect(Unit) {
        sceneStarted = true
    }
    LaunchedEffect(sceneStarted) {
        if (!sceneStarted) return@LaunchedEffect
        clock.animateTo(1f, tween(SPLASH_ANIMATION_MILLIS, easing = LinearEasing))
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
    val family = appFontFamily()

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(t.bgBase)
            .graphicsLayer {
                alpha = 1f - exit.value
                val scale = 1f - 0.018f * exit.value
                scaleX = scale
                scaleY = scale
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawSplashBackdrop(tokens = t, elapsedMs = elapsedMs)
        }

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.weight(0.10f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.68f),
                contentAlignment = Alignment.Center,
            ) {
                val iconIn = FastOutSlowInEasing.transform(phase(elapsedMs, 0f, 720f))
                Image(
                    painter = painterResource(R.drawable.ic_momo_avatar),
                    contentDescription = null,
                    modifier = Modifier
                        .size(148.dp)
                        .graphicsLayer {
                            alpha = 0.25f + 0.75f * iconIn
                            val s = 0.88f + 0.12f * iconIn
                            scaleX = s
                            scaleY = s
                        }
                        .shadow(
                            elevation = 22.dp,
                            shape = RoundedCornerShape(34.dp),
                            ambientColor = Color(0x449B87F5),
                            spotColor = Color(0x5572C7FF),
                        )
                        .clip(RoundedCornerShape(34.dp)),
                )
            }
            Column(
                modifier = Modifier.height(148.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                BrandWordmark(elapsedMs = elapsedMs, tokens = t, family = family)
                if (firstLaunch) {
                    Spacer(modifier = Modifier.height(10.dp))
                    BrandTagline(elapsedMs = elapsedMs, tokens = t, family = family)
                }
            }
        }

        SkipButton(
            visible = sceneStarted && elapsedMs > 240f && !exiting,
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
private fun BrandWordmark(
    elapsedMs: Float,
    tokens: ColorTokens,
    family: FontFamily,
) {
    val raw = phase(elapsedMs, WORDMARK_START, WORDMARK_START + 900f)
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
    val raw = phase(elapsedMs, TAGLINE_START, TAGLINE_START + 800f)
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

/** 启动页底景：纵向色温、两团缓慢漂移的星云光、细弧轨道与稀疏星点，托住品牌图标。 */
private fun DrawScope.drawSplashBackdrop(tokens: ColorTokens, elapsedMs: Float) {
    drawRect(tokens.bgBase)
    drawRect(
        brush = Brush.verticalGradient(
            colors = listOf(
                PrismViolet.copy(alpha = 0.05f),
                Color.Transparent,
                PrismAzure.copy(alpha = 0.045f),
            ),
            startY = 0f,
            endY = size.height,
        ),
    )

    val appear = FastOutSlowInEasing.transform(phase(elapsedMs, 0f, 900f)).coerceAtLeast(0.22f)
    val drift = sin(elapsedMs / 4300f)
    val strength = if (tokens.isDark) 1f else 0.46f

    val violetCenter = Offset(
        x = size.width * 0.16f + drift * size.width * 0.04f,
        y = size.height * 0.18f - drift * size.width * 0.02f,
    )
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                PrismViolet.copy(alpha = 0.17f * appear * strength),
                PrismViolet.copy(alpha = 0.05f * appear * strength),
                Color.Transparent,
            ),
            center = violetCenter,
            radius = size.width * 1.05f,
        ),
        radius = size.width * 1.05f,
        center = violetCenter,
    )

    val azureCenter = Offset(
        x = size.width * 0.88f - drift * size.width * 0.03f,
        y = size.height * 0.72f + drift * size.width * 0.02f,
    )
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                PrismAzure.copy(alpha = 0.13f * appear * strength),
                PrismAzure.copy(alpha = 0.035f * appear * strength),
                Color.Transparent,
            ),
            center = azureCenter,
            radius = size.width * 0.95f,
        ),
        radius = size.width * 0.95f,
        center = azureCenter,
    )

    // 图标身后的柔光与缓慢旋转的细弧，给品牌舞台一个「魔盒宇宙」的纵深
    val cx = size.width * 0.5f
    val cy = size.height * 0.40f
    val haloRadius = size.width * 0.46f
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                PrismViolet.copy(alpha = 0.13f * appear * strength),
                PrismAzure.copy(alpha = 0.04f * appear * strength),
                Color.Transparent,
            ),
            center = Offset(cx, cy),
            radius = haloRadius,
        ),
        radius = haloRadius,
        center = Offset(cx, cy),
    )
    val orbit = elapsedMs / 52f
    val arcStroke = Stroke(width = 1.1.dp.toPx())
    drawArc(
        color = tokens.textTertiary.copy(alpha = 0.16f * appear),
        startAngle = orbit - 96f,
        sweepAngle = 72f,
        useCenter = false,
        topLeft = Offset(cx - size.width * 0.34f, cy - size.width * 0.34f),
        size = androidx.compose.ui.geometry.Size(size.width * 0.68f, size.width * 0.68f),
        style = arcStroke,
    )
    drawArc(
        color = PrismAzure.copy(alpha = 0.11f * appear),
        startAngle = -orbit * 0.7f + 148f,
        sweepAngle = 42f,
        useCenter = false,
        topLeft = Offset(cx - size.width * 0.43f, cy - size.width * 0.43f),
        size = androidx.compose.ui.geometry.Size(size.width * 0.86f, size.width * 0.86f),
        style = Stroke(width = 0.9.dp.toPx()),
    )

    val starStrength = if (tokens.isDark) 1f else 0.45f
    StarSeeds.forEach { seed ->
        val twinkle = 0.5f + 0.5f * sin(elapsedMs / (640f * seed.speed) + seed.phase)
        val alpha = (0.07f + 0.30f * twinkle) * appear * starStrength
        drawCircle(
            color = tokens.textPrimary.copy(alpha = alpha.coerceIn(0f, 1f)),
            radius = seed.radiusDp.dp.toPx(),
            center = Offset(size.width * seed.x, size.height * seed.y),
        )
    }
}

private fun phase(ms: Float, start: Float, end: Float): Float =
    if (end <= start) 1f else ((ms - start) / (end - start)).coerceIn(0f, 1f)

private val EaseOutQuint = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
private val PrismViolet = Color(0xFF9B87F5)
private val PrismAzure = Color(0xFF72C7FF)

private data class StarSeed(
    val x: Float,
    val y: Float,
    val radiusDp: Float,
    val phase: Float,
    val speed: Float,
)

private val StarSeeds = listOf(
    StarSeed(0.12f, 0.12f, 1.2f, 0.2f, 1.0f),
    StarSeed(0.28f, 0.07f, 0.9f, 1.7f, 1.3f),
    StarSeed(0.46f, 0.16f, 1.0f, 3.1f, 0.8f),
    StarSeed(0.68f, 0.06f, 1.1f, 4.4f, 1.1f),
    StarSeed(0.84f, 0.16f, 0.9f, 5.2f, 1.5f),
    StarSeed(0.93f, 0.32f, 1.1f, 2.4f, 0.9f),
    StarSeed(0.07f, 0.38f, 0.8f, 3.8f, 1.2f),
    StarSeed(0.18f, 0.62f, 1.0f, 0.9f, 0.85f),
    StarSeed(0.06f, 0.80f, 0.9f, 2.9f, 1.35f),
    StarSeed(0.92f, 0.64f, 0.9f, 1.2f, 1.0f),
    StarSeed(0.87f, 0.84f, 1.1f, 4.9f, 0.78f),
    StarSeed(0.72f, 0.92f, 0.8f, 3.5f, 1.25f),
    StarSeed(0.34f, 0.88f, 0.8f, 5.6f, 1.05f),
    StarSeed(0.52f, 0.95f, 0.9f, 2.1f, 0.92f),
    StarSeed(0.97f, 0.10f, 0.8f, 0.5f, 1.4f),
    StarSeed(0.61f, 0.55f, 0.7f, 4.1f, 1.18f),
)

private const val BRAND_NAME = "Wizard MagicBox"
private const val PREFS = "wizard_splash"
private const val KEY_INTRO_SEEN = "intro_seen"

/** 图标落位与字标展开总时长 2.1s，随后淡出进入主界面 */
private const val SPLASH_ANIMATION_MILLIS = 2100
private const val EXIT_MILLIS = 380
private const val WORDMARK_START = 620f
private const val TAGLINE_START = 920f
