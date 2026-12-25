package com.wizard.wmb.ui.screens.profile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import com.wizard.wmb.core.model.formatGb
import com.wizard.wmb.core.model.toTrafficGb
import com.wizard.wmb.data.Repository
import com.wizard.wmb.system.AppPermissions
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardNavRow
import com.wizard.wmb.ui.components.WizardTag
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.relativeTime
import com.wizard.wmb.ui.screens.AppRoutingScreen
import com.wizard.wmb.ui.screens.NodeSubscriptionSheet
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.warningColor
import com.wizard.wmb.ui.vm.ProfileViewModel
import com.wizard.wmb.vpn.AppRouting

private enum class VpnSettingPage { Account, Kernel, Routing, Logs, Permissions }

/**
 * VPN 设置：只放只影响隧道与账号的选项。
 * 账号相关（资料、套餐、签到、登录/退出）全部收在这里，全局设置不再重复。
 */
@Composable
internal fun VpnSettingsScreen(
    repo: Repository,
    onBack: () -> Unit,
    isGuest: Boolean = false,
    onLogin: (() -> Unit)? = null,
) {
    val vm: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val t = LocalTokens.current
    val context = LocalContext.current
    val user = state.user
    val kernelStatus = state.kernelStatus
    val lineName = state.lineName
    val nodes = state.nodes
    val subscribedAt by repo.subscribedAt.collectAsState()
    val routingSummary = AppRouting.summary(state.routingMode, state.routingAllowed, state.routingDenied)
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    var lineSheetOpen by remember { mutableStateOf(false) }
    var subscriptionOpen by remember { mutableStateOf(false) }
    var needsPermission by remember { mutableStateOf(AppPermissions.hasPending(context)) }
    val current = page?.let { name -> VpnSettingPage.entries.firstOrNull { it.name == name } }

    BackHandler(enabled = current != null) {
        page = null
        needsPermission = AppPermissions.hasPending(context)
    }

    if (current != null) {
        when (current) {
            VpnSettingPage.Account -> AccountScreen(
                repo = repo,
                onBack = { page = null },
                isGuest = isGuest,
                onLogin = onLogin ?: {},
            )
            VpnSettingPage.Kernel -> KernelScreen(repo = repo, onBack = { page = null })
            VpnSettingPage.Routing -> AppRoutingScreen(repo = repo, onBack = { page = null })
            VpnSettingPage.Logs -> LogsScreen(onBack = { page = null })
            VpnSettingPage.Permissions -> PermissionsScreen(
                onBack = {
                    page = null
                    needsPermission = AppPermissions.hasPending(context)
                },
            )
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        WizardTopBar(title = "VPN 设置", onBack = onBack, help = VpnSettingsHelp)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScreenPadding),
        ) {
            // —— 账号 ——
            SectionTitle(text = "账号")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            if (isGuest) {
                WizardCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(WizardSpace.md)) {
                        Text(text = "游客模式", style = WizardType.headline, color = t.textPrimary)
                        Spacer(modifier = Modifier.height(WizardSpace.xs))
                        Text(
                            text = "登录后同步套餐、流量与节点订阅",
                            style = WizardType.captionLarge,
                            color = t.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(WizardSpace.md))
                        WizardButton(
                            text = "登录账号",
                            onClick = { onLogin?.invoke() },
                            modifier = Modifier.fillMaxWidth(),
                            style = WizardButtonStyle.Primary,
                        )
                    }
                }
            } else {
                AccountSummaryCard(
                    email = user?.email ?: "未登录",
                    plan = user?.plan?.takeIf { it.isNotBlank() } ?: "未订阅",
                    expiry = "到期 ${expiryText(user)}",
                    used = user?.usedGb.toTrafficGb(),
                    total = user?.totalGb.toTrafficGb(),
                    onClick = { page = VpnSettingPage.Account.name },
                )
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                WizardButton(
                    text = "退出登录",
                    onClick = { vm.logout() },
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Outline,
                )
            }

            // —— 连接 ——
            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "连接")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    WizardNavRow(
                        title = "线路",
                        value = lineName,
                        onClick = { lineSheetOpen = true },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "分应用代理",
                        value = routingSummary,
                        onClick = { page = VpnSettingPage.Routing.name },
                    )
                }
            }

            // —— 订阅 ——
            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "订阅")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                WizardNavRow(
                    title = "节点订阅",
                    subtitle = "同步当前订阅与节点数据",
                    value = when {
                        isGuest -> "登录后同步"
                        nodes.isEmpty() -> "还没拉取"
                        subscribedAt > 0L -> "${nodes.size} 个 · ${relativeTime(subscribedAt)}更新"
                        else -> "${nodes.size} 个"
                    },
                    icon = WizardIcons.subscription,
                    onClick = { if (isGuest) onLogin?.invoke() else subscriptionOpen = true },
                )
            }

            // —— 内核与诊断 ——
            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "内核与诊断")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    WizardNavRow(
                        title = "内核组件",
                        value = kernelStatusText(kernelStatus),
                        onClick = { page = VpnSettingPage.Kernel.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "连接通知",
                        subtitle = "在通知栏显示隧道连接状态",
                        value = if (needsPermission) "待开启" else "已开启",
                        valueColor = if (needsPermission) t.warningColor else null,
                        onClick = { page = VpnSettingPage.Permissions.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "运行日志",
                        subtitle = "查看连接、内核与账号相关日志",
                        onClick = { page = VpnSettingPage.Logs.name },
                    )
                }
            }

            Spacer(modifier = Modifier.height(WizardSpace.xl + LocalBarReserve.current))
        }
    }

    if (lineSheetOpen) {
        LineSheet(repo = repo, onDismiss = { lineSheetOpen = false })
    }
    if (subscriptionOpen) {
        NodeSubscriptionSheet(
            repo = repo,
            onDismiss = { subscriptionOpen = false },
            onLogin = onLogin,
        )
    }
}

@Composable
private fun AccountSummaryCard(
    email: String,
    plan: String,
    expiry: String,
    used: Double?,
    total: Double?,
    onClick: () -> Unit,
) {
    val t = LocalTokens.current
    val known = used != null && total != null && total > 0
    val remaining = if (known) (total!! - used!!).coerceAtLeast(0.0) else null
    val fraction = if (known) (used!! / total!!).coerceIn(0.0, 1.0).toFloat() else null
    val interaction = remember { MutableInteractionSource() }

    WizardCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(WizardSpace.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = email,
                    style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = t.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "管理",
                        style = TextStyle(fontSize = 13.sp, color = t.textTertiary),
                    )
                    Icon(
                        imageVector = WizardIcons.chevronRight,
                        contentDescription = null,
                        tint = t.textTertiary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs)) {
                WizardTag(text = plan)
                WizardTag(text = expiry)
            }
            Spacer(modifier = Modifier.height(WizardSpace.md))
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp),
                    color = t.textPrimary,
                    trackColor = t.divider,
                )
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "已用 ${formatGb(used!!)} / ${formatGb(total!!)} GB",
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "剩余 ${formatGb(remaining!!)} GB",
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                    )
                }
            } else {
                Text(
                    text = "套餐流量未知",
                    style = WizardType.captionLarge,
                    color = t.textSecondary,
                )
            }
        }
    }
}

private val VpnSettingsHelp = HelpContent(
    title = "VPN 设置",
    sections = listOf(
        HelpSection(
            heading = "账号",
            body = "账号资料、套餐余量、签到、流量明细与退出登录都收在这里；点账号卡片进入完整账号页。",
        ),
        HelpSection(
            heading = "连接与订阅",
            body = "线路切换机场入口；分应用代理决定哪些应用走隧道；节点订阅用于同步最新节点配置。",
        ),
        HelpSection(
            heading = "内核与诊断",
            body = "内核组件管理代理内核的安装与更新，连接通知控制隧道状态通知，运行日志用于排查连接问题。",
        ),
    ),
)
