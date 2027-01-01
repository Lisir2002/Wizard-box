package com.wizard.wmb.ui.screens

import android.os.Build

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wizard.wmb.apple.IDroidBridge
import com.wizard.wmb.apple.IDroidEnvironment
import com.wizard.wmb.apple.IDroidReadiness
import com.wizard.wmb.apple.IDroidRuntimeState
import com.wizard.wmb.apple.ReadinessItem
import com.wizard.wmb.apple.ReadinessLevel
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardIconButton
import com.wizard.wmb.ui.components.WizardNavRow
import com.wizard.wmb.ui.components.WizardSegmented
import com.wizard.wmb.ui.components.WizardSwitchRow
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor
import kotlinx.coroutines.delay

/**
 * 内置 Apple 实验环境管理页（MagicBox 主进程）。
 *
 * 运行环境已完整编入本 APK：Android 壳、资源、原生运行库与 GPU 组件都在包内，
 * 所有 iDroid Activity / Service / ikernel 子进程固定运行在 :idroid 进程，
 * 固件与运行数据固定在 files/apple，与 MagicBox 的 QEMU/Alpine 虚拟机进程树完全分离。
 */
@Composable
internal fun IDroidScreen(
    onBack: () -> Unit,
    onAppleForeground: () -> Unit = {},
    onAppleLeft: () -> Unit = {},
) {
    val context = LocalContext.current
    val t = LocalTokens.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var state by remember { mutableStateOf(IDroidBridge.runtimeState(context)) }
    var profile by remember { mutableStateOf(IDroidBridge.deviceProfile(context)) }
    var hint by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<String?>(null) }
    var busyPolls by remember { mutableStateOf(0) }
    var confirmDelete by remember { mutableStateOf(false) }
    var perfMode by remember { mutableStateOf(IDroidBridge.appleConfig(context, "perf_mode", "auto")) }
    var glassCompat by remember { mutableStateOf(IDroidBridge.appleConfigBool(context, "glass_compat", false)) }
    var bottomNav by remember { mutableStateOf(IDroidBridge.appleConfigBool(context, "bottom_nav", true)) }
    var gestureShield by remember { mutableStateOf(IDroidBridge.appleConfigBool(context, "gesture_shield", true)) }
    var doubleSwipe by remember { mutableStateOf(IDroidBridge.appleConfigBool(context, "double_swipe_status", true)) }
    val pinWouldLock = remember { IDroidBridge.appleScreenPinWouldLock(context) }
    var backPrevious by remember { mutableStateOf(IDroidBridge.appleConfigBool(context, "back_previous", true)) }
    var pacgaFast by remember { mutableStateOf(IDroidBridge.appleConfigBool(context, "pacga_fast", true)) }
    var neutralColor by remember { mutableStateOf(IDroidBridge.appleConfigBool(context, "neutral_color", true)) }
    var tab by remember { mutableStateOf(0) }
    var showReadiness by remember { mutableStateOf(false) }
    var showIsolation by remember { mutableStateOf(false) }
    var showSteps by remember { mutableStateOf(false) }
    var showNotice by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }

    fun saveConfig(key: String, value: String) {
        hint = if (IDroidBridge.writeAppleConfig(context, key, value)) {
            "已保存，重新启动 Apple 环境后生效"
        } else {
            "配置写入失败"
        }
    }

    fun refresh() {
        state = IDroidBridge.runtimeState(context)
        profile = IDroidBridge.deviceProfile(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                onAppleLeft()
                refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun launchAppleNow() {
        if (Build.VERSION.SDK_INT < IDroidEnvironment.MIN_ANDROID_API) {
            hint = "Apple 实验环境需要 Android 11 及以上"
            return
        }
        val launched = when {
            state.running -> IDroidBridge.launch(context)
            state.firmwareInstalled -> IDroidBridge.launch(context)
            else -> IDroidBridge.launchSetup(context)
        }
        if (launched) {
            onAppleForeground()
            hint = null
        } else {
            hint = when {
                state.running -> "无法回到 Apple 环境"
                state.firmwareInstalled -> "无法启动 Apple 环境"
                else -> "无法打开内置配置向导"
            }
        }
    }

    // 配置向导/设置页在 :idroid 进程运行，页面在前台时低频轮询以更新安装与运行状态。
    LaunchedEffect(Unit) {
        while (true) {
            delay(1200)
            refresh()
            if (busy) {
                busyPolls += 1
                val next = IDroidBridge.runtimeState(context)
                if (pendingAction == "stop" && !next.running) {
                    busy = false
                    pendingAction = null
                    busyPolls = 0
                    hint = "Apple 环境已停止"
                } else if (pendingAction == "delete" && !next.firmwareInstalled) {
                    busy = false
                    pendingAction = null
                    busyPolls = 0
                    hint = "已删除已安装的 Apple 系统"
                } else if (busyPolls >= 12) {
                    busy = false
                    pendingAction = null
                    busyPolls = 0
                    hint = "指令已发送，但环境状态暂未变化，请稍后刷新重试"
                }
            }
        }
    }

    val readiness = remember(profile) { IDroidEnvironment.evaluate(profile) }

    fun openUrl(url: String) {
        hint = if (IDroidBridge.openUrl(context, url)) null else "没有可用的浏览器来打开这个链接"
    }

    fun primaryAction() {
        launchAppleNow()
    }

    fun stopEnvironment() {
        val ok = IDroidBridge.stop(context)
        busy = ok
        busyPolls = 0
        pendingAction = if (ok) "stop" else null
        hint = if (ok) "正在停止 Apple 环境…" else "无法发送停止指令"
    }

    if (showDiagnostics) {
        IDroidDiagnosticsScreen(onBack = { showDiagnostics = false })
        return
    }

    if (confirmDelete) {
        AppleDialog(
            title = "删除已安装的 Apple 系统？",
            onDismiss = { confirmDelete = false },
            actions = {
                Row(modifier = Modifier.fillMaxWidth()) {
                    WizardButton(
                        text = "取消",
                        onClick = { confirmDelete = false },
                        modifier = Modifier.weight(1f),
                        style = WizardButtonStyle.Outline,
                    )
                    Spacer(modifier = Modifier.width(WizardSpace.xs))
                    WizardButton(
                        text = "删除",
                        onClick = {
                            confirmDelete = false
                            val ok = IDroidBridge.deleteSystem(context)
                            busy = ok
                            busyPolls = 0
                            pendingAction = if (ok) "delete" else null
                            hint = if (ok) "正在删除 Apple 系统…" else "无法发送删除指令"
                        },
                        modifier = Modifier.weight(1f),
                        style = WizardButtonStyle.Primary,
                    )
                }
            },
        ) {
            Text(
                text = "将停止并删除内置 Apple 环境已准备的 iOS 根系统与固件，释放 files/apple 下的空间；" +
                    "不会影响 MagicBox 的 Linux 虚拟机、工作区或其他应用数据。",
                style = WizardType.body,
                color = t.textSecondary,
            )
        }
    }

    if (showReadiness) {
        AppleDialog(
            title = "设备条件",
            onDismiss = { showReadiness = false },
            actions = {
                WizardButton(
                    text = "关闭",
                    onClick = { showReadiness = false },
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Secondary,
                )
            },
        ) { ReadinessCard(readiness = readiness) }
    }

    if (showIsolation) {
        AppleDialog(
            title = "进程与数据隔离",
            onDismiss = { showIsolation = false },
            actions = {
                WizardButton(
                    text = "关闭",
                    onClick = { showIsolation = false },
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Secondary,
                )
            },
        ) { IsolationCard(state = state) }
    }

    if (showSteps) {
        AppleDialog(
            title = "使用步骤",
            onDismiss = { showSteps = false },
            actions = {
                WizardButton(
                    text = "关闭",
                    onClick = { showSteps = false },
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Secondary,
                )
            },
        ) { StepsCard() }
    }

    if (showNotice) {
        AppleDialog(
            title = "实验性提示与许可证",
            onDismiss = { showNotice = false },
            actions = {
                WizardButton(
                    text = "关闭",
                    onClick = { showNotice = false },
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Secondary,
                )
            },
        ) { NoticeCard() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(t.bgBase),
    ) {
        WizardTopBar(
            title = "Apple 实验环境",
            onBack = onBack,
            help = IDroidHelp,
            actions = {
                WizardIconButton(
                    icon = WizardIcons.refresh,
                    contentDescription = "刷新状态",
                    onClick = {
                        hint = null
                        if (!busy) refresh()
                    },
                    tint = if (busy) t.textTertiary else t.textPrimary,
                )
            },
        )
        Column(modifier = Modifier.padding(horizontal = ScreenPadding)) {
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            HeroCard(
                state = state,
                busy = busy,
                onPrimary = { primaryAction() },
                onStop = { stopEnvironment() },
                onSettings = {
                    if (Build.VERSION.SDK_INT < IDroidEnvironment.MIN_ANDROID_API) {
                        hint = "Apple 实验环境需要 Android 11 及以上"
                    } else if (IDroidBridge.launchSettings(context)) {
                        onAppleForeground()
                        hint = null
                    } else {
                        hint = "无法打开环境设置"
                    }
                },
                onSetup = {
                    if (Build.VERSION.SDK_INT < IDroidEnvironment.MIN_ANDROID_API) {
                        hint = "Apple 实验环境需要 Android 11 及以上"
                    } else if (IDroidBridge.launchSetup(context)) {
                        onAppleForeground()
                        hint = null
                    } else {
                        hint = "无法打开配置向导"
                    }
                },
                hint = hint,
            )
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            WizardSegmented(
                options = listOf("运行", "性能", "显示交互", "维护"),
                selectedIndex = tab,
                onSelect = { tab = it },
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScreenPadding),
        ) {
            Spacer(modifier = Modifier.height(WizardSpace.md))
            when (tab) {
                0 -> {
                    WizardCard(modifier = Modifier.fillMaxWidth()) {
                        Column {
                            WizardNavRow(
                                title = "设备条件",
                                subtitle = readiness.summary,
                                onClick = { showReadiness = true },
                            )
                            WizardDivider()
                            WizardNavRow(
                                title = "进程与数据隔离",
                                subtitle = "${IDroidEnvironment.INTERNAL_PROCESS} 独立进程树 · ${IDroidEnvironment.DATA_DIR}",
                                onClick = { showIsolation = true },
                            )
                            WizardDivider()
                            WizardNavRow(
                                title = "使用步骤",
                                subtitle = "配置向导、首次启动与清理步骤",
                                onClick = { showSteps = true },
                            )
                        }
                    }
                }
                1 -> {
                    WizardCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(vertical = WizardSpace.sm)) {
                            Text(
                                text = "性能模式",
                                style = WizardType.bodyStrong,
                                color = t.textPrimary,
                                modifier = Modifier.padding(horizontal = WizardSpace.md),
                            )
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = WizardSpace.md),
                            ) {
                                val modes = listOf("auto" to "自动", "performance" to "性能", "battery" to "省电")
                                modes.forEachIndexed { index, (value, label) ->
                                    if (index > 0) Spacer(modifier = Modifier.width(WizardSpace.xs))
                                    WizardButton(
                                        text = label,
                                        onClick = {
                                            perfMode = value
                                            saveConfig("perf_mode", value)
                                        },
                                        modifier = Modifier.weight(1f),
                                        style = if (perfMode == value) WizardButtonStyle.Primary else WizardButtonStyle.Secondary,
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            Text(
                                text = "性能优先：强制 2× 渲染并保留设备刷新率；省电：2× 渲染 + 60Hz 上限；自动：按内存与 GPU 档位判断。重启 Apple 环境后生效。",
                                style = WizardType.caption,
                                color = t.textTertiary,
                                modifier = Modifier.padding(horizontal = WizardSpace.md),
                            )
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            WizardDivider()
                            WizardSwitchRow(
                                title = "软件 PAC 加速",
                                checked = pacgaFast,
                                onCheckedChange = {
                                    pacgaFast = it
                                    saveConfig("pacga_fast", it.toString())
                                },
                                subtitle = "缺少 paca / pacg 时用地址改写与 SipHash 缓存桩模拟，避免每条 PACGA 触发信号",
                            )
                            WizardDivider()
                            WizardSwitchRow(
                                title = "兼容模式（降低透明度）",
                                checked = glassCompat,
                                onCheckedChange = {
                                    glassCompat = it
                                    saveConfig("glass_compat", it.toString())
                                },
                                subtitle = "默认关闭以保留 iOS 原生 Liquid Glass；开启后改用纯色材质并减少 GPU 合成开销",
                            )
                        }
                    }
                }
                2 -> {
                    WizardCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(vertical = WizardSpace.sm)) {
                            WizardSwitchRow(
                                title = "标准色温（修复整体发黄）",
                                checked = neutralColor,
                                onCheckedChange = {
                                    neutralColor = it
                                    saveConfig("neutral_color", it.toString())
                                },
                                subtitle = "中和 iOS 原彩显示 / 夜览带来的暖黄色偏，恢复标准白平衡；重启 Apple 环境后生效",
                            )
                            WizardDivider()
                            WizardSwitchRow(
                                title = "底部四键导航栏",
                                checked = bottomNav,
                                onCheckedChange = {
                                    bottomNav = it
                                    saveConfig("bottom_nav", it.toString())
                                },
                                subtitle = "返回 / 主屏 / 多任务 / 关机，胶囊材质实时跟随 iOS 明暗主题",
                            )
                            WizardDivider()
                            WizardSwitchRow(
                                title = "手势屏蔽（固定屏幕）",
                                checked = gestureShield,
                                onCheckedChange = {
                                    gestureShield = it
                                    saveConfig("gesture_shield", it.toString())
                                },
                                subtitle = if (pinWouldLock) {
                                    "系统设置为退出固定屏幕时锁屏，运行时将跳过自动固定以免关机后锁住宿主屏幕；关闭该系统选项后可恢复手势屏蔽"
                                } else {
                                    "运行时屏蔽 Android 主屏、多任务与通知栏手势；关机离开 Apple 环境时安全解除固定，不会锁住宿主屏幕"
                                },
                            )
                            WizardDivider()
                            WizardSwitchRow(
                                title = "顶部双划唤出 Android 状态栏",
                                checked = doubleSwipe,
                                onCheckedChange = { on ->
                                    doubleSwipe = on
                                    saveConfig("double_swipe_status", on.toString())
                                    if (on && !gestureShield) {
                                        gestureShield = true
                                        saveConfig("gesture_shield", "true")
                                    }
                                },
                                subtitle = "单次顶部下滑交给 iOS；两次快速顶部下滑显示 Android 状态栏，触摸内容区立即收回",
                            )
                            WizardDivider()
                            WizardSwitchRow(
                                title = "返回手势回退上一级",
                                checked = backPrevious,
                                onCheckedChange = {
                                    backPrevious = it
                                    saveConfig("back_previous", it.toString())
                                },
                                subtitle = "左右边缘返回手势与返回键转发为 iOS 上一级返回，而不是直接回主屏",
                            )
                        }
                    }
                }
                else -> {
                    WizardCard(modifier = Modifier.fillMaxWidth()) {
                        Column {
                            WizardNavRow(
                                title = "最近启动诊断",
                                subtitle = "独立页面查看崩溃、启动链路、报告与原生日志",
                                onClick = { showDiagnostics = true },
                            )
                            WizardDivider()
                            WizardNavRow(
                                title = "实验性提示与许可证",
                                subtitle = "支持范围、注意事项与开源声明",
                                onClick = { showNotice = true },
                            )
                            WizardDivider()
                            WizardNavRow(
                                title = "iDroid 上游源码",
                                subtitle = "tiann/iDroid · 基于 v${IDroidEnvironment.IDROID_VERSION}",
                                onClick = { openUrl(IDroidEnvironment.SOURCE_CODE) },
                            )
                            WizardDivider()
                            WizardNavRow(
                                title = "GNU GPL-3.0 许可证",
                                subtitle = "内置 iDroid 及其衍生组合的许可证全文",
                                onClick = { openUrl("https://www.gnu.org/licenses/gpl-3.0.html") },
                            )
                        }
                    }
                    if (state.firmwareInstalled) {
                        Spacer(modifier = Modifier.height(WizardSpace.md))
                        WizardButton(
                            text = "删除已安装系统",
                            onClick = { confirmDelete = true },
                            modifier = Modifier.fillMaxWidth(),
                            style = WizardButtonStyle.Outline,
                            enabled = !busy,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(WizardSpace.xl + LocalBarReserve.current))
        }
    }
}

/** 使用 MagicBox 令牌系统的弹窗，避免 Material AlertDialog 在自定义主题下出现白字/异色底。 */
@Composable
private fun AppleDialog(
    title: String,
    onDismiss: () -> Unit,
    actions: @Composable () -> Unit,
    maxContentHeight: Dp = 430.dp,
    content: @Composable () -> Unit,
) {
    val t = LocalTokens.current
    Dialog(onDismissRequest = onDismiss) {
        WizardCard(modifier = Modifier.fillMaxWidth(), elevated = true) {
            Column(modifier = Modifier.padding(WizardSpace.md)) {
                Text(
                    text = title,
                    style = WizardType.headline,
                    color = t.textPrimary,
                )
                Spacer(modifier = Modifier.height(WizardSpace.sm))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxContentHeight)
                        .verticalScroll(rememberScrollState()),
                ) { content() }
                Spacer(modifier = Modifier.height(WizardSpace.md))
                actions()
            }
        }
    }
}

@Composable
private fun HeroCard(
    state: IDroidRuntimeState,
    busy: Boolean,
    onPrimary: () -> Unit,
    onStop: () -> Unit,
    onSettings: () -> Unit,
    onSetup: () -> Unit,
    hint: String?,
) {
    val t = LocalTokens.current
    val statusLabel = when {
        state.running -> "运行中"
        state.firmwareInstalled -> "已准备好"
        else -> "尚未配置"
    }
    val statusColor = if (state.running || state.firmwareInstalled) t.successColor else t.textSecondary
    val primaryLabel = when {
        state.running -> "返回 Apple 环境"
        state.firmwareInstalled -> "启动 Apple 环境"
        else -> "开始配置并下载系统"
    }
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(WizardSpace.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(t.bgFill),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = WizardIcons.layers,
                        contentDescription = null,
                        tint = t.textPrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(modifier = Modifier.width(WizardSpace.sm))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "内置 iDroid ${IDroidEnvironment.IDROID_VERSION}",
                        style = WizardType.bodyStrong,
                        color = t.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "$statusLabel · ${state.activeDevice} · 独立 :idroid 进程",
                        style = WizardType.captionLarge,
                        color = statusColor,
                    )
                }
            }
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            WizardButton(
                text = primaryLabel,
                onClick = onPrimary,
                modifier = Modifier.fillMaxWidth(),
                style = WizardButtonStyle.Primary,
                enabled = !busy,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Row(modifier = Modifier.fillMaxWidth()) {
                WizardButton(
                    text = "环境设置",
                    onClick = onSettings,
                    modifier = Modifier.weight(1f),
                    style = WizardButtonStyle.Secondary,
                    enabled = !busy,
                )
                Spacer(modifier = Modifier.width(WizardSpace.xs))
                WizardButton(
                    text = "配置向导",
                    onClick = onSetup,
                    modifier = Modifier.weight(1f),
                    style = WizardButtonStyle.Secondary,
                    enabled = !busy,
                )
            }
            if (state.running) {
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                WizardButton(
                    text = "停止环境",
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Outline,
                    enabled = !busy,
                )
            }
            hint?.let {
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(text = it, style = WizardType.captionLarge, color = t.warningColor)
            }
        }
    }
}

@Composable
private fun IsolationCard(state: IDroidRuntimeState) {
    val t = LocalTokens.current
    Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "与 Linux 虚拟机进程完全隔离",
                style = WizardType.bodyStrong,
                color = t.textPrimary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            IsolationPoint(
                title = "独立 :idroid 进程",
                body = "内置 iDroid 的全部 Activity、Service 和 ContentProvider 都声明在 ${IDroidEnvironment.INTERNAL_PROCESS}（手表侧 ${IDroidEnvironment.WATCH_PROCESS}）进程中，不进入 MagicBox 主进程。",
            )
            IsolationPoint(
                title = "独立进程树，不启动 QEMU",
                body = "WizardApp 在 :idroid 进程中只初始化 iDroid，不创建 AppContainer，不自动拉起 QEMU/Linux 虚拟机、VPN、ADB 或对话数据库。ikernel、fwprep、gpu-host 与 iOS 子进程都属于 :idroid 的进程树。",
            )
            IsolationPoint(
                title = "独立数据目录",
                body = "iDroid 的固件根、日志、GPU 缓存全部收拢到 ${IDroidEnvironment.DATA_DIR} 与 cache/apple；不读写 MagicBox 的 files/linux、files/linux-vm、files/clash、files/logs 或虚拟磁盘。",
            )
            IsolationPoint(
                title = "同 APK 的隔离边界",
                body = "单个 APK 只能共用一个 Android UID，因此这里是进程级、存储级与进程树隔离，不是独立 UID 沙盒；删除系统只清理 Apple 目录。",
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardDivider()
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            Text(
                text = when {
                    !state.firmwareInstalled -> "尚未准备固件；当前不会创建任何 iDroid 运行进程。"
                    state.running -> "当前状态：iDroid 正在 :idroid 进程树中运行，主进程只负责管理页面。"
                    else -> "当前状态：固件已就绪，尚未启动；点击启动后才创建 iDroid 进程。"
                },
                style = WizardType.captionLarge,
                color = if (state.running) t.successColor else t.textTertiary,
            )
        }
}

@Composable
private fun IsolationPoint(title: String, body: String) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 7.dp)
                .size(5.dp)
                .clip(CircleShape)
                .background(t.textTertiary),
        )
        Spacer(modifier = Modifier.width(WizardSpace.xs))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = WizardType.bodyStrong, color = t.textPrimary)
            Spacer(modifier = Modifier.height(2.dp))
            Text(text = body, style = WizardType.captionLarge, color = t.textSecondary)
        }
    }
}

@Composable
private fun ReadinessCard(readiness: IDroidReadiness) {
    val t = LocalTokens.current
    val summaryColor = when {
        readiness.blockers > 0 -> t.dangerColor
        readiness.checks > 0 -> t.warningColor
        else -> t.successColor
    }
    Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.bgFill)
                    .padding(horizontal = WizardSpace.sm, vertical = 10.dp),
            ) {
                Text(
                    text = readiness.summary,
                    style = WizardType.bodyStrong,
                    color = summaryColor,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "这里只做前置提示，最终结果以内置 iDroid 首次配置向导的逐项检测为准。",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            readiness.items.forEachIndexed { index, item ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    WizardDivider()
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                }
                ReadinessRow(item = item)
            }
        }
}

@Composable
private fun ReadinessRow(item: ReadinessItem) {
    val t = LocalTokens.current
    val (label, color, fill) = when (item.level) {
        ReadinessLevel.READY -> Triple("满足", t.successColor, t.status.successFill)
        ReadinessLevel.CHECK -> Triple("需确认", t.warningColor, t.status.warningFill)
        ReadinessLevel.BLOCKED -> Triple("不满足", t.dangerColor, t.status.dangerFill)
        ReadinessLevel.UNKNOWN -> Triple("待检测", t.textSecondary, t.bgFill)
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = item.title, style = WizardType.bodyStrong, color = t.textPrimary)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = item.actual,
                style = WizardType.captionLarge,
                color = t.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = item.detail,
                style = WizardType.caption,
                color = t.textTertiary,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "要求：${item.requirement}",
                style = WizardType.caption,
                color = t.textTertiary,
            )
        }
        Spacer(modifier = Modifier.width(WizardSpace.xs))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(100.dp))
                .background(fill)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(text = label, style = WizardType.caption, color = color)
        }
    }
}

@Composable
private fun StepsCard() {
    val t = LocalTokens.current
    Column(modifier = Modifier.fillMaxWidth()) {
            StepRow(
                number = "1",
                title = "打开内置配置向导",
                body = "点击本页“开始配置并下载系统”，向导会检查设备、GPU、子进程限制与后台运行权限，并从 Apple 服务器下载准备固件（约 11 GB，需要约 50 GB 可用空间）。",
            )
            StepRow(
                number = "2",
                title = "准备完成后启动",
                body = "配置完成后回到本页，点击“启动 Apple 环境”进入 iOS 界面；后续可在“环境设置”中调整 GPU、显示、音频等选项。",
            )
            StepRow(
                number = "3",
                title = "独立运行与清理",
                body = "iOS 运行在 :idroid 独立进程树中，与 Linux 虚拟机互不共享进程、文件或端口；可随时停止环境，或删除已安装系统释放 Apple 目录空间。",
            )
        }
}

@Composable
private fun StepRow(number: String, title: String, body: String) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(t.bgFill),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = number, style = WizardType.captionLarge, color = t.textPrimary)
        }
        Spacer(modifier = Modifier.width(WizardSpace.sm))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = WizardType.bodyStrong, color = t.textPrimary)
            Spacer(modifier = Modifier.height(2.dp))
            Text(text = body, style = WizardType.captionLarge, color = t.textSecondary)
        }
    }
}

@Composable
private fun NoticeCard() {
    val t = LocalTokens.current
    Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "实验性提示与许可证",
                style = WizardType.bodyStrong,
                color = t.warningColor,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Text(
                text = "内置 iDroid 基于 tiann/iDroid ${IDroidEnvironment.IDROID_VERSION}（GPL-3.0-or-later），已按上游要求更名与更换包名/包结构；完整许可证与第三方声明随 APK 与源码仓库提供。",
                style = WizardType.captionLarge,
                color = t.textSecondary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Text(
                text = "iDroid 仍在快速开发中：部分系统服务、Apple 账户登录、视频解码和实验系统可能不可用；App Store 下载的加密应用不能运行。固件由内置向导从 Apple 服务器下载，不随 APK 分发；使用 Apple 软件需自行遵守其许可协议。0.14.0 包环境带默认 SSH 密码，使用后请先在环境设置中修改。",
                style = WizardType.captionLarge,
                color = t.textSecondary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Text(
                text = "MagicBox 与 iDroid、Apple、Google 均无关联。",
                style = WizardType.caption,
                color = t.textTertiary,
            )
        }
}

@Composable
private fun ResourcesCard(
    onOpenSource: () -> Unit,
    onOpenLicense: () -> Unit,
) {
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            WizardNavRow(
                title = "iDroid 上游源码",
                subtitle = "tiann/iDroid · 本项目内置版本基于 v${IDroidEnvironment.IDROID_VERSION}",
                onClick = onOpenSource,
            )
            WizardDivider()
            WizardNavRow(
                title = "GNU GPL-3.0 许可证",
                subtitle = "内置 iDroid 及其衍生组合的许可证全文",
                onClick = onOpenLicense,
            )
        }
    }
}

private val IDroidHelp = HelpContent(
    title = "Apple 实验环境",
    sections = listOf(
        HelpSection(
            heading = "这是什么",
            body = "这是编入 MagicBox 的 iDroid 实验环境。iDroid 不是虚拟机，也不使用 QEMU；它在普通 Android 应用进程内运行未经修改的 iOS 用户态，由 ikernel 代替 XNU 内核。",
        ),
        HelpSection(
            heading = "为什么与 Linux 虚拟机隔离",
            body = "所有 iDroid 组件固定在 :idroid 进程，WizardApp 在该进程跳过 MagicBox 的全部业务初始化，不会自动启动 QEMU/Linux 虚拟机、VPN 或 ADB；固件、日志和缓存固定在 files/apple 与 cache/apple。",
        ),
        HelpSection(
            heading = "为什么没有独立 UID",
            body = "内置 iDroid 与 MagicBox 在同一个 APK 中，Android 只允许一个应用一个 UID；因此实现的是独立进程、独立进程树和独立数据目录，而不是另一个安装包的独立 UID 沙盒。",
        ),
        HelpSection(
            heading = "设备条件",
            body = "官方要求 arm64 且支持 LSE 原子指令、Linux 5.13+（部分 5.10 内核回移也可）、Android 11+、6 GB 内存（8 GB 推荐）、iOS 约 50 GB 可用空间以及受支持的 GPU。最终以内置 iDroid 首次配置向导的检测为准。",
        ),
    ),
)
