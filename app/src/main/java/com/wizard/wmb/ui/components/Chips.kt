package com.wizard.wmb.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardMotion
import com.wizard.wmb.ui.theme.WizardShape
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/**
 * 分类胶囊。选中反色底反色字，未选中中性底主文字色。
 * 视觉高度 36dp，触摸区域 48dp。
 */
@Composable
fun WizardChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val container by animateColorAsState(
        targetValue = if (selected) t.textPrimary else t.bgFill,
        animationSpec = WizardMotion.springSpec(),
        label = "chipContainer",
    )

    Box(
        modifier = modifier
            .height(48.dp)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .height(36.dp)
                .clip(WizardShape.pill)
                .background(container)
                .padding(horizontal = WizardSpace.sm),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = WizardType.label,
                color = if (selected) t.textInverse else t.textPrimary,
            )
        }
    }
}

/** 只读标签：中性底、次要文字色，用于展示规格，不响应点击 */
@Composable
fun WizardTag(text: String, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    Box(
        modifier = modifier
            .height(32.dp)
            .clip(WizardShape.pill)
            .background(t.bgFill)
            .padding(horizontal = WizardSpace.sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, style = WizardType.captionLarge, color = t.textSecondary)
    }
}


/**
 * 分段选择：三段平铺在一枚胶囊里，选中项反色。
 *
 * 用于互斥的少量选项（分流模式这类），比下拉菜单直观，切换不用再点开。
 */
@Composable
fun WizardSegmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(WizardShape.pill)
            .background(t.bgFill)
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val container by animateColorAsState(
                targetValue = if (selected) t.textPrimary else Color.Transparent,
                animationSpec = WizardMotion.springSpec(),
                label = "segment$index",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(WizardShape.pill)
                    .background(container)
                    .clickable { onSelect(index) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = WizardType.label,
                    color = if (selected) t.textInverse else t.textSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}
