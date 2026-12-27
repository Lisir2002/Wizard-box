package com.wizard.wmb.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatexSupportRichMathTest {

    private fun inlineFormulas(markdown: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < markdown.length) {
            if (markdown[i] == '$') {
                val close = markdown.indexOf('$', i + 1)
                check(close > i) { "未闭合的 $：$markdown" }
                out += markdown.substring(i + 1, close)
                i = close + 1
            } else {
                i++
            }
        }
        return out
    }

    @Test
    fun 截图同款超长差值公式被安全包进多个短行内公式块() {
        val raw = "差：-\\left(\\left(\\left(p + q\\right) \\cdot \\left(p + t\\right) \\cdot \\left(q + t\\right) - p \\cdot q \\cdot t\\right) \\cdot \\left(p + q + t\\right)\\right) + \\left(p + q\\right)^{2} \\cdot p \\cdot q + \\left(p + t\\right)^{2} \\cdot p \\cdot t + \\left(q + t\\right)^{2} \\cdot q \\cdot t"
        val wrapped = LatexSupport.wrapRichMath(raw, maxChunkChars = 56)
        val formulas = inlineFormulas(wrapped)

        assertTrue("前缀中文说明保留", wrapped.startsWith("差："))
        assertTrue("长公式应拆成多块，实际块数 ${formulas.size}", formulas.size >= 3)
        formulas.forEach { f ->
            assertTrue("单块不宜过长：$f（${f.length}）", f.length <= 62)
            assertFalse("拆分后不再保留 \\left，避免半对括号：$f", f.contains("\\left") || f.contains("\\right"))
            assertEquals("花括号必须配平：$f", f.count { it == '{' }, f.count { it == '}' })
        }
        // 所有 LaTeX 反斜杠命令都必须落在 $...$ 内部，不能残留未包裹源码在正文里
        val outside = wrapped.replace(Regex("""\$[^$]+\$"""), "")
        assertFalse("公式外残留反斜杠：$outside", outside.contains("\\"))
    }

    @Test
    fun 分式分子分母不会被切到公式外() {
        val raw = "\\frac{a + b + c + d + e}{x + y + z} + \\frac{p + q + r}{s + t + u} + \\frac{1 + 2 + 3}{4 + 5 + 6} + \\frac{m + n}{o + p}"
        val chunks = LatexSupport.splitLongMathLatex(raw, maxChunkChars = 28)
        assertTrue(chunks.size >= 2)
        chunks.forEach { c ->
            assertEquals(c.count { it == '{' }, c.count { it == '}' })
            assertTrue("分式结构完整：$c", !c.contains("\\frac{") || c.contains("}"))
        }
    }

    @Test
    fun 前导负号并入公式且短公式与普通文本不改动语义() {
        assertEquals("差：$-x^2 + 1$", LatexSupport.wrapRichMath("差：-x^2 + 1"))
        assertEquals("无公式文本", LatexSupport.wrapRichMath("无公式文本"))
    }
}
