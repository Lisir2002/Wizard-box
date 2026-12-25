package com.wizard.wmb.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LatexSupportTest {

    @Test
    fun 裸露LaTeX命令自动包成行内公式() {
        val source = "先算 \\frac{\\ln x}{(1+x^2)^2} \\sim \\ln x，再算 \\int_0^1 \\ln x\\,dx 收敛。"
        val wrapped = LatexSupport.wrapBareLatex(source)
        assertEquals(
            "先算 \$\\frac{\\ln x}{(1+x^2)^2} \\sim \\ln x\$，再算 \$\\int_0^1 \\ln x\\,dx\$ 收敛。",
            wrapped,
        )
        val blocks = MarkdownParser.parse(wrapped)
        val paragraph = blocks.single() as MarkdownBlock.Paragraph
        val formulas = MarkdownParser.parseInline(paragraph.text).filterIsInstance<MarkdownInline.Formula>()
        assertEquals(2, formulas.size)
        assertEquals("\\frac{\\ln x}{(1+x^2)^2} \\sim \\ln x", formulas[0].latex)
        assertEquals("\\int_0^1 \\ln x\\,dx", formulas[1].latex)
    }

    @Test
    fun 已有限定符与代码保持原样() {
        val source = "已有 \$x^2\$、\\(y+1\\)、\$\$\\frac{a}{b}\$\$ 与 `\\frac{c}{d}` 不变"
        assertEquals(source, LatexSupport.wrapBareLatex(source))

        val fenced = "```tex\n\\frac{a}{b}\n```\n文字"
        assertEquals(fenced, LatexSupport.wrapBareLatex(fenced))
    }

    @Test
    fun 裸露幂次与中文紧邻也能识别且不吞散文() {
        assertEquals("所以\$x^2 + 1 > 0\$，得证。", LatexSupport.wrapBareLatex("所以x^2 + 1 > 0，得证。"))
        assertEquals("\$\\frac{1}{2}\$ and then stop", LatexSupport.wrapBareLatex("\\frac{1}{2} and then stop"))
        assertEquals(
            "结果为 \$\\text{收敛} + 1\$。",
            LatexSupport.wrapBareLatex("结果为 \\text{收敛} + 1。"),
        )
    }

    @Test
    fun 行内环境与流式未闭合保持原样() {
        val aligned = "\\begin{aligned}a&=1\\\\b&=2\\end{aligned}"
        assertEquals("\$$aligned\$", LatexSupport.wrapBareLatex(aligned))
        val partial = "正在算 \\frac{a}{"
        assertEquals(partial, LatexSupport.wrapBareLatex(partial))
        assertTrue(LatexSupport.wrapBareLatex("普通文本 C:\\\\Users\\\\name").contains("Users"))
    }
    @Test
    fun 证明末尾QED黑块结束符会被移除() {
        val wrapped = LatexSupport.wrapBareLatex("即 L = -L，故 L = 0。 \\blacksquare")
        assertEquals("即 L = -L，故 L = 0。", LatexSupport.stripProofEndMarkers(wrapped).trimEnd())
        assertEquals(
            "故 \$L=0\$。",
            LatexSupport.stripProofEndMarkers(LatexSupport.wrapBareLatex("故 \$L=0\$。 \$\\blacksquare\$")).trimEnd(),
        )
        assertEquals(
            "\$L=0\$",
            LatexSupport.stripProofEndMarkers("\$L=0 \\quad \\blacksquare\$"),
        )
        assertEquals(
            "完成。",
            LatexSupport.stripProofEndMarkers(LatexSupport.wrapBareLatex("完成。 \\qed")),
        )
    }

    @Test
    fun 裸多行环境包成块级公式() {
        val source = "所以：\n\\begin{aligned}\na &= 1 \\\\\nb &= 2\n\\end{aligned}\n得证。"
        val wrapped = LatexSupport.wrapBareLatex(source)
        assertEquals(
            "所以：\n\$\$\n\\begin{aligned}\na &= 1 \\\\\nb &= 2\n\\end{aligned}\n\$\$\n得证。",
            wrapped,
        )
        val blocks = MarkdownParser.parse(wrapped)
        assertTrue(blocks.any { it is MarkdownBlock.Formula && it.latex.contains("aligned") })
    }

}
