package com.wizard.wmb.linux

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxSessionTest {

    private val noopTransport = object : SessionTransport {
        override fun write(id: String, data: ByteArray) {}
        override fun resize(id: String, cols: Int, rows: Int) {}
        override fun close(id: String) {}
    }

    @Test
    fun 逐字节跨块送达的多字节UTF8中文与emoji解码完全无损() = runBlocking {
        val text = "工具目录：移动或重命名 move_path 成功 🎉，哈希 a9ef7784\n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val session = LinuxSession(id = "s1", transport = noopTransport, capture = true)
        for (b in bytes) {
            session.deliver(LinuxEvent.Output(byteArrayOf(b)))
        }
        session.deliver(LinuxEvent.Exit(0))
        val res = session.waitFor(1000)
        assertEquals(0, res.exitCode)
        assertEquals(text, res.output)
        assertFalse(res.truncated)
        assertFalse(res.output.contains('\uFFFD'))
    }

    @Test
    fun 正常多块中文输出在任意切分点合并均不乱码() = runBlocking {
        val text = "【目录校验】移动或重命名 /root/个人主页.html -> /root/index.html\n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        for (split in 1 until bytes.size) {
            val session = LinuxSession(id = "s$split", transport = noopTransport, capture = true)
            session.deliver(LinuxEvent.Output(bytes.copyOfRange(0, split)))
            session.deliver(LinuxEvent.Output(bytes.copyOfRange(split, bytes.size)))
            session.deliver(LinuxEvent.Exit(0))
            val res = session.waitFor(1000)
            assertEquals("split=$split", text, res.output)
        }
    }

    @Test
    fun 超过捕获上限的普通命令仍保留前64K字符并标记truncated() = runBlocking {
        val session = LinuxSession(id = "s3", transport = noopTransport, capture = true)
        session.deliver(LinuxEvent.Output("a".repeat(LinuxSession.MAX_CAPTURE_CHARS + 500).toByteArray()))
        session.deliver(LinuxEvent.Exit(0))
        val res = session.waitFor(1000)
        assertTrue(res.truncated)
        assertTrue(res.output.length < LinuxSession.MAX_CAPTURE_CHARS + 100)
        assertTrue(res.output.startsWith("a".repeat(1024)))
    }
}
