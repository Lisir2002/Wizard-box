package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchFormatterTest {

    @Test
    fun 格式化输出带编号摘要与相关摘录() {
        val hit = WebSearchHit(
            title = "搜索工具设计",
            url = "https://example.com/search",
            snippet = "介绍查询规划与上下文预算",
            source = "bing",
            published = "2026-01-02",
        )
        val text = WebSearchFormatter.formatHits(
            listOf(hit),
            mapOf(0 to "这是与问题最相关的正文片段。"),
            maxChars = 2_000,
        )
        assertTrue(text.startsWith("[1] 搜索工具设计"))
        assertTrue(text.contains("https://example.com/search"))
        assertTrue(text.contains("时间 2026-01-02"))
        assertTrue(text.contains("摘要: 介绍查询规划与上下文预算"))
        assertTrue(text.contains("正文摘录: 这是与问题最相关的正文片段。"))
    }

    @Test
    fun 上下文预算不足时整条省略并保留靠前结果() {
        val hits = (1..6).map { index ->
            WebSearchHit(
                title = "结果 $index " + "标题".repeat(10),
                url = "https://example.com/$index",
                snippet = "摘要内容".repeat(20),
                source = "bing",
            )
        }
        val text = WebSearchFormatter.formatHits(hits, emptyMap(), maxChars = 900)
        assertTrue(text.length <= 900)
        assertTrue(text.startsWith("[1] 结果 1"))
        assertTrue(text.contains("https://example.com/1"))
        assertTrue(text.contains("省略其余"))
        assertTrue(text.contains("max_chars=900"))
        assertTrue(text.contains("[2]") || text.contains("[3]") || text.contains("[4]"))
    }

    @Test
    fun 输入为空时不输出残留格式() {
        assertEquals("", WebSearchFormatter.formatHits(emptyList(), emptyMap(), 2_000))
    }
}
