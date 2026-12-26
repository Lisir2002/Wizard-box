package com.wizard.wmb.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatOpLookupTest {

    private fun op(id: String, name: String) = ChatOp(id = id, name = name)

    @Test
    fun 老记录里内部工具ID重复时按操作块定位到真正点击的那条() {
        val messages = listOf(
            ChatMessage(
                id = "m1",
                role = ChatRole.Assistant,
                blocks = listOf(
                    ChatBlock.Operations(
                        id = "ops-round-1",
                        items = listOf(op("call-1", "code_execute"), op("inner-1-1", "web_search")),
                    ),
                    ChatBlock.Operations(
                        id = "ops-round-2",
                        items = listOf(op("call-2", "code_execute"), op("inner-1-1", "read_file")),
                    ),
                ),
            ),
        )
        val second = resolveDetailOp(messages, "ops-round-2", "inner-1-1")
        assertEquals("read_file", second?.name)
        val first = resolveDetailOp(messages, "ops-round-1", "inner-1-1")
        assertEquals("web_search", first?.name)
        // 没有块信息时退回按 ID 查找，保持旧入口兼容
        assertEquals("web_search", resolveDetailOp(messages, null, "inner-1-1")?.name)
        assertNull(resolveDetailOp(messages, "ops-round-2", "missing"))
        assertNull(resolveDetailOp(messages, null, null))
    }
}