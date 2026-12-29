package com.wizard.wmb.linux.adb

/**
 * 屏幕访问权限档位。
 *
 * 仅查看档可以持续获取屏幕画面与 UI 树；可操作档在此基础上允许点击、滑动、按键与文字输入。
 * 权限只对当前对话有效，模型不能从仅查看静默升级到可操作，必须重新向用户发起确认。
 */
enum class ScreenAccessMode(val wire: String) {
    NONE("none"),
    VIEW("view"),
    CONTROL("control");

    fun allows(required: ScreenAccessMode): Boolean = when (required) {
        NONE -> true
        VIEW -> this == VIEW || this == CONTROL
        CONTROL -> this == CONTROL
    }

    companion object {
        fun fromWire(raw: String?): ScreenAccessMode =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: NONE
    }
}

/**
 * 画面流采样方式，由用户在授权确认卡中选择。
 *
 * - ON_DEMAND：只在模型看屏时实时抓帧，可一次取 2–4 帧短序列；
 * - CONTINUOUS：授权期间后台以低频（约 1 fps）持续抓帧并缓存最近几帧，模型随时取最新画面；
 * - HYBRID：后台低频采样，同时支持模型按需取实时短序列。
 */
enum class ScreenStreamMode(val wire: String, val label: String, val summary: String) {
    ON_DEMAND("on_demand", "按需取帧", "模型看屏时才抓帧，需要动效时可一次取 2–4 帧；最省电"),
    CONTINUOUS("continuous", "常驻低频", "约每秒采样一帧缓存，模型随时取最新画面；耗电更高"),
    HYBRID("hybrid", "混合采样", "后台低频缓存，同时支持模型按需取实时短序列");

    val usesBackgroundSampling: Boolean get() = this == CONTINUOUS || this == HYBRID
    val supportsOnDemandBurst: Boolean get() = this == ON_DEMAND || this == HYBRID

    companion object {
        fun fromWire(raw: String?): ScreenStreamMode =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: ON_DEMAND
    }
}

/** 模型触发、等待用户选择的屏幕授权请求。 */
data class ScreenAccessRequest(
    val id: Long,
    val conversationId: String,
    val action: String,
    /** 本次动作要求的最低权限档 */
    val requiredMode: ScreenAccessMode,
    /** 当前对话已经拥有的权限档（无授权时为 NONE） */
    val currentMode: ScreenAccessMode,
    /** 默认选中的画面流采样方式 */
    val defaultStreamMode: ScreenStreamMode,
) {
    /** 已有仅查看权限，本次是想升级到可操作 */
    val upgradeOnly: Boolean get() = currentMode == ScreenAccessMode.VIEW && requiredMode == ScreenAccessMode.CONTROL
    val title: String get() = if (requiredMode == ScreenAccessMode.CONTROL) "模型请求操作屏幕" else "模型请求查看屏幕"
}

/** 设备控制页 / 聊天横幅共享的当前屏幕会话状态（只有一条活动会话）。 */
data class AdbScreenState(
    val request: ScreenAccessRequest? = null,
    val activeConversationId: String? = null,
    val activeMode: ScreenAccessMode = ScreenAccessMode.NONE,
    val streamMode: ScreenStreamMode = ScreenStreamMode.ON_DEMAND,
    val lastFrameAtMs: Long = 0L,
    val frameCount: Int = 0,
    val lastError: String? = null,
    /** 当前是否临时切到了内置 Wizard 输入法 */
    val imeActive: Boolean = false,
)

/** 会话内的屏幕授权记录（仅内存保存，应用重启即失效）。 */
data class ScreenGrant(
    val conversationId: String,
    val workspaceId: String,
    val mode: ScreenAccessMode,
    val streamMode: ScreenStreamMode,
    val grantedAtMs: Long,
)

/** 设备工具动作分类与参数纯策略。 */
object DeviceActionPolicy {
    val VIEW_ACTIONS = setOf("screen", "ui")
    val CONTROL_ACTIONS = setOf("tap", "swipe", "long_press", "key", "input_text")
    val SESSION_ACTIONS = setOf("release")
    val SIMPLE_ACTIONS = setOf("status", "info")

    fun normalize(raw: String?): String = raw?.trim()?.lowercase().orEmpty().ifEmpty { "status" }

    fun requiredAccess(action: String): ScreenAccessMode = when (action) {
        in VIEW_ACTIONS -> ScreenAccessMode.VIEW
        in CONTROL_ACTIONS -> ScreenAccessMode.CONTROL
        else -> ScreenAccessMode.NONE
    }

    fun isKnown(action: String): Boolean =
        action in SIMPLE_ACTIONS || action in VIEW_ACTIONS || action in CONTROL_ACTIONS || action in SESSION_ACTIONS

    /** 按键名 → Android KeyEvent keycode；只开放常用导航与编辑键，不开放电源键避免误锁屏。 */
    val KEY_CODES: Map<String, Int> = mapOf(
        "back" to 4,
        "home" to 3,
        "recents" to 187,
        "enter" to 66,
        "delete" to 67,
        "forward_delete" to 112,
        "tab" to 61,
        "space" to 62,
        "escape" to 111,
        "search" to 84,
        "menu" to 82,
        "volume_up" to 24,
        "volume_down" to 25,
        "mute" to 164,
        "dpad_up" to 19,
        "dpad_down" to 20,
        "dpad_left" to 21,
        "dpad_right" to 22,
        "move_home" to 122,
        "move_end" to 123,
    )

    /** 输入法编辑器动作 → InputConnection.performEditorAction 常量。 */
    val IME_EDITOR_ACTIONS: Map<String, Int> = mapOf(
        "go" to 2,
        "search" to 3,
        "send" to 4,
        "next" to 5,
        "done" to 6,
        "previous" to 7,
    )

    fun parseKey(raw: String?): Int? {
        val key = raw?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return null
        KEY_CODES[key]?.let { return it }
        if (key.startsWith("keycode_")) return KEY_CODES[key.removePrefix("keycode_")]
        return null
    }

    fun parseEditorAction(raw: String?): Int? {
        val key = raw?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return null
        return IME_EDITOR_ACTIONS[key] ?: key.toIntOrNull()?.takeIf { it in 0..20 }
    }

    fun parseResolution(raw: String?): Pair<Int, Int>? {
        val m = Regex("""(\d{3,5})\s*[x×]\s*(\d{3,5})""").find(raw.orEmpty()) ?: return null
        val w = m.groupValues[1].toIntOrNull() ?: return null
        val h = m.groupValues[2].toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w to h else null
    }
}

/** 直接文本输入（不切换输入法）的纯规则。 */
object ScreenTextInput {
    const val MAX_TEXT_CHARS = 2000
    const val MAX_DIRECT_CHARS = 1000

    /**
     * 直接通过 `adb shell input text` 输入只支持可打印 ASCII；空白用 `%s` 表示。
     * 文本自身包含 `%s` 会被系统替换成空格，因此直接判为不支持，改用输入法方式。
     */
    fun directSupported(text: String): Boolean =
        text.isNotEmpty() && text.length <= MAX_DIRECT_CHARS &&
            text.all { it.code in 0x20..0x7E } && !text.contains("%s") && !text.contains('\n')

    fun directArg(text: String): String = text.replace(" ", "%s")

    fun base64(text: String): String =
        java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    fun decodeBase64(raw: String): String? = runCatching {
        String(java.util.Base64.getDecoder().decode(raw), Charsets.UTF_8)
    }.getOrNull()

    /**
     * 解析最终输入方式：
     * - auto：ASCII 走 direct，其余走 ime；
     * - replace=true 或带编辑器动作时走 ime（需要 InputConnection 清空/提交动作）；
     * - direct 明确要求时若文本不支持返回 null，由调用方给出改用 ime 的提示。
     */
    fun resolveMethod(requested: String?, text: String, replace: Boolean, editorAction: Int?): String? {
        val r = requested?.trim()?.lowercase().orEmpty()
        if (r == "ime") return "ime"
        if (r == "direct") return if (replace || editorAction != null || !directSupported(text)) null else "direct"
        if (r.isNotEmpty() && r != "auto") return null
        return if (replace || editorAction != null || !directSupported(text)) "ime" else "direct"
    }
}