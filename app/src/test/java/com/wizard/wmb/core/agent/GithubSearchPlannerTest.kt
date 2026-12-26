package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GithubSearchPlannerTest {

    // —— 显式类型优先，不做 auto 推断 ——

    @Test
    fun 显式类型优先于auto推断() {
        // 含代码符号但显式指定 repo，仍按 Repo 规划
        val repo = GithubSearchPlanner.plan("TCP/IP 里的实现细节", "repo")
        assertEquals(GithubSearchType.Repo, repo.type)

        // 含 @用户名 但显式 repositories，仍按仓库规划
        val repos = GithubSearchPlanner.plan("@octocat 的相关项目", "repositories")
        assertEquals(GithubSearchType.Repositories, repos.type)

        // 显式 code
        val code = GithubSearchPlanner.plan("个人主页", "code")
        assertEquals(GithubSearchType.Code, code.type)

        // 显式 users
        val users = GithubSearchPlanner.plan("个人主页", "users")
        assertEquals(GithubSearchType.Users, users.type)
    }

    @Test
    fun 显式repo抽取ownerRepo并作为query() {
        val intent = GithubSearchPlanner.plan("看看 https://github.com/owner/repo.git 的情况", "repo")
        assertEquals(GithubSearchType.Repo, intent.type)
        assertEquals("owner/repo", intent.ownerRepo)
        assertEquals("owner/repo", intent.query)
    }

    // —— auto：仓库直连 ——

    @Test
    fun auto识别GitHub仓库链接并归一化() {
        val intent = GithubSearchPlanner.plan("帮我看下 https://github.com/owner/NewMimicry.git 这个项目")
        assertEquals(GithubSearchType.Repo, intent.type)
        assertEquals("owner/NewMimicry", intent.ownerRepo)
        assertEquals("owner/NewMimicry", intent.query)
    }

    @Test
    fun auto识别裸ownerRepo() {
        val intent = GithubSearchPlanner.plan("react/react-router 这个仓库怎么样")
        assertEquals(GithubSearchType.Repo, intent.type)
        assertEquals("react/react-router", intent.ownerRepo)
    }

    @Test
    fun 保留路径不作为仓库直连() {
        val fromSearch = GithubSearchPlanner.plan("https://github.com/search?q=新拟态 找项目")
        assertFalse(GithubSearchType.Repo == fromSearch.type)
        val fromIssues = GithubSearchPlanner.plan("issues/123 这个讨论")
        assertFalse(GithubSearchType.Repo == fromIssues.type)
    }

    @Test
    fun 全大写缩写与版本段不误判为仓库() {
        val ciCd = GithubSearchPlanner.plan("CI/CD 流水线怎么配置")
        assertFalse(GithubSearchType.Repo == ciCd.type)
        val tcpIp = GithubSearchPlanner.plan("TCP/IP 协议栈")
        assertFalse(GithubSearchType.Repo == tcpIp.type)
        val versioned = GithubSearchPlanner.plan("nginx/1.25 版本说明")
        assertFalse(GithubSearchType.Repo == versioned.type)
    }

    // —— auto：用户 ——

    @Test
    fun auto识别at用户并抽取login() {
        val intent = GithubSearchPlanner.plan("@octocat 是谁？")
        assertEquals(GithubSearchType.Users, intent.type)
        assertEquals("octocat", intent.login)
    }

    @Test
    fun auto识别用户开发者组织团队字样() {
        assertEquals(GithubSearchType.Users, GithubSearchPlanner.plan("找一下这个开发者").type)
        assertEquals(GithubSearchType.Users, GithubSearchPlanner.plan("推荐一个活跃的用户").type)
        assertEquals(GithubSearchType.Users, GithubSearchPlanner.plan("这个组织有哪些成员").type)
        assertEquals(GithubSearchType.Users, GithubSearchPlanner.plan("前端团队").type)
    }

    @Test
    fun 用户查询清理at与身份词() {
        val intent = GithubSearchPlanner.plan("@octocat 用户 开发者 github 账号")
        assertEquals(GithubSearchType.Users, intent.type)
        assertFalse(intent.query.contains("@"))
        assertFalse(intent.query.contains("用户"))
        assertFalse(intent.query.contains("github"))
    }

    // —— auto：代码 ——

    @Test
    fun auto识别代码关键词与符号() {
        assertEquals(GithubSearchType.Code, GithubSearchPlanner.plan("找一下这个函数的实现").type)
        assertEquals(GithubSearchType.Code, GithubSearchPlanner.plan("调用源码里的方法").type)
        assertEquals(GithubSearchType.Code, GithubSearchPlanner.plan("箭头 -> 返回值").type)
        assertEquals(GithubSearchType.Code, GithubSearchPlanner.plan("#include 头文件怎么写").type)
        assertEquals(GithubSearchType.Code, GithubSearchPlanner.plan("import os 模块").type)
        assertEquals(GithubSearchType.Code, GithubSearchPlanner.plan("def foo 定义").type)
        assertEquals(GithubSearchType.Code, GithubSearchPlanner.plan("类定义放在哪个文件").type)
    }

    @Test
    fun 类似类型分类不误判为代码() {
        assertFalse(GithubSearchType.Code == GithubSearchPlanner.plan("类似的类型分类方式").type)
        assertFalse(GithubSearchType.Code == GithubSearchPlanner.plan("这个分类很像").type)
    }

    // —— auto：默认仓库 ——

    @Test
    fun auto默认落到仓库搜索并清理关键词() {
        val intent = GithubSearchPlanner.plan("找 GitHub 上开源的新拟态个人主页项目")
        assertEquals(GithubSearchType.Repositories, intent.type)
        assertTrue(intent.query.contains("新拟态"))
        assertFalse(intent.query.contains("github"))
        assertFalse(intent.query.contains("开源"))
    }

    // —— star 意图 ——

    @Test
    fun 识别高星热门意图() {
        assertTrue(GithubSearchPlanner.plan("高星 Rust 终端工具").forceStars)
        assertTrue(GithubSearchPlanner.plan("热门的 tui 仓库").forceStars)
        assertTrue(GithubSearchPlanner.plan("star 最多的 Golang 项目").forceStars)
        assertTrue(GithubSearchPlanner.plan("stars:>1000 kotlin").forceStars)
        assertTrue(GithubSearchPlanner.plan("人气最高的博客框架").forceStars)
    }

    @Test
    fun 普通查询不标记高星() {
        assertFalse(GithubSearchPlanner.plan("rust tui 终端").forceStars)
        assertFalse(GithubSearchPlanner.plan("找一个 markdown 编辑器").forceStars)
    }

    @Test
    fun 支持的类型取值集合完整() {
        assertEquals(setOf("auto", "repositories", "code", "users", "repo"), GithubSearchPlanner.TYPES)
    }

    @Test
    fun 英文散文连词不误判为仓库() {
        val intent = GithubSearchPlanner.plan("search and/or filter", "auto")
        assertEquals(GithubSearchType.Repositories, intent.type)
        assertEquals("", intent.ownerRepo)
    }

}
