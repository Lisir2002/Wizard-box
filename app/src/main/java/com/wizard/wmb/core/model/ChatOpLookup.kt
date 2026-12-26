package com.wizard.wmb.core.model

/**
 * 按操作块 + 操作 ID 定位详情弹层要展示的那条记录。
 *
 * 旧版本给 Code Mode 内部工具生成的 ID 形如 `inner-3-2`，不同代码块各自从 1 开始编号时
 * 很容易重名；如果只在整段对话里找第一条同 ID 记录，点后面的 `read_file` 会错开成前面
 * 某次 `web_search` 的详情。优先锁定用户实际点击的操作块，找不到时再退回按 ID 查找，
 * 这样新老对话记录都能显示正确内容。
 */
fun resolveDetailOp(messages: List<ChatMessage>, blockId: String?, opId: String?): ChatOp? {
    val targetId = opId?.takeIf { it.isNotBlank() } ?: return null
    val blocks = messages.asSequence()
        .flatMap { it.blocks.asSequence() }
        .filterIsInstance<ChatBlock.Operations>()
    if (!blockId.isNullOrBlank()) {
        blocks.firstOrNull { it.id == blockId }
            ?.items
            ?.firstOrNull { it.id == targetId }
            ?.let { return it }
    }
    return blocks.flatMap { it.items.asSequence() }.firstOrNull { it.id == targetId }
}