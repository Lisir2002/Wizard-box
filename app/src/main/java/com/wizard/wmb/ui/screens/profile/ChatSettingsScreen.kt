package com.wizard.wmb.ui.screens.profile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wizard.wmb.data.Repository
import com.wizard.wmb.linux.LinuxEnvState
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardNavRow
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.warningColor
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.vm.ProfileViewModel

private enum class ChatSettingPage { AiProviders, Search, WebAccounts, AgentPrompt, LinuxEnv, Terminal, Logs }

/**
 * 对话设置：只放只影响对话与 Agent 的选项。
 * Linux 环境作为 Agent 运行环境保留状态入口，终端收进环境页，不再占据一级菜单。
 */
@Composable
internal fun ChatSettingsScreen(
    repo: Repository,
    onBack: () -> Unit,
) {
    val vm: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val t = LocalTokens.current
    val aiProviders = state.aiProviders
    val searchConfig by repo.searchProviders.config.collectAsState()
    val webAccountStates by repo.webAccountStates.collectAsState()
    val customInstructions by repo.agentCustomInstructions.collectAsState()
    val githubAccountState = webAccountStates["github"] ?: com.wizard.wmb.core.web.WebAccountState.LoggedOut
    val webAccountValue = when (githubAccountState) {
        is com.wizard.wmb.core.web.WebAccountState.LoggedIn -> "已登录 @" + githubAccountState.identity.login
        is com.wizard.wmb.core.web.WebAccountState.Expired -> "会话已失效"
        com.wizard.wmb.core.web.WebAccountState.LoggedOut -> "未登录"
    }
    val webAccountColor = when (githubAccountState) {
        is com.wizard.wmb.core.web.WebAccountState.LoggedIn -> t.successColor
        is com.wizard.wmb.core.web.WebAccountState.Expired -> t.warningColor
        com.wizard.wmb.core.web.WebAccountState.LoggedOut -> null
    }
    val linuxEnvState by repo.linuxEnv.state.collectAsState()
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    val current = page?.let { name -> ChatSettingPage.entries.firstOrNull { it.name == name } }

    BackHandler(enabled = current != null) { page = null }
    if (current != null) {
        when (current) {
            ChatSettingPage.AiProviders -> AiProvidersScreen(repo = repo, onBack = { page = null })
            ChatSettingPage.Search -> SearchSettingsScreen(repo = repo, onBack = { page = null })
            ChatSettingPage.WebAccounts -> WebAccountsScreen(repo = repo, onBack = { page = null })
            ChatSettingPage.AgentPrompt -> AgentPromptScreen(repo = repo, onBack = { page = null })
            ChatSettingPage.LinuxEnv -> LinuxEnvScreen(
                repo = repo,
                onBack = { page = null },
                onOpenTerminal = { page = ChatSettingPage.Terminal.name },
            )
            ChatSettingPage.Terminal -> TerminalScreen(
                repo = repo,
                onBack = { page = null },
                onOpenLinuxEnv = { page = ChatSettingPage.LinuxEnv.name },
            )
            ChatSettingPage.Logs -> LogsScreen(onBack = { page = null })
        }
        return
    }

    val envUpgradePending = repo.linuxEnv.upgradePending()
    val envValue = when (val envState = linuxEnvState) {
        is LinuxEnvState.Absent -> if (envUpgradePending) "可升级" else "未安装"
        is LinuxEnvState.Paused -> if (envUpgradePending) "升级已暂停" else "已暂停"
        is LinuxEnvState.Installing -> "安装中 ${envState.progress}%"
        is LinuxEnvState.Ready -> if (envUpgradePending) "可升级" else "已就绪"
        is LinuxEnvState.Failed -> if (envUpgradePending) "升级失败" else "安装失败"
    }
    val envColor = when {
        linuxEnvState is LinuxEnvState.Failed -> t.dangerColor
        linuxEnvState is LinuxEnvState.Absent && envUpgradePending -> t.warningColor
        else -> null
    }

    Column(modifier = Modifier.fillMaxSize()) {
        WizardTopBar(title = "对话设置", onBack = onBack, help = ChatSettingsHelp)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScreenPadding),
        ) {
            SectionTitle(text = "模型与能力")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    WizardNavRow(
                        title = "AI 供应商",
                        value = when {
                            aiProviders.isEmpty() -> "未配置"
                            else -> "已启用 ${aiProviders.count { it.enabled }} / ${aiProviders.size}"
                        },
                        onClick = { page = ChatSettingPage.AiProviders.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "搜索服务",
                        value = searchConfig.primaryLabel(),
                        onClick = { page = ChatSettingPage.Search.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "网页账号",
                        subtitle = "GitHub 登录态，供代码搜索等需要 Cookie 会话的工具使用",
                        value = webAccountValue,
                        valueColor = webAccountColor,
                        onClick = { page = ChatSettingPage.WebAccounts.name },
                    )
                }
            }

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "Agent")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    WizardNavRow(
                        title = "Agent 指令",
                        value = if (customInstructions.isBlank()) "默认" else "已自定义",
                        onClick = { page = ChatSettingPage.AgentPrompt.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "Linux 环境",
                        subtitle = "Agent 工具与记忆库运行环境，终端在环境页内",
                        value = envValue,
                        valueColor = envColor,
                        onClick = { page = ChatSettingPage.LinuxEnv.name },
                    )
                }
            }

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "诊断")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                WizardNavRow(
                    title = "运行日志",
                    subtitle = "查看对话、Agent 与工具调用日志",
                    onClick = { page = ChatSettingPage.Logs.name },
                )
            }

            Spacer(modifier = Modifier.height(WizardSpace.xl + LocalBarReserve.current))
        }
    }
}

private val ChatSettingsHelp = HelpContent(
    title = "对话设置",
    sections = listOf(
        HelpSection(
            heading = "模型与能力",
            body = "AI 供应商管理接口地址与模型列表；搜索服务决定联网检索使用的来源；网页账号管理 GitHub 等站点的登录态，供需要 Cookie 会话的工具使用。",
        ),
        HelpSection(
            heading = "Agent",
            body = "Agent 指令用于追加自定义行为要求；Linux 环境为 Agent 工具与记忆库提供运行环境，终端收在环境页内。",
        ),
        HelpSection(
            heading = "组件安装",
            body = "内核与 Linux 环境的安装、更新和下载镜像统一在「设置 → 组件管理」；本页只保留状态与入口。",
        ),
    ),
)
