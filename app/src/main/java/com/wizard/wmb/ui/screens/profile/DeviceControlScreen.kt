package com.wizard.wmb.ui.screens.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.wizard.wmb.data.Repository
import com.wizard.wmb.linux.adb.AdbDeviceInfo
import com.wizard.wmb.linux.adb.AdbDeviceState
import com.wizard.wmb.linux.adb.AdbScreenState
import com.wizard.wmb.linux.RootfsState
import com.wizard.wmb.linux.adb.AdbProtocol
import com.wizard.wmb.linux.adb.ScreenAccessMode
import com.wizard.wmb.linux.adb.ScreenGrantScope
import com.wizard.wmb.linux.adb.ScreenStreamMode
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardSwitchRow
import com.wizard.wmb.ui.components.WizardTextField
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor
import kotlinx.coroutines.launch

/**
 * 设备控制：本机无线调试的配对、连接、设备信息，以及模型屏幕自动化会话的权限状态与停止入口。
 * 模型查看屏幕（画面流、UI 树）与操作屏幕（点击、滑动、按键、输入文本）首次需要用户在聊天页确认权限档与采样方式。
 */
@Composable
internal fun DeviceControlScreen(repo: Repository, onBack: () -> Unit) {
    val manager = repo.adbDeviceManager
    val state by manager.state.collectAsState()
    val screenState by manager.screenState.collectAsState()
    val rootfsState by repo.linuxRuntime.state.collectAsState()
    val scope = rememberCoroutineScope()
    val t = LocalTokens.current
    var pairCode by rememberSaveable { mutableStateOf("") }
    var pairPort by rememberSaveable { mutableStateOf("") }
    var connectPort by rememberSaveable { mutableStateOf("") }
    var confirmForget by remember { mutableStateOf(false) }
    var showPairing by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(manager) {
        manager.onPageOpened()
        onDispose { manager.onPageClosed() }
    }

    // Linux 环境升级完成（系统盘已经校验并替换）后重新探测 guest adb 并刷新状态
    LaunchedEffect(rootfsState, state.enabled) {
        if (state.enabled && rootfsState is RootfsState.Ready &&
            !repo.linuxRuntime.upgradePending() && state.environmentReady == false
        ) {
            manager.refreshEnvironment()
        }
    }

    ProfileSubPage(title = "设备控制", onBack = onBack, help = DeviceControlHelp) {
        if (!state.supported) {
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(WizardSpace.md)) {
                    Text("当前系统不支持无线调试", style = WizardType.bodyStrong, color = t.textPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "本机无线调试配对需要 Android 11 及以上系统。当前系统版本无法通过系统配对码建立本机 ADB 连接。",
                        style = WizardType.footnote,
                        color = t.textTertiary,
                    )
                }
            }
            return@ProfileSubPage
        }

        Spacer(modifier = Modifier.height(WizardSpace.sm))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            WizardSwitchRow(
                title = "启用设备控制",
                subtitle = "开启后才能配对连接本机无线调试，并允许模型查看或操作屏幕；关闭会断开当前连接、结束屏幕会话并停止发现。",
                checked = state.enabled,
                onCheckedChange = { manager.setEnabled(it) },
            )
        }

        if (!state.enabled) {
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                    Text("设备控制已关闭", style = WizardType.bodyStrong, color = t.textPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "开关关闭时不会发现无线调试服务、不会连接设备，模型也无法查看或操作屏幕；已保存的配对授权仍保留，重新开启后可直接连接。",
                        style = WizardType.footnote,
                        color = t.textTertiary,
                    )
                }
            }
        } else if (state.environmentReady == false) {
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            EnvironmentGateCard(
                state = state,
                rootfsState = rootfsState,
                sizeBytes = remember { repo.linuxRuntime.rootfsSizeBytes() },
                onInstall = { repo.linuxRuntime.install() },
                onCancel = { repo.linuxRuntime.cancelInstall() },
            )
        } else {
            ConnectionCard(
                state = state,
                onOpenSettings = { manager.openWirelessDebuggingSettings() },
                onRefreshDiscovery = { manager.restartDiscovery() },
                onRefreshInfo = { scope.launch { manager.refreshInfo() } },
                onDisconnect = { scope.launch { manager.disconnect() } },
            )

            if (state.connected || screenState.activeMode != ScreenAccessMode.NONE || screenState.request != null) {
                Spacer(modifier = Modifier.height(WizardSpace.lg))
                SectionTitle(text = "屏幕自动化会话")
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                ScreenSessionCard(
                    state = screenState,
                    connected = state.connected,
                    onStop = { manager.revokeScreenAccess("用户停止了屏幕会话") },
                    onDowngrade = { manager.downgradeActiveScreenToView() },
                    onRejectRequest = { requestId, scope ->
                        manager.respondScreenAccess(
                            requestId = requestId,
                            allow = false,
                            mode = ScreenAccessMode.NONE,
                            streamMode = ScreenStreamMode.ON_DEMAND,
                            scope = scope,
                        )
                    },
                )
            }

            if (state.connected) {
                Spacer(modifier = Modifier.height(WizardSpace.lg))
                SectionTitle(text = "设备信息")
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                DeviceInfoCard(state.device, state.busy)
            } else if (state.paired) {
                Spacer(modifier = Modifier.height(WizardSpace.lg))
                SectionTitle(text = "连接已配对设备")
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                WizardCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                        Text(
                            text = if (state.connectEndpoint != null) {
                                "已发现本机无线调试端口：${state.connectEndpoint!!.address}，正在自动重连。"
                            } else {
                                "已保存配对授权，应用启动后会自动发现并重连；当前暂未发现调试端口。请确认系统「无线调试」已开启，应用会自动重试，无需重新输入配对码。"
                            },
                            style = WizardType.footnote,
                            color = t.textSecondary,
                        )
                        if (state.connectEndpoint == null) {
                            Spacer(modifier = Modifier.height(WizardSpace.sm))
                            WizardTextField(
                                value = connectPort,
                                onValueChange = { v -> connectPort = v.filter { it.isDigit() }.take(5) },
                                placeholder = "调试端口（自动发现失败时填写）",
                                keyboardType = KeyboardType.Number,
                            )
                        }
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                        Row(horizontalArrangement = Arrangement.spacedBy(WizardSpace.sm)) {
                            WizardButton(
                                text = "连接设备",
                                onClick = {
                                    val port = if (state.connectEndpoint == null) AdbProtocol.parsePort(connectPort) else null
                                    scope.launch { manager.connect(port) }
                                },
                                enabled = !state.busy,
                                loading = state.busy && state.action?.contains("连接") == true,
                            )
                            WizardButton(
                                text = "刷新发现",
                                style = WizardButtonStyle.Outline,
                                onClick = { manager.restartDiscovery() },
                                enabled = !state.busy,
                            )
                        }
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                        WizardButton(
                            text = if (showPairing) "收起配对码配对" else "重新配对（仅密钥失效时）",
                            style = WizardButtonStyle.Outline,
                            onClick = { showPairing = !showPairing },
                            enabled = !state.busy,
                        )
                    }
                }
            }

            if (!state.connected && (!state.paired || showPairing)) {
                Spacer(modifier = Modifier.height(WizardSpace.lg))
                SectionTitle(text = "配对码配对")
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                WizardCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                        Text(
                            "1. 打开系统「无线调试」，点「使用配对码配对设备」，保持系统配对对话框不要取消。\n" +
                                "2. 下拉通知栏直接输入 6 位配对码，或切回本应用在下方输入。",
                            style = WizardType.footnote,
                            color = t.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                        Text(
                            text = when {
                                state.pairingEndpoint != null -> "已发现本机配对服务：${state.pairingEndpoint!!.address}"
                                else -> "正在等待系统配对服务广播… 若超过几秒仍未发现，可在下方手动填写配对端口。"
                            },
                            style = WizardType.caption,
                            color = if (state.pairingEndpoint != null) t.successColor else t.textTertiary,
                        )
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                        WizardTextField(
                            value = pairCode,
                            onValueChange = { v -> pairCode = v.filter { it.isDigit() }.take(6) },
                            placeholder = "6 位配对码",
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done,
                            onImeAction = {
                                if (pairCode.length == 6 && !state.busy) {
                                    val port = if (state.pairingEndpoint == null) AdbProtocol.parsePort(pairPort) else null
                                    scope.launch { manager.pair(pairCode, port) }
                                }
                            },
                        )
                        if (state.pairingEndpoint == null) {
                            Spacer(modifier = Modifier.height(WizardSpace.sm))
                            WizardTextField(
                                value = pairPort,
                                onValueChange = { v -> pairPort = v.filter { it.isDigit() }.take(5) },
                                placeholder = "配对端口（自动发现失败时填写）",
                                keyboardType = KeyboardType.Number,
                            )
                        }
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                        WizardButton(
                            text = "配对并连接",
                            onClick = {
                                val port = if (state.pairingEndpoint == null) AdbProtocol.parsePort(pairPort) else null
                                scope.launch { manager.pair(pairCode, port) }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !state.busy && pairCode.length == 6,
                            loading = state.busy && state.action?.contains("配对") == true,
                        )
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                        WizardButton(
                            text = "在通知栏输入配对码",
                            style = WizardButtonStyle.Secondary,
                            onClick = { manager.showPairingNotification() },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !state.busy,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "点击「打开无线调试设置」或上方按钮后，通知栏会出现配对码输入框；需要通知权限（设置 → 权限管理）。",
                            style = WizardType.caption,
                            color = t.textTertiary,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "授权管理")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                Text(
                    "本机 ADB 密钥保存在应用私有数据盘，并在应用私有目录保留一份备份，不离开应用目录。配对一次后无需重复输入配对码；重启应用会自动发现并重连已配对设备。仅在清除授权、在手机无线调试页取消本机配对或系统撤销调试授权时，才需要重新配对。",
                    style = WizardType.footnote,
                    color = t.textTertiary,
                )
                if (state.paired || state.connected) {
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    WizardButton(
                        text = "忘记本机 ADB 授权",
                        style = WizardButtonStyle.Outline,
                        onClick = { confirmForget = true },
                        enabled = !state.busy,
                    )
                }
            }
        }
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            containerColor = t.bgSurface,
            title = { Text("忘记 ADB 授权？", style = WizardType.bodyStrong, color = t.textPrimary) },
            text = {
                Text(
                    "将断开当前连接并清除本机保存的 ADB 密钥，下次连接需要重新在系统无线调试中用配对码配对。",
                    style = WizardType.footnote,
                    color = t.textSecondary,
                )
            },
            confirmButton = {
                WizardButton(
                    text = "清除授权",
                    style = WizardButtonStyle.Outline,
                    onClick = {
                        confirmForget = false
                        scope.launch { manager.forgetAuthorization() }
                    },
                )
            },
            dismissButton = {
                WizardButton(
                    text = "取消",
                    style = WizardButtonStyle.Outline,
                    onClick = { confirmForget = false },
                )
            },
        )
    }
}

@Composable
private fun ScreenSessionCard(
    state: AdbScreenState,
    connected: Boolean,
    onStop: () -> Unit,
    onDowngrade: () -> Unit,
    onRejectRequest: (Long, ScreenGrantScope) -> Unit,
) {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
            val request = state.request
            if (request != null) {
                Text("等待用户确认", style = WizardType.bodyStrong, color = t.textPrimary)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "模型请求${if (request.requiredMode == ScreenAccessMode.CONTROL) "操作" else "查看"}屏幕（动作：${request.action}）。" +
                        "请在聊天页确认弹窗中选择「仅查看 / 允许操作」、画面流采样方式与生效范围（本轮对话 / 对话页面 / 本工作区）；" +
                        "确认前不会抓帧、开启输入法、启动采样或发通知，等待确认阶段不会发送通知栏通知；也可以在这里拒绝本次请求。",
                    style = WizardType.footnote,
                    color = t.textSecondary,
                )
                Spacer(modifier = Modifier.height(WizardSpace.sm))
                WizardButton(
                    text = "拒绝本次请求",
                    style = WizardButtonStyle.Outline,
                    onClick = { onRejectRequest(request.id, request.defaultScope) },
                    enabled = true,
                )
                if (state.activeMode != ScreenAccessMode.NONE) {
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    WizardDivider()
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                }
            }
            if (state.activeMode != ScreenAccessMode.NONE) {
                if (request == null) {
                    Text("屏幕会话进行中", style = WizardType.bodyStrong, color = t.textPrimary)
                    Spacer(modifier = Modifier.height(4.dp))
                }
                InfoRow("权限档", if (state.activeMode == ScreenAccessMode.CONTROL) "可操作（画面流 + UI 树 + 点击/滑动/按键/输入）" else "仅查看（画面流 + UI 树，不可操作）")
                InfoRow("生效范围", "${state.scope.label} · ${state.scope.summary}")
                InfoRow("采样方式", "${state.streamMode.label} · ${state.streamMode.summary}")
                InfoRow(
                    "运行状态",
                    buildString {
                        if (!state.turnActive) {
                            append("等待下一轮（本轮采样图像已清理，后台采样已暂停，下一轮在授权仍有效时自动恢复）")
                        } else {
                            append(if (state.imeActive) "内置输入法输入中" else "采样中")
                            append("，已获取 ${state.frameCount} 帧；本轮采样图像在回答结束后自动删除")
                        }
                        if (state.turnCleared) append(" · 已清理本轮采样")
                    },
                )
                if (!state.lastError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("最近异常：${state.lastError}", style = WizardType.caption, color = t.dangerColor)
                }
                val scopeNote = when (state.scope) {
                    ScreenGrantScope.TURN -> "本轮对话范围：本轮结束自动撤销授权、停止采样、清理采样图像并恢复输入法，下一轮需重新申请。"
                    ScreenGrantScope.CONVERSATION -> "对话页面范围：当前对话页内跨多轮有效；每轮结束仍清理本轮采样图像并暂停采样，下一轮自动恢复；离开对话页自动撤销。"
                    ScreenGrantScope.WORKSPACE -> "本工作区范围：当前工作区内跨对话页复用，无需重复弹窗；切换工作区、断开连接、关闭设备控制、手动停止或重启应用后失效。"
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(scopeNote, style = WizardType.caption, color = t.textTertiary)
                Spacer(modifier = Modifier.height(WizardSpace.sm))
                Row(horizontalArrangement = Arrangement.spacedBy(WizardSpace.sm)) {
                    if (state.activeMode == ScreenAccessMode.CONTROL) {
                        WizardButton(
                            text = "降级为仅查看",
                            style = WizardButtonStyle.Secondary,
                            onClick = onDowngrade,
                        )
                    }
                    WizardButton(
                        text = "停止屏幕会话",
                        style = WizardButtonStyle.Outline,
                        onClick = onStop,
                    )
                }
            } else if (request == null) {
                Text("尚未授权屏幕访问", style = WizardType.bodyStrong, color = t.textPrimary)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (connected) {
                        "当模型调用 device 的 screen / ui / tap 等动作时，会在聊天页向你确认权限档（仅查看 / 可操作）、画面流采样方式与生效范围（本轮对话 / 对话页面 / 本工作区）。每轮回答结束都会自动删除本轮采样图像并暂停后台采样；授权仅在确认后生效，可随时在这里、聊天顶部横幅或通知栏手动停止。"
                    } else {
                        "设备连接后，模型才能请求查看或操作屏幕；首次请求会在聊天页弹窗由你选择权限档与采样方式。"
                    },
                    style = WizardType.footnote,
                    color = t.textTertiary,
                )
            }
        }
    }
}

@Composable
private fun EnvironmentGateCard(
    state: AdbDeviceState,
    rootfsState: RootfsState,
    sizeBytes: Long,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
) {
    val t = LocalTokens.current
    val installed = state.installedVersion
    val target = state.targetVersion ?: "含 adb 的版本"
    val installing = rootfsState as? RootfsState.Installing
    val sizeLabel = if (sizeBytes > 0L) "（约 ${formatBytes(sizeBytes)}）" else ""
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 14.dp)) {
            Text(
                text = if (installed == null) "需要安装 Linux 环境" else "需要升级 Linux 环境",
                style = WizardType.bodyStrong,
                color = t.textPrimary,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (installed == null) {
                    "设备控制依赖 Linux 环境 $target 内置的官方 adb，当前尚未安装 Linux 环境。"
                } else {
                    "当前 Linux 环境 $installed 未内置 adb，设备控制需要 $target。请先升级系统镜像，升级完成后会自动重新检查。"
                },
                style = WizardType.footnote,
                color = t.textSecondary,
            )
            when (rootfsState) {
                is RootfsState.Installing -> {
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    Text(
                        "${rootfsState.message} · ${rootfsState.progress}%",
                        style = WizardType.footnote,
                        color = t.textPrimary,
                    )
                    if (rootfsState.total > 0L) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            "${formatBytes(rootfsState.downloaded)} / ${formatBytes(rootfsState.total)}",
                            style = WizardType.caption,
                            color = t.textTertiary,
                        )
                    }
                }
                is RootfsState.Failed -> {
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    Text("上次安装失败：${rootfsState.message}", style = WizardType.footnote, color = t.dangerColor)
                }
                is RootfsState.Paused -> {
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    Text("已暂停在 ${rootfsState.progress}%，可继续下载。", style = WizardType.caption, color = t.warningColor)
                }
                else -> Unit
            }
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            if (installing != null) {
                WizardButton(
                    text = "取消升级",
                    style = WizardButtonStyle.Outline,
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                WizardButton(
                    text = (if (installed == null) "安装 Linux 环境" else "升级 Linux 环境") + sizeLabel,
                    style = WizardButtonStyle.Primary,
                    onClick = onInstall,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "只替换系统盘，独立数据盘中的记忆与工作区不受影响；升级会先自动停止虚拟机，完成后自动重启。",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
        }
    }
}

@Composable
private fun ConnectionCard(
    state: AdbDeviceState,
    onOpenSettings: () -> Unit,
    onRefreshDiscovery: () -> Unit,
    onRefreshInfo: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = when {
                        state.connected -> "已连接"
                        state.busy -> state.action ?: "处理中…"
                        state.paired -> "已配对，等待自动重连"
                        else -> "未连接"
                    },
                    style = WizardType.bodyStrong,
                    color = if (state.connected) t.successColor else t.textPrimary,
                )
                Spacer(modifier = Modifier.width(WizardSpace.sm))
                if (state.connected) {
                    state.device?.let {
                        Text(it.displayName(), style = WizardType.caption, color = t.textSecondary)
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (state.connected) {
                    "仅连接当前手机的本机无线调试服务；模型可通过 device 工具读取连接状态与设备信息。"
                } else if (state.paired) {
                    "已保存本机配对授权，应用启动或页面重新打开时会自动发现并重连；请确认系统「无线调试」已开启，无需重新配对。"
                } else {
                    "只支持本机无线调试（Android 11+），不会连接局域网中的其他设备。请先在系统「开发者选项 → 无线调试」中开启并配对。"
                },
                style = WizardType.caption,
                color = t.textTertiary,
            )
            if (!state.connected && state.localIpv4 != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "本机地址：${state.localIpv4}（仅用于本地发现，端口不会暴露到局域网）",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
            state.error?.takeIf { it.isNotBlank() }?.let { err ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(err, style = WizardType.footnote, color = t.dangerColor)
            }
            state.message?.takeIf { it.isNotBlank() }?.let { msg ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(msg, style = WizardType.footnote, color = t.successColor)
            }
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            if (state.connected) {
                Row(horizontalArrangement = Arrangement.spacedBy(WizardSpace.sm)) {
                    WizardButton(
                        text = "刷新信息",
                        style = WizardButtonStyle.Secondary,
                        onClick = onRefreshInfo,
                        enabled = !state.busy,
                        loading = state.busy && state.action?.contains("信息") == true,
                    )
                    WizardButton(
                        text = "断开连接",
                        style = WizardButtonStyle.Outline,
                        onClick = onDisconnect,
                        enabled = !state.busy,
                    )
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(WizardSpace.sm)) {
                    WizardButton(
                        text = "打开无线调试设置",
                        style = WizardButtonStyle.Primary,
                        onClick = onOpenSettings,
                        enabled = !state.busy,
                    )
                    WizardButton(
                        text = "刷新发现",
                        style = WizardButtonStyle.Outline,
                        onClick = onRefreshDiscovery,
                        enabled = !state.busy,
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceInfoCard(info: AdbDeviceInfo?, busy: Boolean) {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 8.dp)) {
            if (info == null) {
                Text(
                    text = if (busy) "正在读取设备信息…" else "尚无可用的设备信息，请点「刷新信息」。",
                    style = WizardType.footnote,
                    color = t.textTertiary,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                return@Column
            }
            InfoRow("设备名称", info.displayName())
            if (info.deviceName.isNotBlank() && info.deviceName != "null") InfoRow("设备名", info.deviceName)
            InfoRow("厂商 / 型号", "${info.manufacturer.ifBlank { "未知" }} / ${info.model.ifBlank { "未知" }}")
            InfoRow("Android", "${info.androidVersion.ifBlank { "未知" }}（SDK ${info.sdk.ifBlank { "未知" }}）")
            if (info.securityPatch.isNotBlank()) InfoRow("安全补丁", info.securityPatch)
            InfoRow("CPU 架构", info.abi.ifBlank { "未知" })
            InfoRow(
                "屏幕",
                info.resolution.ifBlank { "未知" } + if (info.densityDpi > 0) " · ${info.densityDpi} dpi" else "",
            )
            if (info.batteryLevel >= 0) {
                InfoRow("电池", "${info.batteryLevel}%" + if (info.batteryStatus.isNotBlank()) " · ${info.batteryStatus}" else "")
            }
            if (!info.batteryTemperatureC.isNaN()) {
                InfoRow("电池温度", "${"%.1f".format(info.batteryTemperatureC)} °C")
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(label, style = WizardType.caption, color = t.textTertiary, modifier = Modifier.width(92.dp))
        Text(value, style = WizardType.body, color = t.textPrimary, modifier = Modifier.weight(1f))
    }
}

private val DeviceControlHelp = HelpContent(
    title = "设备控制",
    sections = listOf(
        HelpSection(
            heading = "连接、设备信息与屏幕自动化",
            body = "本页把当前手机的系统无线调试连接到应用内的 QEMU Linux 环境。模型通过 device 工具可以：status / info 查看连接与设备信息；screen 查看屏幕画面流（支持一次 1~4 帧短序列）；ui 读取当前界面 UI 树（bounds 为屏幕像素坐标，可按节点编号操作）；tap / swipe / long_press / key / input_text 操作屏幕；release 结束屏幕会话。截图与界面树不写入相册或聊天历史。",
        ),
        HelpSection(
            heading = "屏幕授权、三档生效范围与双档权限",
            body = "模型第一次查看或操作屏幕时会在聊天页弹窗由你确认，确认前不会抓帧、切换输入法、启动采样或发通知：仅查看档允许获取画面流与 UI 树；可操作档额外允许点击、滑动、长按、按键与输入文本（中文等任意文本使用应用内置输入法，不依赖第三方输入法）；同时选择权限生效范围——本轮对话（默认，仅当前这一轮有效，本轮结束自动撤销授权、停止采样、删除本轮采样图像、恢复输入法并取消通知）；对话页面（当前对话页内跨多轮有效，每轮结束仍清理并暂停，下一轮自动恢复，离开对话页自动撤销）；本工作区（当前工作区内跨对话页复用，无需重复弹窗，切换工作区、断开连接、关闭设备控制、手动停止或重启应用后失效）。在已有仅查看权限下尝试操作会再次请求升级确认（默认沿用当前范围）。每轮对话结束（正常完成、停止、失败、取消）都会自动删除本轮采样图像并暂停后台采样，授权仅存内存；可随时从聊天顶部横幅、本页或通知栏手动停止，无线调试的设备配对授权仍然保留并会自动重连。",
        ),
        HelpSection(
            heading = "画面流采样方式",
            body = "确认授权时可选择：按需取帧（模型看屏时才抓帧，最省电）；常驻低频（约每秒采样一帧并缓存最近几帧，模型随时取最新画面）；混合采样（后台低频缓存，同时支持模型按需取实时短序列）。",
        ),
        HelpSection(
            heading = "只连接本机",
            body = "应用通过系统服务发现本机无线调试端口，并用 127.0.0.1 临时回环中继转发给虚拟机内的官方 adb；不会扫描或连接局域网中的其他设备，也不会把端口暴露到局域网。",
        ),
        HelpSection(
            heading = "总开关与环境要求",
            body = "设备控制默认关闭，需在本页手动开启「启用设备控制」。开启后页面会先检查 Linux 环境是否内置 adb；旧环境会直接显示升级入口，不会把 shell 报错抛给用户。关闭开关会断开连接、结束屏幕会话并停止服务发现，但保留已保存的配对授权。",
        ),
        HelpSection(
            heading = "配对与通知栏输入",
            body = "Android 11 及以上支持无线调试配对。在系统无线调试页打开配对码对话框后，可以直接在通知栏的配对通知里输入 6 位配对码完成配对（需通知权限）；也可以回到本页输入。配对一次后密钥保存在应用私有数据盘，同时在应用私有目录保留备份，应用进程重启后会自动发现并重连，不需要再次输入配对码；只有在手机端取消本机配对、系统撤销调试授权或在本页清除授权时才需要重新配对。",
        ),
        HelpSection(
            heading = "截屏与操作限制",
            body = "若页面启用了 FLAG_SECURE（禁止截屏），获取到的画面可能全黑；部分页面禁止 uiautomator 导出 UI 树或持续动画，此时可改用屏幕画面查看。操作前建议先看屏或取 UI 树确认目标位置；每次操作后旧 UI 树会失效，需要重新获取。",
        ),
    ),
)
