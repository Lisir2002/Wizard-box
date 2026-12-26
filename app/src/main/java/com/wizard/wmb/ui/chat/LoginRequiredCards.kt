package com.wizard.wmb.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wizard.wmb.core.web.WebAccountState
import com.wizard.wmb.core.web.WebLoginCard
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor

/**
 * 工具登录引导的确定性卡片：完全由工具结果 artifact 信封驱动，不依赖模型文本。
 *
 * - 未登录 / 会话失效：标题「需要登录 GitHub」，副标题给出原因与入口，按钮打开站点登录页；
 * - 登录成功后（卡片观察站点登录态）：标题切换为「已登录 GitHub」，按钮变为「已登录，继续搜索」，
 *   只有用户点击才会以新的用户消息重新发起搜索，绝不静默重放旧请求。
 */
@Composable
internal fun LoginRequiredCards(
    cards: List<WebLoginCard>,
    accountStates: Map<String, WebAccountState>,
    onOpenLogin: (String) -> Unit,
    onContinue: (WebLoginCard) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (cards.isEmpty()) return
    val t = LocalTokens.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        cards.forEach { card ->
            val state = accountStates[card.siteId] ?: WebAccountState.LoggedOut
            val loggedIn = state as? WebAccountState.LoggedIn
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.sm)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (loggedIn != null) WizardIcons.check else WizardIcons.warning,
                            contentDescription = null,
                            tint = if (loggedIn != null) t.successColor else t.warningColor,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (loggedIn != null) "已登录 " + card.siteName else card.title,
                                style = WizardType.title,
                                color = t.textPrimary,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (loggedIn != null) {
                                    "已登录 @" + loggedIn.identity.login + "，点击下方按钮继续上一次的搜索"
                                } else {
                                    card.reasonText + " · 入口：" + card.entry
                                },
                                style = WizardType.footnote,
                                color = t.textSecondary,
                            )
                            if (card.query.isNotBlank()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "原搜索：" + card.query,
                                    style = WizardType.caption,
                                    color = t.textTertiary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    if (loggedIn != null) {
                        WizardButton(
                            text = "已登录，继续搜索",
                            onClick = { onContinue(card) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        WizardButton(
                            text = "打开 " + card.siteName + " 登录",
                            onClick = { onOpenLogin(card.siteId) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}