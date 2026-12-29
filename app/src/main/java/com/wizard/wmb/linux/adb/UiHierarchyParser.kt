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
)

data class UiSnapshot(
    val rotation: Int,
    val nodes: List<UiNode>,
    val totalMeaningful: Int,
    val rawNodeCount: Int,
    val truncated: Boolean,
)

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
        var index = 0
        for (raw in rawNodes) {
            val attrs = raw.attrs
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
            if (index >= maxNodes) {
                // 仍需统计 meaningful 总数，供截断提示使用
                index++
                continue
            }
            val safeText = if (password && rawText.isNotEmpty()) "••••••" else rawText
            meaningful += UiNode(
                index = index,
                depth = raw.depth,
                className = className,
                simpleClass = simpleClass,
                text = safeText,
                contentDesc = contentDesc,
                resourceId = resourceId,
                packageName = attrs["package"].orEmpty(),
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
            index++
        }
        return UiSnapshot(
            rotation = rotation,
            nodes = meaningful,
            totalMeaningful = index,
            rawNodeCount = rawNodes.size,
            truncated = index > meaningful.size,
        )
    }

    fun format(snapshot: UiSnapshot): String = buildString {
        append("UI 树（rotation=${snapshot.rotation}，有效节点 ${snapshot.totalMeaningful} 个")
        if (snapshot.truncated) append("，仅显示前 ${snapshot.nodes.size} 个")
        append("）\n")
        snapshot.nodes.forEach { n ->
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
        append("提示：节点编号只在下次操作/重新获取 UI 树前有效；坐标均为屏幕像素。")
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