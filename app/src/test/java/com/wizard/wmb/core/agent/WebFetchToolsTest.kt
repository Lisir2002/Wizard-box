package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebFetchToolsTest {

    @Test
    fun 正文提取清理脚本导航并保留标题段落() {
        val html = """
            <html><head><title>测试页</title><style>body{color:red}</style></head>
            <body>
              <nav>导航菜单 不应该出现</nav>
              <h1>容器内搜索工具</h1>
              <p>第一段正文，介绍 web_fetch 如何提取网页内容。</p>
              <script>var hidden = "脚本内容";</script>
              <ul><li>要点一</li><li>要点二</li></ul>
              <footer>页脚版权</footer>
            </body></html>
        """.trimIndent()
        val text = WebPageExtractor.readableText(html)
        assertTrue(text.contains("# 容器内搜索工具"))
        assertTrue(text.contains("第一段正文"))
        assertTrue(text.contains("- 要点一"))
        assertFalse(text.contains("脚本内容"))
        assertFalse(text.contains("导航菜单"))
        assertFalse(text.contains("页脚版权"))
        assertFalse(text.contains("color:red"))
    }

    @Test
    fun 正文摘录按查询挑选相关段落() {
        val html = """
            <html><body>
              <p>今天天气晴朗适合出门散步。</p>
              <p>上下文压缩工具通常在上下文接近上限时触发，并把旧对话总结成摘要。</p>
              <p>另一段无关的娱乐新闻内容。</p>
            </body></html>
        """.trimIndent()
        val excerpt = WebPageExtractor.extract(html, "上下文压缩工具什么时候触发", maxPassages = 1, maxChars = 120)
        assertNotNull(excerpt)
        assertTrue(excerpt.contains("上下文压缩工具"))
        assertTrue(excerpt.length <= 120)
    }

    @Test
    fun 搜索服务配置只保留免密钥来源并归一化旧值() {
        val empty = SearchProviderConfig().normalized()
        assertEquals("auto", empty.primary)
        assertEquals("自动 · 必应", empty.primaryLabel())
        assertEquals("auto", SearchProviderConfig("unknown").normalized().primary)
        assertEquals("auto", SearchProviderConfig("searxng").normalized().primary)
        assertEquals("auto", SearchProviderConfig("tavily").normalized().primary)
        assertEquals("auto", SearchProviderConfig("bocha").normalized().primary)
        assertEquals("bing", SearchProviderConfig("bing").normalized().primary)
        assertEquals("必应", SearchProviderConfig.labelOf("bing"))
        assertEquals("GitHub", SearchProviderConfig.labelOf("github"))
        assertEquals(listOf("auto", "bing"), SearchProviderConfig.PRIMARY_OPTIONS)
    }

    @Test
    fun 主内容区块优先排除侧栏与页脚杂项() {
        val articleText = "这是一段足够长的主内容，用来验证页面存在 article 区块时会优先保留文章正文，而不是把侧栏推荐和页面底部导航一起塞进上下文。" +
            "文章继续补充搜索工具与网页阅读的设计细节，确保正文长度超过主内容阈值，避免回退到整页 HTML。"
        val html = """
            <html><body>
              <div class="sidebar">侧栏广告位：热门排行榜</div>
              <article><h1>搜索阅读设计</h1><p>$articleText</p></article>
              <footer>页脚版权信息</footer>
            </body></html>
        """.trimIndent()
        val text = WebPageExtractor.readableText(html)
        assertTrue(text.contains("# 搜索阅读设计"))
        assertTrue(text.contains("主内容"))
        assertFalse(text.contains("侧栏广告位"))
        assertFalse(text.contains("页脚版权"))
    }

    @Test
    fun 可读文本保留代码块表格与引用结构() {
        val html = """
            <html><body>
              <h2>示例</h2>
              <pre><code>fun main() {
  println("hi")
}</code></pre>
              <table><tr><th>名称</th><th>值</th></tr><tr><td>阈值</td><td>80%</td></tr></table>
              <blockquote>引用内容需要保留</blockquote>
            </body></html>
        """.trimIndent()
        val text = WebPageExtractor.readableText(html)
        assertTrue(text.contains("```"))
        assertTrue(text.contains("fun main() {"))
        assertTrue(text.contains("  println(\"hi\")"))
        assertTrue(text.contains("| 名称 | 值 |"))
        assertTrue(text.contains("| --- | --- |"))
        assertTrue(text.contains("> 引用内容需要保留"))
    }

    @Test
    fun 章节标题作为相关摘录的上下文() {
        val html = """
            <html><body>
              <h2>手动触发</h2>
              <p>在设置页点击立即压缩即可手动触发上下文压缩，并写入结构化摘要。</p>
              <h2>阈值配置</h2>
              <p>当上下文占用超过百分之八十时自动触发压缩，保留最近对话和关键结论。</p>
            </body></html>
        """.trimIndent()
        val excerpt = WebPageExtractor.extract(html, "手动触发压缩", maxPassages = 1, maxChars = 200)
        assertTrue(excerpt.contains("【手动触发】"))
        assertTrue(excerpt.contains("手动触发上下文压缩"))
    }
}
