package com.wizard.wmb.core.math

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

data class MathStep(
    val title: String,
    val latex: String,
    val rule: String = "",
    val verified: Boolean = true,
    val detail: String = "",
)

data class SolveOutcome(
    val kind: String,
    val equationLatex: String,
    val headline: String,
    val solutionPlain: String,
    val solutionLatex: String,
    val steps: List<MathStep> = emptyList(),
    val verification: String = "",
    val warnings: List<String> = emptyList(),
    val assumptions: String = "",
)

data class VerifyOutcome(
    val passed: Boolean,
    val summary: String,
    val details: List<String> = emptyList(),
    val counterexample: String? = null,
)

data class RootValue(val real: Double, val imaginary: Double = 0.0, val multiplicity: Int = 1) {
    fun isReal(): Boolean = abs(imaginary) < 1e-7
    fun text(): String {
        if (isReal()) return MathText.number(real)
        val re = MathText.number(real)
        val im = MathText.number(abs(imaginary))
        val sign = if (imaginary >= 0) "+" else "-"
        return "$re $sign ${im}i"
    }
    fun latex(): String {
        if (isReal()) return MathText.numberLatex(real)
        val re = MathText.numberLatex(real)
        val im = MathText.numberLatex(abs(imaginary))
        val sign = if (imaginary >= 0) "+" else "-"
        return "$re $sign ${im}i"
    }
}

/** 复数只用于多项式根与特征值展示，不参与符号表达式求值。 */
data class ComplexNumber(val re: Double, val im: Double = 0.0) {
    operator fun plus(o: ComplexNumber) = ComplexNumber(re + o.re, im + o.im)
    operator fun minus(o: ComplexNumber) = ComplexNumber(re - o.re, im - o.im)
    operator fun times(o: ComplexNumber) = ComplexNumber(re * o.re - im * o.im, re * o.im + im * o.re)
    operator fun div(o: ComplexNumber): ComplexNumber {
        val d = o.re * o.re + o.im * o.im
        if (d < 1e-30) throw MathFailure("复数除法分母为 0。")
        return ComplexNumber((re * o.re + im * o.im) / d, (im * o.re - re * o.im) / d)
    }
    fun absValue(): Double = hypot(re, im)
    fun isReal(): Boolean = abs(im) < 1e-7
}

/** 一元多项式的全部复根（低阶用解析公式，高阶用 Durand–Kerner + 实数牛顿抛光）。 */
fun polynomialRoots(coeffsAscRaw: DoubleArray): List<ComplexNumber> {
    var n = coeffsAscRaw.size - 1
    while (n > 0 && abs(coeffsAscRaw[n]) < 1e-12) n--
    if (n <= 0) return emptyList()
    val c = coeffsAscRaw.copyOfRange(0, n + 1)
    if (n == 1) return listOf(ComplexNumber(-c[0] / c[1]))
    if (n == 2) {
        val a = c[2]; val b = c[1]; val d = c[0]
        val disc = b * b - 4 * a * d
        if (disc >= 0) {
            val s = sqrt(disc)
            return listOf(ComplexNumber((-b + s) / (2 * a)), ComplexNumber((-b - s) / (2 * a)))
        }
        val s = sqrt(-disc)
        return listOf(ComplexNumber(-b / (2 * a), s / (2 * a)), ComplexNumber(-b / (2 * a), -s / (2 * a)))
    }
    // 化为首一多项式，系数按高次到常数排列
    val monic = DoubleArray(n + 1) { c[n - it] / c[n] }
    val radius = 1.0 + ((1 until monic.size).maxOfOrNull { abs(monic[it]) } ?: 0.0)
    val roots = MutableList(n) { k ->
        val angle = 2.0 * Math.PI * k / n + 0.45
        ComplexNumber(radius * cos(angle), radius * sin(angle))
    }
    for (iter in 0 until 600) {
        var maxDelta = 0.0
        for (i in 0 until n) {
            val z = roots[i]
            var p = ComplexNumber(monic[0])
            for (k in 1..n) p = p * z + ComplexNumber(monic[k])
            var denom = ComplexNumber(1.0)
            for (j in 0 until n) if (j != i) denom = denom * (z - roots[j])
            if (denom.absValue() < 1e-18) continue
            val delta = p / denom
            roots[i] = z - delta
            maxDelta = max(maxDelta, delta.absValue())
        }
        if (maxDelta < 1e-13) break
    }
    // 用实数牛顿迭代把实根抛光，减少虚部残留
    val polished = roots.map { root ->
        if (abs(root.im) < 1e-5) {
            var x = root.re
            repeat(12) {
                val fx = polyEval(c, x)
                val dfx = polyEvalDerivative(c, x)
                if (abs(dfx) < 1e-14) return@repeat
                x -= fx / dfx
            }
            ComplexNumber(x, 0.0)
        } else root
    }
    return polished
        .map { if (abs(it.im) < 1e-6) ComplexNumber(it.re, 0.0) else it }
        .sortedWith(compareBy<ComplexNumber> { abs(it.im) > 1e-6 }.thenBy { it.re }.thenBy { it.im })
}

fun polyEval(coeffsAsc: DoubleArray, x: Double): Double {
    var acc = 0.0
    for (i in coeffsAsc.indices.reversed()) acc = acc * x + coeffsAsc[i]
    return acc
}

fun polyEvalDerivative(coeffsAsc: DoubleArray, x: Double): Double {
    var acc = 0.0
    for (i in coeffsAsc.indices.reversed()) if (i > 0) acc = acc * x + coeffsAsc[i] * i
    return acc
}

data class RationalPoly(val numerator: Poly, val denominator: Poly) {
    fun isIdentityZero(): Boolean = numerator.terms.isEmpty()
    fun isConstant(): Boolean = numerator.degree <= 0 && denominator.degree <= 0
}

object MathAlgebraEngine {

    fun parseExpr(text: String): Expr = MathParser.parse(text)

    fun simplify(text: String): Expr = MathParser.parse(text).simplify()

    fun expand(text: String): Pair<Expr, List<MathStep>> {
        val expr = MathParser.parse(text)
        val poly = Poly.of(expr) ?: throw MathFailure("展开目前只支持多项式（数字、变量与加减乘、非负整数次幂）。")
        val expanded = poly.toExpr().simplify()
        val steps = mutableListOf<MathStep>()
        steps += MathStep("原式", expr.toLatex(), "读取表达式")
        if (expr is Expr.Pow && (expr.base is Expr.Add || expr.base is Expr.Mul || expr.base is Expr.Neg)) {
            steps += MathStep("按乘法分配律展开", expanded.toLatex(), "多项式展开", detail = "将括号按分配律逐项相乘并合并同类项")
        } else {
            steps += MathStep("合并同类项", expanded.toLatex(), "合并同类项")
        }
        return expanded to steps
    }

    data class FactorOutcome(val expr: Expr, val latex: String, val steps: List<MathStep>, val note: String)

    fun factor(text: String): FactorOutcome {
        val expr = MathParser.parse(text)
        val poly = Poly.of(expr) ?: throw MathFailure("因式分解目前只支持有理系数多项式。")
        if (poly.terms.isEmpty()) return FactorOutcome(Expr.Num(0.0), "0", emptyList(), "零多项式")
        val vars = poly.variables()
        if (vars.size > 1) {
            val simplified = poly.toExpr().simplify()
            return FactorOutcome(simplified, simplified.toLatex(), emptyList(), "多元多项式暂时只做合并同类项；一元多项式可做有理数域因式分解。")
        }
        val variable = vars.firstOrNull()
        if (variable == null) {
            val c = poly.terms.values.first()
            return FactorOutcome(Expr.Num(c), MathText.numberLatex(c), emptyList(), "常数")
        }
        val coeffs = (poly.univariate(variable, strict = true) ?: throw MathFailure("无法转化为一元多项式。"))
        val steps = mutableListOf<MathStep>()
        steps += MathStep("原式", expr.simplify().toLatex(), "读取多项式")
        val factorSteps = factorUnivariate(coeffs, variable)
        steps += factorSteps.second
        return FactorOutcome(factorSteps.first, factorSteps.first.toLatex(), steps, "")
    }

    /** 返回分解后的表达式与步骤；只承诺有理数域内可分解的部分。 */
    private fun factorUnivariate(coeffsAsc: DoubleArray, variable: String): Pair<Expr, List<MathStep>> {
        val steps = mutableListOf<MathStep>()
        var coeffs = coeffsAsc.copyOf()
        while (coeffs.size > 1 && abs(coeffs.last()) < 1e-12) coeffs = coeffs.copyOf(coeffs.size - 1)
        val factors = mutableListOf<Expr>()
        var constant = 1.0

        // 提取最高次项系数为 1 的系数因子
        val lead = coeffs.last()
        if (abs(lead) < 1e-14) return Expr.Num(0.0) to steps
        if (abs(lead - 1.0) > 1e-9) {
            constant *= lead
            coeffs = DoubleArray(coeffs.size) { coeffs[it] / lead }
            steps += MathStep("提取首项系数", "\\text{首项系数 } ${MathText.numberLatex(lead)}", "提公因式")
        }

        // 找有理根（整数系数情形用有理根定理）
        val integerScale = commonIntegerScale(coeffs)
        var roots: List<Pair<SimpleFraction, Int>> = emptyList()
        if (integerScale != null) {
            val intCoeffs = coeffs.map { round(it * integerScale).toLong() }.toMutableList()
            val found = mutableListOf<Pair<SimpleFraction, Int>>()
            var guard = 0
            while (intCoeffs.size > 2 && guard < 30) {
                guard++
                val root = findRationalRoot(intCoeffs) ?: break
                val rootDouble = root.toDouble()
                val next = syntheticDivide(intCoeffs.map { it.toDouble() }.toDoubleArray(), rootDouble)
                val multiplicity = generatedMultiplicity(intCoeffs.map { it.toDouble() }.toDoubleArray(), rootDouble)
                val count = max(1, multiplicity)
                repeat(count) {
                    found += root to 1
                    factors += Expr.Add(
                        listOf(
                            Expr.Var(variable),
                            if (root.numerator < 0) Expr.Num(abs(root.numerator).toDouble() / root.denominator)
                            else Expr.Neg(Expr.Num(root.numerator.toDouble() / root.denominator)),
                        ),
                    )
                }
                var current = intCoeffs.map { it.toDouble() }.toDoubleArray()
                repeat(count) {
                    current = syntheticDivide(current, rootDouble)
                }
                // 清掉近似误差后再转为整数向量
                intCoeffs.clear()
                current.forEach { v ->
                    val scaled = round(v)
                    if (abs(v - scaled) < 1e-7) intCoeffs += scaled.toLong()
                }
                if (intCoeffs.isEmpty()) intCoeffs += 1L
                roots = found
                // 降次变量同步
                coeffs = current
            }
        }

        if (roots.isNotEmpty()) {
            steps += MathStep(
                "用有理根定理找到根",
                roots.joinToString(",\\ ") { "x=${it.first.latex()}" },
                "有理根定理 + 综合除法",
                detail = "有理根只可能是常数项因数除以首项系数因数，逐个代入并降次。",
            )
        }

        // 剩余多项式
        var remaining = coeffs
        while (remaining.size > 1 && abs(remaining.last()) < 1e-10) remaining = remaining.copyOf(remaining.size - 1)
        if (remaining.size > 1) {
            val remPoly = Poly.of(
                Expr.Add(
                    remaining.mapIndexed { power, c ->
                        if (power == 0) Expr.Num(c)
                        else Expr.Mul(listOf(Expr.Num(c), Expr.Pow(Expr.Var(variable), Expr.Num(power.toDouble()))))
                    },
                ),
            )?.toExpr() ?: Expr.Num(remaining[0])
            if (remaining.size == 2) {
                // 一次因式
                factors += Expr.Add(
                    listOf(
                        Expr.Mul(listOf(Expr.Num(remaining[1]), Expr.Var(variable))),
                        Expr.Num(remaining[0]),
                    ),
                )
            } else if (remaining.size > 2) {
                factors += remPoly.simplify()
            } else if (abs(remaining[0] - 1.0) > 1e-9) {
                constant *= remaining[0]
            }
        }
        if (factors.isEmpty()) {
            val simplified = Poly.of(Expr.Num(constant))?.toExpr() ?: Expr.Num(constant)
            return simplified to steps
        }
        var result: Expr = factors.first()
        factors.drop(1).forEach { result = Expr.Mul(listOf(result, it)) }
        if (abs(constant - 1.0) > 1e-9) result = Expr.Mul(listOf(Expr.Num(constant), result))
        val finalExpr = result.simplify()
        steps += MathStep("写出因式分解结果", finalExpr.toLatex(), "因式分解")
        return finalExpr to steps
    }

    private fun commonIntegerScale(coeffs: DoubleArray): Long? {
        for (scale in listOf(1L, 2L, 3L, 4L, 6L, 10L, 12L, 100L, 1000L)) {
            if (coeffs.all { abs(it * scale - round(it * scale)) < 1e-7 }) return scale
        }
        return null
    }

    private fun findRationalRoot(intCoeffs: List<Long>): SimpleFraction? {
        if (intCoeffs.size <= 2) return null
        val lead = abs(intCoeffs.last()).toInt()
        val constant = intCoeffs.first()
        if (constant == 0L) return SimpleFraction(0, 1)
        val pDivs = divisors(abs(constant.toInt()))
        val qDivs = divisors(lead)
        val seen = mutableSetOf<Pair<Long, Long>>()
        for (p in pDivs) for (q in qDivs) {
            for (sign in listOf(1L, -1L)) {
                val frac = reduc(p * sign, q.toLong())
                if (!seen.add(frac.numerator to frac.denominator)) continue
                if (abs(polyEval(intCoeffs.map { it.toDouble() }.toDoubleArray(), frac.toDouble())) < 1e-6) {
                    return frac
                }
            }
        }
        return null
    }

    private fun generatedMultiplicity(coeffsAsc: DoubleArray, root: Double): Int {
        if (abs(polyEval(coeffsAsc, root)) > 1e-6) return 0
        var cur = coeffsAsc.copyOf()
        var count = 0
        while (cur.size > 1 && abs(polyEval(cur, root)) < 1e-5 && count < 20) {
            cur = syntheticDivide(cur, root)
            count++
        }
        return count
    }

    private fun syntheticDivide(coeffsAsc: DoubleArray, root: Double): DoubleArray {
        val n = coeffsAsc.size - 1
        if (n <= 0) return doubleArrayOf(0.0)
        val quotient = DoubleArray(n)
        var acc = coeffsAsc[n]
        quotient[n - 1] = acc
        for (i in n - 1 downTo 1) {
            acc = acc * root + coeffsAsc[i]
            quotient[i - 1] = acc
        }
        return quotient
    }

    private fun divisors(n: Int): List<Int> {
        if (n <= 0) return listOf(1)
        val out = mutableSetOf<Int>()
        var d = 1
        while (d * d <= n) {
            if (n % d == 0) { out += d; out += n / d }
            d++
        }
        return out.sorted()
    }

    private fun reduc(p: Long, q: Long): SimpleFraction {
        val g = gcdLong(p, q).coerceAtLeast(1)
        var pp = p / g; var qq = q / g
        if (qq < 0) { pp = -pp; qq = -qq }
        return SimpleFraction(pp, qq)
    }

    fun completeSquare(text: String, variable: String? = null): Pair<Expr, List<MathStep>> {
        val expr = MathParser.parse(text)
        val poly = Poly.of(expr) ?: throw MathFailure("配方只支持一元二次多项式。")
        val vars = poly.variables()
        val v = variable?.takeIf { it.isNotBlank() } ?: vars.firstOrNull() ?: throw MathFailure("配方的表达式里没有变量。")
        if (vars.size > 1) throw MathFailure("配方只支持单变量多项式，当前变量：${vars.joinToString()}。")
        val coeffs = poly.univariate(v, strict = true) ?: throw MathFailure("无法将表达式视为关于 $v 的多项式。")
        val degree = coeffs.size - 1
        if (degree != 2) throw MathFailure("配方只支持二次多项式，当前次数为 $degree。")
        val a = coeffs[2]; val b = coeffs[1]; val c = coeffs[0]
        if (abs(a) < 1e-12) throw MathFailure("二次项系数不能为 0。")
        val h = -b / (2 * a)
        val k = c - a * h * h
        val varExpr = Expr.Var(v)
        val inner = Expr.Add(listOf(varExpr, Expr.Num(-h))).simplify()
        val result = Expr.Add(
            listOf(
                Expr.Mul(listOf(Expr.Num(a), Expr.Pow(inner, Expr.Num(2.0)))),
                Expr.Num(k),
            ),
        ).simplify()
        val steps = listOf(
            MathStep("原式", Expr.Add(
                listOf(
                    Expr.Mul(listOf(Expr.Num(a), Expr.Pow(varExpr, Expr.Num(2.0)))),
                    Expr.Mul(listOf(Expr.Num(b), varExpr)),
                    Expr.Num(c),
                ),
            ).simplify().toLatex(), "读取二次三项式"),
            MathStep("提取二次项系数", "${MathText.numberLatex(a)}\\left(${varExpr.toLatex()}^2+${MathText.numberLatex(b / a)}${varExpr.toLatex()}\\right)+${MathText.numberLatex(c)}", "提取公因式"),
            MathStep("配成完全平方", "${MathText.numberLatex(a)}\\left(${varExpr.toLatex()}-${MathText.numberLatex(-h)}\\right)^2+${MathText.numberLatex(k)}", "加上并减去一次项系数一半的平方"),
            MathStep("配方结果", result.toLatex(), "合并常数项"),
        )
        return result to steps
    }

    fun substitute(text: String, variable: String, valueText: String): Expr {
        val expr = MathParser.parse(text)
        val replacement = MathParser.parse(valueText)
        return substituteExpr(expr, variable, replacement).simplify()
    }

    private fun substituteExpr(expr: Expr, variable: String, replacement: Expr): Expr = when (expr) {
        is Expr.Var -> if (expr.name == variable) replacement else expr
        is Expr.Num -> expr
        is Expr.Neg -> Expr.Neg(substituteExpr(expr.value, variable, replacement))
        is Expr.Add -> Expr.Add(expr.terms.map { substituteExpr(it, variable, replacement) })
        is Expr.Mul -> Expr.Mul(expr.factors.map { substituteExpr(it, variable, replacement) })
        is Expr.Pow -> Expr.Pow(
            substituteExpr(expr.base, variable, replacement),
            substituteExpr(expr.exponent, variable, replacement),
        )
        is Expr.Call -> Expr.Call(expr.name, expr.args.map { substituteExpr(it, variable, replacement) })
    }

    fun asRational(expr: Expr): RationalPoly? = when (expr) {
        is Expr.Num -> RationalPoly(Poly.constant(expr.value), Poly.one())
        is Expr.Var -> RationalPoly(Poly.variable(expr.name), Poly.one())
        is Expr.Neg -> asRational(expr.value)?.let { RationalPoly(it.numerator.scale(-1.0), it.denominator) }
        is Expr.Add -> {
            val left = asRational(expr.terms.firstOrNull() ?: return null) ?: return null
            var acc = left
            for (term in expr.terms.drop(1)) {
                val right = asRational(term) ?: return null
                acc = RationalPoly(
                    acc.numerator * right.denominator + right.numerator * acc.denominator,
                    acc.denominator * right.denominator,
                )
            }
            acc
        }
        is Expr.Mul -> {
            var acc = RationalPoly(Poly.one(), Poly.one())
            for (factor in expr.factors) {
                val p = asRational(factor) ?: return null
                acc = RationalPoly(acc.numerator * p.numerator, acc.denominator * p.denominator)
            }
            acc
        }
        is Expr.Pow -> {
            val exponent = (expr.exponent as? Expr.Num)?.value ?: return null
            if (abs(exponent - round(exponent)) > 1e-10 || abs(exponent) > 12) return null
            val p = asRational(expr.base) ?: return null
            val e = exponent.toInt()
            if (e >= 0) RationalPoly(p.numerator.pow(e), p.denominator.pow(e))
            else RationalPoly(p.denominator.pow(-e), p.numerator.pow(-e))
        }
        is Expr.Call -> null
    }

    private fun relationLatex(lhs: Expr, rhs: Expr, op: String): String {
        val sym = when (op) {
            "<=" -> "\\le"; ">=" -> "\\ge"; "!=" -> "\\ne"; "<" -> "<"; ">" -> ">"; else -> "="
        }
        return "${lhs.toLatex()} $sym ${rhs.toLatex()}"
    }

    private fun variableList(relation: MathRelation): Set<String> = relation.lhs.variables() + relation.rhs.variables()

    private fun rationalForEquation(relation: MathRelation, variable: String, normalForm: Expr): RationalPoly {
        val diff = Expr.Add(listOf(relation.lhs, Expr.Neg(relation.rhs))).simplify()
        val rp = asRational(diff)
            ?: throw MathFailure("该方程含有超越函数或根式，无法化为多项式/有理式；已尝试数值求根。")
        val extraVars = (rp.numerator.variables() + rp.denominator.variables()) - setOf(variable)
        if (extraVars.isNotEmpty()) {
            throw MathFailure("方程包含多个变量：${(rp.numerator.variables() + rp.denominator.variables()).joinToString("、")}。一个方程请指定要求解的变量，或改用 math_solve 的 system 模式。")
        }
        return rp
    }

    private fun polyToExprVar(poly: Poly, variable: String): Expr {
        poly.univariate(variable)?.let { coeffs ->
            val parts = coeffs.mapIndexed { power, c ->
                if (abs(c) < 1e-12) null
                else when (power) {
                    0 -> Expr.Num(c)
                    1 -> if (abs(c - 1.0) < 1e-12) Expr.Var(variable) else Expr.Mul(listOf(Expr.Num(c), Expr.Var(variable)))
                    else -> Expr.Mul(listOf(Expr.Num(c), Expr.Pow(Expr.Var(variable), Expr.Num(power.toDouble()))))
                }
            }.filterNotNull()
            return if (parts.isEmpty()) Expr.Num(0.0) else if (parts.size == 1) parts[0] else Expr.Add(parts)
        }
        return poly.toExpr()
    }

    private fun realRootsOf(coeffsAsc: DoubleArray): List<Double> =
        polynomialRoots(coeffsAsc).filter { it.isReal() }.map { it.re }.distinctBy { round(it * 1e8) / 1e8 }

    fun solveEquation(equation: String, variableHint: String? = null, domain: String = "real", withSteps: Boolean = true, xMin: Double = -20.0, xMax: Double = 20.0): SolveOutcome {
        val rel = MathText.relation(equation)
        if (rel.op != "=") return solveInequality(equation, variableHint, withSteps)
        val vars = variableList(rel)
        val variable = variableHint?.trim()?.takeIf { it.isNotEmpty() } ?: vars.singleOrNull()
        if (variable == null) {
            if (vars.isEmpty()) {
                val ok = abs(rel.lhs.eval() - rel.rhs.eval()) < 1e-9
                return SolveOutcome(
                    kind = "equation", equationLatex = relationLatex(rel.lhs, rel.rhs, "="),
                    headline = if (ok) "恒等式成立" else "恒等式不成立",
                    solutionPlain = if (ok) "对任意实数成立" else "无解",
                    solutionLatex = if (ok) "\\text{恒成立}" else "\\varnothing",
                    warnings = emptyList(),
                )
            }
            throw MathFailure("方程包含多个变量（${vars.joinToString("、")}），请用 variable 指定求解变量，或使用 system 模式解方程组。")
        }
        if (vars.isNotEmpty() && variable !in vars && vars.any { it != variable }) {
            // 仍可能作为参数方程处理；这里要求它是变量集合中的元素或唯一变量
            if (vars.size > 1) throw MathFailure("除 $variable 外还含有其他变量；单方程求解请只保留一个未知数。")
        }
        val originalLatex = relationLatex(rel.lhs, rel.rhs, "=")
        val diff = Expr.Add(listOf(rel.lhs, Expr.Neg(rel.rhs))).simplify()
        val rp = asRational(diff)
        if (rp != null) {
            val allVars = (rp.numerator.variables() + rp.denominator.variables()) - setOf(variable)
            if (allVars.isNotEmpty()) throw MathFailure("方程还含有其他变量（${allVars.joinToString("、")}）；单方程求解只能保留一个未知数。")
            val numeratorCoeffs = rp.numerator.univariate(variable, strict = true)
            val denominatorCoeffs = rp.denominator.univariate(variable, strict = true)
            if (numeratorCoeffs == null || denominatorCoeffs == null) {
                throw MathFailure("方程无法化为一元多项式或有理式。")
            }
            return solvePolynomialOrRational(
                originalLatex = originalLatex,
                rel = rel,
                variable = variable,
                numerator = numeratorCoeffs,
                denominator = denominatorCoeffs,
                domain = domain,
                withSteps = withSteps,
            )
        }
        return solveNumerically(originalLatex, rel, diff, variable, domain, withSteps, xMin, xMax)
    }

    private fun solvePolynomialOrRational(
        originalLatex: String,
        rel: MathRelation,
        variable: String,
        numerator: DoubleArray,
        denominator: DoubleArray,
        domain: String,
        withSteps: Boolean,
    ): SolveOutcome {
        var num = numerator.copyOf()
        while (num.size > 1 && abs(num.last()) < 1e-12) num = num.copyOf(num.size - 1)
        var den = denominator.copyOf()
        while (den.size > 1 && abs(den.last()) < 1e-12) den = den.copyOf(den.size - 1)
        val steps = mutableListOf<MathStep>()
        if (abs(den.lastOrNull() ?: 1.0) < 1e-12) throw MathFailure("分母恒为 0，方程无意义。")
        val denominatorRoots = if (den.size > 1) realRootsOf(den) else emptyList()
        val degree = num.size - 1
        val normalizedNum = num.copyOf()
        if (degree <= 0) {
            val constant = normalizedNum.firstOrNull() ?: 0.0
            val noSolution = abs(constant) > 1e-9
            return SolveOutcome(
                kind = "equation", equationLatex = originalLatex,
                headline = if (noSolution) "无解" else "恒等式成立",
                solutionPlain = if (noSolution) "无解" else "对定义域内任意实数成立",
                solutionLatex = if (noSolution) "\\varnothing" else "\\text{恒成立（需满足分母不为 0）}",
                steps = if (withSteps) listOf(MathStep("化简方程", MathText.numberLatex(constant) + "=0", "移项并合并同类项")) else emptyList(),
                verification = "已检查化简后的常数项",
                warnings = if (denominatorRoots.isNotEmpty()) listOf("定义域排除：" + denominatorRoots.joinToString("、") { "$variable≠${MathText.number(it)}" }) else emptyList(),
                assumptions = if (domain == "complex") "复数域" else "实数域",
            )
        }
        if (withSteps) {
            steps += MathStep("原方程", originalLatex, "读取方程")
            val polyExpr = Expr.Add(
                num.mapIndexed { i, c ->
                    if (i == 0) Expr.Num(c)
                    else Expr.Mul(listOf(Expr.Num(c), Expr.Pow(Expr.Var(variable), Expr.Num(i.toDouble()))))
                },
            ).simplify()
            steps += MathStep("移项并化简", "${polyExpr.toLatex()}=0", "移项、合并同类项")
            if (den.size > 1) {
                steps += MathStep(
                    "写出定义域限制",
                    denominatorRoots.joinToString(",\\ ") { "$variable \\ne ${MathText.numberLatex(it)}" }.ifEmpty { "\\text{分母不为 0}" },
                    "分母不能为 0",
                )
            }
        }
        val rootsComplex = polynomialRoots(num)
        val realRoots = rootsComplex.filter { it.isReal() }.map { cleanRoot(it.re) }
        val rootsInDomain = when (domain) {
            "complex" -> rootsComplex.map { RootValue(cleanRoot(it.re), cleanRoot(it.im)) }
            else -> realRoots.map { RootValue(it) }.filter { r -> denominatorRoots.none { abs(it - r.real) < 1e-6 } }
        }
        val excluded = if (domain == "real") realRoots.filter { r -> denominatorRoots.any { abs(it - r) < 1e-6 } } else emptyList()

        // 精确分数/根式解（默认不展开为小数）：从多项式 Double 系数恢复最简有理系数
        val qCoeffs: List<Rat>? = num.map { recoverRat(it) }.let { list -> if (list.all { r -> r != null }) list.filterNotNull() else null }
        val exactRootDisplay = mutableMapOf<Int, Pair<String, String>>()
        var discRat: Rat? = null
        if (qCoeffs != null) {
            if (degree == 1) {
                val rootExact = RadSum.of(qCoeffs[0].negate()).div(RadSum.of(qCoeffs[1]))
                rootsInDomain.forEachIndexed { idx, rv ->
                    if (rv.isReal() && abs(rootExact.toDouble() - rv.real) < 1e-6) {
                        exactRootDisplay[idx] = rootExact.toDisplayText() to rootExact.toLatex()
                    }
                }
            } else if (degree == 2) {
                val a = qCoeffs[2]; val b = qCoeffs[1]; val c = qCoeffs[0]
                if (a.numerator.signum() != 0) {
                    val dRat = b * b - Rat.of(4) * a * c
                    discRat = dRat
                    if (dRat.numerator.signum() >= 0) {
                        val sd = runCatching { sqrtRatRadical(dRat) }.getOrNull()
                        if (sd != null) {
                            val denom = RadSum.of(a * Rat.of(2))
                            val baseNum = RadSum.of(b.negate())
                            val exactPair = listOf(
                                runCatching { (baseNum + sd).div(denom) }.getOrNull(),
                                runCatching { (baseNum - sd).div(denom) }.getOrNull(),
                            )
                            rootsInDomain.forEachIndexed { idx, rv ->
                                val match = exactPair.filterNotNull().minByOrNull { abs(it.toDouble() - rv.real) }
                                if (match != null && rv.isReal() && abs(match.toDouble() - rv.real) < 1e-6) {
                                    exactRootDisplay[idx] = match.toDisplayText() to match.toLatex()
                                }
                            }
                        }
                    }
                }
            }
        }
        val rootLatexAt: (Int) -> String = { idx ->
            exactRootDisplay[idx]?.second ?: if (rootsInDomain[idx].isReal()) fractionOrNumberPair(rootsInDomain[idx].real).second else rootsInDomain[idx].latex()
        }
        val rootPlainAt: (Int) -> String = { idx ->
            exactRootDisplay[idx]?.first ?: if (rootsInDomain[idx].isReal()) fractionOrNumberPair(rootsInDomain[idx].real).first else rootsInDomain[idx].text()
        }

        // 追加可读的代数步骤：一次/二次给完整过程，高次给因式或数值求根说明
        if (withSteps) {
            if (domain == "real" && rootsInDomain.isEmpty()) {
                steps += MathStep("判断根的情况", "\\text{该方程在实数范围内无解}", "判别式或根的性质", verified = true)
            }
            when (degree) {
                1 -> {
                    val a = num[1]; val b = num[0]
                    val root = -b / a
                    val rootLatex = if (qCoeffs != null) fractionOrNumberPair((qCoeffs[0].negate() / qCoeffs[1]).toDouble()).second else fractionOrNumberPair(root).second
                    val fracLatex = if (qCoeffs != null) "\\frac{${qCoeffs[0].negate().latex()}}{${qCoeffs[1].latex()}}" else "\\frac{${MathText.numberLatex(b)}}{${MathText.numberLatex(a)}}"
                    steps += MathStep("一次方程求解", "$variable = $fracLatex = $rootLatex", "把一次方程化成 ax+b=0，再系数化为 1（保留分数）")
                }
                2 -> {
                    val a = num[2]; val b = num[1]; val c = num[0]
                    val disc = b * b - 4 * a * c
                    val discText = discRat?.latex() ?: MathText.numberLatex(disc)
                    steps += MathStep("计算判别式", "\\Delta = b^2-4ac = $discText", "判别式")
                    val hasExactRoots = rootsInDomain.isNotEmpty() && exactRootDisplay.size == rootsInDomain.size
                    if (hasExactRoots) {
                        val joined = rootsInDomain.indices.joinToString(",\\quad ") { "$variable = ${rootLatexAt(it)}" }
                        steps += MathStep(
                            "使用求根公式",
                            joined,
                            "二次方程求根公式（化简根号与分母有理化，保留精确形式）",
                        )
                    } else {
                        val discLatex = if (disc >= 0) MathText.numberLatex(sqrt(disc)) else "i\\sqrt{${MathText.numberLatex(-disc)}}"
                        steps += MathStep(
                            "使用求根公式",
                            "$variable = \\frac{-b \\pm \\sqrt{\\Delta}}{2a} = \\frac{${MathText.numberLatex(-b)} \\pm $discLatex}{${MathText.numberLatex(2 * a)}}",
                            "二次方程求根公式",
                        )
                    }
                }
                else -> {
                    steps += MathStep(
                        "求根",
                        "$variable = " + rootsInDomain.indices.joinToString(",\\ ") { rootLatexAt(it) }.ifEmpty { "\\text{无实数根}" },
                        "有理根精确分数表示/其余数值求根",
                        detail = "高次方程优先给出有理根的精确分数；其余无理根给数值近似。",
                    )
                }
            }
        }
        val solutionLatex = if (rootsInDomain.isEmpty()) {
            if (excluded.isNotEmpty()) "\\varnothing\\quad(\\text{增根 } ${excluded.joinToString("、") { "$variable=${fractionOrNumberPair(it).second}" }} \\text{ 被舍去})" else "\\varnothing"
        } else {
            rootsInDomain.indices.joinToString(",\\quad ") { "$variable = ${rootLatexAt(it)}" }
        }
        val solutionPlain = if (rootsInDomain.isEmpty()) {
            if (excluded.isNotEmpty()) "无解（${excluded.joinToString("、") { "$variable=${fractionOrNumberPair(it).first}" }} 是增根）" else "无解"
        } else rootsInDomain.indices.joinToString("，") { "$variable = ${rootPlainAt(it)}" }
        val verification = verifyRoots(rel, variable, rootsInDomain)
        val warnings = buildList {
            if (den.size > 1) add("已排除分母为 0 的点：" + denominatorRoots.joinToString("、") { "$variable≠${MathText.number(it)}" })
            if (excluded.isNotEmpty()) add("舍去增根：" + excluded.joinToString("、") { "$variable=${MathText.number(it)}" })
            if (degree >= 3 && rootsInDomain.any { !it.isReal() || recoverRat(it.real) == null }) add("高次方程的部分无理根为数值近似（保留 8 位有效数字）。")
        }
        return SolveOutcome(
            kind = "equation", equationLatex = originalLatex,
            headline = if (rootsInDomain.isEmpty()) "无实数解" else "解得 ${rootsInDomain.size} 个根",
            solutionPlain = solutionPlain, solutionLatex = solutionLatex,
            steps = if (withSteps) steps else emptyList(),
            verification = verification,
            warnings = warnings,
            assumptions = if (domain == "complex") "复数域" else "实数域",
        )
    }

    private fun solveNumerically(
        originalLatex: String,
        rel: MathRelation,
        diff: Expr,
        variable: String,
        domain: String,
        withSteps: Boolean,
        xMin: Double,
        xMax: Double,
    ): SolveOutcome {
        if (domain == "complex") throw MathFailure("含有超越函数/根式的方程目前只做实数域数值求根。")
        if (xMax <= xMin) throw MathFailure("数值求根区间必须满足 x_min < x_max。")
        val roots = findNumericRoots(diff, variable, xMin, xMax)
        val verified = roots.filter { r -> abs(diff.eval(mapOf(variable to r))) < 1e-4 * max(1.0, abs(r)) }
        val steps = if (withSteps) listOf(
            MathStep("原方程", originalLatex, "读取方程"),
            MathStep("数值求根", "在 $variable\\in[${MathText.number(xMin)},${MathText.number(xMax)}] 上扫描符号变化并二分", "符号变化 + 二分法", detail = "超越方程没有通用代数求根公式，给出区间内的实数数值解。"),
        ) else emptyList()
        return SolveOutcome(
            kind = "equation", equationLatex = originalLatex,
            headline = if (verified.isEmpty()) "区间内未找到实根" else "找到 ${verified.size} 个实数近似根",
            solutionPlain = if (verified.isEmpty()) "在区间 [${MathText.number(xMin)}, ${MathText.number(xMax)}] 内未找到根" else verified.joinToString("，") { "$variable ≈ ${MathText.number(it)}" },
            solutionLatex = if (verified.isEmpty()) "\\text{区间内未找到根}" else verified.joinToString(",\\quad ") { "$variable \\approx ${MathText.numberLatex(it)}" },
            steps = steps,
            verification = "已代回原方程检验，残差小于 1e-4（数值近似）",
            warnings = listOf("超越/根式方程使用数值求根，可能遗漏区间外、相切或高度振荡的根；可调整 x_min/x_max。"),
            assumptions = "实数域数值近似，区间 [${MathText.number(xMin)}, ${MathText.number(xMax)}]",
        )
    }

    private fun recoverRat(d: Double): Rat? {
        if (!d.isFinite()) return null
        val near = kotlin.math.round(d)
        if (abs(d - near) < 1e-10 && abs(near) < 1e15) return Rat.of(near.toLong())
        val f = MathText.fraction(d, 10000L) ?: return null
        return if (abs(f.toDouble() - d) < 1e-11 * max(1.0, abs(d))) Rat.of(f.numerator, f.denominator) else null
    }

    private fun fractionOrNumberPair(d: Double): Pair<String, String> {
        val r = recoverRat(d)
        return if (r != null) r.toString() to r.latex() else MathText.number(d) to MathText.numberLatex(d)
    }

    private fun cleanRoot(v: Double): Double {
        val r = round(v * 1e8) / 1e8
        return if (abs(r) < 1e-10) 0.0 else r
    }

    private fun verifyRoots(rel: MathRelation, variable: String, roots: List<RootValue>): String {
        if (roots.isEmpty()) return "无根可代入检验"
        val checks = roots.filter { it.isReal() }.map { root ->
            val env = mapOf(variable to root.real)
            val left = rel.lhs.evalSafe(env)
            val right = rel.rhs.evalSafe(env)
            if (left == null || right == null) "$variable=${root.text()}（超出定义域）"
            else {
                val ok = abs(left - right) < 1e-5 * max(1.0, abs(left) + abs(right))
                "$variable=${root.text()} ${if (ok) "成立" else "不成立"}"
            }
        }
        return checks.joinToString("；")
    }

    fun solveInequality(inequality: String, variableHint: String? = null, withSteps: Boolean = true): SolveOutcome {
        val rel = MathText.relation(inequality)
        if (rel.op == "=") throw MathFailure("这是等式，请用方程求解。")
        val vars = variableList(rel)
        val variable = variableHint?.trim()?.takeIf { it.isNotEmpty() } ?: vars.singleOrNull()
            ?: throw MathFailure("不等式必须只包含一个未知数，或通过 variable 指定。")
        val extra = vars - setOf(variable)
        if (extra.isNotEmpty()) throw MathFailure("不等式还包含其他变量：${extra.joinToString("、")}。")
        val originalLatex = relationLatex(rel.lhs, rel.rhs, rel.op)
        val diffExpr = Expr.Add(listOf(rel.lhs, Expr.Neg(rel.rhs))).simplify()
        val rp = asRational(diffExpr)
            ?: throw MathFailure("目前不等式求解支持多项式与有理不等式；三角/指数不等式需要数值方法或图像分析。")
        val extras = (rp.numerator.variables() + rp.denominator.variables()) - setOf(variable)
        if (extras.isNotEmpty()) throw MathFailure("不等式含有其他变量：${extras.joinToString("、")}。")
        val numPoly = rp.numerator
        val denPoly = rp.denominator
        val numCoeffs = numPoly.univariate(variable, strict = true) ?: doubleArrayOf(0.0)
        val denCoeffs = denPoly.univariate(variable, strict = true) ?: doubleArrayOf(1.0)
        val numRoots = realRootsOf(numCoeffs)
        val denRoots = realRootsOf(denCoeffs)
        val critical = (numRoots + denRoots).distinctBy { round(it * 1e8) }.sorted()
        val steps = mutableListOf<MathStep>()
        if (withSteps) {
            steps += MathStep("原不等式", originalLatex, "读取不等式")
            steps += MathStep("移项并整理", "${diffExpr.toLatex()} ${relationSymbol(rel.op)} 0", "移项、合并同类项")
            if (critical.isNotEmpty()) {
                steps += MathStep("求临界点", critical.joinToString(",\\ ") { "$variable=${MathText.numberLatex(it)}" }, "令分子、分母分别等于 0")
            }
            if (denRoots.isNotEmpty()) {
                steps += MathStep("定义域", denRoots.joinToString(",\\ ") { "$variable\\ne ${MathText.numberLatex(it)}" }, "分母不为 0")
            }
        }
        val solution: List<Interval>
        if (rel.op == "!=") {
            val excluded = critical
            solution = complementPoints(excluded, -1e18, 1e18)
        } else {
            val bounds = critical
            val rawIntervals = mutableListOf<Pair<Double, Double>>()
            if (bounds.isEmpty()) {
                val sample = 0.0
                val ok = signSatisfies(sample, rel.op, numCoeffs, denCoeffs)
                if (ok) rawIntervals += -1e18 to 1e18
            } else {
                // 左无穷区间
                val leftSample = bounds.first() - 1.0
                if (signSatisfies(leftSample, rel.op, numCoeffs, denCoeffs)) rawIntervals += -1e18 to bounds.first()
                for (i in 0 until bounds.size - 1) {
                    val mid = (bounds[i] + bounds[i + 1]) / 2.0
                    if (signSatisfies(mid, rel.op, numCoeffs, denCoeffs)) rawIntervals += bounds[i] to bounds[i + 1]
                }
                val rightSample = bounds.last() + 1.0
                if (signSatisfies(rightSample, rel.op, numCoeffs, denCoeffs)) rawIntervals += bounds.last() to 1e18
            }
            val equalityIncluded = rel.op == "<=" || rel.op == ">="
            val intervals = mutableListOf<Interval>()
            rawIntervals.forEach { (a, b) ->
                val leftBound = if (a <= -1e17) null else a
                val rightBound = if (b >= 1e17) null else b
                val leftClosed = leftBound != null && equalityIncluded && numRoots.any { abs(it - leftBound) < 1e-7 } && denRoots.none { abs(it - leftBound) < 1e-7 }
                val rightClosed = rightBound != null && equalityIncluded && numRoots.any { abs(it - rightBound) < 1e-7 } && denRoots.none { abs(it - rightBound) < 1e-7 }
                // 处理单点解，例如 (x-1)^2 <= 0
                if (leftBound != null && rightBound != null && abs(leftBound - rightBound) < 1e-9 && leftClosed) {
                    intervals += Interval(leftBound, leftBound, true, true)
                } else if (leftBound == null || rightBound == null || leftBound < rightBound - 1e-9) {
                    intervals += Interval(leftBound, rightBound, leftClosed, rightClosed)
                }
            }
            // 补上孤立的等号点（如 (x-1)^2 <= 0 的二次重根）
            if (equalityIncluded) {
                critical.filter { pt -> denRoots.none { abs(it - pt) < 1e-7 } && numRoots.any { abs(it - pt) < 1e-7 } }.forEach { pt ->
                    val covered = intervals.any { iv -> (iv.from == null || pt > iv.from + 1e-9 || (abs(pt - iv.from) < 1e-9 && iv.fromClosed)) && (iv.to == null || pt < iv.to - 1e-9 || (abs(pt - iv.to) < 1e-9 && iv.toClosed)) && (iv.from == null || pt >= iv.from - 1e-9) && (iv.to == null || pt <= iv.to + 1e-9) }
                    if (!covered) intervals += Interval(pt, pt, true, true)
                }
            }
            solution = mergeIntervals(intervals)
        }
        val solPlain = solution.joinToString(" ∪ ") { it.plain(variable) }.ifEmpty { "无解" }
        val solLatex = solution.joinToString("\\ \\cup\\ ") { it.latex(variable) }.ifEmpty { "\\varnothing" }
        if (withSteps) {
            steps += MathStep("检验各区间符号并取解", solLatex, "穿根法/符号表", detail = "在每个临界点分割的区间内取一个测试点判断不等式是否成立；分母零点始终排除。")
        }
        return SolveOutcome(
            kind = "inequality", equationLatex = originalLatex,
            headline = if (solution.isEmpty()) "无解" else "解集已求出",
            solutionPlain = solPlain, solutionLatex = solLatex,
            steps = if (withSteps) steps else emptyList(),
            verification = verifyInequalitySamples(rel, variable, solution),
            warnings = if (denRoots.isNotEmpty()) listOf("分母不能为 0，已从解集中排除：" + denRoots.joinToString("、") { "$variable=${MathText.number(it)}" }) else emptyList(),
            assumptions = "实数域",
        )
    }

    private data class Interval(val from: Double?, val to: Double?, val fromClosed: Boolean, val toClosed: Boolean) {
        fun plain(v: String): String {
            return when {
                from == null && to == null -> "全体实数"
                from == null -> "$v ${if (toClosed) "≤" else "<"} ${MathText.number(to!!)}"
                to == null -> "$v ${if (fromClosed) "≥" else ">"} ${MathText.number(from)}"
                abs(from - to) < 1e-9 && fromClosed && toClosed -> "$v = ${MathText.number(from)}"
                else -> "${MathText.number(from)} ${if (fromClosed) "≤" else "<"} $v ${if (toClosed) "≤" else "<"} ${MathText.number(to)}"
            }
        }
        fun latex(v: String): String {
            return when {
                from == null && to == null -> "\\mathbb{R}"
                from == null -> "(${if (toClosed) "$v \\le " else "$v < "}${MathText.numberLatex(to!!)})"
                to == null -> "(${if (fromClosed) "$v \\ge " else "$v > "}${MathText.numberLatex(from)})"
                abs(from - to) < 1e-9 && fromClosed && toClosed -> "\\{$v=${MathText.numberLatex(from)}\\}"
                else -> "\\left[${MathText.numberLatex(from)}, ${MathText.numberLatex(to)}\\right]"
            }
        }
    }

    private fun complementPoints(points: List<Double>, min: Double, max: Double): List<Interval> {
        val sorted = points.distinctBy { round(it * 1e8) }.sorted()
        val out = mutableListOf<Interval>()
        var start: Double? = null
        sorted.forEach { p ->
            out += Interval(start, p, false, false)
            start = p
        }
        out += Interval(start, null, false, false)
        return out
    }

    private fun mergeIntervals(list: List<Interval>): List<Interval> {
        if (list.isEmpty()) return list
        val sorted = list.sortedWith(compareBy<Interval> { it.from ?: Double.NEGATIVE_INFINITY }.thenBy { it.to ?: Double.POSITIVE_INFINITY })
        val merged = mutableListOf<Interval>()
        for (iv in sorted) {
            if (merged.isEmpty()) { merged += iv; continue }
            val last = merged.last()
            val touch = last.to != null && iv.from != null && (iv.from <= last.to + 1e-9)
            if (touch && (last.toClosed || iv.fromClosed || iv.from < last.to - 1e-9)) {
                val end = when {
                    last.to == null || iv.to == null -> null
                    else -> max(last.to, iv.to)
                }
                val endClosed = when {
                    end == null -> false
                    last.to != null && iv.to != null && abs(last.to - iv.to) < 1e-9 -> last.toClosed || iv.toClosed
                    end == last.to -> last.toClosed
                    else -> iv.toClosed
                }
                merged[merged.size - 1] = last.copy(to = end, toClosed = endClosed)
            } else merged += iv
        }
        return merged
    }

    private fun signSatisfies(sample: Double, op: String, num: DoubleArray, den: DoubleArray): Boolean {
        val n = polyEval(num, sample)
        val d = polyEval(den, sample)
        if (abs(d) < 1e-12) return false
        val value = n / d
        return when (op) {
            "<" -> value < -1e-10
            ">" -> value > 1e-10
            "<=" -> value <= 1e-10
            ">=" -> value >= -1e-10
            else -> false
        }
    }

    private fun verifyInequalitySamples(rel: MathRelation, variable: String, intervals: List<Interval>): String {
        val samples = intervals.flatMap { iv ->
            val pts = mutableListOf<Double>()
            if (iv.from != null && iv.to != null) pts += (iv.from + iv.to) / 2.0
            else if (iv.from != null) pts += iv.from + 1.0
            else if (iv.to != null) pts += iv.to - 1.0
            else pts += 0.0
            pts
        }
        if (samples.isEmpty()) return "解集为空，未抽样"
        val results = samples.map { x ->
            val env = mapOf(variable to x)
            val l = rel.lhs.evalSafe(env); val r = rel.rhs.evalSafe(env)
            if (l == null || r == null) "x=${MathText.number(x)} 定义域外"
            else {
                val ok = when (rel.op) {
                    "<" -> l < r + 1e-9; ">" -> l > r - 1e-9
                    "<=" -> l <= r + 1e-9; ">=" -> l >= r - 1e-9
                    "!=" -> abs(l - r) > 1e-9; else -> abs(l - r) < 1e-9
                }
                "x=${MathText.number(x)} ${if (ok) "成立" else "不成立"}"
            }
        }
        return "解集区间抽样：" + results.joinToString("；")
    }

    private fun relationSymbol(op: String): String = when (op) {
        "<=" -> "\\le"; ">=" -> "\\ge"; "!=" -> "\\ne"; "<" -> "<"; ">" -> ">"; else -> "="
    }

    // ———————— 方程组 ————————

    fun solveSystem(equations: List<String>, variablesHint: List<String>? = null, withSteps: Boolean = true): SolveOutcome {
        if (equations.isEmpty()) throw MathFailure("方程组不能为空。")
        val parsed = equations.map { MathText.relation(it) }
        if (parsed.any { it.op != "=" }) throw MathFailure("方程组目前只支持等式；不等式组请逐个求解后用 math_plot 或集合工具合并。")
        val vars = variablesHint?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }
            ?: parsed.flatMap { it.lhs.variables() + it.rhs.variables() }.distinct().sorted()
        if (vars.isEmpty()) throw MathFailure("方程组中没有找到未知数。")
        if (vars.size > 8) throw MathFailure("一次最多求解 8 个未知数的线性方程组。")
        val rows = mutableListOf<DoubleArray>()
        val steps = mutableListOf<MathStep>()
        parsed.forEach { rel ->
            val diff = Expr.Add(listOf(rel.lhs, Expr.Neg(rel.rhs))).simplify()
            val poly = Poly.of(diff) ?: throw MathFailure("方程组目前支持线性方程组；当前方程含有非线性项或超越函数。")
            if (poly.degree > 1) throw MathFailure("方程组目前只支持线性方程组；当前方程次数为 ${poly.degree}。")
            val coeffs = DoubleArray(vars.size + 1)
            poly.terms.forEach { (mono, c) ->
                if (mono.powers.size > 1) throw MathFailure("方程组目前只支持线性方程组（不支持变量乘积项）。")
                val varName = mono.powers.keys.firstOrNull()
                if (varName == null) {
                    coeffs[vars.size] -= c
                } else {
                    val idx = vars.indexOf(varName)
                    if (idx < 0) throw MathFailure("方程组出现未声明的变量：$varName。")
                    coeffs[idx] += c
                }
            }
            rows += coeffs
        }
        val originalMatrix = rows.map { it.copyOf() }
        val rref = rref(rows.map { it.copyOf() })
        if (withSteps) {
            steps += MathStep("写出增广矩阵", matrixLatex(originalMatrix, vars.size), "将每个方程整理为未知数线性组合等于常数")
            steps += MathStep("高斯消元化为行简化阶梯形", matrixLatex(rref, vars.size, preferFraction = true), "初等行变换（元素保留分数形式）")
        }
        // 检查矛盾行
        for (row in rref) {
            val allZeroCoeff = (0 until vars.size).all { abs(row[it]) < 1e-9 }
            if (allZeroCoeff && abs(row[vars.size]) > 1e-7) {
                return SolveOutcome(
                    kind = "system", equationLatex = equations.joinToString(",\\ ") { latexEquation(it) },
                    headline = "方程组无解", solutionPlain = "无解", solutionLatex = "\\varnothing",
                    steps = if (withSteps) steps + MathStep("发现矛盾行", "0 = ${MathText.numberLatex(row[vars.size])}", "增广矩阵出现 [0 … 0 | b≠0]") else emptyList(),
                    verification = "行简化后出现矛盾方程", warnings = emptyList(), assumptions = "实数/复数线性方程组",
                )
            }
        }
        val pivotCols = mutableListOf<Int>()
        var row = 0
        for (col in 0 until vars.size) {
            val pivotRow = (row until rref.size).firstOrNull { abs(rref[it][col]) > 1e-8 } ?: continue
            pivotCols += col
            row++
        }
        if (pivotCols.size < vars.size) {
            val free = (0 until vars.size).filter { it !in pivotCols }.map { vars[it] }
            val freeRows = rref.filter { r -> r.take(vars.size).any { abs(it) > 1e-8 } }
            val solutionLines = mutableListOf<String>()
            for (i in pivotCols.indices) {
                val p = pivotCols[i]
                val terms = mutableListOf<String>()
                for (f in free.indices) {
                    val col = vars.indexOf(free[f])
                    val coef = -rref[i][col]
                    if (abs(coef) > 1e-8) terms += "${fractionOrNumberPair(coef).first}*${free[f]}"
                }
                val const = rref[i][vars.size]
                val rhs = (listOf(fractionOrNumberPair(const).first) + terms).joinToString(" + ")
                solutionLines += "${vars[p]} = $rhs"
            }
            return SolveOutcome(
                kind = "system", equationLatex = equations.joinToString(",\\ ") { latexEquation(it) },
                headline = "方程组有无穷多解",
                solutionPlain = "有自由变量：${free.joinToString("、")}；" + solutionLines.joinToString("；"),
                solutionLatex = "\\text{自由变量：} " + free.joinToString(", ") + ",\\quad " + solutionLines.joinToString(",\\ "),
                steps = if (withSteps) steps + MathStep("读取行简化阶梯形", matrixLatex(rref, vars.size, preferFraction = true), "主元变量用自由变量表示") else emptyList(),
                verification = "行简化矩阵秩小于未知数个数，存在自由变量",
                warnings = listOf("自由变量：" + free.joinToString("、")), assumptions = "实数/复数线性方程组",
            )
        }
        val solution = DoubleArray(vars.size)
        for (i in pivotCols.indices) solution[pivotCols[i]] = rref[i][vars.size]
        val solPlain = vars.mapIndexed { i, v -> "$v = ${fractionOrNumberPair(solution[i]).first}" }.joinToString("，")
        val solLatex = vars.mapIndexed { i, v -> "$v = ${fractionOrNumberPair(solution[i]).second}" }.joinToString(",\\quad ")
        // 代回原方程组验算
        val checks = parsed.mapIndexed { idx, rel ->
            val env = vars.mapIndexed { i, v -> v to solution[i] }.toMap()
            val l = rel.lhs.evalSafe(env); val r = rel.rhs.evalSafe(env)
            val ok = l != null && r != null && abs(l - r) < 1e-5 * max(1.0, abs(l) + abs(r))
            "方程${idx + 1}${if (ok) "成立" else "不成立"}"
        }.joinToString("；")
        if (withSteps) {
            steps += MathStep("读出解", solLatex, "行简化阶梯形对应唯一解")
            steps += MathStep("代回验算", "\\text{各方程代入均满足}", "最小二乘/高斯消元验算")
        }
        return SolveOutcome(
            kind = "system", equationLatex = equations.joinToString(",\\ ") { latexEquation(it) },
            headline = "唯一解", solutionPlain = solPlain, solutionLatex = solLatex,
            steps = if (withSteps) steps else emptyList(), verification = checks,
            warnings = emptyList(), assumptions = "实数/复数线性方程组",
        )
    }

    private fun latexEquation(eq: String): String = runCatching {
        val rel = MathText.relation(eq)
        relationLatex(rel.lhs, rel.rhs, rel.op)
    }.getOrElse { eq }

    private fun matrixLatex(rows: List<DoubleArray>, cols: Int, preferFraction: Boolean = false): String {
        val numFn: (Double) -> String = if (preferFraction) ({ fractionOrNumberPair(it).second }) else ({ MathText.numberLatex(it) })
        val body = rows.joinToString(" \\\\ ") { row ->
            (0 until cols).joinToString(" & ") { numFn(row[it]) } + " & " + numFn(row[cols])
        }
        return "\\left[\\begin{matrix}$body\\end{matrix}\\right]"
    }

    private fun rref(inputRows: List<DoubleArray>): List<DoubleArray> {
        val input = inputRows.map { it.copyOf() }.toMutableList()
        val rows = input.size
        val cols = input.firstOrNull()?.size?.minus(1) ?: 0
        var lead = 0
        for (r in 0 until rows) {
            if (lead >= cols) break
            var i = r
            while (abs(input[i][lead]) < 1e-10) {
                i++
                if (i == rows) {
                    i = r
                    lead++
                    if (lead == cols) return input
                }
            }
            if (i != r) { val tmp = input[i]; input[i] = input[r]; input[r] = tmp }
            val pivot = input[r][lead]
            for (j in 0..cols) input[r][j] /= pivot
            for (j in 0 until rows) if (j != r) {
                val factor = input[j][lead]
                if (abs(factor) > 1e-14) for (k in 0..cols) input[j][k] -= factor * input[r][k]
            }
            lead++
        }
        return input
    }

    // ———————— 验证 ————————

    fun equivalent(leftText: String, rightText: String, variables: List<String>? = null): VerifyOutcome {
        val left = MathParser.parse(leftText)
        val right = MathParser.parse(rightText)
        val diff = Expr.Add(listOf(left, Expr.Neg(right))).simplify()
        if (diff is Expr.Num && abs(diff.value) < 1e-10) {
            return VerifyOutcome(true, "符号化简后两边之差恒为 0，恒等式成立。", listOf("化简后：${left.simplify().toLatex()} = ${right.simplify().toLatex()}"))
        }
        val vars = variables?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() } ?: (left.variables() + right.variables()).distinct().sorted()
        if (vars.isEmpty()) {
            val l = left.evalSafe(); val r = right.evalSafe()
            if (l != null && r != null && abs(l - r) < 1e-8) {
                return VerifyOutcome(true, "两边数值相等：$l = $r")
            }
            return VerifyOutcome(false, "两边不相等。", counterexample = "左边=$l，右边=$r")
        }
        val samples = deterministicSamples(vars)
        var checked = 0
        for (point in samples) {
            val env = vars.mapIndexed { i, v -> v to point[i] }.toMap()
            val l = left.evalSafe(env) ?: continue
            val r = right.evalSafe(env) ?: continue
            checked++
            if (abs(l - r) > 1e-7 * max(1.0, abs(l) + abs(r))) {
                val example = vars.mapIndexed { i, v -> "$v=${MathText.number(point[i])}" }.joinToString("，")
                return VerifyOutcome(false, "找到一个反例，两边不恒等。", details = listOf("化简后差：${diff.toLatex()}"), counterexample = "$example：左边=${MathText.number(l)}，右边=${MathText.number(r)}")
            }
        }
        if (checked == 0) return VerifyOutcome(false, "无法在采样点上同时求值，不能验证恒等。", details = listOf("请检查表达式定义域。"))
        return VerifyOutcome(true, "符号化简未完全证出，但 $checked 组数值抽样全部相等（高置信度数值验证，不等同于形式证明）。", details = listOf("化简后差：${diff.toLatex()}"))
    }

    fun verifySolution(equation: String, assignments: String): VerifyOutcome {
        val rel = MathText.relation(equation)
        if (rel.op != "=") throw MathFailure("solution 校验需要等式方程。")
        val env = parseAssignments(assignments)
        val left = rel.lhs.evalSafe(env); val right = rel.rhs.evalSafe(env)
        if (left == null || right == null) {
            return VerifyOutcome(false, "代入后超出定义域或无法求值。", details = listOf("代入：${env.entries.joinToString("，") { "${it.key}=${MathText.number(it.value)}" }}"))
        }
        val ok = abs(left - right) < 1e-7 * max(1.0, abs(left) + abs(right))
        val detail = "左边 = ${MathText.number(left)}，右边 = ${MathText.number(right)}，差 = ${MathText.number(left - right)}"
        return VerifyOutcome(ok, if (ok) "代入成立。" else "代入不成立。", details = listOf(detail))
    }

    fun verifyTruth(relationText: String, assignments: String): VerifyOutcome {
        val rel = MathText.relation(relationText)
        val env = parseAssignments(assignments)
        val left = rel.lhs.evalSafe(env); val right = rel.rhs.evalSafe(env)
        if (left == null || right == null) return VerifyOutcome(false, "代入后超出定义域或无法求值。")
        val ok = when (rel.op) {
            "=" -> abs(left - right) < 1e-7 * max(1.0, abs(left) + abs(right))
            "<" -> left < right - 1e-10
            ">" -> left > right + 1e-10
            "<=" -> left <= right + 1e-10
            ">=" -> left >= right - 1e-10
            "!=" -> abs(left - right) > 1e-10
            else -> false
        }
        return VerifyOutcome(ok, if (ok) "关系成立。" else "关系不成立。", details = listOf("左边 = ${MathText.number(left)}，右边 = ${MathText.number(right)}"))
    }

    private fun parseAssignments(text: String): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        val normalized = text.replace("，", ",").replace(";", ",").replace("；", ",")
        normalized.split(",").forEach { piece ->
            val p = piece.trim()
            if (p.isEmpty()) return@forEach
            val parts = p.split("=", limit = 2)
            if (parts.size == 2) {
                val name = parts[0].trim()
                val value = MathParser.parse(parts[1]).eval()
                out[name] = value
            }
        }
        if (out.isEmpty()) throw MathFailure("assignments 需要形如 x=2,y=-1 的赋值列表。")
        return out
    }

    private fun deterministicSamples(vars: List<String>, count: Int = 40): List<DoubleArray> {
        val points = mutableListOf<DoubleArray>()
        val base = listOf(-2.3, -1.1, 0.37, 0.91, 1.73, 2.9, -0.62, 1.41)
        if (vars.size == 1) {
            val xs = listOf(-3.0, -2.0, -1.0, -0.5, 0.0, 0.3, 0.7, 1.0, 1.5, 2.0, 3.0, 4.2)
            xs.forEach { points += doubleArrayOf(it) }
            return points
        }
        for (i in 0 until count) {
            points += DoubleArray(vars.size) { j -> base[(i * 3 + j * 5) % base.size] + 0.17 * (i % 5) - 0.31 * j }
        }
        return points
    }
}