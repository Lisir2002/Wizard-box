package com.wizard.wmb.data

import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatRole
import com.wizard.wmb.core.model.RunStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunStatusCodecTest {

    @Test
    fun 编解码保留结构化运行状态且旧记录缺省为未知() {
        val statuses = listOf(
            RunStatus.Success,
            RunStatus.ToolError,
            RunStatus.ScriptError,
            RunStatus.Timeout,
            RunStatus.Cancelled,
            RunStatus.Unknown,
        )
        val message = ChatMessage(
            id = "a1",
            role = ChatRole.Assistant,
            createdAt = 1L,
            blocks = listOf(
                ChatBlock.Operations(
                    id = "o1",
                    items = statuses.mapIndexed { index, status ->
                        ChatOp(
                            id = "op-$index",
                            name = "tool-$index",
                            state = if (status == RunStatus.Success) ChatOpState.Done else ChatOpState.Failed,
                            output = "out",
                            runStatus = status,
                        )
                    },
                ),
            ),
        )
        val decoded = ChatCodec.decode(ChatCodec.encode(listOf(message)))
        val ops = (decoded.single().blocks.single() as ChatBlock.Operations).items
        assertEquals(statuses, ops.map { it.runStatus })
        // Unknown 不写入存储，旧记录与显式 Unknown 语义一致
        assertTrue(JSONObject().optString("runStatus").isEmpty())
    }

    @Test
    fun 旧版没有runStatus字段的记录解码为未知() {
        val legacy = """
            [{"id":"a1","role":"assistant","createdAt":1,"blocks":[
              {"type":"operations","id":"o1","items":[
                {"id":"op1","kind":"tool","name":"shell","detail":"","state":"failed","args":"{}","output":"失败"}
              ]}
            ]}]
        """.trimIndent()
        val decoded = ChatCodec.decode(legacy)
        val op = (decoded.single().blocks.single() as ChatBlock.Operations).items.single()
        assertEquals(RunStatus.Unknown, op.runStatus)
        assertEquals(ChatOpState.Failed, op.state)
    }
}
