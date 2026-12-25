package com.wizard.wmb.ui.math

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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
 * 对话流中的数学产物卡片：低干扰的一行摘要 + 可选缩略图/公式，
 * 点击后进入全屏交互画布或完整推导页。
 */
@Composable
internal fun MathArtifactCards(
    artifacts: List<String>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (artifacts.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        artifacts.forEach { raw ->
            val env = remember(raw) { runCatching { JSONObject(raw) }.getOrNull() } ?: return@forEach
            val kind = env.optString("kind")
            val summary = env.optString("summary").trim()
            val latex = env.optString("latex").trim()
            val steps = env.optJSONArray("steps")
            val verification = env.optString("verification").trim()
            val spec = env.optJSONObject("spec")
            val accent = kindAccent(kind)
            val shape = RoundedCornerShape(18.dp)
            val interaction = remember { MutableInteractionSource() }
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(LocalTokens.current.bgSurface)
                    .border(1.dp, LocalTokens.current.border.copy(alpha = 0.55f), shape)
                    .clickable(interactionSource = interaction, indication = null) { onOpen(raw) }
                    .padding(horizontal = 12.dp, vertical = 11.dp),
            ) {
                val t = LocalTokens.current
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(accent))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = mathKindLabel(kind),
                        style = WizardType.captionLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = t.textSecondary,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    Text(
                        text = if (kind in setOf("plot", "geometry2d", "solid", "chart")) "全屏交互" else "完整查看",
                        style = WizardType.caption,
                        color = t.textTertiary,
                        maxLines = 1,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = WizardIcons.expand,
                        contentDescription = "打开全屏查看",
                        tint = t.textTertiary,
                        modifier = Modifier.size(14.dp),
                    )
                }
                if (summary.isNotBlank()) {
                    Spacer(Modifier.height(7.dp))
                    Text(
                        text = summary,
                        style = WizardType.bodyStrong.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        color = t.textPrimary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (kind in setOf("plot", "geometry2d", "solid", "chart") && spec != null) {
                    Spacer(Modifier.height(9.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(168.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(t.bgBase.copy(alpha = 0.52f))
                            .border(1.dp, t.border.copy(alpha = 0.35f), RoundedCornerShape(13.dp)),
                    ) {
                        when (kind) {
                            "plot" -> PlotView(spec = spec, modifier = Modifier.fillMaxWidth().height(168.dp).padding(4.dp))
                            "geometry2d" -> Geometry2DView(spec = spec, modifier = Modifier.fillMaxWidth().height(168.dp).padding(2.dp))
                            "solid" -> SolidView(spec = spec, modifier = Modifier.fillMaxWidth().height(168.dp).padding(2.dp))
                            "chart" -> ChartView(spec = spec, modifier = Modifier.fillMaxWidth().height(168.dp).padding(4.dp))
                        }
                    }
                } else if (latex.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    MathFormulaBlock(latex = latex, maxLinesHint = 2)
                } else if (kind == "table") {
                    MathTruthTablePreview(env)
                }
                if (steps != null && steps.length() > 0 && kind !in setOf("plot", "geometry2d", "solid", "chart")) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "共 ${steps.length()} 步推导" + if (verification.isNotBlank()) " · 已附校验" else "",
                        style = WizardType.caption,
                        color = t.textTertiary,
                        maxLines = 1,
                    )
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

@Composable
private fun MathTruthTablePreview(env: JSONObject) {
    val t = LocalTokens.current
    val data = env.optJSONObject("data") ?: return
    val vars = data.optJSONArray("variables") ?: return
    val rows = data.optJSONArray("rows") ?: return
    val shown = minOf(rows.length(), 6)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(t.bgBase.copy(alpha = 0.42f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val header = (0 until vars.length()).joinToString("    ") { vars.optString(it) } + "  │  结果"
        Text(text = header, style = WizardType.captionLarge.copy(fontFamily = FontFamily.Monospace), color = t.textSecondary)
        for (i in 0 until shown) {
            val row = rows.optJSONObject(i) ?: continue
            val assign = row.optJSONObject("assignment") ?: continue
            val line = (0 until vars.length()).joinToString("    ") { k ->
                val name = vars.optString(k)
                if (assign.optBoolean(name)) "T" else "F"
            } + "  │  " + if (row.optBoolean("value")) "T ✓" else "F ✗"
            Text(
                text = line,
                style = WizardType.captionLarge.copy(fontFamily = FontFamily.Monospace),
                color = if (row.optBoolean("value")) t.textPrimary else t.textSecondary,
            )
        }
        if (rows.length() > shown) {
            Text(text = "… 其余 ${rows.length() - shown} 行", style = WizardType.caption, color = t.textTertiary)
        }
    }
}