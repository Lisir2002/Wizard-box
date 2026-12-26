package com.wizard.wmb.core.agent

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import com.wizard.wmb.data.ContainerToolExecutor
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第三阶段迁移到容器工具包的文件/命令类工具：
 * 静态注册表与策略表已移除，元信息、审批与超时来自 tool.json。
 */
class ContainerFileToolsTest {

    private val writeTools = listOf("edit_file", "apply_patch", "make_dir", "copy_path", "move_path", "chmod_path")
    private val readTools = listOf("find_files", "stat_path", "diff_file")
    private val migrated = writeTools + readTools

    @Test
    fun 文件与命令工具全部移出静态注册表与元信息表() {
        assertTrue(CodeModeRegistry.CONTAINER_TOOL_NAMES.containsAll(migrated))
        assertEquals(45, CodeModeRegistry.CONTAINER_TOOL_NAMES.size)
        migrated.forEach { name ->
            assertFalse("$name 不应再出现在静态 METADATA", CodeModeRegistry.METADATA.containsKey(name))
            assertFalse("静态状态变更表不再包含 $name", CodeModePolicy.isStateChange(name))
        }
        assertTrue("未迁移的 Kotlin 工具仍按静态表判定", CodeModePolicy.isStateChange("job"))
        assertFalse("已迁移的 apk_tool 不再留在静态状态变更表", CodeModePolicy.isStateChange("apk_tool"))
        assertTrue(CodeModePolicy.isStateChange("checkpoint"))
    }

    @Test
    fun 写类文件工具元信息与审批来自tool_json() {
        val expectations = mapOf(
            "edit_file" to (60 to "编辑文件"),
            "apply_patch" to (90 to "应用补丁"),
            "make_dir" to (60 to "创建文件夹"),
            "copy_path" to (60 to "复制文件或文件夹"),
            "move_path" to (60 to "移动或重命名"),
            "chmod_path" to (60 to "修改文件权限"),
        )
        val runner = ContainerToolExecutor { _, _ -> ToolOutcome("stub") }
        expectations.forEach { (name, pair) ->
            val descriptor = TestToolFixtures.descriptor(name)
            assertEquals("文件", descriptor.group)
            assertEquals("python3", descriptor.runtime)
            assertEquals("text", descriptor.output)
            assertEquals(name, descriptor.name)
            assertEquals(pair.second, descriptor.title)
            assertEquals(pair.first, descriptor.timeoutSec)
            assertFalse("$name readOnly", descriptor.readOnly)
            assertTrue("$name stateChange", descriptor.stateChange)
            assertEquals("$name approval", "always", descriptor.approvalMode)
            val tool = descriptor.toAgentTool(runner, trusted = true)
            assertNotNull("$name 每次需要审批", tool.approvalCheck)
            assertTrue(tool.requiresApproval(JSONObject()))
            assertEquals("每次调用都需要用户审批", tool.approvalSummary)
            assertEquals(true, tool.stateChange)
            assertTrue(CodeModePolicy.needsApproval(tool, JSONObject(), emptySet()))
            assertFalse(CodeModePolicy.needsApproval(tool, JSONObject(), setOf(name)))
        }
        val expectedProps = mapOf(
            "edit_file" to listOf("path", "old_text", "new_text", "replace_all"),
            "apply_patch" to listOf("patch"),
            "make_dir" to listOf("path"),
            "copy_path" to listOf("source", "destination", "recursive"),
            "move_path" to listOf("source", "destination"),
            "chmod_path" to listOf("path", "mode", "recursive"),
        )
        expectedProps.forEach { (name, props) ->
            val params = TestToolFixtures.descriptor(name).parameters
            val actual = params.getJSONObject("properties")
            props.forEach { assertTrue("$name 缺少参数 $it", actual.has(it)) }
            assertTrue("$name 没有 required 声明", params.optJSONArray("required") != null)
        }
        assertEquals(
            listOf("path", "old_text", "new_text"),
            TestToolFixtures.descriptor("edit_file").parameters.getJSONArray("required").let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            },
        )
    }

    @Test
    fun 只读文件工具元信息与免审批来自tool_json() {
        val expectations = mapOf(
            "find_files" to (90 to "查找文件"),
            "stat_path" to (60 to "查看路径信息"),
            "diff_file" to (90 to "文件差异"),
        )
        val runner = ContainerToolExecutor { _, _ -> ToolOutcome("stub") }
        expectations.forEach { (name, pair) ->
            val descriptor = TestToolFixtures.descriptor(name)
            assertEquals("文件", descriptor.group)
            assertEquals("text", descriptor.output)
            assertEquals(pair.second, descriptor.title)
            assertEquals(pair.first, descriptor.timeoutSec)
            assertTrue("$name readOnly", descriptor.readOnly)
            assertFalse("$name stateChange", descriptor.stateChange)
            assertEquals("$name approval", "never", descriptor.approvalMode)
            val tool = descriptor.toAgentTool(runner, trusted = true)
            assertNull("$name 受信任只读无需审批回调", tool.approvalCheck)
            assertFalse(tool.requiresApproval(JSONObject()))
            assertEquals("只读，无需审批", tool.approvalSummary)
            assertEquals(false, tool.stateChange)
        }
        val find = TestToolFixtures.descriptor("find_files")
        val findProps = find.parameters.getJSONObject("properties")
        listOf("pattern", "path", "type", "max_depth", "include_hidden", "max_results").forEach {
            assertTrue("find_files 缺少参数 $it", findProps.has(it))
        }
        assertEquals(listOf("pattern"), find.parameters.getJSONArray("required").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })
        val stat = TestToolFixtures.descriptor("stat_path")
        assertTrue(stat.parameters.getJSONObject("properties").has("path"))
        val diff = TestToolFixtures.descriptor("diff_file")
        val diffProps = diff.parameters.getJSONObject("properties")
        listOf("path", "other", "checkpoint", "context", "offset", "max_lines").forEach {
            assertTrue("diff_file 缺少参数 $it", diffProps.has(it))
        }
        assertNull("diff_file 所有参数可选", diff.parameters.optJSONArray("required"))
    }

    @Test
    fun 未受信任的只读文件工具首次调用仍需审批() {
        val runner = ContainerToolExecutor { _, _ -> ToolOutcome("stub") }
        val findUntrusted = TestToolFixtures.descriptor("find_files").toAgentTool(runner, trusted = false)
        assertNotNull(findUntrusted.approvalCheck)
        assertTrue(CodeModePolicy.needsApproval(findUntrusted, JSONObject().put("pattern", "*.kt"), emptySet()))
        assertFalse(CodeModePolicy.needsApproval(findUntrusted, JSONObject().put("pattern", "*.kt"), setOf("find_files")))
        val desc = TestToolFixtures.descriptor("find_files")
        val stat = TestToolFixtures.descriptor("stat_path").toAgentTool(runner, trusted = true)
        assertFalse(CodeModePolicy.isStateChange("stat_path", stat))
        assertFalse(CodeModePolicy.isStateChange("diff_file", TestToolFixtures.descriptor("diff_file").toAgentTool(runner, trusted = true)))
        writeTools.forEach { name ->
            assertTrue("$name 状态变更", CodeModePolicy.isStateChange(name, TestToolFixtures.descriptor(name).toAgentTool(runner, trusted = true)))
        }
        assertEquals(false, desc.stateChange)
    }

    @Test
    fun 提示词保留diff_file与文件工具能力说明() {
        val prompt = AgentPromptBuilder().build(
            AgentPromptContext(
                model = "test-model",
                toolNames = setOf("checkpoint", "diff_file", "edit_file", "find_files"),
                scratchPath = "/root/.wizard/scratch/task-1",
            ),
        )
        assertTrue(prompt.text.contains("修改重要文件或高风险改动前先创建 checkpoint"))
        assertTrue(prompt.text.contains("对比改动用 diff_file"))
        assertTrue(prompt.text.contains("局部调整优先使用编辑工具"))
    }

    @Test
    fun 冷启动缺少容器工具目录时文件工具返回明确原因() = runBlocking {
        val registry = CodeModeRegistry(
            listOf(),
            dynamicLoader = { DynamicToolSet(error = "容器工具运行时 wmb-tool 尚未就绪") },
        )
        assertNotNull(registry.refresh())
        migrated.forEach { name -> assertNull("冷启动时 $name 不在静态注册表", registry.tool(name)) }
        val result = CodeModeSandbox().execute(
            """tools.edit_file({path: "a.txt", old_text: "a", new_text: "b"});""",
            registry,
            CodeProgressTracker(),
            null,
        ) { _, _ -> ToolOutcome("unused") }
        assertTrue(result.isError)
        assertTrue(result.output.contains("没有名为 edit_file 的工具"))
        assertTrue(result.output.contains("容器工具目录暂不可用"))
        assertTrue(result.output.contains("wmb-tool 尚未就绪"))
    }
}
