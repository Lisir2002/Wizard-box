package com.wizard.wmb.linux.qemu

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile

class SparseFileCopyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun copiesDataAndSkippedZeroChunksWithExactLength() {
        val size = 300 * 1024 + 17
        val source = ByteArray(size)
        for (i in 0 until 10) source[i] = (i + 1).toByte()
        for (i in 200 * 1024 until 200 * 1024 + 5) source[i] = (0x5A + i % 7).toByte()
        for (i in 299 * 1024 until 299 * 1024 + 17) source[i] = (i % 251).toByte()

        val dest = File(tmp.root, "out.bin")
        var reported = 0L
        RandomAccessFile(dest, "rw").use { out ->
            SparseFileCopy.copy(ByteArrayInputStream(source), out) { reported += it }
        }

        assertEquals(size.toLong(), dest.length())
        assertEquals(size.toLong(), reported)
        assertArrayEquals(source, dest.readBytes())
    }

    @Test
    fun allZeroInputStillCreatesRequestedLogicalLength() {
        val size = 256 * 1024
        val dest = File(tmp.root, "zero.bin")
        RandomAccessFile(dest, "rw").use { out ->
            SparseFileCopy.copy(ByteArrayInputStream(ByteArray(size)), out)
        }
        assertEquals(size.toLong(), dest.length())
        val readBack = dest.readBytes()
        assertEquals(size, readBack.size)
        assertEquals(true, readBack.all { it.toInt() == 0 })
    }

    @Test
    fun reusesExistingFileWithoutStaleTail() {
        val dest = File(tmp.root, "reuse.bin")
        dest.writeBytes(ByteArray(500_000) { 0x33 })
        val source = "wizard".toByteArray()
        RandomAccessFile(dest, "rw").use { out ->
            out.setLength(0)
            SparseFileCopy.copy(ByteArrayInputStream(source), out)
        }
        assertEquals(source.size.toLong(), dest.length())
        assertArrayEquals(source, dest.readBytes())
    }
}