package com.wizard.wmb.data

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.CodeModePolicy
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.ContainerFiles
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import com.wizard.wmb.linux.RunResult
import com.wizard.wmb.linux.WorkspaceContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第六阶段：todo / scratch / task_memory 迁到容器工具包，
 * 以及 ContainerToolRunner 通过 WMB_TASK_ID / WMB_WORKSPACE_ID 传递当前任务与工作区上下文。
 */
class ContainerTaskToolsTest {

    private val taskTools = setOf("todo", "scratch", "task_memory")

    @Test
    fun 任务上下文工具移出静态注册表与元信息表并进入三十个容器工具() {
        assertTrue(CodeModeRegistry.CONTAINER_TOOL_NAMES.containsAll(taskTools))
        assertEquals(56, CodeModeRegistry.CONTAINER_TOOL_NAMES.size)
        taskTools.forEach { name ->
            assertFalse("$name 不应再出现在静态 METADATA", CodeModeRegistry.METADATA.containsKey(name))
            assertFalse("静态状态变更表不再包含 $name", CodeModePolicy.isStateChange(name))
        }
        assertTrue("checkpoint 保留在静态状态变更表供兼容判定", CodeModePolicy.isStateChange("checkpoint"))
        assertFalse("job 已迁出静态状态变更表", CodeModePolicy.isStateChange("job"))
        assertFalse("已迁移的 memory_save 不再留在静态状态变化表", CodeModePolicy.isStateChange("memory_save"))
    }

    @Test
    fun 任务上下文工具元信息审批与状态变更来自tool_json() {
        // todo：无需审批，但会写 /root/.wizard/todo.json，必须计为状态变更
        val todoDesc = TestToolFixtures.descriptor("todo")
        assertEquals("任务清单", todoDesc.title)
        assertEquals("记忆与任务", todoDesc.group)
        assertEquals("python3", todoDesc.runtime)
        assertEquals("text", todoDesc.output)
        assertEquals(60, todoDesc.timeoutSec)
        assertFalse(todoDesc.readOnly)
        assertTrue(todoDesc.stateChange)
        assertEquals("never", todoDesc.approvalMode)
        val todoProps = todoDesc.parameters.getJSONObject("properties")
        listOf("action", "items", "explanation").forEach { assertTrue("todo 缺少参数 $it", todoProps.has(it)) }
        assertEquals(listOf("read", "write"), todoProps.getJSONObject("action").getJSONArray("enum").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        val todoItemProps = todoProps.getJSONObject("items").getJSONObject("items").getJSONObject("properties")
        assertTrue(todoItemProps.has("content") && todoItemProps.has("status"))
        assertEquals(listOf("action"), todoDesc.parameters.getJSONArray("required").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        val todoTool = todoDesc.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertNull("todo 免审批回调", todoTool.approvalCheck)
        assertFalse(todoTool.requiresApproval(JSONObject().put("action", "write")))
        assertEquals("无需审批", todoTool.approvalSummary)
        assertEquals(true, todoTool.stateChange)
        assertTrue("todo 状态变更由 tool.json 声明", CodeModePolicy.isStateChange("todo", todoTool))
        assertFalse(CodeModePolicy.needsApproval(todoTool, JSONObject().put("action", "write"), emptySet()))

        // task_memory：无需审批，写任务临时记忆，必须计为状态变更
        val memoryDesc = TestToolFixtures.descriptor("task_memory")
        assertEquals("临时任务记忆", memoryDesc.title)
        assertEquals("记忆与任务", memoryDesc.group)
        assertEquals("text", memoryDesc.output)
        assertEquals(60, memoryDesc.timeoutSec)
        assertFalse(memoryDesc.readOnly)
        assertTrue(memoryDesc.stateChange)
        assertEquals("never", memoryDesc.approvalMode)
        val memoryProps = memoryDesc.parameters.getJSONObject("properties")
        listOf("action", "goal", "status", "notes", "facts", "next", "artifacts").forEach {
            assertTrue("task_memory 缺少参数 $it", memoryProps.has(it))
        }
        assertEquals(listOf("in_progress", "blocked", "done"), memoryProps.getJSONObject("status").getJSONArray("enum").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        val memoryTool = memoryDesc.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertNull("task_memory 免审批回调", memoryTool.approvalCheck)
        assertFalse(memoryTool.requiresApproval(JSONObject().put("action", "write")))
        assertEquals("无需审批", memoryTool.approvalSummary)
        assertEquals(true, memoryTool.stateChange)
        assertTrue(CodeModePolicy.isStateChange("task_memory", memoryTool))

        // scratch：action 模式仅 clear 需要审批；schema 只保留 status/clear
        val scratchDesc = TestToolFixtures.descriptor("scratch")
        assertEquals("临时目录", scratchDesc.title)
        assertEquals("记忆与任务", scratchDesc.group)
        assertEquals("text", scratchDesc.output)
        assertEquals(60, scratchDesc.timeoutSec)
        assertFalse(scratchDesc.readOnly)
        assertTrue(scratchDesc.stateChange)
        assertEquals("action", scratchDesc.approvalMode)
        assertEquals("action", scratchDesc.approvalParam)
        assertEquals(listOf("clear"), scratchDesc.approvalValues)
        val scratchProps = scratchDesc.parameters.getJSONObject("properties")
        assertEquals(setOf("action"), scratchProps.keys().asSequence().toSet())
        assertEquals(listOf("status", "clear"), scratchProps.getJSONObject("action").getJSONArray("enum").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        assertFalse("scratch 不再暴露 read_memory/write_memory", scratchProps.has("memory"))
        val scratchTool = scratchDesc.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertNotNull("scratch action 审批回调", scratchTool.approvalCheck)
        assertFalse(scratchTool.requiresApproval(JSONObject().put("action", "status")))
        assertTrue(scratchTool.requiresApproval(JSONObject().put("action", "clear")))
        assertTrue("参数值大小写不敏感", scratchTool.requiresApproval(JSONObject().put("action", " CLEAR ")))
        assertEquals("按 action 判断（clear）需要用户审批", scratchTool.approvalSummary)
        assertEquals(true, scratchTool.stateChange)
        assertTrue(CodeModePolicy.needsApproval(scratchTool, JSONObject().put("action", "clear"), emptySet()))
        assertFalse(CodeModePolicy.needsApproval(scratchTool, JSONObject().put("action", "clear"), setOf("scratch")))
        assertTrue(CodeModePolicy.isStateChange("scratch", scratchTool))
        // 未受信任的 scratch 首次即使 status 也需要审批
        val untrusted = scratchDesc.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = false)
        assertTrue(untrusted.requiresApproval(JSONObject().put("action", "status")))
    }

    @Test
    fun 提示词按容器工具能力名输出任务清单与临时记忆规则() {
        val prompt = AgentPromptBuilder().build(
            AgentPromptContext(
                model = "test-model",
                toolNames = setOf("todo", "scratch", "task_memory"),
            ),
        )
        assertTrue(prompt.text.contains("多步骤、跨文件或耗时任务用 todo 记录计划"))
        assertTrue(prompt.text.contains("task_memory 记入任务临时记忆"))
        assertTrue(prompt.text.contains("task_memory(action=read)"))
        assertTrue(prompt.text.contains("临时目录状态与清理用 scratch"))
        // 没有任何相关工具时不输出这些规则
        val empty = AgentPromptBuilder().build(AgentPromptContext(model = "test-model", toolNames = emptySet()))
        assertFalse(empty.text.contains("多步骤、跨文件或耗时任务用 todo 记录计划"))
        assertFalse(empty.text.contains("临时目录状态与清理用 scratch"))
    }

    /** 只有 wmb-tool run 主命令需要返回协议输出；写参数/清理命令一律成功 */
    private fun runnerWith(commands: MutableList<String>): ContainerToolRunner = ContainerToolRunner { command, _ ->
        commands += command
        if (command.contains("/usr/local/bin/wmb-tool run ")) {
            RunResult("__WMB_EXIT__0\n__WMB_OUT__\nok\n__WMB_ERR__\n", 0)
        } else {
            RunResult("", 0)
        }
    }

    private fun runScript(commands: List<String>): String =
        commands.first { it.contains("/usr/local/bin/wmb-tool run ") }

    @Test
    fun 执行器从协程上下文注入任务与工作区环境变量并回退default() = runBlocking {
        val descriptor = TestToolFixtures.descriptor("todo")

        // 有上下文：从 WorkspaceContext 读取 taskId/workspaceId
        val withContextCommands = mutableListOf<String>()
        withContext(WorkspaceContext("ws-alpha", "task-beta")) {
            runnerWith(withContextCommands).execute(descriptor, JSONObject().put("action", "read"))
        }
        val withContextScript = runScript(withContextCommands)
        assertTrue(withContextScript.startsWith("export WMB_TASK_ID='task-beta'; export WMB_WORKSPACE_ID='ws-alpha'; export WMB_ACTIVE_JOBS='0'; d="))
        assertTrue(withContextScript.contains("/usr/local/bin/wmb-tool run 'todo'"))

        // 无上下文：回退 default/default
        val noContextCommands = mutableListOf<String>()
        runnerWith(noContextCommands).execute(descriptor, JSONObject().put("action", "read"))
        val noContextScript = runScript(noContextCommands)
        assertTrue(noContextScript.startsWith("export WMB_TASK_ID='default'; export WMB_WORKSPACE_ID='default'; export WMB_ACTIVE_JOBS='0'; d="))

        // 空白字段同样回退 default，不产生空环境变量
        val blankCommands = mutableListOf<String>()
        withContext(WorkspaceContext("   ", "")) {
            runnerWith(blankCommands).execute(descriptor, JSONObject().put("action", "read"))
        }
        assertTrue(runScript(blankCommands).startsWith("export WMB_TASK_ID='default'; export WMB_WORKSPACE_ID='default'; export WMB_ACTIVE_JOBS='0'; d="))

        // 仅任务为空时工作区仍保留
        val partialCommands = mutableListOf<String>()
        withContext(WorkspaceContext("ws-only", "")) {
            runnerWith(partialCommands).execute(descriptor, JSONObject().put("action", "read"))
        }
        assertTrue(runScript(partialCommands).startsWith("export WMB_TASK_ID='default'; export WMB_WORKSPACE_ID='ws-only'; export WMB_ACTIVE_JOBS='0'; d="))
    }

    @Test
    fun 执行器对特殊字符做shell安全引用且不进入参数文件() = runBlocking {
        val taskId = "task; echo PWNED; 'single' \"double\" \$HOME `id` \\ end"
        val workspaceId = "ws alpha; echo WS_PWNED; 'quoted' \$USER"
        val commands = mutableListOf<String>()
        withContext(WorkspaceContext(workspaceId, taskId)) {
            runnerWith(commands).execute(
                TestToolFixtures.descriptor("todo"),
                JSONObject().put("action", "write").put("items", org.json.JSONArray()),
            )
        }
        val script = runScript(commands)
        val expectedTask = "export WMB_TASK_ID=" + ContainerFiles.quote(taskId) + "; "
        val expectedWorkspace = "export WMB_WORKSPACE_ID=" + ContainerFiles.quote(workspaceId) + "; "
        val expectedJobs = "export WMB_ACTIVE_JOBS='0'; "
        assertTrue("任务标识必须使用单引号安全引用", script.contains(expectedTask))
        assertTrue("工作区标识必须使用单引号安全引用", script.contains(expectedWorkspace))
        assertTrue(script.startsWith(expectedTask + expectedWorkspace + expectedJobs + "d="))

        // 用真实 /bin/sh 执行导出的前缀，验证特殊字符不会注入命令且环境值逐字节一致
        val prefix = script.substring(0, script.indexOf("; d=") )
        val probe = ProcessBuilder(
            "/bin/sh", "-c",
            prefix + "; printf '%s\\n%s' \"\$WMB_TASK_ID\" \"\$WMB_WORKSPACE_ID\"",
        ).redirectErrorStream(true).start()
        val probeOutput = probe.inputStream.bufferedReader().use { it.readText() }
        val exit = probe.waitFor()
        assertEquals("环境导出前缀应可被 sh 正常执行", 0, exit)
        assertEquals(taskId + "\n" + workspaceId, probeOutput)

        // 任务与工作区标识不得拼进参数 JSON（参数文件只通过 base64 命令写入）
        assertTrue(commands.none { it.contains(taskId) && !it.contains("WMB_TASK_ID=") })
        assertTrue(commands.none { it.contains(workspaceId) && !it.contains("WMB_WORKSPACE_ID=") })
    }
}