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
import com.wizard.wmb.linux.RootfsPhase
import com.wizard.wmb.linux.RootfsState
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
 * 应用只运行 QEMU 虚拟机一种 Linux 引擎：首次安装从 GitHub 下载持久系统盘镜像，
 * 启动虚拟机后在内置 PostgreSQL 19 + pgvector 中初始化三级记忆库；
 * 数据保存在独立数据盘，升级系统镜像不会覆盖已有记忆与工作区。
 */
@Composable
internal fun LinuxEnvScreen(
    repo: Repository,
    onBack: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val state by repo.linuxRuntime.state.collectAsState()
    val t = LocalTokens.current
    val manifest = remember { repo.linuxRuntime.manifest() }
    val version = manifest?.rootfsVersion ?: repo.linuxRuntime.rootfsVersion()
    val alpine = manifest?.alpineVersion?.takeIf { it.isNotBlank() } ?: "3.25.1"
    val postgres = manifest?.postgresVersion?.takeIf { it.isNotBlank() } ?: "19.0"
    val pgvector = manifest?.pgvectorVersion?.takeIf { it.isNotBlank() } ?: "0.8.7"
    val size = remember { repo.linuxRuntime.rootfsSizeBytes() }
    val upgradePending = repo.linuxRuntime.upgradePending()
    val provisioned by repo.linuxRuntime.provisioned.collectAsState()
    val provisionError = repo.linuxRuntime.provisionError()
    val vmState by repo.linuxRuntime.qemu.state.collectAsState()
    val vmSelfCheck by repo.linuxRuntime.selfCheck.collectAsState()

    LaunchedEffect(Unit) {
        repo.linuxRuntime.refreshState()
        // 系统镜像已安装但虚拟机/记忆库还没完成时自动补启动并初始化，界面不会停留在待初始化快照
        if (repo.linuxRuntime.isReady() && !repo.linuxRuntime.isProvisioned()) {
            repo.linuxRuntime.ensureProvisionedAsync()
        }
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
                        is RootfsState.Ready -> t.successColor
                        is RootfsState.Failed -> t.dangerColor
                        is RootfsState.Paused -> t.warningColor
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
                    is RootfsState.Installing -> {
                        WizardDivider()
                        InstallingDetail(current)
                    }

                    is RootfsState.Paused -> {
                        WizardDivider()
                        PausedDetail(current)
                    }

                    is RootfsState.Failed -> {
                        WizardDivider()
                        FailedDetail(current.message)
                    }

                    else -> Unit
                }
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.sm))

        when (state) {
            is RootfsState.Installing -> {
                WizardButton(
                    text = "取消安装",
                    onClick = { repo.linuxRuntime.cancelInstall() },
                    style = WizardButtonStyle.Outline,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint("已下载的部分会保留，下次点「继续安装」接着下。")
            }

            is RootfsState.Paused -> {
                WizardButton(
                    text = if (upgradePending) "继续升级环境" else "继续安装",
                    onClick = { repo.linuxRuntime.install() },
                    style = WizardButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint(
                    if (upgradePending) {
                        "从断点接着下载系统镜像，校验通过后替换系统盘；独立数据盘中的记忆与工作区不受影响。"
                    } else {
                        "从断点接着下载，校验通过后自动解包并初始化内置记忆库。"
                    },
                )
            }

            is RootfsState.Failed -> {
                WizardButton(
                    text = "重试",
                    onClick = { repo.linuxRuntime.install() },
                    style = WizardButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint(
                    if (upgradePending) {
                        "重试下载并替换系统镜像；独立数据盘中的记忆与工作区保持不变。"
                    } else {
                        "会重新检查环境与内置数据库；已下载的部分会保留，失败时自动换下一个下载源。"
                    },
                )
            }

            is RootfsState.Ready -> {
                WizardButton(
                    text = "打开终端",
                    onClick = onOpenTerminal,
                    style = WizardButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint("环境已就绪：终端页可直接使用，模型也能在这里执行命令并读写三级记忆。")
            }

            is RootfsState.Absent -> {
                WizardButton(
                    text = if (upgradePending) "升级 Linux 环境" else "下载并安装",
                    onClick = { repo.linuxRuntime.install() },
                    style = WizardButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionHint(
                    if (upgradePending) {
                        "检测到新系统镜像：将下载并校验后替换系统盘，独立数据盘中的 PostgreSQL 记忆与工作区保持不变。"
                    } else if (size > 0L) {
                        "首次安装需要下载约 " + formatBytes(size) + " 的 QEMU 系统盘镜像（含 PostgreSQL 19 与 pgvector），安装后自动启动虚拟机；下载中断会保留进度。"
                    } else {
                        "首次安装需要下载 QEMU 系统盘镜像（含 PostgreSQL 19 与 pgvector），安装后自动启动虚拟机；下载中断会保留进度。"
                    },
                )
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.sm))

        MemoryStatusCard(
            state = state,
            provisioned = provisioned,
            upgradePending = upgradePending,
            provisionError = provisionError,
        )

        Spacer(modifier = Modifier.height(WizardSpace.sm))
        QemuVmCard(
            state = vmState,
            selfCheck = vmSelfCheck,
            onStart = { repo.linuxRuntime.startVm() },
            onStop = { repo.linuxRuntime.stopVm() },
            onSelfCheck = { repo.linuxRuntime.runSelfCheck() },
        )

    }
}

/** 唯一的 QEMU 虚拟机卡片：展示状态并提供启停与端到端自检。 */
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
                text = "应用唯一的 Linux 运行引擎（QEMU TCG 多线程）。开机后随应用自动启动，" +
                    "shell、终端、后台任务与服务都在这台持久虚拟机里运行。",
                style = WizardType.caption,
                color = t.textSecondary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            when (state) {
                RuntimeState.NotInstalled -> {
                    Text(
                        text = "QEMU 运行时尚未准备完成。若系统镜像已安装，应用会自动下载内核、initramfs 与数据盘模板并启动虚拟机；若尚未安装，请先点页面顶部的「下载并安装」。",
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
                        value = "应用私有工作区（9p 挂载为虚拟机 /root）",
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
    RuntimeState.NotInstalled -> "未准备"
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
                text = "工作区：应用私有工作区（9p 挂载为虚拟机 /root）",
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

@Composable
private fun MemoryStatusCard(
    state: RootfsState,
    provisioned: Boolean,
    upgradePending: Boolean,
    provisionError: String?,
) {
    val t = LocalTokens.current
    val (statusText, statusColor) = when {
        state is RootfsState.Failed -> "等待重试" to t.dangerColor
        state is RootfsState.Installing -> "等待系统镜像安装" to t.textSecondary
        state is RootfsState.Paused -> "等待继续安装" to t.textSecondary
        state is RootfsState.Absent -> if (upgradePending) "等待更新系统镜像" to t.warningColor else "尚未安装环境" to t.textSecondary
        provisioned -> "已就绪" to t.successColor
        provisionError != null -> "初始化失败" to t.dangerColor
        else -> "启动中 / 待初始化" to t.warningColor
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
                EnvInfoRow(label = "运行位置", value = "QEMU 虚拟机内置 PostgreSQL 19 + pgvector")
                WizardDivider()
                EnvInfoRow(label = "记忆分级", value = "对话 / 工作区 / 全局，全局写入需确认")
                WizardDivider()
                EnvInfoRow(label = "数据保护", value = "独立 ext4 数据盘，更新系统镜像不覆盖记忆")
                if (!provisionError.isNullOrBlank() && state is RootfsState.Ready && !provisioned) {
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                    SelectionContainer {
                        Text(
                            text = provisionError,
                            style = WizardType.caption,
                            color = t.dangerColor,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp).verticalScroll(rememberScrollState()),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(
                    text = "记忆数据保存在虚拟机独立数据盘的 /var/lib/wizard/pgdata；工作区经 9p 挂载为 /root。" +
                        "更新系统镜像只替换系统盘，不会清空数据盘或工作区。",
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
private fun InstallingDetail(state: RootfsState.Installing) {
    val t = LocalTokens.current
    val fraction = (state.progress / 100f).coerceIn(0f, 1f)
    val barModifier = Modifier
        .fillMaxWidth()
        .height(6.dp)
        .clip(WizardShape.pill)
    if (state.phase == RootfsPhase.Provisioning) {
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
        if (state.total > 0L && state.phase != RootfsPhase.Connecting && state.phase != RootfsPhase.Provisioning) {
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
                if (state.source.isNotEmpty() && state.phase == RootfsPhase.Downloading) {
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
        if (state.phase == RootfsPhase.Downloading && state.speedBps > 0L) {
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
private fun PausedDetail(state: RootfsState.Paused) {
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
            text = "内容可上下滑动并长按复制；完整日志可在「运行日志」中搜索 LinuxRuntimeHost。",
            style = WizardType.caption,
            color = t.textTertiary,
        )
    }
    Spacer(modifier = Modifier.height(WizardSpace.xs))
}

/** 把环境状态折成一句中文 */
private fun envStateLabel(state: RootfsState, upgradePending: Boolean): String = when (state) {
    is RootfsState.Absent -> if (upgradePending) "可升级" else "未安装"
    is RootfsState.Paused -> (if (upgradePending) "升级已暂停（" else "已暂停（") + state.progress + "%）"
    is RootfsState.Installing -> state.phase.label + " " + state.progress + "%"
    is RootfsState.Ready -> "已就绪"
    is RootfsState.Failed -> if (upgradePending) "升级失败" else "安装失败"
}

private val LinuxEnvHelp = HelpContent(
    title = "Linux 环境",
    sections = listOf(
        HelpSection(
            heading = "这是什么",
            body = "应用在手机里跑一套真正的 QEMU 虚拟机：模型可以在这里执行命令、" +
                "读写文件，终端页也能直接操作它。应用只保留 QEMU 虚拟机一种运行引擎，" +
                "已移除 proot-rs 极速模式；系统镜像、内核与 initramfs 统一从 GitHub Release 下载，" +
                "内置 Alpine 3.25.1、PostgreSQL 19 + pgvector、OpenRC、e2fsprogs 与 Guest Agent 运行时。",
        ),
        HelpSection(
            heading = "安装与升级",
            body = "系统镜像下载时自动选择能连上的镜像并显示体积与速度；中途取消或断网会保留已下载的部分，" +
                "下次继续时从断点接着下；校验不通过会自动换源重下。镜像以 system.ext4 持久系统盘保存，" +
                "以原子替换方式更新；记忆与工作区保存在独立数据盘和应用私有目录中，更新系统盘不会覆盖它们。",
        ),
        HelpSection(
            heading = "启动与隔离",
            body = "应用进程启动后会自动拉起 QEMU 虚拟机并初始化内置记忆库；未安装系统镜像时只展示下载入口。" +
                "shell、文件、apk、后台任务、端口转发与终端都通过 Guest Agent 进入同一台虚拟机执行。" +
                "工作区位于应用私有目录，经 9p 挂载为虚拟机里的 /root；记忆按对话、工作区、全局三级隔离，" +
                "保存在独立数据盘的 /var/lib/wizard/pgdata，全局写入需要确认。",
        ),
    ),
)
