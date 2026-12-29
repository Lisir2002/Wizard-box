package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.WorkspaceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceIsolationTest {

    @Test
    fun `工作区导出源区分默认工作区与独立工作区`() {
        assertEquals("/mnt/host/workspace", WorkspaceIsolation.exportSource("default"))
        assertEquals("/mnt/host/workspace", WorkspaceIsolation.exportSource(""))
        assertEquals("/mnt/host/workspaces/proj-1", WorkspaceIsolation.exportSource("proj-1"))
        assertEquals("/mnt/host/workspaces/" + WorkspaceStore.safeId("../../etc/passwd"), WorkspaceIsolation.exportSource("../../etc/passwd"))
    }

    @Test
    fun `相对 cwd 落到当前工作区 root 而绝对路径保持原样`() {
        assertEquals("/root", WorkspaceIsolation.resolveTargetCwd(null))
        assertEquals("/root", WorkspaceIsolation.resolveTargetCwd("  "))
        assertEquals("/root/site", WorkspaceIsolation.resolveTargetCwd("site"))
        assertEquals("/root/site/a.php", WorkspaceIsolation.resolveTargetCwd("./site/a.php"))
        assertEquals("/tmp", WorkspaceIsolation.resolveTargetCwd("/tmp"))
        assertEquals("/root", WorkspaceIsolation.resolveTargetCwd("/root"))
    }

    @Test
    fun `wrap 生成独立 mount namespace 包装且原样保留命令参数`() {
        val command = listOf("sh", "-c", "echo hi; pwd")
        val wrapped = WorkspaceIsolation.wrap(command, "/mnt/host/workspaces/proj-1", "site")
        assertEquals("/usr/bin/unshare", wrapped[0])
        assertTrue(wrapped.containsAll(listOf("--mount", "--propagation", "private", "/bin/bash", "-c")))
        val idx = wrapped.indexOf("wmb-workspace")
        assertTrue(idx > 0)
        assertEquals("/mnt/host/workspaces/proj-1", wrapped[idx + 1])
        assertEquals("/root/site", wrapped[idx + 2])
        assertEquals(command, wrapped.drop(idx + 3))
        assertTrue(WorkspaceIsolation.WRAPPER_SCRIPT.contains("unmount") || WorkspaceIsolation.WRAPPER_SCRIPT.contains("umount -l /mnt/host"))
        assertTrue(WorkspaceIsolation.WRAPPER_SCRIPT.contains("mount -t tmpfs"))
        assertTrue(WorkspaceIsolation.WRAPPER_SCRIPT.contains("shift 2"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wrap 拒绝非法导出源路径`() {
        WorkspaceIsolation.wrap(listOf("true"), "/mnt/host/../etc", null)
    }
}
