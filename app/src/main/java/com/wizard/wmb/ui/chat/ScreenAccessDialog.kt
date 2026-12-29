package com.wizard.wmb.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wizard.wmb.linux.adb.AdbScreenState
import com.wizard.wmb.linux.adb.ScreenAccessMode
import com.wizard.wmb.linux.adb.ScreenAccessRequest
import com.wizard.wmb.linux.adb.ScreenGrantScope
import com.wizard.wmb.linux.adb.ScreenStreamMode
import com.wizard.wmb.system.ChatOverlayPermission
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardShape
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor

/**
 * 模型请求查看/操作屏幕时的确认弹窗：由用户选择权限档（仅查看 / 可操作）、画面流采样方式
 * 与权限生效范围（本轮对话 / 对话页面 / 本工作区）。只有点击确认按钮后才生效。
 *
 * 确认前不会抓帧、开启输入法、启动采样或发通知；拒绝或关闭弹窗不会授予任何新权限，
 * 已有「仅查看」权限在拒绝升级时保留。本轮采样图像在回答结束后自动删除。
 */
@Composable
internal fun ScreenAccessDialog(
    request: ScreenAccessRequest,
    onDecision: (allow: Boolean, mode: ScreenAccessMode, streamMode: ScreenStreamMode, scope: ScreenGrantScope) -> Unit,
) {
    val t = LocalTokens.current
    var selectedMode by remember(request.id) {
        mutableStateOf(
            if (request.requiredMode == ScreenAccessMode.CONTROL) ScreenAccessMode.CONTROL else ScreenAccessMode.VIEW,
        )
    }
    var selectedStream by remember(request.id) { mutableStateOf(request.defaultStreamMode) }
    var selectedScope by remember(request.id) { mutableStateOf(request.defaultScope) }

    Dialog(
        onDismissRequest = { onDecision(false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND, selectedScope) },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(horizontal = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            WizardCard(modifier = Modifier.fillMaxWidth(), elevated = true) {
                Column(modifier = Modifier.padding(WizardSpace.md)) {
                    Text(text = request.title, style = WizardType.headline, color = t.textPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "模型请求执行「${request.action}」。请选择屏幕权限、画面流采样方式与权限生效范围；只有点击下方确认按钮后才会生效。",
                        style = WizardType.caption,
                        color = t.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 430.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (request.upgradeOnly) {
                            Text(
                                text = "当前已有「仅查看」权限（生效范围：${request.currentScope?.label ?: "本轮对话"}）；执行该动作需要升级为「可操作」。若选择仅查看，本次动作不会执行。",
                                style = WizardType.footnote,
                                color = t.textSecondary,
                            )
                        }
                        Text("屏幕权限", style = WizardType.caption, color = t.textTertiary)
                        SelectionCard(
                            title = "仅查看",
                            description = "获取屏幕画面流与 UI 树，不能点击、滑动或输入文字。",
                            chosen = selectedMode == ScreenAccessMode.VIEW,
                            onClick = { selectedMode = ScreenAccessMode.VIEW },
                        )
                        SelectionCard(
                            title = "允许操作",
                            description = "在仅查看基础上，允许点击、滑动、长按、按键与输入文本。",
                            chosen = selectedMode == ScreenAccessMode.CONTROL,
                            onClick = { selectedMode = ScreenAccessMode.CONTROL },
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text("权限生效范围", style = WizardType.caption, color = t.textTertiary)
                        ScreenGrantScope.entries.forEach { scope ->
                            SelectionCard(
                                title = scope.label + if (scope == request.defaultScope) "（当前默认）" else "",
                                description = scope.summary,
                                chosen = selectedScope == scope,
                                onClick = { selectedScope = scope },
                            )
                        }
                        Text(
                            text = "当前选择：${selectedScope.label} · ${selectedScope.summary}",
                            style = WizardType.footnote,
                            color = t.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text("画面流采样方式", style = WizardType.caption, color = t.textTertiary)
                        ScreenStreamMode.entries.forEach { stream ->
                            SelectionCard(
                                title = stream.label,
                                description = stream.summary,
                                chosen = selectedStream == stream,
                                onClick = { selectedStream = stream },
                            )
                        }
                        Text(
                            text = "本轮采样图像在回答结束后自动删除（正常完成、停止、失败或取消都会清理，并暂停后台采样）；每轮结束恢复输入法，下一轮仅在授权仍有效时自动恢复采样。授权仅存内存，可随时在聊天顶部、设备控制页或通知栏手动停止；断开连接、关闭设备控制开关或重启应用后自动失效。退出应用后可在对话悬浮小窗继续查看对话流，需在「权限管理」中允许悬浮显示。",
                            style = WizardType.caption,
                            color = t.textTertiary,
                        )
                    }
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(WizardSpace.xs),
                    ) {
                        WizardButton(
                            text = "拒绝",
                            onClick = { onDecision(false, ScreenAccessMode.NONE, ScreenStreamMode.ON_DEMAND, selectedScope) },
                            modifier = Modifier.weight(1f),
                            style = WizardButtonStyle.Outline,
                        )
                        WizardButton(
                            text = if (selectedMode == ScreenAccessMode.VIEW) "仅允许查看" else "允许操作",
                            onClick = { onDecision(true, selectedMode, selectedStream, selectedScope) },
                            modifier = Modifier.weight(1f),
                            style = WizardButtonStyle.Primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectionCard(
    title: String,
    description: String,
    chosen: Boolean,
    onClick: () -> Unit,
) {
    val t = LocalTokens.current
    val shape = WizardShape.image
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (chosen) t.bgFill else t.bgSurface)
            .border(
                width = if (chosen) 1.5.dp else 1.dp,
                color = if (chosen) t.textPrimary else t.border,
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(WizardShape.pill)
                .background(if (chosen) t.textPrimary else Color.Transparent)
                .border(
                    width = 1.5.dp,
                    color = if (chosen) t.textPrimary else t.borderStrong,
                    shape = WizardShape.pill,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (chosen) {
                Icon(
                    imageVector = WizardIcons.check,
                    contentDescription = null,
                    tint = t.textInverse,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = WizardType.body, color = t.textPrimary)
            if (description.isNotBlank()) {
                Text(
                    text = description,
                    style = WizardType.caption,
                    color = t.textSecondary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/** 聊天页顶部屏幕会话横幅：显示当前权限档与采样方式，并提供一键停止。 */
@Composable
internal fun ScreenAccessBanner(
    state: AdbScreenState,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var overlayGranted by remember { mutableStateOf(ChatOverlayPermission.isGranted(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                overlayGranted = ChatOverlayPermission.isGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val modeLabel = when (state.activeMode) {
        ScreenAccessMode.CONTROL -> "可操作"
        ScreenAccessMode.VIEW -> "仅查看"
        ScreenAccessMode.NONE -> "仅查看"
    }
    val scopeLabel = state.scope.label
    val scopeLifecycle = when (state.scope) {
        ScreenGrantScope.TURN -> "仅本轮对话有效，本轮结束自动撤销授权并清理采样图像"
        ScreenGrantScope.CONVERSATION -> "当前对话页面内跨多轮有效，离开页面后自动撤销"
        ScreenGrantScope.WORKSPACE -> "当前工作区内跨对话页有效，切换工作区/断开连接/关闭设备控制/手动停止/重启后失效"
    }
    WizardCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "屏幕会话${if (!state.turnActive) "已暂停" else "进行中"}：$modeLabel · $scopeLabel · ${state.streamMode.label}",
                    style = WizardType.captionLarge,
                    color = t.textPrimary,
                )
                when {
                    !state.turnActive -> Text(
                        text = if (state.turnCleared) {
                            "已清空本轮采样图像并暂停后台采样，等待下一轮自动恢复（$scopeLifecycle）"
                        } else {
                            "等待下一轮自动恢复采样（$scopeLifecycle）"
                        },
                        style = WizardType.caption,
                        color = t.textTertiary,
                    )
                    state.imeActive -> Text(
                        text = "内置输入法正在输入文本…",
                        style = WizardType.caption,
                        color = t.textTertiary,
                    )
                    !state.lastError.isNullOrBlank() -> Text(
                        text = "最近采样异常：${state.lastError}",
                        style = WizardType.caption,
                        color = t.dangerColor,
                        maxLines = 1,
                    )
                    state.lastFrameAtMs > 0L -> Text(
                        text = "已采样 ${state.frameCount} 帧，回答结束后自动删除本轮采样图像",
                        style = WizardType.caption,
                        color = t.textTertiary,
                    )
                    else -> Text(
                        text = "本轮采样图像在回答结束后自动删除；可随时停止",
                        style = WizardType.caption,
                        color = t.textTertiary,
                    )
                }
                Text(
                    text = scopeLifecycle,
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 2,
                )
                Text(
                    text = if (overlayGranted) {
                        "悬浮小窗已开启，退出应用后自动显示对话流"
                    } else {
                        "开启悬浮小窗，退出应用后继续查看对话流"
                    },
                    style = WizardType.caption,
                    color = if (overlayGranted) t.textTertiary else t.textSecondary,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .then(
                            if (overlayGranted) Modifier else Modifier.clickable {
                                runCatching { context.startActivity(ChatOverlayPermission.requestIntent(context)) }
                            },
                        )
                        .padding(vertical = 2.dp),
                )
            }
            Text(
                text = "停止",
                style = WizardType.bodyStrong,
                color = t.dangerColor,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = onStop)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}