package com.wizard.wmb.ui.screens.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.wizard.wmb.core.model.formatBytes
import com.wizard.wmb.core.model.formatSpeed
import com.wizard.wmb.linux.RootfsPhase
import com.wizard.wmb.linux.RootfsState
import com.wizard.wmb.ui.fonts.FontPack
import com.wizard.wmb.ui.fonts.FontPackState
import com.wizard.wmb.ui.fonts.FontStore
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.vpn.KernelManager
import com.wizard.wmb.vpn.KernelManifest
import com.wizard.wmb.vpn.KernelStage
import com.wizard.wmb.vpn.KernelStatus

/** 代理内核：VPN 运行依赖，只允许安装、更新、修复与重启生效，不直接卸载。 */
internal object KernelComponentProvider : ComponentProvider {
    override val id = "kernel"

    @Composable
    override fun entries(host: ComponentHost): List<ComponentEntry> {
        val vm = host.vm
        val state by vm.uiState.collectAsState()
        val installedSize = KernelManager.installedSize(host.context).takeIf { it > 0L }

        val phase = when {
            state.kernelDownloading && state.kernelStage == KernelStage.Installing -> ComponentPhase.Working
            state.kernelDownloading && state.kernelPaused -> ComponentPhase.Paused
            state.kernelDownloading -> ComponentPhase.Downloading
            state.kernelStatus == KernelStatus.Missing && state.kernelError != null -> ComponentPhase.Failed
            state.kernelStatus == KernelStatus.Corrupt -> ComponentPhase.Failed
            state.kernelNeedsRestart -> ComponentPhase.NeedsRestart
            state.kernelStatus == KernelStatus.Missing -> ComponentPhase.Available
            state.kernelUpdate != null -> ComponentPhase.UpdateAvailable
            else -> ComponentPhase.Installed
        }

        val statusLabel = when {
            phase == ComponentPhase.Working -> state.kernelStage.label
            phase == ComponentPhase.Downloading -> state.kernelStage.label
            phase == ComponentPhase.Paused -> "已暂停"
            phase == ComponentPhase.Failed -> if (state.kernelStatus == KernelStatus.Corrupt) "文件损坏" else "下载失败"
            phase == ComponentPhase.NeedsRestart -> "待重启生效"
            phase == ComponentPhase.UpdateAvailable -> "有更新"
            phase == ComponentPhase.Available -> if (state.kernelChecking) "检查中" else "未安装"
            state.kernelChecking -> "检查中"
            else -> "已安装"
        }

        val progress = state.kernelProgress?.let { p ->
            if (p.total > 0L) (p.bytes.toFloat() / p.total).coerceIn(0f, 1f) else null
        }
        val progressText = state.kernelProgress?.let { p ->
            if (p.total > 0L) {
                val base = "${formatBytes(p.bytes)} / ${formatBytes(p.total)}"
                if (phase == ComponentPhase.Downloading && !state.kernelPaused && p.speedBps > 0L) {
                    "$base · ${formatSpeed(p.speedBps)}"
                } else base
            } else null
        }

        val detail = when {
            state.kernelError != null && phase == ComponentPhase.Failed -> state.kernelError
            phase == ComponentPhase.Failed -> "内核组件校验失败，重新下载即可恢复。"
            phase == ComponentPhase.NeedsRestart -> "新内核已就位，重启应用后生效。"
            phase == ComponentPhase.UpdateAvailable ->
                state.kernelUpdateNote ?: "发现新版本 ${state.kernelUpdate?.tag.orEmpty()}，更新后需重启生效。"
            state.kernelChecking -> "正在检查最新内核版本…"
            state.kernelError != null -> state.kernelError
            state.kernelUpdateNote != null -> state.kernelUpdateNote
            phase == ComponentPhase.Available ->
                "可下载最新版本 ${state.kernelUpdate?.tag ?: KernelManifest.builtin.tag}，下载后自动校验文件完整性。"
            phase == ComponentPhase.Installed -> "核心库与 Geo 规则校验正常；点击卡片查看文件与校验明细。"
            else -> null
        }
        val currentVersion = state.kernelInstalledTag
            ?: if (state.kernelStatus == KernelStatus.Missing) null else KernelManifest.builtin.tag
        val targetVersion = state.kernelUpdate?.tag.takeIf { phase == ComponentPhase.UpdateAvailable }

        val primary = when (phase) {
            ComponentPhase.Downloading -> if (state.kernelStage == KernelStage.Downloading) {
                ComponentAction("暂停", { vm.pauseKernelDownload() })
            } else null
            ComponentPhase.Paused -> ComponentAction("继续", { vm.resumeKernelDownload() })
            ComponentPhase.Available -> ComponentAction("下载", { vm.downloadKernel() })
            ComponentPhase.Failed -> ComponentAction("重新下载", { vm.downloadKernel() })
            ComponentPhase.NeedsRestart -> ComponentAction("重启生效", { vm.restartApp() })
            ComponentPhase.UpdateAvailable -> ComponentAction("更新", { vm.updateKernel() })
            ComponentPhase.Installed, ComponentPhase.Working -> null
        }

        return listOf(
            ComponentEntry(
                id = id,
                category = ComponentCategory.Runtime,
                title = "内核组件",
                summary = "VPN 核心库与 Geo 规则数据（GeoIP / GeoSite / ASN）",
                icon = WizardIcons.layers,
                version = currentVersion,
                targetVersion = targetVersion,
                contentSummary = if (phase.isInstalled) "2 个核心库 · 3 份 Geo 规则" else "含 2 个核心库与 3 份 Geo 规则",
                sizeBytes = when {
                    phase.isInstalled -> installedSize ?: state.kernelUpdate?.installSize
                    else -> state.kernelUpdate?.bundleSize ?: KernelManifest.builtin.bundleSize
                },
                updateSizeBytes = state.kernelUpdate?.bundleSize.takeIf { phase == ComponentPhase.UpdateAvailable },
                installedSizeBytes = if (phase.isInstalled) installedSize else null,
                phase = phase,
                statusLabel = statusLabel,
                progress = if (phase == ComponentPhase.Downloading || phase == ComponentPhase.Working) progress else null,
                progressText = if (phase == ComponentPhase.Downloading || phase == ComponentPhase.Working) progressText else null,
                detail = detail,
                primaryAction = primary,
                onOpenDetails = { host.openDetails(ComponentDetail.Kernel) },
            ),
        )
    }
}

/** Linux 环境：Agent 终端与三级记忆库的容器环境，可更新但保留数据，不提供卸载。 */
internal object LinuxEnvComponentProvider : ComponentProvider {
    override val id = "linux-env"

    @Composable
    override fun entries(host: ComponentHost): List<ComponentEntry> {
        val env = host.repo.linuxRuntime
        val state by env.state.collectAsState()
        val updateNotice by env.rootfs.updateNotice.collectAsState()
        val manifest = env.manifest()
        val installedVersion = env.rootfs.installedVersion()
        val version = installedVersion ?: manifest?.rootfsVersion ?: env.rootfsVersion()
        val packageSize = env.rootfsSizeBytes()
        val upgradePending = env.upgradePending()
        val ready = env.isReady()

        val phase = when (state) {
            is RootfsState.Absent -> ComponentPhase.Available
            is RootfsState.Paused -> ComponentPhase.Paused
            is RootfsState.Installing -> ComponentPhase.Working
            is RootfsState.Ready -> if (upgradePending) ComponentPhase.UpdateAvailable else ComponentPhase.Installed
            is RootfsState.Failed -> ComponentPhase.Failed
        }

        val statusLabel = when (val s = state) {
            is RootfsState.Absent -> "未安装"
            is RootfsState.Paused -> "已暂停 ${s.progress}%"
            is RootfsState.Installing -> when (s.phase) {
                RootfsPhase.Provisioning -> "初始化记忆库"
                else -> "${s.phase.label} ${s.progress}%"
            }
            is RootfsState.Ready -> if (upgradePending) "有更新" else "已就绪"
            is RootfsState.Failed -> if (upgradePending) "升级失败" else "安装失败"
        }

        val progress = when (val s = state) {
            is RootfsState.Installing -> (s.progress / 100f).coerceIn(0f, 1f)
            is RootfsState.Paused -> (s.progress / 100f).coerceIn(0f, 1f)
            else -> null
        }
        val progressText = when (val s = state) {
            is RootfsState.Installing -> if (s.total > 0L) {
                val base = "${formatBytes(s.downloaded)} / ${formatBytes(s.total)}"
                if (s.speedBps > 0L) "$base · ${formatSpeed(s.speedBps)}" else base
            } else s.message
            is RootfsState.Paused -> "${formatBytes(s.downloaded)} / ${formatBytes(s.total)}"
            else -> null
        }

        val detail = when (val s = state) {
            is RootfsState.Failed -> s.message
            is RootfsState.Ready -> if (upgradePending) {
                "发现新版本 ${manifest?.rootfsVersion.orEmpty()}（当前 $version）；升级前备份并校验记忆数据，失败自动回滚。"
            } else {
                updateNotice?.takeIf { it.isNotBlank() }
            }
            is RootfsState.Paused -> "已下载的部分会保留，继续后从断点接着下。"
            is RootfsState.Installing -> s.message
            is RootfsState.Absent -> updateNotice?.takeIf { it.isNotBlank() }
                ?: if (packageSize > 0L) "首次安装约需下载 ${formatBytes(packageSize)} 的环境包。" else null
        }

        val primary = when (phase) {
            ComponentPhase.Available -> ComponentAction("下载并安装", { env.install() })
            ComponentPhase.Paused -> ComponentAction("继续安装", { env.install() })
            ComponentPhase.Failed -> ComponentAction("重试", { env.install() })
            ComponentPhase.UpdateAvailable -> ComponentAction("更新环境", { env.install() })
            ComponentPhase.Working -> ComponentAction("取消安装", { env.cancelInstall() })
            ComponentPhase.Installed, ComponentPhase.NeedsRestart, ComponentPhase.Downloading -> null
        }

        return listOf(
            ComponentEntry(
                id = id,
                category = ComponentCategory.Runtime,
                title = "Linux 环境",
                summary = "Agent 终端与记忆库运行的 QEMU 虚拟机环境",
                icon = WizardIcons.cube,
                version = version,
                targetVersion = manifest?.rootfsVersion?.takeIf { upgradePending && it != version },
                contentSummary = "Alpine ${manifest?.alpineVersion.orEmpty()} · PostgreSQL ${manifest?.postgresVersion.orEmpty()} · pgvector ${manifest?.pgvectorVersion.orEmpty()}".trim(),
                sizeBytes = packageSize.takeIf { it > 0L },
                updateSizeBytes = packageSize.takeIf { upgradePending && it > 0L },
                installedSizeBytes = if (ready) packageSize.takeIf { it > 0L } else null,
                phase = phase,
                statusLabel = statusLabel,
                progress = progress,
                progressText = progressText,
                detail = detail,
                primaryAction = primary,
                onOpenDetails = { host.openDetails(ComponentDetail.LinuxEnv) },
            ),
        )
    }
}

/** 字体资源包：可选内容，可下载、暂停、继续、重试与移除。 */
internal object FontComponentProvider : ComponentProvider {
    override val id = "fonts"

    @Composable
    override fun entries(host: ComponentHost): List<ComponentEntry> {
        val vm = host.vm
        val state by vm.uiState.collectAsState()
        val context = host.context
        return state.fontPacks.map { pack ->
            val packState = state.packStates[pack.id] ?: FontStore.stateOf(context, pack)
            fontEntry(host, pack, packState)
        }
    }

    private fun fontEntry(
        host: ComponentHost,
        pack: FontPack,
        packState: FontPackState,
    ): ComponentEntry {
        val vm = host.vm
        val phase = when (packState) {
            is FontPackState.Missing -> ComponentPhase.Available
            is FontPackState.Downloading -> ComponentPhase.Downloading
            is FontPackState.Paused -> ComponentPhase.Paused
            is FontPackState.Installed -> ComponentPhase.Installed
            is FontPackState.UpdateAvailable -> ComponentPhase.UpdateAvailable
            is FontPackState.Failed -> ComponentPhase.Failed
        }
        val statusLabel = when (packState) {
            is FontPackState.Missing -> "未下载"
            is FontPackState.Downloading -> "下载中"
            is FontPackState.Paused -> "已暂停"
            is FontPackState.Installed -> "已下载"
            is FontPackState.UpdateAvailable -> "有更新"
            is FontPackState.Failed -> "下载失败"
        }
        val progress = when (packState) {
            is FontPackState.Downloading -> fraction(packState.bytes, packState.total)
            is FontPackState.Paused -> fraction(packState.bytes, packState.total)
            else -> null
        }
        val progressText = when (packState) {
            is FontPackState.Downloading -> if (packState.total > 0L) {
                val base = "${formatBytes(packState.bytes)} / ${formatBytes(packState.total)}"
                if (packState.speedBps > 0L) "$base · ${formatSpeed(packState.speedBps)}" else base
            } else null
            is FontPackState.Paused -> "${formatBytes(packState.bytes)} / ${formatBytes(packState.total)}"
            else -> null
        }
        val primary = when (packState) {
            is FontPackState.Missing -> ComponentAction("下载", { vm.installFont(host.context, pack) })
            is FontPackState.Downloading -> ComponentAction("暂停", { vm.pauseFont(pack) })
            is FontPackState.Paused -> ComponentAction("继续", { vm.resumeFont(pack) })
            is FontPackState.Failed -> ComponentAction("重试", { vm.installFont(host.context, pack) })
            is FontPackState.UpdateAvailable -> ComponentAction("更新", { vm.installFont(host.context, pack) })
            is FontPackState.Installed -> null
        }
        val secondary = if (packState is FontPackState.Installed || packState is FontPackState.UpdateAvailable) {
            ComponentAction(
                label = "移除",
                onClick = { vm.removeFont(host.context, pack) },
                destructive = true,
            )
        } else null
        return ComponentEntry(
            id = "font:${pack.id}",
            category = ComponentCategory.Font,
            title = pack.label,
            summary = pack.note.ifBlank { "可选字体资源，下载后可在主题中使用" },
            icon = WizardIcons.edit,
            sizeBytes = pack.sizeBytes.takeIf { it > 0L },
            installedSizeBytes = if (packState is FontPackState.Installed || packState is FontPackState.UpdateAvailable) pack.sizeBytes.takeIf { it > 0L } else null,
            phase = phase,
            statusLabel = statusLabel,
            progress = progress,
            progressText = progressText,
            detail = when (packState) {
                is FontPackState.Failed -> packState.message
                is FontPackState.UpdateAvailable -> "字体包已更新，重新下载即可替换本地字重。"
                else -> null
            },
            primaryAction = primary,
            secondaryAction = secondary,
        )
    }

    private fun fraction(bytes: Long, total: Long): Float? =
        if (total > 0L) (bytes.toFloat() / total).coerceIn(0f, 1f) else null
}