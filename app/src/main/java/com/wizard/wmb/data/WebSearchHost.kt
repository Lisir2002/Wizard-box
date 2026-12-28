package com.wizard.wmb.data

import com.wizard.wmb.core.agent.ContainerFiles
import com.wizard.wmb.core.agent.ContainerHttp
import com.wizard.wmb.core.agent.GithubCandidate
import com.wizard.wmb.core.agent.GithubSearchIntent
import com.wizard.wmb.core.agent.GithubSearchOptimizer
import com.wizard.wmb.core.agent.GithubSearchParser
import com.wizard.wmb.core.agent.GithubSearchPlanner
import com.wizard.wmb.core.agent.GithubSearchType
import com.wizard.wmb.core.agent.ScratchWorkspace
import com.wizard.wmb.core.agent.SearchFailureClassifier
import com.wizard.wmb.core.agent.SearchFailureCode
import com.wizard.wmb.core.agent.SearchProviderConfig
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.WebSearchFormatter
import com.wizard.wmb.core.agent.WebSearchHit
import com.wizard.wmb.core.agent.WebPageExtractor
import com.wizard.wmb.core.agent.WebSearchOptimizer
import com.wizard.wmb.core.agent.WebSearchParser
import com.wizard.wmb.core.agent.WebSearchRankOptions
import com.wizard.wmb.core.agent.rethrowIfCancellation
import com.wizard.wmb.core.agent.runCatchingCancellable
import com.wizard.wmb.core.web.WebAccountManager
import com.wizard.wmb.core.web.WebAccountSite
import com.wizard.wmb.core.web.WebAccountSites
import com.wizard.wmb.core.web.WebAccountState
import com.wizard.wmb.core.web.WebLoginGate
import com.wizard.wmb.core.web.WebLoginReason
import com.wizard.wmb.core.web.WebLoginRequirement
import com.wizard.wmb.linux.runtime.LinuxRuntimeHost
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 网页搜索编排：负责引擎路由、结果缓存、必应 / GitHub / 抖音解析与摘要整理。
 *
 * 容器命令、地址校验和通用 HTTP 抓取由 [AgentToolHost] 注入，
 * 这里只保留搜索业务本身的流程，避免把各工具实现堆在同一个文件里。
 *
 * 设计上参考主流搜索 API 的“查询规划 + 来源过滤 + 内容预算 + 可追溯摘录”链路：
 * 搜索只负责给出候选与证据片段，阅读细节仍由 web_fetch 或容器内脚本按需完成。
 */
internal class WebSearchHost(
    private val linux: LinuxRuntimeHost,
    private val mobileUserAgent: String,
    private val workspaceId: suspend () -> String,
    private val taskId: suspend () -> String,
    private val resolvePins: suspend (String) -> List<String>,
    private val fetchTextRetry: suspend (String, Map<String, String>, String, String?, Int, String?) -> String,
    /** 多站点网页账号会话：GitHub 代码搜索的登录守卫与 Cookie 复用 */
    private val webAccounts: WebAccountManager,
    /** 把站点 Cookie 写入私有 0600 文件并返回容器内路径；未登录返回 null */
    private val prepareCookieJar: suspend (String) -> String?,
) {

    private val searchCacheLimit = 16_000
    private val searchCacheDir = "/root/.cache/wizard-search"

    /** 必应会话 Cookie Jar：首次预热首页写入，后续搜索请求沿用同一文件复用会话 */
    private val bingCookieJarPath = searchCacheDir + "/bing.cookies"

    /** 串行保护必应预热，避免多个搜索同时去抢首页会话 Cookie */
    private val bingWarmMutex = Mutex()

    @Volatile
    private var bingWarmedAt = 0L

    @Volatile
    private var bingWarmFailedAt = 0L

    @Volatile
    private var bingLastRequestAt = 0L

    /** 串行保护必应页面请求，保持适度间隔降低被风控降级的概率 */
    private val bingRequestMutex = Mutex()


    private data class SearchRequest(
        val provider: String,
        val query: String,
        val objective: String,
        val queries: List<String>,
        val count: Int,
        val topPages: Int,
        val depth: String,
        val maxChars: Int,
        val timeRange: String,
        val publishedAfter: String,
        val publishedBefore: String,
        val allowedSites: List<String>,
        val excludeSites: List<String>,
        val rankOptions: WebSearchRankOptions,
        /** GitHub 通道的检索对象：auto / repositories / code / users / repo */
        val githubType: String = "auto",
    )

    suspend fun webSearch(
        query: String,
        engine: String,
        limit: Int,
        site: String,
        fetchTop: Int,
        timeRange: String = "",
        objective: String = "",
        queries: List<String> = emptyList(),
        allowedSites: List<String> = emptyList(),
        excludeSites: List<String> = emptyList(),
        publishedAfter: String = "",
        publishedBefore: String = "",
        depth: String = "balanced",
        maxChars: Int = 8_000,
        githubType: String = "auto",
    ): ToolOutcome {
        val text = query.replace(Regex("\\s+"), " ").trim()
        val cleanGithubType = githubType.trim().lowercase(Locale.ROOT).ifEmpty { "auto" }
        if (cleanGithubType !in GithubSearchPlanner.TYPES) {
            return ToolOutcome("github_type 只能是 auto、repositories、code、users、repo", true)
        }
        if (text.isEmpty()) return ToolOutcome("搜索关键词不能为空", true)
        if (text.length > 2000) return ToolOutcome("搜索关键词过长，请提炼到 2000 字符以内", true)
        val cleanObjective = objective.replace(Regex("\\s+"), " ").trim()
        if (cleanObjective.length > 500) return ToolOutcome("objective 过长，请控制在 500 字符以内", true)

        val cleanSite = WebSearchOptimizer.normalizeSite(site)
            ?: return ToolOutcome("site 不合法：" + site + "，请填写域名，例如 github.com", true)
        if (allowedSites.size > 10) return ToolOutcome("allowed_sites 最多 10 个", true)
        if (excludeSites.size > 10) return ToolOutcome("exclude_sites 最多 10 个", true)
        val allowed = mutableListOf<String>()
        if (cleanSite.isNotEmpty()) allowed += cleanSite
        for (raw in allowedSites) {
            if (raw.isBlank()) continue
            val normalized = WebSearchOptimizer.normalizeSiteFilter(raw)
                ?: return ToolOutcome("allowed_sites 含不合法项：" + raw + "，请填写域名或域名/路径前缀", true)
            if (normalized.isNotEmpty() && normalized !in allowed) allowed += normalized
        }
        val excluded = mutableListOf<String>()
        for (raw in excludeSites) {
            if (raw.isBlank()) continue
            val normalized = WebSearchOptimizer.normalizeSiteFilter(raw)
                ?: return ToolOutcome("exclude_sites 含不合法项：" + raw + "，请填写域名或域名/路径前缀", true)
            if (normalized.isNotEmpty() && normalized !in excluded) excluded += normalized
        }
        if (allowed.size > 10) return ToolOutcome("站点允许列表合计最多 10 个", true)

        val rangeRaw = timeRange.trim().lowercase(Locale.ROOT)
        val cleanRange = if (rangeRaw in setOf("", "any")) "" else rangeRaw
        if (cleanRange.isNotEmpty() && cleanRange !in setOf("hour", "day", "week", "month", "year")) {
            return ToolOutcome("time_range 只能是 any、hour、day、week、month、year", true)
        }
        val after = publishedAfter.trim()
        val before = publishedBefore.trim()
        val afterMs = if (after.isNotEmpty()) {
            WebSearchOptimizer.parseDateOnlyStart(after)
                ?: return ToolOutcome("published_after 必须是有效日期，格式 YYYY-MM-DD", true)
        } else null
        val beforeMs = if (before.isNotEmpty()) {
            WebSearchOptimizer.parseDateOnlyStart(before)
                ?: return ToolOutcome("published_before 必须是有效日期，格式 YYYY-MM-DD", true)
        } else null
        if (afterMs != null && beforeMs != null && afterMs > beforeMs) {
            return ToolOutcome("published_after 不能晚于 published_before", true)
        }

        val cleanDepth = depth.trim().lowercase(Locale.ROOT).ifEmpty { "balanced" }
        if (cleanDepth !in setOf("fast", "balanced", "deep")) {
            return ToolOutcome("depth 只能是 fast、balanced、deep", true)
        }
        val count = limit.coerceIn(1, 10)
        val rawTopPages = fetchTop.coerceIn(0, 3)
        val topPages = if (cleanDepth == "deep" && rawTopPages == 0) minOf(2, count) else rawTopPages
        val budget = maxChars.coerceIn(2_000, 12_000)
        if (queries.size > 4) return ToolOutcome("queries 最多 4 条", true)
        for (item in queries) {
            if (item.length > 200) return ToolOutcome("queries 中单条查询请控制在 200 字符以内", true)
        }
        val plannedQueries = WebSearchOptimizer.planQueries(text, queries, cleanDepth)
        val provider = resolveSearchProvider(engine, text)
        if (provider !in ALL_SEARCH_PROVIDERS) {
            return ToolOutcome("不支持的 engine：" + engine + "，可用 auto / bing / github / douyin", true)
        }
        val rankOptions = WebSearchRankOptions(
            objective = cleanObjective,
            timeRange = cleanRange,
            publishedAfter = after,
            publishedBefore = before,
            allowedSites = allowed,
            excludeSites = excluded,
        )
        val request = SearchRequest(
            provider = provider,
            query = text,
            objective = cleanObjective,
            queries = plannedQueries,
            count = count,
            topPages = topPages,
            depth = cleanDepth,
            maxChars = budget,
            timeRange = cleanRange,
            publishedAfter = after,
            publishedBefore = before,
            allowedSites = allowed,
            excludeSites = excluded,
            rankOptions = rankOptions,
            githubType = cleanGithubType,
        )
        val cacheKey = searchCacheKey(
            listOf(
                provider, text, cleanObjective, plannedQueries.joinToString("\u001e"), count.toString(),
                topPages.toString(), cleanDepth, budget.toString(), cleanRange, after, before,
                allowed.joinToString(","), excluded.joinToString(","), cleanGithubType,
            ),
        )
        val ttlSeconds = when {
            provider == "douyin" -> 300L
            provider == "github" -> 600L
            cleanRange == "hour" -> 120L
            cleanRange == "day" -> 300L
            else -> 900L
        }
        readSearchCache(cacheKey, ttlSeconds)?.let { cached ->
            return ToolOutcome(cached)
        }
        return try {
            val outcome = when (provider) {
                SearchProviderConfig.PRIMARY_GITHUB -> searchGithub(request)
                SearchProviderConfig.PRIMARY_DOUYIN -> searchDouyin(request)
                else -> searchBing(request)
            }
            // 登录引导卡片与结果都不写入缓存：登录后由用户点击「已登录，继续搜索」重新发起请求，
            // 不能让旧结果或 login_required 在登录成功后继续被命中
            if (!outcome.isError && outcome.artifact.isBlank() && outcome.output.isNotBlank() && topPages == 0) {
                writeSearchCache(cacheKey, outcome.output)
            }
            outcome
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            ToolOutcome("网页搜索失败：" + (error.message ?: "未知原因"), true)
        }
    }

    private fun resolveSearchProvider(requestedRaw: String, text: String): String {
        val requested = requestedRaw.trim().lowercase(Locale.ROOT).ifEmpty { SearchProviderConfig.PRIMARY_AUTO }
        if (requested != SearchProviderConfig.PRIMARY_AUTO) return requested
        val vertical = WebSearchOptimizer.detectEngine(SearchProviderConfig.PRIMARY_AUTO, text)
        if (vertical == SearchProviderConfig.PRIMARY_GITHUB || vertical == SearchProviderConfig.PRIMARY_DOUYIN) {
            return vertical
        }
        return SearchProviderConfig.PRIMARY_BING
    }

    private fun candidateLimit(req: SearchRequest): Int = when (req.depth) {
        "fast" -> (req.count * 2).coerceIn(5, 20)
        "deep" -> (req.count * 4).coerceIn(5, 30)
        else -> (req.count * 3).coerceIn(5, 24)
    }

    private fun queryNote(req: SearchRequest): String =
        if (req.queries.size > 1) {
            "（查询 " + req.queries.size + " 组：" + req.queries.joinToString(" | ").take(240) + "）"
        } else {
            ""
        }

    private fun filterNote(req: SearchRequest): String {
        val parts = mutableListOf<String>()
        if (req.allowedSites.isNotEmpty()) parts += "仅限 " + req.allowedSites.joinToString(", ")
        if (req.excludeSites.isNotEmpty()) parts += "排除 " + req.excludeSites.joinToString(", ")
        if (req.timeRange.isNotEmpty()) parts += "时效 " + req.timeRange
        if (req.publishedAfter.isNotEmpty() || req.publishedBefore.isNotEmpty()) {
            parts += "发布时间 " + req.publishedAfter.ifEmpty { "不限" } + " ~ " + req.publishedBefore.ifEmpty { "不限" }
        }
        return if (parts.isEmpty()) "" else "（过滤：" + parts.joinToString("；") + "）"
    }

    /** 把头部与结果块一起控制在 max_chars 预算内，保证不超过单次工具输出上限 */
    private fun renderSearchOutput(
        header: String,
        hits: List<WebSearchHit>,
        excerpts: Map<Int, String>,
        req: SearchRequest,
    ): ToolOutcome {
        val head = header.trimEnd()
        val bodyBudget = (req.maxChars - head.length - 2).coerceAtLeast(600)
        val body = WebSearchFormatter.formatHits(hits, excerpts, bodyBudget)
        return ToolOutcome(if (body.isBlank()) head else head + "\n\n" + body)
    }

    private fun filterHints(req: SearchRequest): String {
        val parts = mutableListOf<String>()
        if (req.allowedSites.isNotEmpty()) parts += "允许站点：" + req.allowedSites.joinToString(", ")
        if (req.excludeSites.isNotEmpty()) parts += "排除站点：" + req.excludeSites.joinToString(", ")
        if (req.timeRange.isNotEmpty()) parts += "时效：" + req.timeRange
        if (req.publishedAfter.isNotEmpty() || req.publishedBefore.isNotEmpty()) {
            parts += "发布时间：" + req.publishedAfter.ifEmpty { "不限" } + " ~ " + req.publishedBefore.ifEmpty { "不限" }
        }
        return if (parts.isEmpty()) "" else "；当前过滤条件 — " + parts.joinToString("；")
    }

    /**
     * 必应搜索：查询规划 + 先评估候选再选主力 + first 翻页补量 + 词面重排。
     *
     * 与本地验证接口的实测结论保持一致：
     * - 先预热必应首页拿完整会话 Cookie，再用同一 Cookie Jar 发搜索请求；
     * - 只请求移动 Safari HTML 结果页且绝不带 count 参数（带 count 会返回降级实体结果），
     *   RSS 通道实测始终降级，不再作为通道；
     * - 少量候选查询先各取第 1 页，按最高词面覆盖率挑出主力查询，再沿 first=1,6,11... 翻页补量；
     * - 所有页面的结果合并为单一有序列表后再交给 rank，避免每页 RRF 分数各自重置；
     * - 总请求数按深度控制（fast 1 次、balanced 最多 4 次、deep 最多 6 次），串行请求并带适度间隔。
     */
    private suspend fun searchBing(req: SearchRequest): ToolOutcome {
        // 时间范围只做本地过滤与排序加权，不再把“最近一年”之类的词拼进查询：
        // 中文多词查询追加这类提示后，必应反而更容易只召回含“最近”二字的无关新闻。
        val expanded = WebSearchOptimizer.expandBingQueries(req.queries)
        val queries = expanded.map { item ->
            WebSearchOptimizer.applySiteFilters(item, req.allowedSites, req.excludeSites)
        }.distinct()
        if (queries.isEmpty()) return ToolOutcome("搜索关键词不能为空", true)
        val collection = collectBingHits(queries, candidateLimit(req), bingRequestPlan(req.depth))
        if (collection.hits.isEmpty() && collection.lastError != null) {
            return ToolOutcome(
                "必应搜索失败：" + (collection.lastError.message ?: "未知原因") +
                    "；可以稍后重试，或改用 github / douyin 引擎。",
                true,
            )
        }
        val rankOptions = req.rankOptions.copy(
            alternateQueries = expanded,
            minTermCoverage = MIN_BING_TERM_COVERAGE,
            minMatchedTerms = MIN_BING_MATCHED_TERMS,
        )
        val hits = WebSearchOptimizer.rank(req.query, listOf(collection.hits), req.count, options = rankOptions)
        if (hits.isEmpty()) {
            val detail = filterHints(req)
            return ToolOutcome(
                "在必应搜索没有找到「" + req.query + "」的相关结果" + detail +
                    "。可以换个关键词、放宽站点/时间过滤或稍后重试。",
            )
        }
        WizardLogger.d(
            "WebSearchHost",
            "必应搜索「" + req.query.take(60) + "」深度 " + req.depth + "：请求 " + collection.requestCount +
                " 次，候选 " + collection.hits.size + " 条，执行查询 " + collection.executedQueries.joinToString(" | ").take(240),
        )
        val excerpts = fetchExcerpts(hits, req)
        return renderSearchOutput(
            "必应搜索「" + req.query + "」" + queryNote(req) + filterNote(req) +
                "共 " + hits.size + " 条结果（深度 " + req.depth + "，已去重并重排）：",
            hits, excerpts, req,
        )
    }

    /** 一次必应搜索的请求预算：候选查询数（各取第 1 页评估）与总请求次数上限 */
    private data class BingRequestPlan(val evalCandidates: Int, val maxRequests: Int)

    private fun bingRequestPlan(depth: String): BingRequestPlan = when (depth) {
        "fast" -> BingRequestPlan(evalCandidates = 1, maxRequests = 1)
        "deep" -> BingRequestPlan(evalCandidates = 3, maxRequests = 6)
        else -> BingRequestPlan(evalCandidates = 2, maxRequests = 4)
    }

    private class BingCollection(
        val hits: List<WebSearchHit>,
        val executedQueries: List<String>,
        val requestCount: Int,
        val lastError: Throwable?,
    )

    /**
     * 按请求预算采集必应移动 HTML 结果页。
     *
     * 第一阶段：少量候选查询各取第 1 页，按 [WebSearchOptimizer.bingQueryQualityOk] 筛选达标查询，
     * 并以最高词面覆盖率选出主力查询。
     * 第二阶段：沿主力查询 first=6,11,16... 翻页补量，直到去重候选达到 candidateTarget + 5；
     * 主力翻完仍不够时改用其余达标查询继续翻页。
     * 所有页面结果按首次出现顺序合并为单一列表（按规范化 URL 去重），再统一重排。
     */
    private suspend fun collectBingHits(
        queries: List<String>,
        candidateTarget: Int,
        plan: BingRequestPlan,
    ): BingCollection {
        val rawTarget = candidateTarget + BING_TARGET_SLACK
        val seen = HashSet<String>()
        val merged = ArrayList<WebSearchHit>()
        val executed = ArrayList<String>()
        var requests = 0
        var lastError: Throwable? = null

        suspend fun fetchPage(query: String, first: Int): List<WebSearchHit>? {
            if (query !in executed) executed += query
            requests++
            val page = try {
                bingRequestMutex.withLock {
                    val wait = BING_REQUEST_INTERVAL_MS - (System.currentTimeMillis() - bingLastRequestAt)
                    if (bingLastRequestAt > 0L && wait > 0L) delay(wait)
                    try {
                        fetchBingHtmlPage(query, first, BING_PAGE_RESULT_LIMIT)
                    } finally {
                        bingLastRequestAt = System.currentTimeMillis()
                    }
                }
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                lastError = error
                return null
            }
            for (hit in page) {
                if (seen.add(WebSearchOptimizer.canonicalUrl(hit.url))) merged += hit
            }
            return page
        }

        // 第一阶段：候选查询各取第 1 页，按最高词面覆盖率评估召回质量
        val goodQueries = ArrayList<Pair<Double, Int>>() // (confidence, candidate index)
        val candidates = queries.take(plan.evalCandidates)
        candidates.forEachIndexed { index, query ->
            if (requests >= plan.maxRequests) return@forEachIndexed
            val page = fetchPage(query, 1) ?: return@forEachIndexed
            if (page.isNotEmpty() && WebSearchOptimizer.bingQueryQualityOk(query, page)) {
                goodQueries += WebSearchOptimizer.bingPageConfidence(query, page) to index
            }
        }

        // 第二阶段：覆盖率最高的达标查询作为主力，覆盖率相同保留计划顺序靠前的
        if (goodQueries.isNotEmpty()) {
            goodQueries.sortWith(compareByDescending<Pair<Double, Int>> { it.first }.thenBy { it.second })
            val ordered = goodQueries.map { candidates[it.second] }
            for (lead in ordered) {
                if (requests >= plan.maxRequests || seen.size >= rawTarget) break
                var pagesDone = 1 // 第 1 页已在评估阶段取过，翻页从 first=6 开始
                while (requests < plan.maxRequests && seen.size < rawTarget) {
                    val first = 1 + pagesDone * BING_PAGE_STEP
                    val before = seen.size
                    val page = fetchPage(lead, first) ?: break
                    pagesDone++
                    if (page.isEmpty() || seen.size == before) break
                }
            }
        }
        return BingCollection(merged, executed, requests, lastError)
    }

    /** 预热必应首页：拿到 MUID/_SS/SRCHHPGUSR 等完整会话 Cookie 并写入 Cookie Jar */
    private suspend fun ensureBingWarmed() {
        if (bingWarmedAt > 0L && System.currentTimeMillis() - bingWarmedAt < BING_WARM_TTL_MS) return
        if (bingWarmFailedAt > 0L && System.currentTimeMillis() - bingWarmFailedAt < BING_WARM_RETRY_MS) return
        bingWarmMutex.withLock {
            val now = System.currentTimeMillis()
            if (bingWarmedAt > 0L && now - bingWarmedAt < BING_WARM_TTL_MS) return
            if (bingWarmFailedAt > 0L && now - bingWarmFailedAt < BING_WARM_RETRY_MS) return
            try {
                val page = fetchTextRetry(
                    BING_HOME_WARM_URL,
                    mapOf(
                        "User-Agent" to BING_MOBILE_SAFARI_UA,
                        "Accept" to "text/html,application/xhtml+xml",
                        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
                    ),
                    "GET",
                    null,
                    1,
                    bingCookieJarPath,
                )
                if (page.isNotBlank()) {
                    bingWarmedAt = System.currentTimeMillis()
                } else {
                    bingWarmFailedAt = System.currentTimeMillis()
                }
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                bingWarmFailedAt = System.currentTimeMillis()
            }
        }
    }

    /** 抓取一页必应移动 HTML 结果页；不带 count 参数，Cookie 由 Cookie Jar 统一携带 */
    private suspend fun fetchBingHtmlPage(query: String, first: Int, limit: Int): List<WebSearchHit> {
        ensureBingWarmed()
        val html = fetchTextRetry(
            WebSearchOptimizer.buildBingSearchUrl(query, first),
            mapOf(
                "User-Agent" to BING_MOBILE_SAFARI_UA,
                "Accept" to "text/html,application/xhtml+xml",
                "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
            ),
            "GET",
            null,
            2,
            bingCookieJarPath,
        )
        return WebSearchParser.parseBingHtml(html, limit)
    }

    // ———————————————————— GitHub 通道 ————————————————————

    private fun githubHtmlHeaders(site: WebAccountSite = WebAccountSites.GITHUB): Map<String, String> = mapOf(
        "User-Agent" to site.userAgent,
        "Accept" to "text/html,application/xhtml+xml",
        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
        "Referer" to "https://github.com/",
    )

    private fun githubApiHeaders(accept: String = "application/vnd.github+json"): Map<String, String> = mapOf(
        "Accept" to accept,
        "User-Agent" to WebAccountSites.GITHUB.userAgent,
        "X-GitHub-Api-Version" to "2022-11-28",
    )

    private fun loginRequiredOutcome(req: WebLoginRequirement): ToolOutcome = ToolOutcome(
        output = WebLoginGate.output(req),
        isError = false,
        artifact = WebLoginGate.artifact(req),
    )

    /** 统一的 GitHub 代码搜索登录引导：按当前站点状态生成已登录/已失效/缺少会话 Cookie 的结构化 login_required */
    private fun githubRequiredOutcome(req: SearchRequest): ToolOutcome {
        val site = WebAccountSites.GITHUB
        val requirement = webAccounts.loginRequirement(
            site.id, "代码搜索", req.query, "github", req.githubType.ifEmpty { "code" },
        ) ?: WebLoginGate.missingSessionCookie(site, "代码搜索", req.query, "github", req.githubType.ifEmpty { "code" })
        return loginRequiredOutcome(requirement)
    }

    private suspend fun searchGithub(req: SearchRequest): ToolOutcome {
        val intent = GithubSearchPlanner.plan(req.query, req.githubType)
        if (intent.type != GithubSearchType.Repo && intent.query.isBlank()) {
            return ToolOutcome(
                "GitHub 搜索需要具体的项目名、技术栈或功能关键词，不能只填写 GitHub 或开源项目。" +
                    "请在 query 中补充关键词，例如「个人主页 新拟态」。",
                true,
            )
        }
        return when (intent.type) {
            GithubSearchType.Repo -> searchGithubRepo(req, intent)
            GithubSearchType.Users -> searchGithubUsers(req, intent)
            GithubSearchType.Code -> searchGithubCode(req, intent)
            GithubSearchType.Repositories -> searchGithubRepositories(req, intent)
        }
    }

    /** 本地重排之后套用调用方传入的站点/时间过滤（保持既有排序） */
    private fun filterGithubHits(hits: List<WebSearchHit>, req: SearchRequest): List<WebSearchHit> {
        if (hits.isEmpty()) return hits
        var list = hits
        if (req.allowedSites.isNotEmpty() || req.excludeSites.isNotEmpty()) {
            list = WebSearchOptimizer.filterHitsBySites(list, req.allowedSites, req.excludeSites)
        }
        val now = System.currentTimeMillis()
        val afterMs = when {
            req.publishedAfter.isNotBlank() -> WebSearchOptimizer.parseDateOnlyStart(req.publishedAfter)
            req.timeRange.isNotBlank() -> timeRangeCutoffMs(req.timeRange, now)
            else -> null
        }
        val beforeMs = if (req.publishedBefore.isNotBlank()) {
            WebSearchOptimizer.parseDateOnlyStart(req.publishedBefore)?.let { it + 86_400_000L - 1 }
        } else null
        if (afterMs != null || beforeMs != null) {
            list = list.filter { hit ->
                val published = WebSearchOptimizer.parsePublishedMs(hit.published)
                if (published == null) return@filter true
                (afterMs == null || published >= afterMs) && (beforeMs == null || published <= beforeMs)
            }
        }
        return list
    }

    private fun timeRangeCutoffMs(range: String, nowMs: Long): Long? = when (range.lowercase(Locale.ROOT)) {
        "hour" -> nowMs - 3_600_000L
        "day" -> nowMs - 86_400_000L
        "week" -> nowMs - 7 * 86_400_000L
        "month" -> nowMs - 30 * 86_400_000L
        "year" -> nowMs - 365 * 86_400_000L
        else -> null
    }

    /** 已登录时准备私有 Cookie 文件路径；未登录或写入失败返回 null，由调用方决定是否匿名请求 */
    private suspend fun prepareLoggedInJarIfAny(siteId: String = WebAccountSites.GITHUB_ID): String? {
        if (webAccounts.stateOf(siteId) !is WebAccountState.LoggedIn) return null
        return runCatching { prepareCookieJar(siteId) }.getOrNull()
    }

    private fun failureCode(signals: List<String>): SearchFailureCode =
        if (signals.isEmpty()) SearchFailureCode.EMPTY_RESULT else SearchFailureClassifier.classify(signals)

    /** Bing 站内兜底：结果诚实标注来源为 Bing，不冒充 GitHub 原生结果 */
    private suspend fun githubBingFallback(
        req: SearchRequest,
        fallbackQuery: String,
        headline: String,
        limit: Int,
    ): ToolOutcome? {
        if (fallbackQuery.isBlank()) return null
        return try {
            val raw = bingSearch(fallbackQuery, limit, req.depth)
            val githubOnly = raw.filter { isGithubResult(it.url) }
            val fallbackHits = WebSearchOptimizer.rank(
                req.query,
                listOf(githubOnly),
                req.count,
                maxPerDomain = req.count,
                options = req.rankOptions,
            )
            if (fallbackHits.isEmpty()) {
                null
            } else {
                val excerpts = fetchExcerpts(fallbackHits, req)
                renderSearchOutput(
                    headline + "「" + req.query + "」" + filterNote(req) + "共 " + fallbackHits.size +
                        " 条结果（通道：Bing 站内兜底；来源：Bing 网页搜索，非 GitHub 原生结果，仅作降级参考）：",
                    fallbackHits, excerpts, req,
                )
            }
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            null
        }
    }

    /**
     * 仓库搜索：优先官方 REST `/search/repositories`（未认证 10 次/分钟），失败或为空时网页 SSR 兜底，再不行才 Bing 兜底。
     * 默认按 GitHub 相关度 + 本地词面/stars/更新时间重排；只有「高星/热门/star 最多」或显式 stars: 才强制 stars 降序。
     */
    private suspend fun searchGithubRepositories(req: SearchRequest, intent: GithubSearchIntent): ToolOutcome {
        val text = req.query
        val limit = candidateLimit(req)
        val query = WebSearchOptimizer.buildGithubSearchQuery(intent.query)
        if (query.isBlank()) {
            return ToolOutcome(
                "GitHub 搜索需要具体的项目名、技术栈或功能关键词，不能只填写 GitHub 或开源项目。" +
                    "请在 query 中补充关键词，例如「个人主页 新拟态」。",
                true,
            )
        }
        val failures = ArrayList<String>()
        val signals = ArrayList<String>()
        var candidates: List<GithubCandidate> = emptyList()
        var channel = ""

        // 通道一：官方 REST 仓库搜索
        val apiUrl = "https://api.github.com/search/repositories?q=" + encode(query) +
            "&per_page=" + limit.coerceIn(1, 50) +
            if (intent.forceStars) "&sort=stars&order=desc" else ""
        try {
            val json = fetchTextRetry(apiUrl, githubApiHeaders(), "GET", null, 2, null)
            val parsed = GithubSearchParser.parseRepositorySearchApi(json, limit)
            if (parsed.parsed) {
                candidates = parsed.items
                channel = "GitHub REST API /search/repositories"
            } else {
                val detail = parsed.error.ifBlank { "解析失败" }
                failures += "REST API：" + detail
                signals += detail
            }
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            failures += "REST API：" + detail
            signals += detail
        }

        // 通道二：GitHub 网页搜索 SSR 兜底（已登录时附带 Cookie）
        if (candidates.isEmpty()) {
            try {
                val jar = prepareLoggedInJarIfAny()
                val htmlUrl = "https://github.com/search?q=" + encode(query) + "&type=repositories" +
                    if (intent.forceStars) "&s=stars&o=desc" else ""
                val html = fetchTextRetry(htmlUrl, githubHtmlHeaders(), "GET", null, 2, jar)
                val webCandidates = GithubSearchParser.parseRepositorySearchHtml(html, limit)
                if (webCandidates.isNotEmpty()) {
                    candidates = webCandidates
                    channel = "GitHub 网页搜索（SSR 兜底）"
                } else {
                    failures += "网页搜索：未解析到仓库结果"
                    signals += "网页搜索未解析到结果"
                }
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                failures += "网页搜索：" + detail
                signals += detail
            }
        }

        if (candidates.isNotEmpty()) {
            val ranked = GithubSearchOptimizer.rankRepositories(
                query = intent.query,
                candidates = candidates,
                limit = limit,
                forceStars = intent.forceStars,
                nowMs = System.currentTimeMillis(),
            )
            val hits = filterGithubHits(ranked, req)
            if (hits.isNotEmpty()) {
                val orderNote = if (intent.forceStars) "按 stars 降序" else "按 GitHub 相关度 + 本地词面/stars/更新时间重排"
                val queryNote = if (intent.query != text.trim()) {
                    "（检索词：" + intent.query + "；匹配仓库名称、描述和 README）"
                } else {
                    "（匹配仓库名称、描述和 README）"
                }
                val excerpts = fetchExcerpts(hits, req)
                return renderSearchOutput(
                    "GitHub 仓库搜索「" + text + "」" + queryNote + filterNote(req) + "共 " + hits.size +
                        " 条结果（来源：" + channel + "；" + orderNote + "；深度 " + req.depth + "，已去重）：",
                    hits, excerpts, req,
                )
            }
        }

        // 通道三：Bing 站内兜底，如实标注来源
        val code = failureCode(signals)
        val headline = if (failures.isNotEmpty()) {
            "GitHub 仓库搜索直连通道不可用 [" + code.name + "]，已自动改用 Bing 站内检索（来源：Bing）"
        } else {
            "GitHub 仓库搜索没有匹配结果 [" + SearchFailureCode.EMPTY_RESULT.name + "]，已自动改用 Bing 站内检索（来源：Bing）"
        }
        githubBingFallback(req, WebSearchOptimizer.buildGithubFallbackQuery(text), headline, limit)?.let { return it }

        if (failures.isNotEmpty()) {
            val detail = failures.joinToString("；").take(500)
            WizardLogger.w("AgentToolHost", "GitHub 仓库搜索各通道均失败 [" + code.name + "]：" + detail.take(400))
            return ToolOutcome(
                "GitHub 仓库搜索失败 [" + code.name + "]：已自动尝试 REST API、网页搜索和 Bing 站内兜底，均未成功。\n" +
                    "失败详情：" + detail + "\n建议：" + SearchFailureClassifier.describe(code),
                true,
            )
        }
        return ToolOutcome(
            "在 GitHub 仓库搜索没有找到「" + text + "」的相关仓库 [" + SearchFailureCode.EMPTY_RESULT.name + "]" +
                filterHints(req) + "\n建议：" + SearchFailureClassifier.describe(SearchFailureCode.EMPTY_RESULT),
        )
    }

    /**
     * 用户搜索：`@login` / 精确登录名先直查 `/users/{login}` 置顶；其余走 `/search/users` 并用 `/users/{login}`
     * 补全 followers 后按 followers 降序；REST 失败时网页 SSR 兜底，来源标签如实说明。
     */
    private suspend fun searchGithubUsers(req: SearchRequest, intent: GithubSearchIntent): ToolOutcome {
        val text = req.query
        val limit = candidateLimit(req)
        val keyword = intent.query.ifBlank { intent.login }
        if (keyword.isBlank()) {
            return ToolOutcome("GitHub 用户搜索需要用户名或关键词，例如「@octocat」或「Rust 开发者」。", true)
        }
        val exactLogin = intent.login
        val failures = ArrayList<String>()
        val signals = ArrayList<String>()
        var candidates: List<GithubCandidate> = emptyList()
        var channel = ""

        // 精确登录名直查
        if (exactLogin.isNotBlank()) {
            try {
                val json = fetchTextRetry(
                    "https://api.github.com/users/" + encode(exactLogin),
                    githubApiHeaders(), "GET", null, 2, null,
                )
                val parsed = GithubSearchParser.parseUserProfileApi(json)
                if (parsed.parsed && parsed.items.isNotEmpty()) {
                    candidates = parsed.items
                    channel = "GitHub REST API /users/{login} 精确直查"
                }
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                failures += "用户直查：" + detail
                signals += detail
            }
        }

        // REST 用户搜索（精确直查未命中或没有精确登录名时）
        if (candidates.isEmpty()) {
            try {
                val json = fetchTextRetry(
                    "https://api.github.com/search/users?q=" + encode(keyword) + "&per_page=" + limit.coerceIn(1, 50),
                    githubApiHeaders(), "GET", null, 2, null,
                )
                val parsed = GithubSearchParser.parseUserSearchApi(json, limit)
                if (parsed.parsed && parsed.items.isNotEmpty()) {
                    candidates = enrichGithubFollowers(parsed.items)
                    channel = "GitHub REST API /search/users（followers 经 /users/{login} 补全）"
                } else if (!parsed.parsed) {
                    failures += "REST 用户搜索：" + parsed.error.ifBlank { "解析失败" }
                    signals += parsed.error
                }
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                failures += "REST 用户搜索：" + detail
                signals += detail
            }
        }

        // 网页 SSR 兜底
        if (candidates.isEmpty()) {
            try {
                val jar = prepareLoggedInJarIfAny()
                val html = fetchTextRetry(
                    "https://github.com/search?q=" + encode(keyword) + "&type=users",
                    githubHtmlHeaders(), "GET", null, 2, jar,
                )
                val webCandidates = GithubSearchParser.parseUserSearchHtml(html, limit)
                if (webCandidates.isNotEmpty()) {
                    candidates = webCandidates
                    channel = "GitHub 网页搜索（SSR 兜底，网页未提供 followers 时按原始顺序）"
                } else {
                    failures += "网页搜索：未解析到用户结果"
                    signals += "网页搜索未解析到结果"
                }
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                failures += "网页搜索：" + detail
                signals += detail
            }
        }

        if (candidates.isNotEmpty()) {
            val ranked = GithubSearchOptimizer.rankUsers(keyword, candidates, req.count, exactLogin = exactLogin)
            val hits = filterGithubHits(ranked, req)
            if (hits.isNotEmpty()) {
                val orderNote = if (exactLogin.isNotBlank()) "精确登录名置顶，其余按 followers 降序" else "按 followers 降序"
                val excerpts = fetchExcerpts(hits, req)
                return renderSearchOutput(
                    "GitHub 用户搜索「" + text + "」" + filterNote(req) + "共 " + hits.size +
                        " 条结果（来源：" + channel + "；" + orderNote + "；已去重）：",
                    hits, excerpts, req,
                )
            }
        }

        val code = failureCode(signals)
        val headline = if (failures.isNotEmpty()) {
            "GitHub 用户搜索直连通道不可用 [" + code.name + "]，已自动改用 Bing 站内检索（来源：Bing）"
        } else {
            "GitHub 用户搜索没有匹配结果 [" + SearchFailureCode.EMPTY_RESULT.name + "]，已自动改用 Bing 站内检索（来源：Bing）"
        }
        githubBingFallback(req, WebSearchOptimizer.buildGithubFallbackQuery(keyword), headline, limit)?.let { return it }

        if (failures.isNotEmpty()) {
            val detail = failures.joinToString("；").take(500)
            return ToolOutcome(
                "GitHub 用户搜索失败 [" + code.name + "]：失败详情：" + detail + "\n建议：" + SearchFailureClassifier.describe(code),
                true,
            )
        }
        return ToolOutcome(
            "在 GitHub 没有找到「" + text + "」的相关用户 [" + SearchFailureCode.EMPTY_RESULT.name + "]" + filterHints(req) +
                "\n建议：" + SearchFailureClassifier.describe(SearchFailureCode.EMPTY_RESULT),
        )
    }

    /** 为 REST 用户搜索候选补全 followers（最多前 5 位，失败按 0 处理，不影响其它候选） */
    private suspend fun enrichGithubFollowers(items: List<GithubCandidate>): List<GithubCandidate> = coroutineScope {
        val head = items.take(5)
        val enriched = head.map { candidate ->
            async {
                val login = candidate.hit.title.trim()
                if (login.isBlank()) return@async candidate
                try {
                    val json = fetchTextRetry(
                        "https://api.github.com/users/" + encode(login),
                        githubApiHeaders(), "GET", null, 1, null,
                    )
                    val profile = GithubSearchParser.parseUserProfileApi(json).items.firstOrNull()
                    if (profile != null) {
                        candidate.copy(followers = profile.followers, description = profile.description)
                    } else {
                        candidate
                    }
                } catch (error: Throwable) {
                    error.rethrowIfCancellation()
                    candidate
                }
            }
        }.awaitAll()
        enriched + items.drop(5)
    }

    /**
     * 代码内容搜索：需要 GitHub 登录态。
     * 未登录 / 会话失效 → 结构化 login_required（卡片 + 输出），绝不编造结果；
     * 已登录 → 用私有 0600 Cookie 文件走 GitHub 网页 type=code 并容错解析；
     * 解析为空或网络失败时回退 Bing 站内检索并如实标注来源。
     */
    private suspend fun searchGithubCode(req: SearchRequest, intent: GithubSearchIntent): ToolOutcome {
        val site = WebAccountSites.GITHUB
        // 可复用的登录守卫：先看本地登录态
        webAccounts.loginRequirement(site.id, "代码搜索", req.query, "github", req.githubType.ifEmpty { "code" })
            ?.let { return loginRequiredOutcome(it) }
        val jarPath = runCatching { prepareCookieJar(site.id) }.getOrNull()
        if (jarPath.isNullOrBlank()) {
            webAccounts.markExpired(site.id, "缺少会话 Cookie")
            return loginRequiredOutcome(
                WebLoginGate.missingSessionCookie(site, "代码搜索", req.query, "github", req.githubType.ifEmpty { "code" }),
            )
        }
        val limit = candidateLimit(req)
        val failures = ArrayList<String>()
        val signals = ArrayList<String>()
        var html: String? = null
        try {
            html = fetchTextRetry(
                "https://github.com/search?q=" + encode(intent.query) + "&type=code",
                githubHtmlHeaders(site),
                "GET",
                null,
                2,
                jarPath,
            )
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            failures += "GitHub 网页代码搜索：" + detail
            signals += detail
            if (detail.contains("HTTP 401")) {
                webAccounts.markExpired(site.id, "登录会话已失效")
                return githubRequiredOutcome(req)
            }
        }
        if (html != null) {
            if (GithubSearchParser.isGithubSignInPage(html)) {
                // GitHub 把未认证/失效会话重定向到了登录页：标记会话失效并返回登录引导
                webAccounts.markExpired(site.id, "登录会话已失效")
                return githubRequiredOutcome(req)
            }
            val candidates = GithubSearchParser.parseCodeSearchHtml(html, limit)
            if (candidates.isNotEmpty()) {
                val ranked = GithubSearchOptimizer.rankCode(intent.query, candidates, limit)
                val hits = filterGithubHits(ranked, req)
                if (hits.isNotEmpty()) {
                    val excerpts = fetchExcerpts(hits, req)
                    return renderSearchOutput(
                        "GitHub 代码搜索「" + req.query + "」" + filterNote(req) + "共 " + hits.size +
                            " 条结果（来源：GitHub 网页搜索 type=code，已使用登录态；按词面相关重排，已去重）：",
                        hits, excerpts, req,
                    )
                }
            } else {
                failures += "GitHub 网页代码搜索：未解析到代码结果"
                signals += "网页代码搜索未解析到结果"
            }
        }
        val headline = "GitHub 代码搜索未返回可解析结果，已回退 Bing 站内检索（来源：Bing，非 GitHub 原生代码结果）"
        githubBingFallback(req, WebSearchOptimizer.buildGithubFallbackQuery(req.query), headline, limit)?.let { return it }
        return ToolOutcome(
            "GitHub 代码搜索没有找到「" + req.query + "」的相关代码结果" + filterHints(req) +
                "。可以换更精确的关键词（如函数名、符号名），或改用 github_type=repositories 搜仓库。",
        )
    }

    /**
     * 单仓库直查：github_type=repo 或查询里带 GitHub 仓库链接 / owner/repo 时使用。
     * 优先官方 REST `/repos/{owner}/{repo}`，失败时网页兜底，再不行 Bing 站内兜底（如实标注来源）。
     */
    private suspend fun searchGithubRepo(req: SearchRequest, intent: GithubSearchIntent): ToolOutcome {
        val ownerRepo = intent.ownerRepo
        if (ownerRepo.isBlank()) {
            return ToolOutcome(
                "github_type=repo 需要提供仓库链接（https://github.com/owner/repo）或 owner/repo 形式的仓库名。",
                true,
            )
        }
        val segments = ownerRepo.split("/")
        val failures = ArrayList<String>()
        val signals = ArrayList<String>()
        var candidate: GithubCandidate? = null
        var channel = ""
        try {
            val json = fetchTextRetry(
                "https://api.github.com/repos/" + segments.joinToString("/") { encode(it) },
                githubApiHeaders(), "GET", null, 2, null,
            )
            val parsed = GithubSearchParser.parseRepositoryProfileApi(json)
            if (parsed.parsed && parsed.items.isNotEmpty()) {
                candidate = parsed.items.first()
                channel = "GitHub REST API /repos/{owner}/{repo}"
            } else {
                failures += "REST API：" + parsed.error.ifBlank { "解析失败" }
                signals += parsed.error
            }
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            failures += "REST API：" + detail
            signals += detail
        }
        if (candidate == null) {
            try {
                val jar = prepareLoggedInJarIfAny()
                val html = fetchTextRetry(
                    "https://github.com/" + segments.joinToString("/") { encode(it) },
                    githubHtmlHeaders(), "GET", null, 2, jar,
                )
                val page = if (GithubSearchParser.isGithubSignInPage(html)) {
                    null
                } else {
                    GithubSearchParser.parseRepositoryHtmlPage(html, ownerRepo)
                }
                if (page != null) {
                    candidate = page
                    channel = "GitHub 网页仓库页（兜底）"
                } else {
                    failures += "网页仓库页：未解析到仓库信息"
                    signals += "网页仓库页未解析到结果"
                }
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                failures += "网页仓库页：" + detail
                signals += detail
            }
        }
        val found = candidate
        if (found != null) {
            val hits = filterGithubHits(listOf(found.hit), req)
            if (hits.isNotEmpty()) {
                val excerpts = fetchExcerpts(hits, req)
                return renderSearchOutput(
                    "GitHub 仓库「" + ownerRepo + "」" + filterNote(req) + "共 " + hits.size +
                        " 条结果（来源：" + channel + "）：",
                    hits, excerpts, req,
                )
            }
        }
        val code = failureCode(signals)
        val headline = "GitHub 仓库「" + ownerRepo + "」直查不可用 [" + code.name + "]，已自动改用 Bing 站内检索（来源：Bing）"
        githubBingFallback(req, WebSearchOptimizer.buildGithubFallbackQuery("github " + ownerRepo), headline, candidateLimit(req))
            ?.let { return it }
        val detail = failures.joinToString("；").take(400)
        return ToolOutcome(
            "没有找到 GitHub 仓库「" + ownerRepo + "」[" + code.name + "]" + (if (detail.isNotBlank()) "：$detail" else "") +
                "\n建议：确认 owner/repo 拼写正确，或改用 github_type=repositories 搜索关键词。",
            failures.isNotEmpty(),
        )
    }

    private fun isGithubResult(url: String): Boolean {
        val domain = WebSearchOptimizer.domainOf(url)
        return domain == "github.com" || domain.endsWith(".github.com")
    }

    private suspend fun searchDouyin(req: SearchRequest): ToolOutcome {
        val text = req.query
        val candidateLimit = candidateLimit(req)
        val mobileHtml = runCatchingCancellable {
            val file = downloadSearchPageToScratch(
                url = WebSearchOptimizer.buildDouyinMobileSearchUrl(text),
                headers = mapOf(
                    "User-Agent" to mobileUserAgent,
                    "Accept" to "text/html,application/xhtml+xml",
                    "Accept-Language" to "zh-CN,zh;q=0.9",
                ),
                prefix = "douyin-search",
            )
            try {
                withContext(Dispatchers.IO) { file.readText(Charsets.UTF_8) }
            } finally {
                withContext(Dispatchers.IO) { runCatching { file.delete() } }
            }
        }.getOrNull().orEmpty()
        val mobileHits = WebSearchOptimizer.rank(
            text,
            listOf(WebSearchParser.parseDouyinMobileHtml(mobileHtml, candidateLimit)),
            req.count,
            maxPerDomain = req.count,
            options = req.rankOptions,
        )
        if (mobileHits.isNotEmpty()) {
            val excerpts = fetchExcerpts(mobileHits, req)
            return renderSearchOutput(
                "抖音移动端搜索「" + text + "」" + queryNote(req) + filterNote(req) +
                    "共 " + mobileHits.size + " 条结果（深度 " + req.depth + "，已去重并重排）：",
                mobileHits, excerpts, req,
            )
        }
        val regexHits = WebSearchOptimizer.rank(
            text,
            listOf(WebSearchParser.parseDouyinHtml(mobileHtml, candidateLimit)),
            req.count,
            maxPerDomain = req.count,
            options = req.rankOptions,
        )
        if (regexHits.isNotEmpty()) {
            val excerpts = fetchExcerpts(regexHits, req)
            return renderSearchOutput(
                "抖音搜索「" + text + "」" + queryNote(req) + filterNote(req) +
                    "共 " + regexHits.size + " 条结果（深度 " + req.depth + "，已去重并重排）：",
                regexHits, excerpts, req,
            )
        }
        val fallbackSite = req.allowedSites.firstOrNull()?.substringBefore('/').orEmpty().ifBlank { "douyin.com" }
        val fallbackQuery = "site:" + fallbackSite + " " + text
        val fallback = runCatchingCancellable { bingSearch(fallbackQuery, candidateLimit, req.depth) }.getOrElse { emptyList() }
        val hits = WebSearchOptimizer.rank(text, listOf(fallback), req.count, options = req.rankOptions)
        if (hits.isEmpty()) {
            return ToolOutcome(
                "抖音搜索「" + text + "」没有返回结果（可能该词在抖音内容较少，或页面校验未通过）" +
                    filterHints(req) + "。可以换用更短的关键词，或改用 web_search 搜索「" + text + " 抖音」相关内容。",
                true,
            )
        }
        val excerpts = fetchExcerpts(hits, req)
        return renderSearchOutput(
            "抖音移动端搜索未直接返回结果；以下是必应对抖音内容的站内检索" + filterNote(req) +
                "（共 " + hits.size + " 条，已去重并重排）：",
            hits, excerpts, req,
        )
    }

    /**
     * 把体积较大的搜索页直接下载到当前任务的临时目录 logs/ 下再读取。
     *
     * 普通 HTTP 通道只回传前 480KB，而抖音移动端搜索页超过 1MB，内嵌数据位于靠后位置，
     * 截断后会拿不到完整 JSON；落盘后再读取可以完整解析，并在解析后删除临时文件。
     */
    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private suspend fun downloadSearchPageToScratch(
        url: String,
        headers: Map<String, String>,
        prefix: String,
        maxBytes: Long = 8L * 1024L * 1024L,
    ): File {
        ContainerHttp.validateHeaders(headers)?.let { throw IllegalArgumentException(it) }
        if (!linux.ensureCurl()) throw IllegalStateException("容器内缺少 curl 且安装失败，无法下载搜索页")
        val workspaceId = workspaceId()
        val taskId = taskId()
        val hostDir = File(ScratchWorkspace.ensureTask(linux.workDir(workspaceId), taskId), ScratchWorkspace.LOGS_DIR)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val name = prefix + "-" + stamp + ".html"
        val hostFile = File(hostDir, name)
        val containerFile = ScratchWorkspace.containerPath(taskId) + "/" + ScratchWorkspace.LOGS_DIR + "/" + name
        val headerArgs = headers.entries.joinToString(" ") { (key, value) ->
            "--header " + ContainerFiles.quote("$key: $value")
        }
        val headerPart = if (headerArgs.isBlank()) "" else "$headerArgs "
        var current = url
        var hops = 0
        try {
            while (true) {
                val pinArgs = resolvePins(current)
                val pinPart = if (pinArgs.isEmpty()) "" else pinArgs.joinToString(" ") + " "
                val command = """
                    set +e
                    d=${'$'}(mktemp -d /tmp/wizard-search.XXXXXX 2>/dev/null) || exit 1
                    trap 'rm -rf "${'$'}d"' EXIT
                    code=${'$'}(/usr/bin/curl -sS --connect-timeout 10 --max-time 25 --proto '=http,https' --max-redirs 0 --max-filesize $maxBytes $pinPart$headerPart-o ${ContainerFiles.quote(containerFile)} -D "${'$'}d/hdr" -w '%{http_code}' -- ${ContainerFiles.quote(current)} 2>"${'$'}d/err")
                    rc=${'$'}?
                    if [ ${'$'}rc -ne 0 ]; then echo "__WIZARD_DL_ERROR__"; tail -c 300 "${'$'}d/err"; exit 1; fi
                    printf '__WIZARD_DL_CODE__%s\n' "${'$'}code"
                    cat "${'$'}d/hdr"
                """.trimIndent()
                val result = linux.run(command, 60_000L)
                if (result.exitCode != 0 || !hostFile.isFile) {
                    val detail = result.output.replace("__WIZARD_DL_ERROR__", "").trim().take(300)
                        .ifEmpty { "退出码 " + result.exitCode }
                    throw IllegalStateException("下载搜索页失败：" + detail)
                }
                val normalizedOutput = result.output.replace("\r\n", "\n")
                val codeLine = normalizedOutput.lineSequence().firstOrNull { it.startsWith("__WIZARD_DL_CODE__") }
                    ?: throw IllegalStateException("下载搜索页失败：容器没有返回状态码")
                val status = codeLine.removePrefix("__WIZARD_DL_CODE__").trim().toIntOrNull()
                    ?: throw IllegalStateException("下载搜索页失败：无法解析状态码")
                if (status in 200..299) break
                if (status in 300..399) {
                    if (hops >= 5) throw IllegalStateException("下载搜索页失败：重定向次数过多")
                    val headerText = normalizedOutput.lines()
                        .dropWhile { !it.startsWith("__WIZARD_DL_CODE__") }
                        .drop(1)
                        .joinToString("\n")
                    val location = Regex("(?im)^location:\\s*(.+?)\\s*$").findAll(headerText)
                        .map { it.groupValues[1] }.lastOrNull()
                        ?: throw IllegalStateException("下载搜索页失败：HTTP $status 没有 Location 响应头")
                    current = runCatching { URI(current).resolve(location.trim()).toString() }.getOrNull()
                        ?: throw IllegalStateException("下载搜索页失败：重定向地址无效")
                    hops++
                    continue
                }
                throw IllegalStateException("下载搜索页失败：HTTP $status")
            }
        } catch (error: Throwable) {
            runCatching { hostFile.delete() }
            throw error
        }
        if (hostFile.length() > maxBytes) {
            val tooLarge = hostFile.length()
            runCatching { hostFile.delete() }
            throw IllegalStateException("搜索页体积过大（" + formatBytes(tooLarge) + "）")
        }
        return hostFile
    }

    /**
     * GitHub / 抖音通道的必应站内兜底：与主必应通道共用同一套移动 HTML + Cookie Jar + 翻页采集流程。
     * 不抛出未命中异常，失败时返回空列表由调用方决定是否回退。
     */
    private suspend fun bingSearch(query: String, limit: Int, depth: String = "balanced"): List<WebSearchHit> {
        return collectBingHits(listOf(query), limit, bingRequestPlan(depth)).hits
    }

    /** 抓取排在前面的结果网页，并只提取与查询/目标相关的少量正文 */
    private suspend fun fetchExcerpts(
        hits: List<WebSearchHit>,
        req: SearchRequest,
    ): Map<Int, String> {
        if (req.topPages <= 0) return emptyMap()
        val targets = hits.take(req.topPages)
        val focus = listOf(req.query, req.objective).filter { it.isNotBlank() }.joinToString(" ")
        val passages = if (req.depth == "deep") 3 else 2
        val chars = when (req.depth) {
            "fast" -> 480
            "deep" -> 900
            else -> 650
        }
        val excerpts = coroutineScope {
            targets.map { hit ->
                async {
                    runCatchingCancellable {
                        val html = fetchTextRetry(
                            hit.url,
                            mapOf(
                                "User-Agent" to mobileUserAgent,
                                "Accept" to "text/html,application/xhtml+xml",
                            ),
                            "GET",
                            null,
                            1,
                            null,
                        )
                        WebPageExtractor.extract(html, focus, maxPassages = passages, maxChars = chars)
                    }.getOrDefault("")
                }
            }.awaitAll()
        }
        val result = linkedMapOf<Int, String>()
        excerpts.forEachIndexed { index, excerpt ->
            if (excerpt.isNotBlank()) result[index] = excerpt
        }
        return result
    }

    private fun searchCacheKey(parts: List<String>): String {
        val raw = parts.joinToString("\u001f")
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** 从容器缓存目录读取仍在有效期内的搜索结果 */
    private suspend fun readSearchCache(key: String, ttlSeconds: Long): String? {
        val path = searchCacheDir + "/" + key + ".txt"
        val quoted = ContainerFiles.quote(path)
        val script = "f=$quoted; [ -f \"\$f\" ] || exit 5; " +
            "now=\$(date +%s 2>/dev/null || echo 0); m=\$(stat -c %Y \"\$f\" 2>/dev/null || echo 0); " +
            "age=\$((now - m)); [ \"\$age\" -ge 0 ] && [ \"\$age\" -le $ttlSeconds ] || exit 4; " +
            "cat -- \"\$f\""
        val result = linux.run(script, 10_000L)
        if (result.exitCode == 0 && result.output.isNotBlank()) return result.output.trimEnd()
        return null
    }

    /** 把搜索结果写入容器缓存目录 */
    private suspend fun writeSearchCache(key: String, text: String) {
        val path = searchCacheDir + "/" + key + ".txt"
        for (command in ContainerFiles.writeCommands(path, text.take(searchCacheLimit), append = false)) {
            val result = linux.run(command, 10_000L)
            if (result.exitCode != 0) return
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        val ALL_SEARCH_PROVIDERS = setOf(
            SearchProviderConfig.PRIMARY_BING,
            SearchProviderConfig.PRIMARY_GITHUB,
            SearchProviderConfig.PRIMARY_DOUYIN,
        )

        /** 预热必应首页：取得完整会话 Cookie 后，中文长查询才不会退化成首词词典释义或官网首页 */
        const val BING_HOME_WARM_URL = "https://www.bing.com/?setlang=zh-CN&cc=CN"
        const val BING_MOBILE_SAFARI_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_6 like Mac OS X) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/17.6 Mobile/15E148 Safari/604.1"
        /** 预热会话有效期与失败后的重试间隔 */
        const val BING_WARM_TTL_MS = 30L * 60L * 1000L
        const val BING_WARM_RETRY_MS = 30L * 1000L
        /** 必应翻页步长：移动结果页每页约 5 条有机结果，翻页用 first=1,6,11,16... */
        const val BING_PAGE_STEP = 5
        const val BING_PAGE_RESULT_LIMIT = 20
        /** 翻页补量目标 = 候选目标 + 余量，达到后停止翻页 */
        const val BING_TARGET_SLACK = 5
        /** 串行请求之间的适度间隔，降低同一 IP 高频请求被降级召回的概率 */
        const val BING_REQUEST_INTERVAL_MS = 350L
        /** 重排时要求的最低词面覆盖率：过滤只擦到“最近”等单个常见词的无关新闻 */
        const val MIN_BING_TERM_COVERAGE = 0.12
        /** 同时要求至少命中 2 个不同查询词项，避免只擦到“深圳”“小米”这类常见词的结果混入 */
        const val MIN_BING_MATCHED_TERMS = 2
    }
}
