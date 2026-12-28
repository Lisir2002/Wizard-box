package com.wizard.wmb.linux.qemu

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class QemuPhase0ProtocolTest {
    @Test
    fun `encode header matches WAG1 layout and roundtrips`() {
        val payload = "hello".toByteArray()
        val bytes = WagProtocol.encode(
            WagFrameHeader(type = WagProtocol.TYPE_HELLO, requestId = 7, payloadLength = payload.size),
            payload,
        )
        assertEquals(24 + payload.size, bytes.size)
        assertEquals("WAG1", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals(1, bytes[4].toInt())
        assertEquals(1, bytes[5].toInt())
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        buf.position(8)
        assertEquals(7, buf.int)
        assertEquals(0, buf.int)
        assertEquals(0, buf.int)
        assertEquals(5, buf.int)
        assertArrayEquals(payload, bytes.copyOfRange(24, bytes.size))
        val decoded = WagProtocol.decodeHeader(bytes.copyOfRange(0, 24))
        assertEquals(WagFrameHeader(type = 1, requestId = 7, payloadLength = 5), decoded)
    }

    @Test
    fun `decode rejects non WAG1 magic`() {
        val bad = ByteArray(24)
        assertThrows(IllegalArgumentException::class.java) { WagProtocol.decodeHeader(bad) }
    }

    @Test
    fun `encode rejects oversized control payload`() {
        val payload = ByteArray(WagProtocol.MAX_CONTROL_PAYLOAD + 1)
        assertThrows(IllegalArgumentException::class.java) {
            WagProtocol.encode(WagFrameHeader(type = 3, requestId = 1, payloadLength = payload.size), payload)
        }
    }

    @Test
    fun `phase0 args include required qemu devices and 9p options`() {
        val paths = Phase0Paths(
            qemuExe = java.io.File("/native/libqemu-system-aarch64.so"),
            kernel = java.io.File("/files/vmlinuz"),
            initramfs = java.io.File("/files/initramfs.cpio.gz"),
            systemDisk = java.io.File("/files/system.ext4"),
            dataDisk = java.io.File("/files/data.ext4"),
            shareDir = java.io.File("/share/WizardMagicBox/workspace"),
            runDir = java.io.File("/files/run"),
            logDir = java.io.File("/files/logs"),
        )
        val args = QemuPhase0Args.build(paths)
        assertEquals(paths.qemuExe.absolutePath, args.first())
        assertTrue(args.containsAll(listOf("-machine", "virt")))
        assertTrue(args.any { it.startsWith("tcg,thread=multi,tb-size=") })
        assertTrue(args.contains("virtio-serial-device"))
        assertTrue(args.contains("virtserialport,chardev=agent,name=org.wizard.agent"))
        assertTrue(args.any { it.startsWith("local,path=") && it.contains("mount_tag=hostshare") && it.contains("security_model=none") })
        assertTrue(args.any { it.contains("net=10.0.2.0/24") && it.contains("host=10.0.2.2") })
        assertTrue(args.any { it.startsWith("unix:") && it.endsWith("qmp.sock,server=on,wait=off") })
        assertTrue(args.contains("-display"))
        assertTrue(args.windowed(2, 1).any { it[0] == "-serial" && it[1].startsWith("file:") })
    }
}
