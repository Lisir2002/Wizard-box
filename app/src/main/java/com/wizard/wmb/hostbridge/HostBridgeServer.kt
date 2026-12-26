package com.wizard.wmb.hostbridge

import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.linux.WorkspaceContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * 宿主桥 v1 服务：transport 无关的换行 JSON 协议层 + 可替换 transport。
 *
 * - 只绑定回环地址；token 每进程随机生成并以常量时间比较；
 * - 单行请求 1MB 上限，连接读超时、方法超时与连接并发上限；
 * - allowlist 方法与严格参数校验，异常统一转成中文错误且不泄露堆栈；
 * - 懒启动、绑定失败可重试；成功后原子写 runtime 文件（目录 0700/文件 0600）。
 */
internal class HostBridgeServer(
    private val runtimeFile: File,
    private val methods: Map<String, HostBridgeMethodSpec>,
    private val transportFactory: (CoroutineScope) -> HostBridgeTransport = { scope -> LoopbackTcpTransport(scope) },
    parentScope: CoroutineScope? = null,
    private val maxLineBytes: Int = HOST_BRIDGE_MAX_LINE_BYTES,
    private val readTimeoutMs: Long = HOST_BRIDGE_DEFAULT_READ_TIMEOUT_MS,
    private val methodTimeoutMs: Long = HOST_BRIDGE_DEFAULT_METHOD_TIMEOUT_MS,
    private val maxConcurrency: Int = HOST_BRIDGE_DEFAULT_MAX_CONCURRENCY,
    private val tokenGenerator: () -> String = ::generateHostBridgeToken,
) {

    private val parentContext = parentScope?.coroutineContext ?: kotlin.coroutines.EmptyCoroutineContext
    private val startMutex = Mutex()
    private val connectionSemaphore = Semaphore(maxConcurrency.coerceAtLeast(1))

    @Volatile
    private var binding: HostBridgeBinding? = null

    @Volatile
    private var activeTransport: HostBridgeTransport? = null

    private var serverJob: CompletableJob? = null

    /** 首批内置方法 + 注册的业务方法，统一作为 allowlist。 */
    private val allowedMethods: Set<String> get() = setOf("ping", "capabilities") + methods.keys

    /**
     * 懒启动：首次调用绑定回环端口并写 runtime 文件；失败返回 Result.failure 且不抛出，
     * 下次调用会重新尝试绑定。已启动时返回当前绑定。
     */
    suspend fun ensureStarted(): Result<HostBridgeBinding> = startMutex.withLock {
        binding?.let { return@withLock Result.success(it) }
        val job = SupervisorJob(parentContext[Job])
        val scope = CoroutineScope(parentContext + job + Dispatchers.IO)
        val newTransport = try {
            transportFactory(scope)
        } catch (e: Exception) {
            runCatching { job.cancel() }
            return@withLock Result.failure(HostBridgeStartException(hostBridgeStartMessage(e)))
        }
        try {
            val endpoint = newTransport.start { connection -> handleConnection(connection) }
            val newBinding = HostBridgeBinding(endpoint, tokenGenerator())
            HostBridgeRuntimeFile.write(runtimeFile, newBinding)
            serverJob = job
            activeTransport = newTransport
            binding = newBinding
            Result.success(newBinding)
        } catch (e: CancellationException) {
            runCatching { newTransport.close() }
            runCatching { job.cancel() }
            throw e
        } catch (e: Exception) {
            runCatching { newTransport.close() }
            runCatching { job.cancel() }
            Result.failure(HostBridgeStartException(hostBridgeStartMessage(e)))
        }
    }

    /** 停止监听、取消服务协程并清理仍属于本次 token 的 runtime 文件；可重复调用。 */
    fun close() {
        val oldTransport = activeTransport
        val oldBinding = binding
        activeTransport = null
        binding = null
        runCatching { oldTransport?.close() }
        serverJob?.let { runCatching { it.cancel() } }
        serverJob = null
        if (oldBinding != null) {
            runCatching { HostBridgeRuntimeFile.deleteIfOwned(runtimeFile, oldBinding.token) }
        }
    }

    private suspend fun handleConnection(connection: HostBridgeConnection) {
        connectionSemaphore.withPermit {
            try {
                while (true) {
                    val line = try {
                        connection.readLine(maxLineBytes, readTimeoutMs)
                    } catch (_: HostBridgeLineTooLargeException) {
                        writeSafely(
                            connection,
                            errorResponse("", "request_too_large", "请求行超过 ${maxLineBytes} 字节上限"),
                        )
                        return@withPermit
                    } catch (_: HostBridgeReadTimeoutException) {
                        writeSafely(connection, errorResponse("", "read_timeout", "读取请求超时"))
                        return@withPermit
                    } catch (_: IOException) {
                        return@withPermit
                    } catch (_: Exception) {
                        return@withPermit
                    }
                    if (line == null) return@withPermit
                    val response = processLine(line)
                    if (!writeSafely(connection, response)) return@withPermit
                }
            } finally {
                runCatching { connection.close() }
            }
        }
    }

    private suspend fun writeSafely(connection: HostBridgeConnection, line: String): Boolean = try {
        connection.writeLine(line)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private suspend fun processLine(line: String): String {
        val request = try {
            JSONObject(line)
        } catch (_: Exception) {
            return errorResponse("", "bad_request", "请求必须是合法 JSON 对象")
        }
        val id = (request.opt("id") as? String).orEmpty()
        val version = request.opt("v")
        if (version !is Int || version != HOST_BRIDGE_PROTOCOL_VERSION) {
            return errorResponse(id, "unsupported_version", "不支持的协议版本，仅支持 v=$HOST_BRIDGE_PROTOCOL_VERSION")
        }
        val currentBinding = binding
            ?: return errorResponse(id, "unavailable", "宿主桥尚未启动")
        val token = request.opt("token") as? String ?: ""
        if (!constantTimeTokenEquals(currentBinding.token, token)) {
            return errorResponse(id, "unauthorized", "宿主桥认证失败")
        }
        val method = request.opt("method") as? String
        if (method.isNullOrBlank()) {
            return errorResponse(id, "bad_request", "缺少 method")
        }
        if (method !in allowedMethods) {
            return errorResponse(id, "unknown_method", "不支持的方法：${method.take(80)}")
        }
        val params = request.opt("params")
        if (params !is JSONObject) {
            return errorResponse(id, "invalid_params", "params 必须是 JSON 对象")
        }
        val handlerSpec = methods[method]
        val allowedExtra = if (method == "attachment.inspect") setOf("id") else handlerSpec?.allowedParams ?: emptySet()
        validateParams(params, allowedExtra)?.let { message ->
            return errorResponse(id, "invalid_params", message)
        }
        HostBridgeParams.validate(method, params)?.let { message ->
            return errorResponse(id, "invalid_params", message)
        }
        handlerSpec?.validate?.invoke(params)?.let { message ->
            return errorResponse(id, "invalid_params", message)
        }
        val workspaceId = params.getString("workspace_id").trim()
        val taskId = params.getString("task_id").trim()
        if (method == "ping") {
            return successResponse(
                id,
                ToolOutcome(JSONObject().put("pong", true).put("v", HOST_BRIDGE_PROTOCOL_VERSION).toString()),
            )
        }
        if (method == "capabilities") {
            return successResponse(
                id,
                ToolOutcome(
                    JSONObject()
                        .put("protocol", HOST_BRIDGE_PROTOCOL_VERSION)
                        .put("methods", JSONArray(allowedMethods.sorted()))
                        .toString(),
                ),
            )
        }
        val handler = handlerSpec?.handler
            ?: return errorResponse(id, "unknown_method", "不支持的方法：${method.take(80)}")
        val context = HostBridgeRequestContext(workspaceId, taskId, method)
        val outcome = try {
            withTimeout(methodTimeoutMs) {
                withContext(WorkspaceContext(workspaceId, taskId)) {
                    handler(params, context)
                }
            }
        } catch (_: TimeoutCancellationException) {
            return errorResponse(id, "timeout", "宿主处理请求超时")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return errorResponse(id, "internal_error", "宿主处理请求失败")
        }
        return successResponse(id, outcome)
    }

    private fun validateParams(params: JSONObject, allowedExtra: Set<String>): String? {
        val allowed = setOf("workspace_id", "task_id") + allowedExtra
        val keys = params.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in allowed) return "不支持的参数：${key.take(80)}"
        }
        for (key in listOf("workspace_id", "task_id")) {
            val raw = params.opt(key)
            if (raw !is String || raw.trim().isEmpty()) return "参数 $key 必须是非空字符串"
        }
        return null
    }

    private fun successResponse(id: String, outcome: ToolOutcome): String = JSONObject()
        .put("v", HOST_BRIDGE_PROTOCOL_VERSION)
        .put("id", id)
        .put("ok", true)
        .put("result", outcome.toBridgeResultJson())
        .toString()

    private fun errorResponse(id: String, code: String, message: String): String = JSONObject()
        .put("v", HOST_BRIDGE_PROTOCOL_VERSION)
        .put("id", id)
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))
        .toString()

    private fun hostBridgeStartMessage(error: Exception): String {
        val reason = error.message?.replace('\n', ' ')?.trim()?.take(120)
        return "宿主桥启动失败：" + if (reason.isNullOrEmpty()) "绑定本地端口失败" else reason
    }
}

/**
 * 本地 TCP 回环 transport：只绑定 127.0.0.1 的系统分配端口；
 * 每个连接在自己的协程中运行，关闭时同时断开监听与所有活动连接。
 */
internal class LoopbackTcpTransport(
    private val scope: CoroutineScope,
) : HostBridgeTransport {
    override val name: String = HOST_BRIDGE_TRANSPORT_TCP

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()

    override suspend fun start(onConnection: suspend (HostBridgeConnection) -> Unit): HostBridgeEndpoint =
        withContext(Dispatchers.IO) {
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                server.bind(
                    InetSocketAddress(InetAddress.getByName(HOST_BRIDGE_LOOPBACK_HOST), 0),
                    16,
                )
                serverSocket = server
                val port = server.localPort
                acceptJob = scope.launch {
                    coroutineScope {
                        while (isActive) {
                            val socket = try {
                                server.accept()
                            } catch (_: SocketException) {
                                break
                            } catch (_: IOException) {
                                break
                            } catch (e: CancellationException) {
                                throw e
                            }
                            sockets += socket
                            launch {
                                val connection = TcpHostBridgeConnection(socket)
                                try {
                                    onConnection(connection)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    // 单连接异常只结束当前连接，不影响监听与其他连接
                                } finally {
                                    sockets -= socket
                                    runCatching { connection.close() }
                                }
                            }
                        }
                    }
                }
                HostBridgeEndpoint(HOST_BRIDGE_TRANSPORT_TCP, HOST_BRIDGE_LOOPBACK_HOST, port)
            } catch (e: Exception) {
                runCatching { server.close() }
                serverSocket = null
                throw e
            }
        }

    override fun close() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { acceptJob?.cancel() }
        acceptJob = null
        sockets.forEach { socket -> runCatching { socket.close() } }
        sockets.clear()
    }
}

private class TcpHostBridgeConnection(
    private val socket: Socket,
) : HostBridgeConnection {
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()

    override suspend fun readLine(maxBytes: Int, timeoutMs: Long): String? = withContext(Dispatchers.IO) {
        socket.soTimeout = timeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val buffer = ByteArrayOutputStream(minOf(maxBytes, 8192).coerceAtLeast(256))
        var count = 0
        var exceeded = false
        val hardLimit = maxOf(maxBytes + 1, maxBytes * 4)

        while (true) {
            val byte = try {
                input.read()
            } catch (e: SocketTimeoutException) {
                throw HostBridgeReadTimeoutException()
            } catch (_: IOException) {
                return@withContext null
            }
            if (byte < 0) {
                if (count == 0 && !exceeded) return@withContext null
                if (exceeded) throw HostBridgeLineTooLargeException()
                break
            }
            if (byte == '\n'.code) {
                if (exceeded) throw HostBridgeLineTooLargeException()
                break
            }
            count++
            if (count > hardLimit) throw HostBridgeLineTooLargeException()
            if (count <= maxBytes) {
                buffer.write(byte)
            } else {
                exceeded = true
            }
        }
        var bytes = buffer.toByteArray()
        if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
            bytes = bytes.copyOf(bytes.size - 1)
        }
        String(bytes, Charsets.UTF_8)
    }

    override suspend fun writeLine(line: String) = withContext(Dispatchers.IO) {
        output.write((line + "\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }

    override fun close() {
        runCatching { input.close() }
        runCatching { output.close() }
        runCatching { socket.close() }
    }
}