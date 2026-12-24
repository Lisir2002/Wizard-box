package com.wizard.wmb.ui.screens.profile

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.mutableStateOf
import com.wizard.wmb.ui.vm.ProfileViewModel
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.wizard.wmb.R
import com.wizard.wmb.data.Repository
import com.wizard.wmb.core.model.formatGb
import com.wizard.wmb.core.model.toTrafficGb
import com.wizard.wmb.core.model.trafficText
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardInfoRow
import com.wizard.wmb.ui.components.WizardTag
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/**
 * 账号与套餐：只放账号本身的数据与签到，运行状态不在这一页。
 */
@Composable
internal fun AccountScreen(
    repo: Repository,
    onBack: () -> Unit,
    isGuest: Boolean = false,
    onLogin: () -> Unit = {},
) {
    // T-Profile：3 处 collectAsState 聚合为单一 ProfileUiState，交互与视觉零变化
    val vm: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val user = state.user
    val nodes = state.nodes
    val t = LocalTokens.current
    var checkinResult by remember { mutableStateOf<String?>(null) }
    val fraction = trafficFraction(user)
    val used = user?.usedGb.toTrafficGb()
    val total = user?.totalGb.toTrafficGb()

    ProfileSubPage(title = ProfilePage.Account.title, onBack = onBack, help = AccountHelp) {
        if (isGuest) {
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(WizardSpace.md)) {
                    Text(text = "未登录", style = WizardType.headline, color = t.textPrimary)
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                    Text(
                        text = "登录后查看套餐余量与流量明细",
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(WizardSpace.md))
                    WizardButton(
                        text = "登录账号",
                        onClick = onLogin,
                        modifier = Modifier.fillMaxWidth(),
                        style = WizardButtonStyle.Primary,
                    )
                }
            }
            return@ProfileSubPage
        }
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(WizardSpace.md)) {
                Text(
                    text = user?.email ?: "未登录",
                    style = WizardType.headline,
                    color = t.textPrimary,
                )
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Row(horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs)) {
                    WizardTag(text = user?.plan?.takeIf { it.isNotBlank() } ?: "未订阅")
                    WizardTag(text = trafficTag(user))
                }
                Spacer(modifier = Modifier.height(WizardSpace.md))
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                        color = t.textPrimary,
                        trackColor = t.bgFill,
                    )
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                }
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "已用 ${user.trafficText()}",
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (used != null && total != null) {
                            "剩余 ${formatGb((total - used).coerceAtLeast(0.0))} GB"
                        } else {
                            "—"
                        },
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.sm))
        SectionTitle(text = "套餐信息")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardInfoRow(label = "到期时间", value = expiryText(user))
        WizardDivider()
        WizardInfoRow(label = "账户余额", value = "¥${user?.balance ?: "0"}")
        WizardDivider()
        WizardInfoRow(label = "可用节点", value = "${nodes.size} 个")
        WizardDivider()
        WizardInfoRow(label = "签到", value = "每日一次，流量按门户规则发放")

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        WizardButton(
            text = "每日签到",
            onClick = { vm.checkin { checkinResult = it } },
            modifier = Modifier.fillMaxWidth(),
            style = WizardButtonStyle.Primary,
        )
    }

    checkinResult?.let { message ->
        AccountResultDialog(message = message, onDismiss = { checkinResult = null })
    }
}

/** 签到结果：成功插画 + 门户返回的那句话 */
@Composable
private fun AccountResultDialog(message: String, onDismiss: () -> Unit) {
    val t = LocalTokens.current
    Dialog(onDismissRequest = onDismiss) {
        WizardCard(modifier = Modifier.fillMaxWidth(), elevated = true) {
            Column(
                modifier = Modifier.padding(WizardSpace.md),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_success),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(t.successColor, BlendMode.SrcIn),
                    modifier = Modifier.size(96.dp),
                )
                Spacer(modifier = Modifier.height(WizardSpace.sm))
                Text(text = "签到结果", style = WizardType.headline, color = t.textPrimary)
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(
                    text = message,
                    style = WizardType.body,
                    color = t.textPrimary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(WizardSpace.md))
                WizardButton(
                    text = "知道了",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private val AccountHelp = HelpContent(
    title = "账号与套餐",
    sections = listOf(
        HelpSection(
            heading = "套餐与流量",
            body = "套餐名称、到期时间、余额与已用流量由门户下发，刷新即重新拉取。",
        ),
        HelpSection(
            heading = "每日签到",
            body = "每日可签到一次，流量按门户规则发放。",
        ),
        HelpSection(
            heading = "游客模式",
            body = "未登录时只显示本地信息，登录后才能查看套餐、签到与流量明细。",
        ),
    ),
)
