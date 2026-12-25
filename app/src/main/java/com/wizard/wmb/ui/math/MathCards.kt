package com.wizard.wmb.ui.math

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.ui.chat.renderFormula
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType
import org.json.JSONObject
import kotlin.math.max

internal fun mathKindLabel(kind: String): String = when (kind) {
    "plot" -> "函数图象"
    "geometry2d" -> "平面几何"
    "solid" -> "三维立体"
    "chart" -> "数据图表"
    "verify" -> "校验结果"
    "table" -> "数据表"
    "steps" -> "推导步骤"
    else -> "计算结果"
}

private fun kindAccent(kind: String): Color = when (kind) {
    "plot" -> MathPalette[0]
    "geometry2d" -> MathPalette[1]
    "solid" -> MathPalette[4]
    "chart" -> MathPalette[2]
    "verify" -> MathPalette[1]
    "table" -> MathPalette[4]
    else -> MathPalette[5]
}

/**
 * 对话流中的数学产物卡片：默认折叠成一行摘要，展开后才显示图象/公式/表格，
 * 避免多张可视化卡片把整段对话撑得过长。点标题行展开或收起，点右侧全屏按钮直接进入完整画布。
 */
@Composable
internal fun MathArtifactCards(
    artifacts: List<String>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (artifacts.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        artifacts.forEachIndexed { index, raw ->
            key(index, raw) { MathArtifactCard(raw = raw, onOpen = onOpen) }
        }
    }
}

@Composable
private fun MathArtifactCard(
    raw: String,
    onOpen: (String) -> Unit,
) {
    val t = LocalTokens.current
    val env = remember(raw) { runCatching { JSONObject(raw) }.getOrNull() } ?: return
    val kind = env.optString("kind")
    val summary = env.optString("summary").trim()
    val latex = env.optString("latex").trim()
    val steps = env.optJSONArray("steps")
    val verification = env.optString("verification").trim()
    val spec = env.optJSONObject("spec")
    val data = env.optJSONObject("data")
    val visualSpec = spec.takeIf { kind in setOf("plot", "geometry2d", "solid", "chart") }
    val visual = visualSpec != null
    val accent = kindAccent(kind)
    val shape = RoundedCornerShape(18.dp)
    var expanded by remember(raw) { mutableStateOf(false) }
    val arrow by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(220),
        label = "mathCardArrow",
    )
    val meta = when {
        visual -> "交互视图"
        kind == "table" -> data?.optJSONArray("rows")?.length()?.let { "$it 行" }.orEmpty()
        steps != null && steps.length() > 0 -> "共 ${steps.length()} 步" + if (verification.isNotBlank()) " · 已校验" else ""
        verification.isNotBlank() -> "已附校验"
        else -> ""
    }
    val headerInteraction = remember { MutableInteractionSource() }
    val openInteraction = remember { MutableInteractionSource() }
    val openLabel = if (visual) "全屏交互" else "全屏查看"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .clip(shape)
            .background(t.bgSurface)
            .border(1.dp, t.border.copy(alpha = 0.55f), shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(interactionSource = headerInteraction, indication = null) { expanded = !expanded }
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(accent))
            }
            Spacer(Modifier.width(9.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = mathKindLabel(kind),
                        style = WizardType.captionLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = t.textSecondary,
                        maxLines = 1,
                    )
                    if (meta.isNotBlank()) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "· $meta",
                            style = WizardType.caption,
                            color = t.textTertiary,
                            maxLines = 1,
                        )
                    }
                }
                if (!expanded && summary.isNotBlank()) {
                    Spacer(Modifier.height(1.dp))
                    Text(
                        text = summary,
                        style = WizardType.captionLarge.copy(fontSize = 13.sp, lineHeight = 18.sp),
                        color = t.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WizardIcons.chevronDown,
                    contentDescription = if (expanded) "收起卡片" else "展开卡片",
                    tint = t.textTertiary,
                    modifier = Modifier.size(17.dp).graphicsLayer { rotationZ = arrow },
                )
            }
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(interactionSource = openInteraction, indication = null) { onOpen(raw) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WizardIcons.expand,
                    contentDescription = openLabel,
                    tint = t.textSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(animationSpec = tween(220)) + fadeIn(animationSpec = tween(180)),
            exit = shrinkVertically(animationSpec = tween(190)) + fadeOut(animationSpec = tween(120)),
        ) {
            Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        style = WizardType.bodyStrong.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        color = t.textPrimary,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (visualSpec != null) {
                    Spacer(Modifier.height(9.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(t.bgBase.copy(alpha = 0.52f))
                            .border(1.dp, t.border.copy(alpha = 0.35f), RoundedCornerShape(13.dp)),
                    ) {
                        when (kind) {
                            "plot" -> PlotView(spec = visualSpec, modifier = Modifier.fillMaxWidth().height(180.dp).padding(4.dp))
                            "geometry2d" -> Geometry2DView(spec = visualSpec, modifier = Modifier.fillMaxWidth().height(180.dp).padding(2.dp))
                            "solid" -> SolidView(spec = visualSpec, modifier = Modifier.fillMaxWidth().height(180.dp).padding(2.dp))
                            "chart" -> ChartView(spec = visualSpec, modifier = Modifier.fillMaxWidth().height(180.dp).padding(4.dp))
                        }
                    }
                } else if (latex.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    MathFormulaBlock(latex = latex, maxLinesHint = 2)
                } else if (kind == "table" && data != null) {
                    Spacer(Modifier.height(9.dp))
                    MathTruthTableView(data = data, dense = true, maxRows = 6)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (meta.isNotBlank()) meta else "展开查看完整内容",
                        style = WizardType.caption,
                        color = t.textTertiary,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onOpen(raw) }
                            .padding(start = 8.dp, end = 2.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(text = openLabel, style = WizardType.caption, color = accent)
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = WizardIcons.expand,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 卡片内的轻量公式展示；不绑定全屏预览，点击整个卡片进入数学全屏页。 */
@Composable
internal fun MathFormulaBlock(
    latex: String,
    modifier: Modifier = Modifier,
    fontSizeSp: Float = 16f,
    maxLinesHint: Int = 1,
) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(t.bgBase.copy(alpha = 0.42f))
            .padding(horizontal = 10.dp, vertical = if (maxLinesHint > 1) 10.dp else 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val sizePx = with(density) { fontSizeSp.sp.toPx() }
        val maxWidthPx = with(density) { maxWidth.toPx().toInt().coerceAtLeast(1) }
        val bitmap = remember(latex, sizePx, t.textPrimary, maxWidthPx) {
            renderFormula(latex, sizePx, t.textPrimary, maxWidthPx)
        }
        if (bitmap != null) {
            val bw = with(density) { bitmap.width.toDp() }
            val bh = with(density) { bitmap.height.toDp() }
            Image(
                bitmap = bitmap,
                contentDescription = "公式：$latex",
                modifier = Modifier.size(bw, bh),
                contentScale = ContentScale.Fit,
            )
        } else {
            Text(
                text = latex,
                style = WizardType.captionLarge.copy(fontFamily = FontFamily.Monospace, lineHeight = 20.sp),
                color = t.textSecondary,
                maxLines = max(2, maxLinesHint),
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
