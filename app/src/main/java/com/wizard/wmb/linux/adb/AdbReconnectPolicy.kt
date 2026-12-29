package com.wizard.wmb.linux.adb

/** 无线调试自动重连的条件判断（独立成纯函数便于单测，避免页面/后台多个入口各写一套判断）。 */
object AdbReconnectPolicy {
    fun shouldAutoReconnect(
        enabled: Boolean,
        paired: Boolean,
        connected: Boolean,
        manualDisconnected: Boolean,
        environmentMissing: Boolean,
    ): Boolean = enabled && paired && !connected && !manualDisconnected && !environmentMissing

    fun shouldKeepDiscovery(
        pageActive: Boolean,
        enabled: Boolean,
        paired: Boolean,
        connected: Boolean,
        manualDisconnected: Boolean,
        environmentMissing: Boolean,
    ): Boolean = enabled && (pageActive || shouldAutoReconnect(enabled, paired, connected, manualDisconnected, environmentMissing))

    /** 自动重连失败后的下一次等待时长：指数退避并封顶，避免异常场景高频敲 adb。 */
    fun nextBackoffMs(currentMs: Long): Long {
        val base = currentMs.coerceAtLeast(1_000L)
        return (base * 2).coerceAtMost(8_000L)
    }

    /** 手机侧已拒绝本机密钥时继续重试没有意义，需要用户重新配对一次。 */
    fun isPermanentAuthFailure(output: String): Boolean = AdbProtocol.connectAuthRejected(output)
}