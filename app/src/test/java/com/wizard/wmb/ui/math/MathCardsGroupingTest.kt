package com.wizard.wmb.ui.math

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathCardsGroupingTest {
    @Test
    fun `所有文本型数学卡片默认合并，图形卡片保持独立`() {
        // 采用排除清单而不是白名单：新增文本类产物（计算结果、数据表、未来的新 kind）自动纳入合并。
        listOf("value", "steps", "verify", "table", "future_text_kind", "").forEach { kind ->
            assertTrue("$kind should be groupable", isGroupableMathKind(kind))
        }
        // 图形类产物每张都是独立视图，继续单独展示，避免误合并不同图象。
        listOf("plot", "geometry2d", "solid", "chart").forEach { kind ->
            assertFalse("$kind should stay standalone", isGroupableMathKind(kind))
        }
    }
}
