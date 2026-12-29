package com.wizard.wmb.core.agent

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalHostHttpProbeTest {

    @Test
    fun `宿主回环地址的真实HTTP响应决定探测结果`() {
        val port = serveOnce(
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK",
        )
        val ok = LocalHostHttpProbe.probe("http://127.0.0.1:$port/", timeoutMs = 1500)
        assertTrue(ok.detail, ok.ok)

        val errorPort = serveOnce(
            "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
        )
        val fail = LocalHostHttpProbe.probe("http://127.0.0.1:$errorPort/", timeoutMs = 1500)
        assertFalse(fail.detail, fail.ok)
        assertTrue(fail.detail.contains("http_503"))
    }

    @Test
    fun `宿主端口未监听时探测失败`() {
        val socket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = socket.localPort
        socket.close()
        val result = LocalHostHttpProbe.probe("http://127.0.0.1:$port/", timeoutMs = 800)
        assertFalse(result.ok)
        assertTrue(result.detail, result.detail.isNotBlank())
    }

    private fun serveOnce(response: String): Int {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        thread(isDaemon = true) {
            try {
                server.accept().use { client ->
                    val reader = client.getInputStream().bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    client.getOutputStream().apply {
                        write(response.toByteArray(Charsets.UTF_8))
                        flush()
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { server.close() }
            }
        }
        return port
    }
}