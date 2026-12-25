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
        assertEquals("即 \$L = -L\$，故 \$L = 0\$。", LatexSupport.stripProofEndMarkers(wrapped).trimEnd())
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

    @Test
    fun 被换行拆开的裸公式合并为同一个行内公式() {
        val source = "Classic: \\int_0^\\infty\n e^{-x^2}\\cos(ax)dx = \\frac{\\sqrt\\pi}{2}e^{-a^2/4}, via parameter"
        val wrapped = LatexSupport.wrapBareLatex(source)
        assertEquals(
            "Classic: \$\\int_0^\\infty e^{-x^2}\\cos(ax)dx = \\frac{\\sqrt\\pi}{2}e^{-a^2/4}\$, via parameter",
            wrapped,
        )
        val formula = MarkdownParser.parseInline(wrapped).filterIsInstance<MarkdownInline.Formula>().single()
        assertTrue(formula.latex.contains("\\int_0^\\infty"))
        assertTrue(formula.latex.contains("\\frac{\\sqrt\\pi}{2}"))

        val second = LatexSupport.wrapBareLatex("I = \\int_0^\\infty\n e^{-x^2}\\cos(2bx)dx type (Gaussian).")
        val formulas = MarkdownParser.parseInline(second).filterIsInstance<MarkdownInline.Formula>()
        assertEquals(1, formulas.size)
        assertTrue(formulas.single().latex.endsWith("dx"))

        val separate = LatexSupport.wrapBareLatex("\\Delta = 25 - 24 = 1 > 0\nx^2 + 1 > 0")
        assertEquals(2, MarkdownParser.parseInline(separate).filterIsInstance<MarkdownInline.Formula>().size)
    }

    @Test
    fun `跨行裸公式支持行尾空格与续行运算符`() {
        val trailingSpace = LatexSupport.wrapBareLatex("Classic: \\int_0^\\infty  \n e^{-x^2}\\cos(ax)dx = 1")
        assertEquals(
            "Classic: \$\\int_0^\\infty e^{-x^2}\\cos(ax)dx = 1\$",
            trailingSpace,
        )

        val operatorNextLine = LatexSupport.wrapBareLatex("计算 \\frac{1}{2}\n= 0.5，结束")
        assertEquals("计算 \$\\frac{1}{2} = 0.5\$，结束", operatorNextLine)

        val functionNextLine = LatexSupport.wrapBareLatex("\\cos\n(ax) + 1")
        assertEquals("\$\\cos (ax) + 1\$", functionNextLine)
    }

    @Test
    fun `两行独立裸公式不会误合并`() {
        val wrapped = LatexSupport.wrapBareLatex("x^2 + 1\n\\sqrt{2}")
        assertEquals("\$x^2 + 1\$\n\$\\sqrt{2}\$", wrapped)
    }

    @Test
    fun `大算子上下标空格被清理且问号不吞进公式`() {
        val source = "I = \\int _0^\\infty (ln(1+x^2))/(x^2(1+x^2)) dx?Or something like \\int _0^1 x^a ... Let me pick"
        val wrapped = LatexSupport.wrapBareLatex(source)
        assertEquals(
            "\$I = \\int _0^\\infty (ln(1+x^2))/(x^2(1+x^2)) dx\$?Or something like \$\\int _0^1 x^a\$ ... Let me pick",
            wrapped,
        )
        val formulas = MarkdownParser.parseInline(wrapped).filterIsInstance<MarkdownInline.Formula>()
        assertEquals(2, formulas.size)
        assertEquals("I = \\int_0^\\infty (\\ln(1+x^2))/(x^2(1+x^2)) dx", LatexSupport.normalize(formulas[0].latex))
        assertEquals("\\int_0^1 x^a", LatexSupport.normalize(formulas[1].latex))

        assertEquals(
            "\\int_0^{\\pi/2} \\ln(\\sec^2\\theta) d\\theta",
            LatexSupport.normalize("\\int _0^{\\pi/2} \\ln(\\sec^2\\theta) d\\theta"),
        )
        assertEquals("\\sum_{k=0}^{n} a_k", LatexSupport.normalize("\\sum _{k=0} ^{n} a_k"))
        assertEquals("\\lim_{n \\to \\infty} a_n", LatexSupport.normalize("\\lim _{n \\to \\infty} a_n"))
    }

    @Test
    fun `无斜杠的极限上下标也能识别并规范成命令`() {
        val source = "Problem: 求极限 L = lim_{n→∞} ( (n!)^{1/n}/n ) ... that's easy-ish."
        val wrapped = LatexSupport.wrapBareLatex(source)
        val formula = MarkdownParser.parseInline(wrapped).filterIsInstance<MarkdownInline.Formula>().single()
        assertTrue(formula.latex.startsWith("L = lim_{n\\to \\infty}"))
        assertTrue(formula.latex.endsWith("(n!)^{1/n}/n)"))
        assertEquals(
            "L = \\lim_{n\\to \\infty} ( (n!)^{1/n}/n)",
            LatexSupport.normalize(formula.latex),
        )
        assertEquals("\\lim_{n\\to \\infty} a_n", LatexSupport.normalize("\\lim_{n→∞} a_n"))
    }

    @Test
    fun `Unicode积分与伪LaTeX上下标整段包成一个公式`() {
        val source = "Something like: ∫_0^∞ ln(1+x^2)/(x^2(1+x^2))dx?Or something like ∫_0^1 x^a ... Let me pick"
        val wrapped = LatexSupport.wrapBareLatex(source)
        val formulas = MarkdownParser.parseInline(wrapped).filterIsInstance<MarkdownInline.Formula>()
        assertEquals(2, formulas.size)
        assertTrue(formulas.none { it.latex.contains("?") || it.latex.contains("Or") })
        val first = LatexSupport.normalize(formulas[0].latex)
        assertTrue(first, first.startsWith("\\int_0^\\infty "))
        assertTrue(first, first.endsWith("dx"))
        assertEquals("\\int_0^1 x^a", LatexSupport.normalize(formulas[1].latex))
        assertTrue(wrapped.contains("$?Or something like $"))

        val second = LatexSupport.wrapBareLatex("Problem: 计算 I = ∫_0^∞ (ln(1+x^2))/(1+x^2) dx.")
        val secondFormulas = MarkdownParser.parseInline(second).filterIsInstance<MarkdownInline.Formula>()
        assertEquals(1, secondFormulas.size)
        val normalized = LatexSupport.normalize(secondFormulas.single().latex)
        assertTrue(normalized, normalized.startsWith("I = \\int_0^\\infty "))
        assertTrue(normalized, normalized.endsWith("dx"))
        assertTrue(!second.contains("∫"))
    }

    @Test
    fun `Unicode希腊字母与分式上下标在整行公式中正确转换`() {
        val source = "∫_0^{π/2} ln(sec²θ) dθ = -2 ∫_0^{π/2} ln cos θ dθ = -2 · (-π/2 ln2) = π ln 2. Requires known"
        val wrapped = LatexSupport.wrapBareLatex(source)
        val formulas = MarkdownParser.parseInline(wrapped).filterIsInstance<MarkdownInline.Formula>()
        assertEquals(1, formulas.size)
        val latex = LatexSupport.normalize(formulas.single().latex)
        assertTrue(latex, latex.startsWith("\\int_0^{\\pi /2}"))
        assertTrue(latex, latex.contains("\\sec^2\\theta"))
        assertTrue(latex, latex.contains("\\theta"))
        assertTrue(latex, latex.contains("\\cdot"))
        assertTrue(latex, latex.endsWith("\\pi \\ln 2") || latex.endsWith("\\pi \\ln2"))
        assertTrue(wrapped.trimEnd().endsWith("Requires known"))

        val standalone = LatexSupport.wrapBareLatex("∫_0^{π/2} ln cos θ")
        val one = MarkdownParser.parseInline(standalone).filterIsInstance<MarkdownInline.Formula>().single()
        assertTrue(LatexSupport.normalize(one.latex).startsWith("\\int_0^{\\pi /2}"))
    }

    @Test
    fun `Unicode积分跨行与裸lim极限都保持单个完整公式`() {
        val cross = LatexSupport.wrapBareLatex("something classic but hard: ∫_0^∞\ne^{-ax}sin(bx)/xdx? That's Laplace.")
        val crossFormulas = MarkdownParser.parseInline(cross).filterIsInstance<MarkdownInline.Formula>()
        assertEquals(1, crossFormulas.size)
        val crossLatex = LatexSupport.normalize(crossFormulas.single().latex)
        assertTrue(crossLatex, crossLatex.startsWith("\\int_0^\\infty "))
        assertTrue(crossLatex, crossLatex.contains("e^{-ax}"))
        assertTrue(crossLatex, crossLatex.endsWith("xdx"))
        assertTrue(cross.trimEnd().endsWith("? That's Laplace."))

        val limitSource = "Problem: 求极限 L = lim_{n→∞} ( (n!)^{1/n}/n ) ... that's easy-ish."
        val limitWrapped = LatexSupport.wrapBareLatex(limitSource)
        val limitFormulas = MarkdownParser.parseInline(limitWrapped).filterIsInstance<MarkdownInline.Formula>()
        assertEquals(1, limitFormulas.size)
        val limitLatex = LatexSupport.normalize(limitFormulas.single().latex)
        assertTrue(limitLatex, limitLatex.startsWith("L = \\lim_{n\\to \\infty}"))
        assertTrue(limitLatex, limitLatex.endsWith("(n!)^{1/n}/n)"))
        assertTrue(limitWrapped.trimEnd().endsWith("... that's easy-ish."))
    }


    @Test
    fun `URL参数与普通英文不误判为公式`() {
        val url = "访问 https://example.com/?a=b&x=1 即可"
        assertEquals(url, LatexSupport.wrapBareLatex(url))
        assertEquals("普通说明 a label without math", LatexSupport.wrapBareLatex("普通说明 a label without math"))
    }


}
