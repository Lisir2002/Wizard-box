package com.wizard.wmb.core.overlay

/**
 * AdbDeviceManager 调用悬浮小窗隔离 gate 的唯一入口。
 *
 * 把调用点收口到这里，便于用伪 gate 做 JVM 测试，也避免各处直接读 gate 造成语义分散：
 * - 采屏/UI dump 前隐藏小窗并等窗口合成；
 * - 触控/输入命令期间让小窗穿透点击；
 * - 后台常驻采样在小窗可见时暂停抓帧。
 */
object ChatOverlayIsolation {
    fun shouldPauseBackgroundSampling(gate: ChatOverlayGate): Boolean = gate.isVisible

    suspend fun <T> withCaptureHidden(gate: ChatOverlayGate, block: suspend () -> T): T =
        gate.withCaptureHidden(block)

    suspend fun <T> withTouchPassThrough(gate: ChatOverlayGate, block: suspend () -> T): T =
        gate.withTouchPassThrough(block)
}
