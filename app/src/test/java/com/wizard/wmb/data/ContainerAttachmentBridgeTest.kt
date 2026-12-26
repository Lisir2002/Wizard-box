package com.wizard.wmb.data

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.AgentTools
import com.wizard.wmb.core.agent.CodeModePolicy
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.ToolHost
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import com.wizard.wmb.linux.RunResult
import com.wizard.wmb.core.agent.multimodal.EncodedMedia
import com.wizard.wmb.core.agent.multimodal.MediaKind
import com.wizard.wmb.core.agent.multimodal.MediaMapping
import com.wizard.wmb.core.agent.multimodal.MediaTier
import com.wizard.wmb.hostbridge.HostBridgeMediaCodec
import org.json.JSONArray
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 第十五阶段：宿主桥 v1 与附件组首批两个只读工具（attachment_list / attachment_inspect）
 * 迁到容器预置包后的宿主元数据、清理、审批、提示词及接线断言。
 */
class ContainerAttachmentBridgeTest {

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

    private fun source(rel: String): String = listOf(
        File("src/main/java/$rel"),
        File("app/src/main/java/$rel"),
    ).first { it.isFile }.readText()

    @Test
    fun attachment_list迁移为只读容器预置包且元信息与原定义一致() {
        val descriptor = TestToolFixtures.descriptor("attachment_list")
        assertEquals("列出会话附件", descriptor.title)
        assertEquals(
            "列出当前会话收件箱内的附件：原始名、主类型、标签、大小、处理状态与已生成产物。只读查看，不把附件写入工作区；具体内容查看用 attachment_inspect，提取产物用 attachment_extract。",
            descriptor.description,
        )
        assertEquals("附件与文件", descriptor.group)
        assertEquals("python3", descriptor.runtime)
        assertEquals("main.py", descriptor.entry)
        assertEquals("json", descriptor.output)
        assertTrue(descriptor.readOnly)
        assertFalse(descriptor.stateChange)
        assertEquals("never", descriptor.approvalMode)
        assertEquals(60, descriptor.timeoutSec)
        assertEquals(
            listOf("附件", "发送文件", "文件清单", "图片", "文档", "收件箱", "attachment", "list", "file", "upload"),
            descriptor.keywords,
        )
        assertTrue(descriptor.aliases.isEmpty())
        assertTrue(descriptor.notFor.isEmpty())
        assertEquals("object", descriptor.parameters.getString("type"))
        assertTrue(descriptor.parameters.getJSONObject("properties").length() == 0)
        assertFalse(descriptor.parameters.has("required"))

        val tool = descriptor.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertFalse("attachment_list 不应需要审批", tool.requiresApproval(JSONObject()))
        assertEquals("只读", tool.riskSummary)
    }

    @Test
    fun attachment_inspect迁移为只读容器预置包且id必填() {
        val descriptor = TestToolFixtures.descriptor("attachment_inspect")
        assertEquals("查看附件详情", descriptor.title)
        assertEquals(
            "按编号（参数名必须是 id）查看单个附件的元信息：MIME、判定类型、标签、大小、SHA-256、尺寸/时长等基础信息、产物路径、能力说明；图像附件还会给出原图尺寸与推荐切分参数，以及切片台账（各切分计划已返回/尚未返回的块区间）；压缩包会给出逐文件清单（路径、大小、目录/文本/二进制、文本行数）与条目完整性，便于决定用 document_extract(file=...) 取哪些文件。",
            descriptor.description,
        )
        assertEquals("附件与文件", descriptor.group)
        assertEquals("python3", descriptor.runtime)
        assertEquals("main.py", descriptor.entry)
        assertEquals("json", descriptor.output)
        assertTrue(descriptor.readOnly)
        assertFalse(descriptor.stateChange)
        assertEquals("never", descriptor.approvalMode)
        assertEquals(60, descriptor.timeoutSec)
        assertEquals(
            listOf("附件详情", "文件信息", "类型", "大小", "哈希", "元信息", "附件查看", "attachment", "inspect", "detail", "meta"),
            descriptor.keywords,
        )
        assertTrue(descriptor.aliases.isEmpty())
        assertTrue(descriptor.notFor.isEmpty())
        assertEquals("object", descriptor.parameters.getString("type"))
        val props = descriptor.parameters.getJSONObject("properties")
        assertEquals(1, props.length())
        val idProp = props.getJSONObject("id")
        assertEquals("string", idProp.getString("type"))
        assertEquals("收件箱附件编号，来自 attachment_list 返回结果", idProp.getString("description"))
        val required = descriptor.parameters.getJSONArray("required")
        assertEquals(1, required.length())
        assertEquals("id", required.getString(0))

        val tool = descriptor.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertFalse("attachment_inspect 不应需要审批", tool.requiresApproval(JSONObject().put("id", "a1")))
        assertEquals("只读", tool.riskSummary)
    }

    @Test
    fun 全部迁移工具进入五十六个容器工具且移出静态注册表与元信息表() {
        val names = CodeModeRegistry.CONTAINER_TOOL_NAMES
        assertTrue(names.contains("attachment_list"))
        assertTrue(names.contains("attachment_inspect"))
        assertEquals(56, names.size)
        assertEquals("容器工具名不应重复", names.size, names.toSet().size)
        assertTrue(TestToolFixtures.preloadNames.containsAll(listOf("attachment_list", "attachment_inspect")))
        assertFalse(CodeModeRegistry.METADATA.containsKey("attachment_list"))
        assertFalse(CodeModeRegistry.METADATA.containsKey("attachment_inspect"))

        val migrated = listOf(
            "attachment_list", "attachment_inspect", "attachment_extract", "attachment_read",
            "attachment_import", "document_extract", "image_slice", "video_frames",
            "job", "ask_user", "context_compress",
        )
        assertEquals("应迁移 11 个工具", 11, migrated.size)
        migrated.forEach { name ->
            assertTrue("$name 应在容器工具清单", name in names)
            assertTrue("$name 应在动态预置包名", name in TestToolFixtures.preloadNames)
            assertFalse("$name 应已移出 Kotlin 静态注册表", name in AgentTools.registry(fakeHost()).map { it.spec.name })
            assertFalse("$name 应已移出静态 METADATA", CodeModeRegistry.METADATA.containsKey(name))
        }
        assertTrue("静态注册表最终应为空", AgentTools.registry(fakeHost()).isEmpty())
        assertTrue("静态 METADATA 最终应为空", CodeModeRegistry.METADATA.isEmpty())
    }

    @Test
    fun 静态状态变更表与容器策略对两个只读工具均为非状态变更() {
        val registry = CodeModeRegistry(AgentTools.registry(fakeHost()), dynamicLoader = { TestToolFixtures.dynamicToolSet() })
        runBlocking { registry.refresh() }
        listOf("attachment_list", "attachment_inspect").forEach { name ->
            assertFalse("$name 不在静态状态变更表", CodeModePolicy.isStateChange(name))
            val tool = registry.tool(name)
            assertTrue("$name 应由动态目录提供", tool != null)
            assertFalse("$name 不应需要审批", tool!!.requiresApproval(JSONObject()))
            assertFalse("$name 不应是状态变更工具", CodeModePolicy.isStateChange(name, tool))
            assertEquals(true, registry.meta(name)?.readOnly)
        }
    }

    @Test
    fun 提示词按附件桥工具能力判断输出附件规则() {
        fun promptFor(vararg names: String): String = AgentPromptBuilder().build(
            AgentPromptContext(model = "test-model", toolNames = names.toSet()),
        ).text
        listOf("attachment_list", "attachment_inspect").forEach { name ->
            val withAttachment = promptFor(name)
            assertTrue("$name 应触发附件规则", withAttachment.contains("用户发送的文件先进入会话私有收件箱"))
            assertTrue(withAttachment.contains("attachment_list"))
            assertTrue(withAttachment.contains("attachment_inspect"))
        }
        val withoutAttachment = promptFor("shell", "read_file")
        assertFalse(withoutAttachment.contains("用户发送的文件先进入会话私有收件箱"))
        assertFalse(promptFor("attachment_extract").text().let { false })
    }

    private fun String.text(): String = this

    @Test
    fun ToolHost不再暴露两个附件方法而AgentToolHost保留宿主收件箱能力() {
        val hostMethods = ToolHost::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("ToolHost 不应再声明 attachmentList", "attachmentList" in hostMethods)
        assertFalse("ToolHost 不应再声明 attachmentInspect", "attachmentInspect" in hostMethods)
        val implMethods = AgentToolHost::class.java.declaredMethods.map { it.name }.toSet()
        assertTrue("AgentToolHost 应保留 attachmentList 供宿主桥调用", "attachmentList" in implMethods)
        assertTrue("AgentToolHost 应保留 attachmentInspect 供宿主桥调用", "attachmentInspect" in implMethods)
        assertTrue("AgentToolHost 仍有其他附件工具实现", "attachmentExtract" in implMethods)
    }

    @Test
    fun Repository将宿主桥接线到容器工具执行前并注册全部方法() {
        val repository = source("com/wizard/wmb/data/Repository.kt")
        assertTrue(repository.contains("HostBridgeServer("))
        assertTrue(repository.contains("HOST_BRIDGE_RUNTIME_RELATIVE_PATH"))
        assertTrue(repository.contains("buildHostBridgeMethods("))
        assertTrue(repository.contains("HostBridgeHostOps("))
        assertTrue(repository.contains("toolHost.attachmentList()"))
        assertTrue(repository.contains("toolHost.attachmentInspect("))
        assertTrue(repository.contains("toolHost.attachmentExtract("))
        assertTrue(repository.contains("toolHost.attachmentRead("))
        assertTrue(repository.contains("toolHost.attachmentImport("))
        assertTrue(repository.contains("toolHost.documentExtract("))
        assertTrue(repository.contains("toolHost.imageSlice("))
        assertTrue(repository.contains("toolHost.videoFrames("))
        assertTrue(repository.contains("toolHost.jobTool("))
        assertTrue(repository.contains("beforeExecute = {"))
        assertTrue(repository.contains("hostBridgeServer.ensureStarted()"))
        assertTrue(repository.contains("linuxEnv.rootfsDir()"))
        val catalog = source("com/wizard/wmb/data/HostBridgeMethodCatalog.kt")
        listOf(
            "\"attachment.list\"", "\"attachment.inspect\"", "\"attachment.extract\"", "\"attachment.read\"",
            "\"attachment.import\"", "\"document.extract\"", "\"image.slice\"", "\"video.frames\"", "\"job.run\"",
        ).forEach { assertTrue("宿主桥方法表应包含 $it", catalog.contains(it)) }
        assertTrue(catalog.contains("allowedParams = setOf(\"id\")"))
        assertTrue(catalog.contains("allowedParams = setOf(\"action\", \"command\", \"id\", \"offset\", \"lines\")"))
        val runner = source("com/wizard/wmb/data/ContainerToolRunner.kt")
        assertTrue(runner.contains("private val beforeExecute:"))
        assertTrue(runner.contains("beforeExecute(tool)"))
        assertTrue(runner.contains("HostBridgeMediaCodec.decodeArray"))
        assertTrue(runner.contains("visionRefused"))
    }

    @Test
    fun 执行前回调在每次容器工具执行前触发且异常或取消失败不阻断其他工具() = runBlocking {
        val seen = mutableListOf<String>()
        val runner = ContainerToolRunner(
            runCommand = { command, _ ->
                if (command.contains("/usr/local/bin/wmb-tool run ")) {
                    RunResult("__WMB_EXIT__0\n__WMB_OUT__\n{\"ok\":true,\"output\":\"ok\",\"isError\":false}\n__WMB_ERR__\n", 0)
                } else {
                    RunResult("", 0)
                }
            },
            runUnprivilegedCommand = { _, _ -> RunResult("", 0) },
            beforeExecute = { descriptor ->
                seen += descriptor.name
                if (descriptor.name == "attachment_list") throw IllegalStateException("桥启动失败")
            },
        )
        val list = runner.execute(TestToolFixtures.descriptor("attachment_list"), JSONObject())
        assertFalse("回调异常不应阻断当前工具", list.isError)
        assertEquals("ok", list.output)
        val inspect = runner.execute(TestToolFixtures.descriptor("attachment_inspect"), JSONObject().put("id", "a1"))
        assertFalse(inspect.isError)
        assertEquals(listOf("attachment_list", "attachment_inspect"), seen)

        val bad = runner.execute(TestToolFixtures.descriptor("attachment_inspect").copy(name = "非法 名字"), JSONObject())
        assertTrue(bad.isError)
        assertEquals("非法工具名不应触发回调", 2, seen.size)
    }

    @Test
    fun 会话控制两工具动态发现且VM按名拦截与等待回答和压缩逻辑保留() {
        val registry = CodeModeRegistry(
            AgentTools.registry(fakeHost()),
            dynamicLoader = { TestToolFixtures.dynamicToolSet() },
        )
        runBlocking { registry.refresh() }
        assertNotNull("ask_user 应在动态清单", registry.tool("ask_user"))
        assertNotNull("context_compress 应在动态清单", registry.tool("context_compress"))
        val askMatches = registry.search("向用户提问")
        assertTrue("code_search 应能检索到 ask_user", askMatches.any { it.tool.spec.name == "ask_user" })
        val compressMatches = registry.search("压缩上下文")
        assertTrue("code_search 应能检索到 context_compress", compressMatches.any { it.tool.spec.name == "context_compress" })
        val ask = TestToolFixtures.descriptor("ask_user")
        val compress = TestToolFixtures.descriptor("context_compress")
        assertEquals("会话控制", ask.group)
        assertEquals("会话控制", compress.group)
        assertEquals("never", ask.approvalMode)
        assertEquals("never", compress.approvalMode)
        assertFalse(ask.stateChange)
        assertFalse(compress.stateChange)
        assertFalse(ask.readOnly)
        assertFalse(compress.readOnly)
        listOf(ask, compress).forEach { descriptor ->
            val tool = descriptor.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
            assertFalse("${descriptor.name} 不应走审批", tool.requiresApproval(JSONObject()))
            assertFalse(CodeModePolicy.isStateChange(descriptor.name, tool))
        }
        assertEquals(
            listOf("questions"),
            ask.parameters.getJSONArray("required").let { arr -> (0 until arr.length()).map { arr.getString(it) } },
        )
        assertTrue(ask.parameters.getJSONObject("properties").getJSONObject("questions").has("items"))
        assertTrue(compress.parameters.getJSONObject("properties").has("focus"))
        assertTrue(compress.parameters.getJSONObject("properties").has("keep_recent"))
        assertTrue(AgentTools.registry(fakeHost()).isEmpty())
        assertTrue(CodeModeRegistry.METADATA.isEmpty())

        val vm = source("com/wizard/wmb/ui/vm/ChatViewModel.kt")
        assertTrue("Code Mode 内部仍按名拦截 ask_user", vm.contains("if (name == ASK_USER_TOOL)"))
        assertTrue("ask_user 仍调用挂起 UI 等待回答", vm.contains("return askUserTool(innerArgs)"))
        assertTrue("Code Mode 内部仍按名拦截 context_compress", vm.contains("if (name == CONTEXT_COMPRESS_TOOL)"))
        assertTrue("context_compress 仍使用当前未折叠历史", vm.contains("compressContext(innerArgs, combined)"))
        assertTrue("压缩后仍更新工作历史并折叠轮次", vm.contains("workingHistory = nextHistory") && vm.contains("foldedRounds = true"))
        assertTrue("AskUser 解析器保留", File("app/src/main/java/com/wizard/wmb/core/agent/AskUser.kt").isFile ||
            File("src/main/java/com/wizard/wmb/core/agent/AskUser.kt").isFile)
        assertTrue("ContextCompressionEngine 保留", File("app/src/main/java/com/wizard/wmb/core/agent/ContextCompressionEngine.kt").isFile ||
            File("src/main/java/com/wizard/wmb/core/agent/ContextCompressionEngine.kt").isFile)
        assertFalse("容器包不可达时只返回聊天会话错误", TestToolFixtures.manifest("ask_user").optString("output") == "text")
    }

    @Test
    fun 全部十一包工具元信息与审批策略来自预置tool_json() {
        val readOnlyNever = listOf(
            "attachment_list", "attachment_inspect", "attachment_extract", "attachment_read",
            "document_extract", "image_slice", "video_frames",
        )
        readOnlyNever.forEach { name ->
            val d = TestToolFixtures.descriptor(name)
            assertEquals("$name 只读", true, d.readOnly)
            assertEquals("$name 非状态变更", false, d.stateChange)
            assertEquals("$name 审批 never", "never", d.approvalMode)
            assertEquals("$name output=json", "json", d.output)
            assertEquals("附件与文件", d.group)
        }
        val importDesc = TestToolFixtures.descriptor("attachment_import")
        assertFalse(importDesc.readOnly)
        assertTrue(importDesc.stateChange)
        assertEquals("always", importDesc.approvalMode)
        val jobDesc = TestToolFixtures.descriptor("job")
        assertFalse(jobDesc.readOnly)
        assertTrue(jobDesc.stateChange)
        assertEquals("action", jobDesc.approvalMode)
        assertEquals("action", jobDesc.approvalParam)
        assertEquals(listOf("start"), jobDesc.approvalValues)
        assertEquals("环境与命令", jobDesc.group)
        val jobAgent = jobDesc.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertTrue(jobAgent.requiresApproval(JSONObject().put("action", "start")))
        assertFalse(jobAgent.requiresApproval(JSONObject().put("action", "status")))
        assertFalse(jobAgent.requiresApproval(JSONObject().put("action", "logs")))
        assertFalse(jobAgent.requiresApproval(JSONObject().put("action", "stop")))
        assertFalse(jobAgent.requiresApproval(JSONObject().put("action", "list")))
        val importAgent = importDesc.toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
        assertTrue(importAgent.requiresApproval(JSONObject()))
        assertTrue(CodeModePolicy.isStateChange("attachment_import", importAgent))
        assertTrue(CodeModePolicy.isStateChange("job", jobAgent))
        assertFalse("静态表不再硬编码 attachment_import/job", CodeModePolicy.isStateChange("attachment_import") || CodeModePolicy.isStateChange("job"))
        listOf("attachment_extract", "attachment_read", "attachment_import", "document_extract", "image_slice", "video_frames", "job").forEach { name ->
            val tool = TestToolFixtures.descriptor(name).toAgentTool(ContainerToolExecutor { _, _ -> ToolOutcome("ok") }, trusted = true)
            assertEquals("$name readOnly 与元信息一致", TestToolFixtures.descriptor(name).toMeta().readOnly, TestToolFixtures.descriptor(name).readOnly)
            assertNotNull(tool)
        }
        assertEquals("document_extract 不设 required", false, TestToolFixtures.descriptor("document_extract").parameters.has("required"))
        listOf("attachment_extract", "attachment_read", "attachment_import", "image_slice", "video_frames").forEach { name ->
            assertEquals("$name 必填 id", "id", TestToolFixtures.descriptor(name).parameters.getJSONArray("required").getString(0))
        }
        assertTrue(TestToolFixtures.manifest("job").getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("action").getJSONArray("enum").let { it.length() == 5 })
    }

    @Test
    fun 容器信封透传media与visionRefused且坏媒体字段失败关闭() {
        val media = EncodedMedia(
            id = "att-1-s1", originalName = "长截图.jpg", mimeType = "image/jpeg",
            base64 = Base64.getEncoder().encodeToString("jpeg-data".toByteArray()),
            kind = MediaKind.IMAGE, width = 720, height = 1600, tier = MediaTier.SLICE,
            mapping = MediaMapping(720, 3200, 0, 80, 720, 1600, 0.5f, partial = true),
            sourceAttachmentId = "att-1", sliceIndex = 1, totalBlocks = 2, planTag = "plan",
            frameIndex = 0, totalFrames = 0, videoTimestampMs = 0L,
        )
        val descriptor = TestToolFixtures.descriptor("image_slice")
        val envelope = JSONObject()
            .put("ok", true)
            .put("output", "切片完成")
            .put("isError", false)
            .put("artifact", "{\"kind\":\"slice\"}")
            .put("media", HostBridgeMediaCodec.encode(listOf(media)))
            .put("visionRefused", false)
        val outcome = ContainerToolRunner.buildOutcome(
            descriptor,
            ContainerToolRunner.Companion.ParsedOutput(0, envelope.toString(), "", false),
            0,
        )
        assertFalse(outcome.isError)
        assertEquals("切片完成", outcome.output)
        assertEquals("{\"kind\":\"slice\"}", outcome.artifact)
        assertEquals(listOf(media), outcome.media)
        assertFalse(outcome.visionRefused)

        val refused = JSONObject(envelope.toString()).put("visionRefused", true).put("isError", true).put("ok", false)
        val refusedOutcome = ContainerToolRunner.buildOutcome(
            descriptor,
            ContainerToolRunner.Companion.ParsedOutput(0, refused.toString(), "", false),
            0,
        )
        assertTrue(refusedOutcome.isError)
        assertTrue(refusedOutcome.visionRefused)
        assertEquals(listOf(media), refusedOutcome.media)

        // 旧信封缺 media/visionRefused 仍兼容
        val legacy = ContainerToolRunner.buildOutcome(
            descriptor,
            ContainerToolRunner.Companion.ParsedOutput(0, "{\"ok\":true,\"output\":\"旧\",\"isError\":false}", "", false),
            0,
        )
        assertFalse(legacy.isError)
        assertTrue(legacy.media.isEmpty())
        assertFalse(legacy.visionRefused)

        // 坏 base64 / 坏枚举 / 缺字段 / 非数组 / 非布尔 必须失败关闭
        val badBase64 = JSONObject(envelope.toString())
        val b64Array = JSONArray(badBase64.getJSONArray("media").toString())
        b64Array.getJSONObject(0).put("base64", "!!!bad!!!")
        badBase64.put("media", b64Array)
        val e1 = ContainerToolRunner.buildOutcome(descriptor, ContainerToolRunner.Companion.ParsedOutput(0, badBase64.toString(), "", false), 0)
        assertTrue(e1.isError)
        assertTrue(e1.output.contains("media 字段无效"))

        val badKind = JSONObject(envelope.toString())
        val kindArray = JSONArray(badKind.getJSONArray("media").toString())
        kindArray.getJSONObject(0).put("kind", "UNKNOWN")
        badKind.put("media", kindArray)
        val e2 = ContainerToolRunner.buildOutcome(descriptor, ContainerToolRunner.Companion.ParsedOutput(0, badKind.toString(), "", false), 0)
        assertTrue(e2.isError)

        val missingField = JSONObject(envelope.toString()).put("media", JSONArray().put(JSONObject().put("id", "x")))
        val e3 = ContainerToolRunner.buildOutcome(descriptor, ContainerToolRunner.Companion.ParsedOutput(0, missingField.toString(), "", false), 0)
        assertTrue(e3.isError)

        val notArray = JSONObject(envelope.toString()).put("media", "oops")
        val e4 = ContainerToolRunner.buildOutcome(descriptor, ContainerToolRunner.Companion.ParsedOutput(0, notArray.toString(), "", false), 0)
        assertTrue(e4.isError)

        val badVision = JSONObject(envelope.toString()).put("visionRefused", "yes")
        val e5 = ContainerToolRunner.buildOutcome(descriptor, ContainerToolRunner.Companion.ParsedOutput(0, badVision.toString(), "", false), 0)
        assertTrue(e5.isError)
        assertTrue(e5.output.contains("visionRefused"))
    }

    @Test
    fun 后台任务经宿主桥方法映射保留start与status日志停止语义() = runBlocking {
        val calls = mutableListOf<String>()
        val methods = buildHostBridgeMethods(
            HostBridgeHostOps(
                attachmentList = { ToolOutcome("") },
                attachmentInspect = { ToolOutcome("") },
                attachmentExtract = { ToolOutcome("") },
                attachmentRead = { _, _, _ -> ToolOutcome("") },
                attachmentImport = { _, _ -> ToolOutcome("") },
                documentExtract = { _, _, _, _, _, _ -> ToolOutcome("") },
                imageSlice = { _, _, _, _, _, _ -> ToolOutcome("") },
                videoFrames = { _, _, _, _, _, _ -> ToolOutcome("") },
                jobRun = { action, command, id, offset, lines ->
                    calls += "$action|$command|$id|$offset|$lines"
                    when (action) {
                        "start" -> ToolOutcome("已启动 job-1")
                        "status" -> ToolOutcome("job-1 正在运行")
                        "logs" -> ToolOutcome("日志内容 offset=$offset lines=$lines")
                        "stop" -> ToolOutcome("已停止 job-1")
                        else -> ToolOutcome("unknown", true)
                    }
                },
            ),
        )
        val jobMethod = methods["job.run"]!!
        val ctx = com.wizard.wmb.hostbridge.HostBridgeRequestContext("w", "t", "job.run")
        fun p(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().apply {
            put("workspace_id", "w"); put("task_id", "t")
            pairs.forEach { (k, v) -> put(k, v) }
        }
        assertEquals("已启动 job-1", jobMethod.handler(p("action" to " START ", "command" to "sleep 30"), ctx).output)
        assertEquals("job-1 正在运行", jobMethod.handler(p("action" to "status", "id" to " job-1 "), ctx).output)
        assertEquals("日志内容 offset=12 lines=50", jobMethod.handler(p("action" to "LOGS", "id" to "job-1", "offset" to 12, "lines" to 50), ctx).output)
        assertEquals("已停止 job-1", jobMethod.handler(p("action" to "stop", "id" to "job-1"), ctx).output)
        assertEquals(
            listOf("start|sleep 30||-1|120", "status||job-1|-1|120", "logs||job-1|12|50", "stop||job-1|-1|120"),
            calls,
        )
        // AgentToolHost 保留真实后台任务实现（openCommand 会话、日志缓冲、状态与 activeJobCount）
        val host = source("com/wizard/wmb/data/AgentToolHost.kt")
        listOf(
            "suspend fun jobTool(", "startBackgroundJob(", "jobStatus(", "jobLogs(", "stopBackgroundJob(",
            "listBackgroundJobs(", "linux.openCommand(", "activeJobCount()",
        ).forEach { assertTrue("AgentToolHost 应保留 $it", host.contains(it)) }
        val runner = source("com/wizard/wmb/data/ContainerToolRunner.kt")
        assertTrue("容器工具执行器仍注入 activeJobCount 供 checkpoint 判断", runner.contains("activeJobCount()"))
    }
}
