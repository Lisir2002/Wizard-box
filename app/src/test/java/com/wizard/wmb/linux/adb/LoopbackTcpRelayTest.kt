package com.wizard.wmb.linux.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LoopbackTcpRelayTest {
    @Test
    fun 回环中继双向转发且关闭后释放端口() {
        val echo = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            try {
                val client = echo.accept()
                client.use { c ->
                    val buf = ByteArray(1024)
                    val n = c.getInputStream().read(buf)
                    if (n > 0) c.getOutputStream().write(buf, 0, n)
                }
            } catch (_: Exception) {
            }
        }
        val relay = LoopbackTcpRelay("127.0.0.1", echo.localPort)
        val port = relay.localPort
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 3000
            val payload = "hello-adb-relay".toByteArray()
            s.getOutputStream().write(payload)
            val buf = ByteArray(payload.size)
            var read = 0
            while (read < buf.size) {
                val n = s.getInputStream().read(buf, read, buf.size - read)
                if (n < 0) break
                read += n
            }
            assertArrayEquals(payload, buf.copyOf(read))
        }
        relay.close()
        echo.close()
        serverThread.join(1000)
        // 中继关闭后本地端口不再接受连接
        val closed = runCatching {
            Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", port), 300)
            }
        }.isFailure
        assertTrue("关闭中继后端口应不可连接", closed)
    }

    @Test
    fun 多目标按顺序回退到可用地址() {
        val echo = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                echo.accept().use { c ->
                    val b = ByteArray(16)
                    val n = c.getInputStream().read(b)
                    c.getOutputStream().write(b, 0, n)
                }
            }
        }
        // 第一个端口不存在，应回退到第二个可用目标
        val dead = ServerSocket(0).use { it.localPort }
        val relay = LoopbackTcpRelay(
            listOf(AdbEndpoint("127.0.0.1", dead), AdbEndpoint("127.0.0.1", echo.localPort)),
        )
        Socket("127.0.0.1", relay.localPort).use { s ->
            s.soTimeout = 3000
            s.getOutputStream().write("ok".toByteArray())
            val b = ByteArray(2)
            var read = 0
            while (read < 2) {
                val n = s.getInputStream().read(b, read, 2 - read)
                if (n < 0) break
                read += n
            }
            assertArrayEquals("ok".toByteArray(), b.copyOf(read))
        }
        relay.close()
        echo.close()
    }
}
