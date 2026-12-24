package com.wizard.wmb.vpn

import org.json.JSONObject

/**
 * 节点选择分组的规划与可用节点挑选。
 *
 * 订阅里的分组名与层级由订阅决定，不能假设一定叫「Proxies」：这里根据内核
 * 控制接口返回的分组结构，从主分组向下找到真正包含该节点的选择分组，
 * 返回需要依次写入的链路（外层分组 -> ... -> 直接承载节点的分组）。
 */
internal object NodeGroupPlanner {

    data class ProxyInfo(
        val name: String,
        val type: String,
        val all: List<String>,
        val now: String? = null,
    )

    /** 解析控制接口 /proxies 的返回；格式异常返回 null */
    fun parseProxies(json: String): Map<String, ProxyInfo>? = runCatching {
        val root = JSONObject(json).optJSONObject("proxies") ?: return null
        val result = LinkedHashMap<String, ProxyInfo>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = root.optJSONObject(key) ?: continue
            val all = item.optJSONArray("all")?.let { array ->
                buildList {
                    for (index in 0 until array.length()) {
                        val value = array.optString(index)
                        if (value.isNotEmpty()) add(value)
                    }
                }
            }.orEmpty()
            result[key] = ProxyInfo(
                name = item.optString("name").ifEmpty { key },
                type = item.optString("type"),
                all = all,
                now = item.optString("now").takeIf { it.isNotEmpty() },
            )
        }
        result
    }.getOrNull()

    /**
     * 规划选中节点的分组链路：优先订阅兜底 MATCH 规则指向的主分组，
     * 再依次尝试「Proxies」、其余选择分组与内核内置的 GLOBAL。
     * 没有任何选择分组能到达该节点时返回 null。
     */
    fun plan(proxies: Map<String, ProxyInfo>, mainGroup: String?, node: String): List<String>? {
        if (node.isBlank() || proxies.isEmpty()) return null
        val roots = buildList {
            if (!mainGroup.isNullOrBlank()) add(mainGroup)
            add(DEFAULT_GROUP)
            proxies.values
                .filter { it.type.equals(SELECTOR, ignoreCase = true) }
                .forEach { add(it.name) }
            add("GLOBAL")
        }.distinct()
        for (root in roots) {
            pathTo(proxies, root, node, emptySet())?.let { return it }
        }
        return null
    }

    /**
     * 按名称匹配节点：先精确匹配，再忽略空白/旗帜/标点后的规范化名称匹配，
     * 最后退到包含匹配。门户节点名与订阅代理名不一致时避免硬选失败。
     */
    fun matchNode(proxies: Map<String, ProxyInfo>, requested: String?): String? {
        val target = requested?.trim().orEmpty()
        if (target.isEmpty() || isNoticeNode(target)) return null
        if (proxies[target]?.let { isLeaf(it) } == true) return target
        val normalized = normalize(target)
        if (normalized.isEmpty()) return null
        val leaves = proxies.values.filter { isLeaf(it) && !isNoticeNode(it.name) }
        leaves.firstOrNull { normalize(it.name) == normalized }?.let { return it.name }
        return leaves
            .filter { normalized.length >= 2 && normalize(it.name).contains(normalized) }
            .minByOrNull { normalize(it.name).length }
            ?.name
    }

    /** 只在指定选择分组内找节点链路，不跨到其它分组；找不到返回 null */
    fun planFrom(proxies: Map<String, ProxyInfo>, root: String, node: String): List<String>? {
        if (node.isBlank() || root.isBlank()) return null
        return pathTo(proxies, root, node, emptySet())
    }

    /** 全部可选选择分组（排除 GLOBAL） */
    fun selectorGroups(proxies: Map<String, ProxyInfo>): List<String> =
        proxies.values
            .filter { it.type.equals(SELECTOR, ignoreCase = true) && it.name != "GLOBAL" }
            .map { it.name }

    /** 选择分组链路的根：主分组可用则用主分组，否则回退默认选择分组 */
    fun selectionRoot(proxies: Map<String, ProxyInfo>, mainGroup: String?): String? {
        val candidates = listOfNotNull(mainGroup, DEFAULT_GROUP, "GLOBAL") +
            proxies.values.filter { it.type.equals(SELECTOR, ignoreCase = true) }.map { it.name }
        return candidates.firstOrNull { root ->
            val group = proxies[root] ?: return@firstOrNull false
            group.type.equals(SELECTOR, ignoreCase = true) && selectableLeaves(proxies, root).isNotEmpty()
        }
    }

    /** 主分组下可被手动选择的终端节点，按分组声明顺序返回 */
    fun selectableLeaves(proxies: Map<String, ProxyInfo>, root: String): List<String> {
        val result = mutableListOf<String>()
        collectLeaves(proxies, root, mutableSetOf(), result)
        return result.distinct()
    }

    /** 主分组当前实际生效的终端节点；嵌套分组逐层跟随 now */
    fun currentNode(proxies: Map<String, ProxyInfo>, root: String?): String? {
        if (root.isNullOrBlank()) return null
        var name: String = root
        val visited = mutableSetOf<String>()
        while (visited.add(name)) {
            val info = proxies[name] ?: return null
            if (isLeaf(info)) return name
            val next = info.now ?: return null
            if (next == name) return null
            name = next
        }
        return null
    }

    /** 探测候选列表：指定节点优先，其次当前生效节点，再按分组顺序遍历全部可选节点 */
    fun candidateOrder(
        proxies: Map<String, ProxyInfo>,
        mainGroup: String?,
        requested: String?,
    ): List<String> {
        val result = mutableListOf<String>()
        val matched = matchNode(proxies, requested)
        if (matched != null && plan(proxies, mainGroup, matched) != null) result.add(matched)
        val root = selectionRoot(proxies, mainGroup)
        if (root != null) {
            currentNode(proxies, root)?.let { addIfSelectable(proxies, mainGroup, it, result) }
            selectableLeaves(proxies, root).forEach { addIfSelectable(proxies, mainGroup, it, result) }
        }
        // 主分组不可选时，其余分组里可选的节点也纳入兜底
        proxies.values
            .filter { isLeaf(it) && !isNoticeNode(it.name) }
            .forEach { addIfSelectable(proxies, mainGroup, it.name, result) }
        return result
    }

    /** 公告/占位节点不能当真实节点用 */
    fun isNoticeNode(name: String): Boolean =
        name.contains("@") ||
            name.startsWith("官网") ||
            name.startsWith("支持AI") ||
            name.contains("剩余流量") ||
            name.contains("到期时间") ||
            name.contains("套餐到期") ||
            name.contains("官方网站")

    private fun addIfSelectable(
        proxies: Map<String, ProxyInfo>,
        mainGroup: String?,
        name: String,
        target: MutableList<String>,
    ) {
        if (name in target) return
        if (!isLeaf(proxies[name])) return
        if (isNoticeNode(name)) return
        if (plan(proxies, mainGroup, name) == null) return
        target.add(name)
    }

    private fun collectLeaves(
        proxies: Map<String, ProxyInfo>,
        groupName: String,
        visiting: Set<String>,
        out: MutableList<String>,
    ) {
        if (groupName in visiting) return
        val group = proxies[groupName] ?: return
        if (!group.type.equals(SELECTOR, ignoreCase = true)) return
        val next = visiting + groupName
        for (child in group.all) {
            val info = proxies[child]
            if (info == null) {
                if (child != "DIRECT" && child != "REJECT") out.add(child)
                continue
            }
            if (info.type.equals(SELECTOR, ignoreCase = true)) {
                collectLeaves(proxies, child, next, out)
            } else if (isLeaf(info)) {
                if (!isNoticeNode(info.name)) out.add(info.name)
            }
        }
    }

    private fun isLeaf(info: ProxyInfo?): Boolean {
        if (info == null) return false
        if (info.all.isNotEmpty()) return false
        val type = info.type.lowercase()
        if (type in GROUP_TYPES || type in BUILTIN_TYPES) return false
        if (info.name in BUILTIN_NAMES) return false
        return true
    }

    /** 去掉 emoji、旗帜、空白与标点，只保留文字数字（含中文）用于名称归一化 */
    internal fun normalize(name: String): String = buildString {
        for (ch in name) {
            if (ch.isLetterOrDigit()) append(ch.lowercaseChar())
        }
    }

    private fun pathTo(
        proxies: Map<String, ProxyInfo>,
        groupName: String,
        node: String,
        visiting: Set<String>,
    ): List<String>? {
        if (groupName in visiting) return null
        val group = proxies[groupName] ?: return null
        if (!group.type.equals(SELECTOR, ignoreCase = true)) return null
        if (group.all.contains(node)) return listOf(groupName)
        val next = visiting + groupName
        for (child in group.all) {
            val childInfo = proxies[child] ?: continue
            if (!childInfo.type.equals(SELECTOR, ignoreCase = true)) continue
            val sub = pathTo(proxies, child, node, next)
            if (sub != null) return listOf(groupName) + sub
        }
        return null
    }

    private val GROUP_TYPES = setOf("selector", "urltest", "fallback", "loadbalance", "relay")

    private val BUILTIN_TYPES = setOf("direct", "reject", "rejectdrop", "pass", "compatible", "dns")

    private val BUILTIN_NAMES = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE", "GLOBAL")

    private const val SELECTOR = "Selector"
    private const val DEFAULT_GROUP = "Proxies"
}