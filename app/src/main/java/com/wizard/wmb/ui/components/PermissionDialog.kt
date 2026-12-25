package com.wizard.wmb.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import com.wizard.wmb.system.PermissionItem
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/**
 * 权限申请弹窗：先说清楚用途，再让用户决定是否去开启。
 * 主动作是去开启，放弃是描边次要按钮，不拦用户继续用；同一套弹窗由 [PermissionItem] 驱动。
 */
@Composable
fun PermissionDialog(
    item: PermissionItem,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        val t = LocalTokens.current
        WizardCard(modifier = Modifier.fillMaxWidth(), elevated = true) {
            Column(
                modifier = Modifier.padding(WizardSpace.md),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(text = item.title, style = WizardType.headline, color = t.textPrimary)
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(
                    text = item.description,
                    style = WizardType.body,
                    color = t.textSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(WizardSpace.md))
                WizardButton(
                    text = item.actionLabel,
                    onClick = onConfirm,
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Primary,
                )
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                WizardButton(
                    text = "暂不开启",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Outline,
                )
            }
        }
    }
}
