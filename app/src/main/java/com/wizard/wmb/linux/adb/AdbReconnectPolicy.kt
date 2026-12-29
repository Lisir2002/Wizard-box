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

    /**
     * guest adb 连接中继端口失败说明宿主中继连不上 NSD 里的上游调试端口，
     * 通常是无线调试端口已变化而 NSD 缓存还是旧端点：应丢弃端点并重新发现。
     */
    fun isRelayUpstreamFailure(output: String): Boolean {
        if (AdbProtocol.connectAuthRejected(output)) return false
        val s = output.lowercase()
        return s.contains("failed to connect to 10.0.2.2:") ||
            s.contains("cannot connect to 10.0.2.2:") ||
            s.contains("unable to connect to 10.0.2.2:") ||
            s.contains("connection refused") ||
            s.contains("no route to host") ||
            s.contains("connection timed out") ||
            s.contains("timed out")
    }

    /** 连接前确认端点来自当前这一轮 NSD 发现会话，旧会话遗留端点必须重新发现后再用。 */
    fun isEndpointFresh(endpointPresent: Boolean, endpointEpoch: Long, currentEpoch: Long): Boolean =
        endpointPresent && endpointEpoch > 0L && endpointEpoch == currentEpoch
}