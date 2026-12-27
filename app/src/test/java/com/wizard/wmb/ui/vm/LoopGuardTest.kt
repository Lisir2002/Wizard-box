package com.wizard.wmb.ui.vm

import com.wizard.wmb.core.model.AiToolCall
import com.wizard.wmb.core.model.AiToolResult
import com.wizard.wmb.core.model.AiToolRound
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatRole
import com.wizard.wmb.core.model.ConversationContextSummary
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopGuardTest {

    private fun write(path: String, content: String) = AiToolCall("c", "write_file", "{}") to
        JSONObject().put("path", path).put("content", content)

    @Test
    fun 同一路径完全相同内容重复写入被拦截但修改后重写放行() {
        val guard = LoopState()
        val original = "package blog\n\nfun render(title: String): String = \"<h1>\$title</h1>\"\n".repeat(20)
        val (call, args) = write("/root/index.php", original)
        assertNull(guard.check(call, args))
        guard.record(call, args)
        assertNotNull(guard.check(call, args))

        // 同一路径做合理修改后整体重写不应被一刀切拦截（允许模型重写自己的代码）
        val revised = original + "\n// fixed footer\n"
        assertNull(guard.check(call, write("/root/index.php", revised).second))
    }

    @Test
    fun 不同页面共享模板或连接代码绝不因跨文件相似度被误杀() {
        val guard = LoopState()
        val header = "<?php\nrequire_once 'config.php';\n\$pdo = new PDO(\$dsn, DB_USER, DB_PASS);\n" +
            "function e(\$s){ return htmlspecialchars(\$s, ENT_QUOTES); }\n?>\n"
        val adminBody = header + "<div class='admin'><h1>文章列表</h1><table>" + "<tr><td>列表项</td></tr>".repeat(80) + "</table></div>"
        val editBody = header + "<div class='admin'><h1>编辑文章</h1><form method='post'>" + "<input type='text' name='title'/>".repeat(80) + "</form></div>"

        val (adminCall, adminArgs) = write("/root/blog/admin.php", adminBody)
        guard.record(adminCall, adminArgs)

        val (editCall, editArgs) = write("/root/blog/admin_edit.php", editBody)
        assertNull("admin_edit.php 不应被误判为与 admin.php 重复", guard.check(editCall, editArgs))
    }

    @Test
    fun 环境探测前六次放行第七次拦截且apk检查不拦截() {
        val guard = LoopState()
        val call = AiToolCall("c", "shell", "{}")
        repeat(6) { i ->
            assertNull("第 ${i + 1} 次探测应放行", guard.check(call, JSONObject().put("command", "command -v python3 php")))
            guard.record(call, JSONObject().put("command", "command -v python3 php"))
        }
        assertNotNull("第 7 次探测应拦截", guard.check(call, JSONObject().put("command", "which python3")))

        val apkCmd = JSONObject().put("command", "apk info -e mariadb && which mariadbd")
        assertNull(guard.check(call, apkCmd))
    }

    @Test
    fun 进度摘要包含已写入文件并提示不要重复() {
        val rounds = listOf(
            AiToolRound(
                calls = listOf(AiToolCall("c1", "write_file", "{\"path\":\"/root/index.html\",\"content\":\"<html></html>\"}")),
                results = listOf(AiToolResult("c1", "write_file", "已在容器内写入 /root/index.html")),
            ),
        )
        val summary = buildProgressSummary(rounds)
        assertTrue(summary.contains("write_file"))
        assertTrue(summary.contains("/root/index.html"))
        assertTrue(summary.contains("成功"))
        assertTrue(summary.contains("不要再次调用"))
    }

    @Test
    fun 上下文压缩后工具轮次列表不会被别名清空() {
        val history = listOf(
            ChatMessage(
                id = "u1",
                role = ChatRole.User,
                createdAt = 1L,
                text = "写一个 HTML 个人主页",
            ),
        )
        val round = AiToolRound(
            thinking = "先写文件",
            calls = listOf(AiToolCall("c1", "write_file", "{\"path\":\"index.html\",\"content\":\"<html></html>\"}")),
            results = listOf(AiToolResult("c1", "write_file", "已在容器内写入 index.html")),
        )
        val toolRounds = mutableListOf(round)
        val (_, remaining) = resolveContextCompression(history, toolRounds, null)
        assertTrue(remaining !== toolRounds)
        val kept = remaining.toList()
        toolRounds.clear()
        toolRounds.addAll(kept)
        assertEquals(1, toolRounds.size)
        assertEquals("c1", toolRounds.single().calls.single().id)
        assertEquals("先写文件", toolRounds.single().thinking)
    }

    @Test
    fun 长上下文压缩仍保留最近两轮结构化工具调用() {
        val history = (1..70).map { i ->
            ChatMessage(
                id = "m$i",
                role = if (i % 2 == 0) ChatRole.Assistant else ChatRole.User,
                createdAt = i.toLong(),
                text = "历史消息 $i " + "内容".repeat(120),
            )
        }
        val rounds = (1..4).map { i ->
            AiToolRound(
                thinking = "思考 $i",
                calls = listOf(AiToolCall("c$i", "write_file", "{\"path\":\"f$i.html\",\"content\":\"<html>$i</html>\"}")),
                results = listOf(AiToolResult("c$i", "write_file", "已写入 f$i.html")),
            )
        }
        val existing = ConversationContextSummary(
            text = "旧摘要",
            coveredIds = listOf("old1"),
            updatedAt = 1L,
            originalTokens = 1000,
            compressedTokens = 100,
        )
        var saved: Any? = null
        val (_, remaining) = resolveContextCompression(history, rounds, existing) { saved = it }
        assertTrue(saved != null)
        assertEquals(2, remaining.size)
        assertEquals("c3", remaining.first().calls.single().id)
        assertEquals("c4", remaining.last().calls.single().id)
        assertEquals("思考 4", remaining.last().thinking)
    }

    @Test
    fun 原始JSON数组编码保留对象结构() {
        val encoded = encodeRawJsonArray(
            listOf(
                "{\"type\":\"thinking\",\"thinking\":\"先写文件\",\"signature\":\"sig_abc\"}",
            ),
        )
        val array = org.json.JSONArray(encoded)
        assertEquals("thinking", array.getJSONObject(0).getString("type"))
        assertEquals("sig_abc", array.getJSONObject(0).getString("signature"))
    }
}
