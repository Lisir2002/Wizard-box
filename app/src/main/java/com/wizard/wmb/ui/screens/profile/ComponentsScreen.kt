package com.wizard.wmb.ui.screens.profile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wizard.wmb.core.model.formatBytes
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardSwitchRow
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardShape
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.infoColor
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor
import com.wizard.wmb.ui.vm.ProfileViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class ComponentPage { Kernel, LinuxEnv, Terminal }

private data class ComponentFilterOption(
    val key: String,
    val label: String,
    val count: Int,
)

private data class PendingRemoval(
    val name: String,
    val action: () -> Unit,
)

/**
 * 组件管理：所有可独立安装的资源包共用一套发现、下载、更新与移除语义。
 *
 * 页面只消费 [ComponentEntry]；具体组件由 [ComponentRegistry] 注册的 provider 提供。
 */
@Composable
internal fun ComponentsScreen(
    repo: Repository,
    onBack: () -> Unit,
) {
    val vm: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = LocalTokens.current
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    val current = page?.let { name -> ComponentPage.entries.firstOrNull { it.name == name } }

    LaunchedEffect(Unit) {
        vm.refreshKernelStatus()
        vm.refreshFonts(context)
        repo.linuxRuntime.refreshState()
    }

    BackHandler(enabled = current != null) { page = null }
    if (current != null) {
        when (current) {
            ComponentPage.Kernel -> KernelScreen(repo = repo, onBack = { page = null })
            ComponentPage.LinuxEnv -> LinuxEnvScreen(
                repo = repo,
                onBack = { page = null },
                onOpenTerminal = { page = ComponentPage.Terminal.name },
            )
            ComponentPage.Terminal -> TerminalScreen(
                repo = repo,
                onBack = { page = null },
                onOpenLinuxEnv = { page = ComponentPage.LinuxEnv.name },
            )
        }
        return
    }

    val host = remember(context, repo, vm) {
        ComponentHost(context = context, repo = repo, vm = vm) { detail ->
            page = when (detail) {
                ComponentDetail.Kernel -> ComponentPage.Kernel.name
                ComponentDetail.LinuxEnv -> ComponentPage.LinuxEnv.name
                ComponentDetail.Terminal -> ComponentPage.Terminal.name
            }
        }
    }
    val entries = rememberComponentEntries(host)

    val installedEntries = entries.filter { it.phase.isInstalled || it.installedSizeBytes != null }
    val installedBytes = installedEntries.sumOf { it.installedSizeBytes ?: 0L }
    val updatableCount = entries.count { it.phase == ComponentPhase.UpdateAvailable }

    val categories = ComponentCategory.entries.filter { category ->
        entries.any { it.category == category }
    }
    val filterOptions = buildList {
        add(ComponentFilterOption("all", "全部", entries.size))
        categories.forEach { category ->
            add(
                ComponentFilterOption(
                    key = "category:${category.name}",
                    label = category.label,
                    count = entries.count { it.category == category },
                ),
            )
        }
        if (installedEntries.isNotEmpty()) {
            add(ComponentFilterOption("installed", "已下载", installedEntries.size))
        }
    }
    var filterKey by rememberSaveable { mutableStateOf("all") }
    val activeFilterKey = filterOptions.firstOrNull { it.key == filterKey }?.key ?: "all"
    val filtered = when {
        activeFilterKey == "all" -> entries
        activeFilterKey == "installed" -> installedEntries
        activeFilterKey.startsWith("category:") -> {
            val category = categories.firstOrNull { "category:${it.name}" == activeFilterKey }
            if (category != null) entries.filter { it.category == category } else entries
        }
        else -> entries
    }

    var checking by remember { mutableStateOf(false) }
    var checkNote by remember { mutableStateOf<String?>(null) }
    var pendingRemoval by remember { mutableStateOf<PendingRemoval?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        WizardTopBar(title = "组件管理", onBack = onBack, help = ComponentsHelp)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScreenPadding),
        ) {
            InstalledSummaryCard(
                installedCount = installedEntries.size,
                installedBytes = installedBytes,
                updatableCount = updatableCount,
                checking = checking,
                checkNote = checkNote,
                onCheckUpdates = {
                    if (!checking) {
                        checking = true
                        checkNote = null
                        vm.checkComponentUpdates(context) { note ->
                            checkNote = note
                            checking = false
                        }
                    }
                },
            )

            Spacer(modifier = Modifier.height(WizardSpace.md))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs),
            ) {
                filterOptions.forEach { option ->
                    ComponentFilterChip(
                        label = option.label,
                        count = option.count,
                        selected = option.key == activeFilterKey,
                        onClick = { filterKey = option.key },
                    )
                }
            }

            Spacer(modifier = Modifier.height(WizardSpace.md))
            val showGroupTitles = !activeFilterKey.startsWith("category:")
            if (showGroupTitles) {
                for (category in categories) {
                    val group = filtered.filter { it.category == category }
                    if (group.isEmpty()) continue
                    SectionTitle(text = "${category.label} · ${group.size}")
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                    for (entry in group) {
                        ComponentCard(
                            entry = entry,
                            onRequestRemove = { action ->
                                pendingRemoval = PendingRemoval(entry.title, action)
                            },
                        )
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                    }
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                }
            } else {
                for (entry in filtered) {
                    ComponentCard(
                        entry = entry,
                        onRequestRemove = { action ->
                            pendingRemoval = PendingRemoval(entry.title, action)
                        },
                    )
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                }
            }

            if (filtered.isEmpty()) {
                WizardCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = if (activeFilterKey == "installed") "还没有已下载的组件。" else "暂无组件。",
                        style = WizardType.body,
                        color = t.textSecondary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(WizardSpace.lg),
                    )
                }
                Spacer(modifier = Modifier.height(WizardSpace.lg))
            }

            Spacer(modifier = Modifier.height(WizardSpace.sm))
            SectionTitle(text = "下载")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                WizardSwitchRow(
                    title = "公共下载镜像",
                    subtitle = "关闭后只直连 GitHub 与 Alpine 官方源，不向第三方代理暴露访问记录",
                    checked = state.downloadMirrorsEnabled,
                    onCheckedChange = { vm.setDownloadMirrors(it) },
                )
            }
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Text(
                text = "组件独立于应用版本更新；运行组件只做更新与修复，可选资源可随时移除。",
                style = WizardType.captionLarge,
                color = t.textTertiary,
            )

            Spacer(modifier = Modifier.height(WizardSpace.xl + LocalBarReserve.current))
        }
    }

    pendingRemoval?.let { removal ->
        RemoveConfirmDialog(
            name = removal.name,
            onDismiss = { pendingRemoval = null },
            onConfirm = {
                removal.action()
                pendingRemoval = null
            },
        )
    }
}

@Composable
private fun InstalledSummaryCard(
    installedCount: Int,
    installedBytes: Long,
    updatableCount: Int,
    checking: Boolean,
    checkNote: String?,
    onCheckUpdates: () -> Unit,
) {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.md)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "已下载组件", style = WizardType.captionLarge, color = t.textSecondary)
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = installedCount.toString(),
                            style = WizardType.title,
                            color = t.textPrimary,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (installedBytes > 0L) "项 · 约 ${formatBytes(installedBytes)}" else "项",
                            style = WizardType.body,
                            color = t.textSecondary,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(WizardShape.pill)
                        .border(1.dp, t.borderStrong, WizardShape.pill)
                        .clickable(
                            enabled = !checking,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onCheckUpdates,
                        )
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = if (checking) "检查中…" else "检查更新",
                        style = WizardType.label,
                        color = if (checking) t.textDisabled else t.textPrimary,
                    )
                }
            }
            if (updatableCount > 0) {
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(
                    text = "发现 $updatableCount 项可更新",
                    style = WizardType.captionLarge,
                    color = t.warningColor,
                )
            }
            checkNote?.let { note ->
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(
                    text = note,
                    style = WizardType.captionLarge,
                    color = t.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun ComponentFilterChip(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val t = LocalTokens.current
    Box(
        modifier = Modifier
            .clip(WizardShape.pill)
            .background(if (selected) t.textPrimary else t.bgSurface)
            .then(
                if (selected) Modifier else Modifier.border(1.dp, t.border, WizardShape.pill),
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = "$label $count",
            style = WizardType.captionLarge,
            color = if (selected) t.textInverse else t.textSecondary,
            maxLines = 1,
        )
    }
}

@Composable
private fun ComponentCard(
    entry: ComponentEntry,
    onRequestRemove: (() -> Unit) -> Unit,
) {
    val t = LocalTokens.current
    val interactionSource = remember { MutableInteractionSource() }
    val onClick = entry.onOpenDetails
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(WizardShape.card)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    )
                } else Modifier,
            ),
    ) {
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(WizardSpace.md)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(t.bgFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        entry.icon?.let { icon ->
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = t.textPrimary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(WizardSpace.sm))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = entry.title,
                            style = WizardType.bodyStrong,
                            color = t.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = entry.summary,
                            style = WizardType.captionLarge,
                            color = t.textSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (onClick != null) {
                        Spacer(modifier = Modifier.width(WizardSpace.xs))
                        Icon(
                            imageVector = WizardIcons.chevronRight,
                            contentDescription = "查看详情",
                            tint = t.textTertiary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                entry.progress?.let { fraction ->
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                        color = t.textPrimary,
                        trackColor = t.bgFill,
                    )
                    entry.progressText?.let { text ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(text = text, style = WizardType.footnote, color = t.textSecondary)
                    }
                }

                entry.contentSummary?.takeIf { it.isNotBlank() }?.let { content ->
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                    Text(
                        text = content,
                        style = WizardType.footnote,
                        color = t.textTertiary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.height(WizardSpace.sm))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val meta = buildList {
                        val version = entry.version
                        val target = entry.targetVersion
                        if (version != null || target != null) {
                            add(
                                when {
                                    version != null && target != null && target != version -> "版本 $version → $target"
                                    version != null -> "版本 $version"
                                    else -> "版本 $target"
                                },
                            )
                        }
                        entry.sizeBytes?.takeIf { it > 0L }?.let { size ->
                            val extra = entry.updateSizeBytes?.takeIf { it > 0L && it != size }
                            if (extra != null) {
                                add("当前 ${formatBytes(size)} · 更新包 ${formatBytes(extra)}")
                            } else {
                                add(formatBytes(size))
                            }
                        }
                    }.joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(
                            text = meta,
                            style = WizardType.captionLarge,
                            color = t.textSecondary,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    ComponentStatusBadge(entry)
                }

                entry.detail?.let { detail ->
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                    Text(
                        text = detail,
                        style = WizardType.captionLarge,
                        color = if (entry.phase == ComponentPhase.Failed) t.dangerColor else t.textSecondary,
                    )
                }

                val primary = entry.primaryAction
                val secondary = entry.secondaryAction
                if (primary != null || secondary != null) {
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs),
                    ) {
                        if (secondary != null) {
                            WizardButton(
                                text = secondary.label,
                                onClick = {
                                    if (secondary.destructive) onRequestRemove(secondary.onClick) else secondary.onClick()
                                },
                                enabled = secondary.enabled,
                                style = WizardButtonStyle.Outline,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (primary != null) {
                            WizardButton(
                                text = primary.label,
                                onClick = primary.onClick,
                                enabled = primary.enabled,
                                style = when (entry.phase) {
                                    ComponentPhase.Downloading,
                                    ComponentPhase.Paused,
                                    ComponentPhase.Working -> WizardButtonStyle.Outline
                                    else -> WizardButtonStyle.Primary
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComponentStatusBadge(entry: ComponentEntry) {
    val t = LocalTokens.current
    val color = when (entry.phase) {
        ComponentPhase.Installed -> t.successColor
        ComponentPhase.UpdateAvailable, ComponentPhase.NeedsRestart -> t.warningColor
        ComponentPhase.Downloading, ComponentPhase.Paused, ComponentPhase.Working -> t.infoColor
        ComponentPhase.Failed -> t.dangerColor
        ComponentPhase.Available -> t.textSecondary
    }
    Row(
        modifier = Modifier
            .clip(WizardShape.pill)
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(text = entry.statusLabel, style = WizardType.footnote, color = color, maxLines = 1)
    }
}

@Composable
private fun RemoveConfirmDialog(
    name: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val t = LocalTokens.current
    Dialog(onDismissRequest = onDismiss) {
        WizardCard(modifier = Modifier.fillMaxWidth(), elevated = true) {
            Column(modifier = Modifier.padding(WizardSpace.md)) {
                Text(text = "移除组件", style = WizardType.headline, color = t.textPrimary)
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(
                    text = "确定移除「$name」？已下载文件会从设备删除，之后可重新下载。",
                    style = WizardType.body,
                    color = t.textSecondary,
                )
                Spacer(modifier = Modifier.height(WizardSpace.md))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs),
                ) {
                    WizardButton(
                        text = "取消",
                        onClick = onDismiss,
                        style = WizardButtonStyle.Outline,
                        modifier = Modifier.weight(1f),
                    )
                    WizardButton(
                        text = "移除",
                        onClick = onConfirm,
                        style = WizardButtonStyle.Primary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private val ComponentsHelp = HelpContent(
    title = "组件管理",
    sections = listOf(
        HelpSection(
            heading = "设计理念",
            body = "组件是与应用版本解耦的独立资源包：按需下载、校验后安装、有新版本时单独更新；页面只展示统一的数据与动作，后续接入模型包、扩展能力不需要重做界面。",
        ),
        HelpSection(
            heading = "分类与筛选",
            body = "运行组件负责 VPN 与 Agent 的底层能力，字体资源等可选组件按内容归类；分类胶囊会自动出现并显示数量，也可切到「已下载」只看本机已有的资源。",
        ),
        HelpSection(
            heading = "已下载与更新",
            body = "顶部汇总已下载数量和占用体积，可一键检查更新，发现新版本时显示数量；单个组件支持下载、暂停、继续、重试与更新。内核与 Linux 环境是运行依赖，只提供更新、重新下载与修复，避免误删导致不可用；字体这类可选资源可随时移除。",
        ),
        HelpSection(
            heading = "下载与镜像",
            body = "组件下载与软件更新共用这里的下载镜像设置；关闭镜像后只连接官方源，不经过第三方代理。",
        ),
    ),
)