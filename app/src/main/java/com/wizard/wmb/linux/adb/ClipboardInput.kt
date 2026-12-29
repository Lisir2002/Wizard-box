package com.wizard.wmb.linux.adb

import java.security.MessageDigest
import java.util.Locale

/**
 * 剪贴板工具与粘贴链路的纯策略模型。
 *
 * 这里只处理动作校验、元信息摘要、粘贴策略顺序、菜单精确匹配与回读验证判定，
 * 不持有、不返回、不记录剪贴板正文；Android ClipboardManager 与 ADB 执行在 AdbDeviceManager 中完成。
 */
object ClipboardToolPolicy {
    const val ACTION_COPY = "copy"
    const val ACTION_CLEAR = "clear"
    /** 功能可用性优先：不按密码框/验证码框/搜索框预拦截，也不做敏感词或字段黑名单；只给极端的 binder 安全上限。 */
    const val MAX_COPY_CHARS = 2_000_000

    fun normalizeAction(raw: String?): String = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()

    fun validationError(action: String, text: String?): String? = when (action) {
        ACTION_COPY -> when {
            text == null -> "clipboard(action=copy) 需要 text 参数；要清空剪贴板请用 action=clear。"
            text.isEmpty() -> "clipboard(action=copy) 的 text 不能为空；要清空剪贴板请用 action=clear。"
            text.length > MAX_COPY_CHARS -> "text 过长（${text.length} 字符），超过单次写入上限 $MAX_COPY_CHARS 字符；请分段写入。"
            else -> null
        }
        ACTION_CLEAR -> null
        else -> "未知的 clipboard action「$action」。支持 copy / clear。"
    }

    fun lineCount(text: String): Int = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1

    fun copyMeta(text: String): ClipboardCopyMeta = ClipboardCopyMeta(
        length = text.length,
        lines = lineCount(text),
        sha256 = sha256(text),
    )

    fun copySuccessMessage(text: String): String {
        val meta = copyMeta(text)
        return "已写入系统剪贴板：${meta.length} 字符，${meta.lines} 行（正文不返回，不写入日志、聊天记录或记忆）。"
    }

    fun clearSuccessMessage(): String =
        "已清空系统剪贴板（不保存或恢复用户原有剪贴板快照）。"

    /** 错误只给原因类别与长度，不拼接任何正文、片段或哈希。 */
    fun copyFailureReason(t: Throwable): String =
        "系统剪贴板写入异常（${t.javaClass.simpleName.ifBlank { "UnknownException" }}）"

    fun clearFailureReason(t: Throwable): String =
        "系统剪贴板清理异常（${t.javaClass.simpleName.ifBlank { "UnknownException" }}）"

    fun copyFailureMessage(reason: String, textLength: Int): String =
        "写入系统剪贴板失败：$reason（${textLength} 字符，正文未记录）。可重试，或改用 device(action=\"input_text\")。"

    fun clearFailureMessage(reason: String): String =
        "清空系统剪贴板失败：$reason。可重试 clipboard(action=\"clear\")。"

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> String.format("%02x", byte) }
}

/** 剪贴板内容的内存元信息：用于粘贴后验证长度/哈希，不保存正文。 */
data class ClipboardCopyMeta(
    val length: Int,
    val lines: Int,
    val sha256: String,
)

enum class PasteStrategy(val label: String) {
    ACCESSIBILITY_PASTE("无障碍 ACTION_PASTE"),
    ADB_KEYCODE_PASTE("ADB KEYCODE_PASTE(279)"),
    LONG_PRESS_MENU_PASTE("长按输入框菜单粘贴"),
}

/** 粘贴后从 UI 树/无障碍节点回读到的输入框探测结果，只保留长度与哈希，不暴露正文。 */
data class EditableProbe(
    val length: Int,
    val sha256: String,
    val sensitive: Boolean = false,
) {
    val readable: Boolean get() = !sensitive
}

data class PasteAttempt(
    val strategy: PasteStrategy,
    val ok: Boolean,
    val detail: String = "",
)

data class PasteVerification(
    val verified: Boolean?,
    val beforeLength: Int?,
    val afterLength: Int?,
    val note: String = "",
)

data class ClipboardPasteOutcome(
    val isError: Boolean,
    val reason: String?,
    val strategy: PasteStrategy?,
    val actionExecuted: Boolean,
    val verified: Boolean?,
    val message: String,
)

object ClipboardPastePolicy {
    const val KEYCODE_PASTE = 279
    const val KEYCODE_CTRL_LEFT = 113
    const val KEYCODE_A = 29
    const val KEYCODE_DEL = 67

    val STRATEGY_ORDER: List<PasteStrategy> = listOf(
        PasteStrategy.ACCESSIBILITY_PASTE,
        PasteStrategy.ADB_KEYCODE_PASTE,
        PasteStrategy.LONG_PRESS_MENU_PASTE,
    )

    private val PASTE_MENU_LABELS = setOf(
        "粘贴",
        "paste",
        "粘贴为纯文本",
        "paste as plain text",
    )

    private val SELECT_ALL_MENU_LABELS = setOf(
        "全选",
        "select all",
    )

    private fun normalizeMenuLabel(raw: String?): String =
        raw.orEmpty().trim().lowercase(Locale.ROOT)
            .removeSuffix("…").removeSuffix("...")
            .replace(Regex("\\s+"), " ")

    fun isPasteMenuLabel(raw: String?): Boolean = normalizeMenuLabel(raw) in PASTE_MENU_LABELS

    fun isSelectAllMenuLabel(raw: String?): Boolean = normalizeMenuLabel(raw) in SELECT_ALL_MENU_LABELS

    /** 只在 UI 树里找明确的“粘贴/Paste”菜单节点，不做模糊匹配，避免点到随机菜单项。 */
    fun findPasteMenuNode(snapshot: UiSnapshot): UiNode? =
        snapshot.nodes.firstOrNull { node ->
            node.enabled && (node.clickable || node.longClickable) &&
                (isPasteMenuLabel(node.text) || isPasteMenuLabel(node.contentDesc))
        }

    fun findSelectAllMenuNode(snapshot: UiSnapshot): UiNode? =
        snapshot.nodes.firstOrNull { node ->
            node.enabled && (node.clickable || node.longClickable) &&
                (isSelectAllMenuLabel(node.text) || isSelectAllMenuLabel(node.contentDesc))
        }

    /**
     * 粘贴内容回读验证：
     * - 无法回读、密码/敏感节点不可读、或不知道剪贴板期望长度/哈希时返回 null（不虚报成功）；
     * - replace=true 要求回读文本长度和 SHA-256 与剪贴板完全一致；
     * - 追加粘贴要求哈希一致（原为空）或长度增量与剪贴板长度一致，明显未变化/不一致判为 false。
     */
    fun verify(
        before: EditableProbe?,
        after: EditableProbe?,
        expected: ClipboardCopyMeta?,
        replace: Boolean,
    ): PasteVerification {
        val beforeLen = before?.length
        val afterLen = after?.length
        if (after == null) return PasteVerification(null, beforeLen, null, "no_readback")
        if (!after.readable) return PasteVerification(null, beforeLen, afterLen, "sensitive_or_password_node")
        if (expected == null) return PasteVerification(null, beforeLen, afterLen, "no_expected_clipboard_meta")
        val sameAsExpected = after.length == expected.length && after.sha256 == expected.sha256
        val verified: Boolean = if (replace) {
            sameAsExpected
        } else {
            when {
                sameAsExpected -> true
                before != null && before.readable -> after.length == before.length + expected.length
                else -> after.length >= expected.length && after.sha256 == expected.sha256
            }
        }
        return PasteVerification(
            verified = verified,
            beforeLength = beforeLen,
            afterLength = afterLen,
            note = if (verified) "matched" else "mismatch",
        )
    }

    fun evaluate(
        attempts: List<PasteAttempt>,
        strategy: PasteStrategy?,
        verification: PasteVerification?,
        expected: ClipboardCopyMeta?,
        replace: Boolean,
        verifyRequested: Boolean,
        editorActionLabel: String? = null,
        editorActionError: String? = null,
    ): ClipboardPasteOutcome {
        if (strategy == null) {
            val tried = attempts.joinToString("；") { attempt ->
                attempt.strategy.label + "=" + (if (attempt.ok) "ok" else attempt.detail.ifBlank { "failed" })
            }.ifBlank { "未执行任何策略" }
            return ClipboardPasteOutcome(
                isError = true,
                reason = "paste_unavailable",
                strategy = null,
                actionExecuted = false,
                verified = null,
                message = "粘贴不可用（reason=paste_unavailable）：已尝试 $tried。" +
                    "请确认输入框已聚焦、剪贴板已有内容（可先 clipboard(action=\"copy\", text=...)），" +
                    "也可以改用 device(action=\"input_text\")；若为空输入框或应用限制粘贴，请先 action=ui 检查界面。",
            )
        }
        val verified = verification?.verified
        val lengths = when {
            verification == null -> ""
            verification.beforeLength != null && verification.afterLength != null ->
                "输入框长度 ${verification.beforeLength}→${verification.afterLength}"
            verification.beforeLength != null -> "输入框长度 ${verification.beforeLength}→未知"
            verification.afterLength != null -> "输入框长度 未知→${verification.afterLength}"
            else -> "输入框长度未知"
        }
        val verifyNote = when {
            !verifyRequested -> "未执行回读验证（verify=false）"
            verified == true -> "回读确认匹配（$lengths）"
            verified == false -> "回读验证未通过（$lengths）"
            else -> {
                val why = when (verification?.note) {
                    "no_readback" -> "无法读取输入框节点"
                    "sensitive_or_password_node" -> "输入框为密码/敏感节点，不回读正文"
                    "no_expected_clipboard_meta" -> "缺少可比的剪贴板长度/哈希元信息"
                    else -> "无法回读输入框内容"
                }
                "无法回读确认输入框内容（$why）"
            }
        }
        var isError = false
        var reason: String? = null
        val base = when {
            verifyRequested && verified == false -> {
                isError = true
                reason = "paste_verify_failed"
                "已执行粘贴动作（策略：${strategy.label}），但$verifyNote；粘贴可能未生效，请用 device(action=\"ui\") 检查输入框，或回退 input_text。"
            }
            verifyRequested && verified == true -> {
                if (replace) "粘贴成功并已回读确认（策略：${strategy.label}；已覆盖原内容，$lengths）。"
                else "粘贴成功并已回读确认（策略：${strategy.label}；$lengths）。"
            }
            verifyRequested -> {
                "已执行粘贴动作（策略：${strategy.label}），但$verifyNote；建议用 device(action=\"ui\") 检查输入框，必要时回退 input_text。"
            }
            else -> {
                "已执行粘贴动作（策略：${strategy.label}），但$verifyNote；请用 device(action=\"ui\") 检查输入框，必要时回退 input_text。"
            }
        }
        var message = base
        if (!editorActionLabel.isNullOrBlank()) {
            if (editorActionError != null) {
                isError = true
                reason = reason ?: "editor_action_failed"
                message += " editor_action=$editorActionLabel 执行失败：$editorActionError。"
            } else {
                if (!isError && verified == true) message = message.removeSuffix("。") + "；已执行 editor_action=$editorActionLabel。"
                else message += " 已执行 editor_action=$editorActionLabel。"
            }
        }
        return ClipboardPasteOutcome(
            isError = isError,
            reason = reason,
            strategy = strategy,
            actionExecuted = true,
            verified = verified,
            message = message,
        )
    }
}
