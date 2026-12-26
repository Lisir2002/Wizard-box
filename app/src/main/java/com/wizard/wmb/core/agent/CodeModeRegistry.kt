package com.wizard.wmb.core.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * 一个工具在 Code Mode 下的可检索元信息。
 *
 * 只描述「这个工具做什么、属于哪一组、是否修改状态」，完整的参数 schema
 * 仍然以工具自身声明为准，避免出现两份不一致的定义。
 */
data class CodeToolMeta(
    val name: String,
    val group: String,
    val summary: String,
    val keywords: List<String>,
    val readOnly: Boolean,
    /** 明确不适用的能力或应改用其他工具的场景，用于检索降权与 code_describe 提示 */
    val notFor: List<String> = emptyList(),
    /** 用户常用口语别名，权重高于普通关键词 */
    val aliases: List<String> = emptyList(),
)

/** 一次工具检索的结果 */
data class CodeToolMatch(
    val tool: AgentTool,
    val meta: CodeToolMeta,
    val score: Int,
)

/**
 * Code Mode 统一工具注册表。
 *
 * 模型可见的工具只有 code_search / code_describe / code_execute，现有全部工具
 * 经由本注册表在沙箱脚本里通过 tools.<name>(...) 调用；后续新增工具只要加进
 * [AgentTools.registry] 并补齐元信息，就会自动出现在检索与描述结果中。
 */
/** 一次动态工具目录（容器 wmb-tool 等）的加载结果；error 非空时保留上一次可用快照 */
data class DynamicToolSet(
    val tools: List<AgentTool> = emptyList(),
    val metas: Map<String, CodeToolMeta> = emptyMap(),
    val error: String? = null,
)

/**
 * Code Mode 统一工具注册表：静态宿主工具 + 动态容器工具。
 *
 * 静态工具来自 [AgentTools.registry]（仍在 Kotlin 侧实现的工具）；动态工具由容器
 * `wmb-tool list --json` 读取，通过 [refresh] 异步合并进来，脚本里用 `tools.<name>`
 * 或 `tools.call("<name>", ...)` 统一调用。同名冲突时内置工具优先，容器工具不能劫持
 * 宿主工具名。容器不可用或未初始化时保留静态工具，并把刷新错误记录在 [lastRefreshError]。
 */
class CodeModeRegistry(
    staticTools: List<AgentTool>,
    private val dynamicLoader: (suspend () -> DynamicToolSet)? = null,
) {
    private data class Snapshot(
        val tools: List<AgentTool>,
        val metas: Map<String, CodeToolMeta>,
        val byName: Map<String, AgentTool>,
    )

    private val staticTools: List<AgentTool> = staticTools.toList()
    private val refreshMutex = Mutex()

    @Volatile
    private var snapshot: Snapshot = buildSnapshot(this.staticTools, emptyList(), emptyMap())

    /** 最近一次刷新动态目录失败的原因；成功刷新后清空 */
    @Volatile
    var lastRefreshError: String? = null
        private set

    /** 当前生效的全部工具：静态内置工具 + 已加载的动态容器工具 */
    val tools: List<AgentTool> get() = snapshot.tools
    val names: List<String> get() = snapshot.tools.map { it.spec.name }
    val groups: List<String> get() = snapshot.metas.values.map { it.group }.distinct().sorted()

    fun tool(name: String): AgentTool? = snapshot.byName[name.trim()]

    fun meta(name: String): CodeToolMeta? = snapshot.metas[name.trim()]

    /** 已登记元信息的工具名集合（静态 + 已加载的动态容器工具），用于校验注册表与元信息一一对应 */
    fun metadataNames(): Set<String> = snapshot.metas.keys

    /**
     * 刷新动态工具目录（容器 wmb-tool list --json）。
     *
     * 返回 null 表示成功（或没有配置动态加载器）；失败时保留上一次可用的动态工具并返回错误说明。
     */
    suspend fun refresh(): String? {
        val loader = dynamicLoader ?: return null
        return refreshMutex.withLock {
            val result = try {
                loader()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                DynamicToolSet(error = "读取容器工具目录失败：" + (error.message ?: error.javaClass.simpleName))
            }
            if (result.error != null) {
                lastRefreshError = result.error
                return@withLock result.error
            }
            lastRefreshError = null
            snapshot = buildSnapshot(staticTools, result.tools, result.metas)
            null
        }
    }

    private fun buildSnapshot(
        static: List<AgentTool>,
        dynamic: List<AgentTool>,
        dynamicMetas: Map<String, CodeToolMeta>,
    ): Snapshot {
        val merged = LinkedHashMap<String, AgentTool>()
        static.forEach { merged[it.spec.name] = it }
        val staticNames = merged.keys.toSet()
        dynamic.forEach { tool ->
            val name = tool.spec.name
            if (name.isNotEmpty() && name !in merged) merged[name] = tool
        }
        val metas = LinkedHashMap<String, CodeToolMeta>()
        merged.forEach { (name, tool) ->
            metas[name] = if (name in staticNames) {
                METADATA[name] ?: fallbackMeta(tool)
            } else {
                dynamicMetas[name] ?: fallbackMeta(tool)
            }
        }
        return Snapshot(merged.values.toList(), metas, merged)
    }

    fun requiresApproval(tool: AgentTool, args: JSONObject): Boolean = tool.requiresApproval(args)

    /** 审批策略的人读说明，供 code_describe 返回；容器工具优先使用 tool.json 的生成说明 */
    fun approvalText(tool: AgentTool): String = tool.approvalSummary ?: when {
        tool.needsApproval -> "每次调用都需要用户审批"
        tool.approvalCheck != null -> "按 action 判断，修改/删除/恢复类操作需要用户审批"
        meta(tool.spec.name)?.readOnly == true -> "只读，无需审批"
        else -> "无需审批"
    }

    /** 搜索提示标签：只读 / 需审批 / 会话操作 */
    fun riskLabel(tool: AgentTool): String = tool.riskSummary ?: when {
        tool.needsApproval -> "需审批"
        tool.approvalCheck != null -> "按操作审批"
        meta(tool.spec.name)?.readOnly == true -> "只读"
        else -> "无需审批"
    }

    /**
     * 按关键词检索工具。
     *
     * 支持工具名、标题、说明、分组与关键词匹配；对中文查询额外按二元组重合度评分，
     * 因此「搜索网页」「写文件」这类连续中文词也能命中对应的英文工具名。
     */
    fun search(query: String, group: String = "", limit: Int = 6): List<CodeToolMatch> {
        val current = snapshot
        val currentTools = current.tools
        val currentMetas = current.metas
        val q = query.trim().lowercase()
        val groupFilter = group.trim().lowercase()
        val candidates = currentTools.filter { tool ->
            if (groupFilter.isEmpty()) return@filter true
            val meta = currentMetas.getValue(tool.spec.name)
            meta.group.lowercase().contains(groupFilter) || groupFilter.contains(meta.group.lowercase())
        }
        if (q.isEmpty()) {
            return candidates.take(limit.coerceAtLeast(1)).map { tool ->
                CodeToolMatch(tool, currentMetas.getValue(tool.spec.name), 0)
            }
        }
        val tokens = q.split(Regex("[\\s,，、/|]+")).filter { it.isNotEmpty() }
        val queryBigrams = bigrams(q)
        val matches = candidates.mapNotNull { tool ->
            val meta = currentMetas.getValue(tool.spec.name)
            val name = tool.spec.name.lowercase()
            val title = tool.spec.title.lowercase()
            val summary = meta.summary.lowercase()
            val keywords = meta.keywords.joinToString(" ").lowercase()
            val aliases = meta.aliases.joinToString(" ").lowercase()
            val positive = listOf(name, title, summary, keywords, aliases, meta.group.lowercase()).joinToString(" ")
            val description = tool.spec.description.lowercase()
            val haystack = positive + " " + description
            var score = 0
            var tokenHits = 0
            if (name == q) score += 120
            if (meta.aliases.any { it.lowercase() == q }) score += 60
            if (keywords.contains(q)) score += 45
            if (aliases.contains(q)) score += 30
            if (summary.contains(q) || title.contains(q)) score += 20
            tokens.forEach { token ->
                var hit = false
                if (name.contains(token)) { score += 40; hit = true }
                if (meta.aliases.any { it.lowercase().contains(token) }) { score += 16; hit = true }
                if (title.contains(token)) { score += 24; hit = true }
                if (keywords.contains(token)) { score += 18; hit = true }
                if (summary.contains(token)) { score += 12; hit = true }
                if (description.contains(token)) { score += 3; hit = true }
                if (hit) tokenHits++
            }
            // 反例降权：查询命中「明确不适用」且不在本工具正向描述里时，强压分数，避免相邻数学工具误选
            val negativeHits = meta.notFor.count { phrase ->
                val p = phrase.lowercase()
                if (p.isEmpty()) return@count false
                q.contains(p) || tokens.any { token -> token.length >= 2 && p.contains(token) && !positive.contains(token) }
            }
            if (negativeHits > 0) score -= negativeHits * 90
            if (q.length >= 2 && queryBigrams.isNotEmpty()) {
                val target = bigrams(haystack)
                val overlap = queryBigrams.count { it in target }
                score += overlap * 7
                score += (overlap.toDouble() / queryBigrams.size * 30).toInt()
            }
            if (tokens.isNotEmpty()) {
                score += (tokenHits.toDouble() / tokens.size * 20).toInt()
            }
            if (score > 0) CodeToolMatch(tool, meta, score) else null
        }
        return matches
            .sortedWith(compareByDescending<CodeToolMatch> { it.score }.thenBy { it.meta.name })
            .take(limit.coerceIn(1, 20))
    }

    private fun bigrams(text: String): Set<String> {
        if (text.length < 2) return emptySet()
        val result = LinkedHashSet<String>()
        for (i in 0 until text.length - 1) result += text.substring(i, i + 2)
        return result
    }

    private fun fallbackMeta(tool: AgentTool): CodeToolMeta = CodeToolMeta(
        name = tool.spec.name,
        group = "其他",
        summary = tool.spec.description.lineSequence().firstOrNull()?.trim().orEmpty().take(80),
        keywords = listOf(tool.spec.title, tool.spec.name),
        readOnly = !tool.needsApproval && tool.approvalCheck == null,
    )

    companion object {
        /** 已迁移到容器工具包（wmb-tool preload）的工具名：容器不可用时沙箱仍给出带原因的清晰错误 */
        val CONTAINER_TOOL_NAMES: Set<String> = linkedSetOf(
            "list_tools", "shell", "read_file", "write_file", "list_dir", "search_files", "delete_path",
            "extract_data", "http_request", "download_file", "web_fetch", "web_search",
            "edit_file", "apply_patch", "make_dir", "copy_path", "move_path",
            "find_files", "stat_path", "chmod_path", "diff_file",
            "todo", "scratch", "task_memory",
            "memory_search", "memory_save", "memory_review", "memory_schema",
            "checkpoint", "workspace_status",
            "math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve",
            "math_calculus", "math_discrete", "math_optimize",
            "math_linalg", "math_stats",
            "math_plot", "data_chart", "math_geometry2d", "math_solid",
            "apk_tool",
            "attachment_list", "attachment_inspect",
            "attachment_extract", "attachment_read", "attachment_import", "document_extract",
            "image_slice", "video_frames",
            "job", "ask_user", "context_compress",
        )

        /** 现有全部静态工具的元信息；容器工具元信息来自 tool.json，不写在这里 */
        val METADATA: Map<String, CodeToolMeta> = emptyMap()
    }
}