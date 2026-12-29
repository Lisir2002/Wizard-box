package com.wizard.wmb.core.agent

/** 本机可启动应用条目（包名 + 展示名称）。 */
data class AppEntry(val packageName: String, val label: String)

/**
 * 本机应用目录的纯逻辑：过滤、排序与按名称/包名解析。
 *
 * Android 侧负责通过 PackageManager 查询 launcher 应用；这里保持不依赖平台，便于单元测试。
 */
object AppCatalogPolicy {
    const val DEFAULT_LIMIT = 80
    const val MAX_LIMIT = 300

    fun normalize(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ")

    /** 按相关度排序：名称精确 > 名称前缀 > 名称包含 > 包名精确 > 包名包含。 */
    fun match(apps: List<AppEntry>, query: String): List<AppEntry> {
        val q = normalize(query)
        if (q.isEmpty()) return apps
        fun score(app: AppEntry): Int {
            val label = normalize(app.label)
            val pkg = normalize(app.packageName)
            return when {
                label == q -> 100
                label.startsWith(q) -> 80
                label.contains(q) -> 60
                pkg == q -> 55
                pkg.contains(q) -> 40
                else -> 0
            }
        }
        return apps.mapNotNull { app -> score(app).takeIf { it > 0 }?.let { app to it } }
            .sortedWith(compareByDescending<Pair<AppEntry, Int>> { it.second }.thenBy { it.first.label.lowercase() })
            .map { it.first }
    }

    fun sortApps(apps: List<AppEntry>): List<AppEntry> =
        apps.sortedWith(compareBy<AppEntry> { it.label.lowercase() }.thenBy { it.packageName })

    sealed interface NameResolution {
        data class Exact(val app: AppEntry) : NameResolution
        data class Ambiguous(val candidates: List<AppEntry>) : NameResolution
        data class NotFound(val query: String) : NameResolution
    }

    /** 按输入解析要打开的应用：完整包名优先，其次名称精确匹配，只有唯一匹配才自动选中。 */
    fun resolve(apps: List<AppEntry>, query: String): NameResolution {
        val q = normalize(query)
        if (q.isEmpty()) return NameResolution.NotFound(query)
        apps.firstOrNull { normalize(it.packageName) == q }?.let { return NameResolution.Exact(it) }
        val byLabelExact = apps.filter { normalize(it.label) == q }
        if (byLabelExact.size == 1) return NameResolution.Exact(byLabelExact.first())
        if (byLabelExact.size > 1) return NameResolution.Ambiguous(byLabelExact)
        val matched = match(apps, query)
        return when {
            matched.isEmpty() -> NameResolution.NotFound(query)
            matched.size == 1 -> NameResolution.Exact(matched.first())
            else -> NameResolution.Ambiguous(matched.take(8))
        }
    }

    fun formatList(apps: List<AppEntry>, total: Int, limit: Int): String = buildString {
        append("本机可启动应用（共 $total 个")
        if (apps.size < total) append("，显示前 ${apps.size} 个，可增大 limit 或使用 search 缩小范围")
        append("）\n")
        apps.forEach { append(it.packageName).append('\t').append(it.label).append('\n') }
        append("用 app(action=\"open\", package=\"包名\") 直接启动应用；limit=$limit。")
    }
}