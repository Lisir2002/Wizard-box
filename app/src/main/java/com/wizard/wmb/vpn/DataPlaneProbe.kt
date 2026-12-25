package com.wizard.wmb.vpn

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 数据面探针：从应用进程发起一次真实的 HTTPS 请求。
 *
 * 应用自身也在 VPN 名单内，因此这条请求会先进入系统虚拟网卡，再由 mihomo 的
 * sing-tun 协议栈读出、按规则出站；请求成功即证明整条数据面链路已接通，
 * 不再依赖 /configs 的静态配置字段（它不会反映原生 startTun 的运行态）。
 *
 * 每次探测使用全新连接（连接池为 0），避免复用连接造成「隧道已断但旧连接仍成功」的假阳性。
 */
object DataPlaneProbe {

    const val PROBE_URL = "https://www.gstatic.com/generate_204"

    private const val CONNECT_TIMEOUT_MILLIS = 2_500L
    private const val READ_TIMEOUT_MILLIS = 2_500L
    private const val CALL_TIMEOUT_MILLIS = 6_000L

    data class ProbeResult(
        val ok: Boolean,
        val code: Int? = null,
        val elapsedMs: Long = 0L,
        val error: String? = null,
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .callTimeout(CALL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun probe(url: String = PROBE_URL): ProbeResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val request = Request.Builder()
            .url(url)
            .cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
            .header("Connection", "close")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val elapsed = System.currentTimeMillis() - started
                if (response.code == 204) {
                    ProbeResult(ok = true, code = response.code, elapsedMs = elapsed)
                } else {
                    ProbeResult(
                        ok = false,
                        code = response.code,
                        elapsedMs = elapsed,
                        error = "HTTP ${response.code}",
                    )
                }
            }
        } catch (e: IOException) {
            ProbeResult(
                ok = false,
                elapsedMs = System.currentTimeMillis() - started,
                error = e.message ?: e.javaClass.simpleName,
            )
        }
    }
}
