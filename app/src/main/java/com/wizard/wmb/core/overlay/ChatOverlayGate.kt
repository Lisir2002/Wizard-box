package com.wizard.wmb.core.overlay

/**
 * 悬浮小窗与 ADB 采屏/触控之间的隔离协议。
 *
 * AdbDeviceManager 只依赖本接口，不直接感知 WindowManager / Service：
 * - 采屏或 dump UI 树期间临时隐藏小窗，完成一帧窗口合成后再执行命令；
 * - 执行点击/滑动/输入期间临时让小窗不可触摸，命令结束后恢复；
 * - 小窗未显示时全部走直通实现，不增加任何开销。
 */
interface ChatOverlayGate {
    /** 当前小窗是否真的显示在屏幕上（用于暂停后台常驻采样）。 */
    val isVisible: Boolean

    suspend fun <T> withCaptureHidden(block: suspend () -> T): T = block()

    suspend fun <T> withTouchPassThrough(block: suspend () -> T): T = block()
}

object NoOpChatOverlayGate : ChatOverlayGate {
    override val isVisible: Boolean = false
}