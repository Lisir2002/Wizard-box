package com.wizard.wmb.ui.chat

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wizard.wmb.core.agent.TodoList
import com.wizard.wmb.core.agent.TodoResolver
import com.wizard.wmb.core.agent.TodoState
import com.wizard.wmb.core.model.ChatApproval
import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpKind
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatReplyKind
import com.wizard.wmb.core.model.ChatThinking
import com.wizard.wmb.core.model.RunStatus
import com.wizard.wmb.core.model.ReplyActionsPolicy
import com.wizard.wmb.core.model.ReplyPlainText
import com.wizard.wmb.core.web.WebAccountState
import com.wizard.wmb.core.web.WebLoginCard
import com.wizard.wmb.core.web.WebLoginGate
import com.wizard.wmb.ui.components.LiveElapsedText
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.formatElapsed
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.math.MathArtifactCards
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.progressColor
import com.wizard.wmb.ui.theme.warningColor
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * 助手一轮回答的「静默画布」时间线。
 *
 * 最终回复直接铺在页面上，不加卡片、不占轨道；执行过程收成一行注脚，
 * 展开后是一条轻量轨迹：细竖线串起思考、中间回复与操作行。
 * 手动开合状态记在 [toggles] 里，手动展开过的组不会被自动折叠收掉。
 */
@Composable
internal fun AssistantTimeline(
    message: ChatMessage,
    streaming: Boolean,
    toggles: SnapshotStateMap<String, Boolean>,
    onDecision: (Boolean, Boolean) -> Unit = { _, _ -> },
    onOpenOp: (String, ChatOp) -> Unit = { _, _ -> },
    onOpenArtifact: (String) -> Unit = {},
    onOpenThinking: (ChatThinking) -> Unit = {},
    accountStates: Map<String, WebAccountState> = emptyMap(),
    onOpenWebLogin: (String) -> Unit = {},
    onContinueAfterLogin: (WebLoginCard) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val blocks = message.blocks
    val lastSegment = blocks.lastOrNull() as? ChatBlock.Segment
    val finalSegment = lastSegment?.takeIf { it.reply == null || it.reply.kind == ChatReplyKind.Final }
    val processBlocks = if (finalSegment != null) blocks.dropLast(1) else blocks
    val artifacts = remember(message.id, message.blocks) {
        blocks.filterIsInstance<ChatBlock.Operations>()
            .flatMap { it.items }
            .filter { it.artifact.isNotBlank() && it.state != ChatOpState.Failed }
            .map { it.artifact }
            .distinct()
    }
    // 登录引导卡片与数学/图表产物分开渲染：前者由登录态驱动按钮与标题，后者交给 MathArtifactCards
    val loginCards = remember(artifacts) { artifacts.mapNotNull { WebLoginGate.parseArtifact(it) } }
    val mathArtifacts = remember(artifacts) {
        artifacts.filter { WebLoginGate.parseArtifact(it) == null }
    }
    val numbering = remember(message.id, message.blocks) {
        val map = mutableMapOf<String, Int>()
        var count = 0
        message.blocks.forEach { block ->
            if (block is ChatBlock.Segment && block.reply?.kind == ChatReplyKind.Intermediate) {
                count++
                map[block.id] = count
            }
        }
        map
    }

    Column(modifier = modifier.fillMaxWidth()) {
        if (processBlocks.isNotEmpty()) {
            val waiting = remember(processBlocks) {
                processBlocks.any { block ->
                    block is ChatBlock.Operations && block.items.any { it.approval == ChatApproval.Pending }
                }
            }
            ProcessStrip(
                blocks = processBlocks,
                processMs = message.processMs,
                processStartedAtMs = message.processStartedAtMs,
                numbering = numbering,
                defaultExpanded = finalSegment?.reply == null,
                toggles = toggles,
                onDecision = onDecision,
                onOpenOp = onOpenOp,
                onOpenThinking = onOpenThinking,
            )
            if (finalSegment != null) {
                Spacer(modifier = Modifier.height(16.dp))
            } else if (message.stopped && !waiting) {
                Text(
                    text = "已停止生成",
                    style = WizardType.caption,
                    color = LocalTokens.current.textTertiary,
                    modifier = Modifier.padding(start = 2.dp, top = 8.dp),
                )
            }
        }
        if (finalSegment != null) {
            FinalSegment(
                segment = finalSegment,
                streaming = streaming,
                stopped = message.stopped,
                toggles = toggles,
                onOpenThinking = onOpenThinking,
            )
        }
        if (artifacts.isNotEmpty()) {
            if (finalSegment != null) Spacer(modifier = Modifier.height(14.dp))
            else if (processBlocks.isNotEmpty()) Spacer(modifier = Modifier.height(10.dp))
            if (loginCards.isNotEmpty()) {
                LoginRequiredCards(
                    cards = loginCards,
                    accountStates = accountStates,
                    onOpenLogin = onOpenWebLogin,
                    onContinue = onContinueAfterLogin,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (mathArtifacts.isNotEmpty()) Spacer(modifier = Modifier.height(8.dp))
            }
            if (mathArtifacts.isNotEmpty()) {
                MathArtifactCards(
                    artifacts = mathArtifacts,
                    onOpen = onOpenArtifact,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** 过程概况：步数、失败数、正在执行的操作与位置，用于一行摘要和活动态标题 */
private data class ProcessDigest(
    val stepCount: Int,
    val doneCount: Int,
    val failedCount: Int,
    val activeOp: ChatOp?,
    val activeIndex: Int,
    val waiting: Boolean,
    /** 无活动/等待时，整组步骤的折叠摘要状态；纯思考/回复的 fallback 不影响 */
    val terminalStatus: RunStatus?,
)

private fun processDigest(blocks: List<ChatBlock>): ProcessDigest {
    val ops = blocks.filterIsInstance<ChatBlock.Operations>().flatMap { it.items }
    val waiting = ops.any { it.approval == ChatApproval.Pending }
    val activeOp = ops.firstOrNull { it.approval == ChatApproval.Pending }
        ?: ops.firstOrNull { it.state == ChatOpState.Running }
        ?: ops.firstOrNull { it.state == ChatOpState.Generating }
    val activeIndex = if (activeOp == null) 0 else ops.indexOf(activeOp) + 1
    val doneCount = ops.count { it.state == ChatOpState.Done }
    val failedCount = ops.count { it.state == ChatOpState.Failed }
    val fallbackSteps = blocks.sumOf { block ->
        if (block is ChatBlock.Segment) {
            (if (block.thinking != null) 1 else 0) + (if (block.reply != null) 1 else 0)
        } else {
            0
        }
    }
    return ProcessDigest(
        stepCount = if (ops.isNotEmpty()) ops.size else fallbackSteps,
        doneCount = if (ops.isNotEmpty()) doneCount else fallbackSteps,
        failedCount = failedCount,
        activeOp = activeOp,
        activeIndex = activeIndex,
        waiting = waiting,
        terminalStatus = if (ops.isNotEmpty() && activeOp == null && !waiting) dominantRunStatus(ops) else null,
    )
}

/**
 * 外层「执行过程」：收起时是一行注脚，展开后是轻量轨迹。
 * 等待用户确认时强制展开，不把确认入口折叠隐藏。
 */
@Composable
private fun ProcessStrip(
    blocks: List<ChatBlock>,
    processMs: Long,
    processStartedAtMs: Long,
    numbering: Map<String, Int>,
    defaultExpanded: Boolean,
    toggles: SnapshotStateMap<String, Boolean>,
    onDecision: (Boolean, Boolean) -> Unit,
    onOpenOp: (String, ChatOp) -> Unit,
    onOpenThinking: (ChatThinking) -> Unit,
) {
    val t = LocalTokens.current
    val key = "process_" + blockId(blocks.first())
    val digest = remember(blocks) { processDigest(blocks) }
    val expanded = digest.waiting || (toggles[key] ?: defaultExpanded)
    val activeLabel = digest.activeOp?.let { op ->
        when {
            op.approval == ChatApproval.Pending -> "等待确认"
            op.state == ChatOpState.Generating -> opGeneratingLabel(op)
            else -> opRunningLabel(op)
        }
    }
    val active = activeLabel != null
    val title: String
    val meta: String
    if (active) {
        title = if (digest.stepCount > 0 && digest.activeIndex > 0) {
            activeLabel + " · 第 " + digest.activeIndex + " / " + digest.stepCount + " 步"
        } else {
            activeLabel.orEmpty()
        }
        meta = if (processMs > 0L) formatElapsed(processMs) else ""
    } else if (expanded) {
        title = "执行过程"
        meta = if (processMs > 0L) formatElapsed(processMs) else ""
    } else {
        title = if (digest.failedCount > 0) {
            "已完成 " + digest.doneCount + " 步 · " + digest.failedCount + " 项失败"
        } else {
            "已完成 " + digest.stepCount + " 步"
        }
        meta = if (processMs > 0L) "· " + formatElapsed(processMs) else ""
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "processChevron",
    )
    val shape = RoundedCornerShape(20.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(t.bgSurface)
            .border(1.dp, t.border.copy(alpha = 0.42f), shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = !digest.waiting,
                ) { toggles[key] = !expanded }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                digest.waiting -> Icon(
                    imageVector = WizardIcons.warning,
                    contentDescription = null,
                    tint = t.warningColor,
                    modifier = Modifier.size(16.dp),
                )

                active -> LiveDot(color = t.progressColor)

                else -> {
                    val status = digest.terminalStatus
                    val tone = status?.let { t.runStatus.tone(it) }
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(tone?.fill ?: t.bgFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (status != null) runStatusIcon(status) else WizardIcons.spark,
                            contentDescription = null,
                            tint = tone?.fg ?: t.textSecondary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.width(9.dp))
            Text(
                text = title,
                style = WizardType.captionLarge.copy(fontWeight = FontWeight.Medium),
                color = t.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (active && processStartedAtMs > 0L) {
                Spacer(modifier = Modifier.width(5.dp))
                LiveElapsedText(
                    startedAtMs = processStartedAtMs,
                    finishedDurationMs = processMs,
                    active = true,
                    style = WizardType.captionLarge,
                    color = t.textSecondary,
                )
            } else if (meta.isNotBlank()) {
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = meta,
                    style = WizardType.captionLarge,
                    color = t.textSecondary,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Icon(
                imageVector = WizardIcons.chevronRight,
                contentDescription = if (expanded) "收起执行过程" else "展开执行过程",
                tint = t.textTertiary,
                modifier = Modifier
                    .size(16.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(tween(180)) + expandVertically(tween(220)),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(180)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            val x = 7.5.dp.toPx()
                            drawLine(
                                color = t.border.copy(alpha = 0.7f),
                                start = Offset(x, 13.dp.toPx()),
                                end = Offset(x, (size.height - 12.dp.toPx()).coerceAtLeast(13.dp.toPx())),
                                strokeWidth = 1.5.dp.toPx(),
                            )
                        },
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        blocks.forEachIndexed { index, block ->
                            val isLastBlock = index == blocks.lastIndex
                            when (block) {
                                is ChatBlock.Segment -> {
                                    val thinking = block.thinking
                                    val hasThinking = thinking != null && thinking.text.isNotBlank()
                                    val reply = block.reply
                                    val hasReply = reply != null && reply.text.isNotEmpty()
                                    if (hasThinking) {
                                        TraceRow(
                                            icon = WizardIcons.bulb,
                                            showDivider = hasReply || !isLastBlock,
                                        ) {
                                            ThinkingBlock(
                                                stateKey = "think_" + block.id,
                                                thinking = thinking,
                                                streaming = false,
                                                defaultExpanded = true,
                                                toggles = toggles,
                                                onOpenPreview = { onOpenThinking(thinking) },
                                            )
                                        }
                                    }
                                    if (hasReply) {
                                        TraceRow(
                                            icon = WizardIcons.chat,
                                            showDivider = !isLastBlock,
                                        ) {
                                            val label = numbering[block.id]?.let { number -> "中间回复 " + number }
                                            if (label != null) {
                                                Text(
                                                    text = label,
                                                    style = WizardType.caption,
                                                    color = t.textTertiary,
                                                    modifier = Modifier.padding(bottom = 3.dp),
                                                )
                                            }
                                            SelectionContainer {
                                                MarkdownText(
                                                    markdown = reply.text,
                                                    baseStyle = intermediateStyle(),
                                                    color = t.textPrimary.copy(alpha = 0.92f),
                                                )
                                            }
                                        }
                                    }
                                }

                                is ChatBlock.Operations -> {
                                    TraceRow(
                                        icon = WizardIcons.layers,
                                        showDivider = !isLastBlock,
                                    ) {
                                        OpsBlock(
                                            ops = block,
                                            toggles = toggles,
                                            defaultExpanded = true,
                                            onDecision = onDecision,
                                            onOpenOp = onOpenOp,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 32.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            enabled = !digest.waiting,
                        ) { toggles[key] = false },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = WizardIcons.chevronDown,
                        contentDescription = null,
                        tint = t.textTertiary,
                        modifier = Modifier
                            .size(13.dp)
                            .graphicsLayer { rotationZ = 180f },
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "收起执行过程",
                        style = WizardType.caption,
                        color = t.textTertiary,
                    )
                }
            }
        }
    }
}

/** 活动态的小圆点：外圈轻微泛光，内圈缓慢呼吸，提示过程仍在推进 */
@Composable
private fun LiveDot(color: Color) {
    val transition = rememberInfiniteTransition(label = "liveDot")
    val alpha by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(950, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "liveDotAlpha",
    )
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = 0.13f)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = alpha)),
        )
    }
}

/** 轨迹里的一行：左侧 16dp 状态图标，右侧内容；每行底部一条极细分隔线 */
@Composable
private fun TraceRow(
    icon: ImageVector,
    showDivider: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                if (showDivider) {
                    val startX = 24.dp.toPx()
                    drawLine(
                        color = t.border.copy(alpha = 0.42f),
                        start = Offset(startX, size.height - 0.5.dp.toPx()),
                        end = Offset(size.width, size.height - 0.5.dp.toPx()),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            },
    ) {
        Box(
            modifier = Modifier
                .width(16.dp)
                .padding(top = 9.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = t.textTertiary,
                modifier = Modifier.size(15.dp),
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 6.5.dp),
            content = content,
        )
    }
}

/** 中间回复的正文：比最终回答略小一号，颜色稍收，和正式答案拉开主次 */
@Composable
private fun intermediateStyle(): TextStyle {
    val base = WizardType.body
    return base.copy(fontSize = base.fontSize * 0.94f, lineHeight = base.lineHeight * 0.93f)
}

/**
 * 思考块：标题行显示用时或流式转圈，点一下展开 / 收起。
 * 展开后最多显示 7 行，超出可上下滑动：流式输出时自动跟随到底部，
 * 用户上滑打断后 5 秒没有操作就恢复跟随。
 */
internal fun thinkingHeaderTitle(streaming: Boolean, text: String): String =
    if (streaming && text.isBlank()) "等待模型响应" else "思考过程"

@Composable
private fun ThinkingBlock(
    stateKey: String,
    thinking: ChatThinking,
    streaming: Boolean,
    defaultExpanded: Boolean,
    toggles: SnapshotStateMap<String, Boolean>,
    onOpenPreview: (() -> Unit)? = null,
) {
    val t = LocalTokens.current
    val expanded = toggles[stateKey] ?: defaultExpanded
    val waitingFirstToken = streaming && thinking.text.isBlank()
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "thinkingChevron",
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 30.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { toggles[stateKey] = !expanded }
                .padding(vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (waitingFirstToken) WizardIcons.spark else WizardIcons.bulb,
                contentDescription = null,
                tint = t.textTertiary,
                modifier = Modifier.size(15.dp),
            )
            Spacer(modifier = Modifier.width(7.dp))
            Text(
                text = thinkingHeaderTitle(streaming, thinking.text),
                style = WizardType.captionLarge,
                color = t.textSecondary,
            )
            if (streaming) {
                Spacer(modifier = Modifier.width(7.dp))
                CircularProgressIndicator(
                    modifier = Modifier.size(11.dp),
                    strokeWidth = 1.5.dp,
                    color = t.textTertiary,
                )
            }
            val thinkingLive = streaming && thinking.startedAtMs > 0L
            if (thinkingLive) {
                Spacer(modifier = Modifier.width(6.dp))
                LiveElapsedText(
                    startedAtMs = thinking.startedAtMs,
                    finishedDurationMs = thinking.durationMs,
                    active = true,
                    style = WizardType.caption,
                    color = t.textTertiary,
                    prefix = "· 用时 ",
                )
            } else if (thinking.durationMs > 0L) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "· 用时 " + formatElapsed(thinking.durationMs),
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            if (onOpenPreview != null && thinking.text.isNotBlank() && !streaming) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onOpenPreview,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = WizardIcons.expand,
                        contentDescription = "放大查看思考过程",
                        tint = t.textTertiary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            Icon(
                imageVector = WizardIcons.chevronRight,
                contentDescription = if (expanded) "收起思考" else "展开思考",
                tint = t.textTertiary,
                modifier = Modifier
                    .size(14.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
        }
        if (expanded) {
            if (thinking.text.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                ThinkingContent(text = thinking.text, streaming = streaming)
            } else if (streaming) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = if (waitingFirstToken) "正在等待模型响应…" else "正在思考…",
                    style = thinkingTextStyle(),
                    color = thinkingTextColor(),
                    modifier = Modifier.padding(start = 11.dp),
                )
            }
        }
    }
}

/** 思考文字的排版：比正文小两号，颜色取次要色再淡一点，和正式回复区分开 */
@Composable
private fun thinkingTextStyle(): TextStyle {
    val base = WizardType.body
    return base.copy(fontSize = base.fontSize * 0.84f, lineHeight = base.lineHeight * 0.86f)
}

/** 思考文字的颜色：介于次要文字与辅助文字之间，读起来不抢正文 */
@Composable
private fun thinkingTextColor(): Color =
    lerp(LocalTokens.current.textSecondary, LocalTokens.current.textTertiary, 0.62f)

/** 思考正文：左侧一条细引用线，高度最多 7 行，可滚动；流式时自动跟随底部 */
@Composable
private fun ThinkingContent(text: String, streaming: Boolean) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    val style = thinkingTextStyle()
    val maxHeight = with(density) { style.lineHeight.toDp() } * 7
    val scroll = rememberScrollState()
    var follow by remember { mutableStateOf(streaming) }
    val lastTouch = remember { longArrayOf(0L) }

    LaunchedEffect(streaming) {
        if (streaming) follow = true
    }
    LaunchedEffect(follow) {
        if (follow) {
            snapshotFlow { scroll.maxValue }.collect { max ->
                scroll.scrollTo(max)
            }
        }
    }
    LaunchedEffect(streaming) {
        if (!streaming) return@LaunchedEffect
        while (isActive) {
            delay(250L)
            if (!follow && SystemClock.uptimeMillis() - lastTouch[0] >= 5_000L) {
                follow = true
            }
        }
    }

    val observeTouch = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press || event.type == PointerEventType.Move) {
                    follow = false
                    lastTouch[0] = SystemClock.uptimeMillis()
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawRect(
                    color = t.border,
                    topLeft = Offset.Zero,
                    size = Size(2.dp.toPx(), size.height),
                )
            }
            .padding(start = 11.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .then(observeTouch)
                .verticalScroll(scroll),
        ) {
            MarkdownText(
                markdown = if (streaming) text + "▎" else text,
                baseStyle = style,
                color = thinkingTextColor(),
                compact = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 操作子组：中间回复之间的工具 / 技能 / 插件调用，展开成轻量列表，点某一行看详情 */
@Composable
private fun OpsBlock(
    ops: ChatBlock.Operations,
    toggles: SnapshotStateMap<String, Boolean>,
    defaultExpanded: Boolean,
    onDecision: (Boolean, Boolean) -> Unit,
    onOpenOp: (String, ChatOp) -> Unit,
) {
    val t = LocalTokens.current
    val waiting = ops.items.any { it.approval == ChatApproval.Pending }
    val running = ops.items.any { it.state == ChatOpState.Running }
    val generating = ops.items.any { it.state == ChatOpState.Generating }
    val active = running || generating
    val key = "ops_" + ops.id
    val expanded = if (waiting) true else toggles[key] ?: (active || defaultExpanded)
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "opsChevron",
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 28.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = !waiting,
                ) { toggles[key] = !expanded }
                .padding(vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val blockStatus = remember(ops.items) {
                if (waiting || active) null else dominantRunStatus(ops.items)
            }
            if (blockStatus != null && blockStatus != RunStatus.Success) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(t.runStatus.tone(blockStatus).fg),
                )
                Spacer(modifier = Modifier.width(5.dp))
            }
            Text(
                text = when {
                    waiting -> "操作 · 等待确认"
                    running || generating -> "操作 · 执行中"
                    else -> "操作 · " + ops.items.size + " 项"
                },
                style = WizardType.caption,
                color = t.textTertiary,
            )
            if (active) {
                Spacer(modifier = Modifier.width(5.dp))
                LiveElapsedText(
                    startedAtMs = ops.startedAtMs,
                    finishedDurationMs = ops.durationMs,
                    active = true,
                    style = WizardType.caption,
                    color = t.textTertiary,
                    prefix = "· 用时 ",
                )
            } else if (ops.durationMs > 0L) {
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "· 用时 " + formatElapsed(ops.durationMs),
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Icon(
                imageVector = WizardIcons.chevronRight,
                contentDescription = if (expanded) "收起操作" else "展开操作",
                tint = t.textTertiary,
                modifier = Modifier
                    .size(13.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
        }
        if (expanded && ops.items.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ops.items.forEach { item ->
                    OpRow(item = item, onDecision = onDecision, onOpenOp = { clicked -> onOpenOp(ops.id, clicked) })
                }
            }
        }
    }
}

@Composable
private fun OpRow(
    item: ChatOp,
    onDecision: (Boolean, Boolean) -> Unit,
    onOpenOp: (ChatOp) -> Unit,
) {
    val t = LocalTokens.current
    val todoState = remember(item.name, item.state, item.args, item.output) {
        if (item.name == TodoResolver.TODO_TOOL_NAME) TodoResolver.stateForOp(item) else null
    }
    val todoProgress = remember(todoState) { todoState?.let { TodoList.progress(it.items) } }
    val active = item.state == ChatOpState.Running || item.state == ChatOpState.Generating
    val waiting = item.approval == ChatApproval.Pending
    val failed = item.state == ChatOpState.Failed
    val visualStatus = item.visualRunStatus()
    val tone = t.runStatus.tone(visualStatus)
    val tintedFailure = failed && visualStatus != RunStatus.Unknown && visualStatus != RunStatus.Cancelled
    val shape = RoundedCornerShape(12.dp)
    val background = when {
        active -> t.status.progressFill
        waiting -> t.status.warningFill
        tintedFailure -> tone.fill
        failed -> t.bgFill
        else -> Color.Transparent
    }
    val displayName = if (todoState != null) "任务清单" else item.name.ifBlank { item.kind.label }
    val railColor = when {
        failed && tintedFailure -> tone.fg.copy(alpha = 0.85f)
        failed -> t.textTertiary.copy(alpha = 0.30f)
        else -> Color.Transparent
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(background)
            .drawBehind {
                if (failed) {
                    val railWidth = 2.dp.toPx()
                    val inset = 5.dp.toPx()
                    drawRoundRect(
                        color = railColor,
                        topLeft = Offset(1.5.dp.toPx(), inset),
                        size = Size(railWidth, (size.height - inset * 2).coerceAtLeast(4.dp.toPx())),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.dp.toPx()),
                    )
                }
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onOpenOp(item) }
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = iconFor(item.kind),
                contentDescription = null,
                tint = when {
                    active -> t.progressColor
                    failed -> tone.fg
                    waiting -> t.warningColor
                    else -> t.textTertiary
                },
                modifier = Modifier.size(15.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = displayName,
                style = WizardType.captionLarge,
                color = if (active || waiting) t.textPrimary else t.textPrimary.copy(alpha = 0.88f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val meta = buildString {
                append(item.kind.label)
                if (item.durationMs > 0L) {
                    append(" · ")
                    append(formatElapsed(item.durationMs))
                }
            }
            if (!active && !waiting) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = meta,
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            when {
                waiting -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = WizardIcons.warning,
                        contentDescription = null,
                        tint = t.warningColor,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text("等待确认", style = WizardType.caption, color = t.warningColor)
                }

                active -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (item.state == ChatOpState.Generating) "准备中" else "执行中",
                        style = WizardType.caption,
                        color = t.progressColor,
                        maxLines = 1,
                    )
                    if (item.startedAtMs > 0L || item.durationMs > 0L) {
                        Spacer(modifier = Modifier.width(4.dp))
                        LiveElapsedText(
                            startedAtMs = item.startedAtMs,
                            finishedDurationMs = item.durationMs,
                            active = true,
                            style = WizardType.caption,
                            color = t.progressColor,
                            prefix = "· ",
                        )
                    }
                }

                else -> {
                    val todoSettled = todoProgress == null || todoProgress.allDone || todoProgress.allCancelled
                    if (todoProgress != null && !todoSettled) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = WizardIcons.layers,
                                contentDescription = null,
                                tint = t.textTertiary,
                                modifier = Modifier.size(12.dp),
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = todoProgress.completed.toString() + "/" + todoProgress.total,
                                style = WizardType.caption,
                                color = t.textTertiary,
                            )
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = runStatusIcon(visualStatus),
                                contentDescription = null,
                                tint = tone.fg,
                                modifier = Modifier.size(12.dp),
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = runStatusLabel(visualStatus),
                                style = WizardType.caption,
                                color = tone.fg,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        if (active) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = opStatusText(item),
                style = WizardType.caption,
                color = t.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 23.dp),
            )
            val percent = item.progressPercent
            if (percent != null) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { (percent.coerceIn(0, 100)) / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 23.dp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = t.progressColor,
                    trackColor = t.divider,
                )
            }
            if (item.progress.isNotBlank()) {
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = item.progress,
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 23.dp),
                )
            }
        } else {
            val detailText = if (todoState != null) todoInlineSummary(todoState) else item.detail
            if (detailText.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = detailText,
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 23.dp),
                )
            }
            if (todoState != null && todoProgress != null && todoState.items.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { todoProgress.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 23.dp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = t.progressColor,
                    trackColor = t.divider,
                )
            }
            if (failed) {
                val output = cleanTerminalText(item.output)
                if (output.isNotBlank()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = output,
                        style = WizardType.caption,
                        color = t.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 23.dp),
                    )
                }
            }
        }
        if (waiting) {
            Spacer(modifier = Modifier.height(8.dp))
            ApprovalPanel(item = item, onDecision = onDecision)
        }
    }
}

/**
 * 工具调用确认卡片。
 *
 * 上部说明这次调用需要确认，中间用一行勾选项决定本次会话是否记住，
 * 底部并排放拒绝与允许两个按钮；确认后卡片随调用状态一起消失。
 */
@Composable
private fun ApprovalPanel(
    item: ChatOp,
    onDecision: (Boolean, Boolean) -> Unit,
) {
    val t = LocalTokens.current
    var trust by remember(item.id) { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(t.bgRaised)
            .border(1.dp, t.warningColor.copy(alpha = 0.38f), shape)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(t.bgFill),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WizardIcons.warning,
                    contentDescription = null,
                    tint = t.warningColor,
                    modifier = Modifier.size(15.dp),
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "需要你确认",
                    style = WizardType.captionLarge.copy(fontWeight = FontWeight.Medium),
                    color = t.textPrimary,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "允许后才会执行这次调用，拒绝会告知模型",
                    style = WizardType.caption,
                    color = t.textSecondary,
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { trust = !trust }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val boxShape = RoundedCornerShape(5.dp)
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(boxShape)
                    .background(if (trust) t.textPrimary else Color.Transparent)
                    .then(
                        if (trust) {
                            Modifier
                        } else {
                            Modifier.border(1.5.dp, t.borderStrong, boxShape)
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (trust) {
                    Icon(
                        imageVector = WizardIcons.check,
                        contentDescription = null,
                        tint = t.textInverse,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "本次会话内不再询问此工具",
                    style = WizardType.caption,
                    color = if (trust) t.textPrimary else t.textSecondary,
                )
                Spacer(modifier = Modifier.height(1.dp))
                Text(
                    text = "只对 " + item.name + " 生效，离开对话页后失效",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WizardButton(
                text = "拒绝",
                onClick = { onDecision(false, false) },
                style = WizardButtonStyle.Outline,
                modifier = Modifier.weight(1f),
            )
            WizardButton(
                text = "允许",
                onClick = { onDecision(true, trust) },
                style = WizardButtonStyle.Primary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 最终成对单元：思考折叠成一行紧贴在正式回复上方，正文直接铺在画布上 */
@Composable
private fun FinalSegment(
    segment: ChatBlock.Segment,
    streaming: Boolean,
    stopped: Boolean,
    toggles: SnapshotStateMap<String, Boolean>,
    onOpenThinking: (ChatThinking) -> Unit,
) {
    val t = LocalTokens.current
    val thinking = segment.thinking
    val thinkStreaming = streaming && segment.reply == null
    val hasReply = segment.reply != null
    val replyText = segment.reply?.text.orEmpty()

    // 思考结束（正文开始输出）与生成完成时都自动收起一次思考过程：
    // 之前手动展开过也收回，想看再点开，不把一个摊开的思考块留在正式回复上面
    var hadReply by remember { mutableStateOf(hasReply) }
    var wasStreaming by remember { mutableStateOf(streaming) }
    LaunchedEffect(hasReply, streaming) {
        val replyStarted = hasReply && !hadReply
        val finished = wasStreaming && !streaming && hasReply
        if (replyStarted || finished) {
            toggles["think_" + segment.id] = false
        }
        hadReply = hasReply
        wasStreaming = streaming
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (thinking != null && (thinking.text.isNotBlank() || thinkStreaming)) {
            ThinkingBlock(
                stateKey = "think_" + segment.id,
                thinking = thinking,
                streaming = thinkStreaming,
                defaultExpanded = thinkStreaming || (stopped && segment.reply == null),
                toggles = toggles,
                onOpenPreview = { onOpenThinking(thinking) },
            )
        }
        if (replyText.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            SelectionContainer {
                MarkdownText(
                    markdown = if (streaming) replyText + "▎" else replyText,
                    modifier = Modifier.fillMaxWidth(),
                    baseStyle = WizardType.body,
                    color = t.textPrimary,
                )
            }
        }
        val hasFinal = segment.reply?.kind == ChatReplyKind.Final
        val showActions = ReplyActionsPolicy.shouldShow(replyText, streaming, stopped, hasFinal)
        if (showActions) {
            Spacer(modifier = Modifier.height(10.dp))
            ReplyActionBar(plainText = remember(replyText) { ReplyPlainText.extract(replyText) })
        }
        if (stopped) {
            Spacer(modifier = Modifier.height(if (replyText.isNotEmpty()) 6.dp else 4.dp))
            Text(text = "已停止生成", style = WizardType.caption, color = t.textTertiary)
        }
    }
}

private fun iconFor(kind: ChatOpKind): ImageVector = when (kind) {
    ChatOpKind.Tool -> WizardIcons.wrench
    ChatOpKind.Skill -> WizardIcons.spark
    ChatOpKind.Plugin -> WizardIcons.plug
}

private fun blockId(block: ChatBlock): String = when (block) {
    is ChatBlock.Segment -> block.id
    is ChatBlock.Operations -> block.id
}

/** 操作子组摘要：项数与用时，例如「工具 2 · 技能 1 · 用时 6 秒」 */
/** 工具参数仍在生成时的状态文案，按操作类型给出更具体的反馈 */
internal fun opGeneratingLabel(op: ChatOp): String = when (op.name) {
    "code_execute" -> "正在生成脚本"
    "code_search" -> "正在检索工具"
    "code_describe" -> "正在查看工具说明"
    "write_file" -> "正在生成文件"
    "edit_file" -> "正在生成修改"
    "read_file" -> "准备读取"
    "shell" -> "正在生成命令"
    "apk_tool" -> "准备安装"
    "todo" -> "正在生成任务清单"
    "scratch" -> "正在生成临时目录操作"
    "task_memory" -> "正在生成临时记忆"
    "memory_search" -> "正在生成检索参数"
    "memory_save" -> "正在生成记忆内容"
    "memory_review" -> "正在整理记忆"
    "memory_schema" -> "正在读取表结构"
    "attachment_list" -> "正在准备附件清单"
    "attachment_inspect" -> "正在准备附件查看"
    "attachment_extract" -> "正在准备附件提取"
    "document_extract" -> "正在准备文档读取"
    "video_frames" -> "正在准备视频抽帧"
    "attachment_import" -> "正在准备导入工作区"
    "extract_data" -> "正在准备数据提取"
    else -> "正在生成参数"
}

/** 工具开始执行后的状态文案，写文件、改文件等耗时操作不再只显示笼统的「执行中」 */
internal fun opRunningLabel(op: ChatOp): String = when (op.name) {
    "code_execute" -> "正在执行脚本"
    "code_search" -> "正在检索工具"
    "code_describe" -> "正在查看工具说明"
    "write_file" -> "正在写入"
    "edit_file" -> "正在修改"
    "read_file" -> "正在读取"
    "shell" -> "正在执行"
    "list_tools" -> "正在读取工具列表"
    "apk_tool" -> "正在安装"
    "todo" -> "正在更新任务清单"
    "scratch" -> "正在处理临时目录"
    "task_memory" -> "正在读写临时记忆"
    "memory_search" -> "正在检索记忆"
    "memory_save" -> "正在保存记忆"
    "memory_review" -> "正在整理记忆"
    "memory_schema" -> "正在读取表结构"
    "attachment_list" -> "正在读取附件清单"
    "attachment_inspect" -> "正在查看附件详情"
    "attachment_extract" -> "正在提取附件产物"
    "document_extract" -> "正在提取文档正文"
    "video_frames" -> "正在抽取视频画面帧"
    "attachment_import" -> "正在导入工作区"
    "workspace_status" -> "正在检查工作区"
    "extract_data" -> "正在提取数据"
    else -> "执行中"
}

/** 操作行里的 todo 摘要：完成比例 + 当前正在做的事 */
private fun todoInlineSummary(state: TodoState): String {
    if (state.items.isEmpty()) return "任务清单已清空"
    val progress = TodoList.progress(state.items)
    val active = state.items.firstOrNull { it.status == "in_progress" }
    val headline = when {
        active != null -> "正在做：" + active.content
        progress.allDone -> "全部完成"
        progress.allCancelled -> "任务已全部取消"
        else -> "等待开始"
    }
    return progress.completed.toString() + "/" + progress.total + " · " + headline
}

/** 操作行右侧的状态文案，有下载百分比时带上进度 */
internal fun opStatusText(op: ChatOp): String {
    val base = when (op.state) {
        ChatOpState.Generating -> opGeneratingLabel(op)
        ChatOpState.Running -> opRunningLabel(op)
        ChatOpState.Done -> "已完成"
        ChatOpState.Failed -> "失败"
    }
    val percent = op.progressPercent
    return if (op.state == ChatOpState.Running && percent != null && percent in 0..99) {
        base + " " + percent + "%"
    } else {
        base
    }
}

/** 外层折叠摘要：思考段数、中间回复段数、操作组数（工具 / 技能 / 插件次数）与总用时 */
internal fun summarizeProcess(blocks: List<ChatBlock>, processMs: Long): String {
    val segments = blocks.filterIsInstance<ChatBlock.Segment>()
    val thinkCount = segments.count { it.thinking != null }
    val midCount = segments.count { it.reply?.kind == ChatReplyKind.Intermediate }
    val opsGroups = blocks.filterIsInstance<ChatBlock.Operations>()
    val parts = mutableListOf<String>()
    if (thinkCount > 0) parts += thinkCount.toString() + " 段思考"
    if (midCount > 0) parts += midCount.toString() + " 段中间回复"
    if (opsGroups.isNotEmpty()) {
        val counts = mutableListOf<String>()
        ChatOpKind.entries.forEach { kind ->
            val count = opsGroups.sumOf { group -> group.items.count { it.kind == kind } }
            if (count > 0) counts += kind.label + " " + count
        }
        val detail = counts.joinToString(" · ")
        parts += if (detail.isEmpty()) {
            opsGroups.size.toString() + " 组操作"
        } else {
            opsGroups.size.toString() + " 组操作（" + detail + "）"
        }
    }
    if (processMs > 0L) parts += "用时 " + formatElapsed(processMs)
    return parts.joinToString(" · ")
}

/** 兼容旧引用：统一走 [formatElapsed] 格式化耗时 */
internal fun formatDuration(ms: Long): String = formatElapsed(ms)