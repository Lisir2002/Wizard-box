package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.runtime.PortForwardRequest
import com.wizard.wmb.linux.runtime.PortOwnerKind
import com.wizard.wmb.linux.runtime.PortRegistry
import com.wizard.wmb.linux.runtime.PortRule
import com.wizard.wmb.linux.runtime.PortRuleSource
import com.wizard.wmb.linux.runtime.RuntimeConfig
import com.wizard.wmb.linux.runtime.RuntimeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 宿主侧首选端口策略：
 * - 1024 及以上优先保持与服务同端口；
 * - 80/443 等特权端口 Android 应用无权绑定，按 +8000 规则映射（80→8080、443→8443），
 *   让“80 映射到本机 8080”成为稳定可预期的行为；若该端口仍被占用，由 PortRegistry 自动分配。
 */
object PortHostPortPolicy {
    fun preferredHostPort(servicePort: Int): Int? = when {
        servicePort in 1024..65535 -> servicePort
        servicePort in 1..1023 -> (servicePort + 8000).takeIf { it in 1024..65535 }
        else -> null
    }
}

/** 自动端口风险提示：这些数据库/管理端口被映射到手机回环后，手机上的其他 App 也能访问。 */
object PortRiskAdvisor {
    private val SENSITIVE_PORTS = setOf(
        22, 2375, 2376, 3306, 5432, 6379, 9200, 9300, 10250, 11211, 27017,
    )

    fun isSensitiveServicePort(servicePort: Int): Boolean = servicePort in SENSITIVE_PORTS

    fun warningFor(servicePort: Int): String? =
        if (isSensitiveServicePort(servicePort)) {
            "数据库/管理端口：自动映射后手机上的其他 App 也能连接，建议不用时移除映射"
        } else {
            null
        }
}

interface PortForwardManager {
    suspend fun list(): List<PortRule>
    suspend fun add(request: PortForwardRequest, runtimeConfig: RuntimeConfig): Result<PortRule>
    suspend fun remove(id: String): Result<Unit>

    /**
     * 启动恢复：AUTO 规则属于由 Guest 实际监听推导出的派生状态，不再从磁盘复活；
     * 只恢复 MANUAL 规则并释放遗留 AUTO 租约，避免旧端口在自动引擎清理前短暂转发。
     */
    suspend fun restoreAll(): Result<List<PortRule>>
    fun previewUrl(rule: PortRule): String

    /** 被用户手动移除、需要跨重启保持抑制的自动映射服务端口。 */
    suspend fun suppressedAutoPorts(): Set<Int> = emptySet()
    suspend fun setAutoPortSuppressed(servicePort: Int, suppressed: Boolean) {}
}

class PersistentPortForwardManager(
    private val rulesFile: File,
    private val registry: PortRegistry,
) : PortForwardManager {
    private val mutex = Mutex()
    private val sequence = AtomicLong(System.currentTimeMillis())
    private val suppressedFile = File(rulesFile.parentFile, "port-suppressed.json")

    override suspend fun list(): List<PortRule> = mutex.withLock { loadLocked() }

    override suspend fun add(request: PortForwardRequest, runtimeConfig: RuntimeConfig): Result<PortRule> =
        withContext(Dispatchers.IO) {
            val guestPort = request.guestPort
            if (guestPort !in 1..65535) return@withContext Result.failure(IllegalArgumentException("guest 端口无效：$guestPort"))
            val servicePort = (request.servicePort ?: guestPort).also {
                if (it !in 1..65535) return@withContext Result.failure(IllegalArgumentException("service 端口无效：$it"))
            }
            val proto = request.proto.lowercase()
            if (proto != "tcp" && proto != "udp") return@withContext Result.failure(IllegalArgumentException("不支持的协议：$proto"))
            val source = request.source
            mutex.withLock {
                val existing = loadLocked().firstOrNull { rule ->
                    if (!rule.enabled || rule.proto != proto || rule.workspaceId != request.workspaceId) return@firstOrNull false
                    if (source == PortRuleSource.AUTO) {
                        rule.source == PortRuleSource.AUTO && rule.servicePort == servicePort && rule.guestPort == guestPort
                    } else {
                        rule.guestPort == guestPort || rule.servicePort == guestPort
                    }
                }
                if (existing != null) return@withLock Result.success(existing)
                val lease = registry.reserve(
                    engine = RuntimeEngine.QEMU_VM,
                    ownerKind = PortOwnerKind.QEMU_HOSTFWD,
                    workspaceId = request.workspaceId,
                    proto = proto,
                    preferredPort = request.preferredHostPort ?: PortHostPortPolicy.preferredHostPort(servicePort),
                    guestPort = guestPort,
                ).getOrElse { return@withLock Result.failure(it) }
                val rule = PortRule(
                    id = "pf_" + sequence.incrementAndGet(),
                    engine = RuntimeEngine.QEMU_VM,
                    proto = proto,
                    hostAddr = "127.0.0.1",
                    hostPort = lease.hostPort,
                    guestPort = guestPort,
                    workspaceId = request.workspaceId,
                    enabled = true,
                    source = source,
                    servicePort = servicePort,
                )
                val rules = loadLocked() + rule
                saveLocked(rules)
                Result.success(rule)
            }
        }

    override suspend fun remove(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val rules = loadLocked()
            val rule = rules.firstOrNull { it.id == id }
                ?: return@withLock Result.failure(NoSuchElementException("端口规则不存在：$id"))
            registry.findByHostPort(rule.hostPort, rule.proto)?.let { registry.release(it.id) }
            saveLocked(rules.filterNot { it.id == id })
            Result.success(Unit)
        }
    }

    override suspend fun restoreAll(): Result<List<PortRule>> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val persisted = loadLocked()
                val restored = mutableListOf<PortRule>()
                for (rule in persisted) {
                    if (rule.source == PortRuleSource.AUTO) {
                        // AUTO 是派生状态：释放旧租约、不写回磁盘，由自动发现引擎按实际监听重建。
                        registry.findByHostPort(rule.hostPort, rule.proto)?.let { lease ->
                            if (lease.ownerKind == PortOwnerKind.QEMU_HOSTFWD) {
                                runCatching { registry.release(lease.id) }
                            }
                        }
                        continue
                    }
                    if (!rule.enabled) {
                        restored += rule
                        continue
                    }
                    // 如果宿主端口已被本轮新租约或外部占用，reserve 会分配新的临时端口并更新规则
                    val existingLease = registry.findByHostPort(rule.hostPort, rule.proto)
                    val lease = if (existingLease != null && existingLease.guestPort == rule.guestPort &&
                        existingLease.ownerKind == PortOwnerKind.QEMU_HOSTFWD
                    ) {
                        existingLease
                    } else {
                        registry.reserve(
                            engine = RuntimeEngine.QEMU_VM,
                            ownerKind = PortOwnerKind.QEMU_HOSTFWD,
                            workspaceId = rule.workspaceId,
                            proto = rule.proto,
                            preferredPort = rule.hostPort,
                            guestPort = rule.guestPort,
                        ).getOrThrow()
                    }
                    restored += rule.copy(hostPort = lease.hostPort)
                }
                saveLocked(restored)
                restored
            }
        }
    }

    override suspend fun suppressedAutoPorts(): Set<Int> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                if (!suppressedFile.isFile) return@runCatching emptySet()
                val array = JSONArray(suppressedFile.readText())
                buildSet {
                    for (i in 0 until array.length()) {
                        val port = array.optInt(i, 0)
                        if (port in 1..65535) add(port)
                    }
                }
            }.getOrDefault(emptySet())
        }
    }

    override suspend fun setAutoPortSuppressed(servicePort: Int, suppressed: Boolean) {
        if (servicePort !in 1..65535) return
        withContext(Dispatchers.IO) {
            mutex.withLock {
            val ports = runCatching {
                if (!suppressedFile.isFile) emptySet()
                else {
                    val array = JSONArray(suppressedFile.readText())
                    buildSet {
                        for (i in 0 until array.length()) {
                            val p = array.optInt(i, 0)
                            if (p in 1..65535) add(p)
                        }
                    }
                }
            }.getOrDefault(emptySet()).toMutableSet()
            if (suppressed) ports.add(servicePort) else ports.remove(servicePort)
                runCatching {
                    suppressedFile.parentFile?.mkdirs()
                    suppressedFile.writeText(JSONArray(ports.sorted()).toString())
                }
            }
        }
    }

    override fun previewUrl(rule: PortRule): String =
        "http://${rule.hostAddr}:${rule.hostPort}"

    private fun loadLocked(): List<PortRule> = runCatching {
        if (!rulesFile.isFile) return@runCatching emptyList()
        val array = JSONArray(rulesFile.readText())
        buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val hostPort = obj.optInt("hostPort", 0)
                val guestPort = obj.optInt("guestPort", 0)
                if (hostPort <= 0 || guestPort <= 0) continue
                val id = obj.optString("id").ifBlank { "pf_" + sequence.incrementAndGet() }
                add(
                    PortRule(
                        id = id,
                        engine = RuntimeEngine.QEMU_VM,
                        proto = obj.optString("proto", "tcp"),
                        hostAddr = obj.optString("hostAddr", "127.0.0.1"),
                        hostPort = hostPort,
                        guestPort = guestPort,
                        workspaceId = obj.optString("workspaceId", "default"),
                        enabled = obj.optBoolean("enabled", true),
                        source = if (obj.optString("source", "manual").equals("auto", ignoreCase = true)) {
                            PortRuleSource.AUTO
                        } else {
                            PortRuleSource.MANUAL
                        },
                        servicePort = obj.optInt("servicePort", guestPort).takeIf { it in 1..65535 } ?: guestPort,
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun saveLocked(rules: List<PortRule>) {
        rulesFile.parentFile?.mkdirs()
        val array = JSONArray()
        rules.forEach { rule ->
            array.put(
                JSONObject()
                    .put("id", rule.id)
                    .put("engine", rule.engine.id)
                    .put("proto", rule.proto)
                    .put("hostAddr", rule.hostAddr)
                    .put("hostPort", rule.hostPort)
                    .put("guestPort", rule.guestPort)
                    .put("workspaceId", rule.workspaceId)
                    .put("enabled", rule.enabled)
                    .put("source", if (rule.source == PortRuleSource.AUTO) "auto" else "manual")
                    .put("servicePort", rule.servicePort),
            )
        }
        rulesFile.writeText(array.toString(2))
    }
}