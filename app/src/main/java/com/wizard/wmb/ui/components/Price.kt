package com.wizard.wmb.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextDecoration
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/**
 * 价格行：数字用衬线并放大一号、主文字色，¥ 符号小一号且为次要文字色。
 * 划线原价跟在右侧，用辅助字号。
 */
@Composable
fun WizardPrice(
    price: String,
    modifier: Modifier = Modifier,
    originalPrice: String? = null,
) {
    val t = LocalTokens.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(text = "¥", style = WizardType.priceSymbol, color = t.textSecondary)
        Text(text = price, style = WizardType.price, color = t.textPrimary)
        if (originalPrice != null) {
            Spacer(modifier = Modifier.width(WizardSpace.xs))
            Text(
                text = "¥$originalPrice",
                style = WizardType.caption,
                color = t.textTertiary,
                textDecoration = TextDecoration.LineThrough,
            )
        }
    }
}
