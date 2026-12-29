package com.wizard.wmb.core.agent

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HostWebFetcherTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder().build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun 默认提取正文并清理脚本与导航噪声() = runBlocking {
        val article = "这是一篇足够长的测试文章，用来验证宿主直连抓取网页后可以正确提取可读正文，而不是把导航和脚本一起塞进上下文。"
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .setBody(
                    """
                    <html><head><title>测试文章</title><style>.x{color:red}</style></head>
                    <body>
                      <nav>导航菜单噪声</nav>
                      <article><h1>标题</h1><p>$article</p></article>
                      <script>window.__noise__ = 1</script>
                      <footer>页脚版权噪声</footer>
                    </body></html>
                    """.trimIndent(),
                ),
        )
        val url = server.url("/article").toString()
        val outcome = HostWebFetcher.fetch(url, "text", client)
        assertFalse(outcome.isError)
        assertTrue(outcome.output.contains("这是一篇足够长的测试文章"))
        assertTrue(outcome.output.contains("标题"))
        assertFalse(outcome.output.contains("window.__noise__"))
        assertFalse(outcome.output.contains("导航菜单噪声"))
        assertFalse(outcome.output.contains("页脚版权噪声"))
    }

    @Test
    fun html格式返回原始源码() = runBlocking {
        val html = "<html><body><script>noise()</script><p>原始 HTML 正文</p></body></html>"
        server.enqueue(MockResponse().addHeader("Content-Type", "text/html").setBody(html))
        val outcome = HostWebFetcher.fetch(server.url("/raw").toString(), "html", client)
        assertFalse(outcome.isError)
        assertTrue(outcome.output.contains("<script>noise()</script>"))
        assertTrue(outcome.output.contains("原始 HTML 正文"))
    }

    @Test
    fun HTTP错误返回真实状态码() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("service unavailable"))
        val outcome = HostWebFetcher.fetch(server.url("/fail").toString(), "text", client)
        assertTrue(outcome.isError)
        assertTrue(outcome.output.contains("HTTP 503"))
    }

    @Test
    fun 非HTTP地址直接拒绝() = runBlocking {
        val outcome = HostWebFetcher.fetch("file:///etc/passwd", "text", client)
        assertTrue(outcome.isError)
        assertTrue(outcome.output.contains("http:// 或 https://"))
    }

    @Test
    fun 二进制内容不会被当作文本返回() = runBlocking {
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/octet-stream")
                .setBody(okio.Buffer().write(byteArrayOf(0x50, 0x4b, 0x00, 0x01, 0x02))),
        )
        val outcome = HostWebFetcher.fetch(server.url("/bin").toString(), "text", client)
        assertTrue(outcome.isError)
        assertTrue(outcome.output.contains("二进制"))
    }

    @Test
    fun 无正文页面给出可操作提示() = runBlocking {
        server.enqueue(MockResponse().addHeader("Content-Type", "text/html").setBody("<html><body></body></html>"))
        val outcome = HostWebFetcher.fetch(server.url("/empty").toString(), "text", client)
        assertTrue(outcome.isError)
        assertTrue(outcome.output.contains("format=html"))
    }
}