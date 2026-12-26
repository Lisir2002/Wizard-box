package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class WebSearchOptimizerTest {

    @Test
    fun 规范化URL去掉追踪参数并排序查询参数() {
        val canonical = WebSearchOptimizer.canonicalUrl(
            "https://Example.com/path/?utm_source=abc&b=2&a=1&gclid=x#section",
        )
        assertEquals("https://example.com/path?a=1&b=2", canonical)
        assertEquals("https://example.com/", WebSearchOptimizer.canonicalUrl("https://example.com"))
        assertEquals("example.com", WebSearchOptimizer.domainOf("https://www.example.com/a"))
    }

    @Test
    fun 复杂查询保留原查询并拆分互补子查询() {
        val queries = WebSearchOptimizer.buildQueries("上下文压缩工具有哪些阈值？如何手动触发压缩？")
        assertEquals(3, queries.size)
        assertEquals("上下文压缩工具有哪些阈值？如何手动触发压缩？", queries[0])
        assertTrue(queries.any { it.contains("阈值") })
        assertTrue(queries.any { it.contains("手动触发") })
        assertEquals(1, WebSearchOptimizer.buildQueries("Alpine PostgreSQL 安装").size)
    }

    @Test
    fun 多路结果按URL去重融合并优先相关性高的结果() {
        val list1 = listOf(
            WebSearchHit("无关结果", "https://other.com/a", "完全无关内容", source = "bing"),
            WebSearchHit("上下文压缩工具", "https://docs.example.com/compress?utm_source=x", "介绍阈值和摘要", source = "bing"),
        )
        val list2 = listOf(
            WebSearchHit("上下文压缩工具文档", "https://docs.example.com/compress/", "支持手动触发压缩工具", source = "bing"),
            WebSearchHit("另一个站点", "https://another.com/x", "上下文压缩和工具说明", source = "bing"),
        )
        val ranked = WebSearchOptimizer.rank("上下文压缩工具", listOf(list1, list2), 2, maxPerDomain = 1)
        assertEquals(2, ranked.size)
        assertEquals("https://docs.example.com/compress", WebSearchOptimizer.canonicalUrl(ranked[0].url))
        assertTrue(ranked[0].snippet.contains("阈值"))
        assertTrue(ranked[0].snippet.contains("手动触发"))
        assertTrue(ranked[1].url.contains("another.com"))
    }

    @Test
    fun 域名限制与搜索引擎自动选择() {
        assertEquals("github.com", WebSearchOptimizer.normalizeSite("https://GitHub.com/org/repo"))
        assertEquals("docs.python.org", WebSearchOptimizer.normalizeSite("docs.python.org"))
        assertNull(WebSearchOptimizer.normalizeSite("not a site"))
        assertEquals("查询 site:github.com", WebSearchOptimizer.applySite("查询", "github.com"))
        assertEquals("github", WebSearchOptimizer.detectEngine("auto", "找 GitHub 开源项目"))
        assertEquals("douyin", WebSearchOptimizer.detectEngine("auto", "抖音 美食视频"))
        assertEquals("bing", WebSearchOptimizer.detectEngine("auto", "今天的天气"))
        assertEquals("bing", WebSearchOptimizer.detectEngine("bing", "抖音 美食视频"))
    }

    @Test
    fun 必应跳转链接还原与RSS附加字段解析() {
        val target = "https://example.com/article?id=1"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(target.toByteArray())
        val redirect = "https://www.bing.com/ck/a?u=a1$encoded&other=1"
        assertEquals(target, WebSearchParser.unwrapBingRedirect(redirect))
        val xml = """
            <rss><channel><item>
              <title>标题</title><link>$redirect</link>
              <description>摘要</description><pubDate>Mon, 01 Jan 2026 00:00:00 GMT</pubDate>
            </item></channel></rss>
        """.trimIndent()
        val hits = WebSearchParser.parseBingRss(xml, 5)
        assertEquals(target, hits[0].url)
        assertEquals("Mon, 01 Jan 2026 00:00:00 GMT", hits[0].published)
        assertEquals("bing", hits[0].source)
    }

    @Test
    fun 网页正文提取去除脚本导航并挑选相关段落() {
        val html = """
            <html><head><script>alert('bad')</script><style>.ad{color:red}</style></head>
            <body>
              <nav>首页 登录 注册</nav>
              <p>今天天气不错，适合出门散步。</p>
              <p>上下文压缩工具会保留最近对话，并生成结构化摘要。</p>
              <p>PostgreSQL 向量数据库用于长期记忆检索。</p>
            </body></html>
        """.trimIndent()
        val excerpt = WebPageExtractor.extract(html, "上下文压缩 工具 阈值", maxPassages = 1, maxChars = 200)
        assertTrue(excerpt.contains("上下文压缩工具"))
        assertFalse(excerpt.contains("alert"))
        assertFalse(excerpt.contains("首页"))
        assertFalse(excerpt.contains("今天天气不错"))
    }

    @Test
    fun 显式补充查询与深度控制检索路数() {
        val explicit = WebSearchOptimizer.planQueries(
            "Android 后台应用被系统杀死怎么办",
            listOf("Android 后台 保活", "Doze 模式 白名单", "Android 后台 保活"),
            "balanced",
        )
        assertEquals(3, explicit.size)
        assertEquals("Android 后台应用被系统杀死怎么办", explicit[0])
        assertEquals(listOf("Android 后台 保活", "Doze 模式 白名单"), explicit.drop(1))
        assertEquals(1, WebSearchOptimizer.planQueries("Android 后台保活", emptyList(), "fast").size)
        val deep = WebSearchOptimizer.planQueries("2025年最值得关注的AI Agent开源项目有哪些？", emptyList(), "deep")
        assertTrue(deep.any { it == "2025年最值得关注的AI Agent开源项目" })
    }

    @Test
    fun 站点过滤支持子域名路径前缀与引擎查询提示() {
        assertEquals("docs.python.org/3/library", WebSearchOptimizer.normalizeSiteFilter("https://Docs.Python.org/3/library/"))
        assertTrue(WebSearchOptimizer.matchesSiteFilter("https://docs.python.org/3/library/re.html", "python.org"))
        assertTrue(WebSearchOptimizer.matchesSiteFilter("https://docs.python.org/3/library/re.html", "docs.python.org/3/library"))
        assertFalse(WebSearchOptimizer.matchesSiteFilter("https://docs.python.org/3/tutorial.html", "docs.python.org/3/library"))
        val hits = listOf(
            WebSearchHit("文档", "https://docs.python.org/3/library/re.html", "library"),
            WebSearchHit("教程", "https://docs.python.org/3/tutorial.html", "tutorial"),
            WebSearchHit("博客", "https://blog.python.org/post", "blog"),
            WebSearchHit("广告", "https://pinterest.com/pin/1", "pin"),
        )
        val filtered = WebSearchOptimizer.filterHitsBySites(
            hits,
            allowedSites = listOf("python.org"),
            excludeSites = listOf("docs.python.org/3/library", "pinterest.com"),
        )
        assertEquals(listOf("https://docs.python.org/3/tutorial.html", "https://blog.python.org/post"), filtered.map { it.url })
        assertEquals(
            "上下文 (site:python.org OR site:docs.python.org) -site:pinterest.com",
            WebSearchOptimizer.applySiteFilters("上下文", listOf("python.org", "docs.python.org"), listOf("pinterest.com")),
        )
    }

    @Test
    fun 发布时间解析规范化并按范围和新鲜度排序() {
        assertEquals(
            java.time.Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(),
            WebSearchOptimizer.parsePublishedMs("Mon, 01 Jan 2026 00:00:00 GMT"),
        )
        assertEquals("2026-01-02", WebSearchOptimizer.formatPublished("2026-01-02T03:04:05Z"))
        assertNull(WebSearchOptimizer.parseDateOnlyStart("2026-02-30"))
        val now = java.time.Instant.parse("2026-01-10T00:00:00Z").toEpochMilli()
        val oldHit = WebSearchHit("旧闻", "https://news.example.com/old", "春节 新闻", published = "2025-12-01", source = "bing")
        val recentHit = WebSearchHit("最新进展", "https://news.example.com/new", "春节 新闻", published = "2026-01-09", source = "bing")
        val undatedHit = WebSearchHit("无日期说明", "https://docs.example.com/note", "春节 新闻", source = "bing")
        val ranked = WebSearchOptimizer.rank(
            "春节 新闻",
            listOf(listOf(oldHit, recentHit, undatedHit)),
            5,
            options = WebSearchRankOptions(timeRange = "week", nowMs = now),
        )
        assertTrue(ranked.none { it.url.contains("/old") })
        assertEquals("https://news.example.com/new", ranked.first().url)
        assertEquals("2026-01-09", ranked.first().published)
        assertTrue(ranked.any { it.url.contains("/note") })

        val bounded = WebSearchOptimizer.rank(
            "春节 新闻",
            listOf(listOf(oldHit, recentHit, undatedHit)),
            5,
            options = WebSearchRankOptions(publishedAfter = "2026-01-05", publishedBefore = "2026-01-08", nowMs = now),
        )
        assertTrue(bounded.none { it.url.contains("/new") })
        assertTrue(bounded.none { it.url.contains("/old") })
        assertTrue(bounded.any { it.url.contains("/note") })
    }

    @Test
    fun 研究目标参与重排且不改变引用去重() {
        val plain = WebSearchHit("压缩工具", "https://docs.example.com/plain", "介绍一些基础用法和配置方法", source = "bing")
        val targeted = WebSearchHit("压缩工具", "https://docs.example.com/target", "说明手动触发阈值和摘要策略", source = "bing")
        val ranked = WebSearchOptimizer.rank(
            "压缩工具",
            listOf(listOf(plain), listOf(targeted)),
            2,
            options = WebSearchRankOptions(objective = "手动触发阈值"),
        )
        assertEquals("https://docs.example.com/target", ranked.first().url)
        assertEquals(2, ranked.size)
    }

    @Test
    fun 长中文问句改写为短语检索且保留原始查询() {
        assertEquals("\"个人博客\" 推荐", WebSearchOptimizer.bingFriendlyQuery("最近很火爆的个人博客"))
        assertEquals("\"个人博客\" 推荐", WebSearchOptimizer.bingFriendlyQuery("2026 值得关注的个人博客 推荐"))
        assertEquals("\"独立博客\" 推荐", WebSearchOptimizer.bingFriendlyQuery("国内独立博客 排行 热门 2025"))
        assertEquals("", WebSearchOptimizer.bingFriendlyQuery("小米 17 评测"))
        assertEquals("", WebSearchOptimizer.bingFriendlyQuery("Alpine PostgreSQL"))
        assertEquals(
            listOf("最近很火爆的个人博客", "\"个人博客\" 推荐"),
            WebSearchOptimizer.expandBingQueries(listOf("最近很火爆的个人博客")),
        )
    }

    @Test
    fun 仅命中首词的时效新闻不会盖过真正相关的旧结果() {
        val now = java.time.Instant.parse("2026-12-26T00:00:00Z").toEpochMilli()
        val noise = WebSearchHit(
            "中国新闻_央视网 (cctv.com)",
            "https://news.cctv.com/china/",
            "最近，某文物展在中国国家博物馆展出，近400件（套）回归文物集中亮相。",
            published = "2026-12-26",
            source = "bing",
        )
        val blog = WebSearchHit(
            "2026最值得关注的15个程序员个人博客 - 知乎",
            "https://www.zhihu.com/question/1",
            "推荐一些独立博客和个人博客，记录技术写作与生活。",
            published = "2026-01-01",
            source = "bing",
        )
        val blogList = WebSearchHit(
            "中文博客琅琊榜",
            "https://github.com/qianguyihao/blog-list",
            "收集优秀的个人博客与独立站点。",
            published = "2025-12-30",
            source = "bing",
        )
        val options = WebSearchRankOptions(
            timeRange = "year",
            alternateQueries = listOf("\"个人博客\" 推荐"),
            minTermCoverage = 0.12,
            nowMs = now,
        )
        val ranked = WebSearchOptimizer.rank(
            "最近很火爆的个人博客",
            listOf(listOf(noise, blogList), listOf(blog)),
            10,
            options = options,
        )
        assertTrue(ranked.none { it.url.contains("cctv.com") })
        assertEquals("https://www.zhihu.com/question/1", ranked.first().url)
        // 没有任何结果达到覆盖率门槛时仍保留原排序，避免静默返回空列表
        val onlyNoise = WebSearchOptimizer.rank("最近很火爆的个人博客", listOf(listOf(noise)), 10, options = options)
        assertEquals(1, onlyNoise.size)
    }

    @Test
    fun 必应移动页锚点包裹标题也能解析() {
        val html = """
            <ol>
              <li class="b_algo" data-id iid="SERP.1"><style>.x{color:red}</style>
                <div class="b_algoheader"><a href="https://www.zhihu.com/question/20404735"><h2>能否<strong>推荐</strong>一些独立<strong>博客</strong>？</h2></a></div>
                <div class="b_caption"><p class="b_lineclamp3">于我而言，写博客是因为我有话要说。</p></div>
              </li>
            </ol>
        """.trimIndent()
        val hits = WebSearchParser.parseBingHtml(html, 5)
        assertEquals(1, hits.size)
        assertEquals("https://www.zhihu.com/question/20404735", hits[0].url)
        assertTrue(hits[0].title.contains("推荐"))
        assertTrue(hits[0].snippet.contains("写博客"))
    }
}
