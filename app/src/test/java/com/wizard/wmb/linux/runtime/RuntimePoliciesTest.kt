package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimePoliciesTest {

    @Test
    fun `coexistence keeps requested config on roomy host`() = runBlocking {
        val requested = RuntimeConfig(vcpu = 4, memoryMb = 3072, workspaceMode = WorkspaceShareMode.LOCAL)
        val effective = DefaultCoexistencePolicy().adjustForCoexistence(
            requested,
            RuntimeMetrics(totalMemoryBytes = 12L * 1024 * 1024 * 1024),
        )
        assertEquals(requested, effective)
    }

    @Test
    fun `coexistence lowers vm to 1 vcpu 1024mb on low memory host`() = runBlocking {
        val requested = RuntimeConfig(vcpu = 4, memoryMb = 3072, workspaceMode = WorkspaceShareMode.LOCAL)
        val policy = DefaultCoexistencePolicy()
        val effective = policy.adjustForCoexistence(requested, RuntimeMetrics(lowMemory = true))
        assertEquals(1, effective.vcpu)
        assertEquals(1024, effective.memoryMb)
        val total5g = policy.adjustForCoexistence(
            RuntimeConfig(vcpu = 2, memoryMb = 2048),
            RuntimeMetrics(totalMemoryBytes = 5L * 1024 * 1024 * 1024),
        )
        assertEquals(1, total5g.vcpu)
        assertEquals(1024, total5g.memoryMb)
        assertTrue(policy.canRunHeavyTask(RuntimeEngine.PROOT_RS, RuntimeMetrics(lowMemory = true, runningHeavyTasks = 9)))
        assertTrue(policy.canRunHeavyTask(RuntimeEngine.QEMU_VM, RuntimeMetrics(lowMemory = true, runningHeavyTasks = 0)))
        assertFalse(policy.canRunHeavyTask(RuntimeEngine.QEMU_VM, RuntimeMetrics(lowMemory = true, runningHeavyTasks = 1)))
        assertTrue(policy.canRunHeavyTask(RuntimeEngine.QEMU_VM, RuntimeMetrics(lowMemory = false, runningHeavyTasks = 5)))
    }

    @Test
    fun `workspace coordinator assigns exclusive ownership by data kind`() = runBlocking {
        val coordinator = DefaultWorkspaceCoordinator()
        assertEquals(DataOwner.PROOT_RS, coordinator.ownerOf(DataKind.MEMORY_DATABASE))
        assertEquals(DataOwner.QEMU_VM, coordinator.ownerOf(DataKind.USER_PROJECT_SERVICE))
        assertEquals(DataOwner.QEMU_VM, coordinator.ownerOf(DataKind.SYSTEM_PACKAGE_DB))
        assertTrue(coordinator.requireOwner(DataKind.MEMORY_DATABASE, RuntimeEngine.PROOT_RS).isSuccess)
        assertTrue(coordinator.requireOwner(DataKind.MEMORY_DATABASE, RuntimeEngine.QEMU_VM).isFailure)
        assertTrue(coordinator.requireOwner(DataKind.SYSTEM_PACKAGE_DB, RuntimeEngine.QEMU_VM).isSuccess)
        assertTrue(coordinator.requireOwner(DataKind.USER_PROJECT_SERVICE, RuntimeEngine.PROOT_RS).isFailure)
    }

    @Test
    fun `async workspace lock allows concurrent readers and excludes writers`() = runBlocking {
        val lock = AsyncWorkspaceLock()
        val readerEntered = java.util.concurrent.CountDownLatch(1)
        val releaseReader = java.util.concurrent.CountDownLatch(1)
        val writerAcquired = java.util.concurrent.CountDownLatch(1)
        val reader = async(Dispatchers.IO) {
            lock.withRead {
                readerEntered.countDown()
                releaseReader.await()
                "read"
            }
        }
        assertTrue(readerEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val secondReader = async(Dispatchers.IO) { lock.withRead { "read2" } }
        assertEquals("read2", secondReader.await())
        val writer = async(Dispatchers.IO) {
            lock.withWrite {
                writerAcquired.countDown()
                "write"
            }
        }
        Thread.sleep(120)
        assertFalse("writer must wait while reader holds lock", writerAcquired.count == 0L)
        releaseReader.countDown()
        assertEquals("read", reader.await())
        assertEquals("write", writer.await())
        assertTrue(writerAcquired.await(2, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `port registry reserves free port once and releases it`() = runBlocking {
        val registry = DefaultPortRegistry()
        val first = registry.reserve(
            engine = RuntimeEngine.QEMU_VM,
            ownerKind = PortOwnerKind.QEMU_HOSTFWD,
            workspaceId = "default",
            proto = "tcp",
            guestPort = 8080,
        ).getOrThrow()
        assertTrue(first.hostPort in 1024..65535)
        assertNotNull(registry.findByHostPort(first.hostPort, "tcp"))
        val second = registry.reserve(
            engine = RuntimeEngine.PROOT_RS,
            ownerKind = PortOwnerKind.PROOT_TEMP_LISTENER,
            workspaceId = "default",
            proto = "tcp",
        ).getOrThrow()
        assertTrue(second.hostPort != first.hostPort)
        assertEquals(2, registry.list().size)
        assertTrue(registry.release(first.id).isSuccess)
        assertEquals(1, registry.list().size)
        assertTrue(registry.release(first.id).isFailure)
        val invalid = registry.reserve(
            engine = RuntimeEngine.PROOT_RS,
            ownerKind = PortOwnerKind.PROOT_TEMP_LISTENER,
            workspaceId = "default",
            proto = "sctp",
        )
        assertTrue(invalid.isFailure)
    }
}