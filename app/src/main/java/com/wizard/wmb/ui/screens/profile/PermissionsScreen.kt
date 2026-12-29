package com.wizard.wmb.ui.screens.profile

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.launch
import com.wizard.wmb.data.Repository
import com.wizard.wmb.linux.adb.WechatA11yBridge
import com.wizard.wmb.linux.adb.WechatA11ySettings
import com.wizard.wmb.linux.adb.WechatA11yToggleResult
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.system.AppPermissions
import com.wizard.wmb.system.PermissionId
import com.wizard.wmb.system.PermissionItem
import com.wizard.wmb.system.PermissionState
import com.wizard.wmb.system.PermissionTier
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardSwitch
import com.wizard.wmb.ui.components.rememberPermissionRequester
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/**
 * 权限管理：统一读取 [AppPermissions.snapshot]，按「必须 / 可选 / 其他」三档展示与申请。
 * 通知与安装更新走真实系统申请入口；从系统设置返回时通过生命周期自动刷新状态。
 */
@Composable
internal fun PermissionsScreen(repo: Repository, onBack: () -> Unit) {
    val context = LocalContext.current
    var items by remember { mutableStateOf(AppPermissions.snapshot(context)) }
    var wechatA11yEnabled by remember { mutableStateOf(WechatA11ySettings.isEnabledInSystem(context)) }
    val wechatA11yConnected by WechatA11yBridge.connected.collectAsState()
    val wechatA11yOn = wechatA11yEnabled || wechatA11yConnected
    var wechatA11yBusy by remember { mutableStateOf(false) }
    var wechatA11yMessage by remember { mutableStateOf<String?>(null) }
    var wechatA11yError by remember { mutableStateOf<String?>(null) }
    var showWechatA11yConfirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val refresh = {
        items = AppPermissions.snapshot(context)
        wechatA11yEnabled = WechatA11ySettings.isEnabledInSystem(context)
        WizardLogger.currentStore()?.refreshDir()
    }
    val requester = rememberPermissionRequester { refresh() }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val openSettings: (PermissionId) -> Unit = { id ->
        runCatching {
            context.startActivity(
                AppPermissions.settingsIntent(context, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { WizardLogger.e("Permission", "无法打开系统设置页", it) }
    }
    val openAccessibilitySettings: () -> Unit = {
        runCatching { context.startActivity(WechatA11ySettings.accessibilitySettingsIntent()) }
            .onFailure { WizardLogger.e("Permission", "无法打开系统无障碍设置页", it) }
        Unit
    }
    val applyWechatA11y: (Boolean) -> Unit = { enable ->
        if (!wechatA11yBusy) {
            wechatA11yBusy = true
            wechatA11yMessage = null
            wechatA11yError = null
            scope.launch {
                val result = runCatching { repo.adbDeviceManager.setWechatA11yEnabled(enable) }
                    .getOrElse { e ->
                        WechatA11yToggleResult.Error(
                            code = "unexpected",
                            message = "操作失败：${e.message ?: "未知错误"}；请前往系统 设置 → 无障碍 → 已下载的服务 → 微信兼容界面读取 手动设置。",
                        )
                    }
                when (result) {
                    is WechatA11yToggleResult.Success -> {
                        wechatA11yMessage = result.message
                        // 成功结果已由 ADB 回读校验，直接同步到开关，避免系统 provider 短暂延迟导致误显示为未开启
                        wechatA11yEnabled = result.enabled
                    }
                    is WechatA11yToggleResult.Error -> {
                        wechatA11yError = result.message
                        wechatA11yEnabled = WechatA11ySettings.isEnabledInSystem(context)
                    }
                }
                wechatA11yBusy = false
            }
        }
    }

    ProfileSubPage(title = ProfilePage.Permissions.title, onBack = onBack, help = PermissionsHelp) {
        SectionTitle(text = "权限原则")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.sm),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "只申请实际用到的最少权限：不申请存储、定位、相机、通讯录等敏感权限；日志写入应用专属目录，选择附件由系统选择器临时授权。",
                    style = WizardType.captionLarge,
                    color = LocalTokens.current.textSecondary,
                )
                Text(
                    text = "必须权限 ${items.count { it.tier == PermissionTier.Required }} 项 · " +
                        "可选权限 ${items.count { it.tier == PermissionTier.Optional }} 项 · " +
                        "其他系统权限 ${items.count { it.tier == PermissionTier.Other }} 项",
                    style = WizardType.caption,
                    color = LocalTokens.current.textTertiary,
                )
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "微信兼容界面读取（无障碍）")
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "敏感无障碍权限 · 仅监听微信 com.tencent.mm · 默认关闭",
            style = WizardType.caption,
            color = LocalTokens.current.textTertiary,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
        Spacer(modifier = Modifier.height(WizardSpace.xs + 2.dp))
        val tA11y = LocalTokens.current
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "微信兼容读取（无障碍）",
                            style = WizardType.bodyStrong.copy(fontSize = 15.sp, lineHeight = 21.sp),
                            color = tA11y.textPrimary,
                        )
                        Spacer(Modifier.height(3.dp))
                        val stateText = when {
                            wechatA11yConnected -> "已开启 · 服务已连接"
                            wechatA11yOn -> "已开启 · 等待系统绑定服务"
                            else -> "未开启"
                        }
                        Text(
                            text = stateText,
                            style = WizardType.caption,
                            color = when {
                                wechatA11yConnected -> tA11y.status.success
                                wechatA11yOn -> tA11y.textSecondary
                                else -> tA11y.textTertiary
                            },
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    WizardSwitch(
                        // 确认前开关保持关闭：只有用户点「同意并开启」且 ADB 写入校验成功后才显示已开启
                        checked = wechatA11yOn,
                        enabled = !wechatA11yBusy && !showWechatA11yConfirm,
                        onCheckedChange = { checked ->
                            if (checked) {
                                // 只弹确认说明，不提前写入系统无障碍设置
                                if (!wechatA11yOn) showWechatA11yConfirm = true
                            } else {
                                applyWechatA11y(false)
                            }
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "用途：读取微信界面控件与屏幕坐标，避免截图估算；仅监听微信 com.tencent.mm，仅本机处理，不上传，不用于支付或密码页面。服务类名使用系统同名 SelectToSpeakService 以兼容微信节点访问；属于敏感无障碍权限，可随时关闭。开启/关闭通过本机 ADB 修改系统无障碍列表，只增删本应用组件，不会删除其他无障碍服务。",
                    style = WizardType.captionLarge.copy(lineHeight = 19.sp),
                    color = tA11y.textSecondary,
                )
                if (wechatA11yBusy) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "正在通过本机 ADB 更新系统无障碍设置…",
                        style = WizardType.caption,
                        color = tA11y.textSecondary,
                    )
                }
                wechatA11yMessage?.let { msg ->
                    Spacer(Modifier.height(8.dp))
                    Text(text = msg, style = WizardType.caption, color = tA11y.status.success)
                }
                wechatA11yError?.let { err ->
                    Spacer(Modifier.height(8.dp))
                    Text(text = err, style = WizardType.caption, color = tA11y.status.danger)
                }
                Spacer(Modifier.height(10.dp))
                WizardButton(
                    text = "前往系统无障碍设置",
                    onClick = openAccessibilitySettings,
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Outline,
                )
            }
        }

        PermissionTier.entries.forEach { tier ->
            val group = items.filter { it.tier == tier }
            if (group.isEmpty()) return@forEach
            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = tier.label)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = tier.summary,
                style = WizardType.caption,
                color = LocalTokens.current.textTertiary,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs + 2.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                group.forEach { item ->
                    PermissionItemCard(
                        item = item,
                        onRequest = { requester.request(item) },
                        onSettings = { openSettings(item.id) },
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(WizardSpace.lg))
    }

    if (showWechatA11yConfirm) {
        val tDialog = LocalTokens.current
        AlertDialog(
            onDismissRequest = { showWechatA11yConfirm = false },
            containerColor = tDialog.bgSurface,
            title = {
                Text(
                    "开启微信兼容读取（无障碍）？",
                    style = WizardType.bodyStrong,
                    color = tDialog.textPrimary,
                )
            },
            text = {
                Text(
                    "开启后，Wizard MagicBox 会通过本机 ADB 将内置的微信兼容无障碍服务写入系统无障碍列表，不会删除或覆盖其他已开启的无障碍服务。\n\n" +
                        "• 用途：读取微信界面控件与屏幕坐标，避免截图估算；\n" +
                        "• 范围：仅监听微信 com.tencent.mm，仅本机处理、不上传，不用于支付/密码页面；\n" +
                        "• 兼容方式：服务类名使用系统同名 SelectToSpeakService 以兼容微信节点访问；\n" +
                        "• 风险提示：属于敏感无障碍权限，能够读取界面文本，可随时在本页关闭或前往系统设置关闭。",
                    style = WizardType.footnote,
                    color = tDialog.textSecondary,
                )
            },
            confirmButton = {
                WizardButton(
                    text = "同意并开启",
                    style = WizardButtonStyle.Primary,
                    onClick = {
                        // 仅在用户明确确认后才真正写入系统无障碍设置；成功后由 applyWechatA11y 刷新开关
                        showWechatA11yConfirm = false
                        applyWechatA11y(true)
                    },
                )
            },
            dismissButton = {
                WizardButton(
                    text = "取消",
                    style = WizardButtonStyle.Outline,
                    onClick = { showWechatA11yConfirm = false },
                )
            },
        )
    }
}

@Composable
private fun PermissionItemCard(
    item: PermissionItem,
    onRequest: () -> Unit,
    onSettings: () -> Unit,
) {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.title,
                    style = WizardType.bodyStrong.copy(fontSize = 15.sp, lineHeight = 21.sp),
                    color = t.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                val granted = item.state == PermissionState.Granted
                val chipColor = when {
                    !granted -> t.status.danger
                    item.tier == PermissionTier.Other -> t.textSecondary
                    else -> t.status.success
                }
                val chipText = when {
                    !granted -> "未开启"
                    item.tier == PermissionTier.Other -> "已声明"
                    else -> "已开启"
                }
                Text(
                    text = chipText,
                    style = WizardType.caption.copy(fontWeight = FontWeight.SemiBold),
                    color = chipColor,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(chipColor.copy(alpha = 0.12f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = item.description,
                style = WizardType.captionLarge.copy(lineHeight = 19.sp),
                color = t.textSecondary,
            )
            if (item.manifestPermissions.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = item.manifestPermissions.joinToString("  ·  ") { it.removePrefix("android.permission.") },
                    style = WizardType.caption.copy(fontFamily = FontFamily.Monospace, fontSize = 10.5.sp),
                    color = t.textTertiary,
                )
            }
            if (!item.granted) {
                Spacer(Modifier.height(10.dp))
                if (item.action != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        WizardButton(
                            text = item.actionLabel,
                            onClick = onRequest,
                            modifier = Modifier.weight(1f),
                            style = WizardButtonStyle.Primary,
                        )
                        if (item.settingsFallback) {
                            WizardButton(
                                text = "系统设置",
                                onClick = onSettings,
                                modifier = Modifier.weight(0.56f),
                                style = WizardButtonStyle.Outline,
                            )
                        }
                    }
                } else {
                    Text(
                        text = "该权限随安装由系统授予；若长期未生效，请重新安装应用。",
                        style = WizardType.caption,
                        color = t.status.danger,
                    )
                }
            }
        }
    }
}

private val PermissionsHelp = HelpContent(
    title = "权限管理",
    sections = listOf(
        HelpSection(
            heading = "必须权限",
            body = "VPN 隧道授权由系统弹窗确认；网络访问、网络状态与前台服务在安装时由系统自动授予，用于建立隧道和保持连接。",
        ),
        HelpSection(
            heading = "可选权限",
            body = "通知用于在通知栏显示连接状态；安装应用更新仅在应用内下载更新后交给系统安装器时使用；悬浮对话小窗用于在屏幕自动化会话期间退出应用后继续查看对话流与工具进度，只在屏幕会话期间出现，不读取其他应用内容。三项都可以拒绝，不影响核心功能。",
        ),
        HelpSection(
            heading = "其他权限",
            body = "应用列表可见性用于分应用代理勾选应用；VPN 服务绑定防止其他应用控制隧道。两者是系统级声明，不弹窗也不收集信息。",
        ),
        HelpSection(
            heading = "微信兼容读取（无障碍）",
            body = "可选敏感权限，默认关闭，需用户主动确认后才通过本机 ADB 写入系统无障碍列表。仅监听微信 com.tencent.mm，用于读取微信界面节点与坐标，避免截图估算；仅本机处理、不上传、不用于支付或密码页面。服务类名使用系统同名 SelectToSpeakService 以兼容微信节点访问；关闭时只移除本应用组件并解绑服务，保留其他无障碍服务。",
        ),
        HelpSection(
            heading = "屏幕自动化授权与采样清理",
            body = "模型调用 device 的屏幕查看/操作动作时，会先在聊天页弹出确认窗，由你选择权限档（仅查看/可操作）、画面流采样方式与权限生效范围三档：本轮对话（默认，仅当前这一轮有效，本轮结束自动撤销授权、停止采样、删除本轮采样图像、恢复输入法并取消通知，下一轮重新申请）；对话页面（当前对话页内跨多轮有效，每轮结束仍删除本轮采样图像并暂停采样，下一轮授权仍有效时自动恢复，离开对话页自动撤销）；本工作区（当前工作区内跨对话页复用，无需重复弹窗，切换工作区、断开连接、关闭设备控制、手动停止或重启应用后失效）。在用户点确认前不会抓帧、不会开启输入法、不会启动采样或发送通知栏通知；等待确认阶段不打扰通知栏。每轮对话结束（正常完成、停止、失败、取消）都会自动删除本轮采样图像（内存帧缓存与工作区临时 PNG）并暂停后台采样；只清理屏幕采样图，不影响用户上传附件、正常生成图片或历史附件。所有授权仅存内存，不落盘。",
        ),
        HelpSection(
            heading = "微信兼容读取的确认顺序",
            body = "权限管理页的微信兼容读取开关点击开启时只会弹出确认说明，确认前开关保持关闭且不会调用 ADB 写入系统无障碍设置；点「取消」保持关闭，点「同意并开启」并写入校验成功后才刷新为已开启。关闭时只移除本应用组件并解绑服务，保留其他无障碍服务。",
        ),
        HelpSection(
            heading = "隐私保护",
            body = "运行日志保存在应用专属目录，无需存储权限；附件选择走系统选择器临时授权；应用不会申请定位、相机、通讯录等权限。",
        ),
    ),
)