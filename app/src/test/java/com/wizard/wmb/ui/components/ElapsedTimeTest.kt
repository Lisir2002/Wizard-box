package com.wizard.wmb.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/** 统一计时 formatter / 刷新间隔 / 实时与冻结耗时的纯函数测试。 */
class ElapsedTimeTest {

    @Test
    fun `formatElapsed 边界档位表`() {
        val cases = listOf(
            0L to "0 ms",
            1L to "1 ms",
            428L to "428 ms",
            999L to "999 ms",
            1_000L to "1.0 s",
            1_234L to "1.2 s",
            59_999L to "1m 0s",
            60_000L to "1m 0s",
            135_000L to "2m 15s",
            3_599_000L to "59m 59s",
            3_600_000L to "1h 00m 00s",
            3_725_000L to "1h 02m 05s",
            // 负数钳制到 0
            -500L to "0 ms",
        )
        cases.forEach { (input, expected) ->
            assertEquals(expected, formatElapsed(input))
        }
    }

    @Test
    fun `elapsedRefreshIntervalMs 按档位返回间隔`() {
        assertEquals(50L, elapsedRefreshIntervalMs(0L))
        assertEquals(50L, elapsedRefreshIntervalMs(499L))
        assertEquals(50L, elapsedRefreshIntervalMs(999L))
        assertEquals(100L, elapsedRefreshIntervalMs(1_000L))
        assertEquals(100L, elapsedRefreshIntervalMs(59_999L))
        assertEquals(1_000L, elapsedRefreshIntervalMs(60_000L))
        assertEquals(1_000L, elapsedRefreshIntervalMs(3_600_000L))
    }

    @Test
    fun `liveElapsedMs 运行中按当前时钟冻结后取冻结值`() {
        // 运行中：now - startedAt
        assertEquals(3_000L, liveElapsedMs(startedAtMs = 1_000L, finishedDurationMs = 5_000L, now = 4_000L, active = true))
        // 完成后：即使 now 更晚，也返回冻结的 durationMs
        assertEquals(5_000L, liveElapsedMs(startedAtMs = 1_000L, finishedDurationMs = 5_000L, now = 9_000L, active = false))
        // 未记录开始时间：回退到冻结值
        assertEquals(5_000L, liveElapsedMs(startedAtMs = 0L, finishedDurationMs = 5_000L, now = 4_000L, active = true))
        // 时钟早于开始时间：钳到 0
        assertEquals(0L, liveElapsedMs(startedAtMs = 5_000L, finishedDurationMs = 5_000L, now = 1_000L, active = true))
        // 冻结值缺失按 0 处理
        assertEquals(0L, liveElapsedMs(startedAtMs = 1_000L, finishedDurationMs = 0L, now = 1_000L, active = false))
    }
}
