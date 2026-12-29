package com.wizard.wmb.ui.vm

import com.wizard.wmb.core.agent.AskQuestion
import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatLiveSnapshot
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatReply
import com.wizard.wmb.core.model.ChatRole
import com.wizard.wmb.core.model.ChatThinking
import com.wizard.wmb.core.model.LiveChatPhase
import com.wizard.wmb.core.model.LiveItemKind
import com.wizard.wmb.core.model.RunStatus
import com.wizard.wmb.data.ChatLiveFeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLivePresenterTest {

    private fun assistant(
        id: String,
        blocks: List<ChatBlock>,
        processMs: Long = 0L,
        processStartedAtMs: Long = 0L,
        stopped: Boolean = false,
    ) = ChatMessage(
        id = id,
        role = ChatRole.Assistant,
        blocks = blocks,
        processMs = processMs,
        processStartedAtMs = processStartedAtMs,
        stopped = stopped,
    )

    @Test
    fun `空会话为待命且标题有兜底`() {
        val snap = ChatLivePresenter.build("c1", "  ", ChatUiState(), nowMs = 1000L)
        assertEquals(LiveChatPhase.Idle, snap.phase)
        assertEquals("当前对话", snap.title)
        assertTrue(snap.items.isEmpty())
        assertNull(snap.toolSummary)
        assertNull(snap.runStatus)
        assertFalse(snap.generating)
    }

    @Test
    fun `生成中输出思考阶段与流式标记`() {
        val state = ChatUiState(
            messages = listOf(
                ChatMessage(id = "u1", role = ChatRole.User, text = "帮我查一下"),
                assistant(
                    id = "a1",
                    blocks = listOf(
                        ChatBlock.Segment(
                            id = "s1",
                            thinking = ChatThinking(text = "先分析需求\n再决定工具"),
                        ),
                    ),
                    processStartedAtMs = 1_000L,
                ),
            ),
            generating = true,
        )
        val snap = ChatLivePresenter.build("c1", "查资料", state, nowMs = 3_500L)
        assertEquals(LiveChatPhase.Thinking, snap.phase)
        assertEquals("思考中", snap.toolSummary)
        assertEquals(2_500L, snap.elapsedMs)
        assertTrue(snap.generating)
        assertTrue(snap.items.last().streaming)
        assertEquals(LiveItemKind.Thinking, snap.items.last().kind)
        assertEquals("先分析需求 再决定工具", snap.items.last().text)
        assertEquals(LiveItemKind.User, snap.items.first().kind)
    }

    @Test
    fun `生成中收到正文进入输出阶段`() {
        val state = ChatUiState(
            messages = listOf(
                assistant(
                    id = "a1",
                    blocks = listOf(
                        ChatBlock.Segment(
                            id = "s1",
                            reply = ChatReply(text = "已为你查到 **结果**", kind = com.wizard.wmb.core.model.ChatReplyKind.Intermediate),
                        ),
                    ),
                ),
            ),
            generating = true,
        )
        val snap = ChatLivePresenter.build("c2", "输出", state, nowMs = 2_000L)
        assertEquals(LiveChatPhase.Streaming, snap.phase)
        assertEquals("正在输出", snap.toolSummary)
        assertEquals(LiveItemKind.Assistant, snap.items.single().kind)
        assertEquals("已为你查到 **结果**", snap.items.single().text)
        assertTrue(snap.items.single().streaming)
    }

    @Test
    fun `执行工具阶段展示活动步骤与计时`() {
        val op = ChatOp(
            id = "op1",
            name = "adbd_shell",
            detail = "uiautomator dump --compressed /data/local/tmp/wmb_ui.xml",
            state = ChatOpState.Running,
            startedAtMs = 5_000L,
            runStatus = RunStatus.Success,
        )
        val state = ChatUiState(
            messages = listOf(
                assistant(
                    id = "a1",
                    blocks = listOf(ChatBlock.Operations(id = "ops", items = listOf(op), startedAtMs = 5_000L)),
                ),
            ),
            generating = true,
        )
        val snap = ChatLivePresenter.build("c3", "执行", state, nowMs = 8_200L)
        assertEquals(LiveChatPhase.Tool, snap.phase)
        assertTrue(snap.toolSummary!!.startsWith("正在 adbd_shell"))
        assertTrue(snap.toolSummary!!.contains("uiautomator dump"))
        assertEquals(3_200L, snap.elapsedMs)
        assertEquals(LiveItemKind.Tool, snap.items.single().kind)
        assertEquals(RunStatus.Success, snap.runStatus)
        assertFalse(snap.items.single().streaming)
    }

    @Test
    fun `等待用户回答与出错完成状态`() {
        val waiting = ChatUiState(
            messages = listOf(ChatMessage(id = "u1", role = ChatRole.User, text = "继续")),
            generating = true,
            pendingQuestion = listOf(AskQuestion(question = "选择哪个？", header = "确认")),
        )
        val waitSnap = ChatLivePresenter.build("c4", "等待", waiting, nowMs = 100L)
        assertEquals(LiveChatPhase.WaitingUser, waitSnap.phase)
        assertEquals("等待你回答", waitSnap.toolSummary)

        val errorSnap = ChatLivePresenter.build("c4", "出错", ChatUiState(error = "网络超时"), nowMs = 100L)
        assertEquals(LiveChatPhase.Error, errorSnap.phase)
        assertEquals(RunStatus.ToolError, errorSnap.runStatus)
        assertEquals("网络超时", errorSnap.error)

        val done = ChatUiState(
            messages = listOf(assistant(id = "a1", blocks = listOf(ChatBlock.Segment(id = "s", reply = ChatReply("完成"))), processMs = 1_200L)),
        )
        val doneSnap = ChatLivePresenter.build("c4", "完成", done, nowMs = 200L)
        assertEquals(LiveChatPhase.Done, doneSnap.phase)
        assertEquals(RunStatus.Success, doneSnap.runStatus)
        assertEquals(1_200L, doneSnap.elapsedMs)

        val stopped = done.copy(messages = listOf(assistant(id = "a1", blocks = emptyList(), stopped = true)))
        assertEquals(RunStatus.Cancelled, ChatLivePresenter.build("c4", "取消", stopped, nowMs = 200L).runStatus)
    }

    @Test
    fun `摘要最多保留三条并压缩空白与截断`() {
        val long = "x".repeat(300)
        val messages = (1..5).map { i ->
            ChatMessage(id = "u$i", role = ChatRole.User, text = if (i == 5) "  $long\n\n末尾 " else "消息 $i")
        }
        val snap = ChatLivePresenter.build("c5", "裁剪", ChatUiState(messages = messages), nowMs = 1L)
        assertEquals(3, snap.items.size)
        assertEquals("消息 3", snap.items.first().text)
        assertTrue(snap.items.last().text.endsWith("…"))
        assertTrue(snap.items.last().text.length <= 220)
    }

    @Test
    fun `耗时格式化`() {
        assertEquals("", ChatLivePresenter.formatDuration(0L))
        assertEquals("0.9s", ChatLivePresenter.formatDuration(900L))
        assertEquals("12.3s", ChatLivePresenter.formatDuration(12_345L))
        assertEquals("2m05s", ChatLivePresenter.formatDuration(125_000L))
    }

    @Test
    fun `实时摘要容器写入与清理`() {
        val feed = ChatLiveFeed()
        val snap = ChatLiveSnapshot(conversationId = "c9", title = "会话")
        feed.publish(snap)
        assertEquals("c9", feed.snapshot.value.conversationId)
        feed.clear("other")
        assertEquals("c9", feed.snapshot.value.conversationId)
        feed.clear("c9")
        assertNull(feed.snapshot.value.conversationId)
    }
}
