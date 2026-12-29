package com.wizard.wmb.ui.screens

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
import com.wizard.wmb.BuildConfig
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.HideBottomBar
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardIconButton
import com.wizard.wmb.ui.components.WizardNavRow
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.screens.profile.AboutScreen
import com.wizard.wmb.ui.screens.profile.AppearanceScreen
import com.wizard.wmb.ui.screens.profile.ComponentsScreen
import com.wizard.wmb.ui.screens.profile.LogsScreen
import com.wizard.wmb.ui.screens.profile.PermissionsScreen
import com.wizard.wmb.ui.screens.profile.UpdateScreen
import com.wizard.wmb.ui.screens.profile.DeviceControlScreen
import com.wizard.wmb.system.AppPermissions
import androidx.compose.ui.platform.LocalContext
import com.wizard.wmb.ui.theme.AppFont
import com.wizard.wmb.ui.theme.Appearance
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.summary
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor
import com.wizard.wmb.ui.vm.ProfileViewModel

private enum class SettingPage { Components, Appearance, Update, Device, Permissions, Logs, About }

/**
 * 设置：应用级配置与资源维护。
 * 只放影响整个应用的选项（外观、组件下载、软件更新、权限管理、日志、关于）；
 * VPN 专属选项在 VPN 页的「VPN 设置」，对话专属选项在对话页的「对话设置」。
 */
@Composable
fun ProfileScreen(
    repo: Repository,
    appearance: Appearance,
    onAppearance: (Appearance) -> Unit,
    isGuest: Boolean = false,
    onLogin: (() -> Unit)? = null,
) {
    val vm: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val adbState by repo.adbDeviceManager.state.collectAsState()
    val appUpdate = state.appUpdate
    val appReleases = state.appReleases
    val fontPacks = state.fontPacks
    val t = LocalTokens.current
    val fontLabel = AppFont.entries.firstOrNull { it.id == appearance.fontId }?.label
        ?: fontPacks.firstOrNull { it.fontId == appearance.fontId }?.label
        ?: "黑体"
    val context = LocalContext.current
    val needsPermission = AppPermissions.hasPending(context)
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    val current = page?.let { name -> SettingPage.entries.firstOrNull { it.name == name } }

    HideBottomBar(current != null)
    BackHandler(enabled = current != null) { page = null }

    if (current != null) {
        when (current) {
            SettingPage.Components -> ComponentsScreen(repo = repo, onBack = { page = null })
            SettingPage.Appearance -> AppearanceScreen(
                repo = repo,
                appearance = appearance,
                onAppearance = onAppearance,
                onBack = { page = null },
            )
            SettingPage.Update -> UpdateScreen(repo = repo, onBack = { page = null })
            SettingPage.Device -> DeviceControlScreen(repo = repo, onBack = { page = null })
            SettingPage.Permissions -> PermissionsScreen(repo = repo, onBack = { page = null })
            SettingPage.Logs -> LogsScreen(onBack = { page = null })
            SettingPage.About -> AboutScreen(
                onBack = { page = null },
                onOpenUpdate = { page = SettingPage.Update.name },
            )
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        WizardTopBar(
            title = "设置",
            help = SettingsHelp,
            actions = {
                WizardIconButton(
                    icon = WizardIcons.refresh,
                    contentDescription = "检查软件更新",
                    onClick = { vm.checkAppUpdate(quiet = true) },
                )
            },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScreenPadding),
        ) {
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            SectionTitle(text = "外观")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                WizardNavRow(
                    title = "主题",
                    value = appearance.summary(fontLabel),
                    onClick = { page = SettingPage.Appearance.name },
                )
            }

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "应用与组件")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    WizardNavRow(
                        title = "组件管理",
                        subtitle = "内核与 Linux 环境的安装、更新与下载镜像",
                        value = "运行组件",
                        onClick = { page = SettingPage.Components.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "设备控制",
                        subtitle = "本机无线调试连接与设备信息（手动开启后供模型只读查看）",
                        value = when {
                            !adbState.supported -> "不支持"
                            !adbState.enabled -> "已关闭"
                            adbState.connected -> "已连接"
                            adbState.busy -> "处理中"
                            adbState.environmentReady == false -> "需升级环境"
                            else -> "未连接"
                        },
                        valueColor = when {
                            adbState.connected -> t.successColor
                            adbState.enabled && adbState.environmentReady == false -> t.warningColor
                            adbState.busy -> t.warningColor
                            else -> t.textTertiary
                        },
                        onClick = { page = SettingPage.Device.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "软件更新",
                        value = when {
                            appUpdate != null -> "有新版 ${appUpdate!!.version}"
                            appReleases.isEmpty() -> "点开检查"
                            else -> "已是最新"
                        },
                        valueColor = when {
                            appUpdate != null -> t.warningColor
                            appReleases.isEmpty() -> t.textTertiary
                            else -> t.successColor
                        },
                        onClick = { page = SettingPage.Update.name },
                    )
                }
            }

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "系统与关于")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    WizardNavRow(
                        title = "权限管理",
                        subtitle = "通知、存储、电池与后台运行等应用权限",
                        value = if (needsPermission) "待开启" else "已授权",
                        valueColor = if (needsPermission) t.warningColor else t.successColor,
                        onClick = { page = SettingPage.Permissions.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "运行日志",
                        subtitle = "应用、VPN 与对话运行记录（全局唯一入口）",
                        onClick = { page = SettingPage.Logs.name },
                    )
                    WizardDivider()
                    WizardNavRow(
                        title = "关于 Wizard MagicBox",
                        value = BuildConfig.VERSION_NAME,
                        onClick = { page = SettingPage.About.name },
                    )
                }
            }

            Spacer(modifier = Modifier.height(WizardSpace.xl + LocalBarReserve.current))
        }
    }
}

private val SettingsHelp = HelpContent(
    title = "设置",
    sections = listOf(
        HelpSection(
            heading = "这里的边界",
            body = "设置页只放影响整个应用的选项：主题外观、组件下载、软件更新、权限管理、运行日志与关于。" +
                "VPN 专属选项和账号在 VPN 页右上角的「VPN 设置」，模型与 Agent 专属选项在对话页右上角的「对话设置」。",
        ),
        HelpSection(
            heading = "组件管理",
            body = "内核组件与 Linux 环境的安装、更新及公共下载镜像统一在这里管理；各功能页只展示状态与快捷入口。",
        ),
        HelpSection(
            heading = "权限与日志",
            body = "权限管理统一在这里开启通知、存储、电池等应用权限（VPN 设置的「连接通知」状态也在这里维护）；运行日志全应用只保留这一个入口，VPN 设置与对话设置不再重复提供。",
        ),
    ),
)
