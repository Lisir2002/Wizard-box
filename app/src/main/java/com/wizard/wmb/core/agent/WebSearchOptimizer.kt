package com.wizard.wmb.core.agent

import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 搜索结果站点过滤与时效选项；默认值保持与旧行为兼容 */
data class WebSearchRankOptions(
    val objective: String = "",
    val timeRange: String = "",
    val publishedAfter: String = "",
    val publishedBefore: String = "",
    val allowedSites: List<String> = emptyList(),
    val excludeSites: List<String> = emptyList(),
    val nowMs: Long = System.currentTimeMillis(),
    /** 并行发出的其他查询（含改写后的短语变体），参与词面相关性评估 */
    val alternateQueries: List<String> = emptyList(),
    /** 最低词面覆盖率；大于 0 时，若存在达到门槛的结果则剔除只擦到停用词的噪声 */
    val minTermCoverage: Double = 0.0,
)

/**
 * 网页搜索结果的查询规划、URL 规范化、去重、融合排序与来源区分。
 *
 * 这一层不访问网络，只处理已经由容器内 HTTP 请求取回的搜索结果，
 * 方便单元测试，也避免把搜索排序完全交给单一搜索引擎。
 */
object WebSearchOptimizer {

    private val TRACKING_PARAMS = setOf(
        "gclid", "fbclid", "msclkid", "yclid", "mc_cid", "mc_eid", "igshid", "spm", "scm", "vd_source",
        "ref", "ref_src", "ref_url", "trk", "sourceid", "ocid",
    )

    private val CJK_RUN = Regex("[\\u4e00-\\u9fff]+")
    private val WORD = Regex("[a-z0-9][a-z0-9_+#.-]*")
    private val HOST = Regex("^[a-z0-9][a-z0-9.-]*\\.[a-z]{2,}$")
    private val DATE_ONLY = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val MONTHS = mapOf(
        "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
        "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
    )

    /** 支持的搜索来源；auto 会按查询词判断是否走垂直搜索 */
    fun detectEngine(requested: String, query: String): String {
        val mode = requested.trim().lowercase(Locale.ROOT)
        if (mode == "bing" || mode == "github" || mode == "douyin") return mode
        if (mode.isNotEmpty() && mode != "auto") return mode
        val lower = query.lowercase(Locale.ROOT)
        if (lower.contains("抖音") || lower.contains("douyin")) return "douyin"
        if (lower.contains("github") || lower.contains("开源") || lower.contains("repository") ||
            Regex("(^|\\s)repo(\\s|$)").containsMatchIn(lower)
        ) return "github"
        return "bing"
    }

    /**
     * 把模型或用户输入整理成适合 GitHub 仓库搜索的关键词。
     *
     * 去掉 site: 限定、GitHub 字样、口语化的「找/搜一下」开头和结尾的「开源项目/仓库」，
     * 保留真正的技术关键词；整理后为空时返回空串，由调用方提示补充关键词。
     */
    fun buildGithubQuery(raw: String): String {
        var text = raw.replace(Regex("(?i)\\bsite:\\S+"), " ")
            .replace(Regex("(?i)\\bgithub(?:\\.com)?(?:\\s*(?:上|的))?"), " ")
            .replace(Regex("开源的?"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        text = text.replace(
            Regex("^(?:请|帮我|麻烦)?\\s*(?:找一下|找找|找|搜索一下|搜索|搜一下|搜|查找|查一下|查|推荐|看看)(?:一些|几个|关于)?\\s*"),
            "",
        )
        text = text.replace(
            Regex("\\s*(?:相关|的)?\\s*(?:开源)?\\s*(?:项目|仓库|repo|repository)\\s*$", RegexOption.IGNORE_CASE),
            "",
        )
        text = text.trim().trim('"', '\'', '“', '”', '，', ',', '。', '；', ';')
        return text.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * 生成 GitHub 仓库搜索 q 参数。
     *
     * 默认把匹配范围放宽到名称、描述和 README，避免中文需求词只出现在 README 时返回空列表；
     * 查询里已经包含 in: 限定时不重复追加。
     */
    fun buildGithubSearchQuery(raw: String): String {
        val base = buildGithubQuery(raw)
        if (base.isEmpty()) return ""
        val hasIn = Regex("(?i)(^|\\s)in:(name|description|readme|topics)(\\s|$)").containsMatchIn(base)
        return if (hasIn) base else "$base in:name,description,readme"
    }

    /** 生成 GitHub 直连失败时用于 Bing 站内兜底的查询：清理后的关键词 + site:github.com */
    fun buildGithubFallbackQuery(raw: String): String {
        val base = buildGithubQuery(raw)
        if (base.isEmpty()) return ""
        return applySite(base, "github.com")
    }

    /**
     * 生成抖音移动端搜索页地址。
     *
     * 移动端搜索页只有在带上 SEO 入口标记和视口尺寸时才直接返回带结果的 SSR 页面，
     * 否则只会返回一段靠脚本刷新尺寸的过渡页；reloadNavStart 用当前时间避免命中旧缓存。
     */
    fun buildDouyinMobileSearchUrl(
        raw: String,
        now: Long = System.currentTimeMillis(),
        width: Int = 412,
        height: Int = 915,
    ): String {
        val query = raw.replace(Regex("\\s+"), " ").trim()
        val params = listOf(
            "keyword" to query,
            "in_tfs" to "SEO",
            "innerWidth" to width.toString(),
            "innerHeight" to height.toString(),
            "reloadNavStart" to now.toString(),
            "is_no_width_reload" to "1",
        )
        return "https://so.douyin.com/s?" + params.joinToString("&") { (key, value) ->
            java.net.URLEncoder.encode(key, "UTF-8") + "=" + java.net.URLEncoder.encode(value, "UTF-8")
        }
    }

    /** 校验并去掉 site 参数里的协议、路径与空白（兼容旧的单域名参数） */
    fun normalizeSite(raw: String): String? {
        val value = raw.trim().lowercase(Locale.ROOT)
            .removePrefix("https://").removePrefix("http://")
            .substringBefore('/').substringBefore('?').substringBefore('#')
        if (value.isEmpty()) return ""
        if (!HOST.matches(value)) return null
        return value
    }

    /**
     * 校验现代搜索过滤项：允许 `example.com` 或 `example.com/docs` 这样的域名/路径前缀。
     * 返回归一化值；非法过滤项返回 null。
     */
    fun normalizeSiteFilter(raw: String): String? {
        val value = raw.trim().lowercase(Locale.ROOT)
            .removePrefix("https://").removePrefix("http://")
            .substringBefore('?').substringBefore('#')
            .trim('/')
        if (value.isEmpty()) return ""
        val host = value.substringBefore('/')
        if (!HOST.matches(host)) return null
        val path = value.substringAfter('/', "").trim('/')
        if (path.isEmpty()) return host
        if (path.contains("..") || path.startsWith("\\") || path.any { it.isWhitespace() || it == '\\' }) return null
        return host + "/" + path
    }

    private val POSITIVE_SITE = Regex("(?<!-)\\bsite:", RegexOption.IGNORE_CASE)

    /** 把 site 条件写进查询；用户已经写了正向 site: 时不重复追加（排除用的 -site: 不算） */
    fun applySite(query: String, site: String?): String {
        if (site.isNullOrBlank() || POSITIVE_SITE.containsMatchIn(query)) return query
        return (query.trim() + " site:" + site).trim()
    }

    /** 把时间范围约束折算成查询提示词；精确筛选由本地时间过滤完成 */
    fun applyTimeRange(query: String, range: String?): String {
        val hint = when (range?.trim()?.lowercase(Locale.ROOT)) {
            "hour" -> "最近一小时"
            "day" -> "最近一天"
            "week" -> "最近一周"
            "month" -> "最近一个月"
            "year" -> "最近一年"
            else -> return query
        }
        return (query.trim() + " " + hint).trim()
    }

    /**
     * 把站点允许/排除条件转成引擎友好的查询提示。
     *
     * 允许列表只有一个域名时追加 site:；多个域名写成括号 OR；排除列表追加 -site:。
     * 带路径的过滤项只做本地过滤，不强行拼进查询，避免搜索引擎语法差异导致漏召回。
     */
    fun applySiteFilters(
        query: String,
        allowedSites: List<String> = emptyList(),
        excludeSites: List<String> = emptyList(),
    ): String {
        var result = query.trim()
        val allowedDomains = allowedSites
            .mapNotNull { normalizeSiteFilter(it) }
            .map { it.substringBefore('/') }
            .filter { it.isNotEmpty() }
            .distinct()
        if (allowedDomains.isNotEmpty() && !POSITIVE_SITE.containsMatchIn(result)) {
            result = if (allowedDomains.size == 1) {
                "$result site:${allowedDomains[0]}"
            } else {
                "$result (" + allowedDomains.joinToString(" OR ") { "site:$it" } + ")"
            }.trim()
        }
        for (excluded in excludeSites) {
            val domain = normalizeSiteFilter(excluded)?.substringBefore('/').orEmpty()
            if (domain.isEmpty()) continue
            val operator = "-site:$domain"
            if (!result.contains(operator, ignoreCase = true)) result = "$result $operator".trim()
        }
        return result
    }

    /**
     * 生成用于召回的查询列表。
     *
     * 原查询始终保留；包含问号、分号、换行或多个逗号分句的复杂问题额外拆出最多 2 个子查询，
     * 简单查询不拆分，避免无意义放大请求量。
     */
    fun buildQueries(raw: String, maxQueries: Int = 3): List<String> {
        val normalized = raw.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return emptyList()
        val result = linkedSetOf(normalized)
        val splitSource = normalized
        val pieces = mutableListOf<String>()
        splitSource.split(Regex("[?？;；\\n]+")).forEach { pieces += it }
        if (splitSource.length > 40) {
            splitSource.split(Regex("[，,]")).forEach { pieces += it }
        }
        Regex("\\s+vs\\.?\\s+", RegexOption.IGNORE_CASE).split(splitSource).forEach { pieces += it }
        for (piece in pieces) {
            val cleaned = piece.trim().trim('"', '\'', '“', '”', '，', ',', '。', '.')
            if (cleaned.length >= 2 && cleaned != normalized) {
                result += cleaned
                if (result.size >= maxQueries) break
            }
        }
        return result.take(maxQueries)
    }

    /**
     * 现代搜索工具的查询规划：支持模型显式给出的补充查询，未给出时按深度自动拆分，
     * 并为长问句补充一条去掉口语疑问词的短查询。fast 只保留原查询，deep 最多 4 路。
     */
    fun planQueries(
        query: String,
        additionalQueries: List<String> = emptyList(),
        depth: String = "balanced",
    ): List<String> {
        val original = normalizeQueryText(query)
        if (original.isEmpty()) return emptyList()
        val extras = additionalQueries
            .map { normalizeQueryText(it).take(200) }
            .filter { it.isNotEmpty() && it != original }
            .distinct()
        if (extras.isNotEmpty()) {
            return (listOf(original) + extras).distinct().take(4)
        }
        val autoMax = when (depth.trim().lowercase(Locale.ROOT)) {
            "fast" -> 1
            "deep" -> 4
            else -> 3
        }
        if (autoMax == 1) return listOf(original)
        val result = buildQueries(original, autoMax).toMutableList()
        if (result.size < autoMax) {
            val keyword = keywordVariant(original)
            if (keyword.isNotEmpty() && keyword != original && result.none { it == keyword }) {
                result += keyword
            }
        }
        return result.take(autoMax)
    }

    private fun normalizeQueryText(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim().trim('"', '\'', '“', '”').trim()

    private fun keywordVariant(raw: String): String {
        var value = raw.replace(Regex("^(?:请问|请帮我|帮我|麻烦|我想知道|想了解一下|想了解|想查一下|想找|找一下|搜索一下|对比一下|比较一下|分析一下|介绍一下)\\s*"), "")
        value = value.replace(Regex("(?:(?:有哪些|是什么|为什么|怎么样|怎么|如何|哪些|哪个|是否|吗|呢|？|\\?)\\s*)+$"), "")
        value = value.replace(
            Regex("(?i)^(?:how|what|why|when|where|which|who)\\s+(?:(?:to|is|are|does|do|can)\\s+)?"),
            "",
        ).replace(Regex("\\s*\\?$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return value.takeIf { it.length >= 2 && it.length < raw.length } ?: ""
    }

    private val BING_LEADING_TIME = Regex(
        "^(?:(?:最近|近期|目前|当前|现在|如今|今年|去年|明年|20\\d{2}年?)(?:\\s+|(?=[\\u4e00-\\u9fff]))?)+",
    )
    private val BING_SCOPE_PREFIX = Regex("^(?:国内|中国|中文|全球|国外|海外)(?=\\s|[\\u4e00-\\u9fff])")
    private val BING_OPINION_PREFIX = Regex(
        "^(?:(?:非常|很|超|比较|特别|十分|极其|较为|最)?(?:火爆|热门|流行|受欢迎|值得关注|值得一看|值得推荐|值得|优质|优秀|不错|好|有趣)的?|" +
            "(?:火爆|热门|流行|受欢迎|值得关注|值得一看|值得推荐|值得|优质|优秀|不错|好|有趣)的)",
    )
    private val BING_TRAILING_NOISE = Regex(
        "(?:[\\s　]*(?:推荐一下|推荐|热门|排行榜|排行|榜单|排名|名单|合集|汇总|大全|精选|整理|盘点|有哪些|值得关注|值得一看|值得推荐|20\\d{2}年?|年))+$",
    )
    private val RECOMMEND_INTENT = Regex("推荐|值得|热门|火爆|排行|榜单|排名|精选|合集|汇总|盘点|有哪些|关注")

    /**
     * 把中文长问句改写成搜索引擎更容易召回的短语查询。
     *
     * 必应对「最近很火爆的个人博客」「2026 值得关注的个人博客 推荐」这类以时间词、评价词开头的
     * 长句，经常把首词当成词典释义来返回；去掉时间/范围/评价前缀并把核心名词短语加引号后，
     * 再补上「推荐」这类检索意图词，召回质量明显更稳。原查询仍会和改写后的短语一起发送，取并集。
     */
    fun bingFriendlyQuery(raw: String): String {
        val normalized = normalizeQueryText(raw)
        if (normalized.isEmpty()) return ""
        if (normalized.none { it.code > 127 }) return ""
        if (normalized.contains('"') || Regex("(?:^|\\s)[a-z-]+:", RegexOption.IGNORE_CASE).containsMatchIn(normalized)) return ""
        var core = normalized
        core = BING_LEADING_TIME.replace(core, "").trim()
        if (core.isEmpty()) return ""
        val scoped = BING_SCOPE_PREFIX.replace(core, "").trim()
        if (scoped.length >= 4) core = scoped
        core = BING_OPINION_PREFIX.replace(core, "").trim()
        core = BING_TRAILING_NOISE.replace(core, "").replace(Regex("\\s+"), " ").trim()
        if (core.length < 2 || core == normalized) return ""
        val intent = RECOMMEND_INTENT.containsMatchIn(normalized)
        val quoted = intent && core.length <= 16 && core.none { it.isWhitespace() }
        return when {
            quoted -> "\"" + core + "\" 推荐"
            intent && !core.endsWith("推荐") -> "$core 推荐"
            else -> core
        }
    }

    /** 为必应构建原始查询 + 短语化改写查询的请求列表，保持顺序并去重 */
    fun expandBingQueries(queries: List<String>, maxQueries: Int = 8): List<String> {
        val result = linkedSetOf<String>()
        for (query in queries) {
            val cleaned = normalizeQueryText(query)
            if (cleaned.isEmpty()) continue
            result += cleaned
            val friendly = bingFriendlyQuery(cleaned)
            if (friendly.isNotEmpty() && friendly != cleaned) result += friendly
            if (result.size >= maxQueries) break
        }
        return result.take(maxQueries)
    }

    /** 统一 URL 形态用于去重：去片段、去追踪参数、排参数顺序、去末尾斜杠 */
    fun canonicalUrl(raw: String): String {
        val trimmed = raw.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return trimmed
        val host = uri.host?.lowercase(Locale.ROOT) ?: return trimmed
        val port = if (uri.port >= 0 && !((scheme == "http" && uri.port == 80) || (scheme == "https" && uri.port == 443))) {
            ":" + uri.port
        } else {
            ""
        }
        val path = (uri.rawPath.orEmpty().ifEmpty { "/" }).let {
            if (it.length > 1 && it.endsWith("/")) it.dropLastWhile { ch -> ch == '/' } else it
        }.ifEmpty { "/" }
        val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }.filter { part ->
            val key = part.substringBefore('=').lowercase(Locale.ROOT)
            !key.startsWith("utm_") && key !in TRACKING_PARAMS
        }.sorted().joinToString("&")
        return buildString {
            append(scheme).append("://").append(host).append(port).append(path)
            if (query.isNotEmpty()) append('?').append(query)
        }
    }

    /** 归组用的域名，去掉 www 前缀 */
    fun domainOf(raw: String): String {
        val host = runCatching { URI(raw.trim()).host }.getOrNull()?.lowercase(Locale.ROOT).orEmpty()
        return host.removePrefix("www.")
    }

    /** 域名的裸主机名（用于站点过滤匹配） */
    private fun hostOf(raw: String): String = domainOf(raw)

    /**
     * 判断 URL 是否命中站点过滤项。
     * 过滤项 `example.com` 自动匹配 example.com 与其子域名；带路径时再要求路径前缀一致。
     */
    fun matchesSiteFilter(url: String, filter: String): Boolean {
        val normalized = normalizeSiteFilter(filter) ?: return false
        if (normalized.isEmpty()) return false
        val filterHost = normalized.substringBefore('/').removePrefix("www.")
        val host = hostOf(url)
        if (host.isEmpty()) return false
        if (host != filterHost && !host.endsWith(".$filterHost")) return false
        val filterPath = normalized.substringAfter('/', "").trim('/')
        if (filterPath.isEmpty()) return true
        val path = runCatching { URI(url.trim()).path }.getOrNull().orEmpty().trim('/')
        return path.equals(filterPath, ignoreCase = true) || path.startsWith("$filterPath/", ignoreCase = true)
    }

    /** 依次应用允许列表与排除列表；允许列表为空表示不限制 */
    fun filterHitsBySites(
        hits: List<WebSearchHit>,
        allowedSites: List<String> = emptyList(),
        excludeSites: List<String> = emptyList(),
    ): List<WebSearchHit> {
        val allowed = allowedSites.mapNotNull { normalizeSiteFilter(it) }.filter { it.isNotEmpty() }
        val excluded = excludeSites.mapNotNull { normalizeSiteFilter(it) }.filter { it.isNotEmpty() }
        return hits.filter { hit ->
            val allowedOk = allowed.isEmpty() || allowed.any { matchesSiteFilter(hit.url, it) }
            val excludedHit = excluded.any { matchesSiteFilter(hit.url, it) }
            allowedOk && !excludedHit
        }
    }

    /** 查询关键词：英文/数字词加中文二元组，用于轻量相关性打分 */
    fun queryTerms(query: String): Set<String> {
        val lower = query.lowercase(Locale.ROOT)
        val terms = linkedSetOf<String>()
        WORD.findAll(lower).forEach { term ->
            val value = term.value.trim('.', '-')
            if (value.length >= 2) terms += value
        }
        CJK_RUN.findAll(lower).forEach { run ->
            val text = run.value
            if (text.length == 1) {
                terms += text
            } else {
                for (index in 0 until text.length - 1) terms += text.substring(index, index + 2)
            }
        }
        return terms
    }

    /** 命中的独立词项占查询词项的比例，用来区分“真的相关”和只擦到一个停用词的噪声 */
    fun termCoverage(query: String, hit: WebSearchHit): Double {
        val terms = queryTerms(query)
        if (terms.isEmpty()) return 0.0
        val text = (hit.title + " " + hit.snippet + " " + hit.url).lowercase(Locale.ROOT)
        val matched = terms.count { text.contains(it) }
        return matched.toDouble() / terms.size.toDouble()
    }

    /** 取前几条里最高的查询词项覆盖率，用来判断某次发动机召回是否正常 */
    fun topicality(query: String, hits: List<WebSearchHit>): Double {
        if (hits.isEmpty()) return 0.0
        return hits.take(5).maxOfOrNull { termCoverage(query, it) } ?: 0.0
    }

    private fun lexicalScore(query: String, hit: WebSearchHit): Double {
        val terms = queryTerms(query)
        if (terms.isEmpty()) return 0.0
        val title = hit.title.lowercase(Locale.ROOT)
        val body = (hit.snippet + " " + hit.url).lowercase(Locale.ROOT)
        var titleHits = 0
        var bodyHits = 0
        for (term in terms) {
            if (title.contains(term)) titleHits++
            if (body.contains(term)) bodyHits++
        }
        val normalizedQuery = query.replace(Regex("\\s+"), " ").trim().lowercase(Locale.ROOT)
        val exactTitle = if (normalizedQuery.isNotEmpty() && title.contains(normalizedQuery)) 0.2 else 0.0
        return (titleHits * 2.0 + bodyHits * 0.6) / (terms.size * 2.6) + exactTitle
    }

    private fun authorityBoost(url: String): Double {
        val value = url.lowercase(Locale.ROOT)
        val domain = domainOf(value)
        var score = if (value.startsWith("https://")) 0.05 else 0.0
        if (domain.startsWith("docs.") || domain.startsWith("developer.") || domain.startsWith("learn.") ||
            domain == "github.com" || domain == "wikipedia.org" || domain == "arxiv.org" ||
            domain.endsWith(".gov") || domain.endsWith(".edu") || domain.endsWith(".org")
        ) {
            score += 0.12
        }
        return score
    }

    private fun queryBounds(options: WebSearchRankOptions): Pair<Long?, Long?> {
        var start: Long? = null
        var end: Long? = null
        val now = options.nowMs
        when (options.timeRange.trim().lowercase(Locale.ROOT)) {
            "hour" -> start = now - 60L * 60L * 1000L
            "day" -> start = now - 24L * 60L * 60L * 1000L
            "week" -> start = now - 7L * 24L * 60L * 60L * 1000L
            "month" -> start = now - 30L * 24L * 60L * 60L * 1000L
            "year" -> start = now - 365L * 24L * 60L * 60L * 1000L
        }
        val after = parseDateOnlyStart(options.publishedAfter)
        if (after != null) start = maxOf(start ?: Long.MIN_VALUE, after)
        val before = parseDateOnlyStart(options.publishedBefore)
        if (before != null) {
            val beforeEnd = before + 24L * 60L * 60L * 1000L - 1L
            end = minOf(end ?: Long.MAX_VALUE, beforeEnd)
        }
        return start to end
    }

    /** 解析 YYYY-MM-DD 为 UTC 当日 00:00 毫秒；非法或不存在日期返回 null */
    fun parseDateOnlyStart(raw: String): Long? {
        val value = raw.trim()
        if (!DATE_ONLY.matches(value)) return null
        return runCatching {
            LocalDate.parse(value)
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli()
        }.getOrNull()
    }

    /** 解析 RSS / ISO / 常见网页日期为毫秒时间戳；无法识别返回 null */
    fun parsePublishedMs(raw: String): Long? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (DATE_ONLY.matches(value)) return parseDateOnlyStart(value)
        runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
            .getOrNull()?.let { return it }
        val rfcLike = Regex("\\b(\\d{1,2})\\s+([A-Za-z]{3})\\s+(\\d{4})\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\s*(GMT|UTC|\\+0000)?", RegexOption.IGNORE_CASE)
            .find(value)
        if (rfcLike != null) {
            val month = MONTHS[rfcLike.groupValues[2].lowercase(Locale.ROOT)] ?: return null
            val day = rfcLike.groupValues[1].toIntOrNull() ?: return null
            val year = rfcLike.groupValues[3].toIntOrNull() ?: return null
            val hour = rfcLike.groupValues[4].toIntOrNull() ?: return null
            val minute = rfcLike.groupValues[5].toIntOrNull() ?: return null
            val second = rfcLike.groupValues[6].ifBlank { "0" }.toIntOrNull() ?: 0
            return runCatching {
                LocalDateTime.of(year, month, day, hour, minute, second).toInstant(ZoneOffset.UTC).toEpochMilli()
            }.getOrNull()
        }
        val patterns = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy/MM/dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy/MM/dd HH:mm",
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                LocalDateTime.parse(value, DateTimeFormatter.ofPattern(pattern))
                    .toInstant(ZoneOffset.UTC).toEpochMilli()
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return runCatching { LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }.getOrNull()
    }

    /** 把抓到的发布时间统一成 YYYY-MM-DD，便于模型快速判断时效 */
    fun formatPublished(raw: String): String {
        val ms = parsePublishedMs(raw) ?: return raw.trim().take(40)
        return DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(ms))
    }

    private fun freshnessScore(ms: Long?, options: WebSearchRankOptions, start: Long?, end: Long?): Double {
        if (ms == null) return 0.0
        val range = options.timeRange.trim().lowercase(Locale.ROOT)
        val windowStart = when (range) {
            "hour" -> options.nowMs - 60L * 60L * 1000L
            "day" -> options.nowMs - 24L * 60L * 60L * 1000L
            "week" -> options.nowMs - 7L * 24L * 60L * 60L * 1000L
            "month" -> options.nowMs - 30L * 24L * 60L * 60L * 1000L
            "year" -> options.nowMs - 365L * 24L * 60L * 60L * 1000L
            else -> null
        }
        if (windowStart != null) {
            val span = (options.nowMs - windowStart).coerceAtLeast(1L)
            val age = (options.nowMs - ms).coerceAtLeast(0L)
            return 0.45 * (1.0 - (age.toDouble() / span.toDouble()).coerceIn(0.0, 1.0))
        }
        if (start != null || end != null) return 0.25
        return 0.0
    }

    /**
     * 跨查询/跨来源融合排序。
     *
     * 同一规范化 URL 只保留一条，命中多个列表时累加 RRF 分数并合并摘要；
     * 再叠加查询词/研究目标匹配、发布时间时效与来源质量，按域名多样性吐出结果。
     */
    fun rank(
        query: String,
        resultLists: List<List<WebSearchHit>>,
        limit: Int,
        maxPerDomain: Int = 2,
        options: WebSearchRankOptions = WebSearchRankOptions(),
    ): List<WebSearchHit> {
        if (limit <= 0) return emptyList()
        val (startMs, endMs) = queryBounds(options)
        data class Acc(
            val hit: WebSearchHit,
            var rrf: Double = 0.0,
            var published: String = hit.published,
            var publishedMs: Long? = null,
            val snippets: MutableList<String> = mutableListOf(),
            val sources: LinkedHashSet<String> = linkedSetOf(),
        )
        val byUrl = linkedMapOf<String, Acc>()
        val filteredLists = resultLists.map { filterHitsBySites(it, options.allowedSites, options.excludeSites) }
        for (list in filteredLists) {
            list.forEachIndexed { rank, hit ->
                val publishedMs = parsePublishedMs(hit.published)
                if (publishedMs != null) {
                    if (startMs != null && publishedMs < startMs) return@forEachIndexed
                    if (endMs != null && publishedMs > endMs) return@forEachIndexed
                }
                val key = canonicalUrl(hit.url)
                val acc = byUrl.getOrPut(key) { Acc(hit) }
                acc.rrf += 1.0 / (60.0 + rank + 1.0)
                if (hit.snippet.isNotBlank() && acc.snippets.none { it == hit.snippet }) acc.snippets += hit.snippet
                if (hit.source.isNotBlank()) acc.sources += hit.source
                if (acc.publishedMs == null && publishedMs != null) {
                    acc.publishedMs = publishedMs
                    acc.published = formatPublished(hit.published)
                } else if (acc.published.isBlank() && hit.published.isNotBlank()) {
                    acc.published = formatPublished(hit.published)
                }
            }
        }
        val objective = options.objective.trim()
        val relevanceQueries = (listOf(query) + options.alternateQueries)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        data class Scored(val hit: WebSearchHit, val score: Double, val coverage: Double)
        val scored = byUrl.map { (_, acc) ->
            val base = acc.hit.copy(
                snippet = acc.snippets.joinToString(" … ").ifBlank { acc.hit.snippet }.take(400),
                source = acc.sources.joinToString("/"),
                published = if (acc.published.isNotBlank()) formatPublished(acc.published) else acc.published,
            )
            val lexical = relevanceQueries.maxOfOrNull { lexicalScore(it, base) } ?: 0.0
            val coverage = relevanceQueries.maxOfOrNull { termCoverage(it, base) } ?: 0.0
            // 召回排序只决定基础分；相关性权重远高于时效与来源加成，
            // 避免一两条刚发布但只擦到“最近”等字眼的新闻把整页结果顶掉。
            val score = acc.rrf * 5.0 +
                lexical * 1.6 +
                (if (objective.isNotEmpty()) lexicalScore(objective, base) * 0.25 else 0.0) +
                freshnessScore(acc.publishedMs, options, startMs, endMs) * 0.25 +
                authorityBoost(base.url) * 0.35
            Scored(base.copy(score = score), score, coverage)
        }.sortedWith(compareByDescending<Scored> { it.score }
            .thenByDescending { it.hit.title.length })
        val relevant = if (options.minTermCoverage > 0.0) {
            val passing = scored.filter { it.coverage >= options.minTermCoverage }
            if (passing.isNotEmpty()) passing else scored
        } else {
            scored
        }

        val selected = mutableListOf<WebSearchHit>()
        val domainCounts = mutableMapOf<String, Int>()
        val overflow = mutableListOf<WebSearchHit>()
        for (item in relevant) {
            val hit = item.hit
            val domain = domainOf(hit.url)
            val used = domainCounts[domain] ?: 0
            if (domain.isNotEmpty() && used >= maxPerDomain) {
                overflow += hit
            } else {
                selected += hit
                if (domain.isNotEmpty()) domainCounts[domain] = used + 1
            }
            if (selected.size >= limit) break
        }
        if (selected.size < limit) {
            for (hit in overflow) {
                if (selected.size >= limit) break
                selected += hit
            }
        }
        return selected.take(limit)
    }
}
