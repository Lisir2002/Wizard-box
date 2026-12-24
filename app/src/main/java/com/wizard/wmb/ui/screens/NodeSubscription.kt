package com.wizard.wmb.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wizard.wmb.core.model.AuthState
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpIconButton
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardInfoRow
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.absoluteTime
import com.wizard.wmb.ui.maskSubscriptionUrl
import com.wizard.wmb.ui.relativeTime
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardShape
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.vm.NodesViewModel

/** 订阅详情弹层：地址（掩码）、节点数、上次更新时间，复制与更新都收在这里 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NodeSubscriptionSheet(
    repo: Repository,
    onDismiss: () -> Unit,
    onLogin: (() -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState()
    // 多处 collectAsState 聚合为单一 NodesUiState
    val vm: NodesViewModel = viewModel(factory = NodesViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val auth by repo.auth.collectAsState()
    val guest = auth is AuthState.Guest
    val url = state.subscriptionUrl
    val nodes = state.nodes
    val subscribedAt = state.subscribedAt
    val busy = state.busy
    val clipboard = LocalClipboardManager.current
    val t = LocalTokens.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = t.bgRaised,
        shape = WizardShape.sheet,
        dragHandle = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = WizardSpace.xs),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.dp)
                        .clip(WizardShape.pill)
                        .background(t.border),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = WizardSpace.md)
                .padding(bottom = WizardSpace.lg),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "订阅",
                    style = WizardType.headline,
                    color = t.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                HelpIconButton(content = SubscriptionHelp)
            }
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            if (guest) {
                WizardCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(WizardSpace.md)) {
                        Text(text = "登录后查看订阅", style = WizardType.headline, color = t.textPrimary)
                        Spacer(modifier = Modifier.height(WizardSpace.xs))
                        Text(
                            text = "订阅地址、节点数量与上次更新时间都在登录后同步",
                            style = WizardType.captionLarge,
                            color = t.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(WizardSpace.md))
                        WizardButton(
                            text = "登录账号",
                            onClick = {
                                onDismiss()
                                onLogin?.invoke()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                WizardCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.xs)) {
                        WizardInfoRow(
                            label = "上次更新",
                            value = if (subscribedAt > 0L) {
                                "${relativeTime(subscribedAt)}（${absoluteTime(subscribedAt)}）"
                            } else {
                                "尚未拉取"
                            },
                        )
                        WizardDivider()
                        WizardInfoRow(label = "节点数量", value = "${nodes.size} 个")
                        WizardDivider()
                        WizardInfoRow(label = "订阅地址", value = url?.let { maskSubscriptionUrl(it) } ?: "未读取到")
                    }
                }

                Spacer(modifier = Modifier.height(WizardSpace.sm))
                Row(horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs)) {
                    WizardButton(
                        text = "复制地址",
                        onClick = {
                            url?.let {
                                clipboard.setText(AnnotatedString(it))
                                vm.postNotice("已复制订阅地址")
                            }
                        },
                        modifier = Modifier.weight(1f),
                        style = WizardButtonStyle.Secondary,
                        enabled = url != null,
                    )
                    WizardButton(
                        text = if (busy) "更新中…" else "更新订阅",
                        onClick = { vm.updateSubscription() },
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                    )
                }
            }
        }
    }
}

private val SubscriptionHelp = HelpContent(
    title = "节点订阅",
    sections = listOf(
        HelpSection(
            heading = "安全提示",
            body = "订阅地址等同账号凭证，不要分享给他人。",
        ),
        HelpSection(
            heading = "更新行为",
            body = "更新后节点列表会同步刷新；已连接的隧道不会中断，重连后使用新配置。",
        ),
        HelpSection(
            heading = "游客模式",
            body = "未登录时无法读取订阅地址与节点，登录后即可查看并更新。",
        ),
    ),
)
