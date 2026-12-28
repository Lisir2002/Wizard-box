package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeToolRoutingTest {

    @Test
    fun parseEngineAcceptsAliasesAndFallsBackToAuto() {
        assertEquals(EnginePreference.AUTO, RuntimeToolRouting.parseEngine(""))
        assertEquals(EnginePreference.AUTO, RuntimeToolRouting.parseEngine("auto"))
        assertEquals(EnginePreference.PROOT_RS, RuntimeToolRouting.parseEngine("proot-rs"))
        assertEquals(EnginePreference.PROOT_RS, RuntimeToolRouting.parseEngine("极速模式"))
        assertEquals(EnginePreference.QEMU_VM, RuntimeToolRouting.parseEngine("qemu-vm"))
        assertEquals(EnginePreference.QEMU_VM, RuntimeToolRouting.parseEngine("VM"))
        assertEquals(EnginePreference.AUTO, RuntimeToolRouting.parseEngine("unknown"))
    }

    @Test
    fun shellRoutingKeepsShortCommandsOnProotAndMovesSystemMutationsToVm() {
        assertFalse(RuntimeToolRouting.shellRequiresVm("ls -la /root"))
        assertFalse(RuntimeToolRouting.shellRequiresVm("echo \"apk add is just text\""))
        assertTrue(RuntimeToolRouting.shellRequiresVm("apk add nginx"))
        assertTrue(RuntimeToolRouting.shellRequiresVm("apk --no-progress --wait 30 add curl"))
        assertTrue(RuntimeToolRouting.shellRequiresVm("echo hi; rc-service mariadb start"))
        assertTrue(RuntimeToolRouting.shellRequiresVm("/etc/init.d/nginx restart"))
    }

    @Test
    fun vmReadyServiceBinariesPreferVmSoFollowUpChecksSeeVmPackages() {
        assertTrue(RuntimeToolRouting.shellPrefersVmWhenReady("mariadb -uroot -e 'select 1'"))
        assertTrue(RuntimeToolRouting.shellPrefersVmWhenReady("command -v nginx"))
        assertTrue(RuntimeToolRouting.shellPrefersVmWhenReady("nginx -v"))
        assertFalse(RuntimeToolRouting.shellPrefersVmWhenReady("ls -la /root"))
        assertFalse(RuntimeToolRouting.shellPrefersVmWhenReady("cat /etc/os-release"))
    }

    @Test
    fun jobRoutingSendsDaemonsAndApkMutationsToVmButKeepsOrdinaryTasksOnProot() {
        assertTrue(RuntimeToolRouting.jobRequiresVm("mariadbd --user=mysql"))
        assertTrue(RuntimeToolRouting.jobRequiresVm("nginx -g 'daemon off;'"))
        assertTrue(RuntimeToolRouting.jobRequiresVm("apk add php83"))
        assertTrue(RuntimeToolRouting.jobRequiresVm("rc-service mariadb start"))
        assertFalse(RuntimeToolRouting.jobRequiresVm("npm run dev"))
        assertFalse(RuntimeToolRouting.jobRequiresVm("python3 -m http.server 8000"))
    }

    @Test
    fun apkRoutingProtectsReadOnlyQueriesAndRejectsProotMutations() {
        assertTrue(RuntimeToolRouting.apkRoute("search", EnginePreference.AUTO, qemuReady = false) is ApkRouteDecision.Proot)
        assertTrue(RuntimeToolRouting.apkRoute("list", EnginePreference.AUTO, qemuReady = true) is ApkRouteDecision.Vm)
        assertTrue(RuntimeToolRouting.apkRoute("install", EnginePreference.AUTO, qemuReady = false) is ApkRouteDecision.Vm)
        assertTrue(RuntimeToolRouting.apkRoute("service", EnginePreference.AUTO, qemuReady = false) is ApkRouteDecision.Vm)
        assertTrue(RuntimeToolRouting.apkRoute("check", EnginePreference.AUTO, qemuReady = false) is ApkRouteDecision.Vm)
        assertTrue(RuntimeToolRouting.apkRoute("check", EnginePreference.PROOT_RS, qemuReady = true) is ApkRouteDecision.Proot)
        assertTrue(RuntimeToolRouting.apkRoute("install", EnginePreference.PROOT_RS, qemuReady = true) is ApkRouteDecision.Rejected)
        assertTrue(RuntimeToolRouting.apkRoute("service", EnginePreference.PROOT_RS, qemuReady = true) is ApkRouteDecision.Rejected)
        assertTrue(RuntimeToolRouting.apkRoute("info", EnginePreference.PROOT_RS, qemuReady = true) is ApkRouteDecision.Proot)
        assertTrue(RuntimeToolRouting.apkRoute("info", EnginePreference.QEMU_VM, qemuReady = false) is ApkRouteDecision.Vm)
        assertTrue(RuntimeToolRouting.apkRoute("weird", EnginePreference.AUTO, qemuReady = true) is ApkRouteDecision.Proot)
    }

    @Test
    fun engineFooterCarriesIdAndLabel() {
        assertTrue(RuntimeEngine.QEMU_VM.engineFooter().contains("qemu-vm"))
        assertTrue(RuntimeEngine.QEMU_VM.engineFooter().contains("虚拟机模式"))
        assertTrue(RuntimeEngine.PROOT_RS.engineFooter().contains("proot-rs"))
    }
}

private class FakeExecSession(
    override val engine: RuntimeEngine,
    override val jobId: String?,
    events: List<ExecEvent>,
) : ExecSession {
    override val id: String = "fake-1"
    override val events: Flow<ExecEvent> = flowOf(*events.toTypedArray())
    var cancelled = false

    override suspend fun writeStdin(bytes: ByteArray) = Unit
    override suspend fun closeStdin() = Unit
    override suspend fun resize(cols: Int, rows: Int) = Unit
    override suspend fun signal(signal: String) = Unit
    override suspend fun awaitExit(): ExecExit = ExecExit(0)
    override suspend fun cancel() {
        cancelled = true
    }
}

class VmCommandRunnerTest {

    @Test
    fun collectsStdoutStderrInOrderAndExitCode() = runBlocking {
        val session = FakeExecSession(
            RuntimeEngine.QEMU_VM,
            "q-1",
            listOf(
                ExecEvent.Started("q-1", 42),
                ExecEvent.Stdout("hello ".toByteArray()),
                ExecEvent.Stderr("oops".toByteArray()),
                ExecEvent.Stdout("世界".toByteArray()),
                ExecEvent.Exited(3),
            ),
        )
        val result = collectQemuExec(session, timeoutMs = 2_000)
        assertEquals(3, result.exitCode)
        assertEquals("hello oops世界", result.output)
        assertEquals(null, result.failure)
        assertFalse(result.truncated)
    }

    @Test
    fun errorEventBecomesFailure() = runBlocking {
        val session = FakeExecSession(
            RuntimeEngine.QEMU_VM,
            "q-2",
            listOf(
                ExecEvent.Stdout("partial".toByteArray()),
                ExecEvent.Error("EXEC_FAILED", "guest agent disconnected"),
                ExecEvent.Exited(-1),
            ),
        )
        val result = collectQemuExec(session, timeoutMs = 2_000)
        assertEquals("guest agent disconnected", result.failure)
        assertEquals("partial", result.output)
    }

    @Test
    fun missingExitIsReportedAsFailure() = runBlocking {
        val session = FakeExecSession(
            RuntimeEngine.QEMU_VM,
            "q-3",
            listOf(ExecEvent.Stdout("cut".toByteArray())),
        )
        val result = collectQemuExec(session, timeoutMs = 2_000)
        assertTrue(result.failure?.contains("退出码") == true)
        assertEquals(-1, result.exitCode)
    }

    @Test
    fun outputOverByteLimitIsTruncatedWithoutCrashing() = runBlocking {
        val session = FakeExecSession(
            RuntimeEngine.QEMU_VM,
            "q-4",
            listOf(
                ExecEvent.Stdout(ByteArray(10_000) { 'a'.code.toByte() }),
                ExecEvent.Exited(0),
            ),
        )
        val result = collectQemuExec(session, timeoutMs = 2_000, outputCharLimit = 1_024)
        assertTrue(result.truncated)
        assertTrue(result.output.length <= 4_096)
        assertEquals(0, result.exitCode)
    }
}