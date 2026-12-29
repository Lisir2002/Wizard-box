package com.wizard.wmb.linux.adb

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 宿主回环 TCP 中继：只监听 127.0.0.1 的临时端口，把 QEMU guest 经 10.0.2.2 发来的连接
 * 转发到手机无线调试 adbd / 配对服务监听的地址。
 *
 * 不解析 ADB 协议，也不向局域网暴露端口；转发过程只搬运 TCP 字节。
 */
class LoopbackTcpRelay(
    private val targets: List<AdbEndpoint>,
    private val connectTimeoutMs: Int = 5_000,
) : Closeable {
    constructor(targetHost: String, targetPort: Int, connectTimeoutMs: Int = 5_000) :
        this(listOf(AdbEndpoint(targetHost, targetPort)), connectTimeoutMs)
    private val closed = AtomicBoolean(false)
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "wmb-adb-relay").apply { isDaemon = true }
    }
    private val sockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet())
    private val acceptDone = CountDownLatch(1)
    val localPort: Int get() = server.localPort

    init {
        pool.execute {
            try {
                acceptLoop()
            } finally {
                acceptDone.countDown()
            }
        }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            pool.execute { handle(client, connectTimeoutMs) }
        }
    }

    private fun handle(client: Socket, connectTimeoutMs: Int) {
        var upstream: Socket? = null
        try {
            client.tcpNoDelay = true
            val connected = connectAnyTarget() ?: return
            upstream = connected
            sockets += client
            sockets += connected
            val done = CountDownLatch(1)
            pool.execute { pump(client, connected).also { done.countDown() } }
            pool.execute { pump(connected, client).also { done.countDown() } }
            done.await()
        } catch (_: Exception) {
            // 目标端口未开或已断开时静默关闭本次连接，由 adb 客户端给出明确错误
        } finally {
            closeQuietly(client)
            upstream?.let { closeQuietly(it) }
            sockets.remove(client)
            upstream?.let { sockets.remove(it) }
        }
    }

    private fun connectAnyTarget(): Socket? {
        for (t in targets) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(t.host, t.port), connectTimeoutMs)
                return s
            } catch (_: Exception) {
                closeQuietly(s)
            }
        }
        return null
    }

    private fun pump(from: Socket, to: Socket) {
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (!closed.get()) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) {
                    output.write(buffer, 0, n)
                    output.flush()
                }
            }
            try { to.shutdownOutput() } catch (_: Exception) {}
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(s: Socket) {
        try { s.close() } catch (_: Exception) {}
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { server.close() } catch (_: Exception) {}
        // 等 accept 线程真正退出并释放监听套接字，避免刚 close 就重连同一端口时命中残留 backlog
        runCatching { acceptDone.await(1, TimeUnit.SECONDS) }
        synchronized(sockets) {
            sockets.forEach { closeQuietly(it) }
            sockets.clear()
        }
        pool.shutdownNow()
    }
}
