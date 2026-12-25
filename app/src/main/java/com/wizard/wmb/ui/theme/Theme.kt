package com.wizard.wmb.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val WizardScheme = lightColorScheme(
    primary = DarkTokens.textPrimary,
    onPrimary = DarkTokens.textInverse,
    primaryContainer = DarkTokens.bgFill,
    onPrimaryContainer = DarkTokens.textPrimary,
    secondary = DarkTokens.bgFill,
    onSecondary = DarkTokens.textPrimary,
    background = DarkTokens.bgBase,
    onBackground = DarkTokens.textPrimary,
    surface = DarkTokens.bgSurface,
    onSurface = DarkTokens.textPrimary,
    surfaceVariant = DarkTokens.bgFill,
    onSurfaceVariant = DarkTokens.textSecondary,
    outline = DarkTokens.border,
    outlineVariant = DarkTokens.divider,
)

@Composable
private fun wizardTypography(): Typography = Typography(
    displayLarge = WizardType.display,
    displayMedium = WizardType.title,
    displaySmall = WizardType.headline,
    headlineMedium = WizardType.headline,
    bodyLarge = WizardType.body,
    bodyMedium = WizardType.body,
    labelLarge = WizardType.label,
    labelSmall = WizardType.caption,
)

/**
 * 全站默认暗色令牌。状态色通过令牌层语义属性取用，MaterialTheme 色板只作兜底映射。
 */
@Composable
fun WizardTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = WizardScheme,
        typography = wizardTypography(),
        content = content,
    )
}
