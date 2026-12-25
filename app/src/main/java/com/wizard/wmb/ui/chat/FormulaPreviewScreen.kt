package com.wizard.wmb.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.core.model.LatexSupport
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType
import ru.noties.jlatexmath.JLatexMathDrawable
import kotlin.math.min

/** 公式预览请求：保留原始 LaTeX 与行内 / 块级来源，用于全屏预览页展示。 */
internal data class FormulaPreviewRequest(
    val latex: String,
    val display: Boolean,
)

/** 由聊天页在根部提供，正文里的公式无需逐层透传即可打开全屏预览。 */
internal val LocalFormulaPreview = staticCompositionLocalOf<((FormulaPreviewRequest) -> Unit)?> { null }

/**
 * 公式全屏预览：矢量绘制、双指缩放 / 拖动平移 / 双击放大，底部常驻 LaTeX 源码与复制。
 * 解析失败时退化为可复制、可选取的原始 LaTeX，不会出现空白页。
 */
@Composable
internal fun FormulaPreviewScreen(
    request: FormulaPreviewRequest,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val latex = remember(request.latex) {
        LatexSupport.normalize(request.latex).ifBlank { request.latex }
    }
    BackHandler(onBack = onDismiss)
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val enterAlpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(180),
        label = "formulaPreviewEnter",
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(t.bgBase)
            .graphicsLayer { alpha = enterAlpha }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { change ->
                            if (!change.isConsumed) change.consume()
                        }
                    }
                }
            }
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WizardIcons.back,
                    contentDescription = "返回",
                    tint = t.textPrimary,
                    modifier = Modifier.size(21.dp),
                )
            }
            Spacer(Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "公式预览",
                    style = WizardType.bodyStrong.copy(fontSize = 17.sp, lineHeight = 23.sp),
                    color = t.textPrimary,
                    maxLines = 1,
                )
                Text(
                    text = if (request.display) "块级公式" else "行内公式",
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 1,
                )
            }
        }

        FormulaZoomCanvas(
            latex = latex,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )

        FormulaSourcePanel(
            latex = latex,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
        )
    }
}

@Composable
private fun FormulaZoomCanvas(
    latex: String,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    val baseSizePx = remember(density) { with(density) { 32.sp.toPx() } }
    val drawable = remember(latex, baseSizePx, t.textPrimary) {
        runCatching {
            JLatexMathDrawable.builder(latex)
                .textSize(baseSizePx)
                .color(t.textPrimary.toArgb())
                .padding(8)
                .build()
        }.getOrNull()
    }

    BoxWithConstraints(modifier = modifier.clipToBounds()) {
        val viewportW = constraints.maxWidth.toFloat()
        val viewportH = constraints.maxHeight.toFloat()
        val intrinsicW = drawable?.intrinsicWidth?.toFloat() ?: 0f
        val intrinsicH = drawable?.intrinsicHeight?.toFloat() ?: 0f
        val edgeInset = with(density) { 24.dp.toPx() }
        val fitScale = remember(drawable, viewportW, viewportH) {
            if (intrinsicW <= 0f || intrinsicH <= 0f) {
                1f
            } else {
                min(
                    1f,
                    min(
                        (viewportW - edgeInset * 2f) / intrinsicW,
                        (viewportH - edgeInset * 2f) / intrinsicH,
                    ),
                ).coerceAtLeast(0.04f)
            }
        }
        var scale by remember(drawable, viewportW, viewportH) { mutableStateOf(fitScale) }
        var offset by remember(drawable, viewportW, viewportH) { mutableStateOf(Offset.Zero) }

        fun clampOffset(candidate: Offset, atScale: Float): Offset {
            val maxX = ((intrinsicW * atScale - viewportW) / 2f).coerceAtLeast(0f)
            val maxY = ((intrinsicH * atScale - viewportH) / 2f).coerceAtLeast(0f)
            return Offset(
                candidate.x.coerceIn(-maxX, maxX),
                candidate.y.coerceIn(-maxY, maxY),
            )
        }

        val zoomed = scale > fitScale * 1.02f || offset != Offset.Zero
        val maxScale = 6f
        val dismissInteraction = remember { MutableInteractionSource() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(drawable, viewportW, viewportH, fitScale) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (scale > fitScale * 1.05f || offset != Offset.Zero) {
                                scale = fitScale
                                offset = Offset.Zero
                            } else {
                                scale = (fitScale * 2.4f).coerceAtMost(maxScale)
                                offset = Offset.Zero
                            }
                        },
                    )
                }
                .pointerInput(drawable, viewportW, viewportH, fitScale) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val oldScale = scale
                        val newScale = (oldScale * zoom).coerceIn(fitScale, maxScale)
                        val factor = newScale / oldScale
                        val cx = centroid.x - viewportW / 2f
                        val cy = centroid.y - viewportH / 2f
                        val raw = Offset(
                            (offset.x - cx) * factor + cx + pan.x,
                            (offset.y - cy) * factor + cy + pan.y,
                        )
                        scale = newScale
                        offset = clampOffset(raw, newScale)
                    }
                },
        ) {
            if (drawable != null) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawIntoCanvas { canvas ->
                        val native = canvas.nativeCanvas
                        native.save()
                        native.translate(viewportW / 2f + offset.x, viewportH / 2f + offset.y)
                        native.scale(scale, scale)
                        native.translate(-intrinsicW / 2f, -intrinsicH / 2f)
                        drawable.setBounds(0, 0, intrinsicW.toInt(), intrinsicH.toInt())
                        drawable.draw(native)
                        native.restore()
                    }
                }
            } else {
                Text(
                    text = latex,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    style = WizardType.body.copy(fontFamily = FontFamily.Monospace),
                    color = t.textPrimary,
                )
            }
        }

        Text(
            text = "双指缩放 · 拖动平移 · 双击切换缩放",
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 10.dp),
            style = WizardType.caption,
            color = t.textTertiary,
        )

        AnimatedVisibility(
            visible = zoomed,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(120)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 8.dp, end = 14.dp),
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(t.bgFill)
                    .border(1.dp, t.border.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
                    .clickable(
                        interactionSource = dismissInteraction,
                        indication = null,
                    ) {
                        scale = fitScale
                        offset = Offset.Zero
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = WizardIcons.refresh,
                    contentDescription = null,
                    tint = t.textSecondary,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = "重置",
                    style = WizardType.caption,
                    color = t.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun FormulaSourcePanel(
    latex: String,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val context = LocalContext.current
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(t.bgSurface)
            .border(1.dp, t.border.copy(alpha = 0.5f), shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "LaTeX 源码",
                modifier = Modifier.weight(1f),
                style = WizardType.captionLarge.copy(fontWeight = FontWeight.Medium),
                color = t.textSecondary,
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(t.bgFill)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { copyLatex(context, latex) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = WizardIcons.copy,
                    contentDescription = null,
                    tint = t.textSecondary,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = "复制",
                    style = WizardType.caption,
                    color = t.textSecondary,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 112.dp)
                .horizontalScroll(rememberScrollState())
                .verticalScroll(rememberScrollState()),
        ) {
            SelectionContainer {
                Text(
                    text = latex,
                    style = WizardType.captionLarge.copy(
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 20.sp,
                    ),
                    color = t.textPrimary,
                    softWrap = false,
                )
            }
        }
    }
}

private fun copyLatex(context: Context, latex: String) {
    runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("LaTeX", latex))
        Toast.makeText(context, "已复制 LaTeX 源码", Toast.LENGTH_SHORT).show()
    }
}