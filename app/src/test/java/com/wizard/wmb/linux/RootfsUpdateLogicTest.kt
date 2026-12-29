package com.wizard.wmb.linux

import com.wizard.wmb.vpn.RootfsUpdater
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Linux 环境更新检测的版本比较与 1.3.6 清单一致性 */
class RootfsUpdateLogicTest {

    private fun assetText(): String {
        val candidates = listOf(
            File("app/src/main/assets/linux-env.json"),
            File("src/main/assets/linux-env.json"),
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun 语义版本比较按数字段而不是字典序() {
        assertTrue(RootfsUpdater.compareVersions("1.3.3", "1.3.2") > 0)
        assertTrue(RootfsUpdater.compareVersions("1.10.0", "1.9.2") > 0)
        assertEquals(0, RootfsUpdater.compareVersions("1.3.3", "1.3.3"))
        assertTrue(RootfsUpdater.compareVersions("1.3.2", "1.3.3") < 0)
    }

    @Test
    fun 随包环境清单已切到136且系统镜像与VM资产齐全() {
        val manifest = parseRootfsManifest(assetText())
        assertNotNull(manifest)
        assertEquals("1.3.6", manifest!!.rootfsVersion)
        assertEquals(64, manifest.rootfsSha256.length)
        assertTrue(manifest.rootfsSize > 0)
        assertTrue(manifest.sources.isNotEmpty())
        assertTrue(manifest.sources.any { it.url.contains("wizard-system-1.3.6-aarch64.ext4.gz") })
        assertEquals("1.3.6", manifest.vmVersion)
        assertNotNull(manifest.vmKernel)
        assertNotNull(manifest.vmInitramfs)
        assertNotNull(manifest.vmData)
        assertTrue(manifest.vmData!!.url.contains("wizard-data-1.3.6-aarch64.ext4.gz"))
    }

    @Test
    fun 远端rootfs清单与随包清单版本摘要保持一致() {
        val bundled = parseRootfsManifest(assetText())!!
        val remoteFile = listOf(File("../rootfs.json"), File("rootfs.json")).firstOrNull { it.exists() }
        assertTrue("根目录应存在待发布的 rootfs.json", remoteFile != null && remoteFile.exists())
        val remote = parseRootfsManifest(remoteFile!!.readText())!!
        assertEquals(bundled.rootfsVersion, remote.rootfsVersion)
        assertEquals(bundled.rootfsSha256, remote.rootfsSha256)
        assertEquals(bundled.rootfsUrl, remote.rootfsUrl)
        assertEquals(bundled.rootfsSize, remote.rootfsSize)
    }
}
