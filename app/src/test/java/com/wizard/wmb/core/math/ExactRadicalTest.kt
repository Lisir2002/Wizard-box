package com.wizard.wmb.core.math

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExactRadicalTest {

    private fun eval(text: String): RadSum = evalExactRadicalChecked(MathParser.parse(text))

    @Test
    fun 分数运算保留最简分数而非小数() {
        val r = eval("1/3 + 1/6")
        assertEquals("1/2", r.toPlain())
        assertEquals("\\frac{1}{2}", r.toLatex())
        val third = eval("1/3")
        assertEquals("1/3", third.toPlain())
        assertEquals("\\frac{1}{3}", third.toLatex())
        assertEquals("3/10", eval("0.1 + 0.2").toPlain())
    }

    @Test
    fun 平方根自动提取平方因子并合并同类根式() {
        assertEquals("2*sqrt(2)", eval("sqrt(8)").toPlain())
        assertEquals("2\\sqrt{2}", eval("sqrt(8)").toLatex())
        val sum = eval("sqrt(8) + sqrt(18)")
        assertEquals("5√2", sum.toDisplayText())
        assertEquals("5\\sqrt{2}", sum.toLatex())
        assertEquals("4", eval("sqrt(2)*sqrt(8)").toPlain())
    }

    @Test
    fun 根式分母自动有理化() {
        val halfSqrt = eval("sqrt(1/2)")
        assertEquals("sqrt(2)/2", halfSqrt.toPlain())
        assertEquals("√2/2", halfSqrt.toDisplayText())
        assertEquals("\\frac{\\sqrt{2}}{2}", halfSqrt.toLatex())

        assertEquals("\\frac{\\sqrt{2}}{2}", eval("1/sqrt(2)").toLatex())
        val binomial = eval("1/(1 + sqrt(2))")
        assertEquals("√2 - 1", binomial.toDisplayText())
        assertEquals("sqrt(2) - 1", binomial.toPlain())
        assertEquals("\\sqrt{2} - 1", binomial.toLatex())

        val multi = eval("1/(sqrt(2) + sqrt(3))")
        assertEquals("-\\sqrt{2} + \\sqrt{3}", multi.toLatex())
    }

    @Test
    fun 根式展开与嵌套根式保持精确() {
        val sq = eval("(1 + sqrt(3))^2")
        assertEquals("2√3 + 4", sq.toDisplayText())
        val nested = eval("sqrt(3 + 2*sqrt(2))")
        assertEquals("√2 + 1", nested.toDisplayText())
        assertEquals("\\sqrt{2} + 1", nested.toLatex())
    }

    @Test
    fun 特殊角三角函数与圆周率保持精确() {
        assertEquals("\\frac{1}{2}", eval("sin(pi/6)").toLatex())
        assertEquals("\\frac{\\sqrt{2}}{2}", eval("cos(pi/4)").toLatex())
        assertEquals("\\sqrt{3}", eval("tan(pi/3)").toLatex())
        assertEquals("-1", eval("sin(3*pi/2)").toPlain())
        assertEquals("9π", eval("pi * 3^2").toDisplayText())
        assertEquals("9\\pi", eval("pi * 3^2").toLatex())
        assertEquals("\\frac{\\pi}{4}", eval("pi/4").toLatex())
        assertTrue(abs(eval("sin(7*pi/6)").toDouble() + 0.5) < 1e-12)
    }

    private fun abs(v: Double) = kotlin.math.abs(v)
}
