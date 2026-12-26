package com.wizard.wmb.data

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.AgentTool
import com.wizard.wmb.core.agent.AgentTools
import com.wizard.wmb.core.agent.CodeModePolicy
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.ToolHost
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import com.wizard.wmb.linux.RunResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * 第七阶段：memory_search / memory_save / memory_review / memory_schema 迁到容器预置包，
 * 验证静态注册表清理、动态审批/stateChange、unprivileged 执行身份、提示词能力与 workspace_status 回归。
 */
class ContainerMemoryToolsTest {

    private val memoryTools = listOf("memory_search", "memory_save", "memory_review", "memory_schema")
    private val executor = ContainerToolExecutor { _, _ -> ToolOutcome("ok") }

    private fun fakeHost(): ToolHost = Proxy.newProxyInstance(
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

    @Test
    fun 记忆工具移出静态注册表并进入二十八个容器工具() {
        assertTrue(CodeModeRegistry.CONTAINER_TOOL_NAMES.containsAll(memoryTools))
        assertEquals(28, CodeModeRegistry.CONTAINER_TOOL_NAMES.size)
        memoryTools.forEach { name ->
            assertFalse("$name 不应再出现在静态 METADATA", CodeModeRegistry.METADATA.containsKey(name))
            assertFalse("静态状态变更表不再包含 $name", CodeModePolicy.isStateChange(name))
        }
        val staticTools = AgentTools.registry(fakeHost()).map { it.spec.name }.toSet()
        memoryTools.forEach { name -> assertFalse("$name 应已移出 Kotlin 注册表", name in staticTools) }
        assertTrue("workspace_status 仍保留在 Kotlin 注册表", "workspace_status" in staticTools)
        assertTrue("未迁移的 Kotlin 工具仍按静态表判定", CodeModePolicy.isStateChange("checkpoint"))
        assertTrue(CodeModePolicy.isStateChange("job"))
        assertTrue(CodeModePolicy.isStateChange("apk_tool"))

        // 宿主接口与实现不再保留 4 个工具入口；共享内部能力仍保留供自动记忆与工作区状态使用
        val hostMethods = ToolHost::class.java.declaredMethods.map { it.name }.toSet()
        listOf("memoryTool", "memoryStoreBatch", "memorySchemaTool").forEach {
            assertFalse("ToolHost 不应再声明 $it", it in hostMethods)
        }
        val hostImplMethods = AgentToolHost::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("AgentToolHost 不应再实现 memoryTool", "memoryTool" in hostImplMethods)
        assertFalse("AgentToolHost 不应再实现 memorySchemaTool", "memorySchemaTool" in hostImplMethods)
        listOf(
            "searchMemoriesForPrompt", "memoryStoreBatch", "readMemoryStatusOutcome",
            "purgeWorkspaceMemories", "purgeConversationMemories", "conversationMemoriesForRefinement",
        ).forEach { assertTrue("AgentToolHost 应保留 $it", it in hostImplMethods) }
    }

    @Test
    fun 记忆工具元信息审批状态变更与执行身份来自tool_json() {
        // memory_search：只读免审批，action 枚举 search/recent/status，超时 120 秒
        val searchDesc = TestToolFixtures.descriptor("memory_search")
        assertEquals("检索记忆", searchDesc.title)
        assertEquals("记忆与任务", searchDesc.group)
        assertEquals("text", searchDesc.output)
        assertEquals(120, searchDesc.timeoutSec)
        assertTrue(searchDesc.readOnly)
        assertFalse(searchDesc.stateChange)
        assertEquals("never", searchDesc.approvalMode)
        assertEquals("unprivileged", searchDesc.runAs)
        val searchProps = searchDesc.parameters.getJSONObject("properties")
        assertEquals(setOf("action", "query", "limit", "kind", "min_score"), searchProps.keys().asSequence().toSet())
        assertEquals(listOf("search", "recent", "status"), searchProps.getJSONObject("action").getJSONArray("enum").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        assertEquals(listOf("action"), searchDesc.parameters.getJSONArray("required").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        val searchTool = searchDesc.toAgentTool(executor, trusted = true)
        assertNull("只读检索免审批回调", searchTool.approvalCheck)
        assertFalse(searchTool.requiresApproval(JSONObject().put("action", "search").put("query", "偏好")))
        assertEquals("只读，无需审批", searchTool.approvalSummary)
        assertEquals(false, searchTool.stateChange)
        assertFalse(CodeModePolicy.isStateChange("memory_search", searchTool))

        // memory_save：仅 scope=global 审批；写入工作区/对话免审批；stateChange=true
        val saveDesc = TestToolFixtures.descriptor("memory_save")
        assertEquals("保存记忆", saveDesc.title)
        assertEquals(90, saveDesc.timeoutSec)
        assertFalse(saveDesc.readOnly)
        assertTrue(saveDesc.stateChange)
        assertEquals("action", saveDesc.approvalMode)
        assertEquals("scope", saveDesc.approvalParam)
        assertEquals(listOf("global"), saveDesc.approvalValues)
        assertEquals("unprivileged", saveDesc.runAs)
        val saveProps = saveDesc.parameters.getJSONObject("properties")
        assertEquals(setOf("content", "kind", "scope"), saveProps.keys().asSequence().toSet())
        assertEquals(listOf("content"), saveDesc.parameters.getJSONArray("required").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        val saveTool = saveDesc.toAgentTool(executor, trusted = true)
        assertNotNull(saveTool.approvalCheck)
        assertFalse(saveTool.requiresApproval(JSONObject().put("content", "x").put("scope", "workspace")))
        assertFalse(saveTool.requiresApproval(JSONObject().put("content", "x").put("scope", "conversation")))
        assertFalse(saveTool.requiresApproval(JSONObject().put("content", "x")))
        assertTrue(saveTool.requiresApproval(JSONObject().put("content", "x").put("scope", "global")))
        assertTrue("scope 比较大小写不敏感", saveTool.requiresApproval(JSONObject().put("content", "x").put("scope", " GLOBAL ")))
        assertEquals("按 scope 判断（global）需要用户审批", saveTool.approvalSummary)
        assertTrue(CodeModePolicy.needsApproval(saveTool, JSONObject().put("content", "x").put("scope", "global"), emptySet()))
        assertEquals(true, saveTool.stateChange)
        assertTrue(CodeModePolicy.isStateChange("memory_save", saveTool))

        // memory_review：仅 approve / delete 审批，pending / keep_local / reject 免审批
        val reviewDesc = TestToolFixtures.descriptor("memory_review")
        assertEquals("整理记忆", reviewDesc.title)
        assertEquals(90, reviewDesc.timeoutSec)
        assertFalse(reviewDesc.readOnly)
        assertTrue(reviewDesc.stateChange)
        assertEquals("action", reviewDesc.approvalMode)
        assertEquals("action", reviewDesc.approvalParam)
        assertEquals(listOf("delete", "approve"), reviewDesc.approvalValues)
        assertEquals("unprivileged", reviewDesc.runAs)
        val reviewProps = reviewDesc.parameters.getJSONObject("properties")
        assertEquals(setOf("action", "id", "limit"), reviewProps.keys().asSequence().toSet())
        assertEquals(listOf("pending", "approve", "keep_local", "reject", "delete"),
            reviewProps.getJSONObject("action").getJSONArray("enum").let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            })
        val reviewTool = reviewDesc.toAgentTool(executor, trusted = true)
        assertTrue(reviewTool.requiresApproval(JSONObject().put("action", "approve").put("id", 1)))
        assertTrue(reviewTool.requiresApproval(JSONObject().put("action", "delete").put("id", 1)))
        assertFalse(reviewTool.requiresApproval(JSONObject().put("action", "pending")))
        assertFalse(reviewTool.requiresApproval(JSONObject().put("action", "keep_local").put("id", 1)))
        assertFalse(reviewTool.requiresApproval(JSONObject().put("action", "reject").put("id", 1)))
        assertEquals("按 action 判断（delete、approve）需要用户审批", reviewTool.approvalSummary)
        assertEquals(true, reviewTool.stateChange)
        assertTrue(CodeModePolicy.isStateChange("memory_review", reviewTool))

        // memory_schema：只读免审批，300 秒超时，无参数
        val schemaDesc = TestToolFixtures.descriptor("memory_schema")
        assertEquals("查看记忆库表结构", schemaDesc.title)
        assertEquals(300, schemaDesc.timeoutSec)
        assertTrue(schemaDesc.readOnly)
        assertFalse(schemaDesc.stateChange)
        assertEquals("never", schemaDesc.approvalMode)
        assertEquals("unprivileged", schemaDesc.runAs)
        assertEquals(emptySet<String>(), schemaDesc.parameters.getJSONObject("properties").keys().asSequence().toSet())
        val schemaTool = schemaDesc.toAgentTool(executor, trusted = true)
        assertNull("表结构只读免审批回调", schemaTool.approvalCheck)
        assertFalse(schemaTool.requiresApproval(JSONObject()))
        assertEquals("只读，无需审批", schemaTool.approvalSummary)
        assertEquals(false, schemaTool.stateChange)
        assertFalse(CodeModePolicy.isStateChange("memory_schema", schemaTool))

        // 未受信任的新安装/覆盖记忆工具首次一律审批
        val untrustedSave = saveDesc.toAgentTool(executor, trusted = false)
        assertTrue(untrustedSave.requiresApproval(JSONObject().put("content", "x").put("scope", "workspace")))
        assertTrue(untrustedSave.approvalSummary!!.contains("首次调用需要用户审批"))
        val untrustedSearch = searchDesc.toAgentTool(executor, trusted = false)
        assertTrue(untrustedSearch.requiresApproval(JSONObject().put("action", "search")))

        // 非记忆工具默认 root 执行身份；未知 runAs 回退 root
        assertEquals("root", TestToolFixtures.descriptor("todo").runAs)
        val override = JSONObject(TestToolFixtures.manifest("memory_save").toString()).put("runAs", "weird")
        assertEquals("root", TestToolFixtures.descriptor("memory_save", manifestOverride = override).runAs)
    }

    @Test
    fun 动态目录中的四个记忆工具可按注册表运行并转发参数() = runBlocking {
        val calls = mutableListOf<String>()
        val dynamic = TestToolFixtures.dynamicToolSet { descriptor, args ->
            calls += descriptor.name + ":" + args.toString()
            ToolOutcome("stub:" + descriptor.name)
        }
        val registry = CodeModeRegistry(AgentTools.registry(fakeHost()), dynamicLoader = { dynamic })
        registry.refresh()
        memoryTools.forEach { assertNotNull("$it 应出现在动态注册表", registry.tool(it)) }

        val searchOutcome = registry.tool("memory_search")!!.run(
            JSONObject().put("action", "search").put("query", "偏好").put("limit", 3),
        )
        assertEquals("stub:memory_search", searchOutcome.output)
        val saveOutcome = registry.tool("memory_save")!!.run(
            JSONObject().put("content", "记住偏好").put("scope", "global").put("kind", "preference"),
        )
        assertEquals("stub:memory_save", saveOutcome.output)
        val reviewOutcome = registry.tool("memory_review")!!.run(
            JSONObject().put("action", "pending").put("limit", 4),
        )
        assertEquals("stub:memory_review", reviewOutcome.output)
        val schemaOutcome = registry.tool("memory_schema")!!.run(JSONObject())
        assertEquals("stub:memory_schema", schemaOutcome.output)

        assertEquals(4, calls.size)
        assertTrue(calls[0].startsWith("memory_search:") && calls[0].contains("\"query\":\"偏好\""))
        assertTrue(calls[1].startsWith("memory_save:") && calls[1].contains("\"scope\":\"global\""))
        assertTrue(calls[2].startsWith("memory_review:") && calls[2].contains("\"action\":\"pending\""))
        assertTrue(calls[3].startsWith("memory_schema:"))
    }

    @Test
    fun 提示词仅凭容器工具名也输出长期记忆规则() {
        val prompt = AgentPromptBuilder().build(
            AgentPromptContext(model = "test-model", toolNames = memoryTools.toSet()),
        )
        assertTrue(prompt.text.contains("长期记忆分三级"))
        assertTrue(prompt.text.contains("先用 memory_search 检索"))
        assertTrue(prompt.text.contains("待审批提升用 memory_review 查看"))
        // 没有任何相关工具时不输出长期记忆规则
        val empty = AgentPromptBuilder().build(AgentPromptContext(model = "test-model", toolNames = emptySet()))
        assertFalse(empty.text.contains("长期记忆分三级"))
    }

    @Test
    fun 工作区状态与记忆状态输出保持回归格式() {
        val five = formatMemoryStatusReport(listOf("2", "3", "4", "1", "9"))
        assertEquals(
            "容器记忆库已连接：PostgreSQL + pgvector。对话级 2 条，工作区级 3 条，全局级 4 条；" +
                "当前上下文可用 9 条，待审批全局提升 1 条。\n" +
                "容器内连接：psql -h /tmp -p 54329 -U postgres -d wizard_memory" +
                "（仅本机 Unix socket 可用，外部不可连；本机受信任连接，未配置密码，不要在记忆或日志里记录口令）",
            five,
        )
        // 缺少可见条数列时沿用对话 + 工作区 + 全局的求和兜底
        val fallback = formatMemoryStatusReport(listOf("2", "3", "4", "1"))
        assertTrue(fallback.contains("当前上下文可用 9 条，待审批全局提升 1 条"))
        val empty = formatMemoryStatusReport(emptyList())
        assertTrue(empty.contains("对话级 0 条，工作区级 0 条，全局级 0 条；当前上下文可用 0 条，待审批全局提升 0 条"))

        // workspace_status 仍在静态注册表，只读免审批，并能转发到宿主 workspaceStatus
        val calls = mutableListOf<String>()
        val host = Proxy.newProxyInstance(
            ToolHost::class.java.classLoader,
            arrayOf(ToolHost::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "toString" -> "RecordingHost"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> false
                else -> {
                    calls += method.name + ":" + (args?.firstOrNull()?.toString() ?: "")
                    ToolOutcome("status-ok")
                }
            }
        } as ToolHost
        val workspace = AgentTools.registry(host).first { it.spec.name == "workspace_status" }
        assertFalse(workspace.requiresApproval(JSONObject()))
        assertEquals(emptySet<String>(), workspace.spec.parameters.getJSONObject("properties").keys().asSequence().toSet())
        val outcome = runBlocking { workspace.run(JSONObject()) }
        assertEquals("status-ok", outcome.output)
        assertTrue(calls.any { it.startsWith("workspaceStatus:") })
    }

    @Test
    fun 执行器按runAs选择普通用户身份且参数准备清理仍走普通执行器() = runBlocking {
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
        )

        val save = runner.execute(TestToolFixtures.descriptor("memory_save"), JSONObject().put("content", "记住偏好"))
        assertFalse(save.isError)
        assertEquals("ok", save.output)
        assertTrue("参数文件写入与临时目录清理走普通执行器", normal.any { it.contains("base64 -d") })
        assertTrue(normal.any { it.startsWith("rm -rf ") })
        assertTrue("普通执行器不应执行 wmb-tool run", normal.none { it.contains("/usr/local/bin/wmb-tool run ") })
        assertEquals(1, unprivileged.size)
        assertTrue(unprivileged.single().contains("/usr/local/bin/wmb-tool run 'memory_save'"))
        assertTrue(unprivileged.single().startsWith("export WMB_TASK_ID='default'; export WMB_WORKSPACE_ID='default'; d="))

        // root 工具（todo）仍走普通执行器
        val normalBefore = normal.size
        val todo = runner.execute(TestToolFixtures.descriptor("todo"), JSONObject().put("action", "read"))
        assertFalse(todo.isError)
        assertTrue(normal.drop(normalBefore).any { it.contains("/usr/local/bin/wmb-tool run 'todo'") })
        assertEquals("root 工具不触碰 unprivileged 执行器", 1, unprivileged.size)

        // 四个记忆包都声明 unprivileged
        memoryTools.forEach { name ->
            assertEquals(name, "unprivileged", TestToolFixtures.descriptor(name).runAs)
        }
        // 元数据工具类 AgentTool 的 stateChange 可空兜底：动态声明优先于静态表
        val dynamicSet = TestToolFixtures.dynamicToolSet()
        val dynamicSave: AgentTool = dynamicSet.tools.first { it.spec.name == "memory_save" }
        assertTrue(CodeModePolicy.isStateChange("memory_save", dynamicSave))
        assertFalse(CodeModePolicy.isStateChange("memory_save", dynamicSet.tools.first { it.spec.name == "memory_search" }))
        assertFalse(CodeModePolicy.isStateChange("memory_save"))
    }
}
