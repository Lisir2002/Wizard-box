package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GithubSearchOptimizerTest {

    private fun repo(
        title: String,
        url: String,
        description: String,
        stars: Int,
        updatedAt: String = "",
        index: Int,
    ) = GithubCandidate(
        hit = WebSearchHit(title = title, url = url, snippet = description, source = "github-web", published = updatedAt.take(10)),
        stars = stars,
        description = description,
        updatedAt = updatedAt,
        orderIndex = index,
    )

    private fun user(login: String, followers: Int, index: Int, exact: Boolean = false) = GithubCandidate(
        hit = WebSearchHit(title = login, url = "https://github.com/$login", snippet = "GitHub 用户", source = "github-web"),
        followers = followers,
        orderIndex = index,
        exact = exact,
    )

    @Test
    fun 默认排序词面相关优先于纯高星() {
        val candidates = listOf(
            repo("other/tool", "https://github.com/other/tool", "完全无关的命令行工具", 5000, "2020-01-01T00:00:00Z", 0),
            repo("foo/mimicry-home", "https://github.com/foo/mimicry-home", "新拟态个人主页", 10, "2026-12-20T00:00:00Z", 1),
        )
        val hits = GithubSearchOptimizer.rankRepositories("新拟态 个人主页", candidates, 10, forceStars = false)
        assertEquals("foo/mimicry-home", hits.first().title)
    }

    @Test
    fun 强制高星严格按stars降序不被词面打乱() {
        val candidates = listOf(
            repo("other/tool", "https://github.com/other/tool", "完全无关", 5000, "2026-12-20T00:00:00Z", 0),
            repo("foo/mimicry-home", "https://github.com/foo/mimicry-home", "新拟态个人主页", 10, "2020-01-01T00:00:00Z", 1),
        )
        val hits = GithubSearchOptimizer.rankRepositories("新拟态 个人主页", candidates, 10, forceStars = true)
        assertEquals("other/tool", hits.first().title)
        assertEquals(5000, candidates[0].stars)
    }

    @Test
    fun 强制高星并列按更新时间降序保持原始顺序() {
        val candidates = listOf(
            repo("a/old", "https://github.com/a/old", "旧", 100, "2020-01-01T00:00:00Z", 0),
            repo("b/new", "https://github.com/b/new", "新", 100, "2026-12-20T00:00:00Z", 1),
            repo("c/mid", "https://github.com/c/mid", "中", 100, "2023-06-01T00:00:00Z", 2),
        )
        val hits = GithubSearchOptimizer.rankRepositories("x", candidates, 10, forceStars = true)
        assertEquals("b/new", hits[0].title)
        assertEquals("c/mid", hits[1].title)
        assertEquals("a/old", hits[2].title)
    }

    @Test
    fun 用户排序精确登录名置顶其余按followers降序() {
        val candidates = listOf(
            user("other", 100, 0),
            user("target", 90, 1),
            user("exact", 50, 2, exact = true),
        )
        val hits = GithubSearchOptimizer.rankUsers("target", candidates, 10, exactLogin = "TARGET")
        assertEquals("exact", hits.first().title)
        assertEquals("target", hits[1].title)
        assertEquals("other", hits.last().title)
    }

    @Test
    fun 代码排序词面相关优先并按URL去重() {
        val candidates = listOf(
            GithubCandidate(
                hit = WebSearchHit("acme/tool/src/other.rs", "https://github.com/acme/tool/blob/HEAD/src/other.rs", "无关内容", source = "github-code"),
                orderIndex = 0,
            ),
            GithubCandidate(
                hit = WebSearchHit("foo/bar/src/main.rs", "https://github.com/foo/bar/blob/HEAD/src/main.rs", "main 入口新拟态主页", source = "github-code"),
                orderIndex = 1,
            ),
            GithubCandidate(
                hit = WebSearchHit("foo/bar/src/main.rs", "https://github.com/foo/bar/blob/HEAD/src/main.rs?utm_source=x", "重复条目", source = "github-code"),
                orderIndex = 2,
            ),
        )
        val hits = GithubSearchOptimizer.rankCode("新拟态 主页", candidates, 10)
        assertEquals(2, hits.size)
        assertEquals("foo/bar/src/main.rs", hits.first().title)
    }

    @Test
    fun 结果截断到limit() {
        val candidates = listOf(
            repo("a/1", "https://github.com/a/1", "x", 1, index = 0),
            repo("b/2", "https://github.com/b/2", "y", 2, index = 1),
            repo("c/3", "https://github.com/c/3", "z", 3, index = 2),
        )
        assertEquals(1, GithubSearchOptimizer.rankRepositories("q", candidates, 1, forceStars = true).size)
        assertEquals(2, GithubSearchOptimizer.rankUsers("q", candidates.mapIndexed { i, c -> user("u$i", c.stars, c.orderIndex) }, 2).size)
        assertTrue(GithubSearchOptimizer.rankCode("q", candidates.map {
            GithubCandidate(hit = WebSearchHit(it.hit.title, it.hit.url, it.hit.snippet), orderIndex = it.orderIndex)
        }, 0).isEmpty())
    }
}
