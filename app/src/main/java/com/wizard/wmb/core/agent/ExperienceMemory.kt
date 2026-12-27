package com.wizard.wmb.core.agent

/**
 * 已验证排障经验的长期记忆编排。
 *
 * 治理边界：
 * - 只记录「已验证根因 + 已验证有效解法」，绝不把未验证猜测写入记忆；
 * - 默认直接写入当前工作区作用域（workspace）长期记忆（合并去重由 MemorySql.store 处理）；
 * - 跨项目通用的基础环境经验额外生成 global 草稿，经 memoryStoreBatch 自动进入
 *   wizard_memory_promotions 待审批队列（status=pending），由用户批准后才会进入全局记忆，绝不绕过审批。
 */
object ExperienceMemory {

    const val KIND = "experience"

    fun sanitize(text: String, maxChars: Int = 800): String =
        text.replace(Regex("[\\t\\r\\n]+"), " ").replace(Regex("\\s{2,}"), " ").trim().take(maxChars)

    fun buildContent(
        topic: String,
        environment: String,
        symptom: String,
        rootCause: String,
        solution: String,
        note: String = "",
    ): String {
        val sb = StringBuilder("【排障经验·").append(sanitize(topic, 60)).append("】")
        if (environment.isNotBlank()) sb.append("环境：").append(sanitize(environment, 100)).append("｜")
        sb.append("问题特征：").append(sanitize(symptom, 260)).append('｜')
            .append("根因（已验证）：").append(sanitize(rootCause, 300)).append('｜')
            .append("已验证解法：").append(sanitize(solution, 480))
        if (note.isNotBlank()) sb.append('｜').append("注意：").append(sanitize(note, 180))
        return sb.toString().take(2400)
    }

    fun workspaceDraft(content: String, importance: Double = 0.86): MemoryDraft =
        MemoryDraft(
            content = content,
            kind = KIND,
            importance = importance,
            scope = MemoryScope.WORKSPACE.wire,
            promotedFrom = "experience_verified",
        )

    fun globalPromotionDraft(content: String, importance: Double = 0.88): MemoryDraft =
        MemoryDraft(
            content = content,
            kind = KIND,
            importance = importance,
            scope = MemoryScope.GLOBAL.wire,
            promotedFrom = "experience_verified",
        )

    /** apk 工具结果里附带的历史经验召回提取：只取前几条 • 条目行，压紧长度 */
    fun summarizeRecalled(output: String, maxItems: Int = 2, maxCharsPerItem: Int = 220): List<String> =
        output.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("•") && it.contains("]") }
            .map { line -> line.substringAfter("] ", "").take(maxCharsPerItem) }
            .filter { it.contains("排障经验") || it.isNotBlank() }
            .take(maxItems)
            .toList()
}
