package com.wizard.wmb.core.agent

import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * 手机宿主侧的本地访问探测。
 *
 * 只验证回环地址（127.0.0.1 / localhost / 0.0.0.0）上的实际 HTTP 响应，
 * 用于确认回复里的「手机浏览器打开 http://127.0.0.1:<port>/ 即可访问」确实能从手机端连通，
 * 而不只是虚拟机内部服务在监听。
 */
object LocalHostHttpProbe {

    data class Result(
        val url: String,
        val ok: Boolean,
        val detail: String,
    )

    fun probe(url: String, timeoutMs: Int = 2500): Result {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: return Result(url, false, "invalid_url")
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            return Result(url, false, "unsupported_scheme")
        }
        val host = uri.host?.lowercase(Locale.ROOT)
        if (host != "127.0.0.1" && host != "localhost" && host != "0.0.0.0") {
            return Result(url, false, "not_loopback")
        }
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        if (port !in 1..65535) return Result(url, false, "invalid_port")
        val path = buildString {
            append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
        }
        return try {
            val socket: Socket = if (scheme == "https") {
                val trustAll = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val context = SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(trustAll), SecureRandom())
                }
                (context.socketFactory.createSocket() as SSLSocket).apply {
                    connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                    soTimeout = timeoutMs
                    startHandshake()
                }
            } else {
                Socket().apply {
                    connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                    soTimeout = timeoutMs
                }
            }
            try {
                val request = "GET $path HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "User-Agent: WizardMagicBox-LocalProbe\r\n" +
                    "Accept: */*\r\n" +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(request.toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val statusLine = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine().orEmpty()
                val code = Regex("""^HTTP/\d(?:\.\d)?\s+(\d{3})""")
                    .find(statusLine)?.groupValues?.get(1)?.toIntOrNull()
                when {
                    code == null -> Result(url, false, "no_http_status")
                    code in 200..399 -> Result(url, true, "http_$code")
                    else -> Result(url, false, "http_$code")
                }
            } finally {
                runCatching { socket.close() }
            }
        } catch (error: Exception) {
            val message = (error.message ?: "connect_failed").replace(Regex("""[\r\n]+"""), " ").take(160)
            Result(url, false, error.javaClass.simpleName + ": " + message)
        }
    }
}