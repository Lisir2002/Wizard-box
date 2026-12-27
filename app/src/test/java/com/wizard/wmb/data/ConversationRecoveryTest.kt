package com.wizard.wmb.data

import com.wizard.wmb.core.model.ChatApproval
import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpKind
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatReply
import com.wizard.wmb.core.model.ChatReplyKind
import com.wizard.wmb.core.model.ChatRole
import com.wizard.wmb.core.model.ChatThinking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationRecoveryTest {

    private fun user(id: String, text: String) = ChatMessage(
        id = id,
        role = ChatRole.User,
        createdAt = 1L,
        text = text,
    )

    private fun assistant(id: String, blocks: List<ChatBlock>, stopped: Boolean = false) =
        ChatMessage(
            id = id,
            role = ChatRole.Assistant,
            createdAt = 2L,
            blocks = blocks,
            stopped = stopped,
        )

    private fun ops(items: List<ChatOp>) = ChatBlock.Operations(id = "ops", items = items)

    private fun op(
        id: String,
        state: ChatOpState = ChatOpState.Done,
        approval: ChatApproval? = null,
        output: String = "",
        progress: String = "",
        progressPercent: Int? = null,
    ) = ChatOp(
        id = id,
        kind = ChatOpKind.Tool,
        name = "shell",
        detail = "cat index.html",
        state = state,
        approval = approval,
        output = output,
        progress = progress,
        progressPercent = progressPercent,
    )

    // —— snapshotForStorage ——

    @Test
    fun 快照剔除空助手占位但保留用户消息与部分流式块() {
        val messages = listOf(
            user("u1", "解方程"),
            assistant("a-empty", emptyList()),
            assistant(
                "a-segment-empty",
                listOf(
                    ChatBlock.Segment(
                        id = "s1",
                        thinking = ChatThinking(text = ""),
                        reply = ChatReply(text = ""),
                    ),
                ),
            ),
            assistant(
                "a-partial",
                listOf(
                    ChatBlock.Segment(
                        id = "s2",
                        thinking = ChatThinking(text = "正在思考"),
                        reply = null,
                    ),
                    ops(listOf(op("t1", state = ChatOpState.Running))),
                ),
            ),
        )

        val snapshot = ConversationRecovery.snapshotForStorage(messages)

        assertEquals(listOf("u1", "a-partial"), snapshot.map { it.id })
        val partial = snapshot.first { it.id == "a-partial" }
        assertEquals(2, partial.blocks.size)
    }

    // —— recoverInterruptedMessages ——

    @Test
    fun 重启恢复把运行中待审批项关闭为失败并标记停止() {
        val messages = listOf(
            user("u1", "帮我跑一下"),
            assistant(
                "a1",
                listOf(
                    ops(
                        listOf(
                            op("running", state = ChatOpState.Running, output = "部分输出", progress = "40%", progressPercent = 40),
                            op("generating", state = ChatOpState.Generating),
                            op("pending", approval = ChatApproval.Pending),
                            op("done", state = ChatOpState.Done, output = "已完成的结果"),
                            op("failed", state = ChatOpState.Failed, output = "此前失败"),
                        ),
                    ),
                ),
            ),
        )

        val recovered = ConversationRecovery.recoverInterruptedMessages(messages)

        assertEquals(2, recovered.size)
        val userMsg = recovered.first { it.id == "u1" }
        assertEquals("帮我跑一下", userMsg.text)
        assertFalse(userMsg.stopped)

        val assistantMsg = recovered.first { it.id == "a1" }
        assertTrue(assistantMsg.stopped)
        val items = (assistantMsg.blocks.single() as ChatBlock.Operations).items.associateBy { it.id }

        val running = items.getValue("running")
        assertEquals(ChatOpState.Failed, running.state)
        assertNull(running.approval)
        assertEquals("", running.progress)
        assertNull(running.progressPercent)
        assertEquals(ConversationRecovery.RESTART_INTERRUPTION_TEXT, running.output)

        val generating = items.getValue("generating")
        assertEquals(ChatOpState.Failed, generating.state)
        assertEquals(ConversationRecovery.RESTART_INTERRUPTION_TEXT, generating.output)

        val pending = items.getValue("pending")
        assertEquals(ChatOpState.Failed, pending.state)
        assertEquals(ChatApproval.Denied, pending.approval)
        assertEquals(ConversationRecovery.RESTART_INTERRUPTION_TEXT, pending.output)

        val done = items.getValue("done")
        assertEquals(ChatOpState.Done, done.state)
        assertEquals("已完成的结果", done.output)

        val failed = items.getValue("failed")
        assertEquals(ChatOpState.Failed, failed.state)
        assertEquals("此前失败", failed.output)
    }

    @Test
    fun 重启恢复剔除空占位不改动已完结对话() {
        val messages = listOf(
            user("u1", "你好"),
            assistant(
                "a-done",
                listOf(
                    ChatBlock.Segment(
                        id = "s1",
                        thinking = ChatThinking(text = "思考"),
                        reply = ChatReply(text = "你好，有什么可以帮你", kind = ChatReplyKind.Final),
                    ),
                ),
            ),
            assistant("a-empty", emptyList()),
        )

        val recovered = ConversationRecovery.recoverInterruptedMessages(messages)

        assertEquals(listOf("u1", "a-done"), recovered.map { it.id })
        assertFalse(recovered.first { it.id == "a-done" }.stopped)
    }

    // —— closeInterruptedOps 原始文案保持不变（无 customOutput） ——

    @Test
    fun 无中断说明文案与界面停止逻辑保持一致() {
        val items = ConversationRecovery.closeInterruptedOps(
            listOf(
                ops(
                    listOf(
                        op("pending", approval = ChatApproval.Pending),
                        op("generating", state = ChatOpState.Generating),
                        op("running-partial", state = ChatOpState.Running, output = "已写出的部分"),
                        op("running-blank", state = ChatOpState.Running),
                        op("done", state = ChatOpState.Done, output = "保留"),
                    ),
                ),
            ),
        ).single().let { it as ChatBlock.Operations }.items.associateBy { it.id }

        assertEquals("已停止，未执行这次调用。", items.getValue("pending").output)
        assertEquals("已停止，没有生成完整参数，这次调用未执行。", items.getValue("generating").output)
        assertEquals("已写出的部分", items.getValue("running-partial").output)
        assertEquals("已停止，没有拿到完整结果。", items.getValue("running-blank").output)
        assertEquals("保留", items.getValue("done").output)
        assertEquals(ChatApproval.Denied, items.getValue("pending").approval)
        assertNull(items.getValue("running-partial").approval)
    }

    // —— Codec 往返 ——

    @Test
    fun 恢复后的消息经编解码往返字段不丢失() {
        val messages = listOf(
            user("u1", "继续刚才的任务"),
            assistant(
                "a1",
                listOf(
                    ChatBlock.Segment(
                        id = "s1",
                        thinking = ChatThinking(text = "中断前的思考", durationMs = 3_000L),
                        reply = ChatReply(text = "中断前的正文", kind = ChatReplyKind.Intermediate),
                    ),
                    ops(
                        listOf(
                            op("running", state = ChatOpState.Running, output = "部分输出"),
                            op("pending", approval = ChatApproval.Pending),
                        ),
                    ),
                ),
                stopped = true,
            ),
        )

        val recovered = ConversationRecovery.recoverInterruptedMessages(messages)
        val decoded = ChatCodec.decode(ChatCodec.encode(recovered))

        assertEquals(recovered, decoded)
        val assistantMsg = decoded.first { it.id == "a1" }
        assertTrue(assistantMsg.stopped)
        val items = (assistantMsg.blocks.last() as ChatBlock.Operations).items
        assertEquals(ChatOpState.Failed, items.first().state)
        assertEquals(ChatApproval.Denied, items.last().approval)
    }
}
