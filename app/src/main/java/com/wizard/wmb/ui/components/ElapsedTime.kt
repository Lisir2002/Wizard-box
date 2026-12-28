package com.wizard.wmb.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import com.wizard.wmb.ui.theme.WizardType
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 统一的耗时格式化与实时跳字工具。
 *
 * 格式档位（负数与 0 钳制到 `0 ms`）：
 * - 小于 1 秒：整数毫秒，如 `428 ms`
 * - 1 秒 ≤ t < 60 秒：一位小数秒，如 `12.3 s`
 * - 1 分 ≤ t < 60 分：`2m 15s`（秒不补零）
 * - 不小于 1 小时：`1h 02m 15s`（分、秒补零到两位，小时不补零）
 *
 * 纯函数部分不持有 Android / 协程依赖，可在纯 JVM 单元测试里直接验证。
 */

/** 把毫秒耗时格式化成统一档位文案；负数按 0 处理。 */
fun formatElapsed(ms: Long): String {
    val total = ms.coerceAtLeast(0L)
    if (total < 1_000L) return total.toString() + " ms"
    if (total < 60_000L) {
        // 一位小数：先按 0.1 秒取整，避免直接 double 格式化出现 59.999 之类的尾巴
        val tenths = (total / 100.0).roundToInt()
        val secs = tenths / 10.0
        if (secs >= 60.0) return "1m 0s"
        return String.format(Locale.US, "%.1f", secs) + " s"
    }
    if (total < 3_600_000L) {
        val minutes = total / 60_000L
        val seconds = (total % 60_000L) / 1_000L
        return "${minutes}m ${seconds}s"
    }
    val hours = total / 3_600_000L
    val minutes = (total % 3_600_000L) / 60_000L
    val seconds = (total % 60_000L) / 1_000L
    return "${hours}h " +
        "${minutes.toString().padStart(2, '0')}m " +
        "${seconds.toString().padStart(2, '0')}s"
}

/**
 * 按当前已耗时给出下一次跳字前的刷新间隔：
 * - 小于 1 秒：50 ms
 * - 小于 60 秒：100 ms
 * - 其余：1000 ms
 */
fun elapsedRefreshIntervalMs(ms: Long): Long = when {
    ms < 1_000L -> 50L
    ms < 60_000L -> 100L
    else -> 1_000L
}

/**
 * 计算某个计时项当前应展示的毫秒数。
 *
 * [active] 为真且记录了开始时间时，按 [now] 实时计算；否则返回已经冻结的 [finishedDurationMs]，
 * 保证结束后数字不再跳动。[startedAtMs] 缺失（旧记录 / 未记录）时直接用冻结值。
 */
fun liveElapsedMs(startedAtMs: Long, finishedDurationMs: Long, now: Long, active: Boolean): Long {
    if (!active || startedAtMs <= 0L) return finishedDurationMs.coerceAtLeast(0L)
    return (now - startedAtMs).coerceAtLeast(0L)
}

/**
 * 实时跳字的耗时文本。
 *
 * 时钟 state 只保存在本组件内部：运行中按档位间隔自行 delay 并刷新自身文本，
 * 不触发父级重组；完成后使用冻结的 [finishedDurationMs]，不再刷新。
 * 数字使用等宽特性（tnum），避免跳字时宽度抖动。
 *
 * @param startedAtMs 开始时间戳（System.currentTimeMillis 基准）；0 表示未记录
 * @param finishedDurationMs 完成后冻结的耗时（毫秒）
 * @param active 是否仍在运行；false 时只显示冻结值
 */
@Composable
fun LiveElapsedText(
    startedAtMs: Long,
    finishedDurationMs: Long,
    active: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle? = null,
    color: Color = Color.Unspecified,
    maxLines: Int = 1,
    prefix: String = "",
) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active, startedAtMs) {
        if (!active || startedAtMs <= 0L) return@LaunchedEffect
        while (true) {
            delay(elapsedRefreshIntervalMs(liveElapsedMs(startedAtMs, finishedDurationMs, now, true)))
            now = System.currentTimeMillis()
        }
    }
    val elapsed = liveElapsedMs(startedAtMs, finishedDurationMs, now, active)
    val base = style ?: WizardType.caption
    Text(
        text = prefix + formatElapsed(elapsed),
        modifier = modifier,
        style = base.copy(fontFeatureSettings = "tnum"),
        color = color,
        maxLines = maxLines,
    )
}
