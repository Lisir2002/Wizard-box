package com.wizard.wmb.ui.math

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType
import org.json.JSONObject

/**
 * 真值表/数据表的正式表格渲染。
 *
 * 不再用空格拼接伪表格：表头、列对齐、行底纹、真值徽标与结果图标都由布局负责，
 * 变量多时自动横向滚动；`maxRows` 用于卡片内的紧凑预览，完整页面传 null。
 */
@Composable
internal fun MathTruthTableView(
    data: JSONObject,
    modifier: Modifier = Modifier,
    dense: Boolean = false,
    maxRows: Int? = null,
) {
    val t = LocalTokens.current
    val vars = data.optJSONArray("variables") ?: return
    val rows = data.optJSONArray("rows") ?: return
    if (rows.length() == 0) return
    val shown = minOf(rows.length(), maxRows ?: rows.length())
    val shape = RoundedCornerShape(if (dense) 11.dp else 14.dp)
    val rowHeight: Dp = if (dense) 32.dp else 40.dp
    val headerHeight: Dp = if (dense) 30.dp else 36.dp
    val minCell: Dp = if (dense) 44.dp else 56.dp
    val resultCell: Dp = if (dense) 76.dp else 96.dp
    val fontSize = if (dense) 12.5.sp else 14.sp

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(t.bgBase.copy(alpha = 0.42f))
            .border(1.dp, t.border.copy(alpha = 0.5f), shape),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val needed = minCell * vars.length() + resultCell
            val tableWidth = maxOf(maxWidth, needed)
            val scroll = rememberScrollState()
            Box(modifier = Modifier.fillMaxWidth().horizontalScroll(scroll)) {
                Column(modifier = Modifier.width(tableWidth)) {
                    // 表头
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(headerHeight)
                            .background(t.bgFill.copy(alpha = 0.85f)),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (i in 0 until vars.length()) {
                            Text(
                                text = vars.optString(i),
                                style = WizardType.captionLarge.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = t.textSecondary,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Text(
                            text = "结果",
                            style = WizardType.captionLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = t.textSecondary,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.width(resultCell),
                        )
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(t.border.copy(alpha = 0.55f)))

                    for (i in 0 until shown) {
                        val row = rows.optJSONObject(i) ?: continue
                        val assign = row.optJSONObject("assignment") ?: continue
                        val value = row.optBoolean("value")
                        val rowBg = when {
                            !value -> t.status.danger.copy(alpha = 0.055f)
                            i % 2 == 1 -> t.textPrimary.copy(alpha = 0.025f)
                            else -> androidx.compose.ui.graphics.Color.Transparent
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(rowHeight)
                                .background(rowBg),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            for (k in 0 until vars.length()) {
                                val name = vars.optString(k)
                                val bit = assign.optBoolean(name)
                                Text(
                                    text = if (bit) "T" else "F",
                                    style = WizardType.captionLarge.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = fontSize,
                                    ),
                                    color = if (bit) t.textPrimary else t.textTertiary,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(
                                modifier = Modifier.width(resultCell),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val resultColor = if (value) t.status.success else t.status.danger
                                Box(
                                    modifier = Modifier
                                        .size(if (dense) 18.dp else 21.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(resultColor.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = if (value) WizardIcons.check else WizardIcons.close,
                                        contentDescription = null,
                                        tint = resultColor,
                                        modifier = Modifier.size(if (dense) 10.dp else 12.dp),
                                    )
                                }
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = if (value) "真" else "假",
                                    style = WizardType.captionLarge.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = fontSize,
                                    ),
                                    color = if (value) t.textPrimary else t.textSecondary,
                                    maxLines = 1,
                                )
                            }
                        }
                        if (i < shown - 1) {
                            Box(Modifier.fillMaxWidth().height(1.dp).background(t.border.copy(alpha = 0.28f)))
                        }
                    }
                }
            }
        }
        if (rows.length() > shown) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(t.border.copy(alpha = 0.3f)))
            Text(
                text = "其余 ${rows.length() - shown} 行 · 点开卡片进入全屏查看",
                style = WizardType.caption,
                color = t.textTertiary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp, horizontal = 10.dp),
            )
        }
    }
}