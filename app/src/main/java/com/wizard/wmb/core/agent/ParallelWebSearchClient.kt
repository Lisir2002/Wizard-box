package com.wizard.wmb.core.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** 单条网页搜索结果，字段与 Parallel 公共搜索接口返回保持一致。 */
data class ParallelSearchItem(
    val title: String,
    val url: String,
    val publishDate: String,
    val excerpts: List<String>,
)

/** 一次网页搜索的完整结果。 */
data class ParallelSearchResponse(
    val searchId: String = "",
    val results: List<ParallelSearchItem> = emptyList(),
    val warnings: String = "",
    val usage: List<String> = emptyList(),
    val sessionId: String = "",
    val rawText: String = "",
)

class ParallelSearchException(message: String) : Exception(message)

/**
 * 网页搜索客户端：复用与 AiCode / opencode 一致的 Parallel AI 公开 MCP 接口，无需 API Key。
 *
 * 只保留单 query 参数，请求与解析都在宿主侧完成，不经过容器 DoH/curl，
 * 返回结构化结果后交给 [formatForModel] 转成模型易读、卡片可解析的编号证据列表。
 */
object ParallelWebSearchClient {

    const val ENDPOINT = "https://search.parallel.ai/mcp"
    const val SESSION_ID = "wizard-android"
    const val USER_AGENT = "WizardMagicBox/0.0.1-alpha1"

    private const val CONNECT_TIMEOUT_SECONDS = 15L
    private const val READ_TIMEOUT_SECONDS = 30L
    private const val CALL_TIMEOUT_SECONDS = 45L
    private const val MAX_EXCERPT_CHARS = 1_400
    private const val MODEL_OUTPUT_BUDGET = 12_000

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    fun buildRequestBody(query: String): String {
        val arguments = JSONObject()
            .put("objective", query)
            .put("search_queries", JSONArray().put(query))
            .put("session_id", SESSION_ID)
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "web_search")
                    .put("arguments", arguments),
            )
            .toString()
    }

    suspend fun search(
        query: String,
        httpClient: OkHttpClient = client,
    ): ParallelSearchResponse = withContext(Dispatchers.IO) {
        val cleaned = query.replace(Regex("\\s+"), " ").trim()
        if (cleaned.isEmpty()) throw ParallelSearchException("缺少必需参数：query")

        val request = try {
            Request.Builder()
                .url(ENDPOINT)
                .header("Accept", "application/json, text/event-stream")
                .header("User-Agent", USER_AGENT)
                .post(buildRequestBody(cleaned).toRequestBody("application/json".toMediaType()))
                .build()
        } catch (error: IllegalArgumentException) {
            throw ParallelSearchException("查询内容不合法：${error.message ?: "未知原因"}")
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw ParallelSearchException("网络搜索失败（HTTP ${response.code}）")
                }
                val mcpText = parseMcpResponse(bodyText)
                if (mcpText.isNullOrBlank()) {
                    val rpcError = parseRpcError(bodyText)
                    if (rpcError.isNotBlank()) throw ParallelSearchException("搜索失败：$rpcError")
                    return@withContext ParallelSearchResponse()
                }
                parseResultPayload(mcpText)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: ParallelSearchException) {
            throw error
        } catch (error: Exception) {
            throw ParallelSearchException(humanizeNetworkError(error))
        }
    }

    /** 把结构化结果整理成模型易读、现有搜索卡片可解析的编号文本。 */
    fun formatForModel(
        response: ParallelSearchResponse,
        query: String,
        maxChars: Int = MODEL_OUTPUT_BUDGET,
    ): String {
        if (response.results.isEmpty()) {
            val raw = response.rawText.trim()
            return if (raw.isNotEmpty()) {
                raw.take(maxChars)
            } else {
                "未找到关于「$query」的搜索结果，请更换关键词重试。"
            }
        }
        val hits = response.results.mapIndexedNotNull { _, item ->
            val excerpt = item.excerpts
                .map { it.replace(Regex("\\s+"), " ").trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
            val snippet = if (excerpt.length > MAX_EXCERPT_CHARS) {
                excerpt.take(MAX_EXCERPT_CHARS).trimEnd() + "…"
            } else {
                excerpt
            }
            if (item.url.isBlank() && item.title.isBlank()) return@mapIndexedNotNull null
            WebSearchHit(
                title = item.title.ifBlank { item.url },
                url = item.url,
                snippet = snippet,
                source = "Parallel",
                published = item.publishDate,
            )
        }
        if (hits.isEmpty()) {
            val raw = response.rawText.trim()
            return if (raw.isNotEmpty()) raw.take(maxChars) else "未找到关于「$query」的搜索结果，请更换关键词重试。"
        }
        val header = buildString {
            append("Parallel 搜索返回 ").append(hits.size).append(" 条结果")
            if (response.warnings.isNotBlank()) {
                append("（警告：").append(response.warnings.replace(Regex("\\s+"), " ").take(180)).append("）")
            }
        }
        val budget = (maxChars - header.length - 4).coerceAtLeast(2_000)
        val formatted = WebSearchFormatter.formatHits(hits, maxChars = budget)
        return (header + "\n\n" + formatted).trim()
    }

    /** 兼容普通 JSON 与 SSE（text/event-stream）两种 MCP 响应格式。 */
    fun parseMcpResponse(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            val direct = runCatching { JSONObject(trimmed) }.getOrNull()
            if (direct != null) {
                val text = extractContentText(direct)
                if (!text.isNullOrBlank()) return text
            }
        }
        val data = StringBuilder()
        fun flush(): String? {
            if (data.isEmpty()) return null
            val payload = data.toString().trim()
            data.setLength(0)
            if (payload.isEmpty() || payload == "[DONE]") return null
            val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return null
            return extractContentText(obj)
        }
        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.isEmpty() -> flush()?.let { if (it.isNotBlank()) return it }
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix("data:").trimStart())
                }
                line.startsWith("{") -> {
                    val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    val text = extractContentText(obj)
                    if (!text.isNullOrBlank()) return text
                }
            }
        }
        flush()?.let { if (it.isNotBlank()) return it }
        return null
    }

    private fun extractContentText(root: JSONObject): String? {
        val result = root.optJSONObject("result") ?: return null
        val content = result.optJSONArray("content") ?: return null
        val first = content.optJSONObject(0) ?: return null
        return first.stringOrEmpty("text").ifBlank { null }
    }

    fun parseRpcError(body: String): String {
        val obj = runCatching { JSONObject(body.trim()) }.getOrNull() ?: return ""
        val error = obj.optJSONObject("error") ?: return ""
        return error.stringOrEmpty("message").ifBlank { error.toString().take(300) }
    }

    fun parseResultPayload(raw: String): ParallelSearchResponse {
        val text = raw.trim()
        val obj = runCatching { JSONObject(text) }.getOrNull()
        if (obj == null || obj.opt("results") !is JSONArray) {
            return ParallelSearchResponse(rawText = text)
        }
        val resultsArray = obj.optJSONArray("results") ?: JSONArray()
        val results = mutableListOf<ParallelSearchItem>()
        for (index in 0 until resultsArray.length()) {
            val item = resultsArray.optJSONObject(index) ?: continue
            val url = item.stringOrEmpty("url")
            val title = item.stringOrEmpty("title")
            if (url.isBlank() && title.isBlank()) continue
            val excerpts = mutableListOf<String>()
            val excerptsArray = item.optJSONArray("excerpts")
            if (excerptsArray != null) {
                for (i in 0 until excerptsArray.length()) {
                    val excerpt = excerptsArray.optString(i).trim()
                    if (excerpt.isNotEmpty() && excerpt != "null") excerpts += excerpt
                }
            }
            results += ParallelSearchItem(
                title = title,
                url = url,
                publishDate = item.stringOrEmpty("publish_date"),
                excerpts = excerpts,
            )
        }
        val usage = mutableListOf<String>()
        val usageArray = obj.optJSONArray("usage")
        if (usageArray != null) {
            for (i in 0 until usageArray.length()) {
                val entry = usageArray.optJSONObject(i) ?: continue
                val name = entry.stringOrEmpty("name").ifBlank { "usage" }
                val count = entry.optString("count").ifBlank { "?" }
                usage += "$name=$count"
            }
        }
        return ParallelSearchResponse(
            searchId = obj.stringOrEmpty("search_id"),
            results = results,
            warnings = obj.stringOrEmpty("warnings"),
            usage = usage,
            sessionId = obj.stringOrEmpty("session_id"),
            rawText = text,
        )
    }

    private fun JSONObject.stringOrEmpty(key: String): String {
        val value = opt(key) ?: return ""
        return when (value) {
            JSONObject.NULL -> ""
            is String -> value.trim()
            else -> value.toString().trim()
        }
    }

    private fun humanizeNetworkError(error: Exception): String = when (error) {
        is UnknownHostException -> "无法解析搜索服务域名（search.parallel.ai），请检查网络后重试"
        is SocketTimeoutException -> "搜索请求超时，请稍后重试"
        is IOException -> "搜索网络异常：${error.message ?: "未知原因"}"
        else -> "搜索失败：${error.message ?: error.javaClass.simpleName}"
    }
}