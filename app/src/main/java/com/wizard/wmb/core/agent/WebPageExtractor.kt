package com.wizard.wmb.core.agent

import java.util.Locale

/**
 * 从网页 HTML 中提取可读正文与查询相关段落。
 *
 * 在本地完成脚本/样式/导航清理、主内容选择、标题/代码/表格保留和相关性选择，
 * 只把少量正文交给模型，避免整页 HTML 占用上下文。输出为近似 Markdown，
 * 便于模型直接阅读，也方便后续继续分页或抽取结构化字段。
 */
object WebPageExtractor {

    private val DROP_BLOCKS = listOf(
        "script", "style", "noscript", "svg", "template", "nav", "header", "footer", "form", "iframe",
        "aside", "dialog", "button", "select", "textarea", "canvas",
    )
    private val DROP_ROLES = listOf("navigation", "banner", "contentinfo", "complementary", "search", "dialog")
    private val BLOCK_TAGS = "p|div|section|article|ul|ol|tr|td|th|br|blockquote|pre|table|main|figure|figcaption|dl|dt|dd"
    private const val MAX_READABLE_CHARS = 60_000
    private const val MAIN_CONTENT_MIN_CHARS = 80

    /** 把 HTML 转成保留标题、列表、代码、表格与引用的近似 Markdown 文本 */
    fun readableText(html: String): String {
        if (html.isBlank()) return ""
        var text = selectMainContent(html)
        text = text.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), " ")
        for (tag in DROP_BLOCKS) {
            text = text.replace(
                Regex("<$tag\\b[^>]*>.*?</$tag\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
                "\n",
            )
        }
        for (role in DROP_ROLES) {
            text = text.replace(
                Regex(
                    "<([a-z0-9]+)\\b[^>]*role\\s*=\\s*[\"']$role[\"'][^>]*>.*?</\\1\\s*>",
                    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
                ),
                "\n",
            )
        }
        text = text.replace(
            Regex(
                "<([a-z0-9]+)\\b[^>]*(?:\\shidden(?:\\s|>|=)|aria-hidden\\s*=\\s*[\"']true[\"'])[^>]*>.*?</\\1\\s*>",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            ),
            "\n",
        )
        text = convertTables(text)
        text = convertCodeBlocks(text)
        text = Regex("<blockquote\\b[^>]*>", RegexOption.IGNORE_CASE).replace(text, "\n> ")
        text = Regex("</blockquote\\s*>", RegexOption.IGNORE_CASE).replace(text, "\n\n")
        text = Regex("<h([1-6])\\b[^>]*>", RegexOption.IGNORE_CASE).replace(text) { match ->
            "\n\n" + "#".repeat(match.groupValues[1].toIntOrNull()?.coerceIn(1, 6) ?: 1) + " "
        }
        text = Regex("</h[1-6]\\s*>", RegexOption.IGNORE_CASE).replace(text, "\n\n")
        text = Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE).replace(text, "\n- ")
        text = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE).replace(text, "\n")
        text = text
            .replace(Regex("</?(?:$BLOCK_TAGS)\\b[^>]*>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), " ")
        text = WebSearchParser.decodeEntities(text)

        val lines = mutableListOf<String>()
        var inFence = false
        for (rawLine in text.replace("\r\n", "\n").replace('\r', '\n').lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) {
                inFence = !inFence
                if (lines.isNotEmpty() && lines.last().isNotEmpty()) lines += ""
                lines += "```"
                continue
            }
            if (inFence) {
                lines += rawLine.trimEnd()
                continue
            }
            val cleaned = rawLine.replace(Regex("[\\t\\x0B\\f ]+"), " ").trim()
            if (cleaned.isEmpty()) {
                if (lines.isNotEmpty() && lines.last().isNotEmpty()) lines += ""
            } else {
                lines += cleaned
            }
        }
        while (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.lastIndex)
        return lines.joinToString("\n").take(MAX_READABLE_CHARS).trim()
    }

    /** 页面若包含足够长的 article/main 区块，只读其中最长的一块，排除侧边栏与页面级页脚 */
    private fun selectMainContent(html: String): String {
        val regex = Regex("<(article|main)\\b[^>]*>(.*?)</\\1\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val best = regex.findAll(html).maxByOrNull { match ->
            val visible = match.groupValues[2]
                .replace(Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1\\s*>"), " ")
                .replace(Regex("<[^>]+>"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            visible.length
        } ?: return html
        val visible = best.groupValues[2]
            .replace(Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1\\s*>"), " ")
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (visible.length >= MAIN_CONTENT_MIN_CHARS) best.groupValues[2] else html
    }

    private fun convertCodeBlocks(html: String): String =
        Regex("<pre\\b[^>]*>(.*?)</pre\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .replace(html) { match ->
                val code = WebSearchParser.decodeEntities(
                    match.groupValues[1]
                        .replace(Regex("(?i)<br\\s*/?>"), "\n")
                        .replace(Regex("<[^>]+>"), ""),
                ).trim('\n', '\r')
                if (code.isBlank()) "\n" else "\n\n```\n$code\n```\n\n"
            }

    private fun convertTables(html: String): String =
        Regex("<table\\b[^>]*>(.*?)</table\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .replace(html) { tableMatch ->
                val rows = Regex("<tr\\b[^>]*>(.*?)</tr\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                    .findAll(tableMatch.groupValues[1]).map { rowMatch ->
                        Regex("<t[hd]\\b[^>]*>(.*?)</t[hd]\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                            .findAll(rowMatch.groupValues[1]).map { cell ->
                                WebSearchParser.decodeEntities(cell.groupValues[1].replace(Regex("<[^>]+>"), " "))
                                    .replace(Regex("\\s+"), " ").trim().replace("|", "\\|")
                            }.toList()
                    }.filter { cells -> cells.any { it.isNotBlank() } }.toList()
                if (rows.isEmpty()) return@replace "\n"
                val width = rows.maxOf { it.size }
                val lines = rows.mapIndexed { index, cells ->
                    val padded = cells + List(width - cells.size) { "" }
                    val rowLine = "| " + padded.joinToString(" | ") + " |"
                    if (index == 0) rowLine + "\n| " + List(width) { "---" }.joinToString(" | ") + " |" else rowLine
                }
                "\n\n" + lines.joinToString("\n") + "\n\n"
            }

    private data class Candidate(
        val text: String,
        val index: Int,
        val heading: String,
        val isHeading: Boolean = false,
    )

    /** 从网页中挑选与查询最相关的若干段落，压缩到指定字符数内，并保留所在章节标题 */
    fun extract(html: String, query: String, maxPassages: Int = 2, maxChars: Int = 700): String {
        val text = readableText(html)
        if (text.isBlank()) return ""
        val candidates = mutableListOf<Candidate>()
        var heading = ""
        var paragraphIndex = 0
        var inFence = false
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd()
            val trimmed = line.trim()
            if (trimmed.startsWith("```")) {
                inFence = !inFence
                return@forEach
            }
            if (inFence) {
                if (trimmed.length >= 12) {
                    candidates += Candidate(trimmed, paragraphIndex++, heading)
                }
                return@forEach
            }
            if (trimmed.isEmpty()) return@forEach
            if (trimmed.startsWith("#")) {
                val value = trimmed.trimStart('#').trim()
                if (value.isNotEmpty()) {
                    heading = value.take(80)
                    if (value.length >= 4) candidates += Candidate(value, paragraphIndex++, heading, isHeading = true)
                }
                return@forEach
            }
            val cleaned = trimmed.removePrefix("- ").removePrefix("> ").trim()
            if (cleaned.length < 12) return@forEach
            if (looksLikeBoilerplate(cleaned)) return@forEach
            val chunks = if (cleaned.length <= 280) listOf(cleaned) else splitLongParagraph(cleaned)
            for (chunk in chunks) {
                if (chunk.length >= 12) candidates += Candidate(chunk, paragraphIndex++, heading)
            }
        }
        val unique = candidates
            .filter { !it.isHeading || it.text.length >= 8 }
            .distinctBy { it.text.take(80) }
        if (unique.isEmpty()) return ""

        val terms = WebSearchOptimizer.queryTerms(query)
        val normalizedQuery = query.replace(Regex("\\s+"), " ").trim().lowercase(Locale.ROOT)
        val scored = unique.map { candidate ->
            val lower = candidate.text.lowercase(Locale.ROOT)
            val headingLower = candidate.heading.lowercase(Locale.ROOT)
            val hits = terms.count { lower.contains(it) }
            val coverage = if (terms.isEmpty()) 0.0 else hits.toDouble() / terms.size.toDouble()
            val headingHits = terms.count { headingLower.contains(it) }
            val phraseBonus = if (normalizedQuery.length >= 2 && lower.contains(normalizedQuery)) 1.2 else 0.0
            val headingBonus = headingHits * 0.25
            val positionBonus = 0.15 / (1.0 + candidate.index / 25.0)
            val score = hits + coverage * 2.0 + phraseBonus + headingBonus + positionBonus
            Triple(candidate, score, hits + headingHits + (if (phraseBonus > 0) 1 else 0))
        }
        val matched = scored.filter { it.third > 0 }.sortedWith(
            compareByDescending<Triple<Candidate, Double, Int>> { it.second }
                .thenBy { it.first.index },
        )
        val fallback = unique.sortedBy { it.index }
        val pool = (matched.map { it.first } + fallback.filter { item -> matched.none { it.first === item } })
            .filter { !it.isHeading }
            .distinctBy { it.text.take(80) }
        if (pool.isEmpty()) return ""
        val top = pool.take(maxPassages.coerceAtLeast(1)).sortedBy { it.index }
        val result = StringBuilder()
        for (item in top) {
            val context = if (item.heading.isNotBlank() && item.heading.length <= 40) "【${item.heading}】" else ""
            val passage = context + item.text
            val addition = if (result.isEmpty()) passage else " … " + passage
            if (result.length + addition.length <= maxChars) {
                result.append(addition)
            } else {
                val remaining = maxChars - result.length
                if (remaining > 50) {
                    result.append(if (result.isEmpty()) "" else " … ").append(passage.take(remaining - 4))
                }
                break
            }
        }
        return result.toString().trim()
    }

    private fun splitLongParagraph(text: String): List<String> {
        val sentences = text.split(Regex("(?<=[。！？!?；;])|\\.\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (sentences.isEmpty()) return listOf(text.take(280))
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (sentence in sentences) {
            if (current.isNotEmpty() && current.length + sentence.length > 240) {
                chunks += current.toString()
                current.setLength(0)
            }
            if (sentence.length > 280) {
                if (current.isNotEmpty()) {
                    chunks += current.toString()
                    current.setLength(0)
                }
                sentence.chunked(280).forEach { chunks += it }
            } else {
                current.append(sentence)
            }
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }

    private fun looksLikeBoilerplate(line: String): Boolean {
        val value = line.trim().lowercase(Locale.ROOT)
        if (value.length > 24) return false
        return Regex("^(首页|登录|注册|分享|收藏|点赞|评论|上一篇|下一篇|相关阅读|返回顶部|扫码|关注我们|版权所有)").containsMatchIn(value) ||
            Regex("^(cookie|accept all|subscribe|sign in|log in|skip to content|back to top)\\b").containsMatchIn(value)
    }
}
