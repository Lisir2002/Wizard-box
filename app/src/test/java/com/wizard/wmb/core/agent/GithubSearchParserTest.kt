package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GithubSearchParserTest {

    // —— REST：仓库搜索 ——

    @Test
    fun 解析仓库搜索REST结果() {
        val json = """
            {
              "total_count": 2,
              "items": [
                {
                  "full_name": "acme/tool",
                  "html_url": "https://github.com/acme/tool",
                  "description": "命令行工具",
                  "stargazers_count": 1234,
                  "forks_count": 56,
                  "language": "Kotlin",
                  "updated_at": "2026-01-02T03:04:05Z"
                }
              ]
            }
        """.trimIndent()
        val result = GithubSearchParser.parseRepositorySearchApi(json, 5)
        assertTrue(result.parsed)
        assertFalse(result.rateLimited)
        assertEquals(1, result.items.size)
        val candidate = result.items.first()
        assertEquals("acme/tool", candidate.hit.title)
        assertEquals(1234, candidate.stars)
        assertEquals(56, candidate.forks)
        assertEquals("Kotlin", candidate.language)
        assertEquals("命令行工具", candidate.description)
        assertEquals("2026-01-02", candidate.hit.published)
        assertEquals("github-api", candidate.hit.source)
    }

    @Test
    fun 仓库搜索空items视为已解析空结果() {
        val result = GithubSearchParser.parseRepositorySearchApi("""{"total_count":0,"items":[]}""", 5)
        assertTrue(result.parsed)
        assertEquals(0, result.items.size)
    }

    @Test
    fun 限流响应标记rateLimited() {
        val result = GithubSearchParser.parseRepositorySearchApi(
            """{"message":"API rate limit exceeded for 1.2.3.4","documentation_url":"https://docs.github.com"}""",
            5,
        )
        assertFalse(result.parsed)
        assertTrue(result.rateLimited)
        assertTrue(result.error.contains("rate limit"))
    }

    @Test
    fun 其他REST错误不标记限流() {
        val result = GithubSearchParser.parseRepositorySearchApi("""{"message":"Bad credentials"}""", 5)
        assertFalse(result.parsed)
        assertFalse(result.rateLimited)
        assertEquals("Bad credentials", result.error)
    }

    @Test
    fun `畸形REST JSON不抛异常`() {
        val result = GithubSearchParser.parseRepositorySearchApi("not a json {{{", 5)
        assertFalse(result.parsed)
        assertTrue(result.error.isNotBlank())
    }

    // —— REST：用户搜索 / 单对象 ——

    @Test
    fun 解析用户搜索REST结果() {
        val json = """
            {"items":[{"login":"octocat","html_url":"https://github.com/octocat","type":"User"}]}
        """.trimIndent()
        val result = GithubSearchParser.parseUserSearchApi(json, 5)
        assertTrue(result.parsed)
        assertEquals(1, result.items.size)
        assertEquals("octocat", result.items.first().hit.title)
        assertEquals("https://github.com/octocat", result.items.first().hit.url)
    }

    @Test
    fun 解析用户单对象profile并标记exact() {
        val json = """
            {
              "login":"octocat","html_url":"https://github.com/octocat",
              "name":"The Octocat","bio":"GitHub 吉祥物",
              "followers": 4200, "public_repos": 31
            }
        """.trimIndent()
        val result = GithubSearchParser.parseUserProfileApi(json)
        assertTrue(result.parsed)
        assertTrue(result.items.first().exact)
        assertEquals(4200, result.items.first().followers)
        assertTrue(result.items.first().hit.snippet.contains("4200"))
        assertTrue(result.items.first().hit.snippet.contains("吉祥物"))
    }

    @Test
    fun 解析仓库单对象profile并标记exact() {
        val json = """
            {
              "full_name":"acme/tool","html_url":"https://github.com/acme/tool",
              "description":"desc","stargazers_count": 88, "forks_count": 9,
              "language":"Rust","updated_at":"2026-03-04T05:06:07Z"
            }
        """.trimIndent()
        val result = GithubSearchParser.parseRepositoryProfileApi(json)
        assertTrue(result.parsed)
        assertTrue(result.items.first().exact)
        assertEquals(88, result.items.first().stars)
    }

    // —— 网页 SSR：仓库 ——

    @Test
    fun 解析仓库网页SSR内嵌结果() {
        val html = """
            <html><body><script type="application/json" data-target="react-app.embeddedData">{
              "payload": {"blackbirdSearchRoute": {
                "results": [
                  {
                    "id": "1",
                    "followers": 17,
                    "hl_name": "2694199949/xiaobaicai_NewMimicry",
                    "hl_trunc_description": "小白菜<em>新</em>拟态个人主页",
                    "language": "PHP",
                    "repo": {"repository": {"name": "xiaobaicai_NewMimicry", "owner_login": "2694199949", "updated_at": "2026-11-28T23:34:05.000Z", "description": "小白菜新拟态个人主页"}}
                  }
                ],
                "result_count": 26
              }}
            }</script></body></html>
        """.trimIndent()
        val candidates = GithubSearchParser.parseRepositorySearchHtml(html, 5)
        assertEquals(1, candidates.size)
        val candidate = candidates.first()
        assertEquals("2694199949/xiaobaicai_NewMimicry", candidate.hit.title)
        assertEquals("https://github.com/2694199949/xiaobaicai_NewMimicry", candidate.hit.url)
        assertEquals(17, candidate.stars)
        assertEquals("PHP", candidate.language)
        assertTrue(candidate.description.contains("新拟态"))
        assertEquals("2026-11-28", candidate.hit.published)
        assertEquals("github-web", candidate.hit.source)
    }

    // —— 网页 SSR：代码（自造嵌套 embeddedData 夹具） ——

    @Test
    fun 解析代码网页嵌套embeddedData并去重() {
        val html = """
            <html><body><script type="application/json" data-target="react-app.embeddedData">{
              "payload": {"blackbirdSearchRoute": {"results": [
                {"repo_nwo": "acme/tool", "path": "src/main.rs", "hl_path": "src/main.rs", "hl_trunc_description": "main entry"},
                {"repository": {"name_with_owner": "foo/bar"}, "path": "lib/lib.rs", "description": "lib 入口"},
                {"repo_nwo": "acme/tool", "path": "src/main.rs", "hl_path": "src/main.rs", "hl_trunc_description": "重复条目"}
              ]}}
            }</script></body></html>
        """.trimIndent()
        val candidates = GithubSearchParser.parseCodeSearchHtml(html, 10)
        assertEquals(2, candidates.size)
        val first = candidates.first()
        assertEquals("acme/tool/src/main.rs", first.hit.title)
        assertEquals("https://github.com/acme/tool/blob/HEAD/src/main.rs", first.hit.url)
        assertEquals("github-code", first.hit.source)
        val second = candidates.last()
        assertEquals("foo/bar/lib/lib.rs", second.hit.title)
        assertEquals("https://github.com/foo/bar/blob/HEAD/lib/lib.rs", second.hit.url)
    }

    @Test
    fun 代码网页embeddedData缺失时用纯HTML锚点兜底() {
        val html = """
            <html><body>
              <a href="https://github.com/acme/tool/blob/main/src/main.rs">main.rs</a>
              <a href="https://github.com/foo/bar/blob/v1.2/lib/lib.rs">lib.rs</a>
              <a href="https://github.com/issues/123">issue</a>
            </body></html>
        """.trimIndent()
        val candidates = GithubSearchParser.parseCodeSearchHtml(html, 10)
        assertEquals(2, candidates.size)
        assertEquals("https://github.com/acme/tool/blob/main/src/main.rs", candidates[0].hit.url)
        assertTrue(candidates[1].hit.url.contains("foo/bar/blob/v1.2/lib/lib.rs"))
    }

    // —— 登录态 / 单仓库 / 单用户网页兜底 ——

    @Test
    fun `解析meta登录名与data-login`() {
        assertEquals("octocat", GithubSearchParser.parseGithubLoginFromHtml(
            "<meta name=\"user-login\" content=\"octocat\">",
        ))
        assertEquals("octocat", GithubSearchParser.parseGithubLoginFromHtml(
            "<div data-login=\"octocat\">",
        ))
        assertEquals("", GithubSearchParser.parseGithubLoginFromHtml("<html>无登录信息</html>"))
    }

    @Test
    fun 识别GitHub登录页() {
        assertTrue(GithubSearchParser.isGithubSignInPage("<title>Sign in to GitHub · GitHub</title>"))
        assertTrue(GithubSearchParser.isGithubSignInPage(
            "<form id=\"login\"><input name=\"login\"><input type=\"password\" name=\"password\"></form>",
        ))
        assertFalse(GithubSearchParser.isGithubSignInPage("<html><title>GitHub</title><div>仓库列表</div></html>"))
    }

    @Test
    fun 解析单仓库网页兜底() {
        val html = """
            <html><head>
              <meta property="og:title" content="acme/tool">
              <meta property="og:description" content="命令行工具说明">
              <span aria-label="1.2k starred this repository">1.2k</span>
            </head></html>
        """.trimIndent()
        val candidate = GithubSearchParser.parseRepositoryHtmlPage(html, "acme/tool")
        assertNotNull(candidate)
        assertTrue(candidate!!.exact)
        assertEquals("acme/tool", candidate.hit.title)
        assertTrue(candidate.description.contains("命令行工具"))
        assertEquals(1200, candidate.stars)
    }

    @Test
    fun 单仓库网页缺少可识别信息返回null() {
        assertNull(GithubSearchParser.parseRepositoryHtmlPage("<html><body>空白页面</body></html>", "x/y"))
    }

    @Test
    fun 解析单用户网页兜底() {
        val html = """
            <html><head>
              <meta property="og:title" content="The Octocat">
              <meta property="og:description" content="GitHub 吉祥物">
              <span>4,200 followers</span>
            </head></html>
        """.trimIndent()
        val candidate = GithubSearchParser.parseUserHtmlPage(html, "octocat")
        assertNotNull(candidate)
        assertTrue(candidate!!.exact)
        assertEquals(4200, candidate.followers)
        assertEquals("https://github.com/octocat", candidate.hit.url)
    }

    @Test
    fun 所有parser对畸形HTML与空输入不崩() {
        assertTrue(GithubSearchParser.parseRepositorySearchHtml("", 5).isEmpty())
        assertTrue(GithubSearchParser.parseUserSearchHtml("<html>broken", 5).isEmpty())
        assertTrue(GithubSearchParser.parseCodeSearchHtml("{not json}", 5).isEmpty())
        assertFalse(GithubSearchParser.isGithubSignInPage(""))
        assertEquals("", GithubSearchParser.parseGithubLoginFromHtml(""))
        assertNull(GithubSearchParser.parseUserHtmlPage("", "octocat"))
        assertTrue(GithubSearchParser.parseRepositorySearchApi("", 5).error.isNotBlank())
        assertFalse(GithubSearchParser.parseRepositorySearchApi("", 5).parsed)
    }
}
