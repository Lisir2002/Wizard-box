package com.wizard.wmb.linux.qemu

/**
 * QEMU 异常退出后的有限自动重启策略。
 *
 * 规则与设计文档一致：默认上限 3 次 / 10 分钟，指数退避（2s、4s、8s…，封顶 30s）。
 * 窗口使用滑动时间戳，虚拟机稳定运行超过窗口后历史崩溃自动过期。
 * 策略本身不启动任何进程，只决定“现在是否允许再重启、等待多久”，便于单测。
 */
class VmRestartPolicy(
    val maxRestarts: Int = DEFAULT_MAX_RESTARTS,
    val windowMs: Long = DEFAULT_WINDOW_MS,
    val baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
    val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
) {
    private val attempts = ArrayDeque<Long>()

    @Synchronized
    fun reset() {
        attempts.clear()
    }

    /** 记录一次即将执行的重启并返回本次退避延迟；超出窗口上限时返回 null（不再自动重启）。 */
    @Synchronized
    fun nextRestartDelayMs(nowMs: Long = System.currentTimeMillis()): Long? {
        prune(nowMs)
        if (attempts.size >= maxRestarts) return null
        attempts.addLast(nowMs)
        return delayForAttempt(attempts.size - 1, baseDelayMs, maxDelayMs)
    }

    @Synchronized
    fun attemptsInWindow(nowMs: Long = System.currentTimeMillis()): Int {
        prune(nowMs)
        return attempts.size
    }

    @Synchronized
    fun history(nowMs: Long = System.currentTimeMillis()): List<Long> {
        prune(nowMs)
        return attempts.toList()
    }

    private fun prune(nowMs: Long) {
        while (attempts.isNotEmpty() && nowMs - attempts.first() > windowMs) {
            attempts.removeFirst()
        }
    }

    companion object {
        const val DEFAULT_MAX_RESTARTS = 3
        const val DEFAULT_WINDOW_MS = 10 * 60_000L
        const val DEFAULT_BASE_DELAY_MS = 2_000L
        const val DEFAULT_MAX_DELAY_MS = 30_000L

        /** 第 [attemptIndex] 次重启（从 0 开始）的指数退避延迟。 */
        fun delayForAttempt(attemptIndex: Int, baseDelayMs: Long, maxDelayMs: Long): Long {
            var delay = baseDelayMs.coerceAtLeast(1L)
            repeat(attemptIndex.coerceAtLeast(0)) {
                delay = (delay * 2).coerceAtMost(maxDelayMs)
            }
            return delay.coerceAtMost(maxDelayMs)
        }
    }
}