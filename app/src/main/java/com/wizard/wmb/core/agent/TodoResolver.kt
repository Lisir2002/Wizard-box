package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatReplyKind
import com.wizard.wmb.core.model.ChatRole

/**
 * 把聊天记录里的 todo 工具调用还原成最新的任务清单状态。
 *
 * 状态完全由已有消息推导，不新增持久化字段，因此缓存结果、历史对话和实时流式更新
 * 都走同一条路径；失败的调用不会覆盖上一份有效清单。
 *
 * 双轨进度：模型显式调用 todo 即时生效；若模型忘记重写清单，也会根据最近一次清单之后
 * 模型自己输出的阶段汇报（第 N 步编号、「现在开始/接下来…」切换词与关键词命中、最终完成总结）
 * 单调向前推进，避免清单永远卡在 0/N 的第一步。
 */
object TodoResolver {

    /** 解析单次 todo 调用的状态；执行中可用写入参数即时预览 */
    fun stateForOp(op: ChatOp): TodoState? {
        if (op.name != TODO_TOOL_NAME || op.state == ChatOpState.Failed) return null
        if (op.state == ChatOpState.Done) {
            TodoList.parseRendered(op.output)?.let { return it }
        }
        return TodoList.parseWriteArgs(op.args)
    }

    private data class Located(val state: TodoState, val msgIdx: Int, val blockIdx: Int)

    private fun locateInMessage(message: ChatMessage, msgIdx: Int): Located? {
        for (bi in message.blocks.indices.reversed()) {
            val b = message.blocks[bi]
            if (b !is ChatBlock.Operations) continue
            for (op in b.items.asReversed()) {
                val s = stateForOp(op)
                if (s != null) return Located(s, msgIdx, bi)
            }
        }
        return null
    }

    private fun latestLocated(messages: List<ChatMessage>): Located? {
        for (mi in messages.indices.reversed()) {
            locateInMessage(messages[mi], mi)?.let { return it }
        }
        return null
    }

    /** 这条消息里是否已有成功的 todo 调用（含 code_execute 脚本里内嵌的 todo） */
    private fun messageHasTodo(message: ChatMessage): Boolean =
        message.role == ChatRole.Assistant && message.blocks
            .filterIsInstance<ChatBlock.Operations>()
            .flatMap { it.items }
            .any { it.name == TODO_TOOL_NAME && it.state != ChatOpState.Failed }

    /** 查找整个对话里最近一次有效的任务清单 */
    fun latest(messages: List<ChatMessage>): TodoState? = latestLocated(messages)?.state

    /**
     * 输入框上方吸附组件使用的状态。
     * 除模型显式 todo 外，叠加最近清单之后的模型汇报做确定性单调进度推进。
     */
    fun forComposer(messages: List<ChatMessage>, generating: Boolean): TodoState? {
        val last = messages.lastOrNull()
        val currentTurnHasTodo = last != null && messageHasTodo(last)
        // 流式生成期间当前轮已写出自己的清单时只看当前这条助手消息，避免被上一轮的旧清单干扰
        val located = if (generating && currentTurnHasTodo) {
            locateInMessage(last!!, messages.lastIndex)
        } else {
            latestLocated(messages)
        } ?: return null
        val base = located.state
        val intermediate = mutableListOf<String>()
        val finalReplies = mutableListOf<String>()
        messages.forEachIndexed { mi, message ->
            if (mi < located.msgIdx || message.role != ChatRole.Assistant) return@forEachIndexed
            message.blocks.forEachIndexed { bi, block ->
                if (mi == located.msgIdx && bi <= located.blockIdx) return@forEachIndexed
                if (block is ChatBlock.Segment) {
                    val reply = block.reply ?: return@forEachIndexed
                    if (reply.text.isBlank()) return@forEachIndexed
                    if (reply.kind == ChatReplyKind.Final) finalReplies.add(reply.text) else intermediate.add(reply.text)
                }
            }
        }
        val advanced = advanceWithReplies(base, intermediate, finalReplies.lastOrNull().orEmpty())
        if (!generating) return advanced
        if (last == null) return advanced
        if (!currentTurnHasTodo && TodoList.progress(advanced.items).allDone) return null
        return advanced
    }

    private val transitionCues = listOf(
        "现在开始", "现在进入", "现在开始进行", "接下来", "下一步", "接着做", "接着写", "接着开始",
        "现在开始写", "开始编写", "开始写", "随后开始", "随后进入", "转入", "进入下一步",
    )

    private val doneStepRegex = Regex(
        """(?:已完成|完成了)\s*第\s*(\d{1,2})\s*步|第\s*(\d{1,2})\s*步\s*(?:已经|已)?(?:全部)?(?:完成|搞定)"""
    )
    private val startStepRegex = Regex(
        """(?:现在开始|现在进入|接下来(?:做|进行)?|开始|进入|进行)\s*第\s*(\d{1,2})\s*(?:步|阶段)"""
    )
    private val allDoneCues = listOf("全部完成", "全部搭建完成", "已全部完成", "都已完成", "整体完成", "搭建完成并", "已部署完成", "部署完成并", "完成全部")

    /**
     * 纯函数：根据中间回复和最终回复推进清单进度（只向前推，绝不回退已完成项）。
     */
    fun advanceWithReplies(
        base: TodoState,
        intermediateTexts: List<String>,
        finalText: String = "",
    ): TodoState {
        if (base.items.isEmpty()) return base
        val items = base.items.toMutableList()

        fun markBeforeCompleted(activeIdx: Int) {
            for (i in items.indices) {
                if (i < activeIdx && items[i].status != "cancelled") {
                    items[i] = items[i].copy(status = "completed")
                }
            }
        }

        fun markActive(activeIdx: Int) {
            if (activeIdx !in items.indices) return
            markBeforeCompleted(activeIdx)
            if (items[activeIdx].status != "cancelled") items[activeIdx] = items[activeIdx].copy(status = "in_progress")
            // 保证同时最多一个 in_progress
            for (i in items.indices) {
                if (i != activeIdx && items[i].status == "in_progress") {
                    items[i] = items[i].copy(status = "completed")
                }
            }
        }

        fun processText(text: String, isFinal: Boolean) {
            if (text.isBlank() || TodoList.progress(items.toList()).allDone) return

            // 1. 显式「第 N 步」编号信号（置信度最高）
            doneStepRegex.findAll(text).forEach { m ->
                val n = (m.groupValues[1].ifBlank { m.groupValues[2] }).toIntOrNull() ?: return@forEach
                if (n in 1..items.size) {
                    // 已完成第 N 步：第 N 项完成，若还有后续则把第 N+1 项设为进行中（仅当当前首未完成项不晚于第 N+1 项）
                    val firstUndone = items.indexOfFirst { it.status == "pending" || it.status == "in_progress" }
                    if (firstUndone == -1 || firstUndone <= n) {
                        markBeforeCompleted((n + 1).coerceAtMost(items.size))
                        for (i in 0 until n.coerceAtMost(items.size)) {
                            if (items[i].status != "cancelled") items[i] = items[i].copy(status = "completed")
                        }
                        if (n < items.size) markActive(n) else for (i in items.indices) {
                            if (items[i].status != "cancelled") items[i] = items[i].copy(status = "completed")
                        }
                    }
                }
            }
            startStepRegex.findAll(text).forEach { m ->
                val n = m.groupValues[1].toIntOrNull() ?: return@forEach
                val idx = n - 1
                val firstUndone = items.indexOfFirst { it.status == "pending" || it.status == "in_progress" }
                if (idx in items.indices && (firstUndone == -1 || firstUndone <= idx)) {
                    markActive(idx)
                }
            }

            // 2. 阶段切换词 + 待办项关键词重合度（如「数据库已常驻运行。现在开始写博客代码（前台、后台…）」）
            if (transitionCues.any { text.contains(it) }) {
                val firstUndone = items.indexOfFirst { it.status == "pending" || it.status == "in_progress" }
                if (firstUndone != -1) {
                    val replyTokens = matchTokens(text)
                    var bestIdx = -1
                    var bestScore = 0
                    for (k in (firstUndone + 1) until items.size) {
                        if (items[k].status != "pending") continue
                        val score = overlapScore(items[k].content, replyTokens)
                        if (score >= 3 && score > bestScore) {
                            bestScore = score
                            bestIdx = k
                        }
                    }
                    if (bestIdx > firstUndone) markActive(bestIdx)
                }
            }

            // 3. 最终回复明确宣告整体完成时收尾（避免“环境已完成”这类局部完成误判）
            if (isFinal) {
                val hasGlobalDone = allDoneCues.any { text.contains(it) } ||
                    (text.contains("完成") && text.contains("验证通过") && text.contains("访问"))
                val negated = listOf("尚未完成", "还未完成", "未完成部分", "仍有未完成", "未能完成").any { text.contains(it) }
                if (hasGlobalDone && !negated) {
                    for (i in items.indices) {
                        if (items[i].status != "cancelled") items[i] = items[i].copy(status = "completed")
                    }
                }
            }
        }

        intermediateTexts.forEach { processText(it, false) }
        if (finalText.isNotBlank()) processText(finalText, true)
        return base.copy(items = items)
    }

    private val tokenStopBigrams = setOf(
        "的", "与", "和", "并", "及", "或", "在", "把", "用", "为", "对", "从", "到", "了", "是",
        "进行", "相关", "工作", "任务", "一个", "一下", "现在", "开始", "接着", "然后", "以及", "部分",
    )

    private val tokenStopChars = setOf('的', '与', '和', '并', '及', '或', '在', '把', '用', '为', '对', '从', '到', '了', '是')

    /** 中文按相邻 2/3 字片段 + 英文标识词提取用于重合匹配的标识集合（过滤首尾虚词） */
    private fun matchTokens(text: String): Set<String> {
        val clean = text.lowercase()
        val out = mutableSetOf<String>()
        Regex("[a-z][a-z0-9+#._-]{1,20}").findAll(clean).forEach { out.add(it.value) }
        Regex("[\\u4e00-\\u9fa5]{2,}").findAll(clean).forEach { m ->
            val seg = m.value
            for (i in 0 until seg.length - 1) {
                val bg = seg.substring(i, i + 2)
                if (bg !in tokenStopBigrams && bg.first() !in tokenStopChars && bg.last() !in tokenStopChars) out.add(bg)
            }
            if (seg.length >= 3) {
                for (i in 0 until seg.length - 2) {
                    val tg = seg.substring(i, i + 3)
                    if (tg.first() !in tokenStopChars && tg.last() !in tokenStopChars) out.add(tg)
                }
            }
        }
        return out
    }

    /** 一项任务的内容与回复文本的标识重合度（项文本自身拆词后看有多少在回复里出现） */
    private fun overlapScore(itemContent: String, replyTokens: Set<String>): Int {
        if (replyTokens.isEmpty()) return 0
        val itemTokens = matchTokens(itemContent)
        // 英文单词/包名命中权重略高，中文二元组正常计数（三元组只作补充加分避免虚高）
        var score = 0
        for (t in itemTokens) {
            if (t !in replyTokens) continue
            score += when {
                t.first().code in 0x4e00..0x9fa5 && t.length == 3 -> 1
                else -> 2
            }
        }
        // 折算为「有效命中词数」：中文二元组权重 2 即 1 个词
        return score / 2 + if (score % 2 == 1) 1 else 0
    }

    const val TODO_TOOL_NAME = "todo"
}
