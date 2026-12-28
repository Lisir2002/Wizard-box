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
    fun `default routing sends every task class to qemu`() = runBlocking {
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val router = DefaultRuntimeRouter(mapOf(qemu.engine to qemu))
        for (task in TaskClass.entries) {
            val decision = router.resolve(RouteRequest(task)).getOrThrow()
            assertEquals(RuntimeEngine.QEMU_VM, decision.engine)
            assertEquals(RuntimeEngine.QEMU_VM, DefaultRuntimeRouter.defaultEngineFor(task))
        }
    }

    @Test
    fun `explicit qemu and auto both resolve to qemu`() = runBlocking {
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val router = DefaultRuntimeRouter(mapOf(qemu.engine to qemu))
        for (pref in listOf(EnginePreference.AUTO, EnginePreference.QEMU_VM)) {
            val result = router.resolve(RouteRequest(TaskClass.SERVICE, engine = pref))
            assertTrue(result.isSuccess)
            assertEquals(RuntimeEngine.QEMU_VM, result.getOrThrow().engine)
        }
        assertTrue(router.resolve(RouteRequest(TaskClass.SERVICE, engine = EnginePreference.AUTO)).getOrThrow().autoStart.not())
    }

    @Test
    fun `resolve reports autoStart only when runtime is not ready`() = runBlocking {
        val stoppedRuntime = FakeRuntime(RuntimeEngine.QEMU_VM, stopped())
        val router = DefaultRuntimeRouter(mapOf(stoppedRuntime.engine to stoppedRuntime))
        val decision = router.resolve(RouteRequest(TaskClass.FAST_COMMAND)).getOrThrow()
        assertTrue(decision.autoStart)
        val noAuto = router.resolve(RouteRequest(TaskClass.FAST_COMMAND, allowAutoStart = false))
        assertTrue(noAuto.isFailure)

        val notInstalledRuntime = FakeRuntime(RuntimeEngine.QEMU_VM, RuntimeState.NotInstalled)
        val notInstalledRouter = DefaultRuntimeRouter(mapOf(notInstalledRuntime.engine to notInstalledRuntime))
        assertTrue(notInstalledRouter.resolve(RouteRequest(TaskClass.SERVICE)).isFailure)
    }

    @Test
    fun `run starts stopped runtime once and passes the single runtime to block`() = runBlocking {
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, stopped())
        val router = DefaultRuntimeRouter(mapOf(qemu.engine to qemu))
        val routed = router.run(RouteRequest(TaskClass.FAST_COMMAND)) { runtime ->
            assertEquals(RuntimeEngine.QEMU_VM, runtime.engine)
            "done"
        }.getOrThrow()
        assertEquals(1, qemu.startCount)
        assertEquals("done", routed.value)
        assertEquals(RuntimeEngine.QEMU_VM, routed.engine)
        router.run(RouteRequest(TaskClass.FAST_COMMAND)) { it.state.value }.getOrThrow()
        assertEquals(1, qemu.startCount)
    }

    @Test
    fun `manager keeps single qemu engine state and restarts only after stop`() = runBlocking {
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val manager = RuntimeManager(
            runtimes = mapOf(qemu.engine to qemu),
            router = DefaultRuntimeRouter(mapOf(qemu.engine to qemu)),
        )
        assertTrue(manager.engineStates.value[RuntimeEngine.QEMU_VM] is RuntimeState.Ready)
        val ensured = manager.ensureReady(RuntimeEngine.QEMU_VM).getOrThrow()
        assertEquals(RuntimeEngine.QEMU_VM, ensured.engine)
        assertEquals(0, qemu.startCount)
        manager.stop(RuntimeEngine.QEMU_VM).getOrThrow()
        manager.publishState(RuntimeEngine.QEMU_VM, qemu.state.value)
        assertTrue(manager.engineStates.value[RuntimeEngine.QEMU_VM] is RuntimeState.Stopped)
        val restarted = manager.ensureReady(RuntimeEngine.QEMU_VM).getOrThrow()
        assertEquals(RuntimeEngine.QEMU_VM, restarted.engine)
        assertEquals(1, qemu.startCount)
    }

    @Test
    fun `manager exec always routes to qemu`() = runBlocking {
        val qemu = FakeRuntime(RuntimeEngine.QEMU_VM, ready())
        val manager = RuntimeManager(
            runtimes = mapOf(qemu.engine to qemu),
            router = DefaultRuntimeRouter(mapOf(qemu.engine to qemu)),
        )
        assertTrue(manager.exec(ExecRequest(command = listOf("true"))).isFailure)
        assertEquals(EnginePreference.QEMU_VM, qemu.executed?.engine)
        qemu.executed = null
        assertTrue(manager.exec(ExecRequest(command = listOf("true"), engine = EnginePreference.QEMU_VM)).isFailure)
        assertEquals(EnginePreference.QEMU_VM, qemu.executed?.engine)
    }
}
