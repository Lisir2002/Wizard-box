package com.wizard.wmb.data

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.AgentTools
import com.wizard.wmb.core.agent.CodeModePolicy
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.ContainerFiles
import com.wizard.wmb.core.agent.ToolHost
import com.wizard.wmb.core.agent.ToolOutcome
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
 * 第八阶段：checkpoint / workspace_status 迁移到容器预置包，
 * 验证静态注册表清理、动态审批/stateChange、运行身份与 WMB_ACTIVE_JOBS 注入。
 */
class ContainerWorkspaceToolsTest {

    private val workspaceTools = listOf("checkpoint", "workspace_status")
    private val executor = ContainerToolExecutor { _, _ -> ToolOutcome("ok") }

    @Test
    fun 检查点与工作区状态移出静态注册表与宿主接口并进入三十个容器工具() {
        assertTrue(CodeModeRegistry.CONTAINER_TOOL_NAMES.containsAll(workspaceTools))
        assertEquals(45, CodeModeRegistry.CONTAINER_TOOL_NAMES.size)
        workspaceTools.forEach { name ->
            assertFalse("$name 不应再出现在静态 METADATA", CodeModeRegistry.METADATA.containsKey(name))
        }
        val staticTools = AgentTools.registry(fakeHost()).map { it.spec.name }.toSet()
        workspaceTools.forEach { name ->
            assertFalse("$name 应已移出 Kotlin 注册表", name in staticTools)
        }
        assertTrue("job 仍保留在 Kotlin 注册表", "job" in staticTools)
        assertTrue("checkpoint 保留在静态状态变更表供兼容判定", CodeModePolicy.isStateChange("checkpoint"))
        assertFalse("workspace_status 不进入静态状态变更表", CodeModePolicy.isStateChange("workspace_status"))

        val hostMethods = ToolHost::class.java.declaredMethods.map { it.name }.toSet()
        listOf("checkpointTool", "workspaceStatus").forEach {
            assertFalse("ToolHost 不应再声明 $it", it in hostMethods)
        }
        assertTrue("ToolHost 应声明 activeJobCount", "activeJobCount" in hostMethods)
        assertTrue("ToolHost.activeJobCount 应有默认 0 实现", ToolHost::class.java.getMethod("activeJobCount").isDefault)
        val hostImplMethods = AgentToolHost::class.java.declaredMethods.map { it.name }.toSet()
        listOf("checkpointTool", "workspaceStatus", "createCheckpointSnapshot", "listCheckpoints", "restoreCheckpoint", "readTodoSummary").forEach {
            assertFalse("AgentToolHost 不应再实现 $it", it in hostImplMethods)
        }
        assertTrue("AgentToolHost 应提供 activeJobCount", "activeJobCount" in hostImplMethods)
    }

    @Test
    fun 检查点与工作区状态元信息审批与运行身份来自tool_json() {
        // checkpoint：action 模式仅 restore 需要审批；stateChange=true；保持默认 root 身份
        val checkpointDesc = TestToolFixtures.descriptor("checkpoint")
        assertEquals("工作区快照", checkpointDesc.title)
        assertEquals("记忆与任务", checkpointDesc.group)
        assertEquals("text", checkpointDesc.output)
        assertEquals(420, checkpointDesc.timeoutSec)
        assertFalse(checkpointDesc.readOnly)
        assertTrue(checkpointDesc.stateChange)
        assertEquals("action", checkpointDesc.approvalMode)
        assertEquals("action", checkpointDesc.approvalParam)
        assertEquals(listOf("restore"), checkpointDesc.approvalValues)
        assertEquals("root", checkpointDesc.runAs)
        val cpProps = checkpointDesc.parameters.getJSONObject("properties")
        assertEquals(setOf("action", "id", "note"), cpProps.keys().asSequence().toSet())
        assertEquals(listOf("create", "list", "restore"), cpProps.getJSONObject("action").getJSONArray("enum").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        assertEquals(listOf("action"), checkpointDesc.parameters.getJSONArray("required").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        val checkpoint = checkpointDesc.toAgentTool(executor, trusted = true)
        assertNotNull("checkpoint 需要审批回调", checkpoint.approvalCheck)
        assertTrue("restore 需要审批", checkpoint.requiresApproval(JSONObject().put("action", "restore")))
        assertFalse("list 不应需要审批", checkpoint.requiresApproval(JSONObject().put("action", "list")))
        assertFalse("create 不应需要审批", checkpoint.requiresApproval(JSONObject().put("action", "create")))
        assertEquals("按 action 判断（restore）需要用户审批", checkpoint.approvalSummary)
        assertEquals(true, checkpoint.stateChange)
        assertTrue("checkpoint 状态变更由 tool.json 声明", CodeModePolicy.isStateChange("checkpoint", checkpoint))
        assertTrue(CodeModePolicy.needsApproval(checkpoint, JSONObject().put("action", "restore"), emptySet()))
        assertFalse(CodeModePolicy.needsApproval(checkpoint, JSONObject().put("action", "create"), emptySet()))

        // workspace_status：只读免审批；stateChange=false；以普通用户身份查询 PostgreSQL
        val statusDesc = TestToolFixtures.descriptor("workspace_status")
        assertEquals("工作区状态", statusDesc.title)
        assertEquals("记忆与任务", statusDesc.group)
        assertEquals("text", statusDesc.output)
        assertEquals(180, statusDesc.timeoutSec)
        assertTrue(statusDesc.readOnly)
        assertFalse(statusDesc.stateChange)
        assertEquals("never", statusDesc.approvalMode)
        assertEquals("unprivileged", statusDesc.runAs)
        assertEquals(emptySet<String>(), statusDesc.parameters.getJSONObject("properties").keys().asSequence().toSet())
        val status = statusDesc.toAgentTool(executor, trusted = true)
        assertNull("workspace_status 免审批回调", status.approvalCheck)
        assertFalse("workspace_status 不应需要审批", status.requiresApproval(JSONObject()))
        assertEquals("只读，无需审批", status.approvalSummary)
        assertEquals(false, status.stateChange)
        assertFalse(CodeModePolicy.needsApproval(status, JSONObject(), emptySet()))
        assertFalse(CodeModePolicy.isStateChange("workspace_status", status))
    }

    @Test
    fun 容器执行器注入当前后台任务数并安全引用且按运行身份选择执行器() = runBlocking {
        val normal = mutableListOf<String>()
        val unprivileged = mutableListOf<String>()
        fun result(command: String): RunResult = if (command.contains("/usr/local/bin/wmb-tool run ")) {
            RunResult("__WMB_EXIT__0\n__WMB_OUT__\nok\n__WMB_ERR__\n", 0)
        } else {
            RunResult("", 0)
        }
        val runner = ContainerToolRunner(
            runCommand = { command, _ -> normal += command; result(command) },
            runUnprivilegedCommand = { command, _ -> unprivileged += command; result(command) },
            activeJobCount = { 4 },
        )
        val taskId = "task; echo PWNED; 'single' \$HOME"
        val workspaceId = "ws alpha; echo WS_PWNED; 'quoted'"
        withContext(WorkspaceContext(workspaceId, taskId)) {
            val checkpoint = runner.execute(
                TestToolFixtures.descriptor("checkpoint"),
                JSONObject().put("action", "list"),
            )
            assertFalse(checkpoint.isError)
            val status = runner.execute(TestToolFixtures.descriptor("workspace_status"), JSONObject())
            assertFalse(status.isError)
        }

        fun runScript(commands: List<String>): String {
            val script = commands.last { it.contains("/usr/local/bin/wmb-tool run ") }
            return script.substringAfter("export ").let { "export $it" }
        }

        val checkpointScript = runScript(normal)
        assertTrue(checkpointScript.contains("export WMB_TASK_ID=" + ContainerFiles.quote(taskId) + "; "))
        assertTrue(checkpointScript.contains("export WMB_WORKSPACE_ID=" + ContainerFiles.quote(workspaceId) + "; "))
        assertTrue("checkpoint 必须注入 WMB_ACTIVE_JOBS", checkpointScript.contains("export WMB_ACTIVE_JOBS='4'; "))
        assertTrue(checkpointScript.contains("/usr/local/bin/wmb-tool run 'checkpoint'"))

        // workspace_status 声明 unprivileged，走普通用户执行器，同样收到 activeJobs 环境变量
        assertEquals(1, unprivileged.size)
        val statusScript = runScript(unprivileged)
        assertTrue(statusScript.contains("export WMB_ACTIVE_JOBS='4'; "))
        assertTrue(statusScript.contains("/usr/local/bin/wmb-tool run 'workspace_status'"))
        assertTrue("普通执行器不应执行 workspace_status", normal.none { it.contains("run 'workspace_status'") })

        // 负值钳制为 0，避免工具读到非法计数
        val clamped = mutableListOf<String>()
        val clampedRunner = ContainerToolRunner(
            runCommand = { command, _ -> clamped += command; result(command) },
            runUnprivilegedCommand = { command, _ -> clamped += command; result(command) },
            activeJobCount = { -2 },
        )
        clampedRunner.execute(TestToolFixtures.descriptor("checkpoint"), JSONObject().put("action", "list"))
        assertTrue(runScript(clamped).contains("export WMB_ACTIVE_JOBS='0'; "))
    }

    private fun fakeHost(): ToolHost = java.lang.reflect.Proxy.newProxyInstance(
        ToolHost::class.java.classLoader,
        arrayOf(ToolHost::class.java),
    ) { proxy, method, _ ->
        when (method.name) {
            "toString" -> "FakeHost"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> false
            else -> ToolOutcome("ok")
        }
    } as ToolHost
}
