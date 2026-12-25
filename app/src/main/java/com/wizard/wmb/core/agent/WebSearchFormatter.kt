package com.wizard.wmb.core.agent

/**
 * 把搜索命中整理成适合模型阅读的编号证据块。
 *
 * 与旧实现直接对整段文本 take(10_000) 不同，这里按结果条目分配上下文预算：
 * 优先完整展示排名靠前的条目，预算不足时整条省略并在末尾说明原因，避免截断 URL 或摘录。
 */
object WebSearchFormatter {

    fun formatHits(
        hits: List<WebSearchHit>,
        excerpts: Map<Int, String> = emptyMap(),
        maxChars: Int = 8_000,
    ): String {
        if (hits.isEmpty()) return ""
        val budget = maxChars.coerceAtLeast(600)
        val builder = StringBuilder()
        var shown = 0
        for ((index, hit) in hits.withIndex()) {
            val separator = if (builder.isEmpty()) "" else "\n\n"
            val fullEntry = renderEntry(index, hit, excerpts[index])
            val remaining = budget - builder.length
            if (fullEntry.length + separator.length <= remaining) {
                builder.append(separator).append(fullEntry)
                shown++
                continue
            }
            val withoutExcerpt = renderEntry(index, hit, null)
            if (withoutExcerpt.length + separator.length <= remaining - 100) {
                builder.append(separator).append(withoutExcerpt)
                shown++
                break
            }
            if (shown == 0) {
                val clipped = fullEntry.take((remaining - separator.length).coerceAtLeast(200))
                builder.append(separator).append(clipped)
                shown++
            }
            break
        }
        val omitted = hits.size - shown
        if (omitted > 0) {
            val note = "\n\n…（受 max_chars=${budget} 预算限制，已省略其余 $omitted 条；可提高 max_chars、减少 limit 或关闭 fetch_top 后再试）"
            if (builder.length + note.length <= budget) {
                builder.append(note)
            } else {
                val keep = (budget - note.length).coerceAtLeast(0)
                val boundary = builder.lastIndexOf("\n", keep).let { if (it > 0) it else keep }
                builder.setLength(boundary)
                builder.append(note)
            }
        }
        return builder.toString().trimEnd()
    }

    private fun renderEntry(index: Int, hit: WebSearchHit, excerpt: String?): String {
        val meta = buildList {
            if (hit.source.isNotBlank()) add("来源 " + hit.source)
            val domain = WebSearchOptimizer.domainOf(hit.url)
            if (domain.isNotBlank()) add("域名 " + domain)
            if (hit.published.isNotBlank()) add("时间 " + hit.published)
        }.joinToString(" · ")
        return buildString {
            append("[").append(index + 1).append("] ").append(hit.title.ifBlank { "（无标题）" })
            append("\n   ").append(hit.url)
            if (meta.isNotBlank()) append("\n   ").append(meta)
            if (hit.snippet.isNotBlank()) append("\n   摘要: ").append(hit.snippet)
            excerpt?.takeIf { it.isNotBlank() }?.let { append("\n   正文摘录: ").append(it) }
        }
    }
}
