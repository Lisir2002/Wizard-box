package com.wizard.wmb.ui.vm

import com.wizard.wmb.core.model.ChatApproval
import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatLiveItem
import com.wizard.wmb.core.model.ChatLiveSnapshot
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatRole
import com.wizard.wmb.core.model.LiveChatPhase
import com.wizard.wmb.core.model.LiveItemKind
import com.wizard.wmb.core.model.RunStatus

/**
 * 把聊天页完整状态压成悬浮小窗可用的精简摘要。
 * 纯函数、无平台依赖，方便单测覆盖思考/流式/工具/等待/完成/出错各阶段。
 */
object ChatLivePresenter {
    private const val MAX_ITEMS = 3
    private const val MAX_ITEM_CHARS = 220

    fun build(
        conversationId: String,
        title: String,
        state: ChatUiState,
        nowMs: Long = System.currentTimeMillis(),
    ): ChatLiveSnapshot {
        val messages = state.messages
        val lastAssistant = messages.lastOrNull { it.role == ChatRole.Assistant }
        val lastOps = lastAssistant?.blocks
            ?.filterIsInstance<ChatBlock.Operations>()
            ?.lastOrNull()
        val activeOp = lastAssistant?.blocks
            ?.filterIsInstance<ChatBlock.Operations>()
            ?.flatMap { it.items }
            ?.lastOrNull {
                it.approval == ChatApproval.Pending ||
                    it.state == ChatOpState.Generating ||
                    it.state == ChatOpState.Running
            }
        val waitingApproval = messages.asReversed().any { message ->
            message.blocks.filterIsInstance<ChatBlock.Operations>()
                .any { ops -> ops.items.any { it.approval == ChatApproval.Pending } }
        }
        val phase = when {
            state.pendingQuestion != null || state.pendingSuspend != null || waitingApproval -> LiveChatPhase.WaitingUser
            state.generating -> when {
                lastAssistant?.hasReplyText() == true -> LiveChatPhase.Streaming
                lastAssistant?.hasThinkingText() == true -> LiveChatPhase.Thinking
                lastOps?.items?.isNotEmpty() == true -> LiveChatPhase.Tool
                else -> LiveChatPhase.Thinking
            }
            state.error != null -> LiveChatPhase.Error
            messages.isNotEmpty() -> LiveChatPhase.Done
            else -> LiveChatPhase.Idle
        }
        val items = messages.asReversed()
            .asSequence()
            .mapNotNull { message ->
                val item = when (message.role) {
                    ChatRole.User -> userSummary(message).takeIf { it.isNotEmpty() }?.let {
                        ChatLiveItem(role = ChatRole.User, text = it, kind = LiveItemKind.User)
                    }
                    ChatRole.Assistant -> assistantSummary(message)
                }
                item?.copy(
                    streaming = state.generating && message === lastAssistant && item.kind != LiveItemKind.Tool &&
                        item.kind != LiveItemKind.User &&
                        (phase == LiveChatPhase.Streaming || phase == LiveChatPhase.Thinking),
                )
            }
            .take(MAX_ITEMS)
            .toList()
            .asReversed()

        val toolSummary = when {
            activeOp != null -> "正在 " + activeOp.name +
                activeOp.detail.takeIf { it.isNotBlank() }?.trim()?.replace(Regex("\\s+"), " ")?.take(28)?.let { " · $it" }.orEmpty()
            phase == LiveChatPhase.WaitingUser -> "等待你回答"
            lastOps != null && lastOps.items.isNotEmpty() -> "已完成 ${lastOps.items.size} 步"
            phase == LiveChatPhase.Thinking -> "思考中"
            phase == LiveChatPhase.Streaming -> "正在输出"
            else -> null
        }
        val startedAt = activeOp?.startedAtMs?.takeIf { it > 0L }
            ?: lastAssistant?.processStartedAtMs?.takeIf { it > 0L }
            ?: lastAssistant?.createdAt?.takeIf { it > 0L }
        val elapsedMs = when {
            state.generating && startedAt != null -> (nowMs - startedAt).coerceAtLeast(0L)
            lastAssistant != null -> lastAssistant.processMs.takeIf { it > 0L } ?: (lastOps?.durationMs ?: 0L)
            else -> 0L
        }
        val runStatus = when {
            state.error != null -> RunStatus.ToolError
            lastAssistant?.stopped == true -> RunStatus.Cancelled
            lastOps?.items?.lastOrNull()?.runStatus?.takeIf { it != RunStatus.Unknown } != null ->
                lastOps.items.last().runStatus
            !state.generating && messages.isNotEmpty() -> RunStatus.Success
            else -> null
        }
        return ChatLiveSnapshot(
            conversationId = conversationId,
            title = title.ifBlank { "当前对话" },
            generating = state.generating,
            phase = phase,
            runStatus = runStatus,
            items = items,
            toolSummary = toolSummary,
            elapsedMs = elapsedMs,
            error = state.error,
            updatedAtMs = nowMs,
        )
    }

    private fun userSummary(message: ChatMessage): String {
        val text = message.text.trim()
        val attachments = if (message.attachments.isNotEmpty()) {
            " [附件] " + message.attachments.take(2).joinToString("、") { it.originalName }
        } else {
            ""
        }
        return compact((text + attachments).ifBlank { attachments.trim() })
    }

    private fun assistantSummary(message: ChatMessage): ChatLiveItem? {
        val segments = message.blocks.filterIsInstance<ChatBlock.Segment>()
        val reply = segments.asReversed().firstOrNull { !it.reply?.text.isNullOrBlank() }?.reply
        if (reply != null && reply.text.isNotBlank()) {
            return ChatLiveItem(
                role = ChatRole.Assistant,
                text = compact(reply.text),
                kind = LiveItemKind.Assistant,
            )
        }
        val thinking = segments.asReversed().firstOrNull { !it.thinking?.text.isNullOrBlank() }?.thinking
        if (thinking != null && thinking.text.isNotBlank()) {
            return ChatLiveItem(
                role = ChatRole.Assistant,
                text = compact(thinking.text),
                kind = LiveItemKind.Thinking,
            )
        }
        val ops = message.blocks.filterIsInstance<ChatBlock.Operations>().lastOrNull()
        val op = ops?.items?.lastOrNull() ?: return null
        val detail = op.detail.trim().replace(Regex("\\s+"), " ").take(60)
        return ChatLiveItem(
            role = ChatRole.Assistant,
            text = compact(op.name + if (detail.isNotEmpty()) " · $detail" else ""),
            kind = LiveItemKind.Tool,
        )
    }

    private fun ChatMessage.hasReplyText(): Boolean =
        blocks.filterIsInstance<ChatBlock.Segment>().any { !it.reply?.text.isNullOrBlank() }

    private fun ChatMessage.hasThinkingText(): Boolean =
        blocks.filterIsInstance<ChatBlock.Segment>().any { !it.thinking?.text.isNullOrBlank() }

    private fun compact(raw: String): String {
        val cleaned = raw
            .replace("```", " ")
            .replace('`', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (cleaned.length > MAX_ITEM_CHARS) cleaned.take(MAX_ITEM_CHARS - 1) + "…" else cleaned
    }

    /** 供小窗标题栏和通知栏展示的耗时格式。 */
    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return ""
        val totalSeconds = ms / 1000.0
        return if (totalSeconds < 60.0) {
            String.format(java.util.Locale.US, "%.1fs", totalSeconds)
        } else {
            val minutes = (ms / 60_000L).toInt()
            val seconds = ((ms % 60_000L) / 1000L).toInt()
            "${minutes}m${seconds.toString().padStart(2, '0')}s"
        }
    }
}