package com.wizard.wmb.core.model

/** 对话悬浮小窗展示的运行阶段。 */
enum class LiveChatPhase(val label: String) {
    Idle("待命"),
    Thinking("思考中"),
    Streaming("输出中"),
    Tool("执行中"),
    WaitingUser("等待回复"),
    Done("已完成"),
    Error("出错"),
}

/** 小窗里一条摘要的来源类型。 */
enum class LiveItemKind { User, Assistant, Thinking, Tool }

/** 小窗里的一条只读对话摘要。 */
data class ChatLiveItem(
    val role: ChatRole,
    val text: String,
    val kind: LiveItemKind,
    val streaming: Boolean = false,
)

/**
 * 进程级实时对话摘要：由 ChatViewModel 从聊天状态流推导出来，
 * 不依赖 Activity/Compose 是否可见，悬浮小窗只订阅这一份轻量数据。
 */
data class ChatLiveSnapshot(
    val conversationId: String? = null,
    val title: String = "",
    val generating: Boolean = false,
    val phase: LiveChatPhase = LiveChatPhase.Idle,
    val runStatus: RunStatus? = null,
    val items: List<ChatLiveItem> = emptyList(),
    val toolSummary: String? = null,
    val elapsedMs: Long = 0L,
    val error: String? = null,
    val updatedAtMs: Long = 0L,
)