package com.wizard.wmb.ui.chat

import com.wizard.wmb.core.model.ChatApproval
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.RunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunStatusVisualsTest {

    private fun op(
        state: ChatOpState = ChatOpState.Done,
        runStatus: RunStatus = RunStatus.Unknown,
        approval: ChatApproval? = null,
    ) = ChatOp(id = "op", name = "tool", state = state, approval = approval, runStatus = runStatus)

    @Test
    fun 旧记录的完成与失败保持中性不猜错色() {
        assertEquals(RunStatus.Success, op(ChatOpState.Done).visualRunStatus())
        assertEquals(RunStatus.Unknown, op(ChatOpState.Failed).visualRunStatus())
        assertEquals(RunStatus.Cancelled, op(ChatOpState.Done, RunStatus.Cancelled).visualRunStatus())
        assertEquals(RunStatus.ToolError, op(ChatOpState.Failed, RunStatus.Success).visualRunStatus())
        assertEquals(RunStatus.Timeout, op(ChatOpState.Failed, RunStatus.Timeout).visualRunStatus())
    }

    @Test
    fun 折叠摘要取最严重一档且活动态不提前着色() {
        assertEquals(
            RunStatus.Timeout,
            dominantRunStatus(
                listOf(op(ChatOpState.Done, RunStatus.Success), op(ChatOpState.Failed, RunStatus.Timeout)),
            ),
        )
        assertEquals(
            RunStatus.ScriptError,
            dominantRunStatus(
                listOf(op(ChatOpState.Failed, RunStatus.Timeout), op(ChatOpState.Failed, RunStatus.ScriptError)),
            ),
        )
        assertEquals(
            RunStatus.ToolError,
            dominantRunStatus(
                listOf(op(ChatOpState.Failed, RunStatus.ScriptError), op(ChatOpState.Failed, RunStatus.ToolError)),
            ),
        )
        assertEquals(
            RunStatus.Unknown,
            dominantRunStatus(listOf(op(ChatOpState.Failed, RunStatus.Unknown))),
        )
        assertEquals(
            RunStatus.Cancelled,
            dominantRunStatus(listOf(op(ChatOpState.Done, RunStatus.Success), op(ChatOpState.Done, RunStatus.Cancelled))),
        )
        assertNull(dominantRunStatus(listOf(op(ChatOpState.Done, RunStatus.Success), op(ChatOpState.Running))))
        assertNull(dominantRunStatus(listOf(op(ChatOpState.Running, RunStatus.Unknown, ChatApproval.Pending))))
        assertEquals(RunStatus.Success, dominantRunStatus(listOf(op(ChatOpState.Done, RunStatus.Success))))
    }

    @Test
    fun 状态文案区分工具错误脚本错误超时与取消() {
        assertEquals("工具错误", runStatusLabel(RunStatus.ToolError))
        assertEquals("脚本错误", runStatusLabel(RunStatus.ScriptError))
        assertEquals("超时", runStatusLabel(RunStatus.Timeout))
        assertEquals("已取消", runStatusLabel(RunStatus.Cancelled))
        assertEquals("失败", runStatusLabel(RunStatus.Unknown))
        assertEquals("已完成", runStatusLabel(RunStatus.Success, doneAsCompleted = true))
        assertEquals("完成", runStatusLabel(RunStatus.Success))
    }
}
