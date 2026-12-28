package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

private class FakeRuntime(
    override val engine: RuntimeEngine,
    initial: RuntimeState,
) : LinuxRuntime {
    val mutableState = MutableStateFlow(initial)
    override val state: StateFlow<RuntimeState> = mutableState
    var startCount = 0
    var stopCount = 0
    var failStart: Throwable? = null
    var executed: ExecRequest? = null

    override suspend fun start(): Result<Unit> {
        startCount++
        failStart?.let { return Result.failure(it) }
        mutableState.value = RuntimeState.Ready(System.currentTimeMillis(), "test-image", WorkspaceShareMode.LOCAL)
        return Result.success(Unit)
    }

    override suspend fun stop(graceful: Boolean): Result<Unit> {
        stopCount++
        mutableState.value = RuntimeState.Stopped(System.currentTimeMillis())
        return Result.success(Unit)
    }

    override suspend fun exec(request: ExecRequest): Result<ExecSession> {
        executed = request
        return Result.failure(UnsupportedOperationException("fake"))
    }

    override suspend fun openPty(request: PtyRequest): Result<PtySession> = Result.failure(UnsupportedOperationException())
    override suspend fun listJobs(): List<JobInfo> = emptyList()
    override suspend fun attachJob(jobId: String): Result<ExecSession> = Result.failure(UnsupportedOperationException())
    override suspend fun signalJob(jobId: String, signal: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    override suspend fun inspect(): RuntimeInspection = error("unused")
    override suspend fun listServices(): List<ServiceInfo> = emptyList()
    override suspend fun serviceAction(name: String, action: ServiceAction): Result<ServiceInfo> = Result.failure(UnsupportedOperationException())
    override suspend fun listPorts(): List<PortRule> = emptyList()
    override suspend fun addPortForward(request: PortForwardRequest): Result<PortRule> = Result.failure(UnsupportedOperationException())
    override suspend fun removePortForward(id: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    override suspend fun probePackage(name: String): PackageProbeResult = error("unused")
    override suspend fun probeProcess(pattern: String): List<ProcessInfo> = emptyList()
    override suspend fun probeListening(port: Int, proto: String): Boolean = false
    override suspend fun stat(path: String): FileStat? = null
    override suspend fun list(path: String): List<FileStat> = emptyList()
    override suspend fun readBytes(path: String, offset: Long, limit: Int): Result<ByteArray> = Result.failure(UnsupportedOperationException())
    override suspend fun writeBytes(path: String, bytes: ByteArray, append: Boolean): Result<Unit> = Result.failure(UnsupportedOperationException())
    override suspend fun logs(tail: Int): List<RuntimeLogEntry> = emptyList()
    override suspend fun exportDiagnostics(): Result<File> = Result.failure(UnsupportedOperationException())
}

class RuntimeManagerTest {

    private fun stopped() = RuntimeState.Stopped(0L)
    private fun ready() = RuntimeState.Ready(1L, "v", WorkspaceShareMode.LOCAL)

    @Test
    fun `default routing sends fast tasks to proot and full linux tasks to qemu`() {
        val proot = FakeRuntime(RuntimeEngine.PROOT_RS, ready())
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val router = DefaultRuntimeRouter(mapOf(proot.engine to proot, qemu.engine to qemu))
        runBlocking {
            assertEquals(RuntimeEngine.PROOT_RS, router.resolve(RouteRequest(TaskClass.FAST_COMMAND)).getOrThrow().engine)
            assertEquals(RuntimeEngine.PROOT_RS, router.resolve(RouteRequest(TaskClass.CPU_BOUND_CLI)).getOrThrow().engine)
            assertEquals(RuntimeEngine.QEMU_VM, router.resolve(RouteRequest(TaskClass.LONG_JOB)).getOrThrow().engine)
            assertEquals(RuntimeEngine.QEMU_VM, router.resolve(RouteRequest(TaskClass.SERVICE)).getOrThrow().engine)
            assertEquals(RuntimeEngine.QEMU_VM, router.resolve(RouteRequest(TaskClass.FULL_LINUX)).getOrThrow().engine)
            assertEquals(RuntimeEngine.QEMU_VM, router.resolve(RouteRequest(TaskClass.PACKAGE_INSTALL)).getOrThrow().engine)
            assertEquals(RuntimeEngine.PROOT_RS, router.resolve(RouteRequest(TaskClass.EXPLICIT)).getOrThrow().engine)
        }
    }

    @Test
    fun `explicit proot is rejected for service and package install tasks`() {
        val proot = FakeRuntime(RuntimeEngine.PROOT_RS, ready())
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val router = DefaultRuntimeRouter(mapOf(proot.engine to proot, qemu.engine to qemu))
        runBlocking {
            for (task in listOf(TaskClass.SERVICE, TaskClass.PACKAGE_INSTALL)) {
                val result = router.resolve(RouteRequest(task, engine = EnginePreference.PROOT_RS))
                assertTrue(result.isFailure)
                assertTrue(result.exceptionOrNull()!!.message!!.contains("只能由虚拟机模式执行"))
            }
            assertEquals(
                RuntimeEngine.QEMU_VM,
                router.resolve(RouteRequest(TaskClass.FAST_COMMAND, engine = EnginePreference.QEMU_VM)).getOrThrow().engine,
            )
        }
    }

    @Test
    fun `resolve reports autoStart only when runtime is not ready`() {
        val proot = FakeRuntime(RuntimeEngine.PROOT_RS, stopped())
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, RuntimeState.NotInstalled)
        val router = DefaultRuntimeRouter(mapOf(proot.engine to proot, qemu.engine to qemu))
        runBlocking {
            val decision = router.resolve(RouteRequest(TaskClass.FAST_COMMAND)).getOrThrow()
            assertTrue(decision.autoStart)
            val noAuto = router.resolve(RouteRequest(TaskClass.FAST_COMMAND, allowAutoStart = false))
            assertTrue(noAuto.isFailure)
            val notInstalled = router.resolve(RouteRequest(TaskClass.SERVICE))
            assertTrue(notInstalled.isFailure)
        }
    }

    @Test
    fun `run starts stopped runtime once and passes the routed runtime to block`() = runBlocking {
        val proot = FakeRuntime(RuntimeEngine.PROOT_RS, stopped())
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val router = DefaultRuntimeRouter(mapOf(proot.engine to proot, qemu.engine to qemu))
        val routed = router.run(RouteRequest(TaskClass.FAST_COMMAND)) { runtime ->
            assertEquals(RuntimeEngine.PROOT_RS, runtime.engine)
            "done"
        }.getOrThrow()
        assertEquals(1, proot.startCount)
        assertEquals(0, qemu.startCount)
        assertEquals("done", routed.value)
        assertEquals(RuntimeEngine.PROOT_RS, routed.engine)
        // 已就绪后再次路由不重复启动
        router.run(RouteRequest(TaskClass.FAST_COMMAND)) { it.state.value }.getOrThrow()
        assertEquals(1, proot.startCount)
    }

    @Test
    fun `both engines stay alive and independent when one stops`() = runBlocking {
        val proot = FakeRuntime(RuntimeEngine.PROOT_RS, ready())
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val manager = RuntimeManager(
            runtimes = mapOf(proot.engine to proot, qemu.engine to qemu),
            router = DefaultRuntimeRouter(mapOf(proot.engine to proot, qemu.engine to qemu)),
        )
        manager.start(RuntimeEngine.QEMU_VM).getOrThrow()
        manager.stop(RuntimeEngine.PROOT_RS).getOrThrow()
        manager.publishState(RuntimeEngine.PROOT_RS, proot.state.value)
        manager.publishState(RuntimeEngine.QEMU_VM, qemu.state.value)
        assertTrue(proot.state.value is RuntimeState.Stopped)
        assertTrue(qemu.state.value is RuntimeState.Ready)
        assertTrue(manager.engineStates.value[RuntimeEngine.QEMU_VM] is RuntimeState.Ready)
        assertTrue(manager.engineStates.value[RuntimeEngine.PROOT_RS] is RuntimeState.Stopped)
        // 极速模式停止时，qemu 路由仍可执行
        val ensured = manager.ensureReady(RuntimeEngine.QEMU_VM).getOrThrow()
        assertEquals(RuntimeEngine.QEMU_VM, ensured.engine)
        assertFalse(qemu.startCount > 1)
    }

    @Test
    fun `manager exec uses task class FAST_COMMAND and explicit engine override`() = runBlocking {
        val proot = FakeRuntime(RuntimeEngine.PROOT_RS, ready())
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val manager = RuntimeManager(
            runtimes = mapOf(proot.engine to proot, qemu.engine to qemu),
            router = DefaultRuntimeRouter(mapOf(proot.engine to proot, qemu.engine to qemu)),
        )
        assertTrue(manager.exec(ExecRequest(command = listOf("true"))).isFailure)
        assertEquals(EnginePreference.PROOT_RS, proot.executed?.engine)
        assertTrue(manager.exec(ExecRequest(command = listOf("true"), engine = EnginePreference.QEMU_VM)).isFailure)
        assertEquals(EnginePreference.QEMU_VM, qemu.executed?.engine)
    }
}