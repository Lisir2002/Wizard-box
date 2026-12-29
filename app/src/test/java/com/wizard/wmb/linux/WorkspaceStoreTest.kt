package com.wizard.wmb.linux

import com.wizard.wmb.linux.qemu.AndroidWorkspaceShareManager
import com.wizard.wmb.linux.qemu.ShareAccess
import com.wizard.wmb.linux.runtime.RuntimeEngine
import com.wizard.wmb.linux.runtime.WorkspaceShareMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WorkspaceStoreTest {

    private fun tempFilesDir(): File =
        File(System.getProperty("java.io.tmpdir"), "wizard-files-${System.nanoTime()}").apply { mkdirs() }

    @Test
    fun `统一工作区只使用应用私有目录并由 QEMU 通过 9p 挂载`() {
        val files = tempFilesDir()
        try {
            val store = WorkspaceStore(files)
            assertTrue(store.prepare())
            val manager = AndroidWorkspaceShareManager(store)

            val root = File(files, "linux/workspace-root")
            assertEquals(root, manager.sharedRoot())
            assertEquals(File(root, "workspace"), store.defaultDir)
            assertEquals(File(root, "workspace"), manager.workspaceDir(WorkspaceShareMode.LOCAL, "default", RuntimeEngine.QEMU_VM))
            assertEquals(File(root, "workspace"), manager.workspaceDir(WorkspaceShareMode.SHARED, "default", RuntimeEngine.QEMU_VM))
            assertEquals(root, manager.engineShareRoot(WorkspaceShareMode.LOCAL, RuntimeEngine.QEMU_VM))
            assertEquals(root, manager.engineShareRoot(WorkspaceShareMode.SHARED, RuntimeEngine.QEMU_VM))

            val project = File(root, "workspaces/proj-1")
            assertTrue(store.prepare("proj-1"))
            assertTrue(project.isDirectory)
            assertEquals(project, manager.workspaceDir(WorkspaceShareMode.LOCAL, "proj-1", RuntimeEngine.QEMU_VM))
            assertEquals(File(files, "linux/tmp/proj-1"), store.tmpDir("proj-1"))
            assertEquals("/root", manager.guestCwd(WorkspaceShareMode.LOCAL, RuntimeEngine.QEMU_VM, "default"))
            assertEquals("/root", manager.guestCwd(WorkspaceShareMode.SHARED, RuntimeEngine.QEMU_VM, "proj-1"))
            assertEquals("/root", manager.workspaceGuestPath(WorkspaceShareMode.LOCAL, "proj-1"))
            assertEquals("/mnt/host/workspace", manager.workspaceExportSource("default"))
            assertEquals("/mnt/host/workspaces/proj-1", manager.workspaceExportSource("proj-1"))
            assertTrue(manager.describe(WorkspaceShareMode.LOCAL).contains("应用私有工作区"))
            assertTrue(manager.describe(WorkspaceShareMode.LOCAL).contains("9p"))
            assertEquals(ShareAccess.Available, runBlocking { manager.checkAccess(WorkspaceShareMode.SHARED) })
            assertTrue(runBlocking { manager.prepare(WorkspaceShareMode.SHARED) }.isSuccess)

            store.deleteWorkspace("proj-1")
            assertFalse(project.exists())
            assertFalse(File(files, "linux/tmp/proj-1").exists())
            assertTrue(store.defaultDir.isDirectory)
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun 不安全的工作区编号会收敛到稳定目录名() {
        assertTrue(WorkspaceStore.safeId("../../etc/passwd").matches(Regex("[A-Za-z0-9_-]{1,64}")))
        assertEquals("workspace", WorkspaceStore.safeId("###"))
        assertEquals("proj-1", WorkspaceStore.safeId("proj-1"))
        assertEquals("ab", WorkspaceStore.safeId("../a/b"))
        assertEquals(WorkspaceStore.safeId("中文项目"), WorkspaceStore.safeId("中文项目"))
    }
}
