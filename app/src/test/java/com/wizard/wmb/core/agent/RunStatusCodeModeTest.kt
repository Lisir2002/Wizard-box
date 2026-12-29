package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.AiToolSpec
import com.wizard.wmb.core.model.RunStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunStatusCodeModeTest {

    private fun tool(name: String, outcome: (JSONObject) -> ToolOutcome) = AgentTool(
        spec = AiToolSpec(
            name = name,
            title = name,
            description = name,
            parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        run = { outcome(it) },
    )

    private fun execute(code: String, outcomes: Map<String, ToolOutcome> = emptyMap()): CodeExecutionResult {
        val names = (outcomes.keys + "read_file").distinct()
        val tools = names.map { name ->
            tool(name) { outcomes[name] ?: ToolOutcome("ok") }
        }
        val registry = CodeModeRegistry(tools)
        return CodeModeSandbox().execute(code, registry, CodeProgressTracker(), null, null) { name, args ->
            outcomes[name] ?: ToolOutcome("ok:" + name + ":" + args.optString("path"))
        }
    }

    @Test
    fun 宿主结果未显式给状态时按是否出错回退() {
        assertEquals(RunStatus.Success, ToolOutcome("ok").effectiveRunStatus())
        assertEquals(RunStatus.ToolError, ToolOutcome("bad", true).effectiveRunStatus())
        assertEquals(RunStatus.Timeout, ToolOutcome("slow", true, runStatus = RunStatus.Timeout).effectiveRunStatus())
        assertEquals(RunStatus.Cancelled, ToolOutcome("stop", true, runStatus = RunStatus.Cancelled).effectiveRunStatus())
    }

    @Test
    fun 正常完成的脚本为成功() {
        val result = execute("return tools.read_file({path: 'a.txt'});")
        assertFalse(result.isError)
        assertEquals(RunStatus.Success, result.runStatus)
    }

    @Test
    fun 脚本语法与运行时错误为脚本错误() {
        val syntax = execute("return (;")
        assertTrue(syntax.isError)
        assertEquals(RunStatus.ScriptError, syntax.runStatus)

        val runtime = execute("throw new Error('boom');")
        assertTrue(runtime.isError)
        assertEquals(RunStatus.ScriptError, runtime.runStatus)
    }

    @Test
    fun 未捕获的工具错误保留工具错误与超时根因() {
        val toolFailure = execute(
            "return tools.read_file({path: 'a.txt'});",
            mapOf("read_file" to ToolOutcome("路径不存在", true)),
        )
        assertTrue(toolFailure.isError)
        assertEquals(RunStatus.ToolError, toolFailure.runStatus)

        val timeout = execute(
            "return tools.read_file({path: 'a.txt'});",
            mapOf("read_file" to ToolOutcome("命令执行超时", true, runStatus = RunStatus.Timeout)),
        )
        assertTrue(timeout.isError)
        assertEquals(RunStatus.Timeout, timeout.runStatus)
    }

    @Test
    fun 脚本捕获工具错误后继续成功则最终为成功() {
        val caught = execute(
            """
            try {
              tools.read_file({path: 'a.txt'});
            } catch (e) {
              console.log('fallback ok');
            }
            return 'done';
            """.trimIndent(),
            mapOf("read_file" to ToolOutcome("路径不存在", true)),
        )
        assertFalse(caught.isError)
        assertEquals(RunStatus.Success, caught.runStatus)

        val rethrow = execute(
            """
            try {
              tools.read_file({path: 'a.txt'});
            } catch (e) {
              throw new Error('second failure');
            }
            """.trimIndent(),
            mapOf("read_file" to ToolOutcome("路径不存在", true)),
        )
        assertTrue(rethrow.isError)
        assertEquals(RunStatus.ScriptError, rethrow.runStatus)

        val same = execute(
            """
            try {
              tools.read_file({path: 'a.txt'});
            } catch (e) {
              throw e;
            }
            """.trimIndent(),
            mapOf("read_file" to ToolOutcome("路径不存在", true)),
        )
        assertTrue(same.isError)
        assertEquals(RunStatus.ToolError, same.runStatus)
    }

    @Test
    fun 预检不存在的工具为工具错误且空脚本为脚本错误() {
        val unknown = execute("return tools.not_a_tool({});")
        assertTrue(unknown.isError)
        assertEquals(RunStatus.ToolError, unknown.runStatus)

        val empty = execute("   ")
        assertTrue(empty.isError)
        assertEquals(RunStatus.ScriptError, empty.runStatus)

        val dynamic = execute("return tools.call('not_a_tool', {});")
        assertTrue(dynamic.isError)
        assertEquals(RunStatus.ToolError, dynamic.runStatus)
    }
}
