package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.runtime.PortForwardRequest
import com.wizard.wmb.linux.runtime.PortLease
import com.wizard.wmb.linux.runtime.PortOwnerKind
import com.wizard.wmb.linux.runtime.PortRegistry
import com.wizard.wmb.linux.runtime.PortRule
import com.wizard.wmb.linux.runtime.PortRuleSource
import com.wizard.wmb.linux.runtime.RuntimeConfig
import com.wizard.wmb.linux.runtime.RuntimeEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

private class FakeAutoPortBackend : AutoPortBackend {
    var listeners: List<GuestTcpListener>? = emptyList()
    var relayPort: Int = 39100
    var failRelay: Boolean = false
    val relays = mutableMapOf<Int, Int>()
    val stopRelayed = mutableListOf<Int>()
    val hostForwards = mutableMapOf<String, PortRule>()
    val addForwardCalls = mutableListOf<PortRule>()
    val removeForwardCalls = mutableListOf<PortRule>()
    var failNextAddForward = false

    override suspend fun listListeners(): List<GuestTcpListener>? = listeners

    override suspend fun ensureRelay(servicePort: Int): Int? {
        if (failRelay) return null
        val existing = relays[servicePort]
        if (existing != null) return existing
        relays[servicePort] = relayPort
        return relayPort
    }

    override suspend fun stopRelay(servicePort: Int) {
        relays.remove(servicePort)
        stopRelayed.add(servicePort)
    }

    override suspend fun addHostForward(rule: PortRule): Result<Unit> {
        addForwardCalls.add(rule)
        if (failNextAddForward) {
            failNextAddForward = false
            return Result.failure(IllegalStateException("hostfwd_add failed"))
        }
        if (hostForwards.containsKey(rule.id)) return Result.failure(IllegalStateException("duplicate hostfwd"))
        hostForwards[rule.id] = rule
        return Result.success(Unit)
    }

    override suspend fun removeHostForward(rule: PortRule): Result<Unit> {
        removeForwardCalls.add(rule)
        hostForwards.remove(rule.id)
        return Result.success(Unit)
    }
}

private class FakePortManager : PortForwardManager {
    val rules = mutableListOf<PortRule>()
    var nextId = 1
    val busyHostPorts = mutableSetOf<Int>()
    var nextFallbackHostPort = 40100
    val releasedLeases = mutableListOf<Int>()
    val addedRequests = mutableListOf<PortForwardRequest>()

    override suspend fun list(): List<PortRule> = rules.toList()

    override suspend fun add(request: PortForwardRequest, runtimeConfig: RuntimeConfig): Result<PortRule> {
        addedRequests.add(request)
        val servicePort = request.servicePort ?: request.guestPort
        val existing = rules.firstOrNull { rule ->
            if (!rule.enabled || rule.proto != request.proto || rule.workspaceId != request.workspaceId) return@firstOrNull false
            if (request.source == PortRuleSource.AUTO) {
                rule.source == PortRuleSource.AUTO && rule.servicePort == servicePort && rule.guestPort == request.guestPort
            } else {
                rule.guestPort == request.guestPort || rule.servicePort == request.guestPort
            }
        }
        if (existing != null) return Result.success(existing)
        var hostPort = request.preferredHostPort
        if (hostPort == null || hostPort in busyHostPorts || rules.any { it.hostPort == hostPort }) {
            while (rules.any { it.hostPort == nextFallbackHostPort } || nextFallbackHostPort in busyHostPorts) nextFallbackHostPort++
            hostPort = nextFallbackHostPort++
        }
        val rule = PortRule(
            id = "pf_" + nextId++,
            proto = request.proto,
            hostAddr = "127.0.0.1",
            hostPort = hostPort,
            guestPort = request.guestPort,
            workspaceId = request.workspaceId,
            enabled = true,
            source = request.source,
            servicePort = servicePort,
        )
        rules.add(rule)
        return Result.success(rule)
    }

    override suspend fun remove(id: String): Result<Unit> {
        val rule = rules.firstOrNull { it.id == id } ?: return Result.failure(NoSuchElementException(id))
        rules.remove(rule)
        releasedLeases.add(rule.hostPort)
        return Result.success(Unit)
    }

    override suspend fun restoreAll(): Result<List<PortRule>> = Result.success(rules.toList())

    val suppressedPorts = mutableSetOf<Int>()

    override suspend fun suppressedAutoPorts(): Set<Int> = suppressedPorts.toSet()

    override suspend fun setAutoPortSuppressed(servicePort: Int, suppressed: Boolean) {
        if (suppressed) suppressedPorts.add(servicePort) else suppressedPorts.remove(servicePort)
    }

    override fun previewUrl(rule: PortRule): String = "http://${rule.hostAddr}:${rule.hostPort}"
}

class AutoPortForwardEngineTest {

    private fun engine(
        backend: FakeAutoPortBackend,
        manager: FakePortManager,
        scope: CoroutineScope,
        pollMs: Long = 1200L,
        missingConfirm: Int = 2,
    ) = AutoPortForwardEngine(
        backend = backend,
        portManager = manager,
        runtimeConfig = { RuntimeConfig() },
        scope = scope,
        isVmReady = { true },
        pollIntervalMs = pollMs,
        missingConfirmPolls = missingConfirm,
    )

    private fun listener(port: Int, scope: String = "wildcard", addr: String = "0.0.0.0") =
        GuestTcpListener(port = port, addr = addr, scope = scope)

    @Test
    fun 解析agent监听结果并过滤非TCP() {
        val json = JSONObject().put(
            "listeners",
            JSONArray()
                .put(JSONObject().put("proto", "tcp").put("addr", "0.0.0.0").put("port", 8080).put("scope", "wildcard"))
                .put(JSONObject().put("proto", "tcp").put("addr", "127.0.0.1").put("port", 3000).put("scope", "loopback"))
                .put(JSONObject().put("proto", "udp").put("addr", "0.0.0.0").put("port", 5353).put("scope", "wildcard"))
                .put(JSONObject().put("proto", "tcp").put("addr", "0.0.0.0").put("port", 0).put("scope", "wildcard")),
        )
        val parsed = GuestTcpListenerParser.parseAgentResult(json)
        assertEquals(listOf(8080 to "wildcard", 3000 to "loopback"), parsed.map { it.port to it.scope })
    }

    @Test
    fun 解析procNet的IPv4与IPv6监听且只保留LISTEN() {
        val stdout = """
            __WMB_V4__
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 00000000:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 1001
               1: 0100007F:0BB8 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 1002
               2: 0100007F:1F91 00000000:0000 01 00000000:00000000 00:00000000 00000000     0        0 1003
            __WMB_V6__
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 00000000000000000000000001000000:1388 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 0 0 1004
        """.trimIndent()
        val parsed = GuestTcpListenerParser.parseProcNet(stdout)
        assertEquals(3, parsed.size)
        assertEquals(8080, parsed[0].port)
        assertEquals("wildcard", parsed[0].scope)
        assertEquals(3000, parsed[1].port)
        assertEquals("loopback", parsed[1].scope)
        assertEquals(5000, parsed[2].port)
        assertEquals("loopback", parsed[2].scope)
        assertEquals("ipv6", parsed[2].family)
    }

    @Test
    fun 聚合监听地址时非回环优先直接映射() {
        val grouped = aggregateListeners(
            listOf(
                listener(3000, "loopback", "127.0.0.1"),
                listener(3000, "wildcard", "0.0.0.0"),
                listener(5000, "loopback", "127.0.0.1"),
                listener(6000, "interface", "10.0.2.15"),
            ),
        )
        assertEquals(true, grouped.getValue(3000).directReachable)
        assertFalse(grouped.getValue(3000).loopbackOnly)
        assertEquals(true, grouped.getValue(5000).loopbackOnly)
        assertFalse(grouped.getValue(5000).directReachable)
        assertEquals(true, grouped.getValue(6000).directReachable)
    }

    @Test
    fun 新端口自动映射优先同端口且重复轮询不重复添加() = runBlocking {
        val backend = FakeAutoPortBackend()
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        backend.listeners = listOf(listener(8080, "wildcard", "0.0.0.0"))

        engine.reconcileOnce()
        val rule = manager.rules.single()
        assertEquals(PortRuleSource.AUTO, rule.source)
        assertEquals(8080, rule.hostPort)
        assertEquals(8080, rule.guestPort)
        assertEquals(8080, rule.servicePort)
        assertEquals(listOf(8080), backend.hostForwards.values.map { it.guestPort })
        assertEquals(listOf(8080), engine.lastMappedPorts)

        engine.reconcileOnce()
        assertEquals(1, manager.rules.size)
        assertEquals(1, backend.addForwardCalls.size)
        scope.cancel()
    }

    @Test
    fun 回环监听端口通过guest中继映射且宿主保持同端口() = runBlocking {
        val backend = FakeAutoPortBackend().apply { relayPort = 39100 }
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        backend.listeners = listOf(listener(5000, "loopback", "127.0.0.1"))

        engine.reconcileOnce()
        val rule = manager.rules.single()
        assertEquals(5000, rule.servicePort)
        assertEquals(5000, rule.hostPort)
        assertEquals(39100, rule.guestPort)
        assertEquals(39100, backend.hostForwards.getValue(rule.id).guestPort)
        assertEquals(5000 to 39100, backend.relays.entries.single().toPair())
        assertEquals("http://127.0.0.1:5000", manager.previewUrl(rule))
        scope.cancel()
    }

    @Test
    fun 手动规则遇到回环监听时自动切到中继目标并保留宿主端口() = runBlocking {
        val backend = FakeAutoPortBackend().apply { relayPort = 39100 }
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        val manual = manager.add(
            PortForwardRequest(
                guestPort = 80,
                proto = "tcp",
                preferredHostPort = 41149,
                source = PortRuleSource.MANUAL,
            ),
            RuntimeConfig(),
        ).getOrThrow()
        backend.hostForwards[manual.id] = manual
        backend.listeners = listOf(listener(80, "loopback", "127.0.0.1"))

        engine.reconcileOnce()
        val rebound = manager.rules.single()
        assertEquals(PortRuleSource.MANUAL, rebound.source)
        assertEquals(80, rebound.servicePort)
        assertEquals(41149, rebound.hostPort)
        assertEquals(39100, rebound.guestPort)
        assertEquals(39100, backend.hostForwards.getValue(rebound.id).guestPort)
        assertEquals(80 to 39100, backend.relays.entries.single().toPair())

        // 服务改为监听所有网卡后回到直连目标，不再需要中继
        backend.listeners = listOf(listener(80, "wildcard", "0.0.0.0"))
        engine.reconcileOnce()
        val direct = manager.rules.single()
        assertEquals(PortRuleSource.MANUAL, direct.source)
        assertEquals(41149, direct.hostPort)
        assertEquals(80, direct.guestPort)
        assertEquals(80, backend.hostForwards.getValue(direct.id).guestPort)
        assertTrue(backend.stopRelayed.contains(80))
        scope.cancel()
    }

    @Test
    fun 低端口80自动映射到宿主8080且冲突时退回可用端口() = runBlocking {
        val backend = FakeAutoPortBackend()
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        backend.listeners = listOf(listener(80, "wildcard", "0.0.0.0"))

        engine.reconcileOnce()
        val rule = manager.rules.single()
        assertEquals(80, rule.servicePort)
        assertEquals(80, rule.guestPort)
        assertEquals(8080, rule.hostPort)
        assertEquals("http://127.0.0.1:8080", manager.previewUrl(rule))
        assertEquals(8080, manager.addedRequests.single().preferredHostPort)

        manager.busyHostPorts.add(8080)
        manager.rules.clear()
        backend.hostForwards.clear()
        engine.reconcileOnce()
        val fallback = manager.rules.single()
        assertEquals(80, fallback.servicePort)
        assertEquals(40100, fallback.hostPort)
        scope.cancel()
    }

    @Test
    fun 宿主端口被占用时自动分配可用端口并记录实际hostPort() = runBlocking {
        val backend = FakeAutoPortBackend()
        val manager = FakePortManager().apply { busyHostPorts.add(8080) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        backend.listeners = listOf(listener(8080, "wildcard", "0.0.0.0"))

        engine.reconcileOnce()
        val rule = manager.rules.single()
        assertEquals(8080, rule.servicePort)
        assertEquals(40100, rule.hostPort)
        assertEquals(40100, backend.hostForwards.getValue(rule.id).hostPort)
        assertEquals("http://127.0.0.1:40100", manager.previewUrl(rule))
        scope.cancel()
    }

    @Test
    fun 端口消失连续确认后才移除并释放租约() = runBlocking {
        val backend = FakeAutoPortBackend()
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope, missingConfirm = 2)
        backend.listeners = listOf(listener(3000, "wildcard", "0.0.0.0"))
        engine.reconcileOnce()
        assertEquals(1, manager.rules.size)

        backend.listeners = emptyList()
        engine.reconcileOnce()
        // 第一次消失只计数，不立刻移除，避免瞬时抖动
        assertEquals(1, manager.rules.size)

        engine.reconcileOnce()
        assertTrue(manager.rules.isEmpty())
        assertEquals(listOf(3000), manager.releasedLeases)
        assertTrue(backend.hostForwards.isEmpty())
        assertEquals(1, backend.removeForwardCalls.size)
        scope.cancel()
    }

    @Test
    fun 读取监听失败时不误删已有规则() = runBlocking {
        val backend = FakeAutoPortBackend()
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope, missingConfirm = 1)
        backend.listeners = listOf(listener(3000, "wildcard", "0.0.0.0"))
        engine.reconcileOnce()
        backend.listeners = null
        engine.reconcileOnce()
        engine.reconcileOnce()
        assertEquals(1, manager.rules.size)
        scope.cancel()
    }

    @Test
    fun 中继端口变化时重建自动规则() = runBlocking {
        val backend = FakeAutoPortBackend().apply { relayPort = 39100 }
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        backend.listeners = listOf(listener(5000, "loopback", "127.0.0.1"))
        engine.reconcileOnce()
        val first = manager.rules.single()
        assertEquals(39100, first.guestPort)

        backend.relays.clear()
        backend.relayPort = 39101
        engine.reconcileOnce()
        val replaced = manager.rules.single()
        assertTrue(replaced.id != first.id)
        assertEquals(39101, replaced.guestPort)
        assertEquals(5000, replaced.hostPort)
        assertEquals(39101, backend.hostForwards.getValue(replaced.id).guestPort)
        scope.cancel()
    }

    @Test
    fun 手动移除自动规则后本次运行内保持抑制() = runBlocking {
        val backend = FakeAutoPortBackend()
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        backend.listeners = listOf(listener(4000, "wildcard", "0.0.0.0"))
        engine.reconcileOnce()
        val rule = manager.rules.single()

        engine.suppress(rule.servicePort)
        engine.reconcileOnce()
        assertTrue(manager.rules.isEmpty())
        engine.reconcileOnce()
        assertTrue(manager.rules.isEmpty())
        scope.cancel()
    }

    @Test
    fun hostfwd添加失败时回滚规则并释放租约() = runBlocking {
        val backend = FakeAutoPortBackend().apply { failNextAddForward = true }
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        backend.listeners = listOf(listener(9000, "wildcard", "0.0.0.0"))
        engine.reconcileOnce()
        assertTrue(manager.rules.isEmpty())
        assertEquals(listOf(9000), manager.releasedLeases)

        // 下一轮自动重试成功
        engine.reconcileOnce()
        assertEquals(1, manager.rules.size)
        assertEquals(9000, manager.rules.single().hostPort)
        scope.cancel()
    }

    @Test
    fun 手动规则已覆盖的端口不重复添加自动规则() = runBlocking {
        val backend = FakeAutoPortBackend()
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = engine(backend, manager, scope)
        manager.add(
            PortForwardRequest(guestPort = 3000, proto = "tcp", preferredHostPort = 3000),
            RuntimeConfig(),
        )
        backend.listeners = listOf(listener(3000, "wildcard", "0.0.0.0"))
        engine.reconcileOnce()
        assertEquals(1, manager.rules.size)
        assertEquals(PortRuleSource.MANUAL, manager.rules.single().source)
        assertTrue(backend.addForwardCalls.isEmpty())
        scope.cancel()
    }

    @Test
    fun 规则持久化保留来源与服务端口() = runBlocking {
        val dir = Files.createTempDirectory("wmb-port-test").toFile()
        val file = File(dir, "port-rules.json")
        val registry = object : PortRegistry {
            var seq = 0
            val leases = mutableListOf<PortLease>()
            override suspend fun reserve(
                engine: RuntimeEngine,
                ownerKind: PortOwnerKind,
                workspaceId: String,
                proto: String,
                preferredPort: Int?,
                guestPort: Int?,
            ): Result<PortLease> {
                val port = preferredPort ?: (45000 + seq)
                val lease = PortLease(
                    id = "lease_" + (++seq),
                    engine = engine,
                    ownerKind = ownerKind,
                    workspaceId = workspaceId,
                    proto = proto,
                    hostPort = port,
                    guestPort = guestPort,
                )
                leases.add(lease)
                return Result.success(lease)
            }

            override suspend fun release(leaseId: String): Result<Unit> = Result.success(Unit)
            override suspend fun list(): List<PortLease> = leases.toList()
            override suspend fun findByHostPort(hostPort: Int, proto: String): PortLease? =
                leases.firstOrNull { it.hostPort == hostPort && it.proto == proto }
        }
        val manager = PersistentPortForwardManager(file, registry)
        val rule = manager.add(
            PortForwardRequest(
                guestPort = 39100,
                proto = "tcp",
                preferredHostPort = 5000,
                source = PortRuleSource.AUTO,
                servicePort = 5000,
            ),
            RuntimeConfig(),
        ).getOrThrow()
        assertEquals(PortRuleSource.AUTO, rule.source)
        assertEquals(5000, rule.servicePort)

        val reloaded = PersistentPortForwardManager(file, registry).list().single()
        assertEquals(PortRuleSource.AUTO, reloaded.source)
        assertEquals(5000, reloaded.servicePort)
        assertEquals(39100, reloaded.guestPort)
        assertEquals(5000, reloaded.hostPort)

        // 同参数幂等
        val again = PersistentPortForwardManager(file, registry).add(
            PortForwardRequest(
                guestPort = 39100,
                proto = "tcp",
                preferredHostPort = 5000,
                source = PortRuleSource.AUTO,
                servicePort = 5000,
            ),
            RuntimeConfig(),
        ).getOrThrow()
        assertEquals(rule.id, again.id)
        file.delete()
        dir.delete()
        Unit
    }


    @Test
    fun 启动恢复只保留手动规则并释放遗留下来的自动规则() = runBlocking {
        val dir = Files.createTempDirectory("wmb-port-restore-test").toFile()
        val file = File(dir, "port-rules.json")
        val registry = object : PortRegistry {
            var seq = 0
            val leases = mutableListOf<PortLease>()
            override suspend fun reserve(
                engine: RuntimeEngine,
                ownerKind: PortOwnerKind,
                workspaceId: String,
                proto: String,
                preferredPort: Int?,
                guestPort: Int?,
            ): Result<PortLease> {
                val port = preferredPort ?: (45000 + seq)
                val lease = PortLease(
                    id = "lease_" + (++seq),
                    engine = engine,
                    ownerKind = ownerKind,
                    workspaceId = workspaceId,
                    proto = proto,
                    hostPort = port,
                    guestPort = guestPort,
                )
                leases += lease
                return Result.success(lease)
            }

            override suspend fun release(leaseId: String): Result<Unit> {
                leases.removeAll { it.id == leaseId }
                return Result.success(Unit)
            }

            override suspend fun list(): List<PortLease> = leases.toList()
            override suspend fun findByHostPort(hostPort: Int, proto: String): PortLease? =
                leases.firstOrNull { it.hostPort == hostPort && it.proto == proto }
        }
        val manager = PersistentPortForwardManager(file, registry)
        manager.add(
            PortForwardRequest(
                guestPort = 39100,
                proto = "tcp",
                preferredHostPort = 5000,
                source = PortRuleSource.AUTO,
                servicePort = 5000,
            ),
            RuntimeConfig(),
        ).getOrThrow()
        manager.add(
            PortForwardRequest(
                guestPort = 39200,
                proto = "tcp",
                preferredHostPort = 6000,
                source = PortRuleSource.MANUAL,
                servicePort = 39200,
            ),
            RuntimeConfig(),
        ).getOrThrow()
        assertEquals(2, registry.leases.size)

        val reloaded = PersistentPortForwardManager(file, registry)
        val restored = reloaded.restoreAll().getOrThrow()
        assertEquals(listOf(PortRuleSource.MANUAL), restored.map { it.source })
        assertEquals(39200, restored.single().guestPort)
        assertEquals(6000, restored.single().hostPort)
        assertTrue(registry.leases.none { it.guestPort == 39100 })
        assertEquals(listOf(PortRuleSource.MANUAL), reloaded.list().map { it.source })

        reloaded.setAutoPortSuppressed(5000, true)
        assertTrue(PersistentPortForwardManager(file, registry).suppressedAutoPorts() == setOf(5000))
        reloaded.setAutoPortSuppressed(5000, false)
        assertTrue(PersistentPortForwardManager(file, registry).suppressedAutoPorts().isEmpty())

        file.delete()
        File(dir, "port-suppressed.json").delete()
        dir.delete()
        Unit
    }

    @Test
    fun 自动映射抑制状态在新引擎实例中仍然生效并支持恢复() = runBlocking {
        val backend = FakeAutoPortBackend()
        val manager = FakePortManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        backend.listeners = listOf(listener(4000, "wildcard", "0.0.0.0"))
        val first = engine(backend, manager, scope)
        first.reconcileOnce()
        assertEquals(1, manager.rules.size)
        first.suppress(4000)
        first.reconcileOnce()
        assertTrue(manager.rules.isEmpty())

        val second = engine(backend, manager, scope)
        second.reconcileOnce()
        assertTrue(manager.rules.isEmpty())

        second.unsuppress(4000)
        second.reconcileOnce()
        assertEquals(1, manager.rules.size)
        assertEquals(4000, manager.rules.single().servicePort)
        scope.cancel()
    }
}
