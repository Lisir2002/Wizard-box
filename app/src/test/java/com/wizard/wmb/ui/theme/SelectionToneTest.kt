package com.wizard.wmb.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionToneTest {

    private fun composite(foreground: Color, background: Color): Color {
        val a = foreground.alpha
        return Color(
            red = foreground.red * a + background.red * (1 - a),
            green = foreground.green * a + background.green * (1 - a),
            blue = foreground.blue * a + background.blue * (1 - a),
        )
    }

    private fun contrast(a: Color, b: Color): Float {
        val l1 = a.luminance()
        val l2 = b.luminance()
        val hi = maxOf(l1, l2)
        val lo = minOf(l1, l2)
        return (hi + 0.05f) / (lo + 0.05f)
    }

    @Test
    fun 所有主题的选中态都清晰可见且不遮住文字() {
        val failures = mutableListOf<String>()
        ThemePalette.entries.forEach { palette ->
            listOf(true, false).forEach { dark ->
                val tokens = palette.tokens(dark)
                val surface = tokens.bgSurface
                val selected = composite(tokens.selection.highlight, surface)
                val highlightContrast = contrast(selected, surface)
                val textContrast = contrast(tokens.textPrimary, selected)
                val handleContrast = contrast(tokens.selection.handle, surface)
                val tag = "${palette.name}/${if (dark) "dark" else "light"}"
                if (highlightContrast < 1.22f) failures += "$tag 高亮对比不足 $highlightContrast"
                if (textContrast < 4.5f) failures += "$tag 选中文字对比不足 $textContrast"
                if (handleContrast < 2.5f) failures += "$tag 手柄对比不足 $handleContrast"
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
