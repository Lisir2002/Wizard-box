package com.wizard.wmb.core.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParallelWebSearchClientTest {

    private fun payload(results: List<JSONObject> = defaultResults(), warnings: String? = "partial timeout"): JSONObject {
        val obj = JSONObject()
            .put("search_id", "search_123")
            .put("results", JSONArray(results))
            .put("session_id", ParallelWebSearchClient.SESSION_ID)
            .put("usage", JSONArray().put(JSONObject().put("name", "search").put("count", results.size)))
        if (warnings != null) obj.put("warnings", warnings) else obj.put("warnings", JSONObject.NULL)
        return obj
    }

    private fun defaultResults(): List<JSONObject> = listOf(
        JSONObject()
            .put("url", "https://example.com/a")
            .put("title", "Example A")
            .put("publish_date", "2026-12-29")
            .put("excerpts", JSONArray().put("first excerpt").put("second excerpt")),
        JSONObject()
            .put("url", "https://example.com/b")
            .put("title", "Example B")
            .put("publish_date", JSONObject.NULL)
            .put("excerpts", JSONArray().put("another excerpt")),
    )

    private fun rpcEnvelope(text: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", 1)
        .put(
            "result",
            JSONObject().put(
                "content",
                JSONArray().put(JSONObject().put("type", "text").put("text", text)),
            ),
        )

    @Test
    fun 请求体遵循Parallel公开MCP格式且不含任何密钥() {
        val body = JSONObject(ParallelWebSearchClient.buildRequestBody("Kotlin 搜索工具"))
        assertEquals("2.0", body.getString("jsonrpc"))
        assertEquals("tools/call", body.getString("method"))
        val params = body.getJSONObject("params")
        assertEquals("web_search", params.getString("name"))
        val arguments = params.getJSONObject("arguments")
        assertEquals("Kotlin 搜索工具", arguments.getString("objective"))
        assertEquals("Kotlin 搜索工具", arguments.getJSONArray("search_queries").getString(0))
        assertEquals(ParallelWebSearchClient.SESSION_ID, arguments.getString("session_id"))
        val raw = body.toString().lowercase()
        assertFalse("请求体不应包含 API Key 或授权字段", raw.contains("api_key") || raw.contains("authorization"))
    }

    @Test
    fun 解析普通JSON与SSE两种MCP响应() {
        val data = payload().toString()
        val rpc = rpcEnvelope(data)
        assertEquals(data, ParallelWebSearchClient.parseMcpResponse(rpc.toString()))
        val sse = "event: message\ndata: ${rpc.toString()}\n\n"
        assertEquals(data, ParallelWebSearchClient.parseMcpResponse(sse))
    }

    @Test
    fun 结构化结果保留标题链接日期摘录并兼容null字段() {
        val response = ParallelWebSearchClient.parseResultPayload(payload().toString())
        assertEquals("search_123", response.searchId)
        assertEquals(2, response.results.size)
        val first = response.results[0]
        assertEquals("Example A", first.title)
        assertEquals("https://example.com/a", first.url)
        assertEquals("2026-12-29", first.publishDate)
        assertEquals(listOf("first excerpt", "second excerpt"), first.excerpts)
        val second = response.results[1]
        assertEquals("", second.publishDate)
        assertEquals("partial timeout", response.warnings)
        assertEquals(listOf("search=2"), response.usage)
    }

    @Test
    fun 格式化输出可直接被现有搜索卡片解析() {
        val response = ParallelWebSearchClient.parseResultPayload(payload().toString())
        val text = ParallelWebSearchClient.formatForModel(response, "test query")
        assertTrue(text.contains("Parallel 搜索返回 2 条结果"))
        assertTrue(text.contains("警告：partial timeout"))
        assertTrue(text.contains("[1] Example A"))
        assertTrue(text.contains("https://example.com/a"))
        assertTrue(text.contains("来源 Parallel"))
        assertTrue(text.contains("时间 2026-12-29"))
        assertTrue(text.contains("first excerpt second excerpt"))
        val cards = WebSearchResultParser.parse(text)
        assertTrue("搜索结果应能解析为卡片", cards != null)
        assertEquals(2, cards!!.items.size)
        assertEquals("Example A", cards.items[0].title)
        assertEquals("example.com", cards.items[0].domain)
        assertEquals("Parallel", cards.items[0].source)
        assertTrue(cards.summary.contains("Parallel 搜索返回 2 条结果"))
    }

    @Test
    fun 空结果返回明确提示而非伪造内容() {
        val empty = ParallelSearchResponse()
        val text = ParallelWebSearchClient.formatForModel(empty, "不存在关键词")
        assertEquals("未找到关于「不存在关键词」的搜索结果，请更换关键词重试。", text)
    }

    @Test
    fun 非结构化文本原样保留() {
        val raw = "服务返回了纯文本结果，没有 results 数组"
        val response = ParallelWebSearchClient.parseResultPayload(raw)
        assertTrue(response.results.isEmpty())
        assertEquals(raw, response.rawText)
        assertEquals(raw, ParallelWebSearchClient.formatForModel(response, "q"))
    }

    @Test
    fun RPC错误信息可被提取用于明确报错() {
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("error", JSONObject().put("code", -32000).put("message", "rate limited"))
        assertEquals("rate limited", ParallelWebSearchClient.parseRpcError(body.toString()))
        assertEquals("", ParallelWebSearchClient.parseMcpResponse(body.toString()).orEmpty())
    }

    @Test
    fun 网页搜索空结果不会进入工具结果缓存() {
        val cache = ToolResultCache()
        val args = JSONObject().put("query", "不存在关键词")
        val outcome = ToolOutcome("未找到关于「不存在关键词」的搜索结果，请更换关键词重试。")
        cache.put("scope", "web_search", args, outcome)
        assertEquals(0, cache.size())
    }
}