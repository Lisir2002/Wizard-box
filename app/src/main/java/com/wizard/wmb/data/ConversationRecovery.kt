package com.wizard.wmb.data

import com.wizard.wmb.core.model.ChatApproval
import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.RunStatus
import com.wizard.wmb.core.model.ChatRole

/**
 * 对话中途落库与杀后台重进的纯逻辑清洗：
 * - 落库快照过滤掉还没任何内容的空助手占位气泡；
 * - 重启恢复时把残留的「执行中 / 生成参数中 / 待审批」工具项关闭为中断态，避免永远转圈。
 *
 * 不持有 Android / 协程依赖，便于在纯 JVM 单元测试里直接验证。
 */
internal object ConversationRecovery {

    /** 应用被直接杀掉、下次重进恢复时统一使用的中断说明 */
    const val RESTART_INTERRUPTION_TEXT = "应用退出导致任务中断，该次调用未返回完整结果。"

    /** 助手消息是否已经有任何可展示的内容（思考 / 正文 / 至少一项操作） */
    fun hasMeaningfulBlocks(blocks: List<ChatBlock>): Boolean = blocks.any { block ->
        when (block) {
            is ChatBlock.Segment -> !block.thinking?.text.isNullOrBlank() || !block.reply?.text.isNullOrBlank()
            is ChatBlock.Operations -> block.items.isNotEmpty()
        }
    }

    /** 关闭一组操作里尚未完结的工具项；[customOutput] 为空时保持与界面停止逻辑一致的原始文案 */
    fun closeInterruptedOps(blocks: List<ChatBlock>, customOutput: String? = null): List<ChatBlock> = blocks.map { block ->
        if (block !is ChatBlock.Operations) return@map block
        block.copy(
            items = block.items.map { op -> closeInterruptedOp(op, customOutput) },
        )
    }

    private fun closeInterruptedOp(op: ChatOp, customOutput: String?): ChatOp {
        val waitingApproval = op.approval == ChatApproval.Pending
        val inProgress = op.state == ChatOpState.Running || op.state == ChatOpState.Generating
        if (!inProgress && !waitingApproval) return op
        val text = customOutput ?: when {
            waitingApproval -> "已停止，未执行这次调用。"
            op.state == ChatOpState.Generating -> "已停止，没有生成完整参数，这次调用未执行。"
            // 已有部分输出时原样保留，不另加「原输出」包裹，避免覆盖界面已展示的内容
            op.output.isNotBlank() -> op.output
            else -> "已停止，没有拿到完整结果。"
        }
        return op.copy(
            state = ChatOpState.Failed,
            approval = if (waitingApproval) ChatApproval.Denied else op.approval,
            progress = "",
            progressPercent = null,
            output = text,
            runStatus = RunStatus.Cancelled,
        )
    }

    /** 生成中周期性落库用的快照：只剔除没有任何内容的空助手占位，其余实时块完整保留 */
    fun snapshotForStorage(messages: List<ChatMessage>): List<ChatMessage> =
        messages.filterNot { it.role == ChatRole.Assistant && !hasMeaningfulBlocks(it.blocks) }

    /** 重进对话读取磁盘记录后的恢复清洗：剔除空占位、关闭未完结工具项并标记已停止 */
    fun recoverInterruptedMessages(messages: List<ChatMessage>): List<ChatMessage> =
        snapshotForStorage(messages).map { message ->
            if (message.role != ChatRole.Assistant) return@map message
            val hasPending = message.blocks.filterIsInstance<ChatBlock.Operations>().any { group ->
                group.items.any { op ->
                    op.state == ChatOpState.Running ||
                        op.state == ChatOpState.Generating ||
                        op.approval == ChatApproval.Pending
                }
            }
            if (!hasPending) message else {
                message.copy(
                    blocks = closeInterruptedOps(message.blocks, RESTART_INTERRUPTION_TEXT),
                    stopped = true,
                )
            }
        }
}
