package com.wizard.wmb.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

class Base64CodecTest {

    @Test
    fun `standard encode and decode match java util Base64 for all byte lengths`() {
        for (length in 0..256) {
            val bytes = ByteArray(length) { index -> ((index * 31 + 7) and 0xFF).toByte() }
            val expected = Base64.getEncoder().encodeToString(bytes)
            val encoded = Base64Codec.encodeToString(bytes)
            assertEquals("length=$length", expected, encoded)
            assertArrayEquals("length=$length", bytes, Base64Codec.decode(encoded))
        }
    }

    @Test
    fun `url safe decode accepts minus and underscore without padding`() {
        val bytes = ByteArray(198) { index -> ((index * 13 + 251) and 0xFF).toByte() }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        assertArrayEquals(bytes, Base64Codec.decodeUrl(encoded))
    }

    @Test
    fun `mime decode ignores whitespace and other non alphabet characters`() {
        val bytes = "wizard-magicbox-base64".toByteArray()
        val standard = Base64.getEncoder().encodeToString(bytes)
        val wrapped = standard.chunked(4).joinToString("\n") + "\r\n"
        assertArrayEquals(bytes, Base64Codec.decodeMime(wrapped))
        assertEquals("wizard-magicbox-base64", String(Base64Codec.decodeMime(wrapped)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `standard decode rejects invalid characters`() {
        Base64Codec.decode("not-base64!!")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `url safe decode rejects standard alphabet characters`() {
        Base64Codec.decodeUrl("++//")
    }
}
