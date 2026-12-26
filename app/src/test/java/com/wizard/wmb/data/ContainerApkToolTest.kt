package com.wizard.wmb.data

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.AgentTools
import com.wizard.wmb.core.agent.CodeModePolicy
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.ToolHost
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.ToolProgressReporter
import com.wizard.wmb.core.agent.ToolProgressUpdate
import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import com.wizard.wmb.linux.RunResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 第十四阶段：apk_tool 迁到容器预置包，以及进度工具经 wmb-tool 进度通道 →
 * ContainerToolRunner 流式路径 → ToolProgressReporter 的宿主链路。
 */
class ContainerApkToolTest {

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

    private fun markerOutput(exit: Int, stdout: String, stderr: String): String =
        "__WMB_EXIT__$exit\n__WMB_OUT__\n$stdout\n__WMB_ERR__\n$stderr"

    private fun progressLine(percent: Int?, text: String): String =
        JSONObject().put("percent", percent ?: JSONObject.NULL).put("text", text).toString() + "\n"

    @Test
    fun apk_tool移出Kotlin注册表并进入四十五个容器工具且审批来自tool_json() {
        val descriptor = TestToolFixtures.descriptor("apk_tool")
        assertEquals("安装容器软件包", descriptor.title)
        assertEquals("环境与命令", descriptor.group)
        assertEquals("python3", descriptor.runtime)
        assertEquals("text", descriptor.output)
        assertEquals(250, descriptor.timeoutSec)
        assertFalse(descriptor.readOnly)
        assertTrue(descriptor.stateChange)
        assertTrue("tool.json 应声明进度模式", descriptor.progress)
        assertEquals("action", descriptor.approvalMode)
        assertEquals("action", descriptor.approvalParam)
        assertEquals(listOf("install", "update"), descriptor.approvalValues)
        assertEquals(listOf("安装", "安装软件", "软件包", "apk", "package", "python", "依赖", "环境"), descriptor.keywords)
        assertTrue(descriptor.aliases.isEmpty())
        assertTrue(descriptor.notFor.isEmpty())
        val props = descriptor.parameters.getJSONObject("properties")
        assertTrue(props.has("action") && props.has("packages"))
        val required = descriptor.parameters.getJSONArray("required")
        assertEquals(1, required.length())
        assertEquals("action", required.getString(0))
        assertTrue(descriptor.description.startsWith("在容器的 Alpine Linux 环境里查询或安装命令包。"))

        val tool = descriptor.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertTrue("install 需要审批", tool.requiresApproval(JSONObject().put("action", "install")))
        assertTrue("update 需要审批", tool.requiresApproval(JSONObject().put("action", " UPDATE ")))
        assertFalse("search 不需要审批", tool.requiresApproval(JSONObject().put("action", "search")))
        assertFalse("info 不需要审批", tool.requiresApproval(JSONObject().put("action", "info")))
        assertFalse("list 不需要审批", tool.requiresApproval(JSONObject().put("action", "list")))
        assertFalse("缺少 action 不触发审批", tool.requiresApproval(JSONObject()))
        assertEquals("按操作审批", tool.riskSummary)
        assertTrue(tool.approvalSummary!!.contains("install"))

        assertTrue("apk_tool" in CodeModeRegistry.CONTAINER_TOOL_NAMES)
        assertEquals(45, CodeModeRegistry.CONTAINER_TOOL_NAMES.size)
        assertFalse(CodeModeRegistry.METADATA.containsKey("apk_tool"))
        val staticNames = AgentTools.registry(fakeHost()).map { it.spec.name }
        assertFalse("apk_tool 应已移出 Kotlin 注册表", "apk_tool" in staticNames)
        assertFalse("静态状态变更表不再包含 apk_tool", CodeModePolicy.isStateChange("apk_tool"))
        assertTrue("stateChange 由 tool.json 声明", CodeModePolicy.isStateChange("apk_tool", tool))
        val hostMethods = ToolHost::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("ToolHost 不应再声明 apkTool", "apkTool" in hostMethods)
        val implMethods = AgentToolHost::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("AgentToolHost 不应再实现 apkTool", "apkTool" in implMethods)
        assertFalse("ApkProgressParser 已删除并迁入 Python", File("src/main/java/com/wizard/wmb/data/ApkProgressParser.kt").isFile ||
            File("app/src/main/java/com/wizard/wmb/data/ApkProgressParser.kt").isFile)
        assertFalse("普通工具保持默认非进度模式", TestToolFixtures.descriptor("read_file").progress)
    }

    @Test
    fun 提示词按apk_tool能力判断输出安装规则() {
        fun promptFor(vararg names: String): String = AgentPromptBuilder().build(
            AgentPromptContext(model = "test-model", toolNames = names.toSet()),
        ).text
        val withApk = promptFor("apk_tool")
        assertTrue(withApk.contains("apk_tool 的 search 查包名"))
        assertTrue(withApk.contains("install/update 需要用户确认"))
        assertFalse(promptFor("shell", "read_file").contains("apk_tool 的 search 查包名"))
    }

    @Test
    fun 流式执行调用runApk回调转发进度且结果与进度严格分离() = runBlocking {
        val commands = mutableListOf<String>()
        val apkCommands = mutableListOf<String>()
        val apkTimeouts = mutableListOf<Long>()
        val raw = buildString {
            append(progressLine(null, "正在解析软件包索引…"))
            append(progressLine(5, "正在下载软件包"))
            append(progressLine(42, "正在下载软件包"))
            append(progressLine(100, "软件包安装完成"))
            append("__WMB_EXIT__0\n__WMB_OUT__\n")
            append("安装完成，可以重新执行刚才缺少命令的操作。\n退出码 0\n")
            append("{\"percent\":99,\"text\":\"这不是进度\"}\n")
            append("__WMB_ERR__\n")
        }
        val chunks = listOf(
            "{\"percent\": null, \"text\": \"正在解析软件包索引…\"}\n{\"percent\": 5, \"te",
            "xt\": \"正在下载软件包\"}\n{\"percent\": 42, \"text\": \"正在下载软件包\"}\n",
            "{\"percent\": 100, \"text\": \"软件包安装完成\"}\n__WMB_EXIT__0\n__WMB_OUT__\n安装完成，可以重新执行刚才缺少命令的操作。\n退出码 0\n{\"percent\":99,\"text\":\"这不是进度\"}\n__WMB_ERR__\n",
        )
        val runner = ContainerToolRunner(
            runCommand = { command, _ ->
                commands += command
                RunResult("", 0)
            },
            runUnprivilegedCommand = { _, _ -> RunResult("", 0) },
            runApkStream = { command, timeoutMs, onOutput ->
                apkCommands += command
                apkTimeouts += timeoutMs
                chunks.forEach { onOutput(it) }
                RunResult(raw, 0)
            },
        )
        val updates = mutableListOf<ToolProgressUpdate>()
        val outcome = withContext(ToolProgressReporter { updates += it }) {
            runner.execute(
                TestToolFixtures.descriptor("apk_tool"),
                JSONObject().put("action", "install").put("packages", "curl"),
            )
        }
        assertFalse(outcome.isError)
        assertEquals(
            listOf(
                ToolProgressUpdate(null, "正在解析软件包索引…"),
                ToolProgressUpdate(5, "正在下载软件包"),
                ToolProgressUpdate(42, "正在下载软件包"),
                ToolProgressUpdate(100, "软件包安装完成"),
            ),
            updates,
        )
        assertTrue(outcome.output.startsWith("安装完成，可以重新执行刚才缺少命令的操作。\n退出码 0\n"))
        assertTrue("最终输出中的同名 JSON 行不应被当作进度过滤", outcome.output.contains("{\"percent\":99,\"text\":\"这不是进度\"}"))
        assertFalse("结果中不能包含进度事件", outcome.output.contains("正在解析软件包索引…") || outcome.output.contains("正在下载软件包"))
        assertEquals(1, apkCommands.size)
        assertEquals(255_000L, apkTimeouts.single())
        val apkScript = apkCommands.single()
        assertTrue(apkScript.contains("export WMB_TOOL_PROGRESS_FD=3;"))
        assertTrue(apkScript.contains("/usr/local/bin/wmb-tool run 'apk_tool' 3>&1 < "))
        assertTrue(apkScript.indexOf("3>&1") < apkScript.indexOf(" > '/root/.cache/wizard-tools/invoke-"))
        assertFalse("apk 参数不应进入命令行", apkScript.contains("curl"))
        assertTrue("普通 runCommand 不执行 wmb-tool run", commands.none { it.contains("/usr/local/bin/wmb-tool run") })
        assertTrue(commands.any { it.startsWith("rm -rf '/root/.cache/wizard-tools/invoke-") })
    }

    @Test
    fun 流式执行无进度输出时正常解析超时剔除进度且无回调时回退普通路径() = runBlocking {
        // 1) 没有任何进度行：reporter 不触发，最终输出正常解析
        val noProgressUpdates = mutableListOf<ToolProgressUpdate>()
        val noProgressRunner = ContainerToolRunner(
            runCommand = { _, _ -> RunResult("", 0) },
            runUnprivilegedCommand = { _, _ -> RunResult("", 0) },
            runApkStream = { _, _, onOutput ->
                onOutput(markerOutput(0, "更新完成", ""))
                RunResult(markerOutput(0, "更新完成", ""), 0)
            },
        )
        val ok = withContext(ToolProgressReporter { noProgressUpdates += it }) {
            noProgressRunner.execute(TestToolFixtures.descriptor("apk_tool"), JSONObject().put("action", "update"))
        }
        assertFalse(ok.isError)
        assertEquals("更新完成", ok.output)
        assertTrue(noProgressUpdates.isEmpty())

        // 2) 超时没有结果标记：进度 JSON 不能混入错误摘要
        val timeoutUpdates = mutableListOf<ToolProgressUpdate>()
        val progressOnly = progressLine(null, "正在更新软件包索引…") + progressLine(42, "正在下载软件包")
        val timeoutRunner = ContainerToolRunner(
            runCommand = { _, _ -> RunResult("", 0) },
            runUnprivilegedCommand = { _, _ -> RunResult("", 0) },
            runApkStream = { _, _, onOutput ->
                onOutput(progressOnly)
                RunResult(progressOnly, -1)
            },
        )
        val failed = withContext(ToolProgressReporter { timeoutUpdates += it }) {
            timeoutRunner.execute(TestToolFixtures.descriptor("apk_tool"), JSONObject().put("action", "update"))
        }
        assertTrue(failed.isError)
        assertTrue(failed.output.contains("超时或被中断"))
        assertFalse("超时错误不应带出进度 JSON", failed.output.contains("percent") || failed.output.contains("正在下载软件包"))
        assertEquals(
            listOf(ToolProgressUpdate(null, "正在更新软件包索引…"), ToolProgressUpdate(42, "正在下载软件包")),
            timeoutUpdates,
        )

        // 3) 未注入 runApk 回调时回退普通执行路径，不启用 fd3，但仍能正常解析结果
        val fallbackCommands = mutableListOf<String>()
        val fallback = ContainerToolRunner { command, _ ->
            fallbackCommands += command
            if (command.contains("/usr/local/bin/wmb-tool run ")) {
                RunResult(markerOutput(0, "安装完成，可以重新执行刚才缺少命令的操作。\n退出码 0\nok", ""), 0)
            } else {
                RunResult("", 0)
            }
        }.execute(TestToolFixtures.descriptor("apk_tool"), JSONObject().put("action", "install").put("packages", "git"))
        assertFalse(fallback.isError)
        assertTrue(fallback.output.contains("退出码 0\nok"))
        val runScript = fallbackCommands.first { it.contains("/usr/local/bin/wmb-tool run ") }
        assertFalse(runScript.contains("WMB_TOOL_PROGRESS_FD"))
        assertFalse(runScript.contains("3>&1"))
    }

    @Test
    fun 普通容器工具不进入流式runApk路径且进度行解析保持严格() = runBlocking {
        var apkCalled = 0
        val commands = mutableListOf<String>()
        val runner = ContainerToolRunner(
            runCommand = { command, _ ->
                commands += command
                if (command.contains("/usr/local/bin/wmb-tool run ")) {
                    RunResult(markerOutput(0, "文件内容", ""), 0)
                } else {
                    RunResult("", 0)
                }
            },
            runUnprivilegedCommand = { _, _ -> RunResult("", 0) },
            runApkStream = { _, _, _ ->
                apkCalled++
                RunResult("", 0)
            },
        )
        val outcome = runner.execute(TestToolFixtures.descriptor("read_file"), JSONObject().put("path", "a.txt"))
        assertFalse(outcome.isError)
        assertEquals("文件内容", outcome.output)
        assertEquals(0, apkCalled)
        val command = commands.first { it.contains("/usr/local/bin/wmb-tool run ") }
        assertFalse(command.contains("WMB_TOOL_PROGRESS_FD"))
        assertFalse(command.contains("3>&1"))

        // 流式解析：跨 chunk、exit 标记后的输出不再按进度解析、非法进度行忽略
        val parser = ContainerProgressStreamParser()
        val parsed = mutableListOf<ToolProgressUpdate>()
        parsed += parser.feed("{\"percent\":null,\"text\":\"正在解析软件包索引…\"}\n{\"per")
        parsed += parser.feed("cent\":5,\"text\":\"正在下载软件包\"}\r\nnot-json\n{\"percent\":\"x\",\"text\":\"bad\"}\n__WMB_EXIT__0\n{\"percent\":99,\"text\":\"不是进度\"}\n")
        assertEquals(
            listOf(
                ToolProgressUpdate(null, "正在解析软件包索引…"),
                ToolProgressUpdate(5, "正在下载软件包"),
            ),
            parsed,
        )
        assertTrue("exit 标记后的 chunk 全部忽略", parser.feed("{\"percent\":100,\"text\":\"完成\"}\n").isEmpty())
        assertNull(parseProgressEventLine("{\"percent\":1,\"text\":\"x\",\"extra\":2}"))
        assertNotNull(parseProgressEventLine("{\"percent\":101,\"text\":\"x\"}")?.let { ToolProgressUpdate(100, "x") })
        assertEquals(100, parseProgressEventLine("{\"percent\":101,\"text\":\"x\"}")!!.percent)
    }

    @Test
    fun Repository向容器执行器注入linuxEnv的runApk流式回调() {
        fun source(rel: String): String = listOf(
            File("src/main/java/$rel"),
            File("app/src/main/java/$rel"),
        ).first { it.isFile }.readText()
        val repository = source("com/wizard/wmb/data/Repository.kt")
        assertTrue("Repository 应显式注入 runApkStream", repository.contains("runApkStream = { command, timeoutMs, onOutput -> linuxEnv.runApk(command, timeoutMs, onOutput) }"))
        assertTrue(repository.contains("ContainerToolRunner("))
        val runner = source("com/wizard/wmb/data/ContainerToolRunner.kt")
        assertTrue(runner.contains("private val runApkStream:"))
        assertTrue(runner.contains("3>&1"))
        assertTrue(runner.contains("WMB_TOOL_PROGRESS_FD=3"))
    }
}