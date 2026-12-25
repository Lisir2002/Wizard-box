package com.wizard.wmb.core.math

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class PlotSegment(val expr: String, val from: Double, val to: Double)

data class PlotCurve(
    val kind: String, // explicit / parametric / polar / implicit / inequality
    val expr: String = "",
    val xExpr: String = "",
    val yExpr: String = "",
    val varName: String = "x",
    val label: String = "",
    val color: Int = 0,
    val range: DoubleArray? = null,
    val segments: List<PlotSegment> = emptyList(),
)

data class PlotSlider(val name: String, val min: Double, val max: Double, val value: Double)

data class PlotFeature(val x: Double, val y: Double, val label: String, val kind: String)

data class PlotShading(val curveIndex: Int, val a: Double, val b: Double, val area: Double)

data class PlotTangent(val curveIndex: Int, val x: Double, val y: Double, val slope: Double)

data class PlotResult(
    val title: String,
    val curves: List<PlotCurve>,
    val view: DoubleArray,
    val params: Map<String, Double>,
    val sliders: List<PlotSlider>,
    val features: List<PlotFeature>,
    val shading: List<PlotShading>,
    val tangents: List<PlotTangent>,
    val warnings: List<String>,
    val summary: String,
)

data class ChartSeries(val name: String, val values: List<Double>)

data class ChartResult(
    val kind: String,
    val title: String,
    val categories: List<String>,
    val series: List<ChartSeries>,
    val xLabel: String,
    val yLabel: String,
    val summary: String,
    val insights: List<String>,
    val warnings: List<String>,
    val histogramBinWidth: Double? = null,
    val histogramBins: List<Double> = emptyList(),
)

object MathPlotEngine {

    private fun exprWithParams(text: String, variable: String, params: Map<String, Double>): Expr {
        val expr = MathParser.parse(text)
        val allowed = setOf(variable) + params.keys
        val missing = expr.variables().filter { it !in allowed }
        if (missing.isNotEmpty()) throw MathFailure("表达式 ${text.take(40)} 中使用了未提供数值的变量：${missing.joinToString()}。请通过 params 提供参数值。")
        return expr
    }

    private fun evalWithParams(expr: Expr, variable: String, x: Double, params: Map<String, Double>): Double? {
        val env = HashMap<String, Double>(params.size + 1)
        env.putAll(params)
        env[variable] = x
        return expr.evalSafe(env)
    }

    private fun relationDifferenceWithParams(text: String, params: Map<String, Double>): Pair<Expr, String> {
        val relation = MathText.relation(text)
        if (relation.op != "=") throw MathFailure("隐函数/不等式边界需要等式；不等式请放在 inequalities 列表中。")
        val diff = Expr.Add(listOf(relation.lhs, Expr.Neg(relation.rhs))).simplify()
        val vars = diff.variables().filter { it !in params.keys }
        if (vars.size != 2) throw MathFailure("隐函数方程应恰含两个变量（x、y），当前变量：${vars.joinToString()}。")
        return diff to vars.sorted().joinToString(",")
    }

    private fun relEvalWithParams(text: String, x: Double, y: Double, params: Map<String, Double>): Boolean {
        val relation = MathText.relation(text)
        val env = HashMap<String, Double>(params.size + 2)
        env.putAll(params)
        env["x"] = x; env["y"] = y
        val left = relation.lhs.evalSafe(env)
        val right = relation.rhs.evalSafe(env)
        if (left == null || right == null) return false
        return when (relation.op) {
            "=" -> abs(left - right) < 1e-7 * max(1.0, abs(left) + abs(right))
            "<" -> left < right
            ">" -> left > right
            "<=" -> left <= right + 1e-10
            ">=" -> left >= right - 1e-10
            "!=" -> abs(left - right) > 1e-9
            else -> false
        }
    }

    private fun scanRoots(eval: (Double) -> Double?, min: Double, max: Double, samples: Int = 1200): List<Double> {
        val roots = mutableListOf<Double>()
        var prevX = min
        var prevY = eval(min)
        for (i in 1..samples) {
            val x = min + (max - min) * i / samples
            val y = eval(x)
            if (prevY != null && y != null) {
                if (abs(prevY) < 1e-9) addRoot(roots, prevX, min, max)
                else if (prevY * y < 0 && abs(prevY) < 1e6 && abs(y) < 1e6) {
                    var a = prevX; var b = x; var fa: Double = prevY
                    for (iter in 0 until 70) {
                        val mid = (a + b) / 2
                        val fm = eval(mid) ?: break
                        if (abs(fm) < 1e-12) { a = mid; b = mid; break }
                        if (fa * fm <= 0) b = mid else { a = mid; fa = fm }
                    }
                    addRoot(roots, (a + b) / 2, min, max)
                }
            }
            prevX = x; prevY = y
        }
        return roots
    }

    private fun addRoot(roots: MutableList<Double>, x: Double, min: Double, max: Double) {
        if (x < min - 1e-6 || x > max + 1e-6) return
        if (roots.none { abs(it - x) < 1e-4 * max(1.0, abs(x)) }) roots += x
    }

    fun sampleExplicit(
        curve: PlotCurve,
        view: DoubleArray,
        params: Map<String, Double>,
        samples: Int = 900,
    ): List<List<Pair<Double, Double>>> {
        if (curve.kind != "explicit") return emptyList()
        val expr = exprWithParams(curve.expr, curve.varName, params)
        val xMin = curve.range?.getOrNull(0)?.coerceAtLeast(view[0]) ?: view[0]
        val xMax = curve.range?.getOrNull(1)?.coerceAtMost(view[1]) ?: view[1]
        if (xMax <= xMin) return emptyList()
        val per = samples
        val pieces = mutableListOf<MutableList<Pair<Double, Double>>>()
        var current = mutableListOf<Pair<Double, Double>>()
        var prevY: Double? = null
        var prevX = xMin
        fun flush() { if (current.size >= 2) pieces += current; current = mutableListOf() }
        for (i in 0..per) {
            val x = xMin + (xMax - xMin) * i / per
            val y = evalWithParams(expr, curve.varName, x, params)
            if (y == null || !y.isFinite() || abs(y) > 1e7) {
                flush(); prevY = null; prevX = x; continue
            }
            // 竖直渐近线检测：相邻采样点剧烈跳变且符号相反
            if (prevY != null && abs(y - prevY) > max(50.0, 8.0 * (view[3] - view[2])) && y * prevY < 0) {
                flush()
            }
            current += x to y
            prevY = y; prevX = x
        }
        flush()
        return pieces
    }

    fun sampleParametric(
        curve: PlotCurve,
        params: Map<String, Double>,
        samples: Int = 800,
    ): List<List<Pair<Double, Double>>> {
        val xExpr = exprWithParams(curve.xExpr, curve.varName, params)
        val yExpr = exprWithParams(curve.yExpr, curve.varName, params)
        val tMin = curve.range?.getOrNull(0) ?: 0.0
        val tMax = curve.range?.getOrNull(1) ?: (2 * Math.PI)
        val pieces = mutableListOf<MutableList<Pair<Double, Double>>>()
        var current = mutableListOf<Pair<Double, Double>>()
        var prevX: Double? = null; var prevY: Double? = null
        fun flush() { if (current.size >= 2) pieces += current; current = mutableListOf() }
        for (i in 0..samples) {
            val t = tMin + (tMax - tMin) * i / samples
            val x = evalWithParams(xExpr, curve.varName, t, params)
            val y = evalWithParams(yExpr, curve.varName, t, params)
            if (x == null || y == null || !x.isFinite() || !y.isFinite() || abs(x) > 1e7 || abs(y) > 1e7) {
                flush(); prevX = null; prevY = null; continue
            }
            if (prevX != null && prevY != null && hypot(x - prevX, y - prevY) > 1e6) flush()
            current += x to y
            prevX = x; prevY = y
        }
        flush()
        return pieces
    }

    fun samplePolar(
        curve: PlotCurve,
        params: Map<String, Double>,
        samples: Int = 1000,
    ): List<List<Pair<Double, Double>>> {
        val rExpr = exprWithParams(curve.expr, curve.varName, params)
        val tMin = curve.range?.getOrNull(0) ?: 0.0
        val tMax = curve.range?.getOrNull(1) ?: (2 * Math.PI)
        val pieces = mutableListOf<MutableList<Pair<Double, Double>>>()
        var current = mutableListOf<Pair<Double, Double>>()
        fun flush() { if (current.size >= 2) pieces += current; current = mutableListOf() }
        for (i in 0..samples) {
            val theta = tMin + (tMax - tMin) * i / samples
            val r = evalWithParams(rExpr, curve.varName, theta, params)
            if (r == null || !r.isFinite() || abs(r) > 1e6) { flush(); continue }
            current += (r * cos(theta)) to (r * sin(theta))
        }
        flush()
        return pieces
    }

    private fun implicitDiffEvaluator(exprText: String, params: Map<String, Double>): (Double, Double) -> Double {
        val rel = MathText.relation(exprText)
        val diff = Expr.Add(listOf(rel.lhs, Expr.Neg(rel.rhs))).simplify()
        val vars = diff.variables().filter { it !in params.keys }
        if (vars.size != 2) throw MathFailure("隐式方程应恰含两个变量（x、y），当前：${vars.joinToString()}。")
        val names = vars.sorted()
        return { x, y ->
            val env = HashMap<String, Double>(params.size + 2)
            env.putAll(params)
            env[names[0]] = x; env[names[1]] = y
            diff.evalSafe(env) ?: Double.NaN
        }
    }

    fun implicitSegments(
        exprText: String,
        view: DoubleArray,
        params: Map<String, Double>,
        grid: Int = 80,
    ): List<Pair<Pair<Double, Double>, Pair<Double, Double>>> {
        val f = implicitDiffEvaluator(exprText, params)
        val nx = grid.coerceIn(20, 200); val ny = grid.coerceIn(20, 200)
        val values = Array(ny + 1) { j ->
            DoubleArray(nx + 1) { i ->
                val x = view[0] + (view[1] - view[0]) * i / nx
                val y = view[2] + (view[3] - view[2]) * j / ny
                f(x, y)
            }
        }
        val segments = mutableListOf<Pair<Pair<Double, Double>, Pair<Double, Double>>>()
        for (j in 0 until ny) for (i in 0 until nx) {
            val x0 = view[0] + (view[1] - view[0]) * i / nx; val x1 = view[0] + (view[1] - view[0]) * (i + 1) / nx
            val y0 = view[2] + (view[3] - view[2]) * j / ny; val y1 = view[2] + (view[3] - view[2]) * (j + 1) / ny
            val v00 = values[j][i]; val v10 = values[j][i + 1]; val v11 = values[j + 1][i + 1]; val v01 = values[j + 1][i]
            if (v00.isNaN() || v10.isNaN() || v11.isNaN() || v01.isNaN()) continue
            val crossings = mutableListOf<Pair<Double, Double>>()
            fun edge(va: Double, vb: Double, ax: Double, ay: Double, bx: Double, by: Double) {
                if ((va > 0 && vb < 0) || (va < 0 && vb > 0) || va == 0.0) {
                    val t = if (va == 0.0) 0.0 else va / (va - vb)
                    crossings += (ax + t * (bx - ax)) to (ay + t * (by - ay))
                }
            }
            edge(v00, v10, x0, y0, x1, y0)
            edge(v10, v11, x1, y0, x1, y1)
            edge(v11, v01, x1, y1, x0, y1)
            edge(v01, v00, x0, y1, x0, y0)
            when {
                crossings.size == 2 -> segments += crossings[0] to crossings[1]
                crossings.size == 4 -> {
                    segments += crossings[0] to crossings[1]
                    segments += crossings[2] to crossings[3]
                }
            }
        }
        return segments
    }

    fun inequalityMask(
        relationText: String,
        view: DoubleArray,
        params: Map<String, Double>,
        cols: Int = 64,
        rows: Int = 64,
    ): BooleanArray {
        val c = cols.coerceIn(16, 160); val r = rows.coerceIn(16, 160)
        val mask = BooleanArray(c * r)
        for (j in 0 until r) for (i in 0 until c) {
            val x = view[0] + (view[1] - view[0]) * (i + 0.5) / c
            val y = view[2] + (view[3] - view[2]) * (j + 0.5) / r
            mask[j * c + i] = relEvalWithParams(relationText, x, y, params)
        }
        return mask
    }

    private fun autoView(curves: List<PlotCurve>, params: Map<String, Double>, requested: DoubleArray?): DoubleArray {
        if (requested != null && requested.size == 4 && requested[0] < requested[1] && requested[2] < requested[3]) return requested
        var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        var any = false
        for (curve in curves) {
            when (curve.kind) {
                "explicit" -> {
                    val xMin = curve.range?.getOrNull(0) ?: -10.0; val xMax = curve.range?.getOrNull(1) ?: 10.0
                    minX = min(minX, xMin); maxX = max(maxX, xMax); any = true
                    val tempView = doubleArrayOf(xMin, xMax, -1e6, 1e6)
                    for (piece in sampleExplicit(curve, tempView, params, 500)) {
                        for ((x, y) in piece) {
                            if (y > -1e4 && y < 1e4) {
                                minY = min(minY, y); maxY = max(maxY, y); any = true
                            }
                        }
                    }
                }
                "parametric" -> {
                    for (piece in sampleParametric(curve, params, 500)) for ((x, y) in piece) {
                        minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y); any = true
                    }
                }
                "polar" -> {
                    for (piece in samplePolar(curve, params, 600)) for ((x, y) in piece) {
                        minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y); any = true
                    }
                }
                else -> {
                    minX = min(minX, -10.0); maxX = max(maxX, 10.0); minY = min(minY, -10.0); maxY = max(maxY, 10.0); any = true
                }
            }
        }
        if (!any) return doubleArrayOf(-10.0, 10.0, -10.0, 10.0)
        if (!minX.isFinite() || !maxX.isFinite() || maxX - minX < 1e-6) { minX = -10.0; maxX = 10.0 }
        if (!minY.isFinite() || !maxY.isFinite() || maxY - minY < 1e-6) { minY = -6.0; maxY = 6.0 }
        // 保证 x 轴可见（若函数值域包含 0 附近）
        if (minY > 0) minY = 0.0
        if (maxY < 0) maxY = 0.0
        val spanX = maxX - minX; val spanY = maxY - minY
        val padX = spanX * 0.12; val padY = spanY * 0.15
        return doubleArrayOf(minX - padX, maxX + padX, minY - padY, maxY + padY)
    }

    fun build(
        title: String,
        curvesInput: List<PlotCurve>,
        requestedView: DoubleArray?,
        params: Map<String, Double>,
        sliders: List<PlotSlider>,
        tangentRequests: List<Pair<Int, Double>>,
        shadingRequests: List<Triple<Int, Double, Double>>,
        computeFeatures: Boolean = true,
    ): PlotResult {
        if (curvesInput.isEmpty()) throw MathFailure("至少需要一条曲线。")
        if (curvesInput.size > 12) throw MathFailure("单次绘图最多支持 12 条曲线，避免画面与计算负担过重。")
        curvesInput.forEachIndexed { i, curve ->
            when (curve.kind) {
                "explicit" -> exprWithParams(curve.expr, curve.varName, params)
                "parametric" -> { exprWithParams(curve.xExpr, curve.varName, params); exprWithParams(curve.yExpr, curve.varName, params) }
                "polar" -> exprWithParams(curve.expr, curve.varName, params)
                "implicit" -> MathText.relation(curve.expr).let { if (it.op != "=") throw MathFailure("第 ${i + 1} 条隐式曲线需要等式。") }
                "inequality" -> MathText.relation(curve.expr)
                else -> throw MathFailure("不支持的曲线类型：${curve.kind}。支持 explicit、parametric、polar、implicit、inequality。")
            }
        }
        val view = autoView(curvesInput, params, requestedView)
        val warnings = mutableListOf<String>()
        val features = mutableListOf<PlotFeature>()
        if (computeFeatures) {
            curvesInput.forEachIndexed { index, curve ->
                if (curve.kind == "explicit" && features.size < 60) {
                    val expr = exprWithParams(curve.expr, curve.varName, params)
                    val xMin = curve.range?.getOrNull(0) ?: view[0]
                    val xMax = curve.range?.getOrNull(1) ?: view[1]
                    val roots = scanRoots({ x -> evalWithParams(expr, curve.varName, x, params) }, xMin, xMax, 900)
                    roots.take(8).forEach { x ->
                        val y = evalWithParams(expr, curve.varName, x, params)
                        if (y != null && abs(y) < 1e-4 * max(1.0, (view[3] - view[2]))) {
                            features += PlotFeature(roundFeature(x), 0.0, "x=${MathText.number(roundFeature(x))}", "root")
                        }
                    }
                    if (xMin <= 0.0 && 0.0 <= xMax) {
                        val y0 = evalWithParams(expr, curve.varName, 0.0, params)
                        if (y0 != null && y0.isFinite() && roots.none { abs(it) < 1e-6 }) {
                            features += PlotFeature(0.0, roundFeature(y0), "y=${MathText.number(roundFeature(y0))}", "yIntercept")
                        }
                    }
                    val dExpr = MathCalculusEngine.differentiate(expr, curve.varName).simplify()
                    val critical = scanRoots({ x -> evalWithParams(dExpr, curve.varName, x, params) }, xMin, xMax, 900)
                    critical.take(8).forEach { x ->
                        val y = evalWithParams(expr, curve.varName, x, params) ?: return@forEach
                        val left = evalWithParams(dExpr, curve.varName, x - 1e-4, params) ?: return@forEach
                        val right = evalWithParams(dExpr, curve.varName, x + 1e-4, params) ?: return@forEach
                        if (left * right < 0) {
                            val isMax = left > 0
                            features += PlotFeature(roundFeature(x), roundFeature(y), "${if (isMax) "极大" else "极小"} (${MathText.number(roundFeature(x))}, ${MathText.number(roundFeature(y))})", if (isMax) "maximum" else "minimum")
                        }
                    }
                    // 相邻显式曲线交点（只与后面的曲线配对，避免重复）
                    for (j in index + 1 until curvesInput.size) {
                        val other = curvesInput[j]
                        if (other.kind != "explicit") continue
                        val otherExpr = exprWithParams(other.expr, other.varName, params)
                        val overlapMin = max(xMin, other.range?.getOrNull(0) ?: view[0])
                        val overlapMax = min(xMax, other.range?.getOrNull(1) ?: view[1])
                        if (overlapMax <= overlapMin) continue
                        val intersections = scanRoots({ x ->
                            val a = evalWithParams(expr, curve.varName, x, params)
                            val b = evalWithParams(otherExpr, other.varName, x, params)
                            if (a == null || b == null) null else a - b
                        }, overlapMin, overlapMax, 900)
                        intersections.take(6).forEach { x ->
                            val y = evalWithParams(expr, curve.varName, x, params)
                            if (y != null && y.isFinite()) features += PlotFeature(roundFeature(x), roundFeature(y), "交点 (${MathText.number(roundFeature(x))}, ${MathText.number(roundFeature(y))})", "intersection")
                        }
                    }
                }
            }
        }
        val tangents = mutableListOf<PlotTangent>()
        for ((curveIndex, x0) in tangentRequests) {
            val curve = curvesInput.getOrNull(curveIndex) ?: throw MathFailure("切线请求引用了不存在的曲线下标 $curveIndex。")
            if (curve.kind != "explicit") throw MathFailure("切线仅支持显式函数曲线。")
            val expr = exprWithParams(curve.expr, curve.varName, params)
            val y0 = evalWithParams(expr, curve.varName, x0, params) ?: throw MathFailure("切点在 x=${MathText.number(x0)} 处无定义。")
            val d = MathCalculusEngine.differentiate(expr, curve.varName).simplify()
            val slope = evalWithParams(d, curve.varName, x0, params) ?: throw MathFailure("导数在 x=${MathText.number(x0)} 处无定义。")
            tangents += PlotTangent(curveIndex, x0, y0, slope)
        }
        val shading = mutableListOf<PlotShading>()
        for ((curveIndex, a, b) in shadingRequests) {
            val curve = curvesInput.getOrNull(curveIndex) ?: throw MathFailure("积分阴影引用了不存在的曲线下标 $curveIndex。")
            if (curve.kind != "explicit") throw MathFailure("积分阴影仅支持显式函数曲线。")
            if (b <= a) throw MathFailure("积分阴影需要区间 a < b。")
            val expr = exprWithParams(curve.expr, curve.varName, params)
            var sum = 0.0; var valid = true
            val n = 2000
            val h = (b - a) / n
            for (i in 0..n) {
                val x = a + i * h
                val y = evalWithParams(expr, curve.varName, x, params)
                if (y == null || !y.isFinite()) { valid = false; break }
                sum += (if (i == 0 || i == n) 1 else if (i % 2 == 0) 2 else 4) * y
            }
            if (!valid) { warnings += "积分区间 [${MathText.number(a)}, ${MathText.number(b)}] 内函数无定义，已跳过该阴影。"; continue }
            val area = sum * h / 3.0
            shading += PlotShading(curveIndex, a, b, area)
        }
        if (curvesInput.any { it.kind == "implicit" || it.kind == "inequality" }) {
            warnings += "隐函数与不等式区域按数值网格采样绘制（网格 80×80 与 64×64），局部细节可通过放大查看。"
        }
        val summaryParts = mutableListOf<String>()
        curvesInput.forEachIndexed { i, c ->
            val label = c.label.ifBlank {
                when (c.kind) {
                    "explicit" -> "f${i + 1}(${c.varName}) = ${c.expr}"
                    "parametric" -> "x=${c.xExpr}, y=${c.yExpr}"
                    "polar" -> "r(${c.varName}) = ${c.expr}"
                    "implicit" -> c.expr
                    else -> c.expr
                }
            }
            summaryParts += label
        }
        if (features.isNotEmpty()) summaryParts += "标出 ${features.size} 个特征点"
        if (tangents.isNotEmpty()) summaryParts += "切线斜率 ${tangents.joinToString("，") { MathText.number(it.slope) }}"
        if (shading.isNotEmpty()) summaryParts += "阴影面积 ${shading.joinToString("，") { MathText.number(it.area) }}"
        return PlotResult(
            title = title.ifBlank { "函数图象" },
            curves = curvesInput,
            view = view,
            params = params,
            sliders = sliders,
            features = features,
            shading = shading,
            tangents = tangents,
            warnings = warnings,
            summary = summaryParts.joinToString("；"),
        )
    }

    private fun roundFeature(v: Double): Double = Math.round(v * 1e6) / 1e6
}

object MathChartEngine {

    private val palette = listOf("#4DA3FF", "#7BD88F", "#FFB454", "#FF7A90", "#B18CFF", "#4DD8E6")

    fun build(
        kind: String,
        title: String,
        categoriesInput: List<String>,
        seriesInput: List<ChartSeries>,
        xLabel: String,
        yLabel: String,
        bins: Int = 8,
    ): ChartResult {
        val k = kind.lowercase()
        if (seriesInput.isEmpty()) throw MathFailure("至少需要一组数据 series。")
        seriesInput.forEach { s ->
            if (s.values.isEmpty()) throw MathFailure("数据序列 ${s.name} 不能为空。")
            s.values.forEach { if (!it.isFinite()) throw MathFailure("数据包含非有限数值。") }
        }
        val warnings = mutableListOf<String>()
        val insights = mutableListOf<String>()
        var categories = categoriesInput
        var series = seriesInput
        var histogramBinWidth: Double? = null
        var histogramBins: List<Double> = emptyList()
        when (k) {
            "pie" -> {
                if (seriesInput.size != 1) throw MathFailure("饼图只支持一组数据（各扇区数值）。")
                if (seriesInput[0].values.any { it < 0 }) throw MathFailure("饼图数值不能为负。")
                if (categories.isEmpty()) categories = seriesInput[0].values.indices.map { "项目${it + 1}" }
                if (categories.size != seriesInput[0].values.size) throw MathFailure("饼图 categories 数量必须与数值个数一致。")
            }
            "bar", "line", "area", "scatter" -> {
                val count = seriesInput[0].values.size
                seriesInput.forEach { if (it.values.size != count) throw MathFailure("所有数据序列长度必须一致（${it.name} 长度为 ${it.values.size}，应为 $count）。") }
                if (categories.isEmpty()) categories = (1..count).map { it.toString() }
                if (categories.size != count) throw MathFailure("categories 数量（${categories.size}）必须等于数据点数量（$count）。")
                if (k == "scatter" && seriesInput.size > 1) warnings += "散点图当前按类别序号作为 x 坐标绘制。"
            }
            "histogram" -> {
                if (seriesInput.size != 1) throw MathFailure("直方图只支持一组原始数据。")
                val data = seriesInput[0].values
                val n = bins.coerceIn(3, 30)
                val minV = data.min(); val maxV = data.max()
                if (abs(maxV - minV) < 1e-12) throw MathFailure("直方图数据全部相同，无法分箱。")
                val width = (maxV - minV) / n
                val counts = IntArray(n)
                data.forEach { v -> counts[((v - minV) / width).toInt().coerceIn(0, n - 1)]++ }
                histogramBinWidth = width
                histogramBins = (0 until n).map { minV + width * it } + maxV
                categories = (0 until n).map { "[${MathText.number(minV + width * it)}, ${MathText.number(minV + width * (it + 1))})" }
                series = listOf(ChartSeries("频数", counts.map { it.toDouble() }))
            }
            else -> throw MathFailure("不支持的图表类型：$kind。支持 bar、line、pie、scatter、area、histogram。")
        }
        // 洞察
        if (series.isNotEmpty()) {
            val primary = series[0].values
            val maxV = primary.max(); val minV = primary.min()
            val maxIndex = primary.indexOf(maxV); val minIndex = primary.indexOf(minV)
            if (k != "histogram") {
                if (maxIndex < categories.size) insights += "最大值 ${MathText.number(maxV)} 出现在「${categories[maxIndex]}」"
                if (minIndex < categories.size && minIndex != maxIndex) insights += "最小值 ${MathText.number(minV)} 出现在「${categories[minIndex]}」"
            }
            if (k == "pie") {
                val total = primary.sum().takeIf { it > 0 } ?: throw MathFailure("饼图数据总和必须大于 0。")
                insights += "总和 = ${MathText.number(total)}；占比最高：${categories[primary.indexOf(primary.max())]}（${MathText.number(primary.max() / total * 100)}%）"
            } else if (series.size == 1) {
                val mean = primary.average()
                insights += "平均值 = ${MathText.number(mean)}"
            }
            if (k == "line" || k == "area" || series.size == 1) {
                val desc = MathStatsEngine.describe(primary.toDoubleArray())
                insights += "中位数 ${MathText.number(desc.median)}，极差 ${MathText.number(desc.maximum - desc.minimum)}"
            }
        }
        if (series.size > 1) {
            val n = series[0].values.size
            if (n >= 2) {
                for (i in 0 until series.size - 1) {
                    runCatching { MathStatsEngine.correlation(series[i].values.toDoubleArray(), series[i + 1].values.toDoubleArray()) }
                        .onSuccess { (r, _) -> insights += "${series[i].name} 与 ${series[i + 1].name} 相关系数 r = ${MathText.number(r)}" }
                }
            }
        }
        insights += "配色方案：" + palette.take(series.size).joinToString("、")
        val summary = "${title.ifBlank { "数据图表" }}（$k）：${series.size} 个序列，${categories.size} 个分类；" + insights.take(3).joinToString("；")
        return ChartResult(k, title, categories, series, xLabel, yLabel, summary, insights, warnings, histogramBinWidth, histogramBins)
    }
}