package com.wizard.wmb.ui.screens.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wizard.wmb.data.Repository
import com.wizard.wmb.linux.LinuxEnvPhase
import com.wizard.wmb.linux.LinuxEnvState
import com.wizard.wmb.linux.LinuxModuleSpec
import com.wizard.wmb.linux.LinuxModuleState
import com.wizard.wmb.linux.runtime.RuntimeState
import com.wizard.wmb.linux.runtime.VmSelfCheckState
import com.wizard.wmb.linux.runtime.WorkspaceShareMode
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardShape
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor

/**
 * Linux 环境页。
 *
 * 环境包内置 PostgreSQL 与 pgvector，下载校验后在本机初始化记忆库；
 * 页面展示环境版本、安装阶段、记忆库状态与可滚动的错误详情，
 * 长日志不会撑破卡片，升级时会明确提示保留记忆数据。
 */
@Composable
internal fun LinuxEnvScreen(
    repo: Repository,
    onBack: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val state by repo.linuxEnv.state.collectAsState()
    val t = LocalTokens.current
    val manifest = remember { repo.linuxEnv.manifest() }
    val version = manifest?.rootfsVersion ?: repo.linuxEnv.rootfsVersion()
    val alpine = manifest?.alpineVersion?.takeIf { it.isNotBlank() } ?: "3.25.1"
    val postgres = manifest?.postgresVersion?.takeIf { it.isNotBlank() } ?: "19.0"
    val pgvector = manifest?.pgvectorVersion?.takeIf { it.isNotBlank() } ?: "0.8.7"
    val size = remember { repo.linuxEnv.rootfsSizeBytes() }
    val upgradePending = repo.linuxEnv.upgradePending()
    val provisioned by repo.linuxEnv.provisioned.collectAsState()
    val moduleStates by repo.linuxEnv.moduleStates.collectAsState()
    val moduleSpecs = remember { repo.linuxEnv.moduleSpecs() }
    val envInstalled = repo.linuxEnv.isReady()
    val vmState by repo.linuxRuntime.qemu.state.collectAsState()
    val vmSelfCheck by repo.linuxRuntime.selfCheck.collectAsState()

    LaunchedEffect(Unit) {
        repo.linuxEnv.refreshState()
        repo.linuxEnv.refreshModules()
        // 环境已解包但记忆库还没完成时自动补跑初始化，界面不会再停留在待初始化快照
        if (repo.linuxEnv.isReady() && !repo.linuxEnv.isProvisioned()) {
            repo.linuxEnv.ensureProvisionedAsync()
        }
    }

    // 环境从安装中变为就绪时重新核对可选组件，避免组件区停留在旧状态
    val envReady = state is LinuxEnvState.Ready
    LaunchedEffect(envReady) {
        if (envReady) repo.linuxEnv.refreshModules()
    }

    ProfileSubPage(
        title = "Linux 环境",
        onBack = onBack,
        help = LinuxEnvHelp,
    ) {
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.xs)) {
                EnvInfoRow(
                    label = "当前状态",
                    value = envStateLabel(state, upgradePending),
                    valueColor = when (state) {
                        is LinuxEnvState.Ready -> t.successColor
                        is LinuxEnvState.Failed -> t.dangerColor
                        is LinuxEnvState.Paused -> t.warningColor
                        else -> t.textPrimary
                    },
                )
                WizardDivider()
                EnvInfoRow(label = "系统版本", value = "Alpine $alpine")
                WizardDivider()
                EnvInfoRow(label = "环境包版本", value = version)
                WizardDivider()
                EnvInfoRow(label = "内置组件", value = "PostgreSQL $postgres · pgvector $pgvector")
                WizardDivider()
                EnvInfoRow(
                    label = "下载体积",
                    value = if (size > 0L) formatBytes(size) else "以实际为准",
                )
                when (val current = state) {
                    is LinuxEnvState.Installing -> {
                        WizardDivider()
                        InstallingDetail(current)
                    }

                    is LinuxEnvState.Paused -> {
                        WizardDivider()
                        PausedDetail(current)
                    }

                    is LinuxEnvState.Failed -> {
                        WizardDivider()
                        FailedDetail(current.message)
                    }

                    else -> Unit
                }
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.sm))

        when (state) {
            is LinuxEnvState.Installing -> {
                WizardButton(
                    text = "取消安装",
                    onClick = { repo.linuxEnv.cancelInstall() },
                    style = WizardButtonStyle.Outline,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint("已下载的部分会保留，下次点「继续安装」接着下。")
            }

            is LinuxEnvState.Paused -> {
                WizardButton(
                    text = if (upgradePending) "继续升级环境" else "继续安装",
                    onClick = { repo.linuxEnv.install() },
                    style = WizardButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint(
                    if (upgradePending) {
                        "从断点接着下载新环境包，解包前会备份并校验原有记忆数据。"
                    } else {
                        "从断点接着下载，校验通过后自动解包并初始化内置记忆库。"
                    },
                )
            }

            is LinuxEnvState.Failed -> {
                WizardButton(
                    text = "重试",
                    onClick = { repo.linuxEnv.install() },
                    style = WizardButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint(
                    if (upgradePending) {
                        "重试升级并保留记忆数据；如果数据已回滚，原环境仍保持可用。"
                    } else {
                        "会重新检查环境与内置数据库；已下载的部分会保留，失败时自动换下一个下载源。"
                    },
                )
            }

            is LinuxEnvState.Ready -> {
                WizardButton(
                    text = "打开终端",
                    onClick = onOpenTerminal,
                    style = WizardButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint("环境已就绪：终端页可直接使用，模型也能在这里执行命令并读写三级记忆。")
            }

            is LinuxEnvState.Absent -> {
                WizardButton(
                    text = if (upgradePending) "升级 Linux 环境" else "下载并安装",
                    onClick = { repo.linuxEnv.install() },
                    style = WizardButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint(
                    if (upgradePending) {
                        "检测到旧环境：将下载内置 PostgreSQL 的新环境包，升级前会备份并校验记忆数据，失败自动回滚。"
                    } else if (size > 0L) {
                        "首次安装需要下载约 " + formatBytes(size) + " 的环境包，已内置 PostgreSQL 与 pgvector，无需再联网装包；下载中断会保留进度。"
                    } else {
                        "首次安装需要下载环境包，已内置 PostgreSQL 与 pgvector，无需再联网装包；下载中断会保留进度。"
                    },
                )
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.sm))

        MemoryStatusCard(
            state = state,
            provisioned = provisioned,
            upgradePending = upgradePending,
        )

        Spacer(modifier = Modifier.height(WizardSpace.sm))
        QemuVmCard(
            state = vmState,
            selfCheck = vmSelfCheck,
            onStart = { repo.linuxRuntime.startVm() },
            onStop = { repo.linuxRuntime.stopVm() },
            onSelfCheck = { repo.linuxRuntime.runSelfCheck() },
        )

        if (moduleSpecs.isNotEmpty()) {
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            OptionalModulesSection(
                specs = moduleSpecs,
                states = moduleStates,
                envInstalled = envInstalled,
                onInstall = { repo.linuxEnv.installModule(it) },
                onCancel = { repo.linuxEnv.cancelModule(it) },
                onRemove = { repo.linuxEnv.removeModule(it) },
            )
        }
    }
}

/** QEMU 虚拟机正式卡片：展示双引擎中的 VM 状态，提供启停与端到端自检。 */
@Composable
private fun QemuVmCard(
    state: RuntimeState,
    selfCheck: VmSelfCheckState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSelfCheck: () -> Unit,
) {
    val t = LocalTokens.current
    val transitioning = state is RuntimeState.Preparing ||
        state is RuntimeState.Booting ||
        state is RuntimeState.Stopping
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.sm)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = "QEMU 虚拟机",
                    style = WizardType.bodyStrong,
                    color = t.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(WizardSpace.xs))
                Text(
                    text = vmStateLabel(state),
                    style = WizardType.captionLarge,
                    color = when (state) {
                        is RuntimeState.Ready -> t.successColor
                        is RuntimeState.Degraded -> t.warningColor
                        is RuntimeState.Error -> t.dangerColor
                        else -> t.textSecondary
                    },
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "全功能 Linux 虚拟机（QEMU TCG 多线程），与极速模式同时存活、独立启停；" +
                    "按任务需求在两套引擎间路由。",
                style = WizardType.caption,
                color = t.textSecondary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            when (state) {
                RuntimeState.NotInstalled -> {
                    Text(
                        text = "尚未释放内置系统镜像。首次启动会从 APK 资产释放内核、initramfs、系统盘与数据盘模板。",
                        style = WizardType.captionLarge,
                        color = t.textPrimary,
                    )
                }

                is RuntimeState.Stopped -> {
                    Text(
                        text = "虚拟机已停止。启动后将恢复完整 Linux 用户态、Guest Agent、9p 共享与持久端口转发。",
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                    )
                }

                is RuntimeState.Preparing -> {
                    Text(
                        text = state.phase.label + (state.detail?.let { " · $it" } ?: ""),
                        style = WizardType.captionLarge,
                        color = t.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(WizardShape.pill),
                        color = t.textPrimary,
                        trackColor = t.divider,
                    )
                }

                is RuntimeState.Booting -> {
                    val seconds = String.format(java.util.Locale.US, "%.1f", state.elapsedMs / 1000.0)
                    Text(
                        text = "内核与 Guest Agent 启动中 · 已等待 ${seconds}s",
                        style = WizardType.captionLarge,
                        color = t.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(WizardShape.pill),
                        color = t.textPrimary,
                        trackColor = t.divider,
                    )
                }

                is RuntimeState.Ready -> {
                    EnvInfoRow(label = "镜像版本", value = state.imageVersion)
                    WizardDivider()
                    EnvInfoRow(
                        label = "工作区",
                        value = if (state.workspaceMode == WorkspaceShareMode.SHARED) "共享 Documents/WizardMagicBox" else "本地私有工作区",
                    )
                    WizardDivider()
                    EnvInfoRow(label = "引擎", value = "QEMU TCG multi-thread · virtio")
                }

                is RuntimeState.Degraded -> {
                    Text(
                        text = "降级运行：${state.reason}。后台正在重连 Guest Agent，进程仍在运行。",
                        style = WizardType.captionLarge,
                        color = t.warningColor,
                    )
                }

                is RuntimeState.Stopping -> {
                    Text(
                        text = if (state.graceful) "正在优雅停止虚拟机…" else "正在强制停止虚拟机…",
                        style = WizardType.captionLarge,
                        color = t.textPrimary,
                    )
                }

                is RuntimeState.Error -> {
                    Text(
                        text = "${state.code.name}：${state.message}",
                        style = WizardType.captionLarge,
                        color = t.dangerColor,
                    )
                    if (!state.detail.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        SelectionContainer {
                            Text(
                                text = state.detail,
                                style = WizardType.caption,
                                color = t.textSecondary,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp).verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                }
            }

            if (selfCheck !is VmSelfCheckState.Idle) {
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                WizardDivider()
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                VmSelfCheckSection(selfCheck)
            }

            Spacer(modifier = Modifier.height(WizardSpace.xs))
            if (state is RuntimeState.Ready || state is RuntimeState.Degraded) {
                WizardButton(
                    text = "停止虚拟机",
                    onClick = onStop,
                    style = WizardButtonStyle.Outline,
                    enabled = !transitioning,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                WizardButton(
                    text = when (state) {
                        is RuntimeState.Error -> "重新启动虚拟机"
                        is RuntimeState.Preparing, is RuntimeState.Booting -> "正在启动…"
                        else -> "启动虚拟机"
                    },
                    onClick = onStart,
                    style = WizardButtonStyle.Primary,
                    enabled = !transitioning,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardButton(
                text = when (selfCheck) {
                    is VmSelfCheckState.Running -> "正在自检…"
                    is VmSelfCheckState.Passed -> "重新自检"
                    is VmSelfCheckState.Failed -> "重试自检"
                    VmSelfCheckState.Idle -> "启动并自检"
                },
                onClick = onSelfCheck,
                style = WizardButtonStyle.Secondary,
                enabled = !transitioning && selfCheck !is VmSelfCheckState.Running,
                modifier = Modifier.fillMaxWidth(),
            )
            ActionHint("自检验证：TCG 启动、Guest Agent 流式命令与退出码、文件读写往返、内存与数据盘信息。日志保存在私有目录 linux-vm/logs/。")
        }
    }
}

private fun vmStateLabel(state: RuntimeState): String = when (state) {
    RuntimeState.NotInstalled -> "未释放镜像"
    is RuntimeState.Stopped -> "已停止"
    is RuntimeState.Preparing -> "准备中"
    is RuntimeState.Booting -> "启动中"
    is RuntimeState.Ready -> "运行中"
    is RuntimeState.Degraded -> "降级"
    is RuntimeState.Stopping -> "停止中"
    is RuntimeState.Error -> "异常"
}

@Composable
private fun VmSelfCheckSection(state: VmSelfCheckState) {
    val t = LocalTokens.current
    when (state) {
        VmSelfCheckState.Idle -> Unit
        is VmSelfCheckState.Running -> {
            Text(
                text = state.stage + (state.detail?.let { " · $it" } ?: ""),
                style = WizardType.captionLarge,
                color = t.textPrimary,
            )
            Spacer(modifier = Modifier.height(4.dp))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(WizardShape.pill),
                color = t.textPrimary,
                trackColor = t.divider,
            )
        }

        is VmSelfCheckState.Passed -> {
            val r = state.result
            Text(
                text = "自检通过",
                style = WizardType.bodyStrong,
                color = t.successColor,
            )
            Spacer(modifier = Modifier.height(4.dp))
            EnvInfoRow(label = "启动耗时", value = "${r.bootMs} ms")
            WizardDivider()
            EnvInfoRow(label = "流式 exec", value = "${r.execMs} ms · exit 0")
            WizardDivider()
            EnvInfoRow(label = "内核", value = r.kernel)
            WizardDivider()
            EnvInfoRow(label = "系统镜像", value = r.imageVersion)
            WizardDivider()
            EnvInfoRow(
                label = "内存",
                value = "${formatBytes(r.memoryAvailableBytes)} 可用 / ${formatBytes(r.memoryTotalBytes)}",
            )
            WizardDivider()
            EnvInfoRow(
                label = "数据盘",
                value = "${formatBytes(r.diskDataUsedBytes)} 已用 / ${formatBytes(r.diskDataTotalBytes)}",
            )
            WizardDivider()
            EnvInfoRow(label = "文件往返", value = if (r.fsRoundTripOk) "通过" else "异常")
            Spacer(modifier = Modifier.height(4.dp))
            SelectionContainer {
                Text(
                    text = r.execStdout.replace("\n", " · "),
                    style = WizardType.caption,
                    color = t.textSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "工作区：" + if (r.workspaceMode == WorkspaceShareMode.SHARED) "共享" else "本地私有",
                style = WizardType.caption,
                color = t.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        is VmSelfCheckState.Failed -> {
            Text(
                text = "自检失败 · ${state.stage}：${state.message}",
                style = WizardType.captionLarge,
                color = t.dangerColor,
            )
            if (!state.detail.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                SelectionContainer {
                    Text(
                        text = state.detail,
                        style = WizardType.caption,
                        color = t.textSecondary,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp).verticalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }
}

/** 可选组件区：按需安装与卸载，实时展示每个组件的下载进度、暂停与失败原因 */
@Composable
private fun OptionalModulesSection(
    specs: List<LinuxModuleSpec>,
    states: Map<String, LinuxModuleState>,
    envInstalled: Boolean,
    onInstall: (String) -> Unit,
    onCancel: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    val t = LocalTokens.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "可选组件",
            style = WizardType.captionLarge,
            color = t.textSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = WizardSpace.xs),
        )
        Text(
            text = "按需安装，独立于 Linux 环境与记忆库；组件可单独卸载，升级环境不会丢失已安装组件。",
            style = WizardType.caption,
            color = t.textTertiary,
            modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = WizardSpace.xs),
        )
        specs.forEach { spec ->
            val moduleState = states[spec.id] ?: LinuxModuleState.NotInstalled
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.sm)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = spec.displayName,
                            style = WizardType.bodyStrong,
                            color = t.textPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(WizardSpace.xs))
                        Text(
                            text = moduleStateLabel(moduleState),
                            style = WizardType.captionLarge,
                            color = moduleStateColor(moduleState),
                        )
                    }
                    if (spec.description.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = spec.description,
                            style = WizardType.caption,
                            color = t.textSecondary,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "版本 " + spec.version + " · 体积 " +
                            (if (spec.sizeBytes > 0L) formatBytes(spec.sizeBytes) else "以实际发布为准"),
                        style = WizardType.caption,
                        color = t.textTertiary,
                    )
                    when (moduleState) {
                        is LinuxModuleState.Installing -> {
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            ModuleInstallingDetail(moduleState)
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            WizardButton(
                                text = "取消安装",
                                onClick = { onCancel(spec.id) },
                                style = WizardButtonStyle.Outline,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            ActionHint("已下载的部分会保留，下次点「继续安装」接着下。")
                        }

                        is LinuxModuleState.Paused -> {
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            ModulePausedDetail(moduleState)
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            WizardButton(
                                text = "继续安装",
                                onClick = { onInstall(spec.id) },
                                style = WizardButtonStyle.Secondary,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            ActionHint("从断点继续下载，校验通过后解包并启用组件。")
                        }

                        is LinuxModuleState.Failed -> {
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            FailedDetail(moduleState.message)
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            WizardButton(
                                text = "重试",
                                onClick = { onInstall(spec.id) },
                                style = WizardButtonStyle.Secondary,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        is LinuxModuleState.Installed -> {
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            Text(
                                text = "已安装到 Linux 环境，可供附件工具与模型调用；卸载只删除本组件目录，不影响环境与记忆数据。",
                                style = WizardType.caption,
                                color = t.textTertiary,
                            )
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            WizardButton(
                                text = "卸载组件",
                                onClick = { onRemove(spec.id) },
                                style = WizardButtonStyle.Outline,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        is LinuxModuleState.Unavailable -> {
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            Text(
                                text = moduleState.reason,
                                style = WizardType.caption,
                                color = t.warningColor,
                            )
                        }

                        LinuxModuleState.NotInstalled -> {
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            if (!envInstalled) {
                                Text(
                                    text = "需先安装并准备好 Linux 环境，再下载该组件。",
                                    style = WizardType.caption,
                                    color = t.warningColor,
                                )
                            } else {
                                WizardButton(
                                    text = "下载并安装",
                                    onClick = { onInstall(spec.id) },
                                    style = WizardButtonStyle.Secondary,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(WizardSpace.xs))
        }
    }
}

@Composable
private fun moduleStateColor(state: LinuxModuleState): Color {
    val t = LocalTokens.current
    return when (state) {
        is LinuxModuleState.Installed -> t.successColor
        is LinuxModuleState.Failed -> t.dangerColor
        is LinuxModuleState.Paused -> t.warningColor
        is LinuxModuleState.Unavailable -> t.warningColor
        is LinuxModuleState.Installing -> t.textPrimary
        LinuxModuleState.NotInstalled -> t.textSecondary
    }
}

private fun moduleStateLabel(state: LinuxModuleState): String = when (state) {
    is LinuxModuleState.Installing -> state.phase.label + " " + state.progress + "%"
    is LinuxModuleState.Paused -> "已暂停（" + state.progress + "%）"
    is LinuxModuleState.Installed -> "已安装"
    is LinuxModuleState.Failed -> "安装失败"
    is LinuxModuleState.Unavailable -> "产物待发布"
    LinuxModuleState.NotInstalled -> "未安装"
}

/** 组件安装中的细节：阶段、进度条、已下载体积、速度与换源提示 */
@Composable
private fun ModuleInstallingDetail(state: LinuxModuleState.Installing) {
    val t = LocalTokens.current
    val fraction = (state.progress / 100f).coerceIn(0f, 1f)
    LinearProgressIndicator(
        progress = { fraction },
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(WizardShape.pill),
        color = t.textPrimary,
        trackColor = t.divider,
    )
    Spacer(modifier = Modifier.height(WizardSpace.xs))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = state.phase.label + " " + state.progress + "%",
            style = WizardType.captionLarge,
            color = t.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (state.total > 0L && state.phase != LinuxEnvPhase.Connecting) {
            Spacer(modifier = Modifier.width(WizardSpace.xs))
            Text(
                text = formatBytes(state.downloaded) + " / " + formatBytes(state.total),
                style = WizardType.captionLarge,
                color = t.textSecondary,
                maxLines = 1,
            )
        }
    }
    Spacer(modifier = Modifier.height(4.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = buildString {
                append(state.message)
                if (state.source.isNotEmpty() && state.phase == LinuxEnvPhase.Downloading) {
                    append("（")
                    append(state.source)
                    append("）")
                }
            },
            style = WizardType.caption,
            color = t.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (state.phase == LinuxEnvPhase.Downloading && state.speedBps > 0L) {
            Spacer(modifier = Modifier.width(WizardSpace.xs))
            Text(
                text = formatSpeed(state.speedBps),
                style = WizardType.caption,
                color = t.textTertiary,
                maxLines = 1,
            )
        }
    }
    if (state.attemptMax > 1 && state.attempt > 1) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "已切换到第 " + state.attempt + " 个下载源（共 " + state.attemptMax + " 个）",
            style = WizardType.caption,
            color = t.textTertiary,
        )
    }
}

@Composable
private fun ModulePausedDetail(state: LinuxModuleState.Paused) {
    val t = LocalTokens.current
    val fraction = (state.progress / 100f).coerceIn(0f, 1f)
    LinearProgressIndicator(
        progress = { fraction },
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(WizardShape.pill),
        color = t.textSecondary,
        trackColor = t.divider,
    )
    Spacer(modifier = Modifier.height(WizardSpace.xs))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "已暂停",
            style = WizardType.captionLarge,
            color = t.textSecondary,
        )
        Text(
            text = if (state.total > 0L) {
                formatBytes(state.downloaded) + " / " + formatBytes(state.total)
            } else {
                formatBytes(state.downloaded)
            },
            style = WizardType.captionLarge,
            color = t.textSecondary,
        )
    }
}

/** 记忆库状态卡片：展示初始化状态、组件与数据保护说明 */
@Composable
private fun MemoryStatusCard(
    state: LinuxEnvState,
    provisioned: Boolean,
    upgradePending: Boolean,
) {
    val t = LocalTokens.current
    val (statusText, statusColor) = when {
        state is LinuxEnvState.Failed && state.message.contains("记忆库") -> "初始化失败" to t.dangerColor
        state is LinuxEnvState.Failed -> "等待重试" to t.dangerColor
        state is LinuxEnvState.Installing && state.phase == LinuxEnvPhase.Provisioning -> "正在初始化" to t.warningColor
        state is LinuxEnvState.Installing -> "等待环境解包" to t.textSecondary
        state is LinuxEnvState.Paused -> "等待继续安装" to t.textSecondary
        state is LinuxEnvState.Absent -> if (upgradePending) "等待升级环境" to t.warningColor else "尚未安装环境" to t.textSecondary
        provisioned -> "已就绪" to t.successColor
        else -> "待初始化" to t.warningColor
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "记忆库",
            style = WizardType.captionLarge,
            color = t.textSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = WizardSpace.xs),
        )
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.xs)) {
                EnvInfoRow(label = "状态", value = statusText, valueColor = statusColor)
                WizardDivider()
                EnvInfoRow(label = "运行位置", value = "内置在 Linux 环境中，本机运行")
                WizardDivider()
                EnvInfoRow(label = "记忆分级", value = "对话 / 工作区 / 全局，全局写入需确认")
                WizardDivider()
                EnvInfoRow(label = "数据保护", value = "升级环境时自动备份并校验 PGDATA")
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(
                    text = "记忆数据保存在容器的 /var/lib/wizard/pgdata。环境升级只替换系统文件，" +
                        "旧数据会先备份到新目录并逐文件核对，迁移失败自动回滚。",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
        }
    }
}

/** 两行式信息行：值较长时自动换行，不挤压左侧标签 */
@Composable
private fun EnvInfoRow(
    label: String,
    value: String,
    valueColor: Color = LocalTokens.current.textPrimary,
) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = WizardSpace.sm),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = WizardType.body,
            color = t.textSecondary,
            maxLines = 1,
            modifier = Modifier.width(92.dp),
        )
        Spacer(modifier = Modifier.width(WizardSpace.sm))
        Text(
            text = value,
            style = WizardType.body,
            color = valueColor,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ActionHint(text: String) {
    val t = LocalTokens.current
    Spacer(modifier = Modifier.height(WizardSpace.xs))
    Text(
        text = text,
        style = WizardType.caption,
        color = t.textTertiary,
    )
}

/** 安装中的细节：阶段、进度条、已下载体积与速度 */
@Composable
private fun InstallingDetail(state: LinuxEnvState.Installing) {
    val t = LocalTokens.current
    val fraction = (state.progress / 100f).coerceIn(0f, 1f)
    val barModifier = Modifier
        .fillMaxWidth()
        .height(6.dp)
        .clip(WizardShape.pill)
    if (state.phase == LinuxEnvPhase.Provisioning) {
        LinearProgressIndicator(
            modifier = barModifier,
            color = t.textPrimary,
            trackColor = t.divider,
        )
    } else {
        LinearProgressIndicator(
            progress = { fraction },
            modifier = barModifier,
            color = t.textPrimary,
            trackColor = t.divider,
        )
    }
    Spacer(modifier = Modifier.height(WizardSpace.xs))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = state.phase.label + " " + state.progress + "%",
            style = WizardType.captionLarge,
            color = t.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (state.total > 0L && state.phase != LinuxEnvPhase.Connecting && state.phase != LinuxEnvPhase.Provisioning) {
            Spacer(modifier = Modifier.width(WizardSpace.xs))
            Text(
                text = formatBytes(state.downloaded) + " / " + formatBytes(state.total),
                style = WizardType.captionLarge,
                color = t.textSecondary,
                maxLines = 1,
            )
        }
    }
    Spacer(modifier = Modifier.height(4.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = buildString {
                append(state.message)
                if (state.source.isNotEmpty() && state.phase == LinuxEnvPhase.Downloading) {
                    append("（")
                    append(state.source)
                    append("）")
                }
            },
            style = WizardType.caption,
            color = t.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (state.phase == LinuxEnvPhase.Downloading && state.speedBps > 0L) {
            Spacer(modifier = Modifier.width(WizardSpace.xs))
            Text(
                text = formatSpeed(state.speedBps),
                style = WizardType.caption,
                color = t.textTertiary,
                maxLines = 1,
            )
        }
    }
    if (state.attemptMax > 1 && state.attempt > 1) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "已切换到第 " + state.attempt + " 个下载源（共 " + state.attemptMax + " 个）",
            style = WizardType.caption,
            color = t.textTertiary,
        )
    }
    Spacer(modifier = Modifier.height(WizardSpace.xs))
}

/** 已暂停：保留已下载部分，提示从断点继续 */
@Composable
private fun PausedDetail(state: LinuxEnvState.Paused) {
    val t = LocalTokens.current
    val fraction = (state.progress / 100f).coerceIn(0f, 1f)
    LinearProgressIndicator(
        progress = { fraction },
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(WizardShape.pill),
        color = t.textSecondary,
        trackColor = t.divider,
    )
    Spacer(modifier = Modifier.height(WizardSpace.xs))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "已暂停",
            style = WizardType.captionLarge,
            color = t.textSecondary,
        )
        Text(
            text = if (state.total > 0L) {
                formatBytes(state.downloaded) + " / " + formatBytes(state.total)
            } else {
                formatBytes(state.downloaded)
            },
            style = WizardType.captionLarge,
            color = t.textSecondary,
        )
    }
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = "已下载的内容会留在本机，继续安装时从断点接着下。",
        style = WizardType.caption,
        color = t.textTertiary,
    )
    Spacer(modifier = Modifier.height(WizardSpace.xs))
}

/** 失败原因：弱色底与边框，长文本限定高度并可滚动、可选中复制 */
@Composable
private fun FailedDetail(message: String) {
    val t = LocalTokens.current
    val detail = message.ifBlank { "安装失败，请重试或查看运行日志" }
    val scroll = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(WizardShape.image)
            .background(t.status.dangerFill)
            .border(1.dp, t.status.danger.copy(alpha = 0.35f), WizardShape.image)
            .padding(WizardSpace.sm),
    ) {
        Text(
            text = "错误详情",
            style = WizardType.captionLarge,
            color = t.dangerColor,
        )
        Spacer(modifier = Modifier.height(4.dp))
        SelectionContainer {
            Text(
                text = detail,
                style = WizardType.caption,
                color = t.dangerColor,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .verticalScroll(scroll),
            )
        }
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        Text(
            text = "内容可上下滑动并长按复制；完整日志可在「运行日志」中搜索 LinuxEnv。",
            style = WizardType.caption,
            color = t.textTertiary,
        )
    }
    Spacer(modifier = Modifier.height(WizardSpace.xs))
}

/** 把环境状态折成一句中文 */
private fun envStateLabel(state: LinuxEnvState, upgradePending: Boolean): String = when (state) {
    is LinuxEnvState.Absent -> if (upgradePending) "可升级" else "未安装"
    is LinuxEnvState.Paused -> (if (upgradePending) "升级已暂停（" else "已暂停（") + state.progress + "%）"
    is LinuxEnvState.Installing -> state.phase.label + " " + state.progress + "%"
    is LinuxEnvState.Ready -> "已就绪"
    is LinuxEnvState.Failed -> if (upgradePending) "升级失败" else "安装失败"
}

private val LinuxEnvHelp = HelpContent(
    title = "Linux 环境",
    sections = listOf(
        HelpSection(
            heading = "这是什么",
            body = "应用在手机里跑一套真正的 Linux 用户态：模型可以在这里执行命令、" +
                "读写文件，终端页也能直接操作它。环境本体是 Alpine 系统包，已内置 " +
                "PostgreSQL 19、pgvector 与 curl；校验通过后在手机本地初始化记忆库，不再联网安装数据库组件。",
        ),
        HelpSection(
            heading = "安装与升级",
            body = "环境包下载时自动选择能连上的镜像并显示体积与速度；中途取消或断网会保留已下载的部分，" +
                "下次继续时从断点接着下；校验不通过会自动换源重下，解包先写到暂存目录，成功后才替换旧环境。" +
                "升级前会把旧环境的 PGDATA 与记忆数据备份到新目录并逐文件校验，迁移失败自动回滚，不破坏已有记忆。",
        ),
        HelpSection(
            heading = "记忆库与隔离",
            body = "记忆按对话、工作区、全局三级隔离，全局写入需要确认；记忆数据保存在容器的 /var/lib/wizard/pgdata。" +
                "命令跑在独立的私有进程中，通过 proot 限制在 Linux 环境与工作目录内，并叠加系统调用过滤；" +
                "模型发起的命令只会在该进程里执行，服务不可用时直接拒绝；终端页在设备不支持时可退回兼容模式，顶栏会如实标出当前模式。",
        ),
    ),
)