package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.AiToolSpec
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeScriptAccuracyTest {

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

    private val executed = mutableListOf<String>()

    private fun buildRegistry(): CodeModeRegistry = CodeModeRegistry(
        listOf(
            fakeTool("shell", JSONObject().put("command", JSONObject().put("type", "string")), listOf("command")) { args ->
                val cmd = args.optString("command")
                executed.add(cmd)
                if (cmd == "boom") ToolOutcome("exit failed\nERROR 2002", true) else ToolOutcome("ran:" + cmd)
            },
            fakeTool(
                "apk_tool",
                JSONObject()
                    .put("action", JSONObject().put("type", "string"))
                    .put("packages", JSONObject().put("type", "string")),
                listOf("action"),
            ) { args ->
                executed.add("apk:" + args.optString("action") + ":" + args.optString("packages"))
                ToolOutcome("apk-ok:" + args.optString("packages"))
            },
            fakeTool("read_file", JSONObject().put("path", JSONObject().put("type", "string")), listOf("path")) { args ->
                ToolOutcome("content-of:" + args.optString("path"))
            },
        ),
    )

    private fun runScript(code: String): CodeExecutionResult {
        executed.clear()
        val r = buildRegistry()
        return sandbox().execute(code, r) { name, args ->
            val tool = r.tool(name) ?: return@execute ToolOutcome("no tool", true)
            runBlocking { tool.run(args) }
        }
    }

    private fun sandbox() = CodeModeSandbox()

    @Test
    fun 中文弯引号与全角标点容错且字符串内部原样保留() {
        val res = runScript("var obj = {“command”： “echo 中文，引号（保留）”}；\nreturn tools.shell(obj);")
        assertFalse(res.output, res.isError)
        assertEquals("ran:echo 中文，引号（保留）", res.output.trim())
        assertEquals(listOf("echo 中文，引号（保留）"), executed)
    }

    @Test
    fun 裸工具名直接调用与字符串简写与参数别名() {
        val res = runScript("var a = shell('ls -la'); var b = shell({cmd: 'pwd'}); return a + '|' + b;")
        assertFalse(res.output, res.isError)
        assertEquals("ran:ls -la|ran:pwd", res.output.trim())
        assertEquals(listOf("ls -la", "pwd"), executed)

        val apk = runScript("return tools.apk_tool({action:'check', package:'php mariadb'});")
        assertFalse(apk.output, apk.isError)
        assertTrue(apk.output.contains("apk-ok:php mariadb"))
        assertEquals(listOf("apk:check:php mariadb"), executed)
    }

    @Test
    fun toolsTry闭包形式捕获错误后脚本可继续() {
        val res = runScript(
            """
            var a = tools.try(() => tools.shell({command:"boom"}));
            var b = tools.shell({command:"ok"});
            return (a.ok === false && a.error.indexOf("exit failed") >= 0 ? "caught" : "miss") + "|" + b;
            """.trimIndent(),
        )
        assertFalse(res.output, res.isError)
        assertEquals("caught|ran:ok", res.output.trim())
        assertEquals(listOf("boom", "ok"), executed)

        val byName = runScript("var a = tools.try('shell', {command:'boom'}); return a.ok === false ? 'nook' : 'yes';")
        assertFalse(byName.output, byName.isError)
        assertTrue(byName.output.contains("nook"))
    }

    @Test
    fun 预检拦截未知工具点调用且在任何工具执行前零副作用() {
        val res = runScript("shell({command:'should_not_run'}); var r = tools.apk_install({packages:'x'}); return r;")
        assertTrue(res.isError)
        assertEquals(0, res.toolCalls)
        assertTrue("预检应在任何工具执行前拦截", executed.isEmpty())
        assertTrue(res.output.contains("没有名为"))
        assertTrue("应给出相近工具建议：" + res.output, res.output.contains("tools.apk_tool"))
        assertTrue(res.output.contains("全部可用工具名"))

        // 字符串里的文本不应被预检误判为工具调用
        val textOnly = runScript("return '参考写法 tools.foobar({a:1}) 不在沙箱里用';")
        assertFalse(textOnly.output, textOnly.isError)
    }

    @Test
    fun 预检拦截require与fetch并给出替代方案() {
        val r1 = runScript("const fs = require('fs');\nreturn fs.readFileSync('/a');")
        assertTrue(r1.isError)
        assertEquals(0, r1.toolCalls)
        assertTrue(r1.output.contains("require"))
        assertTrue(r1.output.contains("read_file"))

        val r2 = runScript("return fetch('https://example.com');")
        assertTrue(r2.isError)
        assertEquals(0, r2.toolCalls)
        assertTrue(r2.output.contains("web_fetch"))
    }

    @Test
    fun 运行时报错附准确行号与出错源码行() {
        val res = runScript("var a = 1;\nvar b = a + missingThing;\nreturn b;\n")
        assertTrue(res.isError)
        assertTrue("应含第 2 行定位：" + res.output, res.output.contains("第 2 行"))
        assertTrue("应含出错源码文本：" + res.output, res.output.contains("var b = a + missingThing;"))
    }

    @Test
    fun 模板字符串内插值正常执行且模板文本里的中文标点不被改写() {
        val res = runScript("var x = 40 + 2; var s = `答案：${'$'}{x}，“你好”`; return s;")
        assertFalse(res.output, res.isError)
        assertEquals("答案：42，“你好”", res.output.trim())
    }

    @Test
    fun codeOnlyView不暴露字符串内import字样() {
        val view = CodeScriptSupport.codeOnlyView("var sql = 'import os; require(\"x\")'; return sql;")
        assertFalse(CodeScriptSupport.preflightUnsupportedHint(view) != null)
    }
}
