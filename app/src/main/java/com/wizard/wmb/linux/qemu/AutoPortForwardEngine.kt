package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.runtime.PortForwardRequest
import com.wizard.wmb.linux.runtime.PortRule
import com.wizard.wmb.linux.runtime.PortRuleSource
import com.wizard.wmb.linux.runtime.RuntimeConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Guest 内一个 TCP 监听端口的描述（来自 net.listeners 或 /proc/net/tcp{,6}）。 */
data class GuestTcpListener(
    val port: Int,
    val addr: String,
    /** wildcard（0.0.0.0/::）、loopback（127.x/::1）、interface（虚拟机网卡地址）或 other */
    val scope: String,
    val family: String = "",
)

/** 自动端口发现引擎与 Guest/QMP 的桥接接口，便于单元测试注入假实现。 */
interface AutoPortBackend {
    /** 返回 guest 当前 TCP 监听列表；返回 null 表示本次读取失败（调用方不得据此移除规则）。 */
    suspend fun listListeners(): List<GuestTcpListener>?

    /** 为仅监听 127.0.0.1/::1 的服务建立 guest 内 0.0.0.0 中继，返回中继监听端口；失败返回 null。 */
    suspend fun ensureRelay(servicePort: Int): Int?

    suspend fun stopRelay(servicePort: Int)

    suspend fun addHostForward(rule: PortRule): Result<Unit>

    suspend fun removeHostForward(rule: PortRule): Result<Unit>
}

/** 同一端口多条监听地址聚合后的可达性判断。 */
data class AggregatedGuestPort(
    val port: Int,
    /** 存在 0.0.0.0 / :: / 网卡地址监听，QEMU hostfwd 可直达。 */
    val directReachable: Boolean,
    /** 仅监听回环地址，需要 guest 内中继。 */
    val loopbackOnly: Boolean,
)

/** 解析 guest-agent 的 net.listeners 结果或 /proc/net/tcp{,6} 输出（纯逻辑，便于单测）。 */
internal object GuestTcpListenerParser {

    fun parseAgentResult(result: JSONObject): List<GuestTcpListener> {
        val array: JSONArray = result.optJSONArray("listeners") ?: return emptyList()
        val out = ArrayList<GuestTcpListener>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val proto = obj.optString("proto", "tcp").lowercase()
            if (proto.isNotEmpty() && proto != "tcp") continue
            val port = obj.optInt("port", 0)
            if (port !in 1..65535) continue
            out.add(
                GuestTcpListener(
                    port = port,
                    addr = obj.optString("addr"),
                    scope = obj.optString("scope").ifBlank { "other" },
                    family = obj.optString("family"),
                ),
            )
        }
        return out
    }

    /** 解析由 `echo __WMB_V4__; cat /proc/net/tcp; echo __WMB_V6__; cat /proc/net/tcp6` 产生的输出。 */
    fun parseProcNet(stdout: String): List<GuestTcpListener> {
        val out = ArrayList<GuestTcpListener>()
        var family = "ipv4"
        for (rawLine in stdout.lineSequence()) {
            val line = rawLine.trim()
            if (line == "__WMB_V4__") {
                family = "ipv4"
                continue
            }
            if (line == "__WMB_V6__") {
                family = "ipv6"
                continue
            }
            if (line.isEmpty() || line.startsWith("sl") || line.contains("local_address")) continue
            val fields = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (fields.size < 4) continue
            val local = fields[1].uppercase()
            val state = fields[3].uppercase()
            if (state != "0A") continue // TCP_LISTEN
            val colon = local.lastIndexOf(':')
            if (colon <= 0 || colon + 1 >= local.length) continue
            val port = local.substring(colon + 1).toIntOrNull(16) ?: continue
            if (port !in 1..65535) continue
            val parsed = parseHexAddress(local.substring(0, colon)) ?: continue
            out.add(GuestTcpListener(port = port, addr = parsed.first, scope = parsed.second, family = family))
        }
        return out
    }

    /** /proc/net/tcp{,6} 的地址按 32 位字小端存放，逐字反转后还原为真实 IP。 */
    private fun parseHexAddress(hex: String): Pair<String, String>? {
        if (hex.length != 8 && hex.length != 32) return null
        val raw = ByteArray(hex.length / 2)
        for (i in raw.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            raw[i] = ((hi shl 4) or lo).toByte()
        }
        val ipBytes = if (raw.size == 4) {
            byteArrayOf(raw[3], raw[2], raw[1], raw[0])
        } else {
            val out = ByteArray(16)
            for (word in 0 until 4) {
                val base = word * 4
                out[base] = raw[base + 3]
                out[base + 1] = raw[base + 2]
                out[base + 2] = raw[base + 1]
                out[base + 3] = raw[base]
            }
            out
        }
        val addr = runCatching { InetAddress.getByAddress(ipBytes).hostAddress }.getOrDefault(hex)
        val v4 = ipBytes.takeIf { it.size == 16 && it.take(10).all { b -> b.toInt() == 0 } && it[10].toInt() == -1 && it[11].toInt() == -1 }
        val effective = v4?.copyOfRange(12, 16) ?: if (ipBytes.size == 16 && ipBytes.take(10).all { b -> b.toInt() == 0 } && ipBytes[10].toInt() == 0 && ipBytes[11].toInt() == 0 && ipBytes[12].toInt() == 0 && ipBytes[13].toInt() == 0 && ipBytes[14].toInt() == 0 && ipBytes[15].toInt() == 0) {
            ByteArray(4)
        } else {
            ipBytes
        }
        val scope = when {
            effective.all { it.toInt() == 0 } -> "wildcard"
            effective.size == 4 && effective[0].toInt() == 127 -> "loopback"
            effective.size == 16 && effective.take(15).all { b -> b.toInt() == 0 } && effective[15].toInt() == 1 -> "loopback"
            else -> "interface"
        }
        return addr to scope
    }
}

/** 把监听列表按端口聚合：只要有非回环地址监听就直接映射，只有回环监听才需要中继。 */
internal fun aggregateListeners(listeners: List<GuestTcpListener>): Map<Int, AggregatedGuestPort> {
    val grouped = listeners.filter { it.port in 1..65535 }.groupBy { it.port }
    return grouped.mapValues { (port, entries) ->
        val direct = entries.any { it.scope == "wildcard" || it.scope == "interface" || it.scope == "other" }
        val loopbackOnly = !direct && entries.isNotEmpty() && entries.all { it.scope == "loopback" }
        AggregatedGuestPort(port = port, directReachable = direct, loopbackOnly = loopbackOnly)
    }
}

/**
 * VM 端口自动发现与映射引擎。
 *
 * 零配置：VM 就绪后周期轮询 Guest 的 TCP 监听端口，发现的新端口自动登记 PortRule（来源 AUTO）
 * 并通过 QEMU hostfwd 映射到手机本机 127.0.0.1；优先同端口，冲突时由 PortRegistry 自动分配可用端口。
 * 仅监听回环地址的服务会先在 Guest 内建立 0.0.0.0 中继，再映射中继端口。
 * 端口消失连续确认后自动移除规则并释放租约；VM 重启后由同一引擎按实际监听自动重建。
 */
class AutoPortForwardEngine(
    private val backend: AutoPortBackend,
    private val portManager: PortForwardManager,
    private val runtimeConfig: () -> RuntimeConfig = { RuntimeConfig() },
    private val scope: CoroutineScope,
    private val workspaceId: () -> String = { "default" },
    private val isVmReady: () -> Boolean,
    private val pollIntervalMs: Long = 1200L,
    private val missingConfirmPolls: Int = 2,
    private val logger: (String) -> Unit = {},
) {
    private val mutex = Mutex()
    private val missingPolls = ConcurrentHashMap<Int, Int>()
    private val relayByService = ConcurrentHashMap<Int, Int>()
    private val suppressed: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap())
    private var suppressionLoaded = false

    private var job: Job? = null

    @Volatile
    private var running = false

    @Volatile
    var lastMappedPorts: List<Int> = emptyList()
        private set

    fun start() {
        if (job?.isActive == true) return
        running = true
        job = scope.launch(Dispatchers.IO) {
            logger("自动端口发现已启动（轮询 ${pollIntervalMs}ms）")
            while (isActive && running) {
                if (isVmReady()) {
                    runCatching { reconcileOnce() }.onFailure {
                        logger("自动端口同步失败：" + (it.message ?: it.javaClass.simpleName))
                    }
                }
                delay(pollIntervalMs)
            }
        }
    }

    fun stop() {
        running = false
        job?.cancel()
        job = null
        missingPolls.clear()
        relayByService.clear()
        suppressed.clear()
        suppressionLoaded = false
    }

    private suspend fun ensureSuppressionLoadedLocked() {
        if (suppressionLoaded) return
        suppressed.addAll(runCatching { portManager.suppressedAutoPorts() }.getOrDefault(emptySet()))
        suppressionLoaded = true
    }

    /** 用户手动移除某条自动规则后，跨重启保持抑制，直到用户手动为该端口添加规则或清除抑制。 */
    suspend fun suppress(servicePort: Int) {
        if (servicePort <= 0) return
        mutex.withLock {
            ensureSuppressionLoadedLocked()
            suppressed.add(servicePort)
            runCatching { portManager.setAutoPortSuppressed(servicePort, true) }
        }
    }

    suspend fun suppressedPorts(): Set<Int> = mutex.withLock {
        ensureSuppressionLoadedLocked()
        suppressed.toSet()
    }

    /** 用户手动为该服务端口建立规则时清除持久化的抑制标记。 */
    suspend fun unsuppress(servicePort: Int) {
        if (servicePort <= 0) return
        mutex.withLock {
            ensureSuppressionLoadedLocked()
            suppressed.remove(servicePort)
            runCatching { portManager.setAutoPortSuppressed(servicePort, false) }
        }
    }

    /** 单次对账：把当前 Guest 监听集合同步为 PortRule 与 QMP hostfwd 集合。 */
    suspend fun reconcileOnce() = mutex.withLock {
        ensureSuppressionLoadedLocked()
        val listeners = backend.listListeners() ?: return@withLock
        val aggregated = aggregateListeners(listeners)

        // 1. 已存在的规则：自动规则在端口消失连续确认后清理；所有规则在中继/直连目标变化时重建。
        //    手动规则（例如 preview_url 先于服务启动时创建的规则）也要跟随真实监听地址切换：
        //    回环监听服务先经 Guest 中继再映射，否则 hostfwd 指向 Guest 网卡地址会连接失败。
        val existing = portManager.list().filter { it.enabled && it.proto == "tcp" }
        for (rule in existing) {
            val servicePort = rule.servicePort
            if (rule.source == PortRuleSource.AUTO && servicePort in suppressed) {
                removeAutoRule(rule)
                relayByService.remove(servicePort)
                missingPolls.remove(servicePort)
                runCatching { backend.stopRelay(servicePort) }
                continue
            }
            val listener = aggregated[servicePort]
            if (listener == null) {
                if (rule.source == PortRuleSource.MANUAL) {
                    missingPolls.remove(servicePort)
                    continue
                }
                val count = (missingPolls[servicePort] ?: 0) + 1
                if (count >= missingConfirmPolls) {
                    logger("端口 $servicePort 连续 $count 次未监听，移除自动映射")
                    removeAutoRule(rule)
                    missingPolls.remove(servicePort)
                    relayByService.remove(servicePort)
                    runCatching { backend.stopRelay(servicePort) }
                } else {
                    missingPolls[servicePort] = count
                }
                continue
            }
            missingPolls.remove(servicePort)
            val target = resolveTargetPort(listener, servicePort)
            if (target != null && target != rule.guestPort) {
                logger("端口 $servicePort 映射目标变化（${rule.guestPort} -> $target），重建规则")
                if (rule.source == PortRuleSource.AUTO) {
                    if (removeAutoRule(rule)) {
                        addAutoRule(servicePort, target)
                    }
                } else {
                    rebindManualRule(rule, target)
                }
            }
        }

        // 2. 新出现的监听端口自动映射（手动规则已覆盖的端口不重复添加）
        val current = portManager.list().filter { it.enabled && it.proto == "tcp" }
        val manualCovered = current.filter { it.source == PortRuleSource.MANUAL }
            .flatMap { listOf(it.guestPort, it.servicePort) }
            .toSet()
        val autoCovered = current.filter { it.source == PortRuleSource.AUTO }.map { it.servicePort }.toSet()
        for ((port, listener) in aggregated.toSortedMap()) {
            if (port in suppressed || port in manualCovered || port in autoCovered) continue
            val target = resolveTargetPort(listener, port) ?: continue
            addAutoRule(port, target)
        }

        // 3. 清理不再需要的中继
        val needRelayPorts = aggregated.filter { (port, info) -> info.loopbackOnly && port !in suppressed }.keys
        val staleRelays = relayByService.keys.filter { it !in needRelayPorts }
        for (port in staleRelays) {
            relayByService.remove(port)
            runCatching { backend.stopRelay(port) }
        }
        lastMappedPorts = portManager.list()
            .filter { it.source == PortRuleSource.AUTO && it.enabled }
            .map { it.servicePort }
            .sorted()
    }

    private suspend fun resolveTargetPort(listener: AggregatedGuestPort, servicePort: Int): Int? {
        if (!listener.loopbackOnly) {
            return servicePort
        }
        val relayPort = runCatching { backend.ensureRelay(servicePort) }.getOrNull()
        if (relayPort != null && relayPort != servicePort) {
            relayByService[servicePort] = relayPort
            return relayPort
        }
        // RPC 暂时失败时沿用已确认过的中继端口，避免抖动误删映射
        val cached = relayByService[servicePort]
        if (cached == null) {
            logger("回环监听端口 $servicePort 无法建立 Guest 内中继（Guest Agent 可能不支持 net.relay）")
        }
        return cached
    }

    private suspend fun addAutoRule(servicePort: Int, guestPort: Int) {
        val existedBefore = portManager.list().map { it.id }.toSet()
        val request = PortForwardRequest(
            guestPort = guestPort,
            proto = "tcp",
            preferredHostPort = PortHostPortPolicy.preferredHostPort(servicePort),
            workspaceId = workspaceId(),
            source = PortRuleSource.AUTO,
            servicePort = servicePort,
        )
        val rule = portManager.add(request, runtimeConfig()).getOrElse { error ->
            logger("登记自动端口 $servicePort 失败：" + (error.message ?: error.javaClass.simpleName))
            return
        }
        if (rule.id in existedBefore) return
        val added = backend.addHostForward(rule)
        if (added.isFailure) {
            logger("添加 hostfwd 失败（服务端口 $servicePort -> 宿主 ${rule.hostPort}）：" + (added.exceptionOrNull()?.message ?: "未知原因"))
            runCatching { portManager.remove(rule.id) }
            return
        }
        logger("自动映射 http://127.0.0.1:${rule.hostPort} -> guest ${rule.guestPort}（服务端口 $servicePort）")
    }

    /** 手动规则目标变化时，用同一宿主端口重建 hostfwd（不改变用户可见端口与来源）。 */
    private suspend fun rebindManualRule(rule: PortRule, target: Int) {
        val oldForward = backend.removeHostForward(rule)
        val removed = portManager.remove(rule.id)
        if (removed.isFailure) {
            logger("手动规则 ${rule.id} 目标切换前移除失败：" + (removed.exceptionOrNull()?.message ?: "unknown"))
            return
        }
        val replacement = portManager.add(
            PortForwardRequest(
                guestPort = target,
                proto = rule.proto,
                preferredHostPort = rule.hostPort,
                workspaceId = rule.workspaceId,
                source = rule.source,
                servicePort = rule.servicePort,
            ),
            runtimeConfig(),
        ).getOrElse { error ->
            logger("手动规则 ${rule.id} 目标切换登记失败：" + (error.message ?: "unknown"))
            // 尽量恢复旧规则，避免用户原有映射消失
            runCatching {
                val restored = portManager.add(
                    PortForwardRequest(
                        guestPort = rule.guestPort,
                        proto = rule.proto,
                        preferredHostPort = rule.hostPort,
                        workspaceId = rule.workspaceId,
                        source = rule.source,
                        servicePort = rule.servicePort,
                    ),
                    runtimeConfig(),
                ).getOrThrow()
                backend.addHostForward(restored).getOrThrow()
            }
            return
        }
        val added = backend.addHostForward(replacement)
        if (added.isFailure) {
            logger("手动规则 ${rule.id} 目标切换 hostfwd 失败：" + (added.exceptionOrNull()?.message ?: "unknown"))
            runCatching { portManager.remove(replacement.id) }
            if (oldForward.isSuccess) {
                runCatching {
                    val restored = portManager.add(
                        PortForwardRequest(
                            guestPort = rule.guestPort,
                            proto = rule.proto,
                            preferredHostPort = rule.hostPort,
                            workspaceId = rule.workspaceId,
                            source = rule.source,
                            servicePort = rule.servicePort,
                        ),
                        runtimeConfig(),
                    ).getOrThrow()
                    backend.addHostForward(restored).getOrThrow()
                }
            }
        }
    }

    private suspend fun removeAutoRule(rule: PortRule): Boolean {
        val removedForward = runCatching { backend.removeHostForward(rule) }
        removedForward.exceptionOrNull()?.let {
            logger("移除 hostfwd 失败（${rule.id}）：" + (it.message ?: it.javaClass.simpleName))
        }
        val removed = runCatching { portManager.remove(rule.id) }
        removed.exceptionOrNull()?.let {
            logger("移除端口规则失败（${rule.id}）：" + (it.message ?: it.javaClass.simpleName))
        }
        return removed.isSuccess
    }
}

/** 生产环境后端：优先使用 Guest Agent 的 net.listeners / net.relay RPC，旧版 Guest Agent 退化为 exec.run 读取 /proc/net。 */
class GuestAutoPortBackend(
    private val agent: GuestAgentClient,
    private val qmp: QmpClient,
) : AutoPortBackend {

    private fun hasCapability(method: String): Boolean {
        val caps = agent.peerInfo?.optJSONArray("capabilities") ?: return false
        for (i in 0 until caps.length()) {
            if (caps.optString(i) == method) return true
        }
        return false
    }

    private fun internalPortsFromHello(): Set<Int> {
        val ports = mutableSetOf(18080)
        val arr = agent.peerInfo?.optJSONArray("internalTcpPorts") ?: return ports
        for (i in 0 until arr.length()) {
            val p = arr.optInt(i, 0)
            if (p in 1..65535) ports.add(p)
        }
        return ports
    }

    override suspend fun listListeners(): List<GuestTcpListener>? {
        if (hasCapability(GuestAgentProtocol.METHOD_NET_LISTENERS)) {
            val res = runCatching {
                agent.requestOk(GuestAgentProtocol.METHOD_NET_LISTENERS, JSONObject(), timeoutMs = 6_000)
            }.getOrNull() ?: return null
            val internal = internalPortsFromHello().toMutableSet()
            for (key in listOf("internalPorts", "relayPorts")) {
                val arr = res.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val p = arr.optInt(i, 0)
                    if (p in 1..65535) internal.add(p)
                }
            }
            return GuestTcpListenerParser.parseAgentResult(res).filter { it.port !in internal }
        }
        // 兼容 rootfs 1.3.1：旧 Guest Agent 无 net.listeners RPC，用 exec.run 只读读取 /proc/net
        return readProcListenersViaExec()
    }

    private suspend fun readProcListenersViaExec(): List<GuestTcpListener>? {
        val command = "echo __WMB_V4__; cat /proc/net/tcp 2>/dev/null; echo __WMB_V6__; cat /proc/net/tcp6 2>/dev/null"
        val res = runCatching {
            agent.requestOk(
                GuestAgentProtocol.METHOD_EXEC_RUN,
                JSONObject()
                    .put("argv", JSONArray().put("/bin/sh").put("-c").put(command))
                    .put("timeoutMs", 5_000),
                timeoutMs = 8_000,
            )
        }.getOrNull() ?: return null
        val stdout = res.optString("stdout")
        if (stdout.isBlank()) return null
        // 旧 rootfs 的 wmb-agent 状态页占用 0.0.0.0:8080，不属于用户服务
        return GuestTcpListenerParser.parseProcNet(stdout).filter { it.port !in setOf(8080, 18080) }
    }

    override suspend fun ensureRelay(servicePort: Int): Int? {
        if (!hasCapability(GuestAgentProtocol.METHOD_NET_RELAY)) return null
        val res = runCatching {
            agent.requestOk(
                GuestAgentProtocol.METHOD_NET_RELAY,
                JSONObject().put("port", servicePort),
                timeoutMs = 5_000,
            )
        }.getOrNull() ?: return null
        val listenPort = res.optInt("listenPort", 0)
        return listenPort.takeIf { it in 1..65535 }
    }

    override suspend fun stopRelay(servicePort: Int) {
        if (!hasCapability(GuestAgentProtocol.METHOD_NET_RELAY_STOP)) return
        runCatching {
            agent.requestOk(
                GuestAgentProtocol.METHOD_NET_RELAY_STOP,
                JSONObject().put("port", servicePort),
                timeoutMs = 4_000,
            )
        }
    }

    override suspend fun addHostForward(rule: PortRule): Result<Unit> = qmp.addHostForward(rule)

    override suspend fun removeHostForward(rule: PortRule): Result<Unit> = qmp.removeHostForward(rule)
}