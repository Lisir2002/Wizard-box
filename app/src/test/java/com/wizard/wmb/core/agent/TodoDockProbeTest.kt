package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatReply
import com.wizard.wmb.core.model.ChatRole
import com.wizard.wmb.core.model.ChatThinking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TodoDockProbeTest {

    @Test
    fun 流式消息中内嵌todo应覆盖上一轮完成清单() {
        val oldDone = listOf(TodoItem("旧任务一", "completed"), TodoItem("旧任务二", "completed"))
        val oldTodo = ChatOp(
            id = "old-1",
            name = "todo",
            state = ChatOpState.Done,
            args = """{"action":"write","items":[{"content":"旧任务一","status":"completed"},{"content":"旧任务二","status":"completed"}]}""",
            output = "任务清单已更新。\n" + TodoList.render(oldDone, ""),
        )
        val oldMsg = ChatMessage(
            id = "m-1",
            role = ChatRole.Assistant,
            blocks = listOf(ChatBlock.Operations("ops-old", listOf(oldTodo))),
        )
        val userMsg = ChatMessage(id = "m-2", role = ChatRole.User, text = "写抽奖程序")
        val newItems = listOf(
            TodoItem("检查环境（PHP/MariaDB）并启动数据库", "in_progress"),
            TodoItem("建库建表", "pending"),
            TodoItem("写前端", "pending"),
        )
        val newArgs = """{"action":"write","items":[{"content":"检查环境（PHP/MariaDB）并启动数据库","status":"in_progress"},{"content":"建库建表","status":"pending"},{"content":"写前端","status":"pending"}]}"""
        val innerTodo = ChatOp(
            id = "call-1-inner-1",
            name = "todo",
            state = ChatOpState.Done,
            args = newArgs,
            output = "任务清单已更新。\n" + TodoList.render(newItems, ""),
        )
        val outer = ChatOp(
            id = "call-1",
            name = "code_execute",
            state = ChatOpState.Done,
            args = """{"code":"...","label":"写入任务清单"}""",
        )
        val liveMsg = ChatMessage(
            id = "m-3",
            role = ChatRole.Assistant,
            blocks = listOf(
                ChatBlock.Operations("ops-live", listOf(outer, innerTodo)),
                ChatBlock.Segment("seg-1", thinking = ChatThinking(text = "Now check environment.", durationMs = 1000), reply = null),
            ),
        )
        val messages = listOf(oldMsg, userMsg, liveMsg)
        val state = TodoResolver.forComposer(messages, generating = true)
        assertNotNull(state)
        assertEquals(3, state!!.items.size)
        assertEquals(0, TodoList.progress(state.items).completed)
        assertEquals("in_progress", state.items[0].status)

        // 复现实时流式期间的中间状态：内层 todo 刚出现
        val intermediateState = TodoResolver.forComposer(messages.take(2) + liveMsg, generating = true)
        assertNotNull(intermediateState)
        assertEquals(3, intermediateState!!.items.size)

        // 解析嵌套 op 的 state 是否正常
        val forOp = TodoResolver.stateForOp(innerTodo)
        assertNotNull(forOp)
        assertEquals(3, forOp!!.items.size)
    }
}