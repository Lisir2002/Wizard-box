package com.wizard.wmb.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.wizard.wmb.R
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/**
 * 空状态：线条插画 + 标题 + 一句说明，可选一个次要行动。
 */
@Composable
fun WizardEmptyState(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    @DrawableRes illustration: Int = R.drawable.ic_empty_basket,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val t = LocalTokens.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = WizardSpace.lg, vertical = WizardSpace.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(illustration),
            contentDescription = null,
            // 插画是单色矢量，按当前主题着色，深浅两套底上都能看清
            colorFilter = ColorFilter.tint(t.textTertiary, BlendMode.SrcIn),
            modifier = Modifier.size(120.dp),
        )
        Spacer(modifier = Modifier.height(WizardSpace.md))
        Text(
            text = title,
            style = WizardType.headline,
            color = t.textPrimary,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        Text(
            text = description,
            style = WizardType.captionLarge,
            color = t.textSecondary,
            textAlign = TextAlign.Center,
        )
        if (actionText != null && onAction != null) {
            Spacer(modifier = Modifier.height(WizardSpace.md))
            WizardButton(
                text = actionText,
                onClick = onAction,
                style = WizardButtonStyle.Secondary,
            )
        }
    }
}
