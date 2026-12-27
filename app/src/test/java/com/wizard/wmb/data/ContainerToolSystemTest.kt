package com.wizard.wmb.data

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.AgentTool
import com.wizard.wmb.core.agent.AgentTools
import com.wizard.wmb.core.agent.CodeModePolicy
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.CodeModeSandbox
import com.wizard.wmb.core.agent.CodeModeTools
import com.wizard.wmb.core.agent.CodeProgressTracker
import com.wizard.wmb.core.agent.DynamicToolSet
import com.wizard.wmb.core.agent.ToolHost
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.model.AiToolSpec
import com.wizard.wmb.linux.RunResult
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * 容器原生工具体系（wmb-tool + tool.json）的宿主编排单测：
 * 目录解析、动态注册表合并/刷新、审批与 stateChange、Code Mode 调用与执行器输出协议。
 */
class ContainerToolSystemTest {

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

    private fun catalog(
        listProvider: suspend () -> ContainerToolListResult,
        executor: ContainerToolExecutor = ContainerToolExecutor { _, _ -> ToolOutcome("stub") },
        trustProvider: (ContainerToolDescriptor) -> Boolean = { true },
        diagnostic: () -> String? = { null },
    ): ContainerToolCatalog = ContainerToolCatalog(listProvider, executor, trustProvider, diagnostic)

    private fun staticTool(name: String): AgentTool = AgentTool(
        spec = AiToolSpec(
            name = name,
            title = name,
            description = "静态宿主工具 $name",
            parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        run = { ToolOutcome("static:" + name) },
    )

    // ---------- 目录解析 ----------

    @Test
    fun 预置目录解析出四十七个容器工具且元信息来自tool_json() = runBlocking {
        val loaded = catalog({ ContainerToolListResult(TestToolFixtures.preloadListJson(), 0) }).load()
        assertNull(loaded.error)
        assertEquals(TestToolFixtures.preloadNames.toSet(), loaded.tools.map { it.spec.name }.toSet())
        assertEquals(TestToolFixtures.preloadNames.toSet(), loaded.metas.keys)
        val tools = loaded.tools.associateBy { it.spec.name }
        val metas = loaded.metas

        val read = tools.getValue("read_file")
        assertEquals("读取文件", read.spec.title)
        assertTrue(read.spec.parameters.getJSONObject("properties").has("offset"))
        assertTrue(read.spec.parameters.getJSONObject("properties").has("limit"))
        assertTrue(read.spec.parameters.getJSONArray("required").let { arr -> (0 until arr.length()).any { arr.optString(it) == "path" } })
        assertEquals(false, read.needsApproval)
        assertNull("受信任只读工具不需要审批回调", read.approvalCheck)
        assertEquals(false, read.stateChange)
        assertEquals("只读，无需审批", read.approvalSummary)

        val list = tools.getValue("list_dir")
        val listProps = list.spec.parameters.getJSONObject("properties")
        listOf("path", "recursive", "max_depth", "limit").forEach { assertTrue("list_dir 缺少参数 $it", listProps.has(it)) }
        assertNull(list.approvalCheck)

        val search = tools.getValue("search_files")
        val searchProps = search.spec.parameters.getJSONObject("properties")
        listOf("pattern", "path", "glob", "regex", "ignore_case", "include_hidden", "max_results").forEach {
            assertTrue("search_files 缺少参数 $it", searchProps.has(it))
        }
        assertNull(search.approvalCheck)

        val shell = tools.getValue("shell")
        assertTrue("shell 每次调用都需要审批", shell.requiresApproval(JSONObject().put("command", "echo hi")))
        assertEquals(true, shell.stateChange)
        assertEquals("每次调用都需要用户审批", shell.approvalSummary)
        assertNotNull(shell.approvalCheck)

        val write = tools.getValue("write_file")
        assertTrue(write.requiresApproval(JSONObject().put("path", "a.txt").put("content", "x")))
        assertEquals(true, write.stateChange)

        val listTools = tools.getValue("list_tools")
        assertEquals(false, listTools.stateChange)
        assertNull(listTools.approvalCheck)

        val extractData = tools.getValue("extract_data")
        val extractProps = extractData.spec.parameters.getJSONObject("properties")
        listOf("action", "path", "key", "script", "offset", "limit").forEach {
            assertTrue("extract_data 缺少参数 $it", extractProps.has(it))
        }
        assertFalse(extractData.requiresApproval(JSONObject().put("action", "summary").put("path", "a.json")))
        assertNull("只读工具不需要审批回调", extractData.approvalCheck)
        assertEquals(false, extractData.stateChange)
        assertEquals("只读，无需审批", extractData.approvalSummary)

        val httpRequest = tools.getValue("http_request")
        val httpProps = httpRequest.spec.parameters.getJSONObject("properties")
        listOf("url", "method", "body", "headers").forEach { assertTrue("http_request 缺少参数 $it", httpProps.has(it)) }
        assertFalse("http_request 不提供 Cookie 参数", httpProps.has("cookie"))
        assertTrue("http_request 每次都需要审批", httpRequest.requiresApproval(JSONObject().put("url", "https://example.com/")))
        assertNotNull(httpRequest.approvalCheck)
        assertEquals(false, httpRequest.stateChange)
        assertEquals("每次调用都需要用户审批", httpRequest.approvalSummary)

        val downloadFile = tools.getValue("download_file")
        val downloadProps = downloadFile.spec.parameters.getJSONObject("properties")
        listOf("url", "path", "overwrite").forEach { assertTrue("download_file 缺少参数 $it", downloadProps.has(it)) }
        assertTrue("download_file 每次都需要审批", downloadFile.requiresApproval(JSONObject().put("url", "https://example.com/").put("path", "a.bin")))
        assertNotNull(downloadFile.approvalCheck)
        assertEquals(true, downloadFile.stateChange)
        assertEquals("每次调用都需要用户审批", downloadFile.approvalSummary)

        val webFetch = tools.getValue("web_fetch")
        val webFetchProps = webFetch.spec.parameters.getJSONObject("properties")
        listOf("url", "query", "offset", "max_chars").forEach {
            assertTrue("web_fetch 缺少参数 $it", webFetchProps.has(it))
        }
        assertFalse(webFetch.requiresApproval(JSONObject().put("url", "https://example.com/article")))
        assertNull("只读 web_fetch 不需要审批回调", webFetch.approvalCheck)
        assertEquals(false, webFetch.stateChange)
        assertEquals("只读，无需审批", webFetch.approvalSummary)

        val webSearch = tools.getValue("web_search")
        val webSearchProps = webSearch.spec.parameters.getJSONObject("properties")
        listOf(
            "query", "engine", "limit", "objective", "queries", "site", "allowed_sites",
            "exclude_sites", "fetch_top", "time_range", "published_after", "published_before",
            "depth", "max_chars", "github_type",
        ).forEach { assertTrue("web_search 缺少参数 $it", webSearchProps.has(it)) }
        assertFalse(webSearchProps.has("cookie") || webSearchProps.has("cookies"))
        assertFalse(webSearch.requiresApproval(JSONObject().put("query", "rust async")))
        assertNull("只读 web_search 不需要审批回调", webSearch.approvalCheck)
        assertEquals(false, webSearch.stateChange)
        assertEquals("只读，无需审批", webSearch.approvalSummary)

        // 分组 / 关键词 / 别名来自 tool.json，而不是 Kotlin 里的旧 METADATA
        assertEquals("文件", metas.getValue("read_file").group)
        assertEquals("网页与数据", metas.getValue("extract_data").group)
        assertEquals("网页与数据", metas.getValue("http_request").group)
        assertEquals("网页与数据", metas.getValue("download_file").group)
        assertEquals("网页与数据", metas.getValue("web_fetch").group)
        assertEquals("网页与数据", metas.getValue("web_search").group)
        assertEquals("环境与命令", metas.getValue("shell").group)
        assertTrue(metas.getValue("shell").keywords.contains("shell"))
        assertTrue(metas.getValue("write_file").keywords.contains("写文件") || metas.getValue("write_file").aliases.contains("写文件"))
        assertEquals("read_file", metas.getValue("read_file").name)
        assertEquals("读取文件", tools.getValue("read_file").spec.title)
    }

    @Test
    fun 未受信任的工具即使是只读never也首次必须审批() = runBlocking {
        val loaded = catalog(
            { ContainerToolListResult(TestToolFixtures.preloadListJson(), 0) },
            trustProvider = { false },
        ).load()
        val tools = loaded.tools.associateBy { it.spec.name }
        val read = tools.getValue("read_file")
        assertNotNull(read.approvalCheck)
        assertTrue("未受信任的只读工具首次也要审批", CodeModePolicy.needsApproval(read, JSONObject().put("path", "a.txt"), emptySet()))
        // 用户选择“本轮信任”后不再重复审批（manifest 审批规则为 never）
        assertFalse(CodeModePolicy.needsApproval(read, JSONObject().put("path", "a.txt"), setOf("read_file")))
        assertTrue(read.approvalSummary!!.contains("未受信任") || read.approvalSummary!!.contains("首次调用需要用户审批"))
        assertTrue(read.riskSummary!!.contains("未受信任"))
        val shell = tools.getValue("shell")
        assertTrue(CodeModePolicy.needsApproval(shell, JSONObject().put("command", "echo hi"), emptySet()))
    }

    @Test
    fun action审批规则只对指定参数值触发审批() {
        val manifest = JSONObject()
                .put("schema", 1)
                .put("name", "demo_action")
                .put("version", "1.0.0")
                .put("title", "动作演示")
                .put("description", "演示 action 审批")
                .put("group", "文件")
                .put("runtime", "python3")
                .put("entry", "main.py")
                .put("readOnly", false)
                .put("stateChange", false)
                .put(
                    "approval",
                    JSONObject().put("mode", "action").put("param", "action")
                        .put("values", JSONArray().put("delete").put("restore")),
                )
                .put(
                    "parameters",
                    JSONObject().put("type", "object").put(
                        "properties",
                        JSONObject().put("action", JSONObject().put("type", "string")),
                    ).put("required", JSONArray().put("action")),
                )
        val outer = JSONObject()
            .put("name", "demo_action")
            .put("version", "1.0.0")
            .put("scope", "workspace")
            .put("path", "/root/.wizard/tools/demo_action")
            .put("hash", "h")
            .put("manifest", manifest)
        val descriptor = ContainerToolCatalog.parseDescriptor(outer)!!
        assertEquals("action", descriptor.approvalMode)
        assertEquals("action", descriptor.approvalParam)
        assertEquals(listOf("delete", "restore"), descriptor.approvalValues)
        val trusted = descriptor.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertTrue(trusted.requiresApproval(JSONObject().put("action", "delete")))
        assertTrue(trusted.requiresApproval(JSONObject().put("action", "restore")))
        assertFalse(trusted.requiresApproval(JSONObject().put("action", "status")))
        assertFalse(trusted.requiresApproval(JSONObject()))
        assertEquals("按操作审批", trusted.riskSummary)
        assertTrue(trusted.approvalSummary!!.contains("按 action 判断"))
        // 工作区新装工具未受信任：即使 action=status 也要先审批一次
        val untrusted = descriptor.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = false)
        assertTrue(untrusted.requiresApproval(JSONObject().put("action", "status")))
    }

    @Test
    fun 目录读取失败返回明确诊断而不是崩溃() = runBlocking {
        val failed = catalog(
            { ContainerToolListResult("sh: /usr/local/bin/wmb-tool: not found", 127) },
            diagnostic = { "容器 Python 3 安装失败（退出码 1）：apk-python.log 尾部 ..." },
        ).load()
        assertNotNull(failed.error)
        assertTrue(failed.error!!.contains("wmb-tool 尚未就绪"))
        assertTrue(failed.error!!.contains("容器 Python 3 安装失败"))
        assertTrue(failed.tools.isEmpty())

        val notReady = catalog({ ContainerToolListResult("本地 Linux 环境还没装好", 127) }).load()
        assertTrue(notReady.error!!.contains("尚未安装或未就绪") || notReady.error!!.contains("尚未就绪"))

        val garbage = catalog({ ContainerToolListResult("not a json at all", 0) }).load()
        assertNotNull(garbage.error)
        assertTrue(garbage.error!!.contains("无法解析"))

        val throwing = catalog({ throw IllegalStateException("容器进程断开") }).load()
        assertTrue(throwing.error!!.contains("容器进程断开"))

        // 坏条目被跳过，合法条目仍可用
        val array = JSONArray(TestToolFixtures.preloadListJson())
        array.put(JSONObject().put("name", "Bad Name").put("manifest", JSONObject()))
        val partial = catalog({ ContainerToolListResult(array.toString(), 0) }).load()
        assertNull(partial.error)
        assertEquals(TestToolFixtures.preloadNames.toSet(), partial.tools.map { it.spec.name }.toSet())
    }

    // ---------- 注册表合并与刷新 ----------

    @Test
    fun 动态注册表合并静态工具并支持刷新与检索() = runBlocking {
        var dynamic = TestToolFixtures.dynamicToolSet()
        val registry = CodeModeRegistry(
            listOf(staticTool("static_tool")),
            dynamicLoader = { dynamic },
        )
        assertNotNull(registry.tool("static_tool"))
        assertNull("刷新前查不到容器工具", registry.tool("read_file"))
        assertNull(registry.refresh())
        assertNull(registry.lastRefreshError)
        assertNotNull(registry.tool("static_tool"))
        assertEquals(TestToolFixtures.preloadNames.toSet() + "static_tool", registry.names.toSet())
        assertEquals(registry.names.toSet(), registry.metadataNames())
        assertTrue(registry.search("写文件").any { it.meta.name == "write_file" })
        assertTrue(registry.search("shell").first().meta.name == "shell")
        assertTrue(registry.groups.contains("文件"))

        // 同名冲突时静态内置工具优先，容器工具不能劫持宿主工具
        val shadow = TestToolFixtures.dynamicToolSet().let { set ->
            DynamicToolSet(
                tools = set.tools + staticTool("static_tool").let { fake ->
                    AgentTool(spec = fake.spec.copy(title = "被劫持"), run = fake.run)
                },
                metas = set.metas,
            )
        }
        dynamic = shadow
        assertNull(registry.refresh())
        assertEquals("static_tool", registry.tool("static_tool")!!.spec.title)
        assertEquals("static_tool", registry.meta("static_tool")!!.name)
        assertNotNull(registry.tool("shell"))
    }

    @Test
    fun 刷新失败保留静态工具与上次可用动态快照() = runBlocking {
        var fail = false
        val registry = CodeModeRegistry(
            listOf(staticTool("static_tool")),
            dynamicLoader = {
                if (fail) DynamicToolSet(error = "wmb-tool 读取工具目录失败（退出码 127）；原因：容器 Python 3 缺失")
                else TestToolFixtures.dynamicToolSet()
            },
        )
        assertNull(registry.refresh())
        assertNotNull(registry.tool("read_file"))
        fail = true
        val error = registry.refresh()
        assertNotNull(error)
        assertTrue(error!!.contains("容器 Python 3 缺失"))
        assertEquals(error, registry.lastRefreshError)
        assertNotNull("上次可用快照保留", registry.tool("read_file"))
        assertNotNull("静态工具不受影响", registry.tool("static_tool"))

        // 从未成功刷新过的注册表：静态工具照常可用，容器工具缺失时带出原因
        val coldRegistry = CodeModeRegistry(
            listOf(staticTool("static_tool")),
            dynamicLoader = { DynamicToolSet(error = "容器工具运行时 wmb-tool 尚未就绪") },
        )
        assertNotNull(coldRegistry.refresh())
        assertNotNull(coldRegistry.tool("static_tool"))
        assertNull(coldRegistry.tool("read_file"))
        val result = CodeModeSandbox().execute(
            """tools.read_file({path: "a.txt"});""",
            coldRegistry,
            CodeProgressTracker(),
            null,
        ) { _, _ -> ToolOutcome("unused") }
        assertTrue(result.isError)
        assertTrue(result.output.contains("没有名为 read_file 的工具"))
        assertTrue(result.output.contains("容器工具目录暂不可用"))
        assertTrue(result.output.contains("wmb-tool 尚未就绪"))
    }

    // ---------- Code Mode 调用动态工具 ----------

    @Test
    fun CodeMode脚本可通过tools点名与call调用容器工具并走审批与stateChange() = runBlocking {
        val executed = mutableListOf<String>()
        val registry = CodeModeRegistry(
            listOf(staticTool("static_tool")),
            dynamicLoader = {
                TestToolFixtures.dynamicToolSet { descriptor, args ->
                    executed += descriptor.name + ":" + args.keys().asSequence().joinToString(",")
                    ToolOutcome("容器结果:" + descriptor.name)
                }
            },
        )
        assertNull(registry.refresh())

        val calls = mutableListOf<String>()
        val sandbox = CodeModeSandbox()
        val tracker = CodeProgressTracker()
        val bridge: (String, JSONObject) -> ToolOutcome = { name, args ->
            calls += name
            val tool = registry.tool(name)!!
            if (CodeModePolicy.needsApproval(tool, args, emptySet())) {
                CodeModePolicy.deniedOutcome(name)
            } else {
                runBlocking { tool.run(args) }
            }
        }
        val result = sandbox.execute(
            """
            var a = tools.read_file({path: "a.txt"});
            var b = tools.call("list_dir", {path: "."});
            try { tools.shell({command: "echo hi"}); } catch (e) { return a + "|" + b + "|denied"; }
            return "unexpected";
            """.trimIndent(),
            registry,
            tracker,
            null,
            bridge,
        )
        assertFalse(result.isError)
        assertTrue(result.output.contains("容器结果:read_file|容器结果:list_dir|denied"))
        assertEquals(listOf("read_file", "list_dir", "shell"), calls)
        assertEquals(listOf("read_file:path", "list_dir:path"), executed)

        // stateChange 来自 tool.json：write_file 计副作用，list_dir 不计
        val writeTracker = CodeProgressTracker()
        val writeResult = sandbox.execute(
            """var w = tools.write_file({path: "a.txt", content: "x"}); var l = tools.list_dir({path: "."}); return w + "|" + l;""",
            registry,
            writeTracker,
            null,
        ) { name, args ->
            val tool = registry.tool(name)!!
            assertFalse(CodeModePolicy.needsApproval(tool, args, setOf("write_file")))
            runBlocking { tool.run(args) }
        }
        assertFalse(writeResult.isError)
        assertEquals(1, writeTracker.stateChanges)

        assertTrue(CodeModePolicy.isStateChange("write_file", registry.tool("write_file")))
        assertTrue(CodeModePolicy.isStateChange("delete_path", registry.tool("delete_path")))
        assertFalse(CodeModePolicy.isStateChange("list_dir", registry.tool("list_dir")))
        assertFalse(CodeModePolicy.isStateChange("read_file", registry.tool("read_file")))
        assertFalse("静态表不再硬编码已迁移工具", CodeModePolicy.isStateChange("write_file"))
        assertFalse("静态表不再硬编码 download_file", CodeModePolicy.isStateChange("download_file"))
        assertFalse("http_request 不改状态", CodeModePolicy.isStateChange("http_request", registry.tool("http_request")))
        assertTrue("download_file 由 tool.json 声明状态变更", CodeModePolicy.isStateChange("download_file", registry.tool("download_file")))
        assertFalse("extract_data 只读不改状态", CodeModePolicy.isStateChange("extract_data", registry.tool("extract_data")))
        assertFalse("静态表不再硬编码 web_fetch", CodeModePolicy.isStateChange("web_fetch"))
        assertFalse("web_fetch 只读不改状态", CodeModePolicy.isStateChange("web_fetch", registry.tool("web_fetch")))
        assertFalse("web_fetch 无需审批", CodeModePolicy.needsApproval(registry.tool("web_fetch")!!, JSONObject().put("url", "https://example.com/article"), emptySet()))
        assertFalse("静态表不再硬编码 web_search", CodeModePolicy.isStateChange("web_search"))
        assertFalse("web_search 只读不改状态", CodeModePolicy.isStateChange("web_search", registry.tool("web_search")))
        assertFalse("web_search 无需审批", CodeModePolicy.needsApproval(registry.tool("web_search")!!, JSONObject().put("query", "rust async"), emptySet()))
        assertFalse("已迁移的 memory_save 不再留在静态表", CodeModePolicy.isStateChange("memory_save"))
        assertFalse(CodeModePolicy.isStateChange("memory_save", null))
        assertTrue("memory_save 状态变更由 tool.json 声明", CodeModePolicy.isStateChange("memory_save", registry.tool("memory_save")))
        assertFalse("job 也已迁出静态状态变更表", CodeModePolicy.isStateChange("job"))
    }

    @Test
    fun 工具描述与关键词驱动code_search返回容器工具完整schema() = runBlocking {
        val registry = CodeModeRegistry(
            AgentTools.registry(fakeHost()),
            dynamicLoader = { TestToolFixtures.dynamicToolSet() },
        )
        registry.refresh()
        val tools = CodeModeTools.registry(registry).associateBy { it.spec.name }
        val search = tools.getValue(CodeModeTools.SEARCH)
        val found = search.run(JSONObject().put("query", "写文件"))
        assertFalse(found.isError)
        assertTrue(found.output.contains("write_file"))
        val describe = tools.getValue(CodeModeTools.DESCRIBE)
        val desc = describe.run(JSONObject().put("names", JSONArray().put("read_file").put("shell")))
        assertFalse(desc.isError)
        assertTrue(desc.output.contains("## read_file"))
        assertTrue(desc.output.contains("offset"))
        assertTrue(desc.output.contains("只读，无需审批"))
        assertTrue(desc.output.contains("每次调用都需要用户审批"))
        // 刷新失败时描述未找到的工具带上原因
        val cold = CodeModeRegistry(
            AgentTools.registry(fakeHost()),
            dynamicLoader = { DynamicToolSet(error = "wmb-tool 尚未就绪") },
        )
        cold.refresh()
        val coldDescribe = CodeModeTools.registry(cold).first { it.spec.name == CodeModeTools.DESCRIBE }
        val missing = coldDescribe.run(JSONObject().put("name", "read_file"))
        assertTrue(missing.output.contains("未找到工具"))
        assertTrue(missing.output.contains("容器工具目录当前不可用"))
    }

    // ---------- 执行器输出协议 ----------

    /** 只有 `wmb-tool run` 主命令消费预置结果；写参数/清理命令一律返回成功 */
    private fun runnerWith(
        outputs: ArrayDeque<RunResult>,
        commands: MutableList<String>,
    ): ContainerToolRunner = ContainerToolRunner { command, _ ->
        commands += command
        if (command.contains("/usr/local/bin/wmb-tool run ")) {
            outputs.removeFirstOrNull() ?: RunResult("", 0)
        } else {
            RunResult("", 0)
        }
    }

    private fun markerOutput(exit: Int, stdout: String, stderr: String): String =
        "__WMB_EXIT__$exit\n__WMB_OUT__\n$stdout\n__WMB_ERR__\n$stderr"

    @Test
    fun 执行器只把工具名与临时参数文件路径放进命令行并正确还原输出() = runBlocking {
        val commands = mutableListOf<String>()
        val outputs = ArrayDeque<RunResult>()
        outputs += RunResult(markerOutput(0, "文件：a.txt（共 1 行，显示第 1-1 行）\n   1| hello", ""), 0)
        val runner = runnerWith(outputs, commands)
        val descriptor = TestToolFixtures.descriptor("read_file")
        val args = JSONObject().put("path", "secret-token-value.txt").put("offset", 1)
        val outcome = runner.execute(descriptor, args)
        assertFalse(outcome.isError)
        assertTrue(outcome.output.contains("   1| hello"))
        assertTrue(commands.any { it.contains("/usr/local/bin/wmb-tool run 'read_file'") })
        assertTrue(commands.any { it.contains("invoke-") && it.contains("< '") && it.contains("args.json") })
        // 参数内容（走 base64 写文件）不应以明文出现在任何命令行里
        assertTrue(commands.none { it.contains("secret-token-value.txt") })
        assertTrue(commands.any { it.contains("rm -rf '/root/.cache/wizard-tools/invoke-") })
    }

    @Test
    fun 执行器处理非零退出超时与json信封() = runBlocking {
        // 参数校验失败：exit 2，仅 stderr 有清楚原因
        val commands = mutableListOf<String>()
        val outputs = ArrayDeque<RunResult>()
        outputs += RunResult(markerOutput(2, "", "wmb-tool: 参数校验失败：缺少必填字段 command"), 0)
        val failed = runnerWith(outputs, commands).execute(TestToolFixtures.descriptor("shell"), JSONObject())
        assertTrue(failed.isError)
        assertTrue(failed.output.contains("缺少必填字段 command"))

        // 超时/中断（没有返回标记）
        val timeoutCommands = mutableListOf<String>()
        val timeoutOutputs = ArrayDeque<RunResult>()
        timeoutOutputs += RunResult("命令执行超时被终止", -1)
        val timeout = runnerWith(timeoutOutputs, timeoutCommands).execute(TestToolFixtures.descriptor("read_file"), JSONObject().put("path", "a.txt"))
        assertTrue(timeout.isError)
        assertTrue(timeout.output.contains("超时或被中断"))

        // output=json 信封
        val jsonDescriptor = TestToolFixtures.descriptor("read_file").copy(output = "json")
        val jsonCommands = mutableListOf<String>()
        val jsonOutputs = ArrayDeque<RunResult>()
        jsonOutputs += RunResult(
            markerOutput(0, JSONObject().put("ok", true).put("output", "json 结果").put("isError", false).put("media", JSONArray()).put("artifact", "art://1").toString(), ""),
            0,
        )
        val okOutcome = runnerWith(jsonOutputs, jsonCommands).execute(jsonDescriptor, JSONObject().put("path", "a.txt"))
        assertFalse(okOutcome.isError)
        assertEquals("json 结果", okOutcome.output)
        assertEquals("art://1", okOutcome.artifact)

        val badCommands = mutableListOf<String>()
        val badOutputs = ArrayDeque<RunResult>()
        badOutputs += RunResult(markerOutput(0, "not-json", ""), 0)
        val badOutcome = runnerWith(badOutputs, badCommands).execute(jsonDescriptor, JSONObject().put("path", "a.txt"))
        assertTrue(badOutcome.isError)
        assertTrue(badOutcome.output.contains("output=json 信封无法解析"))

        // 非法工具名直接拒绝，不执行命令
        val invalidCommands = mutableListOf<String>()
        val invalid = runnerWith(ArrayDeque(), invalidCommands).execute(
            TestToolFixtures.descriptor("read_file").copy(name = "bad name; rm -rf /"),
            JSONObject(),
        )
        assertTrue(invalid.isError)
        assertTrue(invalid.output.contains("容器工具名不合法"))
        assertTrue(invalidCommands.isEmpty())
    }

    @Test
    fun 执行器透传网络与数据工具的文本成功与错误输出() = runBlocking {
        val commands = mutableListOf<String>()
        val outputs = ArrayDeque<RunResult>()
        // http_request 非 2xx：退出码 1，错误正文在 stderr
        outputs += RunResult(markerOutput(1, "", "HTTP 403\n禁止访问"), 0)
        val failed = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("http_request"),
            JSONObject().put("url", "https://example.com/"),
        )
        assertTrue(failed.isError)
        assertTrue(failed.output.contains("HTTP 403"))
        assertTrue(failed.output.contains("禁止访问"))

        // download_file 成功文案原样透传
        outputs += RunResult(markerOutput(0, "已在容器内下载文件：a.bin（HTTP 200，1.0 KB）", ""), 0)
        val downloaded = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("download_file"),
            JSONObject().put("url", "https://example.com/a.bin").put("path", "a.bin"),
        )
        assertFalse(downloaded.isError)
        assertTrue(downloaded.output.contains("已在容器内下载文件：a.bin"))

        // extract_data 的截断结果与后续 offset 提示原样保留
        val truncated = "文件：data.json（JSON，约 9000 字符）\n… 输出已截断，继续查看请传 offset=3 和同样的 limit。"
        outputs += RunResult(markerOutput(0, truncated, ""), 0)
        val extracted = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("extract_data"),
            JSONObject().put("path", "data.json").put("action", "json_get").put("key", "data.list"),
        )
        assertFalse(extracted.isError)
        assertTrue(extracted.output.contains("offset=3"))

        // web_fetch 抓取失败：退出码 1，错误原因原样透传
        outputs += RunResult(markerOutput(1, "", "网页抓取失败：连接或响应超时，可稍后重试（curl: (28) Operation timed out）"), 0)
        val fetchFailed = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("web_fetch"),
            JSONObject().put("url", "https://example.com/article"),
        )
        assertTrue(fetchFailed.isError)
        assertTrue(fetchFailed.output.contains("网页抓取失败：连接或响应超时"))
        assertTrue(fetchFailed.output.contains("Operation timed out"))

        // web_search 使用 output=json：成功登录卡片信封与错误信封均能保留 output/artifact
        val searchArtifact = JSONObject().put("schema", "wizard.login_card/v1")
            .put("site", "github").put("reason", "not_logged_in").toString()
        outputs += RunResult(
            markerOutput(0, JSONObject().put("ok", true).put("output", "login_required：需要先登录 GitHub")
                .put("isError", false).put("media", JSONArray()).put("artifact", searchArtifact).toString(), ""),
            0,
        )
        val loginOutcome = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("web_search"),
            JSONObject().put("query", "rust async").put("engine", "github"),
        )
        assertFalse(loginOutcome.isError)
        assertTrue(loginOutcome.output.contains("login_required"))
        assertEquals(searchArtifact, loginOutcome.artifact)
        outputs += RunResult(
            markerOutput(1, JSONObject().put("ok", false).put("output", "搜索关键词不能为空")
                .put("isError", true).put("media", JSONArray()).put("artifact", "").toString(), ""),
            0,
        )
        val searchError = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("web_search"), JSONObject(),
        )
        assertTrue(searchError.isError)
        assertEquals("搜索关键词不能为空", searchError.output)
        // 参数仍只进 base64 参数文件，命令行不出现 URL 或密钥
        assertTrue(commands.none { it.contains("https://example.com") })
    }

    @Test
    fun 执行器透传文件工具错误与分页输出() = runBlocking {
        val commands = mutableListOf<String>()
        val outputs = ArrayDeque<RunResult>()
        outputs += RunResult(markerOutput(1, "", "old_text 在文件中出现了 2 次，请补充更多上下文使其唯一，或把 replace_all 设为 true"), 0)
        val failed = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("edit_file"),
            JSONObject().put("path", "secret.txt").put("old_text", "a").put("new_text", "b"),
        )
        assertTrue(failed.isError)
        assertTrue(failed.output.contains("出现了 2 次"))

        outputs += RunResult(markerOutput(0, "已在容器内应用补丁（2 项操作）：\n新增 a.txt\n修改 b.txt", ""), 0)
        val patched = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("apply_patch"),
            JSONObject().put("patch", "*** Begin Patch\n*** End Patch"),
        )
        assertFalse(patched.isError)
        assertTrue(patched.output.contains("已在容器内应用补丁（2 项操作）"))

        outputs += RunResult(markerOutput(0, "文件差异：a.txt → b.txt\n差异统计：共 8 行\n已显示第 1-8 行（共 20 行）。继续读取请传 offset=8。", ""), 0)
        val diffed = runnerWith(outputs, commands).execute(
            TestToolFixtures.descriptor("diff_file"),
            JSONObject().put("path", "secret.txt").put("other", "b.txt"),
        )
        assertFalse(diffed.isError)
        assertTrue(diffed.output.contains("继续读取请传 offset=8"))

        // 参数与正文仍只经参数文件传递，命令行不出现路径或补丁内容
        assertTrue(commands.any { it.contains("/usr/local/bin/wmb-tool run 'edit_file'") })
        assertTrue(commands.none { it.contains("secret.txt") || it.contains("*** Begin Patch") })
    }

    @Test
    fun 分段解析对无尾换行与含标记内容的输出保持稳定() {
        val raw = "__WMB_EXIT__0\n__WMB_OUT__\nline1\nline2\n\n__WMB_ERR__\nwarning\n"
        val parsed = ContainerToolRunner.parseEnvelopeOutput(raw, 0)
        assertFalse(parsed.interrupted)
        assertEquals(0, parsed.exitCode)
        assertEquals("line1\nline2\n", parsed.stdout)
        assertEquals("warning\n", parsed.stderr)
    }


    @Test
    fun PTY_CRLF信封按成功解析且普通工具单会话完成() = runBlocking {
        val rawLf = "__WMB_EXIT__0\n__WMB_OUT__\n共 2 行\n   1| alpha\n   2| beta\n\n__WMB_ERR__\n"
        val rawCrlf = rawLf.replace("\n", "\r\n")
        val parsed = ContainerToolRunner.parseEnvelopeOutput(rawCrlf, 0)
        assertFalse(parsed.interrupted)
        assertEquals(0, parsed.exitCode)
        assertEquals("共 2 行\n   1| alpha\n   2| beta\n", parsed.stdout)
        assertEquals("", parsed.stderr)

        // 只有 EXIT 标记缺尾标记时，也不能伪造 exit=-1 谎称“超时或被中断”
        val partial = ContainerToolRunner.parseEnvelopeOutput("__WMB_EXIT__0\r\n__WMB_OUT__\r\n半截", 0)
        assertTrue(partial.interrupted)
        assertEquals(0, partial.exitCode)
        val partialOutcome = ContainerToolRunner.buildOutcome(TestToolFixtures.descriptor("read_file"), partial, 0)
        assertTrue(partialOutcome.output.contains("没有返回结果标记"))
        assertFalse(partialOutcome.output.contains("超时或被中断"))

        // 普通 root 工具：写参 + 执行 + 清理全部在同一个 runCommand 脚本内完成（1 次会话）
        val commands = mutableListOf<String>()
        val runner = ContainerToolRunner { cmd, _ ->
            commands += cmd
            if (cmd.contains("/usr/local/bin/wmb-tool run ")) RunResult(rawCrlf, 0) else RunResult("unexpected extra session", 9)
        }
        val outcome = runner.execute(TestToolFixtures.descriptor("read_file"), JSONObject().put("path", "a.txt"))
        assertFalse(outcome.isError)
        assertEquals(1, commands.size)
        assertTrue(commands.single().contains("base64 -d"))
        assertTrue(commands.single().contains("rm -rf "))
        assertTrue(outcome.output.contains("alpha"))
    }
}