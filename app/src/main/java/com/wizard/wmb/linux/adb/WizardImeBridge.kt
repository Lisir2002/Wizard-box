package com.wizard.wmb.linux.adb

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * 宿主进程内的输入法桥：把一次“可操作屏幕”会话中的文本输入安全地交给 [WizardInputMethodService]。
 *
 * 只有当前持有随机 token 的会话才能通过导出广播触发输入；token 由 [issueToken] 生成、
 * 在恢复输入法时清除，进程重启后自然失效。所有状态仅保存在内存中。
 */
object WizardImeBridge {
    private val random = SecureRandom()
    private val requestSeq = AtomicLong(0)

    @Volatile
    private var activeToken: String? = null

    @Volatile
    private var service: WizardInputMethodService? = null

    @Volatile
    private var lastMessage: String = ""

    /** 输入法服务是否已收到系统分发的输入连接（onStartInput）；用于切换后等待连接就绪。 */
    @Volatile
    private var editorConnected: Boolean = false

    fun issueToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        val token = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        activeToken = token
        lastMessage = ""
        return token
    }

    fun clearToken() {
        activeToken = null
        lastMessage = ""
    }

    fun hasActiveToken(): Boolean = activeToken != null

    fun authorize(candidate: String?): Boolean {
        val expected = activeToken ?: return false
        return candidate != null && candidate.length == expected.length && constantTimeEquals(expected, candidate)
    }

    fun attach(service: WizardInputMethodService) {
        this.service = service
        editorConnected = false
    }

    fun detach(service: WizardInputMethodService) {
        if (this.service === service) {
            this.service = null
            editorConnected = false
        }
    }

    fun currentService(): WizardInputMethodService? = service

    fun isServiceAttached(): Boolean = service != null

    fun markEditorConnected(connected: Boolean) {
        editorConnected = connected
    }

    /** 服务已绑定且系统已向它分发输入连接（目标输入框聚焦成功）。 */
    fun isEditorConnected(): Boolean = service != null && editorConnected

    fun nextRequestId(): Long = requestSeq.incrementAndGet()

    fun markResult(ok: Boolean, message: String) {
        lastMessage = if (ok) "ok" else message
    }

    fun lastResultMessage(): String = lastMessage

    private fun constantTimeEquals(a: String, b: String): Boolean {
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}