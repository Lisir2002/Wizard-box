package com.wizard.wmb.data

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.linux.LinuxSession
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
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 容器工具目录拉取回归测试：
 * 防止完整 manifest JSON 超过 LinuxSession 64K 捕获上限后被截断成半截 JSON，
 * 导致整个容器工具目录解析失败、所有容器工具不可用。
 */
class ContainerCatalogFetchTest {

    /** 用真实 56 个 tool.json 构造与 wmb-tool 一致字段顺序且带 64 位 hash 的 JSON 数组 */
    private fun largeCatalogJson(): String {
        val arr = JSONArray()
        for (name in TestToolFixtures.preloadNames.sorted()) {
            val manifest = TestToolFixtures.manifest(name)
            arr.put(
                JSONObject()
                    .put("name", name)
                    .put("scope", "global")
                    .put("version", manifest.optString("version"))
                    .put("title", manifest.optString("title"))
                    .put("path", "/var/lib/wizard/tools/$name")
                    .put("hash", "a9ef7784949e22f4922e95474a43553852be68481dfa40f3b1d7f0".take(64))
                    .put("manifest", manifest),
            )
        }
        return arr.toString()
    }

    private class FakeBase64Shell(val rawJson: String, val listExitCode: Int = 0) {
        val commands = mutableListOf<String>()
        val b64Wrapped: String = if (listExitCode == 0) {
            Base64.getEncoder().encodeToString(rawJson.toByteArray(StandardCharsets.UTF_8))
        } else ""

        fun run(command: String): RunResult {
            commands += command
            return when {
                command.startsWith("rm -rf ") -> RunResult("", 0)
                command.contains("/usr/local/bin/wmb-tool list --json") -> {
                    val header = "__WMB_LIST_CODE__$listExitCode\n__WMB_LIST_B64SIZE__${b64Wrapped.length}\n"
                    val err = if (listExitCode == 0) "wmb-tool: warning [INFO] non-fatal\n" else "wmb-tool: 工具清单损坏\n"
                    RunResult(header + err, 0)
                }
                command.startsWith("tail -c +") -> {
                    val start1 = Regex("""tail -c \+(\d+)""").find(command)!!.groupValues[1].toInt()
                    val count = Regex("""head -c (\d+)""").find(command)!!.groupValues[1].toInt()
                    val from = start1 - 1
                    val to = minOf(b64Wrapped.length, from + count)
                    val raw = if (from >= b64Wrapped.length) "" else b64Wrapped.substring(from, to)
                    // 模拟 PTY 的 CRLF 换行，并套用 LinuxSession 的 64K 截断以验证分块永不超限
                    val withCrlf = raw.replace("\n", "\r\n") + if (raw.isEmpty()) "" else "\r\n"
                    val capped = if (withCrlf.length > LinuxSession.MAX_CAPTURE_CHARS) {
                        withCrlf.substring(0, LinuxSession.MAX_CAPTURE_CHARS) + "\n…（输出过长，后续内容已省略）\n"
                    } else withCrlf
                    RunResult(capped, 0)
                }
                else -> RunResult("", 0)
            }
        }
    }

    @Test
    fun 超过64K捕获上限的56工具目录经分块取回完整解析() = runBlocking {
        val rawJson = largeCatalogJson()
        assertTrue("前置条件：模拟目录须超过 64K 捕获上限，实际 ${rawJson.length}", rawJson.length > LinuxSession.MAX_CAPTURE_CHARS)
        val shell = FakeBase64Shell(rawJson)
        val runner = ContainerToolRunner(runCommand = { cmd, _ -> shell.run(cmd) })

        val catalog = ContainerToolCatalog(
            listProvider = { runner.list() },
            executor = ContainerToolExecutor { _, _ -> ToolOutcome("ok") },
        )
        val loaded = catalog.load()
        assertNull("目录解析不应失败：" + loaded.error, loaded.error)
        assertEquals(TestToolFixtures.preloadNames.toSet(), loaded.tools.map { it.spec.name }.toSet())
        assertEquals(TestToolFixtures.preloadNames.size, loaded.tools.size)
        // 中文描述完整，无 UTF-8 跨块损坏产生的 U+FFFD
        for (t in loaded.tools) {
            assertFalse(t.spec.description.contains('\uFFFD'))
        }
        // 切片响应均未触碰 64K 会话捕获上限，且最后清理了临时目录
        assertTrue(shell.commands.count { it.startsWith("tail -c +") } >= 2)
        assertTrue(shell.commands.last().startsWith("rm -rf "))
    }

    @Test
    fun wmb_tool非零退出时返回明确错误码与stderr尾部() = runBlocking {
        val shell = FakeBase64Shell("", listExitCode = 2)
        val runner = ContainerToolRunner(runCommand = { cmd, _ -> shell.run(cmd) })
        val res = runner.list()
        assertEquals(2, res.exitCode)
        assertTrue(res.output.contains("工具清单损坏"))
        assertFalse(shell.commands.any { it.startsWith("tail -c +") })
        assertTrue(shell.commands.last().startsWith("rm -rf "))
    }

    @Test
    fun extractJsonArray容忍带方括号日志噪声且不误取短数字数组() {
        val rawJson = largeCatalogJson()
        val noisy = "[INFO] shell starting\n[1] background job\n" + rawJson + "\n[DONE] finished\n"
        val parsed = ContainerToolCatalog.extractJsonArray(noisy)
        assertNotNull(parsed)
        assertEquals(56, parsed!!.length())
        assertEquals("apk_tool", parsed.getJSONObject(0).getString("name"))
    }

    @Test
    fun extractJsonArray对纯数组输出直接解析() {
        val parsed = ContainerToolCatalog.extractJsonArray(""" [{"name":"a"},{"name":"b"}] """)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.length())
    }
}
