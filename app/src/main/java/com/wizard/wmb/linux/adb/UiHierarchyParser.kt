package com.wizard.wmb.linux.adb

/** 屏幕坐标矩形（Android 屏幕像素，原点左上角）。 */
data class UiRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = width <= 0 || height <= 0
}

/** 从 `uiautomator dump` 解析出的一个可见节点；index 即模型在 UI 树文本中看到的节点编号。 */
data class UiNode(
    val index: Int,
    val depth: Int,
    val className: String,
    val simpleClass: String,
    val text: String,
    val contentDesc: String,
    val resourceId: String,
    val packageName: String,
    val bounds: UiRect,
    val clickable: Boolean,
    val longClickable: Boolean,
    val focusable: Boolean,
    val focused: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val scrollable: Boolean,
    val enabled: Boolean,
    val selected: Boolean,
    val password: Boolean,
    val editable: Boolean,
    /** 子节点在 [UiSnapshot.nodes] 中的下标（由扁平节点深度栈推导，便于无障碍取树与解析器共用结构）。 */
    val children: List<Int> = emptyList(),
)

data class UiSnapshot(
    val rotation: Int,
    val nodes: List<UiNode>,
    val totalMeaningful: Int,
    val rawNodeCount: Int,
    val truncated: Boolean,
)

/** 按文字/描述查找 UI 节点的结果。 */
sealed interface UiLookupResult {
    data class Found(val node: UiNode) : UiLookupResult
    data class Ambiguous(val matches: List<UiNode>) : UiLookupResult
    data class NotFound(val query: String) : UiLookupResult
}

/**
 * 轻量 XML 树解析器：只读取 `<hierarchy>` 与 `<node>` 的属性，不引入平台依赖，便于 JVM 单测。
 *
 * - 保留文档顺序与嵌套深度，过滤没有文本、描述、id 且不可交互的纯布局容器；
 * - 密码框的 text 强制打码；节点编号按过滤后的展示顺序从 0 递增；
 * - 最多保留 [DEFAULT_MAX_NODES] 个节点，防止超长页面把上下文撑爆。
 */
object UiHierarchyParser {
    const val DEFAULT_MAX_NODES = 160

    private data class RawNode(val depth: Int, val attrs: Map<String, String>)

    /** 本应用包名：悬浮小窗等自身窗口节点不进入 UI 树，避免模型把悬浮窗内容当成目标界面。 */
    const val SELF_PACKAGE = "com.wizard.wmb"

    fun parse(xml: String, maxNodes: Int = DEFAULT_MAX_NODES): UiSnapshot? {
        if (xml.isBlank()) return null
        val start = xml.indexOf("<hierarchy")
        if (start < 0) return null
        val endTag = xml.lastIndexOf("</hierarchy>")
        val rootEnd = findTagEnd(xml, start)
        if (rootEnd < 0) return null
        val limit = if (endTag > rootEnd) endTag else xml.length
        val rootAttrs = parseAttrs(xml.substring(start + "<hierarchy".length, rootEnd))
        val rotation = rootAttrs["rotation"]?.trim()?.toIntOrNull() ?: 0

        val rawNodes = ArrayList<RawNode>()
        var depth = 0
        var i = rootEnd + 1
        while (i < limit) {
            val lt = xml.indexOf('<', i)
            if (lt < 0 || lt >= limit) break
            if (xml.startsWith("<!--", lt)) {
                val c = xml.indexOf("-->", lt + 4)
                i = if (c < 0) limit else c + 3
                continue
            }
            if (xml.startsWith("<![CDATA[", lt)) {
                val c = xml.indexOf("]]>", lt + 9)
                i = if (c < 0) limit else c + 3
                continue
            }
            if (xml.startsWith("<?", lt)) {
                val c = xml.indexOf("?>", lt + 2)
                i = if (c < 0) limit else c + 2
                continue
            }
            if (xml.startsWith("<!", lt)) {
                val gt = findTagEnd(xml, lt)
                i = if (gt < 0) limit else gt + 1
                continue
            }
            val gt = findTagEnd(xml, lt)
            if (gt < 0 || gt > limit) break
            val body = xml.substring(lt + 1, gt).trim()
            if (body.startsWith("/")) {
                val name = body.drop(1).trim().lowercase()
                if (name == "node") depth = (depth - 1).coerceAtLeast(0)
                i = gt + 1
                continue
            }
            val selfClosing = body.endsWith("/")
            val inner = if (selfClosing) body.dropLast(1).trimEnd() else body
            val space = inner.indexOfFirst { it.isWhitespace() }
            val tagName = (if (space < 0) inner else inner.substring(0, space)).lowercase()
            if (tagName == "node") {
                val attrText = if (space < 0) "" else inner.substring(space + 1)
                rawNodes += RawNode(depth, parseAttrs(attrText))
                if (!selfClosing) depth++
            }
            i = gt + 1
        }
        if (rawNodes.isEmpty()) return null

        val meaningful = ArrayList<UiNode>(rawNodes.size)
        for (raw in rawNodes) {
            val attrs = raw.attrs
            val packageName = attrs["package"].orEmpty()
            if (packageName == SELF_PACKAGE) continue
            val bounds = parseBounds(attrs["bounds"]) ?: continue
            if (bounds.isEmpty) continue
            val className = attrs["class"].orEmpty()
            val simpleClass = className.substringAfterLast('.').ifEmpty { className.ifEmpty { "View" } }
            val password = attrs["password"] == "true"
            val rawText = attrs["text"].orEmpty()
            val editable = className.contains("EditText", ignoreCase = true) ||
                className.contains("AutoCompleteTextView", ignoreCase = true) ||
                className.contains("TextInput", ignoreCase = true)
            val clickable = attrs["clickable"] == "true"
            val longClickable = attrs["long-clickable"] == "true"
            val checkable = attrs["checkable"] == "true"
            val scrollable = attrs["scrollable"] == "true"
            val focusable = attrs["focusable"] == "true"
            val focused = attrs["focused"] == "true"
            val contentDesc = attrs["content-desc"].orEmpty()
            val resourceId = attrs["resource-id"].orEmpty()
            val hasText = rawText.isNotBlank() || contentDesc.isNotBlank()
            if (!hasText && resourceId.isBlank() && !clickable && !longClickable && !checkable &&
                !scrollable && !focused && !editable && !password
            ) continue
            val safeText = if (password && rawText.isNotEmpty()) "••••••" else rawText
            meaningful += UiNode(
                index = 0,
                depth = raw.depth,
                className = className,
                simpleClass = simpleClass,
                text = safeText,
                contentDesc = contentDesc,
                resourceId = resourceId,
                packageName = packageName,
                bounds = bounds,
                clickable = clickable,
                longClickable = longClickable,
                focusable = focusable,
                focused = focused,
                checkable = checkable,
                checked = attrs["checked"] == "true",
                scrollable = scrollable,
                enabled = attrs["enabled"] != "false",
                selected = attrs["selected"] == "true",
                password = password,
                editable = editable,
            )
        }
        if (meaningful.isEmpty()) {
            return UiSnapshot(
                rotation = rotation,
                nodes = emptyList(),
                totalMeaningful = 0,
                rawNodeCount = rawNodes.size,
                truncated = false,
            )
        }
        return buildSnapshot(rotation, meaningful, rawNodes.size, maxNodes)
    }

    /**
     * 去重、按关键节点优先级截断并重编号。`uiautomator dump` 解析与内置无障碍取树共用该路径，
     * 保证两条来源的节点字段、去重与截断行为一致。
     */
    internal fun buildSnapshot(
        rotation: Int,
        meaningful: List<UiNode>,
        rawNodeCount: Int,
        maxNodes: Int = DEFAULT_MAX_NODES,
    ): UiSnapshot? {
        if (meaningful.isEmpty()) return null
        // 去重：部分应用（如微信/Compose 页面）会输出多个相同 bounds 与文本的重复层级节点；
        // 同 bounds + 同文本/描述只保留一个，优先保留可交互（clickable/editable 等）的节点。
        val deduped = ArrayList<UiNode>(meaningful.size)
        val seen = HashMap<String, Int>()
        for (node in meaningful) {
            val key = "${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}|${node.text}|${node.contentDesc}"
            val existing = seen[key]
            if (existing != null) {
                if (interactionScore(node) > interactionScore(deduped[existing])) deduped[existing] = node
                continue
            }
            seen[key] = deduped.size
            deduped += node
        }
        // 超长页面按“带文字/描述、可点击/可编辑等关键交互节点优先”挑选保留节点，
        // 再按原文档顺序重排并重新编号，避免只截前 N 个导致页面底部按钮丢失。
        val nodes = if (deduped.size > maxNodes) {
            deduped.withIndex()
                .sortedWith(
                    compareByDescending<IndexedValue<UiNode>> { retentionScore(it.value) }
                        .thenBy { it.index },
                )
                .take(maxNodes)
                .sortedBy { it.index }
                .map { it.value }
        } else {
            deduped
        }
        val indexed = attachChildren(nodes.mapIndexed { i, n -> n.copy(index = i) })
        return UiSnapshot(
            rotation = rotation,
            nodes = indexed,
            totalMeaningful = deduped.size,
            rawNodeCount = rawNodeCount,
            truncated = deduped.size > indexed.size,
        )
    }

    /** 依据扁平节点的 depth 恢复 children 下标列表，供需要遍历/核对层级的调用方使用。 */
    private fun attachChildren(nodes: List<UiNode>): List<UiNode> {
        if (nodes.isEmpty()) return nodes
        val childLists = Array(nodes.size) { ArrayList<Int>() }
        val stack = ArrayDeque<Int>()
        for (i in nodes.indices) {
            val depth = nodes[i].depth
            while (stack.isNotEmpty() && nodes[stack.last()].depth >= depth) stack.removeLast()
            if (stack.isNotEmpty()) childLists[stack.last()].add(i)
            stack.addLast(i)
        }
        return nodes.mapIndexed { i, n -> n.copy(children = childLists[i]) }
    }

    /** 截断时保留节点的优先级：文字/描述与可点击/可编辑节点优先，纯布局容器最低。 */
    private fun retentionScore(n: UiNode): Int {
        var score = 0
        if (n.text.isNotBlank() || n.contentDesc.isNotBlank()) score += 30
        if (n.clickable) score += 35
        if (n.editable) score += 35
        if (n.longClickable) score += 8
        if (n.checkable) score += 6
        if (n.focused) score += 5
        if (n.scrollable) score += 3
        if (n.resourceId.isNotBlank()) score += 2
        return score
    }

    private fun interactionScore(n: UiNode): Int {
        var score = 0
        if (n.clickable) score += 8
        if (n.longClickable) score += 2
        if (n.editable) score += 4
        if (n.checkable) score += 2
        if (n.focused) score += 1
        if (n.enabled) score += 1
        return score
    }

    /** 文本/描述/资源名归一化：去首尾空白、转小写、压缩连续空白。 */
    fun normalizeQuery(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun matchScore(node: UiNode, query: String): Int {
        val text = normalizeQuery(node.text)
        val desc = normalizeQuery(node.contentDesc)
        val idTail = normalizeQuery(node.resourceId.substringAfterLast('/'))
        fun score(value: String): Int = when {
            value.isEmpty() -> 0
            value == query -> 120
            value.startsWith(query) -> 90
            value.contains(query) -> 70
            else -> 0
        }
        var best = maxOf(score(text), score(desc), score(idTail))
        if (best == 0) return 0
        if (node.clickable) best += 20
        if (node.longClickable) best += 4
        if (node.editable) best += 6
        if (node.enabled) best += 4
        if (node.selected) best += 2
        return best
    }

    private fun area(bounds: UiRect): Long = bounds.width.toLong().coerceAtLeast(0) * bounds.height.toLong().coerceAtLeast(0)

    /** 查找最匹配文字/描述/资源名的节点；多个同分候选判为歧义，交回模型用 node 编号确认。 */
    fun lookup(snapshot: UiSnapshot, query: String, maxCandidates: Int = 5): UiLookupResult {
        val q = normalizeQuery(query)
        if (q.isEmpty()) return UiLookupResult.NotFound(query)
        val scored = snapshot.nodes.mapNotNull { n ->
            val s = matchScore(n, q)
            if (s > 0) n to s else null
        }
        if (scored.isEmpty()) return UiLookupResult.NotFound(query)
        val sorted = scored.sortedWith(
            compareByDescending<Pair<UiNode, Int>> { it.second }
                .thenBy { area(it.first.bounds) }
                .thenBy { it.first.index },
        )
        val topScore = sorted.first().second
        val tied = sorted.filter { it.second == topScore }.map { it.first }
        return if (tied.size == 1) {
            UiLookupResult.Found(tied.first())
        } else {
            UiLookupResult.Ambiguous(tied.take(maxCandidates.coerceAtLeast(1)))
        }
    }

    /** 返回按匹配度排序的全部匹配节点（用于 ui 的 find 过滤显示）。 */
    fun search(snapshot: UiSnapshot, query: String): List<UiNode> {
        val q = normalizeQuery(query)
        if (q.isEmpty()) return emptyList()
        return snapshot.nodes.mapNotNull { n ->
            val s = matchScore(n, q)
            if (s > 0) n to s else null
        }.sortedWith(
            compareByDescending<Pair<UiNode, Int>> { it.second }
                .thenBy { area(it.first.bounds) }
                .thenBy { it.first.index },
        ).map { it.first }
    }

    /**
     * 查找屏幕坐标附近（默认 160 屏幕像素内）最近的节点，用于坐标点击后的“命中了哪个节点”提示。
     * 不改变坐标语义，只提供优先改用 node/text 的线索。
     */
    fun nearestNode(snapshot: UiSnapshot, x: Int, y: Int, maxDistancePx: Int = 160): UiNode? {
        val maxSq = maxDistancePx.toLong().coerceAtLeast(0L) * maxDistancePx.toLong().coerceAtLeast(0L)
        data class Candidate(val node: UiNode, val distSq: Long, val area: Long, val interactive: Int)
        return snapshot.nodes
            .mapNotNull { n ->
                val dx = when {
                    x < n.bounds.left -> n.bounds.left - x
                    x > n.bounds.right -> x - n.bounds.right
                    else -> 0
                }.toLong()
                val dy = when {
                    y < n.bounds.top -> n.bounds.top - y
                    y > n.bounds.bottom -> y - n.bounds.bottom
                    else -> 0
                }.toLong()
                val distSq = dx * dx + dy * dy
                if (distSq > maxSq) null
                else Candidate(
                    node = n,
                    distSq = distSq,
                    area = area(n.bounds),
                    interactive = if (n.clickable || n.editable || n.text.isNotBlank() || n.contentDesc.isNotBlank()) 0 else 1,
                )
            }
            .sortedWith(
                compareBy<Candidate> { it.distSq }
                    .thenBy { it.interactive }
                    .thenBy { it.area }
                    .thenBy { it.node.index },
            )
            .firstOrNull()
            ?.node
    }

    /** 节点过稀（少于 3 个有效节点，或没有任何带文字/描述的节点）时建议附带截图视觉回退。 */
    fun isSparse(snapshot: UiSnapshot): Boolean {
        if (snapshot.nodes.size < 3) return true
        val textNodes = snapshot.nodes.count { it.text.isNotBlank() || it.contentDesc.isNotBlank() }
        return textNodes == 0
    }

    fun format(snapshot: UiSnapshot, only: List<UiNode>? = null, label: String? = null): String = buildString {
        if (only != null) {
            append(label ?: "UI 树匹配结果（${only.size} 个节点）").append('\n')
            only.forEach { appendNode(it) }
        } else {
            append("UI 树（rotation=${snapshot.rotation}，有效节点 ${snapshot.totalMeaningful} 个")
            if (snapshot.truncated) append("，仅显示前 ${snapshot.nodes.size} 个")
            append("）\n")
            snapshot.nodes.forEach { appendNode(it) }
        }
        append("提示：节点编号只在下次操作/重新获取 UI 树前有效；坐标均为屏幕像素。")
    }

    private fun StringBuilder.appendNode(n: UiNode) {
        append('[').append(n.index).append("] ")
        append("  ".repeat(n.depth.coerceIn(0, 8)))
        append(n.simpleClass.ifBlank { "View" })
        if (n.text.isNotBlank()) append(" text=\"").append(cleanAttr(n.text, 80)).append('"')
        if (n.contentDesc.isNotBlank()) append(" desc=\"").append(cleanAttr(n.contentDesc, 60)).append('"')
        if (n.resourceId.isNotBlank()) append(" id=").append(cleanAttr(n.resourceId, 72))
        append(" bounds=[${n.bounds.left},${n.bounds.top}][${n.bounds.right},${n.bounds.bottom}]")
        val flags = ArrayList<String>(8)
        if (n.clickable) flags += "click"
        if (n.longClickable) flags += "long"
        if (n.editable) flags += "edit"
        if (n.checkable) flags += if (n.checked) "checked" else "checkable"
        if (n.scrollable) flags += "scroll"
        if (n.focusable) flags += "focus"
        if (n.focused) flags += "focused"
        if (n.password) flags += "password"
        if (n.selected) flags += "selected"
        if (!n.enabled) flags += "disabled"
        if (flags.isNotEmpty()) append(" [").append(flags.joinToString(",")).append(']')
        append('\n')
    }

    private fun cleanAttr(raw: String, max: Int): String =
        raw.replace(Regex("[\\r\\n\\t]+"), " ").replace('"', '\'').trim().take(max)

    private fun parseBounds(raw: String?): UiRect? {
        val m = Regex("""^\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]$""").matchEntire(raw?.trim().orEmpty()) ?: return null
        return UiRect(
            left = m.groupValues[1].toIntOrNull() ?: return null,
            top = m.groupValues[2].toIntOrNull() ?: return null,
            right = m.groupValues[3].toIntOrNull() ?: return null,
            bottom = m.groupValues[4].toIntOrNull() ?: return null,
        )
    }

    private fun findTagEnd(s: String, start: Int): Int {
        var quote = '\u0000'
        var i = start + 1
        while (i < s.length) {
            val c = s[i]
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '>') {
                return i
            }
            i++
        }
        return -1
    }

    private fun parseAttrs(body: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = 0
        val len = body.length
        while (i < len) {
            while (i < len && body[i].isWhitespace()) i++
            if (i >= len) break
            val nameStart = i
            while (i < len && !body[i].isWhitespace() && body[i] != '=') i++
            val name = body.substring(nameStart, i)
            while (i < len && body[i].isWhitespace()) i++
            if (i >= len || body[i] != '=') {
                if (name.isNotEmpty()) out[name] = ""
                continue
            }
            i++
            while (i < len && body[i].isWhitespace()) i++
            if (i >= len) break
            val quote = body[i]
            if (quote != '"' && quote != '\'') {
                val valueStart = i
                while (i < len && !body[i].isWhitespace()) i++
                out[name] = decodeXml(body.substring(valueStart, i))
                continue
            }
            i++
            val valueStart = i
            while (i < len && body[i] != quote) i++
            val raw = body.substring(valueStart, i.coerceAtMost(len))
            if (i < len) i++
            out[name] = decodeXml(raw)
        }
        return out
    }

    private fun decodeXml(raw: String): String {
        if (!raw.contains('&')) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '&') {
                sb.append(c)
                i++
                continue
            }
            val semi = raw.indexOf(';', i + 1)
            if (semi < 0) {
                sb.append(c)
                i++
                continue
            }
            val entity = raw.substring(i + 1, semi)
            val decoded = when {
                entity == "amp" -> "&"
                entity == "lt" -> "<"
                entity == "gt" -> ">"
                entity == "quot" -> "\""
                entity == "apos" -> "'"
                entity.startsWith("#x") || entity.startsWith("#X") -> entity.drop(2).toIntOrNull(16)?.let { codePoint ->
                    runCatching { String(Character.toChars(codePoint)) }.getOrNull()
                }
                entity.startsWith("#") -> entity.drop(1).toIntOrNull()?.let { codePoint ->
                    runCatching { String(Character.toChars(codePoint)) }.getOrNull()
                }
                else -> null
            }
            if (decoded != null) {
                sb.append(decoded)
            } else {
                sb.append(raw, i, semi + 1)
            }
            i = semi + 1
        }
        return sb.toString()
    }
}