package com.wizard.wmb.ui.overlay

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.core.model.ChatLiveItem
import com.wizard.wmb.core.model.ChatLiveSnapshot
import com.wizard.wmb.core.model.LiveChatPhase
import com.wizard.wmb.core.model.LiveItemKind
import com.wizard.wmb.core.model.RunStatus
import com.wizard.wmb.linux.adb.ScreenAccessMode
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.RunStatusTone
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.progressColor
import com.wizard.wmb.ui.vm.ChatLivePresenter

/** 悬浮窗卡片宽度，Service 与 UI 共用。 */
internal val ChatOverlayCardWidth = 300.dp
internal val ChatOverlayCardMaxHeight = 380.dp
internal val ChatOverlayPillWidth = 68.dp
internal val ChatOverlayPillHeight = 40.dp

private enum class OverlayGlyph { Collapse, Expand, Return, Stop, Close }

@Composable
private fun overlayAccent(snapshot: ChatLiveSnapshot, dimmed: Boolean = false): RunStatusTone {
    val tokens = LocalTokens.current
    val tone = when {
        snapshot.runStatus != null -> tokens.runStatus.tone(snapshot.runStatus)
        snapshot.phase == LiveChatPhase.WaitingUser -> tokens.runStatus.tone(RunStatus.Timeout)
        snapshot.phase == LiveChatPhase.Error -> tokens.runStatus.toolError
        snapshot.phase == LiveChatPhase.Done -> tokens.runStatus.success
        snapshot.phase == LiveChatPhase.Idle -> tokens.runStatus.unknown
        else -> RunStatusTone(tokens.progressColor, tokens.progressColor.copy(alpha = 0.14f))
    }
    return if (dimmed) tone.copy(fg = tone.fg.copy(alpha = 0.55f)) else tone
}

/**
 * 展开态紧凑对话卡片。只读：摘要、当前工具步骤、耗时与四个动作。
 * 颜色全部从当前主题令牌取，运行状态色复用 RunStatusColors 语义。
 */
@Composable
internal fun ChatOverlayCard(
    snapshot: ChatLiveSnapshot,
    screenMode: ScreenAccessMode,
    capturing: Boolean,
    onReturn: () -> Unit,
    onCollapse: () -> Unit,
    onStopScreen: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val accent = overlayAccent(snapshot)
    val shape = RoundedCornerShape(24.dp)
    Surface(
        modifier = modifier.width(ChatOverlayCardWidth).heightIn(max = ChatOverlayCardMaxHeight),
        shape = shape,
        color = t.bgSurface.copy(alpha = 0.97f),
        border = BorderStroke(1.dp, t.border.copy(alpha = 0.65f)),
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            // 标题栏：状态点、会话标题、权限档，右侧折叠与关闭。
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(tone = accent, pulsing = snapshot.generating || snapshot.phase == LiveChatPhase.WaitingUser)
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = snapshot.title.ifBlank { "当前对话" },
                        style = WizardType.captionLarge.copy(fontWeight = FontWeight.SemiBold, color = t.textPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ModePill(screenMode)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = statusLine(snapshot, capturing),
                            style = WizardType.caption.copy(color = t.textSecondary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
                GlyphButton(OverlayGlyph.Collapse, "折叠为胶囊", t.textSecondary, t.bgFill, 28.dp, onCollapse)
                Spacer(Modifier.width(4.dp))
                GlyphButton(OverlayGlyph.Close, "关闭悬浮小窗", t.textSecondary, t.bgFill, 28.dp, onClose)
            }

            if (snapshot.items.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    snapshot.items.forEach { item -> LiveItemRow(item, accent) }
                }
            } else {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "等待对话内容…",
                    style = WizardType.captionLarge.copy(color = t.textTertiary),
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }

            if (snapshot.error != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = snapshot.error,
                    style = WizardType.caption.copy(color = t.runStatus.toolError.fg),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(10.dp))
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(t.divider))
            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OverlayAction(
                    label = "回到应用",
                    glyph = OverlayGlyph.Return,
                    fg = t.textInverse,
                    bg = t.textPrimary,
                    modifier = Modifier.weight(1.35f),
                    onClick = onReturn,
                )
                OverlayAction(
                    label = "折叠",
                    glyph = OverlayGlyph.Collapse,
                    fg = t.textSecondary,
                    bg = t.bgFill,
                    modifier = Modifier.weight(1f),
                    onClick = onCollapse,
                )
                OverlayAction(
                    label = "停止",
                    glyph = OverlayGlyph.Stop,
                    fg = t.runStatus.toolError.fg,
                    bg = t.runStatus.toolError.fill,
                    modifier = Modifier.weight(1f),
                    onClick = onStopScreen,
                    contentDescription = "停止屏幕会话",
                )
                OverlayAction(
                    label = "关闭",
                    glyph = OverlayGlyph.Close,
                    fg = t.textSecondary,
                    bg = t.bgFill,
                    modifier = Modifier.weight(1f),
                    onClick = onClose,
                )
            }
        }
    }
}

@Composable
private fun StatusDot(tone: RunStatusTone, pulsing: Boolean, size: Dp = 10.dp) {
    val transition = rememberInfiniteTransition(label = "overlay-status")
    val pulse by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(760), RepeatMode.Reverse),
        label = "overlay-status-pulse",
    )
    Box(
        modifier = Modifier
            .size(size + 6.dp)
            .clip(CircleShape)
            .background(tone.fill),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(if (pulsing) tone.fg.copy(alpha = pulse) else tone.fg),
        )
    }
}

@Composable
private fun ModePill(mode: ScreenAccessMode) {
    val t = LocalTokens.current
    val control = mode == ScreenAccessMode.CONTROL
    val fg = if (control) t.runStatus.timeout.fg else t.textSecondary
    val bg = if (control) t.runStatus.timeout.fill else t.bgFill
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = if (control) "可操作" else "仅查看",
            style = WizardType.caption.copy(fontWeight = FontWeight.Medium, color = fg).copy(fontSize = 10.sp),
            maxLines = 1,
        )
    }
}

@Composable
private fun LiveItemRow(item: ChatLiveItem, accent: RunStatusTone) {
    val t = LocalTokens.current
    val who = when (item.kind) {
        LiveItemKind.User -> "你"
        LiveItemKind.Assistant -> "助手"
        LiveItemKind.Thinking -> "思考"
        LiveItemKind.Tool -> "工具"
    }
    val bodyColor = when (item.kind) {
        LiveItemKind.User -> t.textPrimary
        LiveItemKind.Assistant -> t.textPrimary
        LiveItemKind.Thinking -> t.textSecondary
        LiveItemKind.Tool -> t.textSecondary
    }
    val labelColor = when (item.kind) {
        LiveItemKind.User -> t.textTertiary
        LiveItemKind.Thinking -> t.runStatus.timeout.fg
        LiveItemKind.Tool -> t.textTertiary
        else -> accent.fg
    }
    val maxLines = when (item.kind) {
        LiveItemKind.User -> 2
        LiveItemKind.Tool -> 1
        else -> 3
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = who,
            style = WizardType.caption.copy(fontWeight = FontWeight.Medium, color = labelColor).copy(fontSize = 10.sp),
            modifier = Modifier.width(26.dp).padding(top = 1.dp),
            maxLines = 1,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = item.text,
            style = WizardType.captionLarge.copy(
                color = bodyColor,
                fontStyle = if (item.kind == LiveItemKind.Thinking) FontStyle.Italic else FontStyle.Normal,
            ),
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (item.streaming) {
            Spacer(Modifier.width(4.dp))
            val transition = rememberInfiniteTransition(label = "overlay-caret")
            val alpha by transition.animateFloat(
                initialValue = 0.2f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(520), RepeatMode.Reverse),
                label = "overlay-caret-alpha",
            )
            Box(
                modifier = Modifier
                    .padding(top = 3.dp)
                    .width(2.dp)
                    .height(12.dp)
                    .background(accent.fg.copy(alpha = alpha)),
            )
        }
    }
}

@Composable
private fun OverlayAction(
    label: String,
    glyph: OverlayGlyph,
    fg: Color,
    bg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    contentDescription: String? = null,
) {
    Row(
        modifier = modifier
            .height(38.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(onClick = onClick)
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Glyph(glyph = glyph, tint = fg, size = 13.dp)
        Spacer(Modifier.width(3.dp))
        Text(
            text = label,
            style = WizardType.caption.copy(fontWeight = FontWeight.Medium, color = fg).copy(fontSize = 11.sp),
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
    }
}

@Composable
private fun GlyphButton(
    glyph: OverlayGlyph,
    description: String,
    tint: Color,
    bg: Color,
    size: Dp,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(bg)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Glyph(glyph = glyph, tint = tint, size = 13.dp)
    }
}

@Composable
private fun Glyph(glyph: OverlayGlyph, tint: Color, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = 1.6.dp.toPx()
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(tint, Offset(w * x1, h * y1), Offset(w * x2, h * y2), strokeWidth = stroke, cap = StrokeCap.Round)
        }
        when (glyph) {
            OverlayGlyph.Collapse -> {
                line(0.22f, 0.74f, 0.78f, 0.74f)
                line(0.36f, 0.42f, 0.64f, 0.42f)
            }
            OverlayGlyph.Expand -> {
                line(0.22f, 0.50f, 0.78f, 0.50f)
            }
            OverlayGlyph.Return -> {
                line(0.68f, 0.5f, 0.26f, 0.5f)
                line(0.26f, 0.5f, 0.48f, 0.28f)
                line(0.26f, 0.5f, 0.48f, 0.72f)
            }
            OverlayGlyph.Stop -> {
                drawRect(
                    color = tint,
                    topLeft = Offset(w * 0.28f, h * 0.28f),
                    size = androidx.compose.ui.geometry.Size(w * 0.44f, h * 0.44f),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke),
                )
            }
            OverlayGlyph.Close -> {
                line(0.28f, 0.28f, 0.72f, 0.72f)
                line(0.72f, 0.28f, 0.28f, 0.72f)
            }
        }
    }
}

/** 折叠态贴边胶囊：状态点 + 两字阶段。 */
@Composable
internal fun ChatOverlayPill(
    snapshot: ChatLiveSnapshot,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val accent = overlayAccent(snapshot)
    val short = when (snapshot.phase) {
        LiveChatPhase.Idle -> "待命"
        LiveChatPhase.Thinking -> "思考"
        LiveChatPhase.Streaming -> "输出"
        LiveChatPhase.Tool -> "执行"
        LiveChatPhase.WaitingUser -> "等待"
        LiveChatPhase.Done -> "完成"
        LiveChatPhase.Error -> "出错"
    }
    Surface(
        modifier = modifier
            .widthIn(min = ChatOverlayPillWidth)
            .height(ChatOverlayPillHeight)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = "Wizard 对话小窗，${snapshot.phase.label}，点击展开" },
        shape = CircleShape,
        color = t.bgSurface.copy(alpha = 0.97f),
        border = BorderStroke(1.dp, t.border.copy(alpha = 0.65f)),
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            StatusDot(
                tone = accent,
                pulsing = snapshot.generating || snapshot.phase == LiveChatPhase.WaitingUser,
                size = 8.dp,
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = short,
                style = WizardType.caption.copy(fontWeight = FontWeight.SemiBold, color = accent.fg).copy(fontSize = 11.sp),
                maxLines = 1,
            )
        }
    }
}

private fun statusLine(snapshot: ChatLiveSnapshot, capturing: Boolean): String = buildString {
    append(snapshot.phase.label)
    val duration = ChatLivePresenter.formatDuration(snapshot.elapsedMs)
    if (duration.isNotEmpty()) {
        append(" · ").append(duration)
    }
    val tool = snapshot.toolSummary
    if (!tool.isNullOrBlank() && tool != snapshot.phase.label) {
        append(" · ").append(tool)
    }
    if (capturing) append(" · 正在看屏")
}
