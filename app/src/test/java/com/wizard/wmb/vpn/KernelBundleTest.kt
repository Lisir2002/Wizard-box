package com.wizard.wmb.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class KernelBundleTest {

    private fun tempDir(): File = File.createTempFile("kernel-test", "").apply {
        delete()
        mkdirs()
        deleteOnExit()
    }

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun writeZip(target: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            entries.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
    }

    @Test
    fun 清单往返保留核心库与规则数据校验信息() {
        val builtin = KernelManifest.builtin
        val parsed = KernelPackage.fromJson(builtin.toJson())
        assertNotNull(parsed)
        assertEquals(builtin, parsed)
        assertTrue(parsed!!.files.map { it.name }.containsAll(KernelManifest.libraryFiles + KernelManifest.geoFiles))
        assertEquals(builtin.files.sumOf { it.size }, parsed.installSize)
    }

    @Test
    fun 清单缺少校验字段或包含非法文件名时拒绝解析() {
        assertNull(KernelPackage.fromJson("""{"tag":"x","url":"u"}"""))
        val bad = """
            {"tag":"x","url":"u","bundleSize":10,"bundleSha256":"${"a".repeat(64)}",
             "files":[{"name":"../libclash.so","size":10,"sha256":"${"b".repeat(64)}"}]}
        """.trimIndent()
        assertNull(KernelPackage.fromJson(bad))
    }

    @Test
    fun 解压内核包并逐个校验文件大小与摘要() {
        val dir = tempDir()
        val zip = File(dir, "kernel.zip")
        val clash = ByteArray(128 * 1024) { (it % 251).toByte() }
        val bridge = ByteArray(4096) { (it * 3 % 97).toByte() }
        val geo = ByteArray(2048) { 7 }
        val expected = listOf(
            KernelFile("libclash.so", clash.size.toLong(), sha(clash)),
            KernelFile("libbridge.so", bridge.size.toLong(), sha(bridge)),
            KernelFile("GeoSite.dat", geo.size.toLong(), sha(geo)),
        )
        writeZip(zip, mapOf("libclash.so" to clash, "libbridge.so" to bridge, "GeoSite.dat" to geo))
        val dest = File(dir, "new")
        KernelArchive.extractVerified(zip, dest, expected)
        expected.forEach { spec ->
            val file = File(dest, spec.name)
            assertTrue("缺少 ${spec.name}", file.isFile)
            assertEquals(spec.size, file.length())
        }
        assertEquals(expected.first().sha256, sha(File(dest, "libclash.so").readBytes()))
    }

    @Test
    fun 解压拒绝路径穿越未知文件与摘要不符() {
        val dir = tempDir()
        val data = "abc".toByteArray()
        val spec = listOf(KernelFile("libclash.so", data.size.toLong(), sha(data)))

        val traversal = File(dir, "bad-path.zip")
        writeZip(traversal, mapOf("../evil.so" to data))
        assertTrue(runCatching { KernelArchive.extractVerified(traversal, File(dir, "a"), spec) }.exceptionOrNull() is IOException)

        val unknown = File(dir, "unknown.zip")
        writeZip(unknown, mapOf("libclash.so" to data, "extra.txt" to data))
        assertTrue(runCatching { KernelArchive.extractVerified(unknown, File(dir, "b"), spec) }.exceptionOrNull() is IOException)

        val corrupted = File(dir, "corrupted.zip")
        writeZip(corrupted, mapOf("libclash.so" to "abd".toByteArray()))
        assertTrue(runCatching { KernelArchive.extractVerified(corrupted, File(dir, "c"), spec) }.exceptionOrNull() is IOException)

        val missing = File(dir, "missing.zip")
        writeZip(missing, mapOf("libclash.so" to data))
        assertTrue(
            runCatching {
                KernelArchive.extractVerified(
                    missing,
                    File(dir, "d"),
                    spec + KernelFile("libbridge.so", data.size.toLong(), sha(data)),
                )
            }.exceptionOrNull() is IOException,
        )
    }
}
