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

private data class MathArtifactEntry(val raw: String, val env: JSONObject)

private sealed interface MathCardItem {
    data class Single(val entry: MathArtifactEntry) : MathCardItem
    data class Group(val kind: String, val entries: List<MathArtifactEntry>) : MathCardItem
}

/** 图形类卡片保留独立视觉；其余文本型结果（计算结果 / 推导步骤 / 校验结果 / 数据表 / 未来新类型）同类型多张即合并。 */
internal fun isGroupableMathKind(kind: String): Boolean =
    kind !in setOf("plot", "geometry2d", "solid", "chart")

private fun buildMathCardItems(artifacts: List<String>): List<MathCardItem> {
    val entries = artifacts.mapNotNull { raw ->
        runCatching { JSONObject(raw) }.getOrNull()?.let { MathArtifactEntry(raw, it) }
    }
    val grouped = LinkedHashMap<String, MutableList<MathArtifactEntry>>()
    entries.forEach { entry ->
        val kind = entry.env.optString("kind")
        if (isGroupableMathKind(kind)) grouped.getOrPut(kind) { mutableListOf() }.add(entry)
    }
    val emitted = mutableSetOf<String>()
    val result = mutableListOf<MathCardItem>()
    entries.forEach { entry ->
        val kind = entry.env.optString("kind")
        if (isGroupableMathKind(kind)) {
            if (emitted.add(kind)) {
                val list = grouped[kind].orEmpty()
                if (list.size > 1) {
                    result += MathCardItem.Group(kind, list)
                } else {
                    list.firstOrNull()?.let { result += MathCardItem.Single(it) }
                }
            }
        } else {
            result += MathCardItem.Single(entry)
        }
    }
    return result
}

/**
 * 对话流中的数学产物卡片：默认折叠成一行摘要，展开后才显示图象/公式/表格，
 * 避免多张可视化卡片把整段对话撑得过长。点标题行展开或收起，点右侧全屏按钮直接进入完整画布。
 * 所有文本型结果同类型超过一张时自动合并为一张可展开的列表卡，折叠时也保留前两项关键摘要。
 */
@Composable
internal fun MathArtifactCards(
    artifacts: List<String>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (artifacts.isEmpty()) return
    val items = remember(artifacts) { buildMathCardItems(artifacts) }
    if (items.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { item ->
            when (item) {
                is MathCardItem.Single -> key("single", item.entry.raw) {
                    MathArtifactCard(raw = item.entry.raw, parsed = item.entry.env, onOpen = onOpen)
                }
                is MathCardItem.Group -> key("group", item.kind, item.entries.first().raw, item.entries.size) {
                    MathArtifactGroupCard(kind = item.kind, entries = item.entries, onOpen = onOpen)
                }
            }
        }
    }
}

private fun entrySummary(kind: String, env: JSONObject): String {
    val summary = env.optString("summary").trim()
    if (summary.isNotBlank()) return summary
    val latex = env.optString("latex").trim()
    if (latex.isNotBlank()) return latex
    return mathKindLabel(kind)
}

/** 每类结果给出一行有信息量的补充说明：数值给近似值，步骤给步数/校验，验证给方法，表格给行数。 */
private fun entryDetail(kind: String, env: JSONObject): String {
    val data = env.optJSONObject("data")
    val verification = env.optString("verification").trim()
    val steps = env.optJSONArray("steps")?.length() ?: 0
    return when (kind) {
        "verify" -> data?.optString("method").orEmpty().trim().ifBlank { verification }
        "value" -> {
            val valueText = data?.optString("value_text").orEmpty().trim()
            val expression = data?.optString("expression").orEmpty().trim()
            val approx = valueText.substringAfter("≈", "").trim()
            when {
                approx.isNotBlank() -> "≈ $approx"
                valueText.isNotBlank() -> "结果：$valueText"
                expression.isNotBlank() -> "表达式：$expression"
                verification.isNotBlank() -> verification
                else -> ""
            }
        }
        "table" -> data?.optJSONArray("rows")?.length()?.let { "$it 行数据" }.orEmpty()
        else -> buildList {
            if (steps > 0) add("共 $steps 步")
            if (verification.isNotBlank()) add("已校验")
        }.joinToString(" · ")
    }
}

private fun summaryFamily(summaries: List<String>): String {
    if (summaries.isEmpty()) return ""
    val prefixes = summaries.map { summary ->
        summary.takeWhile { it != '：' && it != ':' }.trim()
    }
    if (prefixes.any { it.isEmpty() || it.length > 8 }) return ""
    return if (prefixes.toSet().size == 1) prefixes.first() else ""
}

private fun verifyPassed(env: JSONObject): Boolean? {
    val passed = env.optJSONObject("data")?.let { if (it.has("passed")) it.optBoolean("passed") else null }
    if (passed != null) return passed
    val summary = env.optString("summary").trim()
    return when {
        summary.startsWith("✓") -> true
        summary.startsWith("✗") -> false
        else -> null
    }
}

@Composable
private fun MathArtifactGroupCard(
    kind: String,
    entries: List<MathArtifactEntry>,
    onOpen: (String) -> Unit,
) {
    val t = LocalTokens.current
    val accent = kindAccent(kind)
    val shape = RoundedCornerShape(18.dp)
    var expanded by remember(entries.first().raw, entries.size) { mutableStateOf(false) }
    val arrow by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(220),
        label = "mathGroupArrow",
    )
    val verifiedCount = entries.count { it.env.optString("verification").trim().isNotEmpty() }
    val passedCount = entries.count { verifyPassed(it.env) == true }
    val failedCount = entries.count { verifyPassed(it.env) == false }
    val meta = if (kind == "verify") {
        buildString {
            append("共 ${entries.size} 项")
            when {
                failedCount > 0 -> append(" · $failedCount 项未通过")
                passedCount == entries.size -> append(" · 全部通过")
                passedCount > 0 -> append(" · $passedCount 项通过")
            }
        }
    } else {
        buildString {
            append("共 ${entries.size} 项")
            when {
                verifiedCount == entries.size -> append(" · 已校验")
                verifiedCount > 0 -> append(" · $verifiedCount 项已校验")
            }
        }
    }
    val family = summaryFamily(entries.map { entrySummary(kind, it.env) })
    val subtitle = when {
        kind == "verify" -> buildString {
            append("${passedCount}/${entries.size} 项校验通过")
            if (failedCount > 0) append(" · ${failedCount} 项未通过")
        }
        family.isNotBlank() && family != mathKindLabel(kind) -> "$family · ${entries.size} 项"
        kind == "value" -> "表达式与数值结果"
        kind == "table" -> "数据表结果"
        else -> "轻量结果预览"
    }
    val expandHint = when (kind) {
        "verify" -> "展开全部 ${entries.size} 项 · 点按结果全屏查看依据"
        "value" -> "展开全部 ${entries.size} 项 · 点按结果全屏查看"
        "table" -> "展开全部 ${entries.size} 项 · 点按结果全屏查看表格"
        else -> "展开全部 ${entries.size} 项 · 点按结果全屏查看推导"
    }
    val previewCount = if (entries.size >= 3) 2 else 1
    val headerInteraction = remember { MutableInteractionSource() }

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
                .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 6.dp),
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
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = mathKindLabel(kind),
                    style = WizardType.captionLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = t.textSecondary,
                    maxLines = 1,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "· $meta",
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WizardIcons.chevronDown,
                    contentDescription = if (expanded) "收起列表" else "展开列表",
                    tint = t.textTertiary,
                    modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = arrow },
                )
            }
        }

        if (!expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = subtitle,
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                entries.take(previewCount).forEachIndexed { index, entry ->
                    val summary = entrySummary(kind, entry.env)
                    val detail = entryDetail(kind, entry.env)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onOpen(entry.raw) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(accent.copy(alpha = 0.11f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = (index + 1).toString(),
                                style = WizardType.caption.copy(
                                    fontSize = 10.sp,
                                    lineHeight = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = accent,
                            )
                        }
                        Spacer(Modifier.width(7.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = summary,
                                style = WizardType.captionLarge.copy(
                                    fontSize = 12.5.sp,
                                    lineHeight = 17.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = t.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (detail.isNotBlank()) {
                                Text(
                                    text = detail,
                                    style = WizardType.caption.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                                    color = t.textTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            imageVector = WizardIcons.expand,
                            contentDescription = "全屏查看第 ${index + 1} 项",
                            tint = t.textTertiary.copy(alpha = 0.75f),
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { expanded = true }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = expandHint,
                        style = WizardType.caption.copy(fontSize = 11.5.sp),
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = WizardIcons.chevronDown,
                        contentDescription = null,
                        tint = accent.copy(alpha = 0.8f),
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(animationSpec = tween(220)) + fadeIn(animationSpec = tween(180)),
            exit = shrinkVertically(animationSpec = tween(190)) + fadeOut(animationSpec = tween(120)),
        ) {
            Column(modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp)) {
                entries.forEachIndexed { index, entry ->
                    val env = entry.env
                    val summary = entrySummary(kind, env)
                    val detail = entryDetail(kind, env)
                    val passed = verifyPassed(env)
                    val rowAccent = when {
                        kind == "verify" && passed == false -> t.status.danger
                        kind == "verify" && passed == true -> t.status.success
                        else -> accent
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onOpen(entry.raw) }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(rowAccent.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = (index + 1).toString(),
                                style = WizardType.caption.copy(fontWeight = FontWeight.SemiBold),
                                color = rowAccent,
                            )
                        }
                        Spacer(Modifier.width(9.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = summary,
                                style = WizardType.captionLarge.copy(
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = t.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (detail.isNotBlank()) {
                                Spacer(Modifier.height(1.dp))
                                Text(
                                    text = detail,
                                    style = WizardType.caption.copy(fontSize = 11.sp, lineHeight = 15.sp),
                                    color = t.textTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            imageVector = WizardIcons.expand,
                            contentDescription = "全屏查看第 ${index + 1} 项",
                            tint = t.textTertiary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                    if (index != entries.lastIndex) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 41.dp, end = 6.dp)
                                .height(1.dp)
                                .background(t.border.copy(alpha = 0.28f)),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MathArtifactCard(
    raw: String,
    onOpen: (String) -> Unit,
    parsed: JSONObject? = null,
) {
    val t = LocalTokens.current
    val env = parsed ?: remember(raw) { runCatching { JSONObject(raw) }.getOrNull() } ?: return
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
