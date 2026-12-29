package com.wizard.wmb.linux.qemu

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DataDiskLayoutTest {
    @Test
    fun apk目录整体挂载避免world重命名EBUSY() {
        val script = DataDiskLayout.SCRIPT
        assertTrue("应整体绑定 /etc/apk 目录", script.contains("mount -o bind \"\$apk_data\" /etc/apk"))
        assertFalse("不应再单文件绑定 world", script.contains("mount -o bind /data/system/apk-world /etc/apk/world"))
        assertTrue("应迁移旧版数据盘 world", script.contains("/data/system/apk-world"))
        assertTrue("应先解除旧 world 单文件挂载再读取 rootfs world", script.contains("umount /etc/apk/world"))
        assertTrue("rootfs 升级后应合并同步基础包版本", script.contains("rootfs_names=/tmp/wmb-rootfs-world-names"))
        assertTrue("合并时保留仍安装的用户额外包", script.contains("installed_names=/tmp/wmb-installed-names"))
        assertTrue("校验脚本应检查 /etc/apk 目录挂载", DataDiskLayout.VERIFY_SCRIPT.contains("*\" /etc/apk \"*"))
    }

    @Test
    fun 已选repositories不被rootfs官方源覆盖() {
        val script = DataDiskLayout.SCRIPT
        // repositories 不再随 arch/keys 一起被无条件 rm -rf 后从 rootfs 复制覆盖
        assertFalse("repositories 不应进入无条件刷新循环", script.contains("arch keys repositories protected_paths.d"))
        // 仅在数据盘 repositories 缺失或为空时才用 rootfs 官方源播种
        assertTrue(
            "首次播种条件应保留现有非空 repositories",
            script.contains("[ ! -s \"\$apk_data/repositories\" ]"),
        )
    }

    @Test
    fun adb密钥目录绑定到数据盘() {
        val script = DataDiskLayout.SCRIPT
        assertTrue("adb 密钥应持久化到 /data/private/adb", script.contains("bind_dir /data/private/adb /root/.adb 0"))
        assertTrue("adb 目录权限应为 700", script.contains("chmod 700 /root/.adb /data/private/adb"))
    }

    @Test
    fun 布局脚本通过sh语法检查() {
        listOf(DataDiskLayout.SCRIPT, DataDiskLayout.VERIFY_SCRIPT).forEachIndexed { idx, script ->
            val file = File.createTempFile("wmb-layout-$idx-", ".sh")
            try {
                file.writeText(script)
                val p = ProcessBuilder("/bin/sh", "-n", file.absolutePath).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                assertTrue("脚本 $idx 语法错误: $out", p.waitFor() == 0)
            } finally {
                file.delete()
            }
        }
    }
}
