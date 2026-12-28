package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.AiToolSpec
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Code Mode 直接调用返回契约回归：
 * - 成功返回值既是字符串（trim/length/indexOf/拼接/模板插值/String()/return），又可读 .text/.ok/.data/.summary；
 * - 失败错误信息含工具名、退出码、stderr 片段、行号、原始参数与可操作建议，可被 try/catch 与 tools.try 捕获。
 */
class CodeScriptContractTest {

    private val executed = mutableListOf<String>()

    private fun fakeTool(
        name: String,
        props: JSONObject,
        required: List<String>,
        run: suspend (JSONObject) -> ToolOutcome,
    ) = AgentTool(
        spec = AiToolSpec(
            name = name,
            title = name,
            description = "测试工具 $name",
            parameters = JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(required)),
        ),
        run = run,
    )

    private fun buildRegistry(): CodeModeRegistry = CodeModeRegistry(
        listOf(
            fakeTool("shell", JSONObject().put("command", JSONObject().put("type", "string")), listOf("command")) { args ->
                executed.add(args.optString("command"))
                when (args.optString("command")) {
                    "false-cmd-x" -> ToolOutcome("退出码 127\nstderr: command not found: false-cmd-x", isError = true)
                    "boom" -> ToolOutcome("退出码 1\nboom 失败", isError = true)
                    else -> ToolOutcome("hello world")
                }
            },
            fakeTool(
                "read_file",
                JSONObject().put("path", JSONObject().put("type", "string")),
                listOf("path"),
            ) { args ->
                ToolOutcome(
                    output = "file-body",
                    artifact = """{"data":{"k":"v","n":3},"summary":"sum","latex":"x^2"}""",
                )
            },
            fakeTool(
                "db_shell",
                JSONObject().put("command", JSONObject().put("type", "string")),
                listOf("command"),
            ) {
                ToolOutcome("退出码 1\nERROR 2002 (HY000): Can't connect to local MariaDB server via socket", isError = true)
            },
        ),
    )

    private fun runScript(code: String): CodeExecutionResult {
        executed.clear()
        val r = buildRegistry()
        return CodeModeSandbox().execute(code, r) { name, args ->
            val tool = r.tool(name) ?: return@execute ToolOutcome("no tool", true)
            runBlocking { tool.run(args) }
        }
    }

    @Test
    fun 直接调用返回值兼具字符串行为与对象属性() {
        val code = """
            var pw = tools.shell({command: "echo hello world"});
            var parts = [
              pw.text.trim(),
              pw.trim(),
              pw.length,
              pw.indexOf("hello"),
              pw + "|" + pw.text,
              `${'$'}{pw}`,
              String(pw),
              pw.ok
            ];
            return parts.join("~");
        """.trimIndent()
        val res = runScript(code)
        assertFalse(res.output, res.isError)
        assertEquals(
            "hello world~hello world~11~0~hello world|hello world~hello world~hello world~true",
            res.output.trim(),
        )
        assertEquals(listOf("echo hello world"), executed)
    }

    @Test
    fun 直接返回字符串包装对象可作为脚本最终return值() {
        val res = runScript("var pw = tools.shell({command: \"echo hello world\"}); return pw;")
        assertFalse(res.output, res.isError)
        assertEquals("hello world", res.output.trim())
    }

    @Test
    fun artifact结构化data在直接返回对象上可读() {
        val res = runScript(
            """
            var r = tools.read_file({path: "a.txt"});
            return JSON.stringify({k: r.data.k, n: r.data.n, ok: r.ok, summary: r.summary, latex: r.latex});
            """.trimIndent(),
        )
        assertFalse(res.output, res.isError)
        assertEquals("""{"k":"v","n":3,"ok":true,"summary":"sum","latex":"x^2"}""", res.output.trim())
    }

    @Test
    fun 直接调用失败错误信息含工具名退出码stderr行号原始参数与建议() {
        val code = """
            var m = "none";
            try {
              tools.shell({command: "false-cmd-x"});
            } catch (e) {
              m = e.message;
            }
            return m;
        """.trimIndent()
        val res = runScript(code)
        assertFalse(res.output, res.isError)
        assertTrue("应含工具名：" + res.output, res.output.contains("工具：shell"))
        assertTrue("应含退出码：" + res.output, res.output.contains("退出码"))
        assertTrue("应含 stderr 片段：" + res.output, res.output.contains("Can't connect") || res.output.contains("command not found"))
        assertTrue("应含行号定位：" + res.output, res.output.contains("第 3 行"))
        assertTrue("应含出错源码行：" + res.output, res.output.contains("tools.shell"))
        assertTrue("应含原始调用参数：" + res.output, res.output.contains("command=false-cmd-x"))
        assertTrue("应给出 try/catch 或 tools.try 建议：" + res.output, res.output.contains("tools.try"))
    }

    @Test
    fun 数据库服务未启动失败给出专项拉起建议() {
        val res = runScript(
            """
            var m = "none";
            try {
              tools.db_shell({command: "mysql -uroot"});
            } catch (e) {
              m = e.message;
            }
            return m;
            """.trimIndent(),
        )
        assertFalse(res.output, res.isError)
        assertTrue(res.output.contains("apk_tool(action=\"service\", packages=\"mariadb\")"))
        assertTrue(res.output.contains("ERROR 2002"))
    }

    @Test
    fun 失败可被toolsTry捕获且保持对象contract() {
        val res = runScript(
            """
            var a = tools.try("shell", {command: "boom"});
            var b = tools.shell({command: "ok"});
            return (a.ok === false && a.error.indexOf("退出码") >= 0 ? "caught" : "miss") + "|" + b;
            """.trimIndent(),
        )
        assertFalse(res.output, res.isError)
        assertTrue(res.output.startsWith("caught|"))
    }

    @Test
    fun 业务非零退出不附参数签名误导提示() {
        val res = runScript(
            """
            var m = "none";
            try { tools.db_shell({command: "mysql -uroot"}); } catch (e) { m = e.message; }
            return m;
            """.trimIndent(),
        )
        assertFalse(res.output, res.isError)
        assertFalse("业务失败不应误导模型改参数：" + res.output, res.output.contains("参数签名参考"))
    }
}
