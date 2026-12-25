package com.wizard.wmb.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.LruCache
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.core.model.LatexSupport
import com.wizard.wmb.core.model.MarkdownBlock
import com.wizard.wmb.core.model.MarkdownInline
import com.wizard.wmb.core.model.MarkdownParser
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType
import ru.noties.jlatexmath.JLatexMathDrawable

/**
 * 聊天正文的 Markdown 渲染：标题、段落、粗体斜体、删除线、行内代码、列表、引用、表格、
 * 分隔线、代码块，以及 $$ / \[ 公式块与 $...$ / \(...\) 行内公式。公式由 JLatexMath
 * 画成位图，按当前文字颜色渲染，超出可用宽度时等比缩小；解析失败会退回原始 LaTeX。
 */
@Composable
internal fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    baseStyle: TextStyle = WizardType.body,
    color: Color = LocalTokens.current.textPrimary,
    compact: Boolean = false,
) {
    // 模型思考/正文偶尔会漏掉 `$...$` 定界符，渲染前把裸 LaTeX 包成公式；复制仍使用原始文本。
    val prepared = remember(markdown) {
        LatexSupport.stripProofEndMarkers(LatexSupport.wrapBareLatex(markdown))
    }
    val blocks = remember(prepared) { MarkdownParser.parse(prepared) }
    if (blocks.isEmpty()) {
        if (prepared.isNotBlank()) {
            Text(text = prepared, style = baseStyle, color = color, modifier = modifier)
        }
        return
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 7.dp),
    ) {
        blocks.forEach { block -> MarkdownBlockView(block, baseStyle, color, compact) }
    }
}

@Composable
private fun MarkdownBlockView(
    block: MarkdownBlock,
    baseStyle: TextStyle,
    color: Color,
    compact: Boolean,
) {
    val t = LocalTokens.current
    when (block) {
        is MarkdownBlock.Heading -> {
            val factor = when (block.level) {
                1 -> 1.3f
                2 -> 1.18f
                else -> 1.08f
            }
            val style = baseStyle.copy(
                fontSize = (baseStyle.fontSize.value * factor).sp,
                lineHeight = (baseStyle.fontSize.value * factor * 1.42f).sp,
                fontWeight = FontWeight.Bold,
            )
            InlineMarkdown(text = block.text, style = style, color = color)
        }

        is MarkdownBlock.Paragraph -> InlineMarkdown(text = block.text, style = baseStyle, color = color)

        is MarkdownBlock.Quote -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        drawRect(
                            color = t.border,
                            topLeft = Offset.Zero,
                            size = Size(2.dp.toPx(), size.height),
                        )
                    }
                    .padding(start = 10.dp),
            ) {
                InlineMarkdown(
                    text = block.text,
                    style = baseStyle,
                    color = t.textSecondary,
                )
            }
        }

        is MarkdownBlock.ListBlock -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                block.items.forEachIndexed { index, item ->
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .width(20.dp)
                                .padding(top = 10.dp),
                        ) {
                            if (block.ordered) {
                                Text(
                                    text = (index + 1).toString() + ".",
                                    style = WizardType.captionLarge,
                                    color = t.textTertiary,
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(t.textTertiary),
                                )
                            }
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            InlineMarkdown(text = item, style = baseStyle, color = color)
                        }
                    }
                }
            }
        }

        is MarkdownBlock.Table -> MarkdownTableView(block, baseStyle, color, compact)
        is MarkdownBlock.CodeBlock -> CodeBlockView(block)
        is MarkdownBlock.Formula -> FormulaBlock(block.latex, color)
        MarkdownBlock.Divider -> Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(t.bgFill),
        )
    }
}

/** 行内文字：粗体、斜体、行内代码与行内公式；公式按文字高度渲染成行内占位内容 */
@Composable
internal fun InlineMarkdown(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Start,
) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val onPreview = LocalFormulaPreview.current
    val tokens = remember(text) { MarkdownParser.parseInline(text) }
    val formulas = remember(tokens) {
        tokens.filterIsInstance<MarkdownInline.Formula>().map { it.latex to it.display }
    }
    if (formulas.isEmpty()) {
        val annotated = remember(tokens, style, color, t.bgFill) {
            buildInlineAnnotated(tokens, style, t.bgFill, emptyList())
        }
        Text(text = annotated, style = style, color = color, modifier = modifier, textAlign = textAlign)
        return
    }
    val textSizePx = with(density) { style.fontSize.toPx() }
    val maxWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }.toInt()
    val bitmaps = remember(formulas, textSizePx, color, maxWidthPx) {
        formulas.map { (latex, display) ->
            // 行内公式限制最大高度：积分上下限、分式等高大结构按比例缩小，避免把整段撑成稀疏行距
            val maxHeightPx = (textSizePx * if (display) 2.8f else 2.35f).toInt().coerceAtLeast(1)
            renderFormula(
                latex,
                textSizePx * if (display) 1.3f else 1.12f,
                color,
                maxWidthPx,
                maxHeightPx,
            )
        }
    }
    // 行内公式占位高于默认行高时同步放大行高，否则上下行会与积分/分式位图重叠
    val tallestFormulaSp = bitmaps.filterNotNull().maxOfOrNull { with(density) { it.height.toSp().value } } ?: 0f
    val baseLineHeight = style.lineHeight.value.takeIf { it.isFinite() } ?: 0f
    val adjustedStyle = if (tallestFormulaSp > baseLineHeight) {
        style.copy(lineHeight = (tallestFormulaSp + 3f).sp)
    } else {
        style
    }
    val inlineContent = buildMap {
        var index = 0
        tokens.forEach { token ->
            if (token is MarkdownInline.Formula) {
                val bitmap = bitmaps.getOrNull(index)
                if (bitmap != null) {
                    val id = "formula_" + index
                    val width = with(density) { bitmap.width.toSp() }
                    val height = with(density) { bitmap.height.toSp() }
                    put(
                        id,
                        InlineTextContent(
                            Placeholder(
                                width = width,
                                height = height,
                                placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                            ),
                        ) {
                            val interaction = remember { MutableInteractionSource() }
                            val pressed by interaction.collectIsPressedAsState()
                            val alpha by animateFloatAsState(
                                targetValue = if (pressed) 0.55f else 1f,
                                animationSpec = tween(110),
                                label = "inlineFormulaPress",
                            )
                            val previewable = onPreview != null
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .then(
                                        if (previewable) {
                                            Modifier.clickable(
                                                interactionSource = interaction,
                                                indication = null,
                                            ) {
                                                onPreview?.invoke(
                                                    FormulaPreviewRequest(
                                                        latex = token.latex,
                                                        display = token.display,
                                                    ),
                                                )
                                            }
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .drawBehind {
                                        if (previewable) {
                                            val lineColor = t.textTertiary.copy(alpha = 0.72f)
                                            drawLine(
                                                color = lineColor,
                                                start = Offset(1.dp.toPx(), size.height - 1.dp.toPx()),
                                                end = Offset(size.width - 1.dp.toPx(), size.height - 1.dp.toPx()),
                                                strokeWidth = 1.dp.toPx(),
                                                pathEffect = PathEffect.dashPathEffect(
                                                    floatArrayOf(1.5.dp.toPx(), 2.5.dp.toPx()),
                                                ),
                                            )
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    bitmap = bitmap,
                                    contentDescription = "公式：" + token.latex,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer { this.alpha = alpha },
                                    contentScale = ContentScale.Fit,
                                )
                            }
                        },
                    )
                }
                index++
            }
        }
    }
    val annotated = remember(tokens, adjustedStyle, color, t.bgFill, bitmaps) {
        buildInlineAnnotated(tokens, adjustedStyle, t.bgFill, bitmaps)
    }
    Text(
        text = annotated,
        modifier = modifier,
        style = adjustedStyle,
        color = color,
        textAlign = textAlign,
        inlineContent = inlineContent,
    )
}

/**
 * 把行内片段拼成 AnnotatedString：代码与行内公式的位置依赖 bitmaps 是否存在，
 * 渲染失败的公式退回等宽 LaTeX 源码。
 */
private fun buildInlineAnnotated(
    tokens: List<MarkdownInline>,
    style: TextStyle,
    codeBackground: Color,
    bitmaps: List<ImageBitmap?>,
): AnnotatedString {
    val builder = AnnotatedString.Builder()
    var formulaIndex = 0
    tokens.forEach { token ->
        when (token) {
            is MarkdownInline.Text -> {
                val start = builder.length
                builder.append(token.text)
                if (token.code) {
                    builder.addStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = (style.fontSize.value * 0.92f).sp,
                            background = codeBackground,
                        ),
                        start = start,
                        end = builder.length,
                    )
                } else {
                    var span = SpanStyle()
                    if (token.bold) span = span.copy(fontWeight = FontWeight.SemiBold)
                    if (token.italic) span = span.copy(fontStyle = FontStyle.Italic)
                    if (token.strike) span = span.copy(textDecoration = TextDecoration.LineThrough)
                    if (token.bold || token.italic || token.strike) {
                        builder.addStyle(span, start = start, end = builder.length)
                    }
                }
            }

            is MarkdownInline.Formula -> {
                val bitmap = bitmaps.getOrNull(formulaIndex)
                if (bitmap != null) {
                    builder.appendInlineContent("formula_" + formulaIndex, token.latex)
                } else {
                    val delimiter = if (token.display) "$$" else "\$"
                    builder.append(delimiter + token.latex + delimiter)
                }
                formulaIndex++
            }
        }
    }
    return builder.toAnnotatedString()
}

/** 独立成段的公式：轻量可点卡片，宽度不够时等比缩小，右上角提示可全屏预览 */
@Composable
private fun FormulaBlock(latex: String, color: Color) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    val onPreview = LocalFormulaPreview.current
    if (latex.isBlank()) return
    val previewable = onPreview != null
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(14.dp)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(shape)
            .background(if (pressed) t.bgFill else t.bgSurface.copy(alpha = 0.55f))
            .border(
                width = 1.dp,
                color = t.border.copy(alpha = if (pressed) 0.7f else 0.42f),
                shape = shape,
            )
            .then(
                if (previewable) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = null,
                    ) {
                        onPreview?.invoke(FormulaPreviewRequest(latex = latex, display = true))
                    }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        val sizePx = with(density) { (WizardType.body.fontSize.value * 1.3f).sp.toPx() }
        val sideReserve = if (previewable) 26.dp else 2.dp
        val maxWidthPx = with(density) {
            (constraints.maxWidth - sideReserve.toPx() * 2f).toInt().coerceAtLeast(1)
        }
        val bitmap = remember(latex, sizePx, color, maxWidthPx) {
            renderFormula(latex, sizePx, color, maxWidthPx)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = sideReserve),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                val width = with(density) { bitmap.width.toDp() }
                val height = with(density) { bitmap.height.toDp() }
                Image(
                    bitmap = bitmap,
                    contentDescription = "公式：" + latex,
                    modifier = Modifier.size(width, height),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text(
                    text = latex,
                    style = WizardType.caption.copy(fontFamily = FontFamily.Monospace),
                    color = t.textTertiary,
                )
            }
        }
        if (previewable) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(t.bgFill.copy(alpha = 0.92f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WizardIcons.expand,
                    contentDescription = "预览公式",
                    tint = t.textTertiary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/** 代码块：顶上语言标签与复制按钮，下面等宽文字可横向滚动 */
@Composable
private fun CodeBlockView(block: MarkdownBlock.CodeBlock) {
    val t = LocalTokens.current
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(t.bgSurface),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = block.language.ifBlank { "代码" },
                style = WizardType.caption,
                color = t.textTertiary,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { copyCode(context, block.code) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WizardIcons.copy,
                    contentDescription = "复制代码",
                    tint = t.textSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
        ) {
            Text(
                text = block.code,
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

private fun copyCode(context: Context, code: String) {
    runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("代码", code))
        Toast.makeText(context, "已复制代码", Toast.LENGTH_SHORT).show()
    }
}

// —— 公式位图 ——

private val formulaCache = object : LruCache<String, ImageBitmap>(64) {}

/**
 * 用 JLatexMath 把一段 LaTeX 画成位图：按给定像素字号渲染，超出可用宽度时等比缩小。
 * 相同（公式、字号、颜色、最大宽度）的结果会缓存，滚动回看时不会重复排版。
 */
internal fun renderFormula(
    rawLatex: String,
    sizePx: Float,
    color: Color,
    maxWidthPx: Int,
    maxHeightPx: Int = 0,
): ImageBitmap? {
    val latex = LatexSupport.normalize(rawLatex)
    if (latex.isEmpty()) return null
    val key = latex + "|" + sizePx.toInt() + "|" + color.toArgb() + "|" + maxWidthPx + "|" + maxHeightPx
    formulaCache.get(key)?.let { return it }
    val result = runCatching {
        val drawable = JLatexMathDrawable.builder(latex)
            .textSize(sizePx)
            .color(color.toArgb())
            .padding(4)
            .build()
        val intrinsicWidth = drawable.intrinsicWidth
        val intrinsicHeight = drawable.intrinsicHeight
        if (intrinsicWidth <= 0 || intrinsicHeight <= 0) return@runCatching null
        val limit = if (maxWidthPx > 0) maxWidthPx else intrinsicWidth
        var scale = if (intrinsicWidth > limit) limit.toFloat() / intrinsicWidth else 1f
        if (maxHeightPx > 0 && intrinsicHeight * scale > maxHeightPx) {
            scale = minOf(scale, maxHeightPx.toFloat() / intrinsicHeight)
        }
        val width = (intrinsicWidth * scale).toInt().coerceAtLeast(1)
        val height = (intrinsicHeight * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        bitmap.asImageBitmap()
    }.getOrNull()
    if (result != null) formulaCache.put(key, result)
    return result
}
