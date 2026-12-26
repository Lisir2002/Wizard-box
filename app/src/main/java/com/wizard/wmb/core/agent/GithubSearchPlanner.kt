package com.wizard.wmb.core.agent

import java.util.Locale

/** GitHub 垂直搜索的目标类型；[wire] 用于拼 REST API 路径或网页入口 */
enum class GithubSearchType(val wire: String) {
    Repositories("repositories"),
    Code("code"),
    Users("users"),
    Repo("repo"),
}

/** 一次 GitHub 搜索的规划结果：类型、清理后的查询词、直连仓库/用户定位信息 */
data class GithubSearchIntent(
    val type: GithubSearchType,
    val query: String,
    val ownerRepo: String = "",
    val login: String = "",
    val forceStars: Boolean = false,
)

/**
 * 把自然语言查询与模型显式指定的 githubType 规划成 GitHub 垂直搜索意图。
 *
 * 显式类型（repositories/code/users/repo）优先且不做 auto 推断；auto 按
 * 「仓库直连 → 用户 → 代码 → 仓库」的顺序判定。本对象不访问网络，只做文本规划。
 */
object GithubSearchPlanner {

    /** 模型/工具层允许传入的 githubType 取值 */
    val TYPES: Set<String> = setOf("auto", "repositories", "code", "users", "repo")

    /** github.com 下的保留路径，不作为 owner 段参与仓库直连识别 */
    private val RETAINED_PATHS = setOf(
        "search", "login", "signin", "signup", "explore", "topics", "trending",
        "settings", "notifications", "new", "organizations", "orgs", "features",
        "pricing", "join", "marketplace", "sponsors", "collections", "events",
        "issues", "pulls", "pull", "users", "account", "sessions", "password",
        "about", "contact", "security", "enterprise", "team", "followers",
        "following", "stars", "repositories",
    )

    private val GITHUB_URL_RE = Regex(
        "https?://(?:www\\.)?github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)",
        RegexOption.IGNORE_CASE,
    )

    /** 裸 owner/repo：前后不能贴着路径分隔符、@、字母数字或点，避免切到 URL/版本号 */
    private val BARE_REPO_RE = Regex(
        "(?<![A-Za-z0-9_./@-])([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9_.-]+)(?![A-Za-z0-9_.-])",
    )

    private val AT_LOGIN_RE = Regex("@([A-Za-z0-9](?:[A-Za-z0-9-]{0,38}))")

    private val STAR_HINT_RE = Regex(
        "(?i)高星|热门|最热|最受欢迎|人气最高|star 最多|最多 star|stars 最多|star 数|stars?\\s*:|sort:stars",
    )

    private val USER_WORD_RE = Regex("用户|开发者|组织|团队|账号|作者")
    private val CODE_WORD_RE = Regex("代码|函数|实现|调用|源码")
    private val CODE_SYMBOL_RE = Regex("->|::|=>|==|!=|</|#include|\\{\\}|\\(\\)")
    private val CODE_IMPORT_RE = Regex("(?i)\\bimport\\s+[A-Za-z]")
    private val CODE_DEFINE_RE = Regex("(?i)\\b(def|func|fun|class)\\s+[A-Za-z_]")
    private val VERSION_SEGMENT_RE = Regex("^v?\\d+(\\.\\d+)*$")
    private val UPPER_ABBREV_RE = Regex("^[A-Z]+/[A-Z]+$")

    /** 英文散文里的常见连词/介词不作为 owner（避免 "search and/or filter" 被误判成仓库） */
    private val BARE_OWNER_STOPWORDS = setOf(
        "and", "or", "a", "an", "the", "of", "to", "in", "for", "with", "on", "by",
        "from", "at", "is", "are", "be", "as", "vs", "via", "if", "not", "this", "that", "it",
    )

    private val LEADING_POLITE_RE = Regex(
        "^(?:请问|请|麻烦|帮我|帮忙|我想知道|想了解一下|想了解|想查一下|想找|找一下|搜一下|搜索一下|搜索|查一下|给我|推荐一下|推荐|看看)\\s*",
    )

    /** 规划入口；[githubType] 为空或 auto 时走 auto 推断，显式取值不再做类型推断 */
    fun plan(rawQuery: String, githubType: String = "auto"): GithubSearchIntent {
        val raw = rawQuery.orEmpty()
        val forceStars = STAR_HINT_RE.containsMatchIn(raw)
        val explicit = when (githubType.trim().lowercase(Locale.ROOT)) {
            "repositories" -> GithubSearchType.Repositories
            "code" -> GithubSearchType.Code
            "users" -> GithubSearchType.Users
            "repo" -> GithubSearchType.Repo
            else -> null
        }
        if (explicit != null) {
            return when (explicit) {
                GithubSearchType.Repo -> {
                    val ownerRepo = extractOwnerRepo(raw)
                    GithubSearchIntent(
                        type = explicit,
                        query = ownerRepo.ifBlank { WebSearchOptimizer.buildGithubQuery(raw) },
                        ownerRepo = ownerRepo,
                        forceStars = forceStars,
                    )
                }
                GithubSearchType.Users -> {
                    val login = extractLogin(raw)
                    GithubSearchIntent(
                        type = explicit,
                        query = cleanUserQuery(raw),
                        login = login,
                        forceStars = forceStars,
                    )
                }
                GithubSearchType.Code -> GithubSearchIntent(
                    type = explicit,
                    query = cleanCodeQuery(raw),
                    forceStars = forceStars,
                )
                GithubSearchType.Repositories -> GithubSearchIntent(
                    type = explicit,
                    query = WebSearchOptimizer.buildGithubQuery(raw),
                    forceStars = forceStars,
                )
            }
        }

        val ownerRepo = extractOwnerRepo(raw)
        if (ownerRepo.isNotBlank()) {
            return GithubSearchIntent(
                type = GithubSearchType.Repo,
                query = ownerRepo,
                ownerRepo = ownerRepo,
                forceStars = forceStars,
            )
        }

        val login = extractLogin(raw)
        if (login.isNotBlank() || USER_WORD_RE.containsMatchIn(raw)) {
            return GithubSearchIntent(
                type = GithubSearchType.Users,
                query = cleanUserQuery(raw),
                login = login,
                forceStars = forceStars,
            )
        }

        if (isCodeQuery(raw)) {
            return GithubSearchIntent(
                type = GithubSearchType.Code,
                query = cleanCodeQuery(raw),
                forceStars = forceStars,
            )
        }

        return GithubSearchIntent(
            type = GithubSearchType.Repositories,
            query = WebSearchOptimizer.buildGithubQuery(raw),
            forceStars = forceStars,
        )
    }

    /** 抽取归一化后的 owner/repo：先匹配 GitHub URL，再在剩余文本里匹配裸 owner/repo */
    private fun extractOwnerRepo(raw: String): String {
        GITHUB_URL_RE.find(raw)?.let { match ->
            val owner = match.groupValues[1]
            val repo = stripRepoSuffix(match.groupValues[2])
            if (!isRetained(owner) && repo.isNotBlank()) return "$owner/$repo"
        }
        val textWithoutUrl = GITHUB_URL_RE.replace(raw, " ")
        for (match in BARE_REPO_RE.findAll(textWithoutUrl)) {
            val owner = match.groupValues[1]
            val repo = stripRepoSuffix(match.groupValues[2])
            if (isRetained(owner) || isRetained(repo)) continue
            if (owner in BARE_OWNER_STOPWORDS) continue
            if (UPPER_ABBREV_RE.matches(match.groupValues[0])) continue
            if (VERSION_SEGMENT_RE.matches(repo)) continue
            if (owner.isNotBlank() && repo.isNotBlank()) return "$owner/$repo"
        }
        return ""
    }

    /** 抽取 @login；去掉用户类词后若剩余片段本身是合法 GitHub 登录名也一并采纳 */
    private fun extractLogin(raw: String): String {
        AT_LOGIN_RE.find(raw)?.groupValues?.getOrNull(1)?.let { return it }
        val stripped = USER_WORD_RE.replace(raw, " ")
            .replace("@", " ")
            .replace(Regex("(?i)github(?:\\.com)?"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (stripped.matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})"))) return stripped
        return ""
    }

    private fun isRetained(segment: String): Boolean =
        segment.trim('-', '.').lowercase(Locale.ROOT) in RETAINED_PATHS

    private fun stripRepoSuffix(segment: String): String =
        segment.removeSuffix(".git").trim('-', '.')

    /** 代码意图：关键词、代码符号、定义语法三类任一命中；「类」需避开 类似/类型/分类 误判 */
    private fun isCodeQuery(text: String): Boolean {
        if (CODE_WORD_RE.containsMatchIn(text)) return true
        if (mentionsClass(text)) return true
        if (CODE_SYMBOL_RE.containsMatchIn(text)) return true
        if (CODE_IMPORT_RE.containsMatchIn(text)) return true
        if (CODE_DEFINE_RE.containsMatchIn(text)) return true
        return false
    }

    private fun mentionsClass(text: String): Boolean {
        var index = text.indexOf("类")
        while (index >= 0) {
            val prev = text.getOrNull(index - 1)
            val next = text.getOrNull(index + 1)
            val blocked = (prev != null && prev in "似型分") || (next != null && next in "似型型")
            val allowedContext = next != null && next in "定实的"
            if (!blocked || allowedContext) return true
            index = text.indexOf("类", index + 1)
        }
        return false
    }

    private fun cleanUserQuery(raw: String): String {
        var text = WebSearchOptimizer.buildGithubQuery(raw)
        text = text.replace("@", " ")
            .replace(USER_WORD_RE, " ")
            .replace(Regex("(?i)github(?:\\.com)?"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return text
    }

    private fun cleanCodeQuery(raw: String): String {
        var text = raw.replace(Regex("(?i)\\bgithub(?:\\.com)?\\b"), " ")
        text = LEADING_POLITE_RE.replace(text, " ")
        text = text.replace(Regex("\\s+"), " ")
            .trim()
            .trim('"', '\'', '“', '”', '，', ',', '。', '；', ';', '？', '?')
        return text
    }

}
