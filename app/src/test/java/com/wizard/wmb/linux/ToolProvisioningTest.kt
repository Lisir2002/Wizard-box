package com.wizard.wmb.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ToolProvisioningTest {

    private fun tool(root: File, name: String, body: String = "print('hi')\n") {
        val dir = File(root, name).apply { mkdirs() }
        File(dir, "tool.json").writeText(
            """{"schema":1,"name":"$name","version":"1.0.0","title":"$name","description":"演示 $name","group":"文件","runtime":"python3","entry":"main.py","readOnly":true,"stateChange":false,"approval":"never","parameters":{"type":"object","properties":{}}}""",
        )
        File(dir, "main.py").writeText(body)
    }

    @Test
    fun 预置工具只投放一次且删除修改后不复活不覆盖() {
        val base = File(System.getProperty("java.io.tmpdir"), "wizard-tool-seed-${System.nanoTime()}").apply { mkdirs() }
        try {
            val rootfs = File(base, "rootfs").apply { mkdirs() }
            val preload = File(base, "preload").apply { mkdirs() }
            tool(preload, "read_file")

            assertEquals(1, ToolProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            val installedDir = File(rootfs, "var/lib/wizard/tools/read_file")
            assertTrue(File(installedDir, "tool.json").isFile)
            assertTrue(File(installedDir, "main.py").isFile)
            assertTrue(File(rootfs, "var/lib/wizard/tools/.seeded").readText().contains("read_file"))
            assertTrue(File(rootfs, "var/lib/wizard/tools/.preload.tsv").readText().contains("read_file\t"))
            assertTrue(
                "App 预置且未改动的全局工具应受信任",
                ToolProvisioning.isTrustedPreload(rootfs, "read_file", "/var/lib/wizard/tools/read_file"),
            )
            assertFalse(
                "工作区同名覆盖不属于受信任预置",
                ToolProvisioning.isTrustedPreload(rootfs, "read_file", "/root/.wizard/tools/read_file"),
            )

            // 用户修改后：不覆盖、哈希失配即不再受信任
            val modified = "print('user custom')\n"
            File(installedDir, "main.py").writeText(modified)
            assertEquals(0, ToolProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertEquals(modified, File(installedDir, "main.py").readText())
            assertFalse(
                "内容哈希变化后应视为未受信任",
                ToolProvisioning.isTrustedPreload(rootfs, "read_file", "/var/lib/wizard/tools/read_file"),
            )

            // 用户删除后：重启不复活
            installedDir.deleteRecursively()
            assertEquals(0, ToolProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertFalse(installedDir.exists())

            // 后续新增的预置工具仍继续投放，且受信任
            tool(preload, "list_dir")
            assertEquals(1, ToolProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertTrue(File(rootfs, "var/lib/wizard/tools/list_dir/main.py").isFile)
            assertTrue(ToolProvisioning.isTrustedPreload(rootfs, "list_dir", "/var/lib/wizard/tools/list_dir"))
            assertFalse(installedDir.exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 用户已有同名工具时不覆盖且不记为受信任() {
        val base = File(System.getProperty("java.io.tmpdir"), "wizard-tool-existing-${System.nanoTime()}").apply { mkdirs() }
        try {
            val rootfs = File(base, "rootfs").apply { mkdirs() }
            val preload = File(base, "preload").apply { mkdirs() }
            tool(preload, "read_file", "App preload\n")
            val target = File(rootfs, "var/lib/wizard/tools/read_file").apply { mkdirs() }
            File(target, "tool.json").writeText("""{"schema":1,"name":"read_file"}""")
            File(target, "main.py").writeText("用户已有版本\n")

            assertEquals(0, ToolProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertEquals("用户已有版本\n", File(target, "main.py").readText())
            assertTrue(File(rootfs, "var/lib/wizard/tools/.seeded").readText().contains("read_file"))
            assertFalse(
                "用户已有同名工具不是 App 投放的，不应受信任",
                ToolProvisioning.isTrustedPreload(rootfs, "read_file", "/var/lib/wizard/tools/read_file"),
            )
            // 再次启动也不会覆盖
            assertEquals(0, ToolProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertEquals("用户已有版本\n", File(target, "main.py").readText())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 工具包内容哈希按相对路径与内容稳定计算() {
        val base = File(System.getProperty("java.io.tmpdir"), "wizard-tool-hash-${System.nanoTime()}").apply { mkdirs() }
        try {
            val dir = File(base, "pkg").apply { mkdirs() }
            File(dir, "tool.json").writeText("{}")
            File(dir, "main.py").writeText("print(1)\n")
            val hash1 = ToolProvisioning.packageHash(dir)
            assertEquals(64, hash1.length)
            assertEquals(hash1, ToolProvisioning.packageHash(dir))
            File(dir, "main.py").writeText("print(2)\n")
            assertTrue(hash1 != ToolProvisioning.packageHash(dir))
            File(dir, "extra.txt").writeText("x")
            val hash2 = ToolProvisioning.packageHash(dir)
            File(dir, "extra.txt").writeText("y")
            assertTrue(hash2 != ToolProvisioning.packageHash(dir))
        } finally {
            base.deleteRecursively()
        }
    }
}