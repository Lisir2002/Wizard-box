package com.wizard.wmb.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardMotion
import com.wizard.wmb.ui.theme.WizardShape
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

enum class WizardButtonStyle {
    /** 反色底、反色字：页面唯一的主行动 */
    Primary,

    /** 中性底、主文字色：次要行动 */
    Secondary,

    /** 透明底、描边、主文字色：并列的弱行动 */
    Outline,
}

/**
 * 胶囊按钮。圆角等于高度的一半，可点区域不小于 48dp。
 * 按下反馈只保留 0.97 的缩放，不叠加涟漪。
 */
@Composable
fun WizardButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: WizardButtonStyle = WizardButtonStyle.Primary,
    enabled: Boolean = true,
    horizontalPadding: Dp = WizardSpace.md,
    /** 显示转圈并忽略文字状态，用于登录等需要明确进行中反馈的动作 */
    loading: Boolean = false,
) {
    val t = LocalTokens.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) WizardMotion.PressScale else 1f,
        animationSpec = WizardMotion.springSpec(),
        label = "buttonPressScale",
    )

    val container = when (style) {
        WizardButtonStyle.Primary -> t.textPrimary
        WizardButtonStyle.Secondary -> t.bgFill
        WizardButtonStyle.Outline -> Color.Transparent
    }
    val content = when (style) {
        WizardButtonStyle.Primary -> t.textInverse
        WizardButtonStyle.Secondary -> t.textPrimary
        WizardButtonStyle.Outline -> t.textPrimary
    }

    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(WizardShape.pill)
            .background(if (enabled || loading) container else t.bgFill)
            .then(
                if (style == WizardButtonStyle.Outline) {
                    Modifier.border(1.dp, if (enabled || loading) t.borderStrong else t.border, WizardShape.pill)
                } else {
                    Modifier
                }
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = if (enabled || loading) content else t.textDisabled,
                    strokeWidth = 2.dp,
                )
                Spacer(modifier = Modifier.width(WizardSpace.xs))
                Text(
                    text = text,
                    style = WizardType.label,
                    color = if (enabled || loading) content else t.textDisabled,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Text(
                text = text,
                style = WizardType.label,
                color = if (enabled || loading) content else t.textDisabled,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 线性图标按钮：48dp 触摸区域，图标 24dp。
 * 图标统一用描边风格，不填色。
 */
@Composable
fun WizardIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = LocalTokens.current.textPrimary,
) {
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(WizardShape.pill)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
    }
}
