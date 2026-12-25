package com.wizard.wmb.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WorkspaceRuntimeDirsTest {

    @Test
    fun 旧工作区隐藏目录迁移到wizard() {
        val base = File(System.getProperty("java.io.tmpdir"), "wizard-workspace-${System.nanoTime()}").apply { mkdirs() }
        try {
            File(base, ".riolu/chats/c1").apply { mkdirs() }
            File(base, ".riolu/AGENTS.md").writeText("旧规则")
            File(base, ".riolu-checkpoints/cp-1/workspace.tar.gz").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3))
            }

            assertTrue(WorkspaceRuntimeDirs.migrate(base))
            assertFalse(File(base, ".riolu").exists())
            assertFalse(File(base, ".riolu-checkpoints").exists())
            assertEquals("旧规则", File(base, ".wizard/AGENTS.md").readText())
            assertTrue(File(base, ".wizard/chats/c1").isDirectory)
            assertTrue(File(base, ".wizard-checkpoints/cp-1/workspace.tar.gz").isFile)

            // 目标存在时不覆盖
            File(base, ".riolu").apply { mkdirs() }
            File(base, ".riolu/AGENTS.md").writeText("另一个旧规则")
            assertFalse(WorkspaceRuntimeDirs.migrate(base))
            assertEquals("旧规则", File(base, ".wizard/AGENTS.md").readText())
        } finally {
            base.deleteRecursively()
        }
    }
}