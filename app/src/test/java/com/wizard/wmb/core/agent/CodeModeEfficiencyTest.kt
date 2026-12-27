package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.AiToolSpec
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeEfficiencyTest {

    private fun fakeTool(
        name: String,
        desc: String = "测试工具 $name",
        schema: JSONObject = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("x", JSONObject().put("type", "integer").put("default", 7).put("description", "输入值")))
            .put("required", JSONArray().put("x")),
        run: suspend (JSONObject) -> ToolOutcome,
    ) = AgentTool(
        spec = AiToolSpec(name = name, title = name, description = desc, parameters = schema),
        run = run,
    )

    private fun runWithTools(
        code: String,
        reg: CodeModeRegistry = sandboxRegistry(),
        sandbox: CodeModeSandbox = CodeModeSandbox(),
        batchInvoke: ((List<Pair<String, JSONObject>>) -> List<ToolOutcome>)? = null,
    ): CodeExecutionResult = sandbox.execute(
        code,
        reg,
        batchInvoke = batchInvoke,
    ) { name, args ->
        val tool = reg.tool(name) ?: return@execute ToolOutcome("no tool $name", true)
        runBlocking { tool.run(args) }
    }

    private fun sandboxRegistry(): CodeModeRegistry = CodeModeRegistry(
        listOf(
            fakeTool("calc_add", run = { args ->
                val a = args.optInt("a")
                val b = args.optInt("b")
                val sum = a + b
                ToolOutcome(
                    output = "和为 $sum",
                    artifact = JSONObject()
                        .put("kind", "calc")
                        .put("summary", "加法结果")
                        .put("latex", "$a+$b=$sum")
                        .put("data", JSONObject().put("value", sum).put("items", JSONArray().put(1).put(2)))
                        .toString(),
                )
            }),
            fakeTool("plain_text", run = { ToolOutcome("纯文本结果") }),
            fakeTool("always_fail", run = { ToolOutcome("参数 x 不能为空", isError = true) }),
            fakeTool("sleep_tool", run = { args ->
                val id = args.optInt("id")
                delay(if (id == 0) 120 else 20)
                ToolOutcome("done-$id")
            }),
        ),
    )

    @Test
    fun tools原函数保持字符串返回而data返回结构化对象() {
        val result = runWithTools(
            """
            var raw = tools.calc_add({a: 2, b: 3});
            var d = tools.data("calc_add", {a: 2, b: 3});
            var t = tools.data("plain_text", {});
            return raw + " | " + d.ok + " | " + d.data.value + " | " + d.data.items[1] + " | " + d.summary + " | " + (t.data === null ? "null" : "non-null") + " | " + t.text;
            """.trimIndent(),
        )

        assertFalse(result.output, result.isError)
        assertTrue(result.output.startsWith("和为 5 | true | 5 | 2 | 加法结果 | null | 纯文本结果"))
    }

    @Test
    fun data遇业务失败抛异常而try不中断脚本() {
        val reg = sandboxRegistry()
        val r1 = runWithTools(
            """
            var a = tools.try("always_fail", {x: 1});
            var b = tools.try("not_exist", {});
            var c = tools.try("calc_add", {a: 4, b: 5});
            return a.ok + "|" + a.error + "|" + b.ok + "|" + c.ok + "|" + c.data.value;
            """.trimIndent(),
            reg,
        )
        assertFalse(r1.output, r1.isError)
        assertEquals("false|参数 x 不能为空|false|true|9", r1.output)

        val r2 = runWithTools("return tools.data(\"always_fail\", {});", reg)
        assertTrue(r2.isError)
        assertTrue(r2.output.contains("参数 x 不能为空"))
        // 失败时附精简参数签名，模型无需再调 code_describe 看参数名
        assertTrue(r2.output.contains("参数签名参考"))
        assertTrue(r2.output.contains("x*: integer"))
    }

    @Test
    fun 普通工具失败信息也附参数签名() {
        val sandbox = CodeModeSandbox()
        val res = sandbox.execute("return tools.always_fail({});", sandboxRegistry()) { _, _ ->
            ToolOutcome("缺少必填参数", isError = true)
        }
        assertTrue(res.isError)
        assertTrue(res.output.contains("缺少必填参数"))
        assertTrue(res.output.contains("参数签名参考：x*: integer"))
    }

    @Test
    fun 业务失败不再附参数签名但参数错误仍然附() {
        val sandbox = CodeModeSandbox()
        val business = sandbox.execute("return tools.always_fail({});", sandboxRegistry()) { _, _ ->
            ToolOutcome("写入任务清单失败（容器命令 30 秒超时被终止）", isError = true)
        }
        assertTrue(business.isError)
        assertFalse("业务失败不应附参数签名：" + business.output, business.output.contains("参数签名参考"))

        val param = sandbox.execute("return tools.always_fail({});", sandboxRegistry()) { _, _ ->
            ToolOutcome("scope 取值非法：x", isError = true)
        }
        assertTrue(param.output.contains("参数签名参考"))
    }

    @Test
    fun 沙箱提供同步sleep并拦截setTimeout与Promise异步写法() {
        val ok = runWithTools(
            "var t0 = new Date().getTime(); sleep(60); return new Date().getTime() - t0;",
        )
        assertFalse(ok.output, ok.isError)
        val elapsed = ok.output.trim().toLongOrNull() ?: -1L
        assertTrue("sleep 应至少等待约 60ms：" + ok.output, elapsed >= 50L)

        val viaTools = runWithTools(
            "var t0 = new Date().getTime(); await tools.sleep(40); return new Date().getTime() - t0;",
        )
        assertFalse(viaTools.output, viaTools.isError)
        val viaToolsElapsed = viaTools.output.trim().toLongOrNull() ?: -1L
        assertTrue("tools.sleep 也应等待且不被未知工具预检拦截：" + viaTools.output, viaToolsElapsed >= 30L)

        val zero = runWithTools("sleep(-5); tools.sleep('x'); return 'done';")
        assertFalse(zero.output, zero.isError)
        assertEquals("done", zero.output.trim())

        val promise = runWithTools("return await new Promise(function(r){ setTimeout(r, 10); });")
        assertTrue(promise.isError)
        assertTrue(promise.output, promise.output.contains("sleep(毫秒)"))

        val timer = runWithTools("setTimeout(function(){ console.log('x'); }, 10); return 1;")
        assertTrue(timer.isError)
        assertTrue(timer.output, timer.output.contains("setTimeout"))
        assertTrue(timer.output, timer.output.contains("sleep(毫秒)"))
    }

    @Test
    fun batch一次性调用宿主批量桥并按输入顺序返回且支持单项失败() {
        val sandbox = CodeModeSandbox()
        var batchCalls = 0
        var lastBatchSize = 0
        val bridgeBatch: (List<Pair<String, JSONObject>>) -> List<ToolOutcome> = { requests ->
            batchCalls++
            lastBatchSize = requests.size
            runBlocking {
                coroutineScope {
                    requests.map { (name, args) ->
                        async(kotlinx.coroutines.Dispatchers.IO) {
                            when (name) {
                                "sleep_tool" -> {
                                    val id = args.optInt("id")
                                    delay(if (id == 0) 80 else 10)
                                    ToolOutcome("done-$id")
                                }
                                "always_fail" -> ToolOutcome("失败详情", true)
                                else -> ToolOutcome("ok-$name")
                            }
                        }
                    }.map { it.await() }
                }
            }
        }
        val res = sandbox.execute(
            """
            var r = tools.batch([
                {tool: "sleep_tool", args: {id: 0}},
                {tool: "always_fail", args: {}},
                {tool: "sleep_tool", args: {id: 2}}
            ]);
            return r[0].text + "|" + r[1].ok + ":" + r[1].error + "|" + r[2].text + "|len=" + r.length;
            """.trimIndent(),
            sandboxRegistry(),
            batchInvoke = bridgeBatch,
        ) { _, _ -> ToolOutcome("single invoke should not be used") }

        assertFalse(res.output, res.isError)
        assertEquals("done-0|false:失败详情|done-2|len=3", res.output)
        assertEquals(1, batchCalls)
        assertEquals(3, lastBatchSize)
    }

    @Test
    fun batch不传批量桥时退化为顺序调用并支持空数组与数量上限() {
        val sandbox = CodeModeSandbox()
        val seen = mutableListOf<String>()
        val res = sandbox.execute(
            """
            var empty = tools.batch([]);
            var r = tools.batch([{tool:"plain_text", args:{}}, {tool:"plain_text", args:{}}]);
            return empty.length + ":" + r.length + ":" + r[0].ok;
            """.trimIndent(),
            sandboxRegistry(),
        ) { name, _ ->
            seen.add(name)
            ToolOutcome("r")
        }
        assertFalse(res.output, res.isError)
        assertEquals("0:2:true", res.output)
        assertEquals(listOf("plain_text", "plain_text"), seen)

        val tooMany = (0 until 33).joinToString(",", "[", "]") { "{tool:\"plain_text\"}" }
        val over = sandbox.execute("return tools.batch($tooMany);", sandboxRegistry()) { _, _ -> ToolOutcome("r") }
        assertTrue(over.isError)
        assertTrue(over.output.contains("最多 32"))
    }

    @Test
    fun 输出超长时保留头尾摘要() {
        val sandbox = CodeModeSandbox(outputCap = 200)
        val res = runWithTools("var s = ''; for (var i=0;i<200;i++) s += 'mid'; return 'HEAD-' + s + '-TAIL';", sandbox = sandbox)
        assertFalse(res.output, res.isError)
        assertTrue(res.output.startsWith("HEAD-"))
        assertTrue(res.output.endsWith("-TAIL"))
        assertTrue(res.output.contains("已省略中段"))
        assertTrue(res.output.length < 320)
    }

    @Test
    fun 阶段账本跨脚本只继承只读成功记录不继承副作用() {
        val store = InMemoryCodeStageStore()
        val h1 = CodeProgressTracker.scriptHash("script A")
        val h2 = CodeProgressTracker.scriptHash("script B")
        val l1 = CodeStageLedger(store, "stage-cross", h1)
        l1.recordEntry("read_file", JSONObject().put("path", "a.txt"), ToolOutcome("A内容"), sideEffect = false)
        l1.recordEntry("write_file", JSONObject().put("path", "b.txt"), ToolOutcome("written"), sideEffect = true)
        l1.recordEntry("web_fetch", JSONObject().put("url", "u"), ToolOutcome("net err", true), sideEffect = false)
        l1.complete("done")

        val l2 = CodeStageLedger(store, "stage-cross", h2)
        assertNull(l2.completedReplayOutput())
        val replay = l2.replay("read_file", JSONObject().put("path", "a.txt"))
        assertNotNull(replay)
        assertEquals("A内容", replay!!.output)
        assertNull(l2.replay("write_file", JSONObject().put("path", "b.txt")))
        assertNull(l2.replay("web_fetch", JSONObject().put("url", "u")))

        // 原 scriptHash 的阶段续跑依然能回放副作用条目，避免重复写文件
        val l3 = CodeStageLedger(store, "stage-cross", h2)
        l3.recordEntry("write_file", JSONObject().put("path", "c.txt"), ToolOutcome("w2"), sideEffect = true)
        val l4 = CodeStageLedger(store, "stage-cross", h2)
        assertNotNull(l4.replay("write_file", JSONObject().put("path", "c.txt")))
    }

    @Test
    fun 分类只读缓存遵循TTL写失效作用域与不缓存错误() {
        val cache = ToolResultCache(networkTtlMs = 1_000L, fileMaxAgeMs = 60_000L)
        val mathArgs = JSONObject().put("expression", "1+2")
        assertTrue(cache.isCacheable("math_calc", requiresApproval = false))
        assertFalse(cache.isCacheable("write_file", requiresApproval = false))
        assertFalse(cache.isCacheable("read_file", requiresApproval = true))

        cache.put("conv1", "math_calc", mathArgs, ToolOutcome("3", artifact = "{\"big\":1}"))
        val hit = cache.get("conv1", "math_calc", mathArgs)
        assertNotNull(hit)
        assertEquals("3", hit!!.output)
        assertEquals("", hit.artifact)
        assertNull(cache.get("conv2", "math_calc", mathArgs))

        // 参数键顺序不同但语义相同应命中
        cache.put("conv1", "math_calc", JSONObject().put("b", 2).put("a", 1), ToolOutcome("3"))
        assertNotNull(cache.get("conv1", "math_calc", JSONObject().put("a", 1).put("b", 2)))

        // 错误结果不缓存
        cache.put("conv1", "math_calc", JSONObject().put("expression", "bad"), ToolOutcome("err", true))
        assertNull(cache.get("conv1", "math_calc", JSONObject().put("expression", "bad")))

        // 网络 TTL 过期
        cache.put("conv1", "web_fetch", JSONObject().put("url", "https://x"), ToolOutcome("page"), now = 1_000L)
        assertNotNull(cache.get("conv1", "web_fetch", JSONObject().put("url", "https://x"), now = 1_500L))
        assertNull(cache.get("conv1", "web_fetch", JSONObject().put("url", "https://x"), now = 2_500L))

        // 文件缓存在状态变更后清空，纯计算不受影响
        cache.put("conv1", "read_file", JSONObject().put("path", "a"), ToolOutcome("file body"), now = 1_000L)
        assertNotNull(cache.get("conv1", "read_file", JSONObject().put("path", "a"), now = 1_100L))
        cache.onStateChange()
        assertNull(cache.get("conv1", "read_file", JSONObject().put("path", "a"), now = 1_200L))
        assertNotNull(cache.get("conv1", "math_calc", mathArgs, now = 1_200L))
    }

    @Test
    fun code_search按名批量核对且签名带默认值而code_describe输出紧凑字段行() {
        val tools = CodeModeTools.registry(sandboxRegistry())
        val search = tools.first { it.spec.name == CodeModeTools.SEARCH }
        val desc = tools.first { it.spec.name == CodeModeTools.DESCRIBE }

        val byNames = runBlocking {
            search.run(JSONObject().put("names", JSONArray().put("calc_add").put("plain_text").put("missing_one")))
        }
        assertFalse(byNames.isError)
        assertTrue(byNames.output.contains("calc_add"))
        assertTrue(byNames.output.contains("plain_text"))
        assertTrue(byNames.output.contains("x*: integer=7"))
        assertTrue(byNames.output.contains("未找到工具：missing_one"))

        val tenNames = JSONArray((1..10).map { "calc_add" })
        // 去重后只有 1 个，不报错；改为 11 个互不相同的缺失名测试上限
        val tenDistinct = JSONArray()
        for (i in 1..11) tenDistinct.put("tool_$i")
        val over = runBlocking { desc.run(JSONObject().put("names", tenDistinct)) }
        assertTrue(over.isError)
        assertTrue(over.output.contains("10"))
        assertNotNull(tenNames)

        val compact = runBlocking { desc.run(JSONObject().put("names", JSONArray().put("calc_add").put("plain_text"))) }
        assertFalse(compact.isError)
        assertTrue(compact.output.contains("## calc_add"))
        assertTrue(compact.output.contains("x*"))
        assertTrue(compact.output.contains("默认 7"))
        assertTrue(compact.output.contains("参数（"))
        assertFalse(compact.output.contains("\"properties\""))
        assertFalse(compact.output.contains("\n    \""))
    }

    @Test
    fun describe在超长参数时按行截断不剪断半截且总预算按完整块截断() {
        val bigProps = JSONObject()
        val bigParams = JSONObject().put("type", "object").put("properties", bigProps)
        for (i in 1..120) {
            bigProps.put(
                "param_$i",
                JSONObject().put("type", "string").put("description", "第 $i 个参数的详细用途说明，用来测试参数行截断是否发生在整行边界。".repeat(3)),
            )
        }
        val bigTool = fakeTool("big_schema_tool", schema = bigParams, run = { ToolOutcome("ok") })
        val reg = CodeModeRegistry(listOf(bigTool, fakeTool("other_tool", run = { ToolOutcome("ok") })))
        val desc = CodeModeTools.registry(reg).first { it.spec.name == CodeModeTools.DESCRIBE }
        val out = runBlocking { desc.run(JSONObject().put("names", JSONArray().put("big_schema_tool").put("other_tool"))) }
        assertFalse(out.isError)
        assertTrue(out.output.length < 16_500)
        assertTrue(out.output.contains("## big_schema_tool"))
        // 所有 param_ 行必须完整（不以被剪断的描述行收尾）
        assertFalse(out.output.trimEnd().matches(Regex("(?s).*param_\\d+.*详细用途$")))
    }

    @Test
    fun 真实数学工具通过toolsData拿到精确结果字段() {
        val reg = CodeModeRegistry(MathTools.tools())
        val res = runWithTools(
            "var d = tools.data(\"math_calc\", {expression: \"1/3 + 1/6\"}); return d.ok + \"|\" + d.data.value_text + \"|\" + d.summary;",
            reg,
        )
        assertFalse(res.output, res.isError)
        assertTrue(res.output.startsWith("true|1/2|"))
    }

    @Test
    fun 批量调用命中阶段账本回放时不重复触发宿主批量桥() {
        val store = InMemoryCodeStageStore()
        val ledger = CodeStageLedger(store, "batch-stage", CodeProgressTracker.scriptHash("s1"))
        var calls = 0
        val bridge: (List<Pair<String, JSONObject>>) -> List<ToolOutcome> = { reqs ->
            calls++
            reqs.map { (n, a) -> ToolOutcome(n + ":" + a.optInt("id")) }
        }
        val script = "return tools.batch([{tool:'plain_text',args:{id:1}},{tool:'plain_text',args:{id:2}}]).map(function(r){return r.text}).join(',');"
        val sandbox = CodeModeSandbox()
        val r1 = sandbox.execute(script, sandboxRegistry(), ledger = ledger, batchInvoke = bridge) { _, _ -> ToolOutcome("fallback") }
        assertFalse(r1.output, r1.isError)
        assertEquals(1, calls)

        // 同一脚本账本回放（包括 batch 内的条目）不再调用批量桥
        val r2 = sandbox.execute(script, sandboxRegistry(), ledger = CodeStageLedger(store, "batch-stage", CodeProgressTracker.scriptHash("s1")), batchInvoke = bridge) { _, _ ->
            calls++
            ToolOutcome("fallback")
        }
        assertFalse(r2.output, r2.isError)
        assertEquals(r1.output, r2.output)
        assertEquals(1, calls)
    }
}
