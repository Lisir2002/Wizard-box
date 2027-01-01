package com.wizard.wmb.linux.adb

import java.io.File
import com.wizard.wmb.util.Base64Codec

/**
 * 屏幕访问权限档位。
 *
 * 仅查看档可以持续获取屏幕画面与 UI 树；可操作档在此基础上允许点击、滑动、按键与文字输入。
 * 权限生效范围分三档（本轮对话 / 对话页面 / 本工作区），模型不能从仅查看静默升级到可操作，
 * 必须重新向用户发起确认；所有授权仅存内存，应用重启后失效。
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

/** 屏幕授权生效范围：本轮对话（最小权限、默认）/ 对话页面 / 本工作区。 */
enum class ScreenGrantScope(
    val wire: String,
    val label: String,
    val summary: String,
) {
    TURN(
        "turn",
        "本轮对话",
        "仅当前这一轮回答有效；本轮结束自动撤销授权、停止采样、删除本轮采样图像并恢复输入法，下一轮需重新申请。",
    ),
    CONVERSATION(
        "conversation",
        "对话页面",
        "当前对话页内跨多轮有效；每轮结束仍暂停采样并清空本轮采样图像，下一轮提问自动恢复；离开对话页自动撤销。",
    ),
    WORKSPACE(
        "workspace",
        "本工作区",
        "当前工作区内跨对话页有效，同工作区其他对话可直接复用；切换工作区、断开连接、关闭设备控制、手动停止或重启应用后失效。",
    );

    val isDefault: Boolean get() = this == TURN

    companion object {
        fun fromWire(raw: String?): ScreenGrantScope =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: TURN
    }
}

/** 一轮结束时的授权处理：撤销（本轮授权）/ 保留但暂停（对话页面、工作区授权）。 */
enum class ScreenTurnEndAction { NONE, REVOKE, PAUSE }

/** 离开对话页时的授权处理：撤销属于该页的授权 / 保留工作区授权 / 不处理。 */
enum class ScreenConversationCloseAction { NONE, REVOKE, KEEP_WORKSPACE }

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
    /** 当前已生效的授权范围（无授权时为 null） */
    val currentScope: ScreenGrantScope? = null,
    /** 默认选中的生效范围：升级权限档时沿用当前范围，首次申请默认「本轮对话」 */
    val defaultScope: ScreenGrantScope = ScreenGrantScope.TURN,
    /** 发起请求所在轮次的令牌；只有轮次仍在进行且令牌匹配时授权才有效 */
    val turnToken: String = "",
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
    /** 当前生效的授权范围 */
    val scope: ScreenGrantScope = ScreenGrantScope.TURN,
    /** 授权所属的对话页（工作区授权跨页复用时仍保留原所有者） */
    val ownerConversationId: String? = null,
    /** 当前是否处于有效轮次内；持久范围在轮次间为 false */
    val turnActive: Boolean = false,
    /** 本轮结束后是否已暂停后台采样，等待下一轮恢复 */
    val samplingPaused: Boolean = false,
    /** 上一轮结束时是否已经清理本轮采样图像 */
    val turnCleared: Boolean = false,
    /** 最近一次轮次清理的时间戳 */
    val lastTurnClearedAtMs: Long = 0L,
)

/**
 * 会话内的屏幕授权记录（仅内存保存，应用重启即失效）。
 *
 * [conversationId] 是当前实际执行 ADB 的对话绑定（工作区授权被其他对话页复用时更新为该页对话）；
 * [ownerConversationId] 是发起授权的对话页，用于离开对话页时只撤销属于该页的授权；
 * [turnToken] 是当前有效轮次令牌，轮次结束时清空（持久范围）或随授权一起撤销（本轮范围）。
 */
data class ScreenGrant(
    val conversationId: String,
    val workspaceId: String,
    val mode: ScreenAccessMode,
    val streamMode: ScreenStreamMode,
    val grantedAtMs: Long,
    val scope: ScreenGrantScope = ScreenGrantScope.TURN,
    val ownerConversationId: String = conversationId,
    val turnToken: String = "",
)

/** 屏幕授权三档范围的纯判定策略，供管理器与单测共用。 */
object ScreenGrantPolicy {
    /** 升级权限档时沿用当前范围；首次申请默认「本轮对话」。 */
    fun defaultScopeFor(current: ScreenGrant?): ScreenGrantScope =
        current?.scope ?: ScreenGrantScope.TURN

    /** 用户确认弹窗里选定的范围；未显式传入时使用请求的默认范围。 */
    fun resolveScope(request: ScreenAccessRequest, selected: ScreenGrantScope?): ScreenGrantScope =
        selected ?: request.defaultScope

    /** 授权当前是否可用于指定对话/工作区/权限档，且轮次令牌仍然有效。 */
    fun canUse(
        grant: ScreenGrant?,
        conversationId: String,
        workspaceId: String,
        requiredMode: ScreenAccessMode,
        activeTurnToken: String?,
    ): Boolean {
        if (grant == null || grant.workspaceId != workspaceId) return false
        if (!grant.mode.allows(requiredMode)) return false
        if (grant.turnToken.isBlank() || activeTurnToken.isNullOrBlank() || grant.turnToken != activeTurnToken) return false
        return when (grant.scope) {
            ScreenGrantScope.TURN -> grant.ownerConversationId == conversationId && grant.conversationId == conversationId
            ScreenGrantScope.CONVERSATION -> grant.ownerConversationId == conversationId
            ScreenGrantScope.WORKSPACE -> true
        }
    }

    /** 新一轮开始时是否可自动恢复（仅对话页面/本工作区范围有效，且须属于同一工作区）。 */
    fun canResumeOnTurnBegin(grant: ScreenGrant?, workspaceId: String, conversationId: String): Boolean {
        if (grant == null || grant.workspaceId != workspaceId) return false
        return when (grant.scope) {
            ScreenGrantScope.TURN -> false
            ScreenGrantScope.CONVERSATION -> grant.ownerConversationId == conversationId
            ScreenGrantScope.WORKSPACE -> true
        }
    }

    /** 新一轮开始时应写入的授权副本：更新轮次令牌，工作区授权同时绑定当前实际对话。 */
    fun resumeGrantForTurn(
        grant: ScreenGrant?,
        workspaceId: String,
        conversationId: String,
        turnToken: String,
    ): ScreenGrant? {
        if (grant == null || turnToken.isBlank()) return null
        if (!canResumeOnTurnBegin(grant, workspaceId, conversationId)) return null
        return when (grant.scope) {
            ScreenGrantScope.TURN -> null
            ScreenGrantScope.CONVERSATION -> grant.copy(turnToken = turnToken)
            ScreenGrantScope.WORKSPACE -> grant.copy(conversationId = conversationId, turnToken = turnToken)
        }
    }

    /** 一轮结束时对当前授权应执行的动作。 */
    fun turnEndAction(grant: ScreenGrant?, workspaceId: String, conversationId: String): ScreenTurnEndAction {
        if (grant == null || grant.workspaceId != workspaceId) return ScreenTurnEndAction.NONE
        return when (grant.scope) {
            ScreenGrantScope.TURN ->
                if (grant.ownerConversationId == conversationId || grant.conversationId == conversationId) {
                    ScreenTurnEndAction.REVOKE
                } else {
                    ScreenTurnEndAction.NONE
                }
            ScreenGrantScope.CONVERSATION ->
                if (grant.ownerConversationId == conversationId && grant.conversationId == conversationId) {
                    ScreenTurnEndAction.PAUSE
                } else {
                    ScreenTurnEndAction.NONE
                }
            ScreenGrantScope.WORKSPACE ->
                if (grant.conversationId == conversationId) ScreenTurnEndAction.PAUSE else ScreenTurnEndAction.NONE
        }
    }

    /** 轮次结束动作是否需要清理本轮采样图像并暂停后台采样。 */
    fun turnEndRequiresCleanup(action: ScreenTurnEndAction): Boolean = action != ScreenTurnEndAction.NONE

    /** 离开对话页时对当前授权应执行的动作：仅撤销属于该对话页的「对话页面」授权，不误撤工作区授权。 */
    fun conversationCloseAction(
        grant: ScreenGrant?,
        workspaceId: String,
        conversationId: String,
    ): ScreenConversationCloseAction {
        if (grant == null || grant.workspaceId != workspaceId) return ScreenConversationCloseAction.NONE
        return when (grant.scope) {
            ScreenGrantScope.CONVERSATION ->
                if (grant.ownerConversationId == conversationId) {
                    ScreenConversationCloseAction.REVOKE
                } else {
                    ScreenConversationCloseAction.NONE
                }
            ScreenGrantScope.WORKSPACE -> ScreenConversationCloseAction.KEEP_WORKSPACE
            ScreenGrantScope.TURN -> ScreenConversationCloseAction.NONE
        }
    }
}

/** 屏幕采样临时 PNG 的清理规则：只删除工作区 `.wizard-cache/adb-screen/frame_*.png`，不触碰附件/生成图/历史记录。 */
object ScreenFrameFiles {
    const val RELATIVE_DIR = ".wizard-cache/adb-screen"
    const val FRAME_PREFIX = "frame_"
    const val FRAME_SUFFIX = ".png"

    fun isFrameFile(name: String): Boolean =
        name.startsWith(FRAME_PREFIX) && name.endsWith(FRAME_SUFFIX) && name.length > FRAME_PREFIX.length + FRAME_SUFFIX.length

    /** 扫描清理工作区内的屏幕采样临时 PNG，返回删除数量；即使异常/中断残留也会被清掉。 */
    fun cleanup(workspaceDir: File?): Int {
        if (workspaceDir == null) return 0
        return runCatching {
            val dir = File(workspaceDir, RELATIVE_DIR)
            if (!dir.isDirectory) return 0
            val targets = dir.listFiles()?.filter { it.isFile && isFrameFile(it.name) }.orEmpty()
            var deleted = 0
            targets.forEach { file ->
                if (runCatching { file.delete() }.getOrDefault(false)) deleted++
            }
            if (dir.listFiles()?.isEmpty() == true) runCatching { dir.delete() }
            deleted
        }.getOrDefault(0)
    }
}

/** 设备工具动作分类与参数纯策略。 */
object DeviceActionPolicy {
    val VIEW_ACTIONS = setOf("screen", "ui")
    val CONTROL_ACTIONS = setOf("tap", "swipe", "scroll", "long_press", "key", "input_text", "paste")
    val SESSION_ACTIONS = setOf("release")
    /** 只读查询类动作：无需屏幕授权，也不属于屏幕画面查看。 */
    val SIMPLE_ACTIONS = setOf("status", "info", "ime")
    /** 语义化滚动的四个方向（手指移动方向，描述页面内容的浏览方向）。 */
    val SCROLL_DIRECTIONS = listOf("up", "down", "left", "right")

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

    fun normalizeDirection(raw: String?): String? {
        val d = raw?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        return when (d) {
            "up", "向上", "上滑", "top" -> "up"
            "down", "向下", "下滑", "bottom" -> "down"
            "left", "向左", "左滑" -> "left"
            "right", "向右", "右滑" -> "right"
            else -> null
        }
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
        Base64Codec.encodeToString(text.toByteArray(Charsets.UTF_8))

    fun decodeBase64(raw: String): String? = runCatching {
        String(Base64Codec.decode(raw), Charsets.UTF_8)
    }.getOrNull()

    /**
     * 解析最终输入方式：
     * - auto：ASCII 且无需覆盖/编辑器动作时走 direct；其余走 ime；
     * - 若系统默认输入法仍是内置 Wizard 自动化输入法（上次进程遗留），自动改走 ime 路径，
     *   以便在提交后恢复系统原有输入法；
     * - replace=true 或带编辑器动作时走 ime（需要 InputConnection 清空/提交动作）；
     * - direct 明确要求时若文本不支持返回 null，由调用方给出改用 ime 的提示。
     */
    fun resolveMethod(
        requested: String?,
        text: String,
        replace: Boolean,
        editorAction: Int?,
        defaultIme: String? = null,
    ): String? {
        val r = requested?.trim()?.lowercase().orEmpty()
        if (r == "ime") return "ime"
        if (r == "direct") return if (replace || editorAction != null || !directSupported(text)) null else "direct"
        if (r.isNotEmpty() && r != "auto") return null
        if (replace || editorAction != null || !directSupported(text)) return "ime"
        if (AdbProtocol.isWizardImeComponent(defaultIme)) return "ime"
        return "direct"
    }
}

/** 触摸点安全区调整结果。 */
data class TouchAdjustment(val x: Int, val y: Int, val adjusted: Boolean, val note: String)

/** 一次滑动的起止坐标。 */
data class SwipeVector(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

/**
 * 触摸安全区策略。
 *
 * 系统全面屏手势会在屏幕左右边缘（返回）与底部（返回桌面/导航）拦截滑动手势；用户点击/滑动靠近边缘时
 * 很容易触发系统手势而不是目标应用。本策略计算安全触摸矩形：
 * - 左右各留 28dp，顶部状态栏留 28dp，底部手势导航区留 40dp；
 * - tap / long_press / swipe 的坐标统一定位到安全区内；
 * - 语义化 scroll（up/down/left/right）直接在安全区内生成固定滑动轨迹，不依赖模型估算像素。
 */
object ScreenGesturePolicy {
    const val EDGE_DP = 28
    const val TOP_DP = 28
    const val BOTTOM_DP = 40
    private const val DEFAULT_DENSITY_DPI = 420

    private fun px(dp: Int, densityDpi: Int): Int {
        val dpi = if (densityDpi > 0) densityDpi else DEFAULT_DENSITY_DPI
        return (dp * dpi / 160f).toInt().coerceAtLeast(8)
    }

    /** 安全触摸矩形（right/bottom 为开区间端点），尺寸无效时返回 null。 */
    fun safeBounds(width: Int, height: Int, densityDpi: Int): UiRect? {
        if (width <= 8 || height <= 8) return null
        val edge = px(EDGE_DP, densityDpi)
        val topInset = px(TOP_DP, densityDpi)
        val bottomInset = px(BOTTOM_DP, densityDpi)
        val left = edge.coerceAtMost((width - 1) / 4)
        val rightExclusive = (width - edge).coerceAtLeast(left + 2).coerceAtMost(width)
        val top = topInset.coerceAtMost((height - 1) / 4)
        val bottomExclusive = (height - bottomInset).coerceAtLeast(top + 2).coerceAtMost(height)
        return UiRect(left, top, rightExclusive, bottomExclusive)
    }

    /** 将触摸点收拢到安全区；原本已在安全区内时保持不变。 */
    fun clampPoint(x: Int, y: Int, width: Int, height: Int, densityDpi: Int): TouchAdjustment {
        if (width <= 0 || height <= 0) return TouchAdjustment(x, y, false, "")
        val sx = x.coerceIn(0, width - 1)
        val sy = y.coerceIn(0, height - 1)
        val safe = safeBounds(width, height, densityDpi)
            ?: return TouchAdjustment(sx, sy, sx != x || sy != y, if (sx != x || sy != y) "已收拢到屏幕范围 ($sx, $sy)" else "")
        val cx = sx.coerceIn(safe.left, safe.right - 1)
        val cy = sy.coerceIn(safe.top, safe.bottom - 1)
        if (cx == x && cy == y) return TouchAdjustment(x, y, false, "")
        return TouchAdjustment(cx, cy, true, "原坐标 ($x, $y) 靠近屏幕边缘系统手势区，已避让到安全坐标 ($cx, $cy)")
    }

    /** 语义化滚动轨迹：up/down/left/right 均限制在安全区内，方向为手指滑动方向。 */
    fun scrollVector(direction: String, width: Int, height: Int, densityDpi: Int): SwipeVector? {
        val dir = DeviceActionPolicy.normalizeDirection(direction) ?: return null
        val safe = safeBounds(width, height, densityDpi) ?: return null
        val maxX = (safe.right - 1).coerceAtLeast(safe.left + 1)
        val maxY = (safe.bottom - 1).coerceAtLeast(safe.top + 1)
        val cx = (safe.left + maxX) / 2
        val cy = (safe.top + maxY) / 2
        fun lerp(a: Int, b: Int, f: Float): Int = (a + (b - a) * f).toInt()
        return when (dir) {
            "up" -> SwipeVector(cx, lerp(safe.top, maxY, 0.78f), cx, lerp(safe.top, maxY, 0.20f))
            "down" -> SwipeVector(cx, lerp(safe.top, maxY, 0.20f), cx, lerp(safe.top, maxY, 0.78f))
            "left" -> SwipeVector(lerp(safe.left, maxX, 0.80f), cy, lerp(safe.left, maxX, 0.20f), cy)
            else -> SwipeVector(lerp(safe.left, maxX, 0.20f), cy, lerp(safe.left, maxX, 0.80f), cy)
        }
    }

    fun directionLabel(direction: String): String = when (DeviceActionPolicy.normalizeDirection(direction)) {
        "up" -> "手指向上滑（查看下方内容）"
        "down" -> "手指向下滑（查看上方内容）"
        "left" -> "手指向左滑（查看右侧内容）"
        "right" -> "手指向右滑（查看左侧内容）"
        else -> direction
    }
}
