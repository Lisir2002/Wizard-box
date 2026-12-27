package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatReply
import com.wizard.wmb.core.model.ChatReplyKind
import com.wizard.wmb.core.model.ChatRole
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class TodoAutoAdvanceTest {

    private fun baseTodo(): TodoState = TodoState(
        items = listOf(
            TodoItem("启动 MariaDB 并创建 blog 数据库与表", "in_progress"),
            TodoItem("编写博客 PHP 代码（前台列表/详情/评论 + 后台管理）", "pending"),
            TodoItem("启动 PHP 服务并验证页面与数据库交互", "pending"),
        ),
        updatedAt = 1000L,
    )

    @Test
    fun 截图场景_数据库完成转场写博客代码自动推进第1项并点亮第2项() {
        val reply = "数据库已常驻运行。现在开始写博客代码（配置、前台、后台、样式、建表与种子脚本）。"
        val next = TodoResolver.advanceWithReplies(baseTodo(), listOf(reply))
        assertEquals("completed", next.items[0].status)
        assertEquals("in_progress", next.items[1].status)
        assertEquals("pending", next.items[2].status)
    }

    @Test
    fun 显式第N步推进且绝不回退已完成项() {
        val s1 = TodoResolver.advanceWithReplies(baseTodo(), listOf("现在开始第 3 步：启动服务并验证。"))
        assertEquals("completed", s1.items[0].status)
        assertEquals("completed", s1.items[1].status)
        assertEquals("in_progress", s1.items[2].status)

        // 后续提到早期步骤编号做回顾时不回退进度
        val s2 = TodoResolver.advanceWithReplies(s1, listOf("补充回顾：第 1 步的 MariaDB 参数解释如下。"))
        assertEquals("completed", s2.items[0].status)
        assertEquals("in_progress", s2.items[2].status)
    }

    @Test
    fun 最终回复整体完成总结收尾全部非取消项() {
        val s = TodoResolver.advanceWithReplies(
            baseTodo(),
            emptyList(),
            finalText = "博客已经全部搭建完成并验证通过，页面和数据库读写均正常。",
        )
        assertEquals(listOf("completed", "completed", "completed"), s.items.map { it.status })
    }

    @Test
    fun forComposer从消息块中读取清单并按后续中间回复推进() {
        val todoArgs = JSONObject()
            .put("action", "write")
            .put(
                "items",
                JSONArray().apply {
                    baseTodo().items.forEach { put(JSONObject().put("content", it.content).put("status", it.status)) }
                },
            ).toString()
        val messages = listOf(
            ChatMessage(
                id = "a1",
                role = ChatRole.Assistant,
                blocks = listOf(
                    ChatBlock.Operations(
                        id = "ops1",
                        items = listOf(
                            ChatOp(
                                id = "op1",
                                name = "todo",
                                state = ChatOpState.Done,
                                args = todoArgs,
                                output = "任务清单已更新（共 3 项，已完成 0 项）\n[进行中] 启动 MariaDB",
                            ),
                        ),
                    ),
                    ChatBlock.Segment(
                        id = "seg1",
                        reply = ChatReply(
                            text = "数据库已常驻运行。现在开始写博客代码（配置、前台、后台、样式、建表与种子脚本）。",
                            kind = ChatReplyKind.Intermediate,
                        ),
                    ),
                ),
            ),
        )
        val composed = TodoResolver.forComposer(messages, generating = true)!!
        assertEquals("completed", composed.items[0].status)
        assertEquals("in_progress", composed.items[1].status)
    }
}
