package com.wizard.wmb.linux.adb

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RootfsAdbPackagingTest {
    private fun root(): File {
        val candidates = listOf(File("../scripts/rootfs/packages.txt"), File("scripts/rootfs/packages.txt"))
        val f = candidates.firstOrNull { it.isFile } ?: error("找不到 rootfs 包清单")
        return f.parentFile?.parentFile?.parentFile ?: error("无法定位仓库根目录")
    }

    @Test
    fun rootfs内置adb并校验版本() {
        val root = root()
        val packages = File(root, "scripts/rootfs/packages.txt").readText()
        assertTrue(packages.contains("android-tools-adb=37.0.0_p1-r0"))
        assertTrue(packages.contains("libprotobuf="))
        assertTrue(packages.contains("abseil-cpp-strings="))
        val dockerfile = File(root, "scripts/rootfs/Dockerfile").readText()
        assertTrue(dockerfile.contains("test -x /usr/bin/adb"))
        assertTrue(dockerfile.contains("adb --version | grep -q '37\\.0\\.0'"))
        val build = File(root, "scripts/rootfs/build-rootfs.sh").readText()
        assertTrue(build.contains("usr/bin/adb"))
    }

    @Test
    fun 数据盘持久化adb密钥目录() {
        val root = root()
        val script = File(root, "scripts/qemu/phase0/guest-rootfs/usr/local/sbin/wmb-data-layout").readText()
        assertTrue(script.contains("bind_dir /data/private/adb /root/.adb 0"))
        assertTrue(script.contains("chmod 700 /root/.adb /data/private/adb"))
        assertTrue(com.wizard.wmb.linux.qemu.DataDiskLayout.SCRIPT.contains("bind_dir /data/private/adb /root/.adb 0"))
    }
}
