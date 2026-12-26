package com.wizard.wmb.core.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * GitHub 搜索结果候选。[hit] 是统一的搜索结果载体；[stars]/[forks]/[followers] 等字段
 * 供排序层使用，缺失时一律给 0 / 空串，不伪造数据。
 */
data class GithubCandidate(
    val hit: WebSearchHit,
    val stars: Int = 0,
    val forks: Int = 0,
    val followers: Int = 0,
    val updatedAt: String = "",
    val language: String = "",
    val description: String = "",
    val orderIndex: Int = 0,
    val exact: Boolean = false,
)

/** 解析结果包装：区分「已解析但空结果」「限流」「解析失败/接口报错」 */
data class GithubParseResult<T>(
    val items: List<T> = emptyList(),
    val parsed: Boolean = false,
    val rateLimited: Boolean = false,
    val error: String = "",
)

/**
 * GitHub REST API 与网页 SSR 响应的解析层。
 *
 * 所有函数对畸形输入不抛异常：JSON 无法解析、字段缺失、HTML 结构变动都降级为空结果或
 * 错误说明，由调用方决定是否走其它通道兜底。
 */
object GithubSearchParser {

    private val EMBEDDED_DATA_SCRIPT = Regex(
        "<script[^>]*data-target=\"react-app\\.embeddedData\"[^>]*>(.*?)</script>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val JSON_SCRIPT = Regex(
        "<script[^>]*type=\"application/json\"[^>]*>(.*?)</script>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val RATE_LIMIT_RE = Regex("(?i)rate limit|limit exceeded|too many requests|\\b429\\b")
    private val ANCHOR_REPO_RE = Regex(
        "href=\"https?://github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)(?:/[^\"#]*)?\"",
        RegexOption.IGNORE_CASE,
    )
    private val ANCHOR_BLOB_RE = Regex(
        "href=\"https?://github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/blob/([^\"#?]+)\"",
        RegexOption.IGNORE_CASE,
    )
    private val META_USER_LOGIN_RE = Regex(
        "name=\"user-login\"[^>]*content=\"([^\"]*)\"|content=\"([^\"]*)\"[^>]*name=\"user-login\"",
        RegexOption.IGNORE_CASE,
    )
    private val DATA_LOGIN_RE = Regex("data-login=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val OG_TITLE_RE = Regex("property=\"og:title\"[^>]*content=\"([^\"]*)\"|content=\"([^\"]*)\"[^>]*property=\"og:title\"", RegexOption.IGNORE_CASE)
    private val OG_DESC_RE = Regex("property=\"og:description\"[^>]*content=\"([^\"]*)\"|content=\"([^\"]*)\"[^>]*property=\"og:description\"", RegexOption.IGNORE_CASE)
    private val TITLE_RE = Regex("<title>(.*?)</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val STARS_TEXT_RE = Regex("([0-9,]+(?:\\.[0-9]+)?k?)\\s*(?:users\\s*)?stars?", RegexOption.IGNORE_CASE)
    private val FOLLOWERS_TEXT_RE = Regex("([0-9,]+(?:\\.[0-9]+)?k?)\\s*followers", RegexOption.IGNORE_CASE)
    private val ARIA_STARS_RE = Regex("aria-label=\"([0-9,]+(?:\\.[0-9]+)?k?)\\s*(?:users\\s*)?stars?", RegexOption.IGNORE_CASE)

    // ---------------------------------------------------------------------
    // REST API：/search/repositories
    // ---------------------------------------------------------------------

    /** 解析 /search/repositories 响应；无 items 且 message 含限流信息时标记 rateLimited */
    fun parseRepositorySearchApi(json: String, limit: Int = 30): GithubParseResult<GithubCandidate> {
        if (limit <= 0) return GithubParseResult(parsed = true)
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return GithubParseResult(parsed = false, error = "GitHub API 返回的不是有效 JSON")
        val items = root.optJSONArray("items")
        val message = messageOf(root)
        if (items == null) {
            return GithubParseResult(
                parsed = false,
                rateLimited = message.isNotBlank() && RATE_LIMIT_RE.containsMatchIn(message),
                error = message.ifBlank { "GitHub API 响应缺少 items 字段" },
            )
        }
        val result = mutableListOf<GithubCandidate>()
        for (i in 0 until items.length()) {
            if (result.size >= limit) break
            val item = items.optJSONObject(i) ?: continue
            val fullName = item.optString("full_name").ifBlank { item.optString("name") }
            val url = item.optString("html_url")
            if (fullName.isBlank() || !url.startsWith("http")) continue
            val stars = item.optInt("stargazers_count", 0)
            val forks = item.optInt("forks_count", 0)
            val language = clean(item.optString("language"))
            val description = clean(item.optString("description"))
            val updated = item.optString("updated_at").orEmpty()
            result += buildRepoCandidate(
                fullName = fullName,
                url = url,
                stars = stars,
                forks = forks,
                updatedAt = updated,
                language = language,
                description = description,
                orderIndex = i,
                source = "github-api",
            )
        }
        return GithubParseResult(items = result, parsed = true)
    }

    // ---------------------------------------------------------------------
    // REST API：/search/users
    // ---------------------------------------------------------------------

    /** 解析 /search/users 响应：items 含 login / html_url / type */
    fun parseUserSearchApi(json: String, limit: Int = 30): GithubParseResult<GithubCandidate> {
        if (limit <= 0) return GithubParseResult(parsed = true)
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return GithubParseResult(parsed = false, error = "GitHub API 返回的不是有效 JSON")
        val items = root.optJSONArray("items")
        val message = messageOf(root)
        if (items == null) {
            return GithubParseResult(
                parsed = false,
                rateLimited = message.isNotBlank() && RATE_LIMIT_RE.containsMatchIn(message),
                error = message.ifBlank { "GitHub API 响应缺少 items 字段" },
            )
        }
        val result = mutableListOf<GithubCandidate>()
        for (i in 0 until items.length()) {
            if (result.size >= limit) break
            val item = items.optJSONObject(i) ?: continue
            val login = clean(item.optString("login"))
            val url = item.optString("html_url")
            if (login.isBlank() || !url.startsWith("http")) continue
            val type = clean(item.optString("type"))
            val snippet = if (type.isNotBlank()) "$type" else "GitHub 用户"
            val hit = WebSearchHit(
                title = login,
                url = url,
                snippet = snippet.take(360),
                source = "github-api",
            )
            result += GithubCandidate(hit = hit, orderIndex = i, followers = 0)
        }
        return GithubParseResult(items = result, parsed = true)
    }

    // ---------------------------------------------------------------------
    // REST API：/users/{login} 与 /repos/{owner}/{repo}
    // ---------------------------------------------------------------------

    /** 解析 /users/{login} 单对象；exact=true，followers 取自 followers 字段 */
    fun parseUserProfileApi(json: String): GithubParseResult<GithubCandidate> {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return GithubParseResult(parsed = false, error = "GitHub API 返回的不是有效 JSON")
        val login = clean(root.optString("login"))
        val url = root.optString("html_url")
        if (login.isBlank()) {
            return GithubParseResult(parsed = false, error = messageOf(root).ifBlank { "用户对象缺少 login 字段" })
        }
        val name = clean(root.optString("name"))
        val bio = clean(root.optString("bio"))
        val followers = root.optInt("followers", 0)
        val publicRepos = root.optInt("public_repos", 0)
        val snippet = buildString {
            if (name.isNotBlank()) append(name).append(" · ")
            if (bio.isNotBlank()) append(bio).append(" · ")
            append("followers ").append(followers)
            if (publicRepos > 0) append(" · public repos ").append(publicRepos)
        }.trim().trimEnd('·', ' ')
        val hit = WebSearchHit(
            title = name.ifBlank { login },
            url = url.ifBlank { "https://github.com/$login" },
            snippet = snippet.take(360),
            source = "github-api",
        )
        return GithubParseResult(
            items = listOf(GithubCandidate(hit = hit, followers = followers, exact = true, orderIndex = 0)),
            parsed = true,
        )
    }

    /** 解析 /repos/{owner}/{repo} 单对象 */
    fun parseRepositoryProfileApi(json: String): GithubParseResult<GithubCandidate> {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return GithubParseResult(parsed = false, error = "GitHub API 返回的不是有效 JSON")
        val fullName = root.optString("full_name").ifBlank { root.optString("name") }
        val url = root.optString("html_url")
        if (fullName.isBlank()) {
            return GithubParseResult(parsed = false, error = messageOf(root).ifBlank { "仓库对象缺少 full_name 字段" })
        }
        val stars = root.optInt("stargazers_count", 0)
        val forks = root.optInt("forks_count", 0)
        val language = clean(root.optString("language"))
        val description = clean(root.optString("description"))
        val updated = root.optString("updated_at").orEmpty()
        return GithubParseResult(
            items = listOf(
                buildRepoCandidate(
                    fullName = fullName,
                    url = url.ifBlank { "https://github.com/$fullName" },
                    stars = stars,
                    forks = forks,
                    updatedAt = updated,
                    language = language,
                    description = description,
                    orderIndex = 0,
                    exact = true,
                    source = "github-api",
                ),
            ),
            parsed = true,
        )
    }

    // ---------------------------------------------------------------------
    // 网页 SSR：仓库 / 用户 / 代码搜索
    // ---------------------------------------------------------------------

    /** 解析仓库搜索网页 SSR：先读 embeddedData 的 blackbirdSearchRoute.results，再递归扫描兜底，最后 HTML 锚点 */
    fun parseRepositorySearchHtml(html: String, limit: Int = 30): List<GithubCandidate> {
        if (html.isBlank() || limit <= 0) return emptyList()
        val candidates = mutableListOf<GithubCandidate>()
        val seen = HashSet<String>()

        rootEmbeddedData(html)?.let { root ->
            val results = root.optJSONObject("payload")?.optJSONObject("blackbirdSearchRoute")?.optJSONArray("results")
            if (results != null) {
                for (i in 0 until results.length()) {
                    if (candidates.size >= limit) break
                    results.optJSONObject(i)?.let { addRepoResultFromEmbedded(it, i, candidates, seen) }
                }
            }
        }

        if (candidates.size < limit) {
            for (root in allEmbeddedRoots(html)) {
                walk(root) { obj ->
                    if (candidates.size >= limit) return@walk
                    val repo = obj.optJSONObject("repo")?.optJSONObject("repository") ?: obj.optJSONObject("repository")
                    if (repo == null) return@walk
                    val fullName = clean(repo.optString("full_name")).ifBlank {
                        val owner = clean(repo.optString("owner_login"))
                        val name = clean(repo.optString("name"))
                        if (owner.isNotBlank() && name.isNotBlank()) "$owner/$name" else ""
                    }
                    if (fullName.isBlank()) return@walk
                    addRepo(
                        fullName = fullName,
                        url = "https://github.com/$fullName",
                        stars = obj.optInt("followers", repo.optInt("stargazers_count", 0)),
                        forks = repo.optInt("forks_count", 0),
                        updatedAt = repo.optString("updated_at").orEmpty(),
                        language = clean(repo.optString("language")),
                        description = clean(obj.optString("hl_trunc_description")).ifBlank { clean(repo.optString("description")) },
                        orderIndex = candidates.size,
                        source = "github-web",
                        candidates = candidates,
                        seen = seen,
                    )
                }
            }
        }

        if (candidates.size < limit) anchorRepoLinks(html, limit, candidates, seen)
        return candidates.take(limit)
    }

    /** 解析用户搜索网页 SSR：embeddedData 用户条目 + HTML 锚点兜底 */
    fun parseUserSearchHtml(html: String, limit: Int = 30): List<GithubCandidate> {
        if (html.isBlank() || limit <= 0) return emptyList()
        val candidates = mutableListOf<GithubCandidate>()
        val seen = HashSet<String>()

        rootEmbeddedData(html)?.let { root ->
            val results = root.optJSONObject("payload")?.optJSONObject("blackbirdSearchRoute")?.optJSONArray("results")
            if (results != null) {
                for (i in 0 until results.length()) {
                    if (candidates.size >= limit) break
                    results.optJSONObject(i)?.let { addUserResult(it, i, candidates, seen) }
                }
            }
        }

        if (candidates.size < limit) {
            for (root in allEmbeddedRoots(html)) {
                walk(root) { obj ->
                    if (candidates.size >= limit) return@walk
                    val login = clean(obj.optString("login")).ifBlank { clean(obj.optString("owner_login")) }
                    if (login.isBlank()) return@walk
                    val url = obj.optString("html_url").ifBlank { "https://github.com/$login" }
                    if (!url.startsWith("http")) return@walk
                    addUser(login, url, obj.optInt("followers", 0), obj.optString("type").orEmpty(), candidates.size, candidates, seen)
                }
            }
        }

        if (candidates.size < limit) {
            ANCHOR_REPO_RE.findAll(html).forEach { match ->
                if (candidates.size >= limit) return@forEach
                val owner = match.groupValues[1]
                val name = match.groupValues[2]
                if (isRetainedSegment(owner) || isRetainedSegment(name)) return@forEach
                // 用户锚点无法从 URL 区分仓库/用户，这里仅补全 embeddedData 缺登录名时的条目
                addUser(owner, "https://github.com/$owner", 0, "", candidates.size, candidates, seen)
            }
        }
        return candidates.take(limit)
    }

    /**
     * 解析代码搜索网页 SSR：递归扫描所有 embeddedData JSON，找含仓库定位 + 路径的对象；
     * embeddedData 缺失/解析失败时用 HTML blob 锚点兜底。
     */
    fun parseCodeSearchHtml(html: String, limit: Int = 30): List<GithubCandidate> {
        if (html.isBlank() || limit <= 0) return emptyList()
        val candidates = mutableListOf<GithubCandidate>()
        val seen = HashSet<String>()

        for (root in allEmbeddedRoots(html)) {
            walk(root) { obj ->
                if (candidates.size >= limit) return@walk
                val repo = clean(
                    obj.optString("repo_nwo")
                        .ifBlank { obj.optJSONObject("repo")?.optString("name_with_owner").orEmpty() }
                        .ifBlank { obj.optJSONObject("repository")?.optString("name_with_owner").orEmpty() },
                )
                if (repo.isBlank()) return@walk
                val path = clean(obj.optString("hl_path")).ifBlank { clean(obj.optString("path")) }
                if (path.isBlank()) return@walk
                val branch = clean(obj.optString("branch")).ifBlank { "HEAD" }
                val url = "https://github.com/$repo/blob/$branch/$path"
                val snippet = clean(obj.optString("hl_trunc_description"))
                    .ifBlank { clean(obj.optString("description")) }
                    .ifBlank { clean(obj.optString("text")) }
                val title = "$repo/$path"
                addCode(title, url, snippet, candidates.size, candidates, seen)
            }
        }

        if (candidates.size < limit) {
            ANCHOR_BLOB_RE.findAll(html).forEach { match ->
                if (candidates.size >= limit) return@forEach
                val owner = match.groupValues[1]
                val name = match.groupValues[2]
                val path = match.groupValues[3].trim('/')
                if (isRetainedSegment(owner) || isRetainedSegment(name)) return@forEach
                val url = "https://github.com/$owner/$name/blob/$path"
                addCode("$owner/$name/$path", url, "", candidates.size, candidates, seen)
            }
        }
        return candidates.take(limit)
    }

    // ---------------------------------------------------------------------
    // 网页兜底：登录态 / 单仓库 / 单用户
    // ---------------------------------------------------------------------

    /** 从 meta[name=user-login] 或 data-login 取当前 GitHub 登录名；取不到返回空串 */
    fun parseGithubLoginFromHtml(html: String): String {
        if (html.isBlank()) return ""
        META_USER_LOGIN_RE.find(html)?.let { m ->
            (m.groupValues[1].ifBlank { m.groupValues[2] }).takeIf { it.isNotBlank() }?.let { return clean(it) }
        }
        DATA_LOGIN_RE.find(html)?.groupValues?.getOrNull(1)?.let { return clean(it) }
        return ""
    }

    /** 判断页面是否为 GitHub 登录页（Cookie 会话失效时常见） */
    fun isGithubSignInPage(html: String): Boolean {
        if (html.isBlank()) return false
        val title = TITLE_RE.find(html)?.groupValues?.getOrNull(1).orEmpty()
        if (title.contains("Sign in to GitHub", ignoreCase = true)) return true
        val hasLoginField = Regex("name=\"login\"", RegexOption.IGNORE_CASE).containsMatchIn(html)
        val hasPasswordField = Regex("name=\"password\"", RegexOption.IGNORE_CASE).containsMatchIn(html)
        if (hasLoginField && hasPasswordField) return true
        return Regex("id=\"login\"", RegexOption.IGNORE_CASE).containsMatchIn(html) &&
            Regex("type=\"password\"", RegexOption.IGNORE_CASE).containsMatchIn(html)
    }

    /** 单仓库网页兜底：og:title/og:description + star 数；取不到可识别标题时返回 null */
    fun parseRepositoryHtmlPage(html: String, ownerRepo: String): GithubCandidate? {
        if (html.isBlank()) return null
        val title = OG_TITLE_RE.find(html)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }.orEmpty().let { clean(it) }
        val description = OG_DESC_RE.find(html)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }.orEmpty().let { clean(it) }
        val stars = ARIA_STARS_RE.find(html)?.groupValues?.getOrNull(1)?.let(::parseCount)
            ?: STARS_TEXT_RE.find(html)?.groupValues?.getOrNull(1)?.let(::parseCount)
            ?: 0
        if (title.isBlank() && description.isBlank() && stars == 0) return null
        val url = "https://github.com/" + ownerRepo.trim('/')
        val hit = WebSearchHit(
            title = title.ifBlank { ownerRepo },
            url = url,
            snippet = description.take(360),
            source = "github-web",
        )
        return GithubCandidate(
            hit = hit,
            stars = stars,
            description = description,
            orderIndex = 0,
            exact = true,
        )
    }

    /** 单用户网页兜底：og:title/og:description + followers 数；取不到可识别标题时返回 null */
    fun parseUserHtmlPage(html: String, login: String): GithubCandidate? {
        if (html.isBlank()) return null
        val title = OG_TITLE_RE.find(html)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }.orEmpty().let { clean(it) }
        val description = OG_DESC_RE.find(html)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }.orEmpty().let { clean(it) }
        val followers = FOLLOWERS_TEXT_RE.find(html)?.groupValues?.getOrNull(1)?.let(::parseCount) ?: 0
        if (title.isBlank() && description.isBlank() && followers == 0) return null
        val url = "https://github.com/$login"
        val hit = WebSearchHit(
            title = title.ifBlank { login },
            url = url,
            snippet = description.take(360),
            source = "github-web",
        )
        return GithubCandidate(hit = hit, followers = followers, exact = true, orderIndex = 0)
    }

    // ---------------------------------------------------------------------
    // 内部工具
    // ---------------------------------------------------------------------

    private fun messageOf(root: JSONObject): String =
        root.optString("message").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()

    private fun rootEmbeddedData(html: String): JSONObject? =
        EMBEDDED_DATA_SCRIPT.find(html)?.groupValues?.getOrNull(1)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun allEmbeddedRoots(html: String): List<JSONObject> {
        val roots = mutableListOf<JSONObject>()
        val seen = HashSet<String>()
        fun add(text: String) {
            if (text.isBlank() || !seen.add(text.take(120))) return
            runCatching { JSONObject(text) }.getOrNull()?.let { roots += it }
        }
        EMBEDDED_DATA_SCRIPT.findAll(html).forEach { add(it.groupValues[1]) }
        JSON_SCRIPT.findAll(html).forEach { add(it.groupValues[1]) }
        return roots
    }

    private fun walk(value: Any?, depth: Int = 0, action: (JSONObject) -> Unit) {
        if (depth > 8 || value == null) return
        when (value) {
            is JSONObject -> {
                action(value)
                value.keys().forEach { walk(value.opt(it), depth + 1, action) }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) walk(value.opt(i), depth + 1, action)
            }
        }
    }

    private fun addRepoResultFromEmbedded(
        item: JSONObject,
        orderIndex: Int,
        candidates: MutableList<GithubCandidate>,
        seen: HashSet<String>,
    ) {
        val repo = item.optJSONObject("repo")?.optJSONObject("repository")
        val hlName = cleanHighlight(item.optString("hl_name"))
        val owner = repo?.optString("owner_login").orEmpty().ifBlank { hlName.substringBefore('/', "") }
        val name = repo?.optString("name").orEmpty().ifBlank { hlName.substringAfter('/', hlName) }
        val fullName = if (owner.isNotBlank() && name.isNotBlank()) "$owner/$name" else hlName
        if (fullName.isBlank()) return
        val stars = item.optInt("followers", repo?.optInt("stargazers_count", 0) ?: 0)
        val forks = repo?.optInt("forks_count", 0) ?: 0
        val language = clean(item.optString("language")).ifBlank { clean(repo?.optString("language").orEmpty()) }
        val description = cleanHighlight(item.optString("hl_trunc_description"))
            .ifBlank { clean(repo?.optString("description").orEmpty()) }
        val updatedAt = repo?.optString("updated_at").orEmpty()
        addRepo(
            fullName = fullName,
            url = "https://github.com/$fullName",
            stars = stars,
            forks = forks,
            updatedAt = updatedAt,
            language = language,
            description = description,
            orderIndex = orderIndex,
            source = "github-web",
            candidates = candidates,
            seen = seen,
        )
    }

    private fun addRepo(
        fullName: String,
        url: String,
        stars: Int,
        forks: Int,
        updatedAt: String,
        language: String,
        description: String,
        orderIndex: Int,
        source: String,
        candidates: MutableList<GithubCandidate>,
        seen: HashSet<String>,
        exact: Boolean = false,
    ) {
        val key = WebSearchOptimizer.canonicalUrl(url)
        if (!seen.add(key)) return
        candidates += buildRepoCandidate(fullName, url, stars, forks, updatedAt, language, description, orderIndex, exact, source)
    }

    private fun buildRepoCandidate(
        fullName: String,
        url: String,
        stars: Int,
        forks: Int,
        updatedAt: String,
        language: String,
        description: String,
        orderIndex: Int,
        exact: Boolean = false,
        source: String,
    ): GithubCandidate {
        val snippet = buildRepoSnippet(stars, forks, language, description)
        val hit = WebSearchHit(
            title = fullName,
            url = url,
            snippet = snippet,
            source = source,
            published = updatedAt.take(10),
        )
        return GithubCandidate(
            hit = hit,
            stars = stars,
            forks = forks,
            updatedAt = updatedAt,
            language = language,
            description = description,
            orderIndex = orderIndex,
            exact = exact,
        )
    }

    private fun addUserResult(
        item: JSONObject,
        orderIndex: Int,
        candidates: MutableList<GithubCandidate>,
        seen: HashSet<String>,
    ) {
        val login = clean(item.optString("login"))
        if (login.isBlank()) return
        val url = item.optString("html_url").ifBlank { "https://github.com/$login" }
        addUser(login, url, item.optInt("followers", 0), clean(item.optString("type")), orderIndex, candidates, seen)
    }

    private fun addUser(
        login: String,
        url: String,
        followers: Int,
        type: String,
        orderIndex: Int,
        candidates: MutableList<GithubCandidate>,
        seen: HashSet<String>,
    ) {
        val key = WebSearchOptimizer.canonicalUrl(url)
        if (!seen.add(key)) return
        val snippet = if (type.isNotBlank()) type else "GitHub 用户"
        val hit = WebSearchHit(
            title = login,
            url = url,
            snippet = snippet.take(360),
            source = "github-web",
        )
        candidates += GithubCandidate(hit = hit, followers = followers, orderIndex = orderIndex)
    }

    private fun addCode(
        title: String,
        url: String,
        snippet: String,
        orderIndex: Int,
        candidates: MutableList<GithubCandidate>,
        seen: HashSet<String>,
    ) {
        val key = WebSearchOptimizer.canonicalUrl(url)
        if (!seen.add(key)) return
        candidates += GithubCandidate(
            hit = WebSearchHit(title = title, url = url, snippet = snippet.take(360), source = "github-code"),
            orderIndex = orderIndex,
        )
    }

    private fun anchorRepoLinks(
        html: String,
        limit: Int,
        candidates: MutableList<GithubCandidate>,
        seen: HashSet<String>,
    ) {
        ANCHOR_REPO_RE.findAll(html).forEach { match ->
            if (candidates.size >= limit) return@forEach
            val owner = match.groupValues[1]
            val name = match.groupValues[2]
            if (isRetainedSegment(owner) || isRetainedSegment(name)) return@forEach
            val fullName = "$owner/$name"
            addRepo(
                fullName = fullName,
                url = "https://github.com/$fullName",
                stars = 0,
                forks = 0,
                updatedAt = "",
                language = "",
                description = "",
                orderIndex = candidates.size,
                source = "github-web",
                candidates = candidates,
                seen = seen,
            )
        }
    }

    private fun buildRepoSnippet(stars: Int, forks: Int, language: String, description: String): String {
        val meta = buildList {
            if (stars > 0) add("★ " + WebSearchParser.formatStars(stars))
            if (forks > 0) add("forks " + forks)
            if (language.isNotBlank()) add(language)
        }.joinToString(" · ")
        return listOf(meta, description).filter { it.isNotBlank() }.joinToString(" · ").take(360)
    }

    private fun isRetainedSegment(segment: String): Boolean =
        segment.trim('-', '.').lowercase() in setOf(
            "search", "login", "signin", "signup", "explore", "topics", "trending",
            "settings", "notifications", "new", "organizations", "orgs", "features",
            "pricing", "join", "marketplace", "sponsors", "collections", "events",
            "issues", "pulls", "pull", "users", "account", "sessions", "password",
        )

    private fun parseCount(raw: String): Int {
        val match = Regex("([0-9,]+(?:\\.[0-9]+)?)(k?)", RegexOption.IGNORE_CASE).find(raw) ?: return 0
        val numeric = match.groupValues[1].replace(",", "")
        val value = numeric.toDoubleOrNull() ?: return 0
        return if (match.groupValues[2].lowercase() == "k") (value * 1000).toInt() else value.toInt()
    }

    private fun cleanHighlight(value: String): String =
        WebSearchParser.cleanText(value.replace(Regex("</?em>", RegexOption.IGNORE_CASE), ""))

    private fun clean(value: String): String =
        value.trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
}
