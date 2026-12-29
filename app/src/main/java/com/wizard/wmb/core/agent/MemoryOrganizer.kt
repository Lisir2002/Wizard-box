package com.wizard.wmb.core.agent

/** 一次自动合并计划：把 [mergedIds] 合并进 [canonicalId]，并保留信息更完整的 [content] */
data class MemoryMergePlan(
    val canonicalId: Long,
    val mergedIds: List<Long>,
    val content: String,
    val kind: String,
    val importance: Double,
    val reason: String = "自动整理重复记忆",
)

/**
 * 记忆重复项聚类与精简的本地确定性规则。
 *
 * 只处理同一作用域内的记忆，不跨越工作区/对话/全局，也不擅自改写为矛盾的新结论；
 * 语义冲突的更新由每轮记忆审计的 update / supersede 操作完成。
 */
object MemoryOrganizer {

    /** 单次整理最多处理的候选条数，避免一次查询返回过多内容 */
    const val MAX_CANDIDATES = 200

    fun plan(records: List<MemoryRecord>): List<MemoryMergePlan> {
        if (records.size < 2) return emptyList()
        val groups = records
            .filter { it.active }
            .groupBy { it.scope to it.scopeKey }
        val plans = mutableListOf<MemoryMergePlan>()
        for ((_, group) in groups) {
            if (group.size < 2) continue
            val remaining = group.sortedWith(
                compareByDescending<MemoryRecord> { it.importance }
                    .thenByDescending { it.content.length }
                    .thenBy { it.id },
            ).toMutableList()
            while (remaining.isNotEmpty()) {
                val seed = remaining.removeAt(0)
                val cluster = mutableListOf(seed)
                val iterator = remaining.iterator()
                while (iterator.hasNext()) {
                    val candidate = iterator.next()
                    if (cluster.any { MemoryRanking.isNearDuplicate(it.content, candidate.content) }) {
                        cluster += candidate
                        iterator.remove()
                    }
                }
                if (cluster.size < 2) continue
                // 选信息最完整的一条作为主记忆，若长度相同保留编号更小的一条
                val canonical = cluster.sortedWith(
                    compareByDescending<MemoryRecord> { it.content.length }
                        .thenByDescending { it.importance }
                        .thenBy { it.id },
                ).first()
                val merged = cluster.map { it.id }.filter { it != canonical.id }
                val bestContent = cluster.maxByOrNull { it.content.length }?.content ?: canonical.content
                val bestKind = cluster.maxByOrNull { it.importance }?.kind?.ifBlank { canonical.kind } ?: canonical.kind
                val importance = cluster.maxOf { it.importance }.coerceIn(0.1, 1.0)
                plans += MemoryMergePlan(
                    canonicalId = canonical.id,
                    mergedIds = merged,
                    content = bestContent,
                    kind = bestKind,
                    importance = importance,
                )
            }
        }
        return plans
    }
}
