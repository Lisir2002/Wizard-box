package com.wizard.wmb.linux.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbProtocolTest {
    @Test
    fun 解析adb设备列表并提取状态() {
        val out = """
            * daemon not running; starting now at tcp:5037
            * daemon started successfully
            List of devices attached
            10.0.2.2:41235	device product:panther model:Pixel_7 device:panther transport_id:1
            10.0.2.2:41236	unauthorized transport_id:2
        """.trimIndent()
        val entries = AdbProtocol.parseDevices(out)
        assertEquals(2, entries.size)
        assertEquals("10.0.2.2:41235", entries[0].serial)
        assertEquals("device", entries[0].state)
        assertEquals("Pixel_7", entries[0].model)
        assertEquals("panther", entries[0].device)
        assertEquals("1", entries[0].transportId)
        assertEquals("unauthorized", entries[1].state)
    }

    @Test
    fun 配对与连接输出按文本判断成功失败() {
        assertTrue(AdbProtocol.pairSucceeded("Successfully paired to 10.0.2.2:37123 [guid=adb-xxx]"))
        assertFalse(AdbProtocol.pairSucceeded("Failed: Wrong password or connection"))
        assertTrue(AdbProtocol.connectSucceeded("connected to 10.0.2.2:41000"))
        assertTrue(AdbProtocol.connectSucceeded("already connected to 10.0.2.2:41000"))
        assertFalse(AdbProtocol.connectSucceeded("failed to connect to '10.0.2.2:41000': Connection refused"))
        assertTrue(AdbProtocol.connectFailed("failed to connect to '10.0.2.2:41000': Connection refused"))
    }

    @Test
    fun 解析设备信息分段输出与新息字段() {
        val raw = """
            __WMB_PROPS__
            [ro.product.manufacturer]: [Xiaomi]
            [ro.product.brand]: [Xiaomi]
            [ro.product.model]: [2304FPN6DC]
            [ro.product.device]: [ishtar]
            [ro.build.version.release]: [15]
            [ro.build.version.sdk]: [35]
            [ro.build.version.security_patch]: [2026-10-01]
            [ro.product.cpu.abi]: [arm64-v8a]
            __WMB_NAME__
            小米 15
            __WMB_WM__
            Physical size: 1440x3200
            Override size: 1080x2400
            Physical density: 560
            Override density: 480
            __WMB_BATTERY__
            Current Battery Service state:
              AC powered: false
              level: 87
              status: 2
              temperature: 315
        """.trimIndent()
        val info = AdbProtocol.parseDeviceInfo(raw)
        assertEquals("Xiaomi", info.manufacturer)
        assertEquals("2304FPN6DC", info.model)
        assertEquals("Xiaomi 2304FPN6DC", info.displayName())
        assertEquals("小米 15", info.deviceName)
        assertEquals("15", info.androidVersion)
        assertEquals("35", info.sdk)
        assertEquals("2026-10-01", info.securityPatch)
        assertEquals("arm64-v8a", info.abi)
        assertEquals("1080x2400", info.resolution)
        assertEquals(480, info.densityDpi)
        assertEquals(87, info.batteryLevel)
        assertEquals("充电中", info.batteryStatus)
        assertEquals(31.5, info.batteryTemperatureC, 0.01)
        assertTrue(info.render().contains("设备：Xiaomi 2304FPN6DC"))
        assertTrue(info.toJson().getString("resolution") == "1080x2400")
    }

    @Test
    fun 无覆盖值回退物理分辨率与density() {
        val raw = """
            __WMB_PROPS__
            [ro.product.manufacturer]: [Google]
            [ro.product.model]: [Pixel 8]
            __WMB_NAME__
            null
            __WMB_WM__
            Physical size: 1080x2400
            Physical density: 420
            __WMB_BATTERY__
              level: 50
              status: 3
        """.trimIndent()
        val info = AdbProtocol.parseDeviceInfo(raw)
        assertEquals("1080x2400", info.resolution)
        assertEquals(420, info.densityDpi)
        assertEquals("", info.deviceName)
        assertEquals("放电中", info.batteryStatus)
        // 厂商已以型号前缀出现时不重复厂商名
        assertEquals("Google Pixel 8", info.displayName())
    }

    @Test
    fun 命令构造使用持久密钥目录且拒绝非法输入() {
        val cmd = AdbProtocol.pairCommand(45678, "123456")
        assertTrue(cmd.contains("/root/.adb"))
        assertTrue(cmd.contains("/root/.android"))
        assertTrue(cmd.contains("adb pair 10.0.2.2:45678 123456"))
        assertTrue(AdbProtocol.connectCommand(45679).contains("adb connect 10.0.2.2:45679"))
        assertTrue(AdbProtocol.infoCommand("10.0.2.2:45679").contains("adb -s 10.0.2.2:45679 shell"))
        assertFalse(AdbProtocol.safePairCode("12ab56"))
        assertTrue(AdbProtocol.safePairCode("123456"))
        assertTrue(AdbProtocol.safeHost("10.0.2.2"))
        assertFalse(AdbProtocol.safeHost("192.168.1.2; rm -rf /"))
        assertFalse(AdbProtocol.safeSerial("x; reboot"))
        assertEquals(45678, AdbProtocol.parsePort(" 45678 "))
        assertEquals(null, AdbProtocol.parsePort("70000"))
    }
    @Test
    fun 环境探测命令与缺失adb识别() {
        val probe = AdbProtocol.probeCommand()
        assertTrue(probe.contains("/root/.adb"))
        assertTrue(probe.endsWith("adb version"))
        assertTrue(AdbProtocol.probeSucceeded("Android Debug Bridge version 1.0.41"))
        assertFalse(AdbProtocol.probeSucceeded("/bin/bash: line 1: adb: command not found"))
        assertTrue(AdbProtocol.adbUnavailable(127, ""))
        assertTrue(AdbProtocol.adbUnavailable(1, "/bin/bash: line 1: adb: command not found"))
        assertTrue(AdbProtocol.adbUnavailable(0, "adb: not found"))
        assertFalse(AdbProtocol.adbUnavailable(1, "error: device offline"))
        assertFalse(AdbProtocol.adbUnavailable(0, "List of devices attached"))
    }

    @Test
    fun 通知栏配对码只保留六位数字并校验() {
        assertEquals("362490", AdbProtocol.sanitizePairCode(" 362 490\n"))
        assertEquals("123456", AdbProtocol.sanitizePairCode("1234567"))
        assertEquals("", AdbProtocol.sanitizePairCode(null))
        assertTrue(AdbProtocol.safePairCode(AdbProtocol.sanitizePairCode("36-24-90")))
        assertFalse(AdbProtocol.safePairCode(AdbProtocol.sanitizePairCode("12345")))
    }
}
