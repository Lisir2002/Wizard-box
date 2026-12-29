package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.runtime.PortForwardRequest
import com.wizard.wmb.linux.runtime.PortRule
import com.wizard.wmb.linux.runtime.PortRuleSource
import com.wizard.wmb.linux.runtime.RuntimeConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.UnixDomainSocketAddress
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel

/**
 * 真实 QEMU 集成复现（仅在本机手动指定环境变量时运行）：
 *   WMB_VM_QMP_SOCK=/tmp/.../qmp.sock WMB_VM_AGENT_SOCK=/tmp/.../agent.sock \
 *   ./gradlew :app:testDebugUnitTest --tests '*LocalVmPortForwardIntegrationTest'
 *
 * 场景：模拟 preview_url 先创建手动规则（host 41250 -> guest 18081），随后虚拟机服务仅监听
 * 127.0.0.1:18081。直接 hostfwd 会失败；自动端口引擎必须将手动规则改绑到 Guest 中继端口，
 * 最终宿主 127.0.0.1:41250 的 HTTP 请求必须返回 200。
 */
class LocalVmPortForwardIntegrationTest {

    private class InMemoryPortManager : PortForwardManager {
        val rules = mutableListOf<PortRule>()
        var seq = 1
        override suspend fun list(): List<PortRule> = rules.toList()
        override suspend fun add(request: PortForwardRequest, runtimeConfig: RuntimeConfig): Result<PortRule> {
            val servicePort = request.servicePort ?: request.guestPort
            val existing = rules.firstOrNull {
                it.enabled && it.proto == request.proto &&
                    (if (request.source == PortRuleSource.AUTO) {
                        it.source == request.source && it.servicePort == servicePort && it.guestPort == request.guestPort
                    } else {
                        it.guestPort == request.guestPort || it.servicePort == request.guestPort
                    })
            }
            if (existing != null) return Result.success(existing)
            val rule = PortRule(
                id = "pf_test_${seq++}",
                proto = request.proto,
                hostPort = request.preferredHostPort ?: error("hostPort required in test"),
                guestPort = request.guestPort,
                workspaceId = request.workspaceId,
                source = request.source,
                servicePort = servicePort,
            )
            rules += rule
            return Result.success(rule)
        }
        override suspend fun remove(id: String): Result<Unit> {
            val r = rules.firstOrNull { it.id == id } ?: return Result.failure(NoSuchElementException(id))
            rules.remove(r)
            return Result.success(Unit)
        }
        override suspend fun restoreAll(): Result<List<PortRule>> = Result.success(rules.toList())
        override fun previewUrl(rule: PortRule): String = "http://${rule.hostAddr}:${rule.hostPort}"
    }

    /** 直接通过真实 QMP / WAG socket 调用的后端，不依赖 Android LocalSocket。 */
    private class RawVmBackend(private val qmpSock: String, private val agentSock: String) : AutoPortBackend {
        private fun qmpHmp(command: String): String {
            val result = SocketChannel.open(UnixDomainSocketAddress.of(qmpSock)).use { ch ->
                val input = BufferedReader(InputStreamReader(Channels.newInputStream(ch), Charsets.UTF_8))
                val out = Channels.newOutputStream(ch)
                input.readLine() // greeting
                out.write("{\"execute\":\"qmp_capabilities\"}\n".toByteArray()); out.flush()
                input.readLine()
                out.write(("{\"execute\":\"human-monitor-command\",\"arguments\":{\"command-line\":" +
                    JSONObject.quote(command) + "}}\n").toByteArray())
                out.flush()
                var response = ""
                while (true) {
                    val obj = JSONObject(input.readLine() ?: error("QMP closed"))
                    if (obj.has("event")) continue
                    if (obj.has("error")) error("QMP failed: ${obj.opt("error")}")
                    response = obj.optString("return", "")
                    break
                }
                response
            }
            Thread.sleep(120) // 真实 App 使用持久连接；宿主临时连接给 QEMU chardev 留出重连处理时间
            return result
        }

        private fun readExact(input: InputStream, n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val read = input.read(buf, off, n - off)
                if (read < 0) error("socket closed")
                off += read
            }
            return buf
        }

        private fun frame(type: Int, reqId: Int, payload: ByteArray): ByteArray =
            ByteBuffer.allocate(24 + payload.size)
                .put("WAG1".toByteArray()).put(1).put(type.toByte()).putShort(0)
                .putInt(reqId).putInt(0).putInt(0).putInt(payload.size).put(payload).array()

        private fun readFrame(input: InputStream): Triple<Int, Int, ByteArray> {
            val hdr = ByteBuffer.wrap(readExact(input, 24))
            val magic = ByteArray(4).also { hdr.get(it) }
            require(String(magic) == "WAG1") { "bad WAG magic" }
            hdr.get() // version
            val type = hdr.get().toInt() and 0xFF
            hdr.short // flags
            val reqId = hdr.int
            hdr.int // streamId
            hdr.int // seq
            val len = hdr.int
            return Triple(type, reqId, readExact(input, len))
        }

        fun agentRequest(method: String, params: JSONObject = JSONObject()): JSONObject {
            val result = SocketChannel.open(UnixDomainSocketAddress.of(agentSock)).use { ch ->
                val input = Channels.newInputStream(ch)
                val out = Channels.newOutputStream(ch)
                out.write(frame(1, 1, "{\"protocol\":1,\"clientVersion\":\"it\"}".toByteArray())); out.flush()
                readFrame(input) // HELLO_ACK
                val req = JSONObject().put("method", method).put("params", params).toString().toByteArray()
                out.write(frame(3, 2, req)); out.flush()
                var response: JSONObject? = null
                while (response == null) {
                    val (type, reqId, payload) = readFrame(input)
                    if (type == 4 && reqId == 2) {
                        val obj = JSONObject(String(payload, Charsets.UTF_8))
                        require(obj.optBoolean("ok")) { "$method failed: $obj" }
                        response = obj.optJSONObject("result") ?: JSONObject()
                    }
                }
                response
            }
            Thread.sleep(150) // 真实 App 使用持久连接；临时连接关闭后给 QEMU chardev 留出重连时间
            return result
        }

        override suspend fun listListeners(): List<GuestTcpListener>? =
            runCatching { GuestTcpListenerParser.parseAgentResult(agentRequest("net.listeners")) }.getOrNull()

        override suspend fun ensureRelay(servicePort: Int): Int? = runCatching {
            agentRequest("net.relay", JSONObject().put("port", servicePort)).optInt("listenPort", 0)
        }.getOrNull()?.takeIf { it in 1..65535 }

        override suspend fun stopRelay(servicePort: Int) {
            runCatching { agentRequest("net.relayStop", JSONObject().put("port", servicePort)) }
        }

        override suspend fun addHostForward(rule: PortRule): Result<Unit> = runCatching {
            val r = qmpHmp("hostfwd_add net0 ${rule.proto}:${rule.hostAddr}:${rule.hostPort}-:${rule.guestPort}")
            if (r.contains("failed", true) || r.contains("error", true) || r.contains("invalid", true)) {
                error("hostfwd_add: $r")
            }
        }

        override suspend fun removeHostForward(rule: PortRule): Result<Unit> = runCatching {
            val r = qmpHmp("hostfwd_remove net0 ${rule.proto}:${rule.hostAddr}:${rule.hostPort}")
            if (r.contains("failed", true) || r.contains("error", true)) error("hostfwd_remove: $r")
        }
    }

    private fun httpStatus(port: Int): Int? = runCatching {
        val conn = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
        conn.connectTimeout = 1500
        conn.readTimeout = 1500
        conn.responseCode
    }.getOrNull()

    @Test(timeout = 90_000)
    fun manual_loopback_rule_becomes_reachable_from_host(): Unit = runBlocking {
        val qmpSock = System.getenv("WMB_VM_QMP_SOCK").orEmpty()
        val agentSock = System.getenv("WMB_VM_AGENT_SOCK").orEmpty()
        assumeTrue("set WMB_VM_QMP_SOCK and WMB_VM_AGENT_SOCK to run real VM integration", qmpSock.isNotBlank() && agentSock.isNotBlank())

        val backend = RawVmBackend(qmpSock, agentSock)
        println("IT: starting guest http server")
        val start = backend.agentRequest(
            "exec.start",
            JSONObject()
                .put("argv", org.json.JSONArray().put("/usr/bin/python3").put("-m").put("http.server").put("18081").put("--bind").put("127.0.0.1"))
                .put("cwd", "/tmp"),
        )
        val jobId = start.optString("jobId")
        println("IT: guest job=$jobId")
        val manager = InMemoryPortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var listenerSeen = false
            repeat(20) {
                if (backend.listListeners().orEmpty().any { it.port == 18081 && it.scope == "loopback" }) {
                    listenerSeen = true
                    return@repeat
                }
                Thread.sleep(200)
            }
            assertTrue("guest loopback listener 18081 not up", listenerSeen)
            println("IT: listener seen")

            val seed = manager.add(
                PortForwardRequest(
                    guestPort = 18081,
                    proto = "tcp",
                    preferredHostPort = 41250,
                    source = PortRuleSource.MANUAL,
                ),
                RuntimeConfig(),
            ).getOrThrow()
            assertTrue(backend.addHostForward(seed).isSuccess)
            println("IT: direct hostfwd added")
            assertFalse("direct hostfwd to loopback-only guest service should fail", httpStatus(41250) == 200)

            val engine = AutoPortForwardEngine(
                backend = backend,
                portManager = manager,
                scope = scope,
                isVmReady = { true },
                logger = { println("ENGINE: $it") },
            )
            println("IT: reconcile")
            engine.reconcileOnce()
            println("IT: reconciled")
            val rebound = manager.rules.single()
            assertEquals(PortRuleSource.MANUAL, rebound.source)
            assertEquals(41250, rebound.hostPort)
            assertEquals(18081, rebound.servicePort)
            assertTrue("manual rule should point at guest relay, was ${rebound.guestPort}", rebound.guestPort != 18081)
            println("IT: rebound=$rebound status=${httpStatus(41250)}")
            assertEquals(200, httpStatus(41250))
            runCatching { backend.removeHostForward(rebound) }
            runCatching { backend.stopRelay(18081) }
        } finally {
            if (jobId.isNotBlank()) {
                runCatching { backend.agentRequest("exec.signal", JSONObject().put("jobId", jobId).put("signal", "SIGTERM")) }
            }
            scope.cancel()
        }
        Unit
    }
}
