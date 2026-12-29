package com.wizard.wmb.core.agent

import org.json.JSONObject

/**
 * Code Mode 会话内的分类只读结果缓存。
 *
 * 目标：减少“脚本改几行重跑”或循环纠错时，纯计算和重复读取类工具反复消耗真实执行与容器往返。
 * 边界：
 * - 纯计算（math_*）：参数规范化后相同则结果必一致，会话内直接复用；
 * - 文件读取（read_file）：任何状态变更/写/shell 工具执行后整体作废，并叠加短保鲜期兜底外部修改；
 * - 网络读取（web_search / web_fetch）：短 TTL 复用，过期自动重抓；
 * - 副作用、审批中、报错结果一律不缓存。
 */
class ToolResultCache(
    private val maxEntries: Int = 128,
    private val networkTtlMs: Long = 5 * 60 * 1_000L,
    private val fileMaxAgeMs: Long = 60 * 1_000L,
) {
    private enum class Kind { PURE, FILE, NETWORK }

    private class Entry(
        val outcome: ToolOutcome,
        val kind: Kind,
        val cachedAt: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(64, 0.75f, true)

    private fun kindOf(name: String): Kind? = when {
        name.startsWith("math_") -> Kind.PURE
        name in NETWORK_TOOLS -> Kind.NETWORK
        name in FILE_TOOLS -> Kind.FILE
        else -> null
    }

    private fun key(scope: String, name: String, args: JSONObject): String =
        scope + "|" + name + "|" + CodeProgressTracker.canonicalArgs(args)

    /** 仅只读、纯计算或允许短 TTL 复用的工具可进缓存；需要审批或副作用工具由调用方另行排除。 */
    fun isCacheable(name: String, requiresApproval: Boolean): Boolean =
        !requiresApproval && kindOf(name) != null

    fun get(scope: String, name: String, args: JSONObject, now: Long = System.currentTimeMillis()): ToolOutcome? =
        synchronized(lock) {
            val k = key(scope, name, args)
            val entry = entries[k] ?: return null
            val expired = when (entry.kind) {
                Kind.PURE -> false
                Kind.NETWORK -> now - entry.cachedAt > networkTtlMs
                Kind.FILE -> now - entry.cachedAt > fileMaxAgeMs
            }
            if (expired) {
                entries.remove(k)
                null
            } else {
                // 缓存命中不重复附带卡片信封，避免同一产物在对话里刷出多张相同卡片
                entry.outcome.copy(artifact = "")
            }
        }

    fun put(scope: String, name: String, args: JSONObject, outcome: ToolOutcome, now: Long = System.currentTimeMillis()) {
        if (outcome.isError) return
        // 网页搜索的空结果不进缓存，避免一次瞬时无结果在 TTL 内污染后续重试
        if (name == "web_search" && (outcome.output.isBlank() || outcome.output.startsWith("未找到"))) return
        val kind = kindOf(name) ?: return
        synchronized(lock) {
            entries[key(scope, name, args)] = Entry(outcome, kind, now)
            while (entries.size > maxEntries) {
                val eldest = entries.keys.firstOrNull() ?: break
                entries.remove(eldest)
            }
        }
    }

    /** 写文件、shell、编辑等状态变更发生后清空文件读取缓存（比单纯依赖 mtime 更可靠，覆盖容器内间接写）。 */
    fun onStateChange() {
        synchronized(lock) {
            entries.entries.removeAll { it.value.kind == Kind.FILE }
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    companion object {
        private val NETWORK_TOOLS = setOf("web_search", "web_fetch")
        private val FILE_TOOLS = setOf("read_file")
    }
}
