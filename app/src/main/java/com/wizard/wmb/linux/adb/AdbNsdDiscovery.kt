package com.wizard.wmb.linux.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import com.wizard.wmb.log.WizardLogger
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 通过系统 NSD 发现本机无线调试服务：
 * - `_adb-tls-pairing._tcp.`：系统配对码对话框打开期间广播的配对端口；
 * - `_adb-tls-connect._tcp.`：开启无线调试后一直广播的调试连接端口。
 *
 * 只接受解析到本机网卡地址的服务，避免误连到同一局域网的其他手机。
 */
class AdbNsdDiscovery(
    context: Context,
    private val onChanged: (pairing: AdbEndpoint?, connect: AdbEndpoint?) -> Unit,
    private val onError: (String) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val thread = HandlerThread("wmb-adb-nsd").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var started = false
    private var pairing: AdbEndpoint? = null
    private var connect: AdbEndpoint? = null
    private var lock: WifiManager.MulticastLock? = null
    private var resolving = false
    @Volatile
    private var generation = 0
    private val resolveQueue = ArrayDeque<ResolveItem>()
    private val sessions = mutableListOf<Session>()

    private data class ResolveItem(val type: String, val info: NsdServiceInfo, val attempt: Int = 0)

    private inner class Session(val type: String, val epoch: Int) : NsdManager.DiscoveryListener {
        private fun active(): Boolean = started && epoch == generation

        override fun onDiscoveryStarted(regType: String) {
            if (!active()) return
            WizardLogger.i("AdbNsd", "开始发现 $regType")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (!active()) return
            enqueueResolve(ResolveItem(type, serviceInfo))
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            val lostName = serviceInfo.serviceName
            handler.post {
                if (!active()) return@post
                when (type) {
                    TYPE_PAIRING -> if (pairing != null && lostName == pairingName) { pairing = null; pairingName = ""; publish() }
                    TYPE_CONNECT -> if (connect != null && lostName == connectName) { connect = null; connectName = ""; publish() }
                }
            }
        }

        override fun onDiscoveryStopped(serviceType: String) {
            if (!active()) return
            WizardLogger.i("AdbNsd", "停止发现 $serviceType")
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            if (!active()) return
            WizardLogger.w("AdbNsd", "启动 NSD 发现失败 $serviceType code=$errorCode")
            onError("系统服务发现启动失败（$errorCode），可手动填写端口")
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            if (!active()) return
            WizardLogger.w("AdbNsd", "停止 NSD 发现失败 $serviceType code=$errorCode")
        }
    }

    private var pairingName = ""
    private var connectName = ""

    fun start() {
        handler.post {
            if (started) return@post
            val manager = nsd
            if (manager == null) {
                onError("当前系统不支持服务发现，请手动填写端口")
                return@post
            }
            started = true
            generation++
            pairing = null
            connect = null
            pairingName = ""
            connectName = ""
            resolveQueue.clear()
            resolving = false
            try {
                val l = lock ?: wifi?.createMulticastLock("wmb-adb-nsd")?.apply {
                    setReferenceCounted(false)
                    try { acquire() } catch (_: Exception) {}
                }.also { lock = it }
                if (l != null && !l.isHeld) runCatching { l.acquire() }
            } catch (_: Exception) {
            }
            sessions.clear()
            val epoch = generation
            for (type in listOf(TYPE_PAIRING, TYPE_CONNECT)) {
                val session = Session(type, epoch)
                sessions += session
                try {
                    manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, session)
                } catch (e: Exception) {
                    WizardLogger.w("AdbNsd", "discoverServices 失败 $type: ${e.message}", e)
                    onError("服务发现启动失败，可手动填写端口")
                }
            }
            publish()
        }
    }

    fun stop() {
        handler.post {
            if (!started) return@post
            started = false
            generation++
            val manager = nsd
            for (s in sessions.toList()) {
                try { manager?.stopServiceDiscovery(s) } catch (_: Exception) {}
            }
            sessions.clear()
            resolveQueue.clear()
            resolving = false
            try { lock?.release() } catch (_: Exception) {}
            pairing = null
            connect = null
            pairingName = ""
            connectName = ""
            publish()
        }
    }

    private fun enqueueResolve(item: ResolveItem) {
        if (!started) return
        resolveQueue.addLast(item)
        drainResolveQueue()
    }

    private fun drainResolveQueue() {
        if (resolving || !started) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolving = true
        val manager = nsd
        if (manager == null) {
            resolving = false
            return
        }
        val epoch = generation
        try {
            manager.resolveService(next.info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    if (epoch != generation) {
                        resolving = false
                        drainResolveQueue()
                        return
                    }
                    resolving = false
                    // 服务刚变化时单次 resolve 失败很常见：短暂退避后重试，最多 2 次；
                    // 自动重连拿到新端口前不必等下一次 NSD found 广播。
                    if (next.attempt < MAX_RESOLVE_RETRIES) {
                        val retry = ResolveItem(next.type, next.info, next.attempt + 1)
                        handler.postDelayed({
                            if (started && epoch == generation) enqueueResolve(retry)
                        }, RESOLVE_RETRY_DELAY_MS)
                    }
                    drainResolveQueue()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    resolving = false
                    if (started && epoch == generation) {
                        handleResolved(next.type, serviceInfo)
                    }
                    drainResolveQueue()
                }
            })
        } catch (e: Exception) {
            resolving = false
            drainResolveQueue()
        }
    }

    private fun handleResolved(type: String, info: NsdServiceInfo) {
        val hosts = extractHosts(info)
        val local = localHostAddresses()
        val chosen = hosts.firstOrNull { it in local } ?: hosts.firstOrNull { isLoopback(it) }
        if (chosen == null) {
            WizardLogger.i("AdbNsd", "忽略非本机的无线调试服务 ${info.serviceName} hosts=$hosts")
            return
        }
        val endpoint = AdbEndpoint(chosen, info.port)
        when (type) {
            TYPE_PAIRING -> {
                if (pairing != endpoint) {
                    pairing = endpoint
                    pairingName = info.serviceName
                }
            }
            TYPE_CONNECT -> {
                if (connect != endpoint) {
                    connect = endpoint
                    connectName = info.serviceName
                }
            }
        }
        publish()
    }

    private fun extractHosts(info: NsdServiceInfo): List<String> {
        val result = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                for (addr in info.hostAddresses) {
                    val h = normalizeHost(addr.hostAddress)
                    if (h.isNotEmpty()) result += h
                }
            } catch (_: Exception) {
            }
        }
        @Suppress("DEPRECATION")
        val legacy = try { info.host } catch (_: Exception) { null }
        val legacyHost = normalizeHost(legacy?.hostAddress)
        if (legacyHost.isNotEmpty() && legacyHost !in result) result += legacyHost
        // 优先 IPv4，adb 的 host:port 串在 IPv6 场景下容易受作用域后缀影响
        return result.sortedBy { if (it.contains(':')) 1 else 0 }
    }

    private fun normalizeHost(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.substringBefore('%').trim().removeSurrounding("[", "]")
    }

    private fun isLoopback(host: String): Boolean =
        host == "127.0.0.1" || host == "::1" || host == "localhost"

    private fun localHostAddresses(): Set<String> {
        val set = HashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return set
            for (nif in interfaces.toList()) {
                if (!nif.isUp) continue
                for (addr in nif.inetAddresses.toList()) {
                    val h = addr.hostAddress ?: continue
                    set += normalizeHost(h)
                }
            }
        } catch (_: Exception) {
        }
        set += "127.0.0.1"
        set += "::1"
        return set
    }

    /** 当前本机（Wi‑Fi/热点等非回环）IPv4 地址，用于手动填写端口时确定转发目标。 */
    fun localIpv4Address(): String? {
        return try {
            localIpv4Addresses().firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    fun localIpv4Addresses(): List<String> {
        val result = ArrayList<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (nif in interfaces.toList()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses.toList()) {
                    if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { result += it }
                    }
                }
            }
        } catch (_: Exception) {
        }
        // 优先无线局域网接口地址
        return result.distinct().sortedBy { if (it.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.")) 0 else 1 }
    }

    private fun publish() {
        onChanged(pairing, connect)
    }

    companion object {
        const val TYPE_PAIRING = "_adb-tls-pairing._tcp."
        const val TYPE_CONNECT = "_adb-tls-connect._tcp."
        private const val MAX_RESOLVE_RETRIES = 2
        private const val RESOLVE_RETRY_DELAY_MS = 450L
    }
}
