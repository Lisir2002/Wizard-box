package com.wizard.wmb.linux.adb

/** 从 AccessibilityNodeInfo 扁平化得到的原始节点（纯 JVM 数据，便于单测树构建/截断/withheld 判定）。 */
data class A11yRawNode(
    val depth: Int,
    val className: String,
    val text: String,
    val contentDesc: String,
    val resourceId: String,
    val packageName: String,
    val bounds: UiRect,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val focusable: Boolean = false,
    val focused: Boolean = false,
    val selected: Boolean = false,
    val password: Boolean = false,
)

sealed interface WechatA11yCapture {
    data class Success(val snapshot: UiSnapshot, val rawVisited: Int) : WechatA11yCapture
    data class Failure(val reason: String, val message: String) : WechatA11yCapture
}

/** 内置无障碍节点树构建器：复用 [UiHierarchyParser] 的去重/关键节点截断/编号与 children 结构。 */
object WechatA11yTreeBuilder {
    const val MAX_DEPTH = 24
    const val MAX_VISITED = 700

    /**
     * 微信限制节点读取时的判定：根节点无子节点、bounds 为空且 className 为空。
     * 此时返回专门状态，而不是伪造成功或继续拿 ADB dump 的混淆空树当结果。
     */
    fun isWithheld(rootClass: String?, rootChildCount: Int, rootBounds: UiRect?): Boolean =
        rootChildCount == 0 &&
            rootClass.isNullOrBlank() &&
            (rootBounds == null || rootBounds.isEmpty)

    fun build(
        rawNodes: List<A11yRawNode>,
        rotation: Int = 0,
        rawVisited: Int = rawNodes.size,
        maxNodes: Int = UiHierarchyParser.DEFAULT_MAX_NODES,
    ): UiSnapshot? {
        if (rawNodes.isEmpty()) return null
        val meaningful = ArrayList<UiNode>(rawNodes.size)
        for (raw in rawNodes) {
            if (raw.packageName == UiHierarchyParser.SELF_PACKAGE) continue
            if (raw.bounds.isEmpty) continue
            val className = raw.className
            val simpleClass = className.substringAfterLast('.').ifEmpty { className.ifEmpty { "View" } }
            val editable = raw.editable ||
                className.contains("EditText", ignoreCase = true) ||
                className.contains("AutoCompleteTextView", ignoreCase = true) ||
                className.contains("TextInput", ignoreCase = true)
            val hasText = raw.text.isNotBlank() || raw.contentDesc.isNotBlank()
            if (!hasText && raw.resourceId.isBlank() && !raw.clickable && !raw.longClickable &&
                !raw.checkable && !raw.scrollable && !raw.focused && !editable && !raw.password
            ) continue
            val safeText = if (raw.password && raw.text.isNotEmpty()) "••••••" else raw.text
            meaningful += UiNode(
                index = 0,
                depth = raw.depth,
                className = className,
                simpleClass = simpleClass,
                text = safeText,
                contentDesc = raw.contentDesc,
                resourceId = raw.resourceId,
                packageName = raw.packageName,
                bounds = raw.bounds,
                clickable = raw.clickable,
                longClickable = raw.longClickable,
                focusable = raw.focusable,
                focused = raw.focused,
                checkable = raw.checkable,
                checked = raw.checked,
                scrollable = raw.scrollable,
                enabled = raw.enabled,
                selected = raw.selected,
                password = raw.password,
                editable = editable,
            )
        }
        return UiHierarchyParser.buildSnapshot(
            rotation = rotation,
            meaningful = meaningful,
            rawNodeCount = rawVisited,
            maxNodes = maxNodes,
        )
    }
}