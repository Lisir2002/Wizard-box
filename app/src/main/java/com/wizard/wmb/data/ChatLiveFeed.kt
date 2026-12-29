package com.wizard.wmb.data

import com.wizard.wmb.core.model.ChatLiveSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 进程级实时对话摘要容器：ChatViewModel 写入，悬浮窗服务订阅。 */
class ChatLiveFeed {
    private val _snapshot = MutableStateFlow(ChatLiveSnapshot())
    val snapshot: StateFlow<ChatLiveSnapshot> = _snapshot.asStateFlow()

    fun publish(next: ChatLiveSnapshot) {
        _snapshot.value = next
    }

    fun clear(conversationId: String? = null) {
        if (conversationId == null || _snapshot.value.conversationId == conversationId) {
            _snapshot.value = ChatLiveSnapshot()
        }
    }
}