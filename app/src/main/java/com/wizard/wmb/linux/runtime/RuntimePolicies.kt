package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 双活资源策略：总内存充足时保持原始 VM 配置；低内存时先降 VM 配置，
 * 仍不足时只限制重任务并发，proot 短命令始终允许执行。
 */
interface CoexistencePolicy {
    suspend fun adjustForCoexistence(requested: RuntimeConfig, snapshot: RuntimeMetrics): RuntimeConfig
    fun canRunHeavyTask(engine: RuntimeEngine, snapshot: RuntimeMetrics): Boolean
}

class DefaultCoexistencePolicy : CoexistencePolicy {
    override suspend fun adjustForCoexistence(requested: RuntimeConfig, snapshot: RuntimeMetrics): RuntimeConfig {
        val total = snapshot.totalMemoryBytes
        val tight = snapshot.lowMemory || (total != null && total in 1..LOW_MEMORY_THRESHOLD_BYTES)
        if (!tight) return requested
        val memory = requested.memoryMb.coerceAtMost(1024).coerceAtLeast(512)
        val vcpu = requested.vcpu.coerceAtMost(1).coerceAtLeast(1)
        return requested.copy(vcpu = vcpu, memoryMb = memory)
    }

    override fun canRunHeavyTask(engine: RuntimeEngine, snapshot: RuntimeMetrics): Boolean {
        if (engine == RuntimeEngine.PROOT_RS) return true
        val total = snapshot.totalMemoryBytes
        val tight = snapshot.lowMemory || (total != null && total in 1..CRITICAL_MEMORY_THRESHOLD_BYTES)
        if (!tight) return true
        return snapshot.runningHeavyTasks < 1
    }

    companion object {
        const val LOW_MEMORY_THRESHOLD_BYTES = 6L * 1024 * 1024 * 1024
        const val CRITICAL_MEMORY_THRESHOLD_BYTES = 4L * 1024 * 1024 * 1024
    }
}

/** 资源调度钩子：当前仅原样返回配置并记录指标，GPU/热调度在独立阶段接入。 */
interface PerformancePolicy {
    suspend fun beforeStart(requested: RuntimeConfig, metrics: RuntimeMetrics): RuntimeConfig
    suspend fun onStateChanged(state: RuntimeState, metrics: RuntimeMetrics)
}

class DefaultPerformancePolicy : PerformancePolicy {
    private val snapshot = MutableStateFlow<RuntimeMetrics?>(null)

    override suspend fun beforeStart(requested: RuntimeConfig, metrics: RuntimeMetrics): RuntimeConfig {
        snapshot.value = metrics
        return requested
    }

    override suspend fun onStateChanged(state: RuntimeState, metrics: RuntimeMetrics) {
        snapshot.value = metrics
    }

    fun lastMetrics(): RuntimeMetrics? = snapshot.value
}

interface ResourceController {
    suspend fun setBalloon(targetBytes: Long): Result<Unit>
    suspend fun pause(): Result<Unit>
    suspend fun resume(): Result<Unit>
}

/**
 * 每工作区协程友好的读写锁：写/独占互斥所有读与其他写；读之间可并发。
 * 锁不绑定线程，因此可以跨越 suspend 点安全持有。
 */
class AsyncWorkspaceLock {
    private val gate = Mutex()
    private val changed = MutableStateFlow(0L)
    private var readers = 0
    private var writer = false

    suspend fun <T> withRead(block: suspend () -> T): T {
        while (true) {
            val ok = gate.withLock {
                if (!writer) {
                    readers++
                    true
                } else {
                    false
                }
            }
            if (ok) break
            val version = changed.value
            changed.first { it != version }
        }
        try {
            return block()
        } finally {
            gate.withLock {
                readers--
                changed.value = changed.value + 1
            }
        }
    }

    suspend fun <T> withWrite(block: suspend () -> T): T {
        while (true) {
            val ok = gate.withLock {
                if (!writer && readers == 0) {
                    writer = true
                    true
                } else {
                    false
                }
            }
            if (ok) break
            val version = changed.value
            changed.first { it != version }
        }
        try {
            return block()
        } finally {
            gate.withLock {
                writer = false
                changed.value = changed.value + 1
            }
        }
    }
}

interface WorkspaceCoordinator {
    suspend fun <T> withWorkspaceLock(
        workspaceId: String,
        owner: RuntimeEngine,
        mode: WorkspaceLockMode,
        block: suspend () -> T,
    ): T

    fun ownerOf(kind: DataKind): DataOwner
    suspend fun requireOwner(kind: DataKind, engine: RuntimeEngine): Result<Unit>
}

class DefaultWorkspaceCoordinator : WorkspaceCoordinator {
    private val locks = ConcurrentHashMap<String, AsyncWorkspaceLock>()

    override suspend fun <T> withWorkspaceLock(
        workspaceId: String,
        owner: RuntimeEngine,
        mode: WorkspaceLockMode,
        block: suspend () -> T,
    ): T {
        val lock = locks.computeIfAbsent(workspaceId) { AsyncWorkspaceLock() }
        return when (mode) {
            WorkspaceLockMode.READ -> lock.withRead(block)
            WorkspaceLockMode.WRITE, WorkspaceLockMode.EXCLUSIVE -> lock.withWrite(block)
        }
    }

    override fun ownerOf(kind: DataKind): DataOwner = when (kind) {
        DataKind.MEMORY_DATABASE -> DataOwner.PROOT_RS
        DataKind.USER_PROJECT_SERVICE, DataKind.SYSTEM_PACKAGE_DB -> DataOwner.QEMU_VM
    }

    override suspend fun requireOwner(kind: DataKind, engine: RuntimeEngine): Result<Unit> {
        val expected = when (ownerOf(kind)) {
            DataOwner.PROOT_RS -> RuntimeEngine.PROOT_RS
            DataOwner.QEMU_VM -> RuntimeEngine.QEMU_VM
        }
        return if (expected == engine) {
            Result.success(Unit)
        } else {
            Result.failure(
                IllegalStateException(
                    "${kind.name} 归 ${expected.label} 独占，${engine.label} 不能读写或修改该状态数据",
                ),
            )
        }
    }
}

/** 宿主端口统一登记：先登记再绑定，避免 VM hostfwd、proot 临时监听与服务预览抢占同一端口。 */
interface PortRegistry {
    suspend fun reserve(
        engine: RuntimeEngine,
        ownerKind: PortOwnerKind,
        workspaceId: String,
        proto: String = "tcp",
        preferredPort: Int? = null,
        guestPort: Int? = null,
    ): Result<PortLease>

    suspend fun release(leaseId: String): Result<Unit>
    suspend fun list(): List<PortLease>
    suspend fun findByHostPort(hostPort: Int, proto: String = "tcp"): PortLease?
}

class DefaultPortRegistry : PortRegistry {
    private val mutex = Mutex()
    private val leases = mutableListOf<PortLease>()
    private var sequence = 0L

    override suspend fun reserve(
        engine: RuntimeEngine,
        ownerKind: PortOwnerKind,
        workspaceId: String,
        proto: String,
        preferredPort: Int?,
        guestPort: Int?,
    ): Result<PortLease> = withContext(Dispatchers.IO) {
        val normalizedProto = proto.lowercase()
        if (normalizedProto != "tcp" && normalizedProto != "udp") {
            return@withContext Result.failure(IllegalArgumentException("不支持的端口协议：$proto"))
        }
        mutex.withLock {
            var hostPort = preferredPort?.takeIf { isValidPort(it) && !isLeased(it, normalizedProto) && isFree(it, normalizedProto) }
            if (hostPort == null) {
                hostPort = pickEphemeral(normalizedProto)
            }
            if (hostPort == null) {
                return@withLock Result.failure(IllegalStateException("无法分配可用的宿主端口"))
            }
            val lease = PortLease(
                id = "port_" + (++sequence) + "_" + System.currentTimeMillis(),
                engine = engine,
                ownerKind = ownerKind,
                workspaceId = workspaceId,
                proto = normalizedProto,
                hostPort = hostPort,
                guestPort = guestPort,
            )
            leases.add(lease)
            Result.success(lease)
        }
    }

    override suspend fun release(leaseId: String): Result<Unit> = mutex.withLock {
        val removed = leases.removeAll { it.id == leaseId }
        if (removed) Result.success(Unit) else Result.failure(NoSuchElementException("端口租约不存在：$leaseId"))
    }

    override suspend fun list(): List<PortLease> = mutex.withLock { leases.toList() }

    override suspend fun findByHostPort(hostPort: Int, proto: String): PortLease? = mutex.withLock {
        leases.firstOrNull { it.hostPort == hostPort && it.proto.equals(proto, ignoreCase = true) }
    }

    private fun isLeased(port: Int, proto: String): Boolean =
        leases.any { it.hostPort == port && it.proto == proto }

    private fun isValidPort(port: Int): Boolean = port in 1024..65535

    private fun isFree(port: Int, proto: String): Boolean = runCatching {
        if (proto == "tcp") {
            java.net.ServerSocket().use {
                it.reuseAddress = false
                it.bind(java.net.InetSocketAddress("127.0.0.1", port))
            }
        } else {
            java.net.DatagramSocket(java.net.InetSocketAddress("127.0.0.1", port)).use { }
        }
        true
    }.getOrDefault(false)

    private fun pickEphemeral(proto: String): Int? = runCatching {
        if (proto == "tcp") {
            java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        } else {
            java.net.DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }
    }.getOrNull()
}