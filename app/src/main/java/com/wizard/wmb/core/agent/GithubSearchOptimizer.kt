package com.wizard.wmb.core.agent

import java.net.URI
import java.util.Locale

/**
 * GitHub 各类型结果的本地排序层：默认融合原始顺序 RRF、词面相关度、热度与时效；
 * forceStars 场景严格按 star 数降序，不被词面分数打乱。排序只处理已经取回的候选，不访问网络。
 */
object GithubSearchOptimizer {

    private const val ONE_DAY_MS = 24L * 60 * 60 * 1000L
    private const val FRESHNESS_WINDOW_MS = 365L * ONE_DAY_MS

    /**
     * 仓库排序。
     *
     * 默认：GitHub 原始顺序 RRF + 本地词面相关（覆盖率 + 标题命中加权）+ stars 对数归一化 +
     * 365 天线性新鲜度衰减；[forceStars]=true 时严格按 stars 降序，并列按 updatedAt 降序、
     * 原始顺序保持稳定。
     */
    fun rankRepositories(
        query: String,
        candidates: List<GithubCandidate>,
        limit: Int,
        forceStars: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): List<WebSearchHit> {
        if (limit <= 0 || candidates.isEmpty()) return emptyList()

        if (forceStars) {
            val ordered = candidates.withIndex().sortedWith(
                compareByDescending<IndexedValue<GithubCandidate>> { it.value.stars }
                    .thenByDescending { parseUpdatedMs(it.value.updatedAt) ?: 0L }
                    .thenBy { it.index },
            )
            return ordered.map { it.value.hit }.distinctBy { WebSearchOptimizer.canonicalUrl(it.url) }.take(limit)
        }

        val terms = WebSearchOptimizer.queryTerms(query)
        val maxStars = candidates.maxOfOrNull { it.stars } ?: 0
        val scored = candidates.withIndex().map { (index, candidate) ->
            val hit = candidate.hit
            val rrf = 1.0 / (60.0 + index + 1.0)
            val coverage = WebSearchOptimizer.termCoverage(query, hit)
            val matched = WebSearchOptimizer.matchedTermCount(query, hit)
            val titleBonus = titleHitBonus(terms, hit.title)
            val lexical = coverage + titleBonus + matched * 0.05
            val starsScore = if (maxStars > 0) Math.log1p(candidate.stars.toDouble()) / Math.log1p(maxStars.toDouble()) else 0.0
            val freshness = freshnessScore(candidate.updatedAt, nowMs)
            val score = rrf * 5.0 + lexical * 1.6 + starsScore * 0.6 + freshness * 0.25
            index to candidate.copy(hit = hit.copy(score = score))
        }
        val ordered = scored.sortedWith(
            compareByDescending<Pair<Int, GithubCandidate>> { it.second.hit.score }.thenBy { it.first },
        )
        return ordered.map { it.second.hit }.distinctBy { WebSearchOptimizer.canonicalUrl(it.url) }.take(limit)
    }

    /**
     * 用户排序：exact=true 或登录名与 [exactLogin] 大小写不敏感相等的排最前；
     * 其余按 followers 降序，并列保留原始顺序。
     */
    fun rankUsers(
        query: String,
        candidates: List<GithubCandidate>,
        limit: Int,
        exactLogin: String = "",
    ): List<WebSearchHit> {
        if (limit <= 0 || candidates.isEmpty()) return emptyList()
        val exact = exactLogin.trim().lowercase(Locale.ROOT)
        val ordered = candidates.withIndex().sortedWith(
            compareByDescending<IndexedValue<GithubCandidate>> { exactTier(it.value, exact) }
                .thenByDescending { it.value.followers }
                .thenBy { it.index },
        )
        return ordered.map { it.value.hit }.distinctBy { WebSearchOptimizer.canonicalUrl(it.url) }.take(limit)
    }

    /**
     * 代码结果排序：词面相关（标题/路径/片段命中）优先，原始顺序做 RRF 基础分；
     * 输出按 canonical URL 去重并截断到 limit。
     */
    fun rankCode(
        query: String,
        candidates: List<GithubCandidate>,
        limit: Int,
    ): List<WebSearchHit> {
        if (limit <= 0 || candidates.isEmpty()) return emptyList()
        val scored = candidates.withIndex().map { (index, candidate) ->
            val hit = candidate.hit
            val rrf = 1.0 / (60.0 + index + 1.0)
            val coverage = WebSearchOptimizer.termCoverage(query, hit)
            val matched = WebSearchOptimizer.matchedTermCount(query, hit)
            val titleBonus = titleHitBonus(WebSearchOptimizer.queryTerms(query), hit.title)
            val score = rrf * 3.0 + (coverage + titleBonus + matched * 0.05) * 1.8
            index to candidate.copy(hit = hit.copy(score = score))
        }
        val ordered = scored.sortedWith(
            compareByDescending<Pair<Int, GithubCandidate>> { it.second.hit.score }.thenBy { it.first },
        )
        return ordered.map { it.second.hit }.distinctBy { WebSearchOptimizer.canonicalUrl(it.url) }.take(limit)
    }

    /** 置顶分层：2 = 单对象精确匹配；1 = 登录名与 exactLogin 大小写不敏感相等；0 = 普通 */
    private fun exactTier(candidate: GithubCandidate, exactLogin: String): Int {
        if (candidate.exact) return 2
        if (exactLogin.isNotEmpty() && loginOf(candidate).lowercase(Locale.ROOT) == exactLogin) return 1
        return 0
    }

    /** 从 URL 末段或标题兜底取登录名，供精确登录名置顶比较 */
    private fun loginOf(candidate: GithubCandidate): String {
        val path = runCatching { URI(candidate.hit.url).path }.getOrNull().orEmpty().trim('/')
        val segment = path.split('/').lastOrNull().orEmpty()
        if (segment.isNotBlank()) return segment
        return candidate.hit.title.trimStart('@').trim()
    }

    private fun titleHitBonus(terms: Set<String>, title: String): Double {
        if (terms.isEmpty()) return 0.0
        val lower = title.lowercase(Locale.ROOT)
        val hits = terms.count { lower.contains(it) }
        return hits * 0.15
    }

    private fun freshnessScore(updatedAt: String, nowMs: Long): Double {
        val ms = parseUpdatedMs(updatedAt) ?: return 0.0
        val age = (nowMs - ms).coerceAtLeast(0L)
        if (age >= FRESHNESS_WINDOW_MS) return 0.0
        return 1.0 - age.toDouble() / FRESHNESS_WINDOW_MS.toDouble()
    }

    private fun parseUpdatedMs(updatedAt: String): Long? =
        WebSearchOptimizer.parsePublishedMs(updatedAt)
}
