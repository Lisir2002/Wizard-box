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
import com.wizard.wmb.linux.adb.AdbProtocol
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardTextField
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.successColor
import kotlinx.coroutines.launch

/**
 * 设备控制：第一阶段只做本机无线调试的配对、连接与设备信息查看。
 * 截图、UI 树与点击输入属于后续阶段，这里不提供入口。
 */
@Composable
internal fun DeviceControlScreen(repo: Repository, onBack: () -> Unit) {
    val manager = repo.adbDeviceManager
    val state by manager.state.collectAsState()
    val scope = rememberCoroutineScope()
    val t = LocalTokens.current
    var pairCode by rememberSaveable { mutableStateOf("") }
    var pairPort by rememberSaveable { mutableStateOf("") }
    var connectPort by rememberSaveable { mutableStateOf("") }
    var confirmForget by remember { mutableStateOf(false) }

    DisposableEffect(manager) {
        manager.onPageOpened()
        onDispose { manager.onPageClosed() }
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
        ConnectionCard(
            state = state,
            onOpenSettings = { manager.openWirelessDebuggingSettings() },
            onRefreshDiscovery = { manager.restartDiscovery() },
            onRefreshInfo = { scope.launch { manager.refreshInfo() } },
            onDisconnect = { scope.launch { manager.disconnect() } },
        )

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
                            "已发现本机无线调试端口：${state.connectEndpoint!!.address}"
                        } else {
                            "已配对过本机，但暂未发现调试端口。请确认系统无线调试已开启，并保持本页停留 1–2 秒。"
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
                }
            }
        }

        if (!state.connected) {
            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "配对码配对")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                    Text(
                        "1. 打开系统「无线调试」，点「使用配对码配对设备」，保持系统配对对话框不要取消。\n" +
                            "2. 切回本应用，等待下方发现配对服务后输入 6 位配对码。",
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
                }
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "授权管理")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                Text(
                    "本机 ADB 密钥保存在应用私有数据盘中，不离开应用目录。配对一次后无需重复输入配对码；重启手机或切换网络后，系统通常会自动关闭无线调试，重新开启后本应用会自动尝试重连。",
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
            heading = "第一阶段：连接与设备信息",
            body = "本页只负责把当前手机的系统无线调试连接到应用内的 QEMU Linux 环境，让模型通过只读 device 工具查看连接状态与设备信息。截图、界面树与点击输入属于后续阶段。",
        ),
        HelpSection(
            heading = "只连接本机",
            body = "应用通过系统服务发现本机无线调试端口，并用 127.0.0.1 临时回环中继转发给虚拟机内的官方 adb；不会扫描或连接局域网中的其他设备，也不会把端口暴露到局域网。",
        ),
        HelpSection(
            heading = "配对与授权",
            body = "Android 11 及以上支持无线调试配对。配对一次后密钥保存在应用私有数据盘，重启手机或切换网络后系统通常会关闭无线调试，重新开启后应用可自动重连；清除授权会删除本机 ADB 密钥并要求重新配对。",
        ),
    ),
)
