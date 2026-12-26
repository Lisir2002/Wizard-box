package com.wizard.wmb.core.agent

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import com.wizard.wmb.data.ContainerToolCatalog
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
 * 第二、四、五阶段迁移到容器工具包的「网络与数据」工具：
 * 静态注册表/策略表已移除，元信息、审批与超时来自 tool.json。
 */
class ContainerNetworkToolsTest {

    @Test
    fun 提示词包含大输出处理规则() {
        val prompt = AgentPromptBuilder().build(
            AgentPromptContext(
                model = "test-model",
                toolNames = setOf("shell", "extract_data", "scratch", "web_fetch", "web_search"),
                scratchPath = "/root/.wizard/scratch/task-1",
            ),
        )
        assertTrue(prompt.sectionIds.contains("context-memory"))
        assertTrue(prompt.text.contains("extract_data"))
        assertTrue(prompt.text.contains("少量内容"))
        // 同时提供 web_fetch 与 web_search 时，应输出网页抓取、搜索与调研协作能力说明
        assertTrue(prompt.text.contains("web_fetch"))
        assertTrue(prompt.text.contains("web_search"))
    }

    @Test
    fun 网络与数据工具已移出静态注册表和元信息表并进入容器工具目录() {
        val names = setOf("extract_data", "http_request", "download_file", "web_fetch", "web_search")
        assertTrue(CodeModeRegistry.CONTAINER_TOOL_NAMES.containsAll(names))
        assertEquals(35, CodeModeRegistry.CONTAINER_TOOL_NAMES.size)
        names.forEach { name ->
            assertFalse("$name 不应再出现在静态 METADATA", CodeModeRegistry.METADATA.containsKey(name))
        }
        assertFalse("静态状态变更表不再包含 download_file", CodeModePolicy.isStateChange("download_file"))
        assertFalse(CodeModePolicy.isStateChange("http_request"))
        assertFalse(CodeModePolicy.isStateChange("extract_data"))
        assertFalse("静态状态变更表不再包含 web_fetch", CodeModePolicy.isStateChange("web_fetch"))
        assertFalse("静态状态变更表不再包含 web_search", CodeModePolicy.isStateChange("web_search"))
    }

    @Test
    fun 网络与数据工具元信息审批与超时来自tool_json() {
        val extract = TestToolFixtures.descriptor("extract_data")
        assertEquals("网页与数据", extract.group)
        assertEquals("python3", extract.runtime)
        assertEquals(60, extract.timeoutSec)
        assertTrue(extract.readOnly)
        assertFalse(extract.stateChange)
        assertEquals("never", extract.approvalMode)
        assertEquals("text", extract.output)
        assertEquals("提取网页数据", extract.title)

        val http = TestToolFixtures.descriptor("http_request")
        assertEquals("网页与数据", http.group)
        assertEquals(70, http.timeoutSec)
        assertFalse(http.readOnly)
        assertFalse(http.stateChange)
        assertEquals("always", http.approvalMode)
        assertEquals("text", http.output)
        val httpProps = http.parameters.getJSONObject("properties")
        listOf("url", "method", "body", "headers").forEach { assertTrue("http_request 缺少参数 $it", httpProps.has(it)) }
        assertFalse("http_request 不能有敏感 Cookie 透传参数", httpProps.has("cookie") || httpProps.has("cookies"))

        val download = TestToolFixtures.descriptor("download_file")
        assertEquals("网页与数据", download.group)
        assertEquals(100, download.timeoutSec)
        assertFalse(download.readOnly)
        assertTrue(download.stateChange)
        assertEquals("always", download.approvalMode)
        assertEquals("text", download.output)
        val downloadProps = download.parameters.getJSONObject("properties")
        listOf("url", "path", "overwrite").forEach { assertTrue("download_file 缺少参数 $it", downloadProps.has(it)) }

        val webFetch = TestToolFixtures.descriptor("web_fetch")
        assertEquals("网页与数据", webFetch.group)
        assertEquals("python3", webFetch.runtime)
        assertEquals("抓取网页正文", webFetch.title)
        assertEquals(100, webFetch.timeoutSec)
        assertEquals(true, webFetch.readOnly)
        assertFalse(webFetch.stateChange)
        assertEquals("never", webFetch.approvalMode)
        assertEquals("text", webFetch.output)
        val webFetchProps = webFetch.parameters.getJSONObject("properties")
        listOf("url", "query", "offset", "max_chars").forEach {
            assertTrue("web_fetch 缺少参数 $it", webFetchProps.has(it))
        }
        assertFalse("web_fetch 不能有敏感 Cookie 透传参数", webFetchProps.has("cookie") || webFetchProps.has("cookies"))
        assertEquals(listOf("url"), webFetch.parameters.getJSONArray("required").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })

        val webSearch = TestToolFixtures.descriptor("web_search")
        assertEquals("网页与数据", webSearch.group)
        assertEquals("python3", webSearch.runtime)
        assertEquals("网页搜索", webSearch.title)
        assertEquals(300, webSearch.timeoutSec)
        assertEquals(true, webSearch.readOnly)
        assertFalse(webSearch.stateChange)
        assertEquals("never", webSearch.approvalMode)
        assertEquals("json", webSearch.output)
        val webSearchProps = webSearch.parameters.getJSONObject("properties")
        listOf(
            "query", "engine", "limit", "objective", "queries", "site", "allowed_sites",
            "exclude_sites", "fetch_top", "time_range", "published_after", "published_before",
            "depth", "max_chars", "github_type",
        ).forEach { assertTrue("web_search 缺少参数 $it", webSearchProps.has(it)) }
        assertFalse("web_search 不能有敏感 Cookie 透传参数", webSearchProps.has("cookie") || webSearchProps.has("cookies"))
        assertEquals(listOf("query"), webSearch.parameters.getJSONArray("required").let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        })

        val runner = ContainerToolExecutor { _, _ -> ToolOutcome("stub") }
        val extractTool = extract.toAgentTool(runner, trusted = true)
        assertNull(extractTool.approvalCheck)
        assertFalse(extractTool.requiresApproval(JSONObject().put("path", "a.json").put("action", "summary")))
        val httpTool = http.toAgentTool(runner, trusted = true)
        assertNotNull(httpTool.approvalCheck)
        assertTrue(httpTool.requiresApproval(JSONObject().put("url", "https://example.com/")))
        val downloadTool = download.toAgentTool(runner, trusted = true)
        assertNotNull(downloadTool.approvalCheck)
        assertTrue(downloadTool.requiresApproval(JSONObject().put("url", "https://example.com/").put("path", "a.bin")))
        val fetchTool = webFetch.toAgentTool(runner, trusted = true)
        assertNull("受信任只读 web_fetch 无需审批回调", fetchTool.approvalCheck)
        assertFalse(fetchTool.requiresApproval(JSONObject().put("url", "https://example.com/article")))
        assertEquals("只读，无需审批", fetchTool.approvalSummary)
        assertEquals(false, fetchTool.stateChange)
        assertNotNull(webFetch.toAgentTool(runner, trusted = false).approvalCheck)
        val searchTool = webSearch.toAgentTool(runner, trusted = true)
        assertNull("受信任只读 web_search 无需审批回调", searchTool.approvalCheck)
        assertFalse(searchTool.requiresApproval(JSONObject().put("query", "rust async")))
        assertEquals("只读，无需审批", searchTool.approvalSummary)
        assertEquals(false, searchTool.stateChange)
        assertNotNull(webSearch.toAgentTool(runner, trusted = false).approvalCheck)
        // 未受信任的只读 extract_data 首次也要审批
        val untrusted = extract.toAgentTool(runner, trusted = false)
        assertTrue(CodeModePolicy.needsApproval(untrusted, JSONObject().put("path", "a.json").put("action", "summary"), emptySet()))
        assertFalse(CodeModePolicy.needsApproval(untrusted, JSONObject().put("path", "a.json").put("action", "summary"), setOf("extract_data")))
    }

    @Test
    fun 冷启动缺少容器工具目录时网络与数据工具返回明确原因() = runBlocking {
        val registry = CodeModeRegistry(
            listOf(),
            dynamicLoader = { DynamicToolSet(error = "容器工具运行时 wmb-tool 尚未就绪") },
        )
        assertNotNull(registry.refresh())
        listOf("extract_data", "http_request", "download_file", "web_fetch", "web_search").forEach { name ->
            assertNull("冷启动时 $name 不在静态注册表", registry.tool(name))
        }
        val result = CodeModeSandbox().execute(
            """tools.extract_data({action: "summary", path: "a.json"});""",
            registry,
            CodeProgressTracker(),
            null,
        ) { _, _ -> ToolOutcome("unused") }
        assertTrue(result.isError)
        assertTrue(result.output.contains("没有名为 extract_data 的工具"))
        assertTrue(result.output.contains("容器工具目录暂不可用"))
        assertTrue(result.output.contains("wmb-tool 尚未就绪"))
        val fetchResult = CodeModeSandbox().execute(
            """tools.web_fetch({url: "https://example.com/article"});""",
            registry,
            CodeProgressTracker(),
            null,
        ) { _, _ -> ToolOutcome("unused") }
        assertTrue(fetchResult.isError)
        assertTrue(fetchResult.output.contains("没有名为 web_fetch 的工具"))
        assertTrue(fetchResult.output.contains("容器工具目录暂不可用"))
        val searchResult = CodeModeSandbox().execute(
            """tools.web_search({query: "rust async"});""",
            registry,
            CodeProgressTracker(),
            null,
        ) { _, _ -> ToolOutcome("unused") }
        assertTrue(searchResult.isError)
        assertTrue(searchResult.output.contains("没有名为 web_search 的工具"))
        assertTrue(searchResult.output.contains("容器工具目录暂不可用"))
    }
}
