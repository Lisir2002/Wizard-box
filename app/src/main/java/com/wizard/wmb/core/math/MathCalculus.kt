package com.wizard.wmb.core.math

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

data class IntegrationOutcome(
    val antiderivative: Expr?,
    val antiderivativeLatex: String?,
    val definiteValue: Double?,
    val definiteText: String?,
    val method: String,
    val steps: List<MathStep>,
    val warnings: List<String>,
)

data class LimitOutcome(
    val valueText: String,
    val valueLatex: String,
    val numeric: Double?,
    val method: String,
    val warnings: List<String>,
)

data class SeriesOutcome(
    val polynomial: Expr,
    val latex: String,
    val coefficients: List<Double>,
)

data class CurveOutcome(
    val derivativeLatex: String,
    val secondDerivativeLatex: String,
    val monotonicIntervals: List<String>,
    val extrema: List<String>,
    val inflections: List<String>,
    val asymptotes: List<String>,
    val warnings: List<String>,
)

/** 在 [xMin, xMax] 上扫描符号变化并用二分法求数值根；用于超越方程、曲线特征点与数值分析。 */
fun findNumericRoots(
    expr: Expr,
    variable: String,
    xMin: Double,
    xMax: Double,
    samples: Int = 4000,
): List<Double> {
    if (!xMin.isFinite() || !xMax.isFinite() || xMax <= xMin) throw MathFailure("求根区间无效：需要有限的 x_min < x_max。")
    val n = samples.coerceIn(200, 20000)
    val roots = mutableListOf<Double>()
    var prevX = xMin
    var prevY: Double? = expr.evalSafe(mapOf(variable to prevX))
    for (i in 1..n) {
        val x = xMin + (xMax - xMin) * i / n
        val y = expr.evalSafe(mapOf(variable to x))
        if (y == null) { prevX = x; prevY = null; continue }
        if (prevY != null) {
            val py = prevY
            if (abs(py) < 1e-9) addRoot(roots, prevX, xMin, xMax)
            else if (py * y < 0) {
                var a = prevX
                var b = x
                var fa: Double = py
                for (iter in 0 until 80) {
                    val mid = (a + b) / 2.0
                    val fm = expr.evalSafe(mapOf(variable to mid)) ?: break
                    if (abs(fm) < 1e-12) { a = mid; b = mid; break }
                    if (fa * fm <= 0) b = mid else { a = mid; fa = fm }
                }
                addRoot(roots, (a + b) / 2.0, xMin, xMax)
            }
        }
        prevX = x
        prevY = y
    }
    if (prevY != null && abs(prevY) < 1e-8) addRoot(roots, prevX, xMin, xMax)
    return roots.sorted()
}

private fun addRoot(roots: MutableList<Double>, value: Double, xMin: Double, xMax: Double) {
    if (value < xMin - 1e-7 || value > xMax + 1e-7) return
    if (roots.none { abs(it - value) < 1e-5 * max(1.0, abs(value)) }) roots += value
}

object MathCalculusEngine {

    fun derivative(expression: String, variable: String): Expr {
        val expr = MathParser.parse(expression)
        val v = variable.ifBlank { "x" }
        return differentiate(expr, v).simplify()
    }

    fun differentiate(expr: Expr, variable: String): Expr = when (expr) {
        is Expr.Num -> Expr.Num(0.0)
        is Expr.Var -> Expr.Num(if (expr.name == variable) 1.0 else 0.0)
        is Expr.Neg -> Expr.Neg(differentiate(expr.value, variable))
        is Expr.Add -> Expr.Add(expr.terms.map { differentiate(it, variable) })
        is Expr.Mul -> {
            val terms = expr.factors.mapIndexed { i, factor ->
                val rest = expr.factors.filterIndexed { j, _ -> j != i }
                val d = differentiate(factor, variable)
                when (rest.size) {
                    0 -> d
                    1 -> Expr.Mul(listOf(d, rest[0]))
                    else -> Expr.Mul(listOf(d, Expr.Mul(rest)))
                }
            }
            Expr.Add(terms)
        }
        is Expr.Pow -> {
            val u = expr.base
            val v = expr.exponent
            val du = differentiate(u, variable)
            val dv = differentiate(v, variable)
            when {
                v is Expr.Num -> Expr.Mul(listOf(Expr.Num(v.value), Expr.Pow(u, Expr.Num(v.value - 1.0)), du))
                u is Expr.Num -> Expr.Mul(listOf(Expr.Pow(u, v), Expr.Call("ln", listOf(u)), dv))
                else -> Expr.Mul(
                    listOf(
                        Expr.Pow(u, v),
                        Expr.Add(
                            listOf(
                                Expr.Mul(listOf(dv, Expr.Call("ln", listOf(u)))),
                                Expr.Mul(listOf(v, Expr.Pow(u, Expr.Num(-1.0)), du)),
                            ),
                        ),
                    ),
                )
            }
        }
        is Expr.Call -> {
            val args = expr.args
            fun oneArg(body: (Expr, Expr) -> Expr): Expr {
                if (args.size != 1) throw MathFailure("函数 ${expr.name} 在求导时需要 1 个参数。")
                val u = args[0]
                return body(u, differentiate(u, variable))
            }
            when (expr.name) {
                "sin" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Call("cos", listOf(u)), du)) }
                "cos" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Num(-1.0), Expr.Call("sin", listOf(u)), du)) }
                "tan" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Pow(Expr.Call("cos", listOf(u)), Expr.Num(-2.0)), du)) }
                "cot" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Num(-1.0), Expr.Pow(Expr.Call("sin", listOf(u)), Expr.Num(-2.0)), du)) }
                "sec" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Call("sec", listOf(u)), Expr.Call("tan", listOf(u)), du)) }
                "csc" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Num(-1.0), Expr.Call("csc", listOf(u)), Expr.Call("cot", listOf(u)), du)) }
                "asin" -> oneArg { u, du -> Expr.Mul(listOf(du, Expr.Pow(Expr.Add(listOf(Expr.Num(1.0), Expr.Neg(Expr.Pow(u, Expr.Num(2.0))))), Expr.Num(-0.5)))) }
                "acos" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Num(-1.0), du, Expr.Pow(Expr.Add(listOf(Expr.Num(1.0), Expr.Neg(Expr.Pow(u, Expr.Num(2.0))))), Expr.Num(-0.5)))) }
                "atan" -> oneArg { u, du -> Expr.Mul(listOf(du, Expr.Pow(Expr.Add(listOf(Expr.Num(1.0), Expr.Pow(u, Expr.Num(2.0)))), Expr.Num(-1.0)))) }
                "sinh" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Call("cosh", listOf(u)), du)) }
                "cosh" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Call("sinh", listOf(u)), du)) }
                "tanh" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Add(listOf(Expr.Num(1.0), Expr.Neg(Expr.Pow(Expr.Call("tanh", listOf(u)), Expr.Num(2.0))))), du)) }
                "ln", "log" -> {
                    if (args.size == 1) {
                        val u = args[0]
                        Expr.Mul(listOf(differentiate(u, variable), Expr.Pow(u, Expr.Num(-1.0))))
                    } else if (args.size == 2) {
                        val u = args[0]; val base = args[1]
                        Expr.Mul(
                            listOf(
                                differentiate(u, variable),
                                Expr.Pow(u, Expr.Num(-1.0)),
                                Expr.Pow(Expr.Call("ln", listOf(base)), Expr.Num(-1.0)),
                            ),
                        )
                    } else throw MathFailure("log 需要 1 或 2 个参数。")
                }
                "lg", "log10" -> oneArg { u, du -> Expr.Mul(listOf(du, Expr.Pow(u, Expr.Num(-1.0)), Expr.Pow(Expr.Call("ln", listOf(Expr.Num(10.0))), Expr.Num(-1.0)))) }
                "log2" -> oneArg { u, du -> Expr.Mul(listOf(du, Expr.Pow(u, Expr.Num(-1.0)), Expr.Pow(Expr.Call("ln", listOf(Expr.Num(2.0))), Expr.Num(-1.0)))) }
                "exp" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Call("exp", listOf(u)), du)) }
                "sqrt" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Num(0.5), du, Expr.Pow(u, Expr.Num(-0.5)))) }
                "cbrt" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Num(1.0 / 3.0), du, Expr.Pow(u, Expr.Num(-2.0 / 3.0)))) }
                "abs" -> oneArg { u, du -> Expr.Mul(listOf(Expr.Call("sign", listOf(u)), du)) }
                "percent" -> oneArg { _, du -> Expr.Mul(listOf(Expr.Num(0.01), du)) }
                "pow" -> {
                    if (args.size != 2) throw MathFailure("pow 需要 2 个参数。")
                    differentiate(Expr.Pow(args[0], args[1]), variable)
                }
                else -> throw MathFailure("函数 ${expr.name} 暂不支持符号求导。")
            }
        }
    }

    fun integrate(expression: String, variable: String, lowerText: String? = null, upperText: String? = null): IntegrationOutcome {
        val expr = MathParser.parse(expression)
        val v = variable.ifBlank { "x" }
        val steps = mutableListOf<MathStep>()
        val warnings = mutableListOf<String>()
        val antiderivative = integrateSymbolic(expr, v)
        val antiderivativeLatex = antiderivative?.simplify()?.toLatex()
        if (antiderivative != null) {
            steps += MathStep("被积函数", expr.toLatex(), "读取表达式")
            steps += MathStep("求原函数", antiderivativeLatex ?: "", "基本积分公式与线性换元")
        }
        val hasLower = !lowerText.isNullOrBlank()
        val hasUpper = !upperText.isNullOrBlank()
        if (!hasLower && !hasUpper) {
            if (antiderivative == null) {
                throw MathFailure("该被积函数超出了当前符号积分规则（支持多项式、线性换元的基本初等函数与部分有理式）；定积分可改用数值积分。")
            }
            return IntegrationOutcome(
                antiderivative = antiderivative.simplify(),
                antiderivativeLatex = antiderivativeLatex,
                definiteValue = null, definiteText = null,
                method = "符号积分（基本公式 + 线性换元）",
                steps = steps, warnings = warnings,
            )
        }
        if (hasLower != hasUpper) throw MathFailure("计算定积分需要同时提供 lower 和 upper；求不定积分请两个都省略。")
        val lower = evalConstant(lowerText!!)
        val upper = evalConstant(upperText!!)
        if (!lower.isFinite() || !upper.isFinite()) throw MathFailure("定积分上下限必须是有限实数。")
        var value: Double? = null
        var method = ""
        if (antiderivative != null) {
            val fUpper = antiderivative.evalSafe(mapOf(v to upper))
            val fLower = antiderivative.evalSafe(mapOf(v to lower))
            if (fUpper != null && fLower != null && (fUpper - fLower).isFinite()) {
                value = fUpper - fLower
                method = "牛顿-莱布尼茨公式（符号原函数）"
                steps += MathStep(
                    "代入上下限",
                    "\\left[${antiderivativeLatex}\\right]_{${MathText.numberLatex(lower)}}^{${MathText.numberLatex(upper)}} = ${MathText.numberLatex(value)}",
                    "牛顿-莱布尼茨公式",
                )
            } else {
                warnings += "原函数在积分区间端点无定义或不可求值，已自动改用数值积分。"
            }
        }
        if (value == null) {
            value = adaptiveSimpson(expr, v, lower, upper)
            method = "自适应辛普森数值积分"
            steps += MathStep("数值积分", "${MathText.numberLatex(lower)} \\le $v \\le ${MathText.numberLatex(upper)} 上自适应辛普森积分", "自适应辛普森法", detail = "无法给出简洁原函数时，用高精度数值积分计算定积分。")
            warnings += "该定积分由数值方法计算（误差约 1e-8 量级）。"
        }
        return IntegrationOutcome(
            antiderivative = antiderivative?.simplify(),
            antiderivativeLatex = antiderivativeLatex,
            definiteValue = value,
            definiteText = "${MathText.number(value)}",
            method = method,
            steps = steps + MathStep("定积分结果", "\\int_{${MathText.numberLatex(lower)}}^{${MathText.numberLatex(upper)}} ${expr.toLatex()}\\,d$v = ${MathText.numberLatex(value)}", method),
            warnings = warnings,
        )
    }

    private fun evalConstant(text: String): Double {
        val expr = MathParser.parse(text)
        if (expr.variables().isNotEmpty()) throw MathFailure("上下限必须是常数表达式，不能包含变量：${expr.variables().joinToString()}。")
        return expr.eval()
    }

    private fun linearOf(expr: Expr, variable: String): Pair<Double, Double>? {
        val poly = Poly.of(expr) ?: return null
        val vars = poly.variables()
        if (vars.any { it != variable }) return null
        val coeffs = poly.univariate(variable, strict = true) ?: return null
        return when (coeffs.size) {
            1 -> 0.0 to coeffs[0]
            2 -> coeffs[1] to coeffs[0]
            else -> null
        }
    }

    fun integrateSymbolic(expr: Expr, variable: String): Expr? {
        val e = expr.simplify()
        if (e.variables().none { it == variable }) return Expr.Mul(listOf(e, Expr.Var(variable)))
        Poly.of(e)?.let { poly ->
            val coeffs = poly.univariate(variable, strict = true)
            if (coeffs != null) {
                val terms = mutableListOf<Expr>()
                coeffs.forEachIndexed { power, c ->
                    if (abs(c) > 1e-12) {
                        val newPower = power + 1
                        terms += Expr.Mul(
                            listOf(
                                Expr.Num(c / newPower),
                                if (newPower == 1) Expr.Var(variable) else Expr.Pow(Expr.Var(variable), Expr.Num(newPower.toDouble())),
                            ),
                        )
                    }
                }
                return if (terms.isEmpty()) Expr.Num(0.0) else Expr.Add(terms).simplify()
            }
        }
        return when (e) {
            is Expr.Neg -> integrateSymbolic(e.value, variable)?.let { Expr.Neg(it) }
            is Expr.Add -> {
                val parts = e.terms.map { integrateSymbolic(it, variable) ?: return null }
                Expr.Add(parts)
            }
            is Expr.Mul -> {
                val constantFactors = e.factors.filter { it.variables().none { v -> v == variable } }
                val variableFactors = e.factors.filter { it.variables().any { v -> v == variable } }
                if (constantFactors.isEmpty()) null
                else if (variableFactors.isEmpty()) Expr.Mul(listOf(Expr.Mul(constantFactors), Expr.Var(variable)))
                else if (variableFactors.size != 1) null
                else {
                    val integrated = integrateSymbolic(variableFactors[0], variable) ?: return null
                    Expr.Mul(listOf(Expr.Mul(constantFactors), integrated))
                }
            }
            is Expr.Pow -> {
                val exponent = (e.exponent as? Expr.Num)?.value ?: return null
                val linear = linearOf(e.base, variable) ?: return null
                val (a, b) = linear
                if (abs(a) < 1e-12) return null
                val u = e.base
                if (abs(exponent + 1.0) < 1e-12) {
                    Expr.Mul(listOf(Expr.Num(1.0 / a), Expr.Call("ln", listOf(Expr.Call("abs", listOf(u))))))
                } else {
                    Expr.Mul(
                        listOf(
                            Expr.Num(1.0 / (a * (exponent + 1.0))),
                            Expr.Pow(u, Expr.Num(exponent + 1.0)),
                        ),
                    )
                }
            }
            is Expr.Call -> {
                if (e.args.size != 1) return null
                val u = e.args[0]
                val linear = linearOf(u, variable) ?: return null
                val (a, b) = linear
                if (abs(a) < 1e-12) return null
                when (e.name) {
                    "sin" -> Expr.Mul(listOf(Expr.Num(-1.0 / a), Expr.Call("cos", listOf(u))))
                    "cos" -> Expr.Mul(listOf(Expr.Num(1.0 / a), Expr.Call("sin", listOf(u))))
                    "exp" -> Expr.Mul(listOf(Expr.Num(1.0 / a), Expr.Call("exp", listOf(u))))
                    "sqrt" -> Expr.Mul(listOf(Expr.Num(2.0 / (3.0 * a)), Expr.Pow(u, Expr.Num(1.5))))
                    "cbrt" -> Expr.Mul(listOf(Expr.Num(3.0 / (4.0 * a)), Expr.Pow(u, Expr.Num(4.0 / 3.0))))
                    "ln", "log" -> Expr.Mul(
                        listOf(
                            Expr.Num(1.0 / a),
                            Expr.Add(
                                listOf(
                                    Expr.Mul(listOf(u, Expr.Call("ln", listOf(u)))),
                                    Expr.Neg(u),
                                ),
                            ),
                        ),
                    )
                    "tan" -> Expr.Mul(listOf(Expr.Num(-1.0 / a), Expr.Call("ln", listOf(Expr.Call("abs", listOf(Expr.Call("cos", listOf(u))))))))
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun adaptiveSimpson(expr: Expr, variable: String, a: Double, b: Double): Double {
        fun f(x: Double): Double = expr.evalSafe(mapOf(variable to x))
            ?: throw MathFailure("数值积分在 $variable=${MathText.number(x)} 处无定义，无法继续。")
        fun simpson(left: Double, right: Double): Double {
            val mid = (left + right) / 2.0
            return (right - left) / 6.0 * (f(left) + 4 * f(mid) + f(right))
        }
        fun recurse(left: Double, right: Double, whole: Double, eps: Double, depth: Int): Double {
            val mid = (left + right) / 2.0
            val l = simpson(left, mid)
            val r = simpson(mid, right)
            if (depth <= 0 || abs(l + r - whole) <= 15 * eps) return l + r + (l + r - whole) / 15.0
            return recurse(left, mid, l, eps / 2, depth - 1) + recurse(mid, right, r, eps / 2, depth - 1)
        }
        val whole = simpson(a, b)
        val result = recurse(a, b, whole, 1e-9, 20)
        if (!result.isFinite()) throw MathFailure("数值积分结果不是有限数（可能存在奇点）。")
        return result
    }

    fun limit(expression: String, variable: String, pointText: String, direction: String = "both"): LimitOutcome {
        val expr = MathParser.parse(expression)
        val v = variable.ifBlank { "x" }
        val pointRaw = pointText.trim().lowercase()
        val isPosInf = pointRaw in setOf("inf", "+inf", "infinity", "+infinity", "∞")
        val isNegInf = pointRaw in setOf("-inf", "-infinity", "-∞")
        val warnings = mutableListOf<String>()
        if (isPosInf || isNegInf) {
            val sign = if (isPosInf) 1.0 else -1.0
            val samples = listOf(1e2, 1e3, 1e4, 1e5, 1e6).map { sign * it }
            val values = samples.map { x -> expr.evalSafe(mapOf(v to x)) }
            val last = values.lastOrNull()
            if (last == null) throw MathFailure("在无穷远处函数无定义，无法求极限。")
            val stable = values.takeLast(3).all { it != null && abs(it - last) < 1e-3 * max(1.0, abs(last)) }
            return if (stable) {
                val rounded = cleanLimit(last)
                LimitOutcome(
                    valueText = MathText.number(rounded),
                    valueLatex = MathText.numberLatex(rounded),
                    numeric = rounded,
                    method = "无穷远处大数采样（x=±10²…10⁶）",
                    warnings = listOf("极限由数值采样估计；若存在振荡或在更大尺度发散，可能产生误判。"),
                )
            } else {
                val growing = values.mapNotNull { it }.takeLast(3).all { abs(it) > 1e2 } && values.mapNotNull { it }.takeLast(3).zipWithNext().all { (a, b) -> abs(b) >= abs(a) }
                if (growing) {
                    LimitOutcome("∞", "\\infty", null, "无穷远处增长趋势判断", listOf("函数无界增长；若左右趋于不同符号的无穷，请分别指定 direction。"))
                } else {
                    LimitOutcome("不存在（不收敛）", "\\text{不存在}", null, "无穷远处采样未收敛", listOf("数值采样没有稳定趋势，不能据此给出严格证明。"))
                }
            }
        }
        val point = evalConstant(pointText)
        val direct = expr.evalSafe(mapOf(v to point))
        if (direct != null) {
            val rounded = cleanLimit(direct)
            return LimitOutcome(
                valueText = MathText.number(rounded),
                valueLatex = MathText.numberLatex(rounded),
                numeric = rounded,
                method = "直接代入（函数在点处有定义且连续）",
                warnings = emptyList(),
            )
        }
        val eps = 1e-6
        val leftValue = expr.evalSafe(mapOf(v to point - eps))
        val rightValue = expr.evalSafe(mapOf(v to point + eps))
        val dir = direction.lowercase()
        fun sideText(side: String, value: Double?): String {
            if (value == null) return "$side: 无定义"
            val rounded = cleanLimit(value)
            return "$side: ${MathText.number(rounded)}"
        }
        if (dir == "left") {
            if (leftValue == null) throw MathFailure("左极限无法求值（点左侧无定义）。")
            val rounded = cleanLimit(leftValue)
            return LimitOutcome(MathText.number(rounded), MathText.numberLatex(rounded), rounded, "左侧数值极限（epsilon=1e-6）", listOf("数值极限与精确值可能存在微小误差。"))
        }
        if (dir == "right") {
            if (rightValue == null) throw MathFailure("右极限无法求值（点右侧无定义）。")
            val rounded = cleanLimit(rightValue)
            return LimitOutcome(MathText.number(rounded), MathText.numberLatex(rounded), rounded, "右侧数值极限（epsilon=1e-6）", listOf("数值极限与精确值可能存在微小误差。"))
        }
        val left = leftValue
        val right = rightValue
        if (left != null && right != null) {
            if (left.isInfinite() && right.isInfinite() && kotlin.math.sign(left) == kotlin.math.sign(right)) {
                return LimitOutcome(if (left > 0) "∞" else "-∞", if (left > 0) "\\infty" else "-\\infty", null, "左右两侧均趋于无穷", listOf("函数在趋近点无界。"))
            }
            if (abs(left - right) <= 1e-3 * max(1.0, abs(left) + abs(right))) {
                val rounded = cleanLimit((left + right) / 2.0)
                return LimitOutcome(
                    valueText = MathText.number(rounded),
                    valueLatex = MathText.numberLatex(rounded),
                    numeric = rounded,
                    method = "左右两侧数值极限一致（epsilon=1e-6）",
                    warnings = listOf("数值极限为高精度近似；若原函数可化简，可再用 math_algebra 或 math_calculus 求导验证。"),
                )
            }
            warnings += "左极限与右极限不一致：${sideText("左", left)}，${sideText("右", right)}"
            return LimitOutcome("不存在（左右极限不同）", "\\text{不存在}", null, "左右极限比较", warnings)
        }
        val only = left ?: right
        if (only != null && only.isInfinite()) {
            return LimitOutcome(if (only > 0) "∞" else "-∞", if (only > 0) "\\infty" else "-\\infty", null, "单侧趋于无穷", listOf("另一侧无定义或超出实数定义域。"))
        }
        if (only != null) {
            val rounded = cleanLimit(only)
            return LimitOutcome(MathText.number(rounded), MathText.numberLatex(rounded), rounded, "单侧数值极限（另一侧无定义）", listOf("函数只在趋近点一侧有定义。"))
        }
        throw MathFailure("在 $pointText 附近函数两侧均无法求值；请检查表达式或指定左/右极限。")
    }

    private fun cleanLimit(value: Double): Double {
        if (!value.isFinite()) return value
        val rounded = round(value * 1e8) / 1e8
        val near = round(rounded)
        return if (abs(rounded - near) < 1e-6) near else rounded
    }

    fun taylor(expression: String, variable: String, centerText: String, order: Int): SeriesOutcome {
        val expr = MathParser.parse(expression)
        val v = variable.ifBlank { "x" }
        if (order < 0 || order > 12) throw MathFailure("泰勒展开阶数必须在 0 到 12 之间。")
        val center = evalConstant(centerText)
        var current = expr
        val coeffs = mutableListOf<Double>()
        var factorial = 1.0
        for (k in 0..order) {
            val value = current.evalSafe(mapOf(v to center))
                ?: throw MathFailure("在 x=${MathText.number(center)} 处第 $k 阶导数无法求值，不能展开。")
            if (k > 0) factorial *= k
            coeffs += value / factorial
            if (k < order) current = differentiate(current, v).simplify()
        }
        var polynomial: Expr = Expr.Num(0.0)
        val terms = mutableListOf<Expr>()
        coeffs.forEachIndexed { k, c ->
            if (abs(c) > 1e-12) {
                val base = if (abs(center) < 1e-12) Expr.Var(v) else Expr.Add(listOf(Expr.Var(v), Expr.Num(-center)))
                val power = when (k) { 0 -> null; 1 -> base; else -> Expr.Pow(base, Expr.Num(k.toDouble())) }
                terms += if (power == null) Expr.Num(c) else Expr.Mul(listOf(Expr.Num(c), power))
            }
        }
        polynomial = if (terms.isEmpty()) Expr.Num(0.0) else Expr.Add(terms).simplify()
        val tail = if (abs(center) < 1e-12) "$v^{${order + 1}}" else "($v-${MathText.numberLatex(center)})^{${order + 1}}"
        val latex = if (terms.isEmpty()) "0 + O($tail)" else "${polynomial.toLatex()} + O\\left($tail\\right)"
        return SeriesOutcome(polynomial, latex, coeffs)
    }

    fun curveAnalysis(expression: String, variable: String, xMin: Double, xMax: Double): CurveOutcome {
        val expr = MathParser.parse(expression)
        val v = variable.ifBlank { "x" }
        if (xMax <= xMin) throw MathFailure("分析区间必须满足 x_min < x_max。")
        val d1 = differentiate(expr, v).simplify()
        val d2 = differentiate(d1, v).simplify()
        val warnings = mutableListOf<String>()
        val critical1 = findNumericRoots(d1, v, xMin, xMax)
        val critical2 = findNumericRoots(d2, v, xMin, xMax)
        val points = (listOf(xMin) + critical1 + listOf(xMax)).distinctBy { round(it * 1e7) }.sorted()
        val monotonic = mutableListOf<String>()
        for (i in 0 until points.size - 1) {
            val a = points[i]; val b = points[i + 1]
            if (b - a < 1e-7) continue
            val mid = (a + b) / 2.0
            val slope = d1.evalSafe(mapOf(v to mid))
            if (slope != null && abs(slope) > 1e-9) {
                val trend = if (slope > 0) "递增" else "递减"
                monotonic += "[${MathText.number(a)}, ${MathText.number(b)}] $trend"
            }
        }
        val extrema = mutableListOf<String>()
        for (x in critical1) {
            val y = expr.evalSafe(mapOf(v to x)) ?: continue
            val leftSlope = d1.evalSafe(mapOf(v to (x - 1e-4)))
            val rightSlope = d1.evalSafe(mapOf(v to (x + 1e-4)))
            if (leftSlope == null || rightSlope == null) continue
            val kind = when {
                leftSlope > 0 && rightSlope < 0 -> "极大值"
                leftSlope < 0 && rightSlope > 0 -> "极小值"
                else -> continue
            }
            extrema += "$kind (${MathText.number(x)}, ${MathText.number(y)})"
        }
        val inflections = critical2.mapNotNull { x ->
            val leftCurv = d2.evalSafe(mapOf(v to (x - 1e-4)))
            val rightCurv = d2.evalSafe(mapOf(v to (x + 1e-4)))
            val y = expr.evalSafe(mapOf(v to x)) ?: return@mapNotNull null
            if (leftCurv != null && rightCurv != null && leftCurv * rightCurv < 0) "拐点 (${MathText.number(x)}, ${MathText.number(y)})" else null
        }
        val asymptotes = mutableListOf<String>()
        val rp = MathAlgebraEngine.asRational(expr)
        if (rp != null) {
            val denVars = rp.denominator.variables()
            if (denVars.isEmpty() || denVars == setOf(v)) {
                val denCoeffs = rp.denominator.univariate(v, strict = true)
                if (denCoeffs != null) {
                    polynomialRoots(denCoeffs).filter { it.isReal() }.forEach { root ->
                        val num = rp.numerator.univariate(v, strict = true)?.let { polyEval(it, root.re) }
                        if (num != null && abs(num) > 1e-7) asymptotes += "垂直渐近线 $v=${MathText.number(cleanLimit(root.re))}"
                    }
                }
            }
        }
        warnings += "极值、拐点与渐近线基于数值求根与符号分析；相切重根、密集振荡等边界情形可能遗漏，建议结合 math_plot 图像核对。"
        return CurveOutcome(
            derivativeLatex = d1.toLatex(),
            secondDerivativeLatex = d2.toLatex(),
            monotonicIntervals = monotonic,
            extrema = extrema,
            inflections = inflections,
            asymptotes = asymptotes,
            warnings = warnings,
        )
    }
}