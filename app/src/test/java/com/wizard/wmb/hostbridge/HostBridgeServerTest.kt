package com.wizard.wmb.hostbridge

import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.multimodal.EncodedMedia
import com.wizard.wmb.core.agent.multimodal.MediaKind
import com.wizard.wmb.core.agent.multimodal.MediaMapping
import com.wizard.wmb.core.agent.multimodal.MediaTier
import com.wizard.wmb.data.HostBridgeHostOps
import com.wizard.wmb.data.buildHostBridgeMethods
import com.wizard.wmb.linux.WorkspaceContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.Base64

class HostBridgeServerTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun tempRuntimeFile(): File {
        val dir = Files.createTempDirectory("host-bridge-test").toFile()
        dir.deleteOnExit()
        return File(dir, "run/host-bridge.json")
    }

    private fun standardServer(
        runtimeFile: File = tempRuntimeFile(),
        delayMs: Long = 0,
        maxConcurrency: Int = 8,
        readTimeoutMs: Long = 5_000L,
        methodTimeoutMs: Long = 5_000L,
        maxLineBytes: Int = HOST_BRIDGE_MAX_LINE_BYTES,
        tokenGenerator: () -> String = { generateHostBridgeToken() },
        transportFactory: ((CoroutineScope) -> HostBridgeTransport)? = null,
    ): HostBridgeServer {
        val methods = mapOf(
            "attachment.list" to HostBridgeMethodSpec { params, ctx ->
                if (delayMs > 0) delay(delayMs)
                val ws = currentCoroutineContext()[WorkspaceContext]
                ToolOutcome(
                    output = JSONObject()
                        .put("method", "list")
                        .put("paramWs", params.getString("workspace_id").trim())
                        .put("paramTask", params.getString("task_id").trim())
                        .put("ctxWs", ws?.workspaceId ?: "")
                        .put("ctxTask", ws?.taskId ?: "")
                        .put("reqMethod", ctx.method)
                        .toString(),
                )
            },
            "attachment.inspect" to HostBridgeMethodSpec(allowedParams = setOf("id")) { params, _ ->
                if (params.getString("id") == "missing") {
                    ToolOutcome("附件不存在：missing", isError = true)
                } else if (params.getString("id") == "card") {
                    ToolOutcome("详情", artifact = "{\"type\":\"attachment\"}")
                } else {
                    ToolOutcome("id=${params.getString("id")}")
                }
            },
            "test.fail" to HostBridgeMethodSpec { _, _ -> throw IllegalStateException("boom secret stack") },
        )
        val factory: (CoroutineScope) -> HostBridgeTransport =
            transportFactory ?: { s -> LoopbackTcpTransport(s) }
        return HostBridgeServer(
            runtimeFile = runtimeFile,
            methods = methods,
            transportFactory = factory,
            parentScope = scope,
            maxLineBytes = maxLineBytes,
            readTimeoutMs = readTimeoutMs,
            methodTimeoutMs = methodTimeoutMs,
            maxConcurrency = maxConcurrency,
            tokenGenerator = tokenGenerator,
        )
    }

    private fun exchange(port: Int, line: String, timeoutMs: Int = 5_000): String {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.getOutputStream().write((line + "\n").toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            return reader.readLine() ?: ""
        }
    }

    private fun requestLine(
        binding: HostBridgeBinding,
        method: String,
        params: JSONObject = JSONObject().put("workspace_id", "ws-1").put("task_id", "task-1"),
        token: String? = binding.token,
        v: Any = 1,
        id: String = "req-1",
    ): String = JSONObject()
        .put("v", v)
        .put("id", id)
        .put("token", token ?: "")
        .put("method", method)
        .put("params", params)
        .toString()

    private fun call(
        binding: HostBridgeBinding,
        method: String,
        params: JSONObject = JSONObject().put("workspace_id", "ws-1").put("task_id", "task-1"),
        token: String? = binding.token,
        v: Any = 1,
        id: String = "req-1",
    ): JSONObject {
        val raw = exchange(binding.endpoint.port, requestLine(binding, method, params, token, v, id))
        return JSONObject(raw)
    }

    private fun assertError(response: JSONObject, code: String) {
        assertFalse("应返回 ok=false: $response", response.getBoolean("ok"))
        assertEquals(code, response.getJSONObject("error").getString("code"))
        assertTrue(response.getJSONObject("error").getString("message").isNotBlank())
        assertFalse("错误信息不应泄露堆栈", response.toString().contains("Exception"))
    }

    @Test
    fun `懒启动写入运行时文件与权限且重复调用返回同一绑定`() = runBlocking {
        val runtimeFile = tempRuntimeFile()
        val server = standardServer(runtimeFile)
        assertFalse(runtimeFile.exists())
        val first = server.ensureStarted().getOrThrow()
        val second = server.ensureStarted().getOrThrow()
        assertEquals(first, second)
        assertEquals("127.0.0.1", first.endpoint.host)
        assertTrue(first.endpoint.port in 1..65535)
        assertEquals("tcp", first.endpoint.transport)
        assertTrue("token 应为高熵随机串", first.token.length >= 40)
        assertTrue(runtimeFile.isFile)
        val json = JSONObject(runtimeFile.readText())
        assertEquals(1, json.getInt("schema"))
        assertEquals("tcp", json.getString("transport"))
        assertEquals("127.0.0.1", json.getString("host"))
        assertEquals(first.endpoint.port, json.getInt("port"))
        assertEquals(first.token, json.getString("token"))

        val dirPerms = Files.getPosixFilePermissions(runtimeFile.parentFile.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE), dirPerms)
        val filePerms = Files.getPosixFilePermissions(runtimeFile.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), filePerms)
        server.close()
        assertFalse(runtimeFile.exists())
    }

    @Test
    fun `ping 与 capabilities 返回协议和允许方法`() = runBlocking {
        val server = standardServer()
        val binding = server.ensureStarted().getOrThrow()
        val ping = call(binding, "ping", id = "p1")
        assertTrue(ping.getBoolean("ok"))
        assertEquals(1, ping.getInt("v"))
        assertEquals("p1", ping.getString("id"))
        val pong = JSONObject(ping.getJSONObject("result").getString("output"))
        assertTrue(pong.getBoolean("pong"))
        assertEquals(1, pong.getInt("v"))
        assertEquals(false, ping.getJSONObject("result").getBoolean("isError"))
        assertEquals("", ping.getJSONObject("result").getString("artifact"))

        val caps = call(binding, "capabilities", id = "c1")
        val result = JSONObject(caps.getJSONObject("result").getString("output"))
        assertEquals(1, result.getInt("protocol"))
        val methods = result.getJSONArray("methods")
        val list = (0 until methods.length()).map { methods.getString(it) }
        assertEquals(list.sorted(), list)
        assertTrue(list.containsAll(listOf("ping", "capabilities", "attachment.list", "attachment.inspect")))
        server.close()
    }

    @Test
    fun `认证 版本 方法 与参数校验返回明确错误码`() = runBlocking {
        val server = standardServer()
        val binding = server.ensureStarted().getOrThrow()
        assertError(call(binding, "ping", token = "wrong"), "unauthorized")
        assertError(call(binding, "ping", token = ""), "unauthorized")
        assertError(call(binding, "ping", v = 2), "unsupported_version")
        assertError(call(binding, "ping", v = "1"), "unsupported_version")
        assertError(call(binding, "ping", v = true), "unsupported_version")
        assertError(call(binding, "no.such.method"), "unknown_method")
        assertError(exchange(binding.endpoint.port, "{not json").let(::JSONObject), "bad_request")
        assertError(
            call(binding, "attachment.list", JSONObject().put("workspace_id", "ws")),
            "invalid_params",
        )
        assertError(
            call(binding, "attachment.list", JSONObject().put("workspace_id", "").put("task_id", "t")),
            "invalid_params",
        )
        assertError(
            call(
                binding,
                "attachment.list",
                JSONObject().put("workspace_id", "w").put("task_id", "t").put("extra", 1),
            ),
            "invalid_params",
        )
        assertError(
            call(
                binding,
                "attachment.list",
                JSONObject().put("workspace_id", "w").put("task_id", "t").put("id", "a"),
            ),
            "invalid_params",
        )
        assertError(
            call(
                binding,
                "attachment.inspect",
                JSONObject().put("workspace_id", "w").put("task_id", "t"),
            ),
            "invalid_params",
        )
        assertError(
            call(
                binding,
                "attachment.inspect",
                JSONObject().put("workspace_id", "w").put("task_id", "t").put("id", "   "),
            ),
            "invalid_params",
        )
        assertError(
            call(
                binding,
                "attachment.inspect",
                JSONObject().put("workspace_id", "w").put("task_id", "t").put("id", 12),
            ),
            "invalid_params",
        )
        server.close()
    }

    @Test
    fun `handler 收到请求上下文并按调用隔离且透传 isError 与 artifact`() = runBlocking {
        val scopeRef = AtomicReference<String>()
        val server = HostBridgeServer(
            runtimeFile = tempRuntimeFile(),
            methods = mapOf(
                "attachment.list" to HostBridgeMethodSpec { params, ctx ->
                    val ws = currentCoroutineContext()[WorkspaceContext]
                    scopeRef.set("${params.getString("workspace_id").trim()}|${params.getString("task_id").trim()}|${ctx.workspaceId}|${ctx.taskId}|${ws?.workspaceId}|${ws?.taskId}")
                    ToolOutcome("清单：${params.getString("workspace_id").trim()}/${params.getString("task_id").trim()}")
                },
                "attachment.inspect" to HostBridgeMethodSpec(allowedParams = setOf("id")) { params, _ ->
                    when (params.getString("id")) {
                        "missing" -> ToolOutcome("附件不存在", isError = true)
                        "card" -> ToolOutcome("详情", artifact = "{\"type\":\"attachment\"}")
                        else -> ToolOutcome("id=${params.getString("id")}")
                    }
                },
            ),
            parentScope = scope,
        )
        val binding = server.ensureStarted().getOrThrow()
        val list = call(
            binding,
            "attachment.list",
            JSONObject().put("workspace_id", " ws-a ").put("task_id", " task-a "),
        )
        assertTrue(list.getBoolean("ok"))
        assertEquals("清单：ws-a/task-a", list.getJSONObject("result").getString("output"))
        assertEquals("ws-a|task-a|ws-a|task-a|ws-a|task-a", scopeRef.get())

        val second = call(
            binding,
            "attachment.list",
            JSONObject().put("workspace_id", "ws-b").put("task_id", "task-b"),
        )
        assertEquals("清单：ws-b/task-b", second.getJSONObject("result").getString("output"))
        assertEquals("ws-b|task-b|ws-b|task-b|ws-b|task-b", scopeRef.get())

        val err = call(
            binding,
            "attachment.inspect",
            JSONObject().put("workspace_id", "w").put("task_id", "t").put("id", "missing"),
        )
        assertTrue(err.getBoolean("ok"))
        assertTrue(err.getJSONObject("result").getBoolean("isError"))
        assertEquals("附件不存在", err.getJSONObject("result").getString("output"))

        val card = call(
            binding,
            "attachment.inspect",
            JSONObject().put("workspace_id", "w").put("task_id", "t").put("id", "card"),
        )
        assertEquals("{\"type\":\"attachment\"}", card.getJSONObject("result").getString("artifact"))
        server.close()
    }

    @Test
    fun `业务 handler 抛异常或超时只返回脱敏错误且服务继续可用`() = runBlocking {
        val server = standardServer(methodTimeoutMs = 150)
        val binding = server.ensureStarted().getOrThrow()
        val failed = call(binding, "test.fail")
        assertError(failed, "internal_error")
        assertFalse(failed.toString().contains("boom secret stack"))
        val ping = call(binding, "ping")
        assertTrue(ping.getBoolean("ok"))
        server.close()
    }

    @Test
    fun `超过单行上限的请求返回 request_too_large 且服务不崩溃`() = runBlocking {
        val server = standardServer(maxLineBytes = 4096)
        val binding = server.ensureStarted().getOrThrow()
        val huge = "{\"v\":1,\"id\":\"x\",\"pad\":\"" + "a".repeat(8192) + "\"}"
        val response = JSONObject(exchange(binding.endpoint.port, huge))
        assertError(response, "request_too_large")
        val ping = call(binding, "ping")
        assertTrue(ping.getBoolean("ok"))
        server.close()
    }

    @Test
    fun `读超时返回 read_timeout 且客户端断开后服务继续可用`() = runBlocking {
        val server = standardServer(readTimeoutMs = 250)
        val binding = server.ensureStarted().getOrThrow()
        Socket().use { silent ->
            silent.connect(InetSocketAddress("127.0.0.1", binding.endpoint.port), 2_000)
            silent.soTimeout = 3_000
            val reader = BufferedReader(InputStreamReader(silent.getInputStream(), Charsets.UTF_8))
            val line = reader.readLine()
            assertTrue("超时应返回 JSON 错误: $line", line != null && line.startsWith("{"))
            assertError(JSONObject(line), "read_timeout")
        }
        // 半途断开（不发送请求行）
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", binding.endpoint.port), 2_000)
            socket.getOutputStream().write("{\"v\":1".toByteArray())
            socket.getOutputStream().flush()
        }
        delay(100)
        val ping = call(binding, "ping")
        assertTrue(ping.getBoolean("ok"))
        server.close()
    }

    @Test
    fun `并发请求受上限约束且全部完成`() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val total = AtomicInteger(0)
        val server = HostBridgeServer(
            runtimeFile = tempRuntimeFile(),
            methods = mapOf(
                "attachment.list" to HostBridgeMethodSpec { _, _ ->
                    val now = active.incrementAndGet()
                    peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                    try {
                        delay(150)
                    } finally {
                        active.decrementAndGet()
                    }
                    total.incrementAndGet()
                    ToolOutcome("ok")
                },
            ),
            parentScope = scope,
            maxConcurrency = 2,
        )
        val binding = server.ensureStarted().getOrThrow()
        val results = (1..6).map { index ->
            async(Dispatchers.IO) {
                call(binding, "attachment.list", id = "c-$index")
            }
        }.awaitAll()
        assertTrue(results.all { it.getBoolean("ok") })
        assertEquals(6, total.get())
        assertTrue("并发峰值应 ≤ 2，实际 ${peak.get()}", peak.get() <= 2)
        server.close()
    }

    @Test
    fun `启动失败返回失败不写文件且可重试成功`() = runBlocking {
        val runtimeFile = tempRuntimeFile()
        val attempts = AtomicInteger(0)
        val server = standardServer(
            runtimeFile = runtimeFile,
            transportFactory = { s ->
                if (attempts.incrementAndGet() == 1) throw IllegalStateException("端口被占用\n stack")
                LoopbackTcpTransport(s)
            },
        )
        val first = server.ensureStarted()
        assertTrue(first.isFailure)
        assertTrue(first.exceptionOrNull()!!.message!!.startsWith("宿主桥启动失败："))
        assertFalse(first.exceptionOrNull()!!.message!!.contains("\n"))
        assertFalse(runtimeFile.exists())

        val second = server.ensureStarted().getOrThrow()
        assertTrue(runtimeFile.isFile)
        assertEquals(second.token, JSONObject(runtimeFile.readText()).getString("token"))
        val ping = call(second, "ping")
        assertTrue(ping.getBoolean("ok"))
        assertEquals(2, attempts.get())
        server.close()
    }

    @Test
    fun `关闭后重启动生成新 token 与端口并覆盖旧运行时文件`() = runBlocking {
        val runtimeFile = tempRuntimeFile()
        val server = standardServer(runtimeFile = runtimeFile)
        val first = server.ensureStarted().getOrThrow()
        assertEquals(first.token, JSONObject(runtimeFile.readText()).getString("token"))
        server.close()
        assertFalse(runtimeFile.exists())
        val oldPort = first.endpoint.port
        var oldPortClosed = false
        repeat(20) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", oldPort), 200)
                }
                Thread.sleep(50)
            } catch (_: Exception) {
                oldPortClosed = true
                return@repeat
            }
        }
        assertTrue("关闭后旧端口应释放", oldPortClosed)

        val second = server.ensureStarted().getOrThrow()
        assertNotEquals(first.token, second.token)
        val json = JSONObject(runtimeFile.readText())
        assertEquals(second.token, json.getString("token"))
        assertEquals(second.endpoint.port, json.getInt("port"))
        assertError(call(second, "ping", token = first.token), "unauthorized")
        assertTrue(call(second, "ping", token = second.token).getBoolean("ok"))
        server.close()
        assertFalse(runtimeFile.exists())
    }

    @Test
    fun `默认 token 每次生成不同且长度满足高熵`() {
        val a = generateHostBridgeToken()
        val b = generateHostBridgeToken()
        assertNotEquals(a, b)
        assertTrue(a.length >= 40)
        assertTrue(constantTimeTokenEquals(a, a))
        assertFalse(constantTimeTokenEquals(a, b))
    }

    @Test
    fun `关闭后重复 close 幂等且外部文件不误删`() = runBlocking {
        val runtimeFile = tempRuntimeFile()
        val server = standardServer(runtimeFile = runtimeFile)
        server.ensureStarted().getOrThrow()
        runtimeFile.writeText("{\"schema\":1,\"token\":\"foreign\"}")
        server.close()
        server.close()
        assertTrue("runtime 已被其他绑定覆盖时不应误删", runtimeFile.exists())
        scope.cancel()
    }

    @Test
    fun `扩展网关经真实TCP路由全部方法并保持上下文与media透传`() = runBlocking {
        val calls = mutableListOf<String>()
        val contexts = mutableListOf<String>()
        val media = EncodedMedia(
            id = "att-1-s1",
            originalName = "长截图.jpg",
            mimeType = "image/jpeg",
            base64 = Base64.getEncoder().encodeToString("fake-jpeg".toByteArray()),
            kind = MediaKind.IMAGE,
            width = 720,
            height = 1600,
            tier = MediaTier.SLICE,
            mapping = MediaMapping(720, 3200, 0, 80, 720, 1600, 0.5f, partial = false),
            sourceAttachmentId = "att-1",
            sliceIndex = 1,
            totalBlocks = 2,
            planTag = "p1",
            frameIndex = 0,
            totalFrames = 0,
            videoTimestampMs = 0L,
        )
        suspend fun curCtx(): String {
            val ws = currentCoroutineContext()[WorkspaceContext]
            return "${ws?.workspaceId}/${ws?.taskId}"
        }
        val ops = HostBridgeHostOps(
            attachmentList = { calls += "list"; contexts += curCtx(); ToolOutcome("list-ok") },
            attachmentInspect = { id -> calls += "inspect:$id"; contexts += curCtx(); ToolOutcome("inspect-ok") },
            attachmentExtract = { id -> calls += "extract:$id"; contexts += curCtx(); ToolOutcome("extract-ok", artifact = "{\"a\":1}") },
            attachmentRead = { id, s, e -> calls += "read:$id/$s/$e"; contexts += curCtx(); ToolOutcome("read-ok") },
            attachmentImport = { id, t -> calls += "import:$id/$t"; contexts += curCtx(); ToolOutcome("import-ok") },
            documentExtract = { path, id, file, format, offset, limit ->
                calls += "doc:$path/$id/$file/$format/$offset/$limit"
                contexts += curCtx()
                ToolOutcome("doc-ok")
            },
            imageSlice = { id, region, bh, ov, cur, lim ->
                calls += "slice:$id/${region?.x}:${region?.y}:${region?.width}:${region?.height}/$bh/$ov/$cur/$lim"
                contexts += curCtx()
                ToolOutcome("slice-ok", media = listOf(media), visionRefused = false, artifact = "slice-art")
            },
            videoFrames = { id, iv, st, en, cur, lim ->
                calls += "video:$id/$iv/$st/$en/$cur/$lim"
                contexts += curCtx()
                ToolOutcome("video-ok")
            },
            jobRun = { action, command, id, offset, lines ->
                calls += "job:$action/$command/$id/$offset/$lines"
                contexts += curCtx()
                ToolOutcome("job-ok")
            },
        )
        val server = HostBridgeServer(
            runtimeFile = tempRuntimeFile(),
            methods = buildHostBridgeMethods(ops),
            parentScope = scope,
        )
        val binding = server.ensureStarted().getOrThrow()
        fun params(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().apply {
            put("workspace_id", "ws-9"); put("task_id", "task-9")
            pairs.forEach { (k, v) -> put(k, v) }
        }

        val listed = call(binding, "attachment.list", params())
        assertTrue(listed.getBoolean("ok"))
        assertEquals("list-ok", listed.getJSONObject("result").getString("output"))
        val inspected = call(binding, "attachment.inspect", params("id" to " a1 "))
        assertTrue(inspected.getBoolean("ok"))
        assertEquals("inspect-ok", inspected.getJSONObject("result").getString("output"))
        val extracted = call(binding, "attachment.extract", params("id" to "a1"))
        assertEquals("{\"a\":1}", extracted.getJSONObject("result").getString("artifact"))
        assertTrue(call(binding, "attachment.read", params("id" to "a1", "start_line" to 5, "end_line" to 9)).getBoolean("ok"))
        assertTrue(call(binding, "attachment.import", params("id" to "a1", "target" to " dir/a.txt ")).getBoolean("ok"))
        val doc = call(binding, "document.extract", params("path" to " a.docx ", "file" to " f ", "format" to " ", "offset" to 2, "limit" to 30))
        assertTrue("document.extract 应成功但收到: $doc", doc.getBoolean("ok"))
        val sliced = call(
            binding,
            "image.slice",
            params("id" to "a1", "region" to JSONObject().put("x", 1).put("y", 2).put("w", 3).put("h", 4), "block_height" to 500, "overlap" to 20, "cursor" to 1, "limit" to 2),
        )
        assertTrue(sliced.getBoolean("ok"))
        val result = sliced.getJSONObject("result")
        assertFalse(result.getBoolean("isError"))
        assertFalse(result.getBoolean("visionRefused"))
        assertEquals("slice-art", result.getString("artifact"))
        val mediaJson = result.getJSONArray("media")
        assertEquals(1, mediaJson.length())
        val decoded = HostBridgeMediaCodec.decodeArray(mediaJson)
        assertEquals(listOf(media), decoded)
        call(binding, "video.frames", params("id" to "v1"))
        call(binding, "job.run", params("action" to " STATUS ", "id" to " job-1 "))

        assertEquals(
            listOf(
                "list", "inspect:a1", "extract:a1", "read:a1/5/9", "import:a1/dir/a.txt",
                "doc:a.docx//f/auto/2/30", "slice:a1/1:2:3:4/500/20/1/2", "video:v1/30/0/0/0/0",
                "job:status//job-1/-1/120",
            ),
            calls,
        )
        assertTrue("所有业务 handler 应在请求上下文执行: $contexts", contexts.size == 9 && contexts.all { it == "ws-9/task-9" })
        server.close()
    }

    @Test
    fun `任务类与大文本参数缺失或类型错误返回invalid_params`() = runBlocking {
        val server = standardServer()
        val binding = server.ensureStarted().getOrThrow()
        fun p(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().apply {
            put("workspace_id", "w"); put("task_id", "t")
            pairs.forEach { (k, v) -> put(k, v) }
        }
        // 自定义测试方法表不含 job.run，但协议层按方法名做通用参数规则校验前会先命中允许方法白名单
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
                jobRun = { _, _, _, _, _ -> ToolOutcome("job-ok") },
            ),
        )
        val real = HostBridgeServer(runtimeFile = tempRuntimeFile(), methods = methods, parentScope = scope)
        val b = real.ensureStarted().getOrThrow()
        assertError(call(b, "job.run", p()), "invalid_params")
        assertError(call(b, "job.run", p("action" to "  ")), "invalid_params")
        assertError(call(b, "job.run", p("action" to "start", "command" to 12)), "invalid_params")
        assertError(call(b, "job.run", p("action" to "logs", "offset" to "x")), "invalid_params")
        assertError(call(b, "job.run", p("action" to "logs", "lines" to "x")), "invalid_params")
        assertError(call(b, "document.extract", p()), "invalid_params")
        assertError(call(b, "document.extract", p("path" to "a", "id" to "b")), "invalid_params")
        assertError(call(b, "document.extract", p("path" to "a", "offset" to "x")), "invalid_params")
        assertError(call(b, "attachment.read", p("id" to "a1", "start_line" to "5")), "invalid_params")
        assertError(call(b, "attachment.read", p("id" to "a1", "start_line" to "5")), "invalid_params")
        assertError(call(b, "attachment.read", p("id" to "a1", "bogus" to 1)), "invalid_params")
        assertError(call(b, "attachment.extract", p()), "invalid_params")
        assertError(call(b, "attachment.import", p("id" to "a1", "target" to 3)), "invalid_params")
        assertError(call(b, "image.slice", p("id" to "a1", "region" to "x")), "invalid_params")
        assertError(call(b, "image.slice", p("id" to "a1", "region" to JSONObject().put("x", 1).put("y", 2).put("w", 3))), "invalid_params")
        assertError(call(b, "image.slice", p("id" to "a1", "block_height" to true)), "invalid_params")
        assertError(call(b, "video.frames", p("id" to "v1", "interval_seconds" to 1.5)), "invalid_params")
        assertError(call(b, "video.frames", p("id" to "v1", "limit" to "all")), "invalid_params")
        assertTrue(call(b, "job.run", p("action" to "status", "offset" to JSONObject.NULL)).getBoolean("ok"))
        assertError(call(server.ensureStarted().getOrThrow(), "no.such"), "unknown_method").let {}
        server.close(); real.close()
    }

    @Test
    fun `大响应media载荷按行完整返回且损坏字段客户端解码失败关闭`() = runBlocking {
        val bigBytes = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        val bigBase64 = Base64.getEncoder().encodeToString(bigBytes)
        val media = EncodedMedia(
            id = "m1", originalName = "frame.jpg", mimeType = "image/jpeg", base64 = bigBase64,
            kind = MediaKind.IMAGE, width = 1080, height = 1920, tier = MediaTier.ORIGINAL,
            mapping = null, sourceAttachmentId = "v1", sliceIndex = 0, totalBlocks = 0,
            planTag = "", frameIndex = 1, totalFrames = 2, videoTimestampMs = 1500L,
        )
        val server = HostBridgeServer(
            runtimeFile = tempRuntimeFile(),
            methods = mapOf(
                "video.frames" to HostBridgeMethodSpec(allowedParams = setOf("id")) { _, _ ->
                    ToolOutcome("帧输出", media = listOf(media), visionRefused = true, artifact = "a")
                },
            ),
            parentScope = scope,
        )
        val binding = server.ensureStarted().getOrThrow()
        val response = call(binding, "video.frames", JSONObject().put("workspace_id", "w").put("task_id", "t").put("id", "v1"))
        val result = response.getJSONObject("result")
        assertTrue(result.getBoolean("visionRefused"))
        val rawJson = result.getJSONArray("media")
        assertTrue(rawJson.toString().length > 4 * 1024 * 1024)
        val decoded = HostBridgeMediaCodec.decodeArray(rawJson)
        assertEquals(1, decoded.size)
        assertEquals(media, decoded[0])

        // 损坏的 base64 / 枚举 / 缺失字段必须失败关闭
        val badBase64 = JSONObject(result.toString()).put(
            "media",
            org.json.JSONArray().put(JSONObject(org.json.JSONObject(result.toString()).getJSONArray("media").getJSONObject(0).toString()).put("base64", "!!!not-base64!!!")),
        )
        val badArray = badBase64.getJSONArray("media")
        val failed = runCatching { HostBridgeMediaCodec.decodeArray(badArray) }
        assertTrue(failed.isFailure)
        val badKind = org.json.JSONArray().put(JSONObject(badBase64.getJSONArray("media").getJSONObject(0).toString()).put("kind", "UNKNOWN"))
        assertTrue(runCatching { HostBridgeMediaCodec.decodeArray(badKind) }.isFailure)
        val missing = org.json.JSONArray().put(JSONObject().put("id", "x"))
        assertTrue(runCatching { HostBridgeMediaCodec.decodeArray(missing) }.isFailure)
        server.close()
    }

    @Test
    fun `工具信封编码始终包含统一字段且旧字段兼容`() {
        val plain = ToolOutcome("ok").toBridgeResultJson()
        assertEquals("ok", plain.getString("output"))
        assertFalse(plain.getBoolean("isError"))
        assertEquals("", plain.getString("artifact"))
        assertEquals(0, plain.getJSONArray("media").length())
        assertFalse(plain.getBoolean("visionRefused"))
    }
}