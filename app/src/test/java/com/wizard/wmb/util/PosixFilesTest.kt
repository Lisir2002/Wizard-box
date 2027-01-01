package com.wizard.wmb.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PosixFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `symbolic link helpers work on the JVM NIO branch`() {
        val target = tmp.newFile("target.txt").apply { writeText("payload") }
        val link = File(tmp.root, "link.txt")
        PosixFiles.createSymbolicLink(link, target.absolutePath)
        assertTrue(PosixFiles.isSymbolicLink(link))
        assertEquals(target.absolutePath, PosixFiles.readSymbolicLink(link))
        assertFalse(PosixFiles.isDirectoryNoFollow(link))
    }

    @Test
    fun `hard link and rename replacement preserve content`() {
        val existing = tmp.newFile("existing.txt").apply { writeText("old") }
        val link = File(tmp.root, "hard.txt")
        PosixFiles.createLink(link, existing)
        assertEquals("old", link.readText())

        val source = tmp.newFile("source.txt").apply { writeText("new") }
        PosixFiles.renameReplace(source, link)
        assertEquals("new", link.readText())
        assertFalse(source.exists())
        assertTrue(PosixFiles.deleteIfExists(link))
        assertFalse(PosixFiles.deleteIfExists(link))
    }
}
