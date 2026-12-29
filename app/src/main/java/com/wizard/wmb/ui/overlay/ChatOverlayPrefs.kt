package com.wizard.wmb.ui.overlay

import android.content.Context

/** 悬浮小窗位置与折叠状态的本地持久化。 */
internal class ChatOverlayPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var collapsed: Boolean
        get() = prefs.getBoolean(KEY_COLLAPSED, false)
        set(value) = prefs.edit().putBoolean(KEY_COLLAPSED, value).apply()

    var edge: ChatOverlayPolicy.SnapEdge
        get() = runCatching {
            ChatOverlayPolicy.SnapEdge.valueOf(prefs.getString(KEY_EDGE, ChatOverlayPolicy.SnapEdge.End.name).orEmpty())
        }.getOrDefault(ChatOverlayPolicy.SnapEdge.End)
        set(value) = prefs.edit().putString(KEY_EDGE, value.name).apply()

    /** 纵向位置比例：0 为顶部安全区，1 为底部安全区，跨分辨率/横竖屏都保持相对位置。 */
    var yRatio: Float
        get() = prefs.getFloat(KEY_Y_RATIO, 0f).coerceIn(0f, 1f)
        set(value) = prefs.edit().putFloat(KEY_Y_RATIO, value.coerceIn(0f, 1f)).apply()

    companion object {
        private const val NAME = "wmb_chat_overlay"
        private const val KEY_COLLAPSED = "collapsed"
        private const val KEY_EDGE = "edge"
        private const val KEY_Y_RATIO = "y_ratio"
    }
}
