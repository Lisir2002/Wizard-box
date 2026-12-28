package com.wizard.wmb.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardMotion
import com.wizard.wmb.ui.theme.WizardShape
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.infoColor
import com.wizard.wmb.ui.theme.successColor

/** 衬线小标题，用于分组 */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    Text(
        text = text,
        style = WizardType.headline,
        color = t.textPrimary,
        modifier = modifier,
    )
}

/** 1dp 分割线，颜色统一用分割线令牌 */
@Composable
fun WizardDivider(modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    HorizontalDivider(
        modifier = modifier,
        thickness = 1.dp,
        color = t.divider,
    )
}

/**
 * 胶囊输入框。聚焦时描边换成聚焦灰，其余保持组件边框灰。
 */
@Composable
fun WizardTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    enabled: Boolean = true,
    /** 软键盘右下角动作，例如邮箱→下一步、密码→完成 */
    imeAction: ImeAction = ImeAction.Default,
    /** 触发 imeAction 时的回调；为空则交给系统默认行为 */
    onImeAction: (() -> Unit)? = null,
    /** 校验错误时描边用危险色，便于一眼定位问题字段 */
    isError: Boolean = false,
    /** 输入框右侧的附加按钮，例如显示 / 隐藏密钥 */
    trailing: (@Composable () -> Unit)? = null,
) {
    val t = LocalTokens.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val border by animateColorAsState(
        targetValue = when {
            isError -> t.dangerColor
            focused -> t.borderStrong
            else -> t.border
        },
        animationSpec = WizardMotion.springSpec(),
        label = "fieldBorder",
    )

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        textStyle = WizardType.body.copy(color = t.textPrimary),
        cursorBrush = SolidColor(t.textPrimary),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        keyboardActions = KeyboardActions(
            onDone = { onImeAction?.invoke() },
            onNext = { onImeAction?.invoke() },
            onGo = { onImeAction?.invoke() },
            onSend = { onImeAction?.invoke() },
            onSearch = { onImeAction?.invoke() },
        ),
        visualTransformation = visualTransformation,
        interactionSource = interactionSource,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(WizardShape.pill)
            .background(t.bgSurface)
            .border(1.dp, border, WizardShape.pill)
            .padding(horizontal = WizardSpace.md),
        decorationBox = { inner ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        Text(text = placeholder, style = WizardType.body, color = t.textTertiary)
                    }
                    inner()
                }
                if (trailing != null) trailing()
            }
        },
    )
}

/** 勾选框：描边圆 + 选中时主文字色勾 */
@Composable
fun WizardCheckbox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs),
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(WizardShape.pill)
                .border(
                    width = 1.5.dp,
                    color = if (checked) t.textPrimary else t.textSecondary,
                    shape = WizardShape.pill,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(
                    imageVector = WizardIcons.check,
                    contentDescription = null,
                    tint = t.textPrimary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        Text(text = label, style = WizardType.body, color = t.textPrimary)
    }
}

/**
 * 错误提示：危险色描边 + 危险色图标 + 主文字色文案，不靠颜色单独传递。
 */
@Composable
fun WizardErrorBanner(text: String, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(WizardShape.card)
            .border(1.dp, t.dangerColor, WizardShape.card)
            .padding(WizardSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs),
    ) {
        Icon(
            imageVector = WizardIcons.warning,
            contentDescription = null,
            tint = t.dangerColor,
            modifier = Modifier.size(20.dp),
        )
        Text(text = text, style = WizardType.body, color = t.textPrimary)
    }
}

/** 顶部轻提示：中性底、信息色描边胶囊，完成态图标用成功色 */
@Composable
fun WizardNotice(text: String, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    Row(
        modifier = modifier
            .clip(WizardShape.pill)
            .background(t.bgSurface)
            .border(1.dp, t.infoColor, WizardShape.pill)
            .padding(horizontal = WizardSpace.sm, vertical = WizardSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs),
    ) {
        Icon(
            imageVector = WizardIcons.check,
            contentDescription = null,
            tint = t.successColor,
            modifier = Modifier.size(16.dp),
        )
        Text(text = text, style = WizardType.captionLarge, color = t.textPrimary)
    }
}

/** 一行键值：左次要标签，右主文字值，用留白分隔 */
@Composable
fun WizardInfoRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: androidx.compose.ui.graphics.Color = LocalTokens.current.textPrimary,
) {
    val t = LocalTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = WizardSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = WizardType.body,
            color = t.textSecondary,
            maxLines = 1,
        )
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = value,
            style = WizardType.body,
            color = valueColor,
            maxLines = 1,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

/** 图标 + 文字的横向小项，用于流量明细 */
@Composable
fun WizardMetric(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = t.textSecondary,
            modifier = Modifier.size(14.dp),
        )
        Text(text = text, style = WizardType.caption, color = t.textSecondary)
    }
}

@Composable
fun WizardSpacerHeight(height: androidx.compose.ui.unit.Dp) {
    Spacer(modifier = Modifier.height(height))
}

@Composable
fun WizardSpacerWidth(width: androidx.compose.ui.unit.Dp) {
    Spacer(modifier = Modifier.width(width))
}
