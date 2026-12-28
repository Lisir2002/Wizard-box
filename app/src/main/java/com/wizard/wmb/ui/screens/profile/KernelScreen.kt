package com.wizard.wmb.ui.screens.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wizard.wmb.ui.vm.ProfileViewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.wizard.wmb.BuildConfig
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardInfoRow
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.infoColor
import com.wizard.wmb.vpn.KernelManager
import com.wizard.wmb.vpn.KernelManifest
import com.wizard.wmb.vpn.KernelProgress
import com.wizard.wmb.vpn.KernelStage
import com.wizard.wmb.vpn.KernelStatus
import com.wizard.wmb.core.model.formatBytes
import com.wizard.wmb.core.model.formatSpeed

/**
 * 内核组件：部署状态、版本、更新与下载都在这一页，不再和账号信息混排。
 * 下载与安装进度直接内嵌在页面里展示、暂停、继续与取消，不使用弹窗打断。
 */
@Composable
internal fun KernelScreen(
    repo: Repository,
    onBack: () -> Unit,
) {
    // T-Profile：11 处 collectAsState 聚合为单一 ProfileUiState，交互与视觉零变化
    val vm: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val kernelStatus = state.kernelStatus
    val kernelProgress = state.kernelProgress
    val kernelStage = state.kernelStage
    val kernelDownloading = state.kernelDownloading
    val kernelPaused = state.kernelPaused
    val kernelError = state.kernelError
    val kernelInstalledTag = state.kernelInstalledTag
    val kernelChecking = state.kernelChecking
    val kernelUpdate = state.kernelUpdate
    val kernelUpdateNote = state.kernelUpdateNote
    val kernelNeedsRestart = state.kernelNeedsRestart
    val t = LocalTokens.current

    LaunchedEffect(Unit) {
        vm.refreshKernelStatus()
    }

    ProfileSubPage(title = ProfilePage.Kernel.title, onBack = onBack, help = KernelHelp) {
        if (kernelDownloading) {
            InlineDownloadCard(
                stage = kernelStage,
                progress = kernelProgress,
                paused = kernelPaused,
                packageLabel = kernelUpdate?.tag ?: kernelInstalledTag ?: "内置版本",
                onPause = { vm.pauseKernelDownload() },
                onResume = { vm.resumeKernelDownload() },
                onCancel = { vm.cancelKernelDownload() },
            )
            Spacer(modifier = Modifier.height(WizardSpace.sm))
        }

        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.xs)) {
                WizardInfoRow(label = "部署状态", value = if (kernelDownloading) kernelStage.label else kernelStatusText(kernelStatus))
                WizardDivider()
                WizardInfoRow(
                    label = "当前版本",
                    value = kernelInstalledTag
                        ?: if (kernelStatus == KernelStatus.Missing) "未安装" else KernelManifest.builtin.tag,
                )
                WizardDivider()
                WizardInfoRow(
                    label = "组件构成",
                    value = "核心库 libclash / libbridge，Geo 规则 GeoIP / GeoSite / ASN",
                )
                WizardDivider()
                WizardInfoRow(
                    label = "下载大小",
                    value = formatBytes(kernelUpdate?.bundleSize ?: KernelManifest.builtin.bundleSize) +
                        if (kernelStatus != KernelStatus.Missing) " · 占用 ${formatBytes(KernelManager.installedSize(LocalContext.current).coerceAtLeast(0L))}" else "",
                )
                WizardDivider()
                WizardInfoRow(label = "应用版本", value = BuildConfig.VERSION_NAME)
                WizardDivider()
                WizardInfoRow(label = "构建时间", value = BuildConfig.BUILD_STAMP)
                kernelError?.let { message ->
                    WizardDivider()
                    WizardInfoRow(label = "安装问题", value = message, valueColor = t.dangerColor)
                }
                kernelUpdate?.let { pkg ->
                    WizardDivider()
                    WizardInfoRow(label = "发现新版本", value = pkg.tag, valueColor = t.infoColor)
                }
                kernelUpdateNote?.let { message ->
                    WizardDivider()
                    WizardInfoRow(label = "更新情况", value = message)
                }
            }
        }

        if (!kernelDownloading) {
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            if (kernelNeedsRestart) {
                WizardButton(
                    text = "立即重启以启用新内核",
                    onClick = { vm.restartApp() },
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Primary,
                )
                Spacer(modifier = Modifier.height(WizardSpace.xs))
            } else if (kernelUpdate != null) {
                WizardButton(
                    text = "更新内核",
                    onClick = { vm.updateKernel() },
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Primary,
                )
                Spacer(modifier = Modifier.height(WizardSpace.xs))
            } else {
                KernelActionButton(
                    status = kernelStatus,
                    onDownload = { vm.downloadKernel() },
                )
                Spacer(modifier = Modifier.height(WizardSpace.xs))
            }
            WizardButton(
                text = if (kernelChecking) "正在检查…" else "检查更新",
                onClick = { vm.checkKernelUpdate() },
                modifier = Modifier.fillMaxWidth(),
                style = WizardButtonStyle.Outline,
                enabled = !kernelChecking && !kernelDownloading,
            )
        }
    }
}

@Composable
private fun KernelActionButton(status: KernelStatus, onDownload: () -> Unit) {
    when (status) {
        KernelStatus.Ready -> WizardButton(
            text = "重新下载内核",
            onClick = onDownload,
            modifier = Modifier.fillMaxWidth(),
            style = WizardButtonStyle.Outline,
        )
        KernelStatus.Corrupt -> WizardButton(
            text = "重新下载内核",
            onClick = onDownload,
            modifier = Modifier.fillMaxWidth(),
            style = WizardButtonStyle.Primary,
        )
        KernelStatus.Missing -> WizardButton(
            text = "下载内核",
            onClick = onDownload,
            modifier = Modifier.fillMaxWidth(),
            style = WizardButtonStyle.Primary,
        )
    }
}

internal fun kernelStatusText(status: KernelStatus): String = when (status) {
    KernelStatus.Ready -> "已部署，可使用"
    KernelStatus.Missing -> "未安装"
    KernelStatus.Corrupt -> "校验失败"
}

/**
 * 内嵌下载卡片：按连接、传输、安装三个阶段展示，直接写在页面里而不是弹窗。
 * 传输中可以暂停与继续，进度存在本地文件里；解压校验阶段不可暂停或取消，
 * 避免留下半个内核文件。
 */
@Composable
private fun InlineDownloadCard(
    stage: KernelStage,
    progress: KernelProgress?,
    paused: Boolean,
    packageLabel: String,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
) {
    val downloading = stage == KernelStage.Downloading
    val installing = stage == KernelStage.Installing
    val t = LocalTokens.current
    val fraction = if (progress != null && progress.total > 0) {
        (progress.bytes.toFloat() / progress.total).coerceIn(0f, 1f)
    } else {
        0f
    }

    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(WizardSpace.md)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "正在下载内核组件", style = WizardType.bodyStrong, color = t.textPrimary)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = packageLabel,
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                        maxLines = 1,
                    )
                }
                Text(
                    text = if (paused && !installing) "已暂停" else stage.label,
                    style = WizardType.captionLarge,
                    color = t.infoColor,
                )
            }
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            if (downloading) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                    color = t.textPrimary,
                    trackColor = t.bgFill,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = t.textPrimary,
                    trackColor = t.bgFill,
                )
            }
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            if (downloading && progress != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${formatBytes(progress.bytes)} / ${formatBytes(progress.total)}",
                        style = WizardType.captionLarge,
                        color = t.textPrimary,
                    )
                    Text(
                        text = if (paused) "已暂停" else formatSpeed(progress.speedBps),
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                    )
                }
                if (progress.source.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "线路：${progress.source}",
                        style = WizardType.caption,
                        color = t.textTertiary,
                    )
                }
            }
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Text(
                text = when {
                    installing -> "正在解压并校验完整性，请稍候"
                    paused -> "已保存当前进度，点「继续下载」接着下"
                    downloading -> "下载完成后会自动解压并校验"
                    else -> "正在连接下载源"
                },
                style = WizardType.caption,
                color = t.textSecondary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            if (installing) {
                WizardButton(
                    text = "正在安装",
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Outline,
                    enabled = false,
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs),
                ) {
                    WizardButton(
                        text = "取消下载",
                        onClick = onCancel,
                        modifier = Modifier.weight(1f),
                        style = WizardButtonStyle.Outline,
                    )
                    WizardButton(
                        text = if (paused) "继续下载" else "暂停下载",
                        onClick = if (paused) onResume else onPause,
                        modifier = Modifier.weight(1f),
                        style = WizardButtonStyle.Primary,
                    )
                }
            }
        }
    }
}

private val KernelHelp = HelpContent(
    title = "内核组件",
    sections = listOf(
        HelpSection(
            heading = "安装与更新",
            body = "内核组件把 VPN 核心库与 Geo 规则数据（GeoIP、GeoSite、ASN）打成一个压缩包，首次使用时从发布页按需下载，约 34 MB；下载会自动挑最快的线路并分块并行取回，断线会换线路接着下，完成后校验整包与每个文件的 SHA-256 再解压；下载中可以先暂停，准备好了再接着下。",
        ),
        HelpSection(
            heading = "校验失败",
            body = "内核组件或其规则数据损坏、校验不通过时状态会显示校验失败，点重新下载即可覆盖修复。",
        ),
        HelpSection(
            heading = "更新后重启",
            body = "内核更新需要重启应用后生效，页面出现重启按钮时点一下即可。",
        ),
    ),
)
