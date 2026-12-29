package com.wizard.wmb.linux.adb

import com.wizard.wmb.linux.qemu.DataDiskLayout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class AdbPairingPersistenceTest {
    private fun repoRoot(): File {
        val candidates = listOf(
            File("../scripts/qemu/phase0/guest-rootfs/usr/local/sbin/wmb-clean-shutdown"),
            File("scripts/qemu/phase0/guest-rootfs/usr/local/sbin/wmb-clean-shutdown"),
        )
        val f = candidates.firstOrNull { it.isFile } ?: error("找不到 guest 关机脚本")
        return generateSequence(f.parentFile) { it.parentFile }
            .firstOrNull { File(it, "scripts/qemu/phase0").isDirectory }
            ?: error("无法定位仓库根目录")
    }

    private fun fakePrivateKey(): ByteArray =
        ("-----BEGIN PRIVATE KEY-----\n" + "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7".repeat(12) +
            "\n-----END PRIVATE KEY-----\n").toByteArray(Charsets.US_ASCII)

    @Test
    fun 可导出并解析含换行的adb密钥() {
        val key = fakePrivateKey()
        val encoded = Base64.getEncoder().encodeToString(key)
        val wrapped = encoded.chunked(76).joinToString("\n")
        val output = "* daemon not running\n__WMB_ADBKEY_BEGIN__\n$wrapped\n__WMB_ADBKEY_END__\n"
        val parsed = AdbProtocol.parseExportedAdbKey(output)
        assertNotNull(parsed)
        assertArrayEquals(key, parsed)
        assertNull(AdbProtocol.parseExportedAdbKey("__WMB_ADBKEY_MISSING__"))
        assertNull(AdbProtocol.parseExportedAdbKey("__WMB_ADBKEY_BEGIN__\nAAAA\n__WMB_ADBKEY_END__"))
        val export = AdbProtocol.adbKeyExportCommand()
        assertTrue(export.contains("/root/.adb/adbkey"))
        assertTrue(export.contains("__WMB_ADBKEY_BEGIN__"))
        assertTrue(export.contains("sync"))
    }

    @Test
    fun 恢复命令写入持久目录并拒绝非法数据() {
        val encoded = Base64.getEncoder().encodeToString(fakePrivateKey())
        val restore = AdbProtocol.adbKeyRestoreCommand(encoded)
        assertTrue(restore.contains("base64 -d > /root/.adb/adbkey.wmb_tmp"))
        assertTrue(restore.contains("chmod 600"))
        assertTrue(restore.contains("mv -f /root/.adb/adbkey.wmb_tmp /root/.adb/adbkey"))
        assertTrue(restore.contains("sync"))
        val bad = runCatching { AdbProtocol.adbKeyRestoreCommand("not-base64; rm -rf /") }
        assertTrue(bad.isFailure)
        val empty = runCatching { AdbProtocol.adbKeyRestoreCommand("   ") }
        assertTrue(empty.isFailure)
    }

    @Test
    fun 持久密钥前缀自动兜底绑定数据盘并构造合法shell() {
        val prelude = AdbProtocol.GUEST_PRELUDE
        assertTrue(prelude.contains("/data/private/adb"))
        assertTrue(prelude.contains("mount -o bind /data/private/adb /root/.adb"))
        assertTrue(prelude.contains("ln -s /root/.adb /root/.android"))
        assertTrue(prelude.contains("ANDROID_USER_HOME=/root/.adb"))
        val encoded = Base64.getEncoder().encodeToString(fakePrivateKey())
        val commands = listOf(
            AdbProtocol.adbKeySyncCommand(),
            AdbProtocol.adbKeyExportCommand(),
            AdbProtocol.adbKeyRestoreCommand(encoded),
            AdbProtocol.forgetKeysCommand(),
            AdbProtocol.connectCommand(45679),
        )
        commands.forEach { cmd ->
            val p = ProcessBuilder("/bin/sh", "-n", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertEquals("shell 语法错误：$out", 0, p.waitFor())
        }
    }

    @Test
    fun 认证拒绝与自动重连退避策略() {
        assertTrue(AdbProtocol.connectAuthRejected("failed to authenticate to 10.0.2.2:41000"))
        assertTrue(AdbProtocol.connectAuthRejected("device unauthorized"))
        assertFalse(AdbProtocol.connectAuthRejected("failed to connect to 10.0.2.2:41000: Connection refused"))
        assertTrue(
            AdbReconnectPolicy.shouldAutoReconnect(
                enabled = true, paired = true, connected = false,
                manualDisconnected = false, environmentMissing = false,
            ),
        )
        assertFalse(
            AdbReconnectPolicy.shouldAutoReconnect(
                enabled = true, paired = true, connected = false,
                manualDisconnected = true, environmentMissing = false,
            ),
        )
        assertFalse(
            AdbReconnectPolicy.shouldAutoReconnect(
                enabled = true, paired = false, connected = false,
                manualDisconnected = false, environmentMissing = false,
            ),
        )
        assertTrue(
            AdbReconnectPolicy.shouldKeepDiscovery(
                pageActive = false, enabled = true, paired = true, connected = false,
                manualDisconnected = false, environmentMissing = false,
            ),
        )
        assertFalse(
            AdbReconnectPolicy.shouldKeepDiscovery(
                pageActive = false, enabled = true, paired = true, connected = true,
                manualDisconnected = false, environmentMissing = false,
            ),
        )
        assertEquals(4_000L, AdbReconnectPolicy.nextBackoffMs(2_000L))
        assertEquals(8_000L, AdbReconnectPolicy.nextBackoffMs(6_000L))
        assertEquals(8_000L, AdbReconnectPolicy.nextBackoffMs(20_000L))
    }

    @Test
    fun 中继上游失败识别与旧会话端点新鲜度() {
        assertTrue(
            AdbReconnectPolicy.isRelayUpstreamFailure(
                "failed to connect to 10.0.2.2:41000: Connection refused",
            ),
        )
        assertTrue(
            AdbReconnectPolicy.isRelayUpstreamFailure(
                "failed to connect to 10.0.2.2:45679",
            ),
        )
        assertTrue(
            AdbReconnectPolicy.isRelayUpstreamFailure("cannot connect to 10.0.2.2:45679: Connection refused"),
        )
        assertFalse(
            AdbReconnectPolicy.isRelayUpstreamFailure(
                "failed to authenticate to 10.0.2.2:41000",
            ),
        )
        assertFalse(AdbReconnectPolicy.isRelayUpstreamFailure("unknown host service"))
        assertTrue(AdbReconnectPolicy.isEndpointFresh(true, endpointEpoch = 3L, currentEpoch = 3L))
        assertFalse(AdbReconnectPolicy.isEndpointFresh(true, endpointEpoch = 2L, currentEpoch = 3L))
        assertFalse(AdbReconnectPolicy.isEndpointFresh(true, endpointEpoch = 0L, currentEpoch = 3L))
        assertFalse(AdbReconnectPolicy.isEndpointFresh(false, endpointEpoch = 3L, currentEpoch = 3L))
    }

    @Test
    fun 连接失败文案正确插值与旧端点自愈接线() {
        val source = File(repoRoot(), "app/src/main/java/com/wizard/wmb/linux/adb/AdbDeviceManager.kt").readText()
        assertFalse("不得残留未加花括号的模板", source.contains("连接 \$target.label 失败"))
        assertTrue(source.contains("连接 \${target.label} 失败"))
        assertTrue(source.contains("AdbReconnectPolicy.isRelayUpstreamFailure"))
        assertTrue(source.contains("connectEndpoint = null"))
        assertTrue(source.contains("refreshDiscovery()"))
    }

    @Test
    fun 宿主密钥备份原子写入读取与清除() {
        val dir = File.createTempFile("wmb-adb-backup-", "").let { f ->
            f.delete()
            File(f.absolutePath + ".dir")
        }
        val backup = AdbAuthKeyBackup(dir)
        try {
            val key = fakePrivateKey()
            assertTrue(backup.save(key))
            assertArrayEquals(key, backup.read())
            assertFalse(backup.save("not a key".toByteArray()))
            assertArrayEquals(key, backup.read())
            backup.clear()
            assertNull(backup.read())
            assertFalse(backup.save(ByteArray(10)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun 数据盘校验与关机卸载覆盖adb密钥目录() {
        assertTrue(DataDiskLayout.SCRIPT.contains("bind_dir /data/private/adb /root/.adb 0"))
        assertTrue(DataDiskLayout.VERIFY_SCRIPT.contains("/root/.adb"))
        val root = repoRoot()
        val shutdown = File(root, "scripts/qemu/phase0/guest-rootfs/usr/local/sbin/wmb-clean-shutdown").readText()
        val adbIndex = shutdown.indexOf("/root/.adb")
        val dataUnmount = shutdown.indexOf("if is_mounted /data")
        assertTrue("关机前应先卸载 /root/.adb", adbIndex in 0 until dataUnmount)
    }
}

class AdbAuthKeyBackupTest {
    @Test
    fun 私钥备份文件写入后权限可读且普通文件系统可用() {
        val dir = File.createTempFile("wmb-adb-auth-", "").let { it.delete(); File(it.absolutePath + ".dir") }
        try {
            val backup = AdbAuthKeyBackup(dir)
            val pem = "-----BEGIN PRIVATE KEY-----\n" + "A".repeat(1200) + "\n-----END PRIVATE KEY-----\n"
            assertTrue(backup.save(pem.toByteArray()))
            assertEquals(pem, String(backup.read()!!))
            assertEquals("adbkey", backup.file().name)
        } finally {
            dir.deleteRecursively()
        }
    }
}