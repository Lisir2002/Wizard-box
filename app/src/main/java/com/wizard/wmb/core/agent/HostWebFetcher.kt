package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.RunStatus
import com.wizard.wmb.core.agent.grounding.WebPageParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * 宿主侧网页抓取器：沿用 AiCode WebFetchTool 的直连方案，不再经过容器 DoH/curl。
 *
 * 使用桌面 Chrome 请求头、跟随重定向、单页最多读取 5MB，正文默认清成可读文本，
 * 也支持返回原始 HTML；网络错误按 DNS、超时、SSL、HTTP 状态分别如实回传。
 */
object HostWebFetcher {

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36"
    const val MAX_BODY_BYTES = 5 * 1024 * 1024
    const val MAX_CHARS = 100_000
    private const val CONNECT_TIMEOUT_SECONDS = 15L
    private const val READ_TIMEOUT_SECONDS = 15L
    private const val CALL_TIMEOUT_SECONDS = 25L

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun fetch(
        url: String,
        format: String = "text",
        httpClient: OkHttpClient = client,
    ): ToolOutcome = withContext(Dispatchers.IO) {
        val cleaned = url.trim()
        if (!cleaned.startsWith("http://") && !cleaned.startsWith("https://")) {
            return@withContext ToolOutcome("抓取失败：url 必须以 http:// 或 https:// 开头", true)
        }
        val request = try {
            Request.Builder()
                .url(cleaned)
                .header("User-Agent", USER_AGENT)
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
                )
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Sec-Ch-Ua", "\"Chromium\";v=\"132\", \"Not A(Brand\";v=\"99\", \"Google Chrome\";v=\"132\"")
                .header("Sec-Ch-Ua-Mobile", "?0")
                .header("Sec-Ch-Ua-Platform", "\"Windows\"")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .header("Sec-Fetch-User", "?1")
                .header("Upgrade-Insecure-Requests", "1")
                .get()
                .build()
        } catch (error: IllegalArgumentException) {
            return@withContext ToolOutcome("抓取失败：url 不合法（${error.message ?: "格式错误"}）", true)
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val reason = response.message.trim()
                    return@withContext ToolOutcome(
                        "抓取 $cleaned 失败：HTTP ${response.code}" + if (reason.isNotEmpty()) " $reason" else "",
                        true,
                    )
                }
                val body = response.body
                    ?: return@withContext ToolOutcome("抓取 $cleaned 失败：响应内容为空", true)
                val contentType = body.contentType()
                val bytes = readLimited(body.byteStream(), MAX_BODY_BYTES)
                val charset = runCatching { contentType?.charset() ?: Charsets.UTF_8 }
                    .getOrDefault(Charsets.UTF_8)
                val raw = String(bytes, charset)
                if (raw.indexOf('\u0000') >= 0) {
                    return@withContext ToolOutcome("抓取 $cleaned 失败：目标返回二进制内容，不是可读网页", true)
                }
                val finalUrl = response.request.url.toString()
                val output = if (format.trim().equals("html", ignoreCase = true)) {
                    raw
                } else {
                    extractReadableText(raw, finalUrl)
                }
                if (output.isBlank()) {
                    return@withContext ToolOutcome(
                        "抓取 $cleaned 失败：网页没有可读正文（可能需要登录、由脚本动态渲染或禁止抓取；可尝试 format=html）",
                        true,
                    )
                }
                val bounded = if (output.length > MAX_CHARS) {
                    output.take(MAX_CHARS) + "\n\n[网页内容超长，已截断]"
                } else {
                    output
                }
                ToolOutcome(bounded)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: SocketTimeoutException) {
            ToolOutcome("抓取 $cleaned 失败：请求超时（${READ_TIMEOUT_SECONDS} 秒内无响应）", true, runStatus = RunStatus.Timeout)
        } catch (error: UnknownHostException) {
            ToolOutcome("抓取 $cleaned 失败：无法解析主机名：$cleaned", true)
        } catch (error: SSLException) {
            ToolOutcome("抓取 $cleaned 失败：SSL/TLS 握手失败：${error.message ?: "未知原因"}", true)
        } catch (error: IOException) {
            ToolOutcome("抓取 $cleaned 失败：网络 I/O 异常：${error.message ?: "未知原因"}", true)
        } catch (error: Exception) {
            ToolOutcome("抓取 $cleaned 失败：${error.message ?: error.javaClass.simpleName}", true)
        }
    }

    fun extractReadableText(html: String, baseUrl: String): String {
        if (html.isBlank()) return ""
        return runCatching { WebPageParser.parse(html, baseUrl).text }.getOrDefault("")
    }

    private fun readLimited(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        input.use { stream ->
            while (total < maxBytes) {
                val want = minOf(buffer.size, maxBytes - total)
                val read = stream.read(buffer, 0, want)
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
        }
        return out.toByteArray()
    }
}