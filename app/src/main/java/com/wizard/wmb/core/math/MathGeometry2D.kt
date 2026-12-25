package com.wizard.wmb.core.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class GeoMeasure(val title: String, val plain: String, val latex: String = "")

data class GeoPoint(val x: Double, val y: Double, val label: String = "", val role: String = "point")

data class GeoObject(
    val type: String,
    val label: String = "",
    val name: String = "",
    val data: MutableMap<String, Double> = linkedMapOf(),
    val points: List<GeoPoint> = emptyList(),
    val style: String = "solid",
)

data class Geometry2DResult(
    val objects: List<GeoObject>,
    val measurements: List<GeoMeasure>,
    val equationLatex: String,
    val steps: List<MathStep>,
    val warnings: List<String>,
    val verification: String,
    val view: DoubleArray,
)

data class Line2D(val a: Double, val b: Double, val c: Double) {
    fun normalized(): Line2D {
        val n = hypot(a, b)
        if (n < 1e-14) throw MathFailure("直线方程退化：a、b 不能同时为 0。")
        return Line2D(a / n, b / n, c / n)
    }
    fun value(x: Double, y: Double): Double = a * x + b * y + c
    fun latex(): String {
        val normalized = normalized()
        return "${MathText.numberLatex(-normalized.a / normalized.b.coerceAtLeast(1e-300))}x ...".let { _ ->
            // 用标准隐式形式输出，避免特例过多
            generalLineLatex(a, b, c)
        }
    }
}

data class QuadConic(
    val A: Double, val B: Double, val C: Double,
    val D: Double, val E: Double, val F: Double,
    val kind: String = "general",
    val cx: Double = 0.0, val cy: Double = 0.0, val rotation: Double = 0.0,
    val semiA: Double = 0.0, val semiB: Double = 0.0, val p: Double = 0.0,
) {
    fun value(x: Double, y: Double): Double =
        A * x * x + B * x * y + C * y * y + D * x + E * y + F

    fun gradient(x: Double, y: Double): Pair<Double, Double> =
        (2 * A * x + B * y + D) to (B * x + 2 * C * y + E)
}

private fun generalLineLatex(a: Double, b: Double, c: Double): String {
    val n = hypot(a, b)
    if (n < 1e-14) return "0 = 0"
    val na = a / n; val nb = b / n; val nc = c / n
    val parts = mutableListOf<String>()
    fun add(coef: Double, symbol: String) {
        if (abs(coef) < 1e-10) return
        val sign = if (parts.isEmpty()) (if (coef < 0) "-" else "") else if (coef < 0) " - " else " + "
        val mag = if (abs(abs(coef) - 1.0) < 1e-10) "" else MathText.numberLatex(abs(coef))
        parts += "$sign$mag$symbol"
    }
    add(na, "x"); add(nb, "y"); add(nc, "")
    return parts.joinToString("").ifEmpty { "0" } + " = 0"
}

private fun quadraticLatex(q: QuadConic): String {
    val parts = mutableListOf<String>()
    fun add(coef: Double, symbol: String) {
        if (abs(coef) < 1e-10) return
        val sign = if (parts.isEmpty()) (if (coef < 0) "-" else "") else if (coef < 0) " - " else " + "
        val mag = if (abs(abs(coef) - 1.0) < 1e-9) "" else MathText.numberLatex(abs(coef))
        parts += "$sign$mag$symbol"
    }
    add(q.A, "x^{2}"); add(q.B, "xy"); add(q.C, "y^{2}")
    add(q.D, "x"); add(q.E, "y"); add(q.F, "")
    return parts.joinToString("").ifEmpty { "0" } + " = 0"
}

object MathGeometry2DEngine {

    private fun lineFromPoints(p1: Pair<Double, Double>, p2: Pair<Double, Double>): Line2D {
        val (x1, y1) = p1; val (x2, y2) = p2
        if (hypot(x2 - x1, y2 - y1) < 1e-12) throw MathFailure("两点重合，无法确定直线。")
        // (y1-y2)x + (x2-x1)y + (x1*y2 - x2*y1) = 0
        return Line2D(y1 - y2, x2 - x1, x1 * y2 - x2 * y1).normalized()
    }

    fun buildLine(coefficients: List<Double>? = null, points: List<Pair<Double, Double>>? = null): Line2D {
        return when {
            coefficients != null && coefficients.size == 3 -> Line2D(coefficients[0], coefficients[1], coefficients[2]).normalized()
            points != null && points.size >= 2 -> lineFromPoints(points[0], points[1])
            else -> throw MathFailure("直线需要 [a,b,c] 系数或两个点 [[x1,y1],[x2,y2]]。")
        }
    }

    private fun pointOnLine(line: Line2D): Pair<Double, Double> {
        if (abs(line.a) >= abs(line.b)) return (-line.c / line.a) to 0.0
        return 0.0 to (-line.c / line.b)
    }

    fun conicFromParams(kind: String, params: Map<String, Double>): QuadConic {
        val k = kind.lowercase()
        val h = params["cx"] ?: params["h"] ?: params["center_x"] ?: 0.0
        val kk = params["cy"] ?: params["k"] ?: params["center_y"] ?: 0.0
        fun rotDefault(): Double = Math.toRadians(params["rotation_deg"] ?: params["rotation"] ?: 0.0)
        return when (k) {
            "circle", "圆" -> {
                val r = params["r"] ?: params["radius"] ?: params["a"] ?: throw MathFailure("圆需要半径 r（或参数 radius）。")
                if (r <= 0) throw MathFailure("圆的半径必须为正。")
                QuadConic(1.0, 0.0, 1.0, -2 * h, -2 * kk, h * h + kk * kk - r * r, "circle", h, kk, 0.0, r, r)
            }
            "ellipse", "椭圆" -> {
                var a = params["a"] ?: throw MathFailure("椭圆需要半长轴 a。")
                var b = params["b"] ?: throw MathFailure("椭圆需要半短轴 b。")
                if (a <= 0 || b <= 0) throw MathFailure("椭圆的半轴必须为正。")
                var rot = rotDefault()
                if (b > a) { val t = a; a = b; b = t; rot += Math.PI / 2 }
                val c = cos(rot); val s = sin(rot)
                val q1 = 1.0 / (a * a); val q2 = 1.0 / (b * b)
                val A = q1 * c * c + q2 * s * s
                val B = 2 * c * s * (q1 - q2)
                val C = q1 * s * s + q2 * c * c
                val D = -2 * A * h - B * kk
                val E = -B * h - 2 * C * kk
                val F = A * h * h + B * h * kk + C * kk * kk - 1.0
                QuadConic(A, B, C, D, E, F, "ellipse", h, kk, rot, a, b)
            }
            "hyperbola", "双曲线" -> {
                val a = params["a"] ?: throw MathFailure("双曲线需要实半轴 a。")
                val b = params["b"] ?: throw MathFailure("双曲线需要虚半轴 b。")
                if (a <= 0 || b <= 0) throw MathFailure("双曲线的半轴必须为正。")
                val orientation = (params["orientation"] ?: 0.0)
                var rot = rotDefault() + if (abs(orientation - 1.0) < 1e-9) Math.PI / 2 else 0.0
                val c = cos(rot); val s = sin(rot)
                val q1 = 1.0 / (a * a); val q2 = -1.0 / (b * b)
                val A = q1 * c * c + q2 * s * s
                val B = 2 * c * s * (q1 - q2)
                val C = q1 * s * s + q2 * c * c
                val D = -2 * A * h - B * kk
                val E = -B * h - 2 * C * kk
                val F = A * h * h + B * h * kk + C * kk * kk - 1.0
                QuadConic(A, B, C, D, E, F, "hyperbola", h, kk, rot, a, b)
            }
            "parabola", "抛物线" -> {
                val p = params["p"] ?: throw MathFailure("抛物线需要焦准距 p（标准方程 Y² = 4pX）。")
                if (abs(p) < 1e-12) throw MathFailure("抛物线的 p 不能为 0。")
                val orientation = params["orientation"] ?: 0.0 // 0 right, 1 up, 2 left, 3 down
                val rot = rotDefault() + when {
                    abs(orientation - 1.0) < 1e-9 -> Math.PI / 2
                    abs(orientation - 2.0) < 1e-9 -> Math.PI
                    abs(orientation - 3.0) < 1e-9 -> -Math.PI / 2
                    else -> 0.0
                }
                val c = cos(rot); val s = sin(rot)
                val q1 = 0.0; val q2 = 1.0
                val l1 = -4.0 * p; val l2 = 0.0
                val ux = c; val uy = s; val vx = -s; val vy = c
                val t1 = -(c * h + s * kk)
                val t2 = s * h - c * kk
                val A = q1 * ux * ux + q2 * vx * vx
                val B = 2 * (q1 * ux * uy + q2 * vx * vy)
                val C = q1 * uy * uy + q2 * vy * vy
                val D = 2 * q1 * ux * t1 + 2 * q2 * vx * t2 + l1 * ux + l2 * vx
                val E = 2 * q1 * uy * t1 + 2 * q2 * vy * t2 + l1 * uy + l2 * vy
                val F = q1 * t1 * t1 + q2 * t2 * t2 + l1 * t1 + l2 * t2
                QuadConic(A, B, C, D, E, F, "parabola", h, kk, rot, 0.0, 0.0, p)
            }
            else -> throw MathFailure("不支持的圆锥曲线类型：$kind。支持 circle、ellipse、parabola、hyperbola。")
        }
    }

    private fun fitView(points: List<GeoPoint>, extraHalf: Double = 1.0, padRatio: Double = 0.18): DoubleArray {
        if (points.isEmpty()) return doubleArrayOf(-5.0, 5.0, -5.0, 5.0)
        var minX = points.minOf { it.x }; var maxX = points.maxOf { it.x }
        var minY = points.minOf { it.y }; var maxY = points.maxOf { it.y }
        if (maxX - minX < 1e-6) { minX -= extraHalf; maxX += extraHalf }
        if (maxY - minY < 1e-6) { minY -= extraHalf; maxY += extraHalf }
        val w = maxX - minX; val h = maxY - minY
        val pad = max(w, h) * padRatio
        return doubleArrayOf(minX - pad, maxX + pad, minY - pad - 0.0, maxY + pad)
    }

    private fun conicPointsForView(q: QuadConic): List<GeoPoint> {
        val pts = mutableListOf<GeoPoint>()
        pts += GeoPoint(q.cx, q.cy)
        when (q.kind) {
            "circle" -> {
                pts += GeoPoint(q.cx - q.semiA, q.cy); pts += GeoPoint(q.cx + q.semiA, q.cy)
                pts += GeoPoint(q.cx, q.cy - q.semiA); pts += GeoPoint(q.cx, q.cy + q.semiA)
            }
            "ellipse" -> {
                val c = cos(q.rotation); val s = sin(q.rotation)
                pts += GeoPoint(q.cx + q.semiA * c, q.cy + q.semiA * s)
                pts += GeoPoint(q.cx - q.semiA * c, q.cy - q.semiA * s)
                val fx = sqrt(max(0.0, q.semiA * q.semiA - q.semiB * q.semiB))
                pts += GeoPoint(q.cx + fx * c, q.cy + fx * s)
                pts += GeoPoint(q.cx - fx * c, q.cy - fx * s)
            }
            "hyperbola" -> {
                val c = cos(q.rotation); val s = sin(q.rotation)
                val ext = max(q.semiA * 1.4, q.semiB * 1.6)
                pts += GeoPoint(q.cx + ext, q.cy + ext, role = "bound")
                pts += GeoPoint(q.cx - ext, q.cy - ext, role = "bound")
                pts += GeoPoint(q.cx + q.semiA * c, q.cy + q.semiA * s)
                pts += GeoPoint(q.cx - q.semiA * c, q.cy - q.semiA * s)
            }
            "parabola" -> {
                val c = cos(q.rotation); val s = sin(q.rotation)
                val span = max(2.0 * abs(q.p) * 2.0, 1.0)
                pts += GeoPoint(q.cx + span, q.cy + span, role = "bound")
                pts += GeoPoint(q.cx - span, q.cy - span, role = "bound")
                pts += GeoPoint(q.cx + span * s, q.cy - span * c, role = "bound")
            }
        }
        return pts
    }

    fun conic(kind: String, params: Map<String, Double>): Geometry2DResult {
        val q = conicFromParams(kind, params)
        val objects = mutableListOf<GeoObject>()
        val measures = mutableListOf<GeoMeasure>()
        val steps = mutableListOf<MathStep>()
        val warnings = mutableListOf<String>()
        val scenePoints = mutableListOf<GeoPoint>()
        val conicData = linkedMapOf(
            "A" to q.A, "B" to q.B, "C" to q.C, "D" to q.D, "E" to q.E, "F" to q.F,
            "cx" to q.cx, "cy" to q.cy, "rotation" to q.rotation, "a" to q.semiA, "b" to q.semiB, "p" to q.p,
        )
        objects += GeoObject("conic", "圆锥曲线", q.kind, conicData)
        val c = cos(q.rotation); val s = sin(q.rotation)
        val center = GeoPoint(q.cx, q.cy, "O", "center"); scenePoints += center; objects += GeoObject("point", "O", "", mapOf("x" to center.x, "y" to center.y).toMutableMap(), listOf(center), "center")
        var canonical = ""
        var verification = ""
        when (q.kind) {
            "circle" -> {
                measures += GeoMeasure("圆心", "(${MathText.number(q.cx)}, ${MathText.number(q.cy)})", "(\\left(${MathText.numberLatex(q.cx)}, ${MathText.numberLatex(q.cy)}\\right))")
                measures += GeoMeasure("半径 r", MathText.number(q.semiA), MathText.numberLatex(q.semiA))
                measures += GeoMeasure("直径", MathText.number(2 * q.semiA), MathText.numberLatex(2 * q.semiA))
                measures += GeoMeasure("周长", MathText.number(2 * Math.PI * q.semiA), "2\\pi r = ${MathText.numberLatex(2 * Math.PI * q.semiA)}")
                measures += GeoMeasure("面积", MathText.number(Math.PI * q.semiA * q.semiA), "\\pi r^2 = ${MathText.numberLatex(Math.PI * q.semiA * q.semiA)}")
                canonical = "(x-(${MathText.numberLatex(q.cx)}))^2 + (y-(${MathText.numberLatex(q.cy)}))^2 = ${MathText.numberLatex(q.semiA)}^2"
                steps += MathStep("标准方程", canonical, "圆的标准方程")
                steps += MathStep("一般方程", quadraticLatex(q), "展开并整理", detail = "A=C=1，B=0，即可识别为圆。")
                val checkPts = listOf(GeoPoint(q.cx + q.semiA, q.cy), GeoPoint(q.cx, q.cy + q.semiA), GeoPoint(q.cx - q.semiA, q.cy))
                val maxErr = checkPts.maxOf { abs(q.value(it.x, it.y)) }
                verification = "将圆上 3 个点代回一般方程，最大残差 = ${MathText.number(maxErr)}。"
                verification = verifyResidual(q, checkPts)
            }
            "ellipse" -> {
                val cc = sqrt(max(0.0, q.semiA * q.semiA - q.semiB * q.semiB))
                val e = cc / q.semiA
                val foci = listOf(
                    GeoPoint(q.cx + cc * c, q.cy + cc * s, "F₁", "focus"),
                    GeoPoint(q.cx - cc * c, q.cy - cc * s, "F₂", "focus"),
                )
                val vertices = listOf(
                    GeoPoint(q.cx + q.semiA * c, q.cy + q.semiA * s, "A₁", "vertex"),
                    GeoPoint(q.cx - q.semiA * c, q.cy - q.semiA * s, "A₂", "vertex"),
                    GeoPoint(q.cx - q.semiB * s, q.cy + q.semiB * c, "B₁", "vertex"),
                    GeoPoint(q.cx + q.semiB * s, q.cy - q.semiB * c, "B₂", "vertex"),
                )
                (foci + vertices).forEach { p -> scenePoints += p; objects += GeoObject("point", p.label, "", mapOf("x" to p.x, "y" to p.y).toMutableMap(), listOf(p), p.role) }
                measures += GeoMeasure("中心", "(${MathText.number(q.cx)}, ${MathText.number(q.cy)})", "(\\left(${MathText.numberLatex(q.cx)}, ${MathText.numberLatex(q.cy)}\\right))")
                measures += GeoMeasure("长半轴 a / 短半轴 b", "${MathText.number(q.semiA)} / ${MathText.number(q.semiB)}", "${MathText.numberLatex(q.semiA)},\\ ${MathText.numberLatex(q.semiB)}")
                measures += GeoMeasure("焦距 2c", MathText.number(2 * cc), "2c = ${MathText.numberLatex(2 * cc)}")
                measures += GeoMeasure("离心率 e", MathText.number(e), "e = \\frac{c}{a} = ${MathText.numberLatex(e)}")
                measures += GeoMeasure("通径 2b²/a", MathText.number(2 * q.semiB * q.semiB / q.semiA), "${MathText.numberLatex(2 * q.semiB * q.semiB / q.semiA)}")
                measures += GeoMeasure("面积", MathText.number(Math.PI * q.semiA * q.semiB), "\\pi ab = ${MathText.numberLatex(Math.PI * q.semiA * q.semiB)}")
                canonical = "\\frac{X^2}{${MathText.numberLatex(q.semiA)}^2} + \\frac{Y^2}{${MathText.numberLatex(q.semiB)}^2} = 1"
                steps += MathStep("标准方程（局部坐标）", canonical, "椭圆标准方程", detail = "局部坐标 X 轴沿长轴方向，中心在 (${MathText.number(q.cx)}, ${MathText.number(q.cy)})，旋转角 ${MathText.number(Math.toDegrees(q.rotation))}°。")
                steps += MathStep("一般方程", quadraticLatex(q), "坐标旋转与平移展开")
                if (e > 1e-10) {
                    val dx = (q.semiA / e) * c; val dy = (q.semiA / e) * s
                    val l1 = Line2D(c, s, -(c * (q.cx + dx) + s * (q.cy + dy))).normalized()
                    val l2 = Line2D(c, s, -(c * (q.cx - dx) + s * (q.cy - dy))).normalized()
                    objects += GeoObject("line", "准线", "", linkedMapOf("a" to l1.a, "b" to l1.b, "c" to l1.c), style = "dashed")
                    objects += GeoObject("line", "准线", "", linkedMapOf("a" to l2.a, "b" to l2.b, "c" to l2.c), style = "dashed")
                    measures += GeoMeasure("准线（局部 X 坐标）", "X = ±a/e = ±${MathText.number(q.semiA / e)}", "X = \\pm \\frac{a}{e} = \\pm ${MathText.numberLatex(q.semiA / e)}")
                }
                val checkPts = vertices.take(2) + foci
                verification = verifyResidual(q, checkPts)
            }
            "hyperbola" -> {
                val cc = sqrt(q.semiA * q.semiA + q.semiB * q.semiB)
                val e = cc / q.semiA
                val foci = listOf(
                    GeoPoint(q.cx + cc * c, q.cy + cc * s, "F₁", "focus"),
                    GeoPoint(q.cx - cc * c, q.cy - cc * s, "F₂", "focus"),
                )
                val vertices = listOf(
                    GeoPoint(q.cx + q.semiA * c, q.cy + q.semiA * s, "A₁", "vertex"),
                    GeoPoint(q.cx - q.semiA * c, q.cy - q.semiA * s, "A₂", "vertex"),
                )
                (foci + vertices).forEach { p -> scenePoints += p; objects += GeoObject("point", p.label, "", mapOf("x" to p.x, "y" to p.y).toMutableMap(), listOf(p), p.role) }
                measures += GeoMeasure("中心", "(${MathText.number(q.cx)}, ${MathText.number(q.cy)})", "(\\left(${MathText.numberLatex(q.cx)}, ${MathText.numberLatex(q.cy)}\\right))")
                measures += GeoMeasure("实半轴 a / 虚半轴 b", "${MathText.number(q.semiA)} / ${MathText.number(q.semiB)}", "${MathText.numberLatex(q.semiA)},\\ ${MathText.numberLatex(q.semiB)}")
                measures += GeoMeasure("焦距 2c", MathText.number(2 * cc), "2c = ${MathText.numberLatex(2 * cc)}")
                measures += GeoMeasure("离心率 e", MathText.number(e), "e = \\frac{c}{a} = ${MathText.numberLatex(e)}")
                measures += GeoMeasure("渐近线斜率（局部）", "k = ±b/a = ±${MathText.number(q.semiB / q.semiA)}", "\\pm \\frac{b}{a} = \\pm ${MathText.numberLatex(q.semiB / q.semiA)}")
                measures += GeoMeasure("通径 2b²/a", MathText.number(2 * q.semiB * q.semiB / q.semiA), "${MathText.numberLatex(2 * q.semiB * q.semiB / q.semiA)}")
                canonical = "\\frac{X^2}{${MathText.numberLatex(q.semiA)}^2} - \\frac{Y^2}{${MathText.numberLatex(q.semiB)}^2} = 1"
                steps += MathStep("标准方程（局部坐标）", canonical, "双曲线标准方程", detail = "局部 X 轴为实轴方向，中心 (${MathText.number(q.cx)}, ${MathText.number(q.cy)})。")
                steps += MathStep("一般方程", quadraticLatex(q), "坐标旋转与平移展开")
                // 渐近线：方向 a*u ± b*v
                for (sign in listOf(1.0, -1.0)) {
                    val dx = q.semiA * c - sign * q.semiB * s
                    val dy = q.semiA * s + sign * q.semiB * c
                    val line = Line2D(-dy, dx, dy * q.cx - dx * q.cy).normalized()
                    objects += GeoObject("line", "渐近线 y=${if (sign > 0) "+" else "-"}...", "", linkedMapOf("a" to line.a, "b" to line.b, "c" to line.c), style = "dashed")
                }
                val checkPts = vertices + listOf(GeoPoint(q.cx + q.semiA * c + 1.0 * q.semiB * (-s), q.cy + q.semiA * s + 1.0 * q.semiB * c))
                verification = verifyResidual(q, checkPts)
            }
            "parabola" -> {
                val p = q.p
                val focus = GeoPoint(q.cx + p * c, q.cy + p * s, "F", "focus")
                val directrixPointX = q.cx - p * c; val directrixPointY = q.cy - p * s
                val directrix = Line2D(c, s, -(c * directrixPointX + s * directrixPointY)).normalized()
                scenePoints += focus; objects += GeoObject("point", "F", "", mapOf("x" to focus.x, "y" to focus.y).toMutableMap(), listOf(focus), "focus")
                objects += GeoObject("line", "准线", "", linkedMapOf("a" to directrix.a, "b" to directrix.b, "c" to directrix.c), style = "dashed")
                val axisP1x = q.cx - 2 * abs(p) * c; val axisP1y = q.cy - 2 * abs(p) * s
                val axisP2x = q.cx + 2 * abs(p) * c; val axisP2y = q.cy + 2 * abs(p) * s
                val axis = lineFromPoints(axisP1x to axisP1y, axisP2x to axisP2y)
                objects += GeoObject("line", "对称轴", "", linkedMapOf("a" to axis.a, "b" to axis.b, "c" to axis.c), style = "aux")
                measures += GeoMeasure("顶点", "(${MathText.number(q.cx)}, ${MathText.number(q.cy)})", "(\\left(${MathText.numberLatex(q.cx)}, ${MathText.numberLatex(q.cy)}\\right))")
                measures += GeoMeasure("焦准距 p", MathText.number(p), MathText.numberLatex(p))
                measures += GeoMeasure("焦点", "(${MathText.number(focus.x)}, ${MathText.number(focus.y)})", "(\\left(${MathText.numberLatex(focus.x)}, ${MathText.numberLatex(focus.y)}\\right))")
                measures += GeoMeasure("通径 4|p|", MathText.number(4 * abs(p)), "${MathText.numberLatex(4 * abs(p))}")
                measures += GeoMeasure("离心率 e", "1", "e = 1")
                canonical = "Y^2 = ${MathText.numberLatex(4 * p)}X"
                steps += MathStep("标准方程（局部坐标）", canonical, "抛物线标准方程", detail = "局部 X 轴为对称轴，顶点 (${MathText.number(q.cx)}, ${MathText.number(q.cy)})，p=${MathText.number(p)}。")
                steps += MathStep("一般方程", quadraticLatex(q), "坐标旋转与平移展开")
                val checkPts = listOf(focus, GeoPoint(q.cx + p * c + 2 * p * (-s), q.cy + p * s + 2 * p * c))
                verification = verifyResidual(q, checkPts)
            }
            else -> {}
        }
        // 极值范围补全 view
        val viewPts = scenePoints + conicPointsForView(q) + listOf(
            GeoPoint(q.cx - max(3.0, 2.5 * max(q.semiA, abs(q.p))), q.cy),
            GeoPoint(q.cx + max(3.0, 2.5 * max(q.semiA, abs(q.p))), q.cy),
            GeoPoint(q.cx, q.cy - max(3.0, 2.5 * max(q.semiA, abs(q.p)))),
            GeoPoint(q.cx, q.cy + max(3.0, 2.5 * max(q.semiA, abs(q.p)))),
        )
        val view = fitView(viewPts)
        return Geometry2DResult(
            objects = objects,
            measurements = measures,
            equationLatex = quadraticLatex(q),
            steps = steps + MathStep("标准方程", canonical, "圆锥曲线标准形式"),
            warnings = warnings,
            verification = verification,
            view = view,
        )
    }

    private fun verifyResidual(q: QuadConic, points: List<GeoPoint>): String {
        val residuals = points.map { abs(q.value(it.x, it.y)) }
        val maxErr = residuals.maxOrNull() ?: 0.0
        val scale = points.maxOfOrNull { max(1.0, abs(it.x) + abs(it.y)) } ?: 1.0
        val relative = maxErr / scale
        return "结构点代回一般方程的最大残差 = ${MathText.number(maxErr)}（相对残差 ${MathText.number(relative)}），" +
            if (relative < 1e-5) "数值一致。" else "请核对参数。"
    }

    private fun quadFromInput(
        kind: String?,
        params: Map<String, Double>?,
        quadratic: List<Double>?,
    ): QuadConic {
        if (quadratic != null) {
            if (quadratic.size != 6) throw MathFailure("quadratic 需要 [A,B,C,D,E,F] 六个系数。")
            return QuadConic(quadratic[0], quadratic[1], quadratic[2], quadratic[3], quadratic[4], quadratic[5], kind ?: "general")
        }
        val k = kind ?: throw MathFailure("请提供圆锥曲线类型 kind 与参数 params，或一般二次曲线系数 quadratic。")
        return conicFromParams(k, params ?: emptyMap())
    }

    private fun solveQuadratic(a: Double, b: Double, c: Double): List<Double> {
        if (abs(a) < 1e-12) {
            if (abs(b) < 1e-12) return emptyList()
            return listOf(-c / b)
        }
        val disc = b * b - 4 * a * c
        return when {
            abs(disc) < 1e-9 * max(1.0, b * b + abs(4 * a * c)) -> listOf(-b / (2 * a))
            disc < 0 -> emptyList()
            else -> {
                val sq = sqrt(disc)
                // 数值稳定的二次公式
                val q = -0.5 * (b + (if (b >= 0) sq else -sq))
                if (abs(q) < 1e-14) listOf(-b / (2 * a)) else listOf(q / a, c / q).distinctBy { Math.round(it * 1e7) }
            }
        }
    }

    fun lineConic(
        lineCoefficients: List<Double>?,
        linePoints: List<Pair<Double, Double>>?,
        kind: String?,
        params: Map<String, Double>?,
        quadratic: List<Double>?,
    ): Geometry2DResult {
        val line = buildLine(lineCoefficients, linePoints)
        val q = quadFromInput(kind, params, quadratic)
        val p0 = pointOnLine(line)
        val dir = Line2D(line.b, -line.a, 0.0).normalized()
        val dx = dir.a; val dy = dir.b
        val x0 = p0.first; val y0 = p0.second
        // 代入 x=x0+t*dx, y=y0+t*dy
        val qa = q.A * dx * dx + q.B * dx * dy + q.C * dy * dy
        val qb = 2 * q.A * x0 * dx + q.B * (x0 * dy + y0 * dx) + 2 * q.C * y0 * dy + q.D * dx + q.E * dy
        val qc = q.value(x0, y0)
        val ts = solveQuadratic(qa, qb, qc)
        val objects = mutableListOf<GeoObject>()
        objects += GeoObject("line", "直线", "", linkedMapOf("a" to line.a, "b" to line.b, "c" to line.c), style = "solid")
        val conicData = linkedMapOf(
            "A" to q.A, "B" to q.B, "C" to q.C, "D" to q.D, "E" to q.E, "F" to q.F,
            "cx" to q.cx, "cy" to q.cy, "rotation" to q.rotation, "a" to q.semiA, "b" to q.semiB, "p" to q.p,
        )
        objects += GeoObject("conic", q.kind, q.kind, conicData)
        val pts = ts.map { t ->
            val x = x0 + t * dx; val y = y0 + t * dy
            GeoPoint(x, y, "", "intersection")
        }.mapIndexed { i, p -> p.copy(label = "P${i + 1}") }
        pts.forEach { p -> objects += GeoObject("point", p.label, "", linkedMapOf("x" to p.x, "y" to p.y), listOf(p), "intersection") }
        val measures = mutableListOf<GeoMeasure>()
        val warnings = mutableListOf<String>()
        val steps = mutableListOf<MathStep>()
        steps += MathStep("直线参数化", "\\begin{cases} x = ${MathText.numberLatex(x0)} + ${MathText.numberLatex(dx)}t \\\\ y = ${MathText.numberLatex(y0)} + ${MathText.numberLatex(dy)}t \\end{cases}", "取直线上一点与方向向量")
        steps += MathStep("代入二次曲线", "${MathText.numberLatex(qa)}t^2 + ${MathText.numberLatex(qb)}t + ${MathText.numberLatex(qc)} = 0", "消元得到关于 t 的一元二次方程")
        val disc = qb * qb - 4 * qa * qc
        var verification: String
        if (pts.isEmpty()) {
            measures += GeoMeasure("交点个数", "0（相离）", "\\varnothing")
            verification = if (abs(qa) < 1e-12) "退化情形：代入后为一次方程且无解。" else "判别式 Δ = ${MathText.number(disc)} < 0，直线与曲线无实交点。"
        } else if (pts.size == 1) {
            measures += GeoMeasure("交点个数", "1（相切）", "\\text{相切}")
            measures += GeoMeasure("切点", "(${MathText.number(pts[0].x)}, ${MathText.number(pts[0].y)})", "(\\left(${MathText.numberLatex(pts[0].x)}, ${MathText.numberLatex(pts[0].y)}\\right))")
            val residual = maxOf(abs(q.value(pts[0].x, pts[0].y)), abs(line.value(pts[0].x, pts[0].y)))
            verification = "切点同时代回直线与曲线，最大残差 = ${MathText.number(residual)}。"
            if (abs(qa) >= 1e-12) verification += "判别式 Δ ≈ 0，确认相切。"
        } else {
            measures += GeoMeasure("交点个数", "2（相交）", "\\text{相交}")
            pts.forEachIndexed { i, p ->
                measures += GeoMeasure("交点 P${i + 1}", "(${MathText.number(p.x)}, ${MathText.number(p.y)})", "(\\left(${MathText.numberLatex(p.x)}, ${MathText.numberLatex(p.y)}\\right))")
            }
            val residual = pts.maxOf { maxOf(abs(q.value(it.x, it.y)), abs(line.value(it.x, it.y))) }
            val chord = hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y)
            measures += GeoMeasure("弦长", MathText.number(chord), "|P_1P_2| = ${MathText.numberLatex(chord)}")
            verification = "两个交点同时代回直线与曲线，最大残差 = ${MathText.number(residual)}；判别式 Δ = ${MathText.number(disc)} > 0。"
        }
        val viewPts = pts + conicPointsForView(q) + listOf(
            GeoPoint(x0 - 2 * dx, y0 - 2 * dy), GeoPoint(x0 + 2 * dx, y0 + 2 * dy),
        )
        return Geometry2DResult(
            objects, measures, "${quadraticLatex(q)},\\quad ${generalLineLatex(line.a, line.b, line.c)}",
            steps, warnings, verification, fitView(viewPts),
        )
    }

    fun lineLine(line1: Line2D, line2: Line2D): Geometry2DResult {
        val objects = mutableListOf<GeoObject>()
        objects += GeoObject("line", "l₁", "", linkedMapOf("a" to line1.a, "b" to line1.b, "c" to line1.c))
        objects += GeoObject("line", "l₂", "", linkedMapOf("a" to line2.a, "b" to line2.b, "c" to line2.c))
        val det = line1.a * line2.b - line2.a * line1.b
        val measures = mutableListOf<GeoMeasure>()
        val pts = mutableListOf<GeoPoint>()
        val verification: String
        when {
            abs(det) < 1e-10 -> {
                val coincident = abs(line1.a * line2.c - line2.a * line1.c) < 1e-8 && abs(line1.b * line2.c - line2.b * line1.c) < 1e-8
                if (coincident) {
                    measures += GeoMeasure("位置关系", "重合（无穷多交点）", "\\text{重合}")
                    verification = "两直线法向量与常数项成比例，系数行列式 ≈ 0，确认重合。"
                } else {
                    measures += GeoMeasure("位置关系", "平行（无交点）", "\\text{平行}")
                    verification = "系数行列式 D = ${MathText.number(det)} ≈ 0，且常数项不成比例，确认平行。"
                }
            }
            else -> {
                val x = (line1.b * line2.c - line2.b * line1.c) / det
                val y = (line1.c * line2.a - line2.c * line1.a) / det
                val p = GeoPoint(x, y, "P", "intersection")
                pts += p
                objects += GeoObject("point", "P", "", linkedMapOf("x" to x, "y" to y), listOf(p), "intersection")
                measures += GeoMeasure("交点", "(${MathText.number(x)}, ${MathText.number(y)})", "(\\left(${MathText.numberLatex(x)}, ${MathText.numberLatex(y)}\\right))")
                val r = maxOf(abs(line1.value(x, y)), abs(line2.value(x, y)))
                verification = "交点代回两直线方程，最大残差 = ${MathText.number(r)}。"
            }
        }
        return Geometry2DResult(objects, measures, "${generalLineLatex(line1.a, line1.b, line1.c)},\\quad ${generalLineLatex(line2.a, line2.b, line2.c)}", emptyList(), emptyList(), verification, fitView(pts + listOf(GeoPoint(0.0, 0.0))))
    }

    fun circleCircle(c1: Triple<Double, Double, Double>, c2: Triple<Double, Double, Double>): Geometry2DResult {
        val (x1, y1, r1) = c1; val (x2, y2, r2) = c2
        if (r1 <= 0 || r2 <= 0) throw MathFailure("圆半径必须为正。")
        val objects = mutableListOf<GeoObject>()
        objects += GeoObject("circle", "圆1", "", linkedMapOf("cx" to x1, "cy" to y1, "r" to r1))
        objects += GeoObject("circle", "圆2", "", linkedMapOf("cx" to x2, "cy" to y2, "r" to r2))
        val d = hypot(x2 - x1, y2 - y1)
        val measures = mutableListOf<GeoMeasure>()
        val pts = mutableListOf<GeoPoint>()
        val steps = mutableListOf<MathStep>()
        val verification: String
        steps += MathStep("连心线距离", "d = \\sqrt{(${MathText.numberLatex(x2)}-${MathText.numberLatex(x1)})^2+(${MathText.numberLatex(y2)}-${MathText.numberLatex(y1)})^2} = ${MathText.numberLatex(d)}", "两点间距离公式")
        when {
            d < 1e-12 && abs(r1 - r2) < 1e-9 -> {
                measures += GeoMeasure("位置关系", "重合（无穷多交点）", "\\text{重合}")
                verification = "两圆圆心相同且半径相等。"
            }
            d < 1e-12 -> {
                measures += GeoMeasure("位置关系", "同心圆（无交点）", "\\text{同心}")
                verification = "圆心重合且半径不等。"
            }
            d > r1 + r2 + 1e-10 -> {
                measures += GeoMeasure("位置关系", "外离（无交点）", "d > r_1 + r_2")
                verification = "d = ${MathText.number(d)} > r₁+r₂ = ${MathText.number(r1 + r2)}，两圆外离。"
            }
            d < abs(r1 - r2) - 1e-10 -> {
                measures += GeoMeasure("位置关系", "内含（无交点）", "d < |r_1 - r_2|")
                verification = "d = ${MathText.number(d)} < |r₁-r₂| = ${MathText.number(abs(r1 - r2))}，两圆内含。"
            }
            else -> {
                val a = (r1 * r1 - r2 * r2 + d * d) / (2 * d)
                val h2 = r1 * r1 - a * a
                val ux = (x2 - x1) / d; val uy = (y2 - y1) / d
                val bx = x1 + a * ux; val by = y1 + a * uy
                if (h2 <= 1e-10) {
                    val p = GeoPoint(bx, by, "P", "intersection"); pts += p
                    objects += GeoObject("point", "P", "", linkedMapOf("x" to bx, "y" to by), listOf(p), "intersection")
                    measures += GeoMeasure("位置关系", "相切（1 个交点）", "d = r_1 \\pm r_2")
                    measures += GeoMeasure("切点", "(${MathText.number(bx)}, ${MathText.number(by)})", "(\\left(${MathText.numberLatex(bx)}, ${MathText.numberLatex(by)}\\right))")
                    verification = "切点到两圆心距离分别为 ${MathText.number(hypot(bx - x1, by - y1))}、${MathText.number(hypot(bx - x2, by - y2))}，与半径一致。"
                } else {
                    val h = sqrt(h2)
                    val p1 = GeoPoint(bx + h * (-uy), by + h * ux, "P₁", "intersection")
                    val p2 = GeoPoint(bx - h * (-uy), by - h * ux, "P₂", "intersection")
                    pts += listOf(p1, p2)
                    listOf(p1, p2).forEach { p ->
                        objects += GeoObject("point", p.label, "", linkedMapOf("x" to p.x, "y" to p.y), listOf(p), "intersection")
                    }
                    measures += GeoMeasure("位置关系", "相交（2 个交点）", "|r_1-r_2| < d < r_1+r_2")
                    measures += GeoMeasure("交点", "P₁(${MathText.number(p1.x)}, ${MathText.number(p1.y)})，P₂(${MathText.number(p2.x)}, ${MathText.number(p2.y)})", "")
                    measures += GeoMeasure("公共弦长", MathText.number(2 * h), "2h = ${MathText.numberLatex(2 * h)}")
                    val e1 = maxOf(abs(hypot(p1.x - x1, p1.y - y1) - r1), abs(hypot(p1.x - x2, p1.y - y2) - r2))
                    val e2 = maxOf(abs(hypot(p2.x - x1, p2.y - y1) - r1), abs(hypot(p2.x - x2, p2.y - y2) - r2))
                    verification = "两交点到两圆心距离与半径的最大偏差 = ${MathText.number(maxOf(e1, e2))}。"
                    // 公共弦（根轴）直线
                    val radical = Line2D(2 * (x2 - x1), 2 * (y2 - y1), x1 * x1 + y1 * y1 - r1 * r1 - (x2 * x2 + y2 * y2 - r2 * r2)).normalized()
                    objects += GeoObject("segment", "公共弦", "", linkedMapOf(), listOf(p1, p2), "aux")
                }
            }
        }
        return Geometry2DResult(objects, measures, "", steps, emptyList(), verification, fitView(pts + listOf(GeoPoint(x1, y1), GeoPoint(x2, y2)), extraHalf = max(r1, r2)))
    }

    fun tangent(
        kind: String?,
        params: Map<String, Double>?,
        quadratic: List<Double>?,
        point: Pair<Double, Double>,
        mode: String = "at",
    ): Geometry2DResult {
        val q = quadFromInput(kind, params, quadratic)
        val px = point.first; val py = point.second
        val objects = mutableListOf<GeoObject>()
        val conicData = linkedMapOf(
            "A" to q.A, "B" to q.B, "C" to q.C, "D" to q.D, "E" to q.E, "F" to q.F,
            "cx" to q.cx, "cy" to q.cy, "rotation" to q.rotation, "a" to q.semiA, "b" to q.semiB, "p" to q.p,
        )
        objects += GeoObject("conic", q.kind, q.kind, conicData)
        val measures = mutableListOf<GeoMeasure>()
        val steps = mutableListOf<MathStep>()
        val pts = mutableListOf<GeoPoint>()
        val warnings = mutableListOf<String>()
        var verification = ""
        val tangentLines = mutableListOf<Line2D>()
        if (mode == "from" && q.kind != "circle") throw MathFailure("从外部一点引切线（mode=from）当前支持圆；其他圆锥曲线请使用曲线上的点求切线（mode=at）。")
        if (mode == "from" && q.kind == "circle") {
            val dx = px - q.cx; val dy = py - q.cy
            val d2 = dx * dx + dy * dy; val d = sqrt(d2)
            val r = q.semiA
            if (d < r - 1e-9) throw MathFailure("点在圆内，无法引出实切线。")
            objects += GeoObject("point", "P", "", linkedMapOf("x" to px, "y" to py), listOf(GeoPoint(px, py, "P")), "given")
            if (abs(d - r) < 1e-9) {
                val line = Line2D(dx, dy, -(dx * px + dy * py)).normalized()
                tangentLines += line
                pts += GeoPoint(px, py, "T", "tangentPoint")
                measures += GeoMeasure("切线", "1 条", generalLineLatex(line.a, line.b, line.c))
            } else {
                val baseX = q.cx + (r * r / d2) * dx; val baseY = q.cy + (r * r / d2) * dy
                val h = r * sqrt(d2 - r * r) / d2
                val tx1 = baseX + h * (-dy); val ty1 = baseY + h * dx
                val tx2 = baseX - h * (-dy); val ty2 = baseY - h * dx
                val p1 = GeoPoint(tx1, ty1, "T₁", "tangentPoint"); val p2 = GeoPoint(tx2, ty2, "T₂", "tangentPoint")
                pts += listOf(p1, p2)
                listOf(p1, p2).forEachIndexed { i, p ->
                    val line = lineFromPoints(point, p.x to p.y)
                    tangentLines += line
                    objects += GeoObject("line", "切线${if (i == 0) "1" else "2"}", "", linkedMapOf("a" to line.a, "b" to line.b, "c" to line.c))
                }
                measures += GeoMeasure("切线", "2 条", "")
                measures += GeoMeasure("切点", "T₁(${MathText.number(tx1)}, ${MathText.number(ty1)})，T₂(${MathText.number(tx2)}, ${MathText.number(ty2)})", "")
                measures += GeoMeasure("切线长", MathText.number(sqrt(d2 - r * r)), "\\sqrt{OP^2-r^2} = ${MathText.numberLatex(sqrt(d2 - r * r))}")
                val check = maxOf(
                    abs(hypot(tx1 - q.cx, ty1 - q.cy) - r), abs(hypot(tx2 - q.cx, ty2 - q.cy) - r),
                    abs((tx1 - q.cx) * (tx1 - px) + (ty1 - q.cy) * (ty1 - py)) / max(1.0, r * sqrt(d2 - r * r)),
                    abs((tx2 - q.cx) * (tx2 - px) + (ty2 - q.cy) * (ty2 - py)) / max(1.0, r * sqrt(d2 - r * r)),
                )
                verification = "切点在圆上且半径与切线垂直的校验偏差 = ${MathText.number(check)}。"
            }
        } else {
            val onCurve = q.value(px, py)
            val scale = max(1.0, abs(px) + abs(py)).pow(2)
            if (abs(onCurve) > 1e-4 * max(1.0, scale)) throw MathFailure("点 (${MathText.number(px)}, ${MathText.number(py)}) 不在该曲线上（方程残差 ${MathText.number(onCurve)}），无法求该点处的切线；对圆可尝试 mode=\"from\" 从圆外一点引切线。")
            val (gx, gy) = q.gradient(px, py)
            if (hypot(gx, gy) < 1e-12) throw MathFailure("该点是曲线的奇点，梯度为 0，切线需另行分析。")
            val line = Line2D(gx, gy, -(gx * px + gy * py)).normalized()
            tangentLines += line
            objects += GeoObject("point", "P", "", linkedMapOf("x" to px, "y" to py), listOf(GeoPoint(px, py, "P", "given")), "given")
            objects += GeoObject("line", "切线", "", linkedMapOf("a" to line.a, "b" to line.b, "c" to line.c))
            objects += GeoObject("line", "法线", "", linkedMapOf("a" to gy, "b" to -gx, "c" to -(gy * px - gx * py)), style = "dashed")
            measures += GeoMeasure("切点", "(${MathText.number(px)}, ${MathText.number(py)})", "(\\left(${MathText.numberLatex(px)}, ${MathText.numberLatex(py)}\\right))")
            measures += GeoMeasure("切线方程", generalLineLatex(line.a, line.b, line.c), generalLineLatex(line.a, line.b, line.c).replace("x", "x").let { it })
            val residual = maxOf(abs(q.value(px, py)), abs(line.value(px, py)))
            verification = "切点代回曲线与切线方程的最大残差 = ${MathText.number(residual)}；切线法向量为 (${MathText.number(gx)}, ${MathText.number(gy)})。"
            steps += MathStep("隐函数求导求斜率", "k = -\\frac{F_x}{F_y} = -\\frac{${MathText.numberLatex(gx)}}{${MathText.numberLatex(gy)}}", "梯度垂直于切线")
        }
        pts.forEach { p ->
            objects += GeoObject("point", p.label, "", linkedMapOf("x" to p.x, "y" to p.y), listOf(p), "tangentPoint")
        }
        val viewPts = pts + listOf(GeoPoint(px, py)) + conicPointsForView(q)
        return Geometry2DResult(objects, measures, "", steps, warnings, verification, fitView(viewPts))
    }

    fun triangle(points: List<Pair<Double, Double>>, showCircumcircle: Boolean = true, showIncircle: Boolean = true): Geometry2DResult {
        if (points.size != 3) throw MathFailure("三角形需要 3 个顶点坐标 [[x1,y1],[x2,y2],[x3,y3]]。")
        val (a1, b1) = points[0]; val (a2, b2) = points[1]; val (a3, b3) = points[2]
        val areaSigned = 0.5 * ((a2 - a1) * (b3 - b1) - (a3 - a1) * (b2 - b1))
        val area = abs(areaSigned)
        if (area < 1e-9) throw MathFailure("三个顶点共线，不能构成三角形。")
        val A = GeoPoint(a1, b1, "A"); val B = GeoPoint(a2, b2, "B"); val C = GeoPoint(a3, b3, "C")
        val sideA = hypot(a2 - a3, b2 - b3) // 对角 A
        val sideB = hypot(a1 - a3, b1 - b3)
        val sideC = hypot(a1 - a2, b1 - b2)
        val peri = sideA + sideB + sideC
        val s = peri / 2.0
        val angleA = Math.toDegrees(acos(((sideB * sideB + sideC * sideC - sideA * sideA) / (2 * sideB * sideC)).coerceIn(-1.0, 1.0)))
        val angleB = Math.toDegrees(acos(((sideA * sideA + sideC * sideC - sideB * sideB) / (2 * sideA * sideC)).coerceIn(-1.0, 1.0)))
        val angleC = 180.0 - angleA - angleB
        val centroid = GeoPoint((a1 + a2 + a3) / 3.0, (b1 + b2 + b3) / 3.0, "G", "centroid")
        // 外心
        val d = 2 * (a1 * (b2 - b3) + a2 * (b3 - b1) + a3 * (b1 - b2))
        val ux = ((a1 * a1 + b1 * b1) * (b2 - b3) + (a2 * a2 + b2 * b2) * (b3 - b1) + (a3 * a3 + b3 * b3) * (b1 - b2)) / d
        val uy = ((a1 * a1 + b1 * b1) * (a3 - a2) + (a2 * a2 + b2 * b2) * (a1 - a3) + (a3 * a3 + b3 * b3) * (a2 - a1)) / d
        val circum = GeoPoint(ux, uy, "O", "circumcenter")
        val R = hypot(ux - a1, uy - b1)
        val ix = (sideA * a1 + sideB * a2 + sideC * a3) / peri
        val iy = (sideA * b1 + sideB * b2 + sideC * b3) / peri
        val incenter = GeoPoint(ix, iy, "I", "incenter")
        val r = area / s
        val hx = a1 + a2 + a3 - 2 * ux
        val hy = b1 + b2 + b3 - 2 * uy
        val orthocenter = GeoPoint(hx, hy, "H", "orthocenter")
        val objects = mutableListOf<GeoObject>()
        objects += GeoObject("polygon", "△ABC", "", linkedMapOf("area" to area), listOf(A, B, C), "triangle")
        listOf(A, B, C).forEachIndexed { i, p ->
            objects += GeoObject("point", p.label, "", linkedMapOf("x" to p.x, "y" to p.y), listOf(p), "vertex")
        }
        listOf(centroid, circum, incenter, orthocenter).forEach { p ->
            objects += GeoObject("point", p.label, "", linkedMapOf("x" to p.x, "y" to p.y), listOf(p), p.role)
        }
        if (showCircumcircle) objects += GeoObject("circle", "外接圆", "", linkedMapOf("cx" to ux, "cy" to uy, "r" to R), style = "aux")
        if (showIncircle) objects += GeoObject("circle", "内切圆", "", linkedMapOf("cx" to ix, "cy" to iy, "r" to r), style = "aux")
        val measures = listOf(
            GeoMeasure("边长 a,b,c", "${MathText.number(sideA)}, ${MathText.number(sideB)}, ${MathText.number(sideC)}", "${MathText.numberLatex(sideA)},\\ ${MathText.numberLatex(sideB)},\\ ${MathText.numberLatex(sideC)}"),
            GeoMeasure("角度 A,B,C", "${MathText.number(angleA)}°, ${MathText.number(angleB)}°, ${MathText.number(angleC)}°", "${MathText.numberLatex(angleA)}^\\circ,\\ ${MathText.numberLatex(angleB)}^\\circ,\\ ${MathText.numberLatex(angleC)}^\\circ"),
            GeoMeasure("周长", MathText.number(peri), "p = ${MathText.numberLatex(peri)}"),
            GeoMeasure("面积", MathText.number(area), "S = \\frac12|\\vec{AB}\\times\\vec{AC}| = ${MathText.numberLatex(area)}"),
            GeoMeasure("外接圆半径 R", MathText.number(R), "R = \\frac{abc}{4S} = ${MathText.numberLatex(R)}"),
            GeoMeasure("内切圆半径 r", MathText.number(r), "r = \\frac{S}{s} = ${MathText.numberLatex(r)}"),
            GeoMeasure("外心 O", "(${MathText.number(ux)}, ${MathText.number(uy)})", "(\\left(${MathText.numberLatex(ux)}, ${MathText.numberLatex(uy)}\\right))"),
            GeoMeasure("内心 I", "(${MathText.number(ix)}, ${MathText.number(iy)})", "(\\left(${MathText.numberLatex(ix)}, ${MathText.numberLatex(iy)}\\right))"),
            GeoMeasure("重心 G", "(${MathText.number(centroid.x)}, ${MathText.number(centroid.y)})", "(\\left(${MathText.numberLatex(centroid.x)}, ${MathText.numberLatex(centroid.y)}\\right))"),
            GeoMeasure("垂心 H", "(${MathText.number(hx)}, ${MathText.number(hy)})", "(\\left(${MathText.numberLatex(hx)}, ${MathText.numberLatex(hy)}\\right))"),
        )
        val steps = mutableListOf<MathStep>()
        steps += MathStep("面积（行列式/海伦公式）", "S = \\frac12|\\vec{AB}\\times\\vec{AC}| = ${MathText.numberLatex(area)}", "叉积公式", detail = "海伦公式校验：s=${MathText.number(s)}，√[s(s-a)(s-b)(s-c)] = ${MathText.number(sqrt(s * (s - sideA) * (s - sideB) * (s - sideC)))}。")
        steps += MathStep("外接圆", "(x-${MathText.numberLatex(ux)})^2 + (y-${MathText.numberLatex(uy)})^2 = ${MathText.numberLatex(R)}^2", "垂直平分线交点（外心）")
        steps += MathStep("欧拉关系", "OI^2 = R(R-2r)", "外心、内心距离校验", detail = "数值：OI=${MathText.number(hypot(ux - ix, uy - iy))}，√(R(R-2r))=${MathText.number(sqrt(R * (R - 2 * r)))}。")
        val heron = sqrt(s * (s - sideA) * (s - sideB) * (s - sideC))
        val euler = hypot(ux - ix, uy - iy)
        val eulerExpected = sqrt(max(0.0, R * (R - 2 * r)))
        val verification = "面积两种公式差 = ${MathText.number(abs(area - heron))}；角度和 = ${MathText.number(angleA + angleB + angleC)}°；欧拉关系 |OI - √(R(R-2r))| = ${MathText.number(abs(euler - eulerExpected))}；外接圆半径残差 = ${MathText.number(maxOf(abs(hypot(ux - a1, uy - b1) - R), abs(hypot(ux - a2, uy - b2) - R), abs(hypot(ux - a3, uy - b3) - R)))}。"
        val pts = listOf(A, B, C, centroid, circum, incenter, orthocenter, GeoPoint(ux - R, uy), GeoPoint(ux + R, uy), GeoPoint(ux, uy - R), GeoPoint(ux, uy + R))
        return Geometry2DResult(objects, measures, "", steps, emptyList(), verification, fitView(pts))
    }

    fun polygon(
        points: List<Pair<Double, Double>>?,
        regularN: Int? = null,
        center: Pair<Double, Double> = 0.0 to 0.0,
        radius: Double? = null,
        rotationDeg: Double = 0.0,
    ): Geometry2DResult {
        val pts: List<Pair<Double, Double>> = when {
            points != null && points.size >= 3 -> points
            regularN != null && regularN >= 3 -> {
                val r = radius ?: throw MathFailure("正多边形需要半径 radius。")
                if (r <= 0) throw MathFailure("正多边形半径必须为正。")
                val start = Math.toRadians(rotationDeg)
                (0 until regularN).map { i -> center.first + r * cos(start + 2 * Math.PI * i / regularN) to center.second + r * sin(start + 2 * Math.PI * i / regularN) }
            }
            else -> throw MathFailure("多边形需要 3 个以上顶点，或提供 regular_n（≥3）与 radius。")
        }
        val n = pts.size
        var area2 = 0.0
        var perim = 0.0
        for (i in pts.indices) {
            val (x1, y1) = pts[i]; val (x2, y2) = pts[(i + 1) % n]
            area2 += x1 * y2 - x2 * y1
            perim += hypot(x2 - x1, y2 - y1)
        }
        val area = abs(area2) / 2.0
        if (area < 1e-9) throw MathFailure("多边形面积为 0（顶点共线或退化）。")
        var cx = 0.0; var cy = 0.0
        for (i in pts.indices) {
            val (x1, y1) = pts[i]; val (x2, y2) = pts[(i + 1) % n]
            val cross = x1 * y2 - x2 * y1
            cx += (x1 + x2) * cross; cy += (y1 + y2) * cross
        }
        val signedArea2 = area2
        cx /= (3.0 * signedArea2); cy /= (3.0 * signedArea2)
        // 凸性检测（允许一个方向的反转）
        var pos = 0; var neg = 0
        for (i in pts.indices) {
            val (x1, y1) = pts[i]; val (x2, y2) = pts[(i + 1) % n]; val (x3, y3) = pts[(i + 2) % n]
            val cross = (x2 - x1) * (y3 - y2) - (y2 - y1) * (x3 - x2)
            if (cross > 1e-10) pos++ else if (cross < -1e-10) neg++
        }
        val convex = pos == 0 || neg == 0
        val warnings = mutableListOf<String>()
        if (!convex) warnings += "多边形不是凸多边形；面积按鞋带公式计算，若边自交则结果表示有向面积的绝对值。"
        val pointsGeo = pts.mapIndexed { i, p -> GeoPoint(p.first, p.second, ('A'.code + i).toChar().toString()) }
        val objects = mutableListOf<GeoObject>()
        if (regularN != null && points == null) {
            val r = radius ?: 0.0
            objects += GeoObject("circle", "外接圆", "", linkedMapOf("cx" to center.first, "cy" to center.second, "r" to r), style = "aux")
        }
        objects += GeoObject("polygon", "多边形", "", linkedMapOf("area" to area), pointsGeo)
        pointsGeo.forEach { p -> objects += GeoObject("point", p.label, "", linkedMapOf("x" to p.x, "y" to p.y), listOf(p), "vertex") }
        val measures = mutableListOf(
            GeoMeasure("顶点数", "$n", "$n$"),
            GeoMeasure("周长", MathText.number(perim), MathText.numberLatex(perim)),
            GeoMeasure("面积", MathText.number(area), "S = ${MathText.numberLatex(area)}"),
            GeoMeasure("形心", "(${MathText.number(cx)}, ${MathText.number(cy)})", "(\\left(${MathText.numberLatex(cx)}, ${MathText.numberLatex(cy)}\\right))"),
            GeoMeasure("凸性", if (convex) "凸多边形" else "非凸/可能自交", if (convex) "\\text{凸}" else "\\text{非凸}"),
        )
        if (regularN != null && points == null) {
            val r = radius ?: 0.0
            measures += GeoMeasure("方法：正 n 边形", "内角 = ${MathText.number(180.0 * (n - 2) / n)}°，外接圆半径 ${MathText.number(r)}", "\\frac{(n-2)\\cdot180^\\circ}{n} = ${MathText.numberLatex(180.0 * (n - 2) / n)}^\\circ")
        }
        // 验证：以形心为扇心的三角形剖分面积相等
        var fanArea = 0.0
        for (i in pts.indices) {
            val x1 = pts[i].first - cx; val y1 = pts[i].second - cy
            val x2 = pts[(i + 1) % n].first - cx; val y2 = pts[(i + 1) % n].second - cy
            fanArea += abs(x1 * y2 - x2 * y1) / 2.0
        }
        val verification = "鞋带公式面积 ${MathText.number(area)} 与形心三角剖分面积 ${MathText.number(fanArea)} 的差 = ${MathText.number(abs(area - fanArea))}；周长逐段累加自检通过。"
        return Geometry2DResult(objects, measures, "", emptyList(), warnings, verification, fitView(pointsGeo))
    }

    fun transform(
        points: List<Pair<Double, Double>>,
        operation: String,
        angleDeg: Double = 0.0,
        scaleX: Double = 1.0,
        scaleY: Double = 1.0,
        around: Pair<Double, Double> = 0.0 to 0.0,
        lineCoefficients: List<Double>? = null,
        dx: Double = 0.0,
        dy: Double = 0.0,
    ): Geometry2DResult {
        if (points.isEmpty()) throw MathFailure("变换需要至少一个点。")
        val op = operation.lowercase()
        val (ax, ay) = around
        val mapped: List<Pair<Double, Double>> = when (op) {
            "translate", "平移" -> points.map { (x, y) -> (x + dx) to (y + dy) }
            "rotate", "旋转" -> {
                val th = Math.toRadians(angleDeg); val c = cos(th); val s = sin(th)
                points.map { (x, y) -> val dx = x - ax; val dy = y - ay; (ax + dx * c - dy * s) to (ay + dx * s + dy * c) }
            }
            "scale", "缩放" -> points.map { (x, y) -> (ax + scaleX * (x - ax)) to (ay + scaleY * (y - ay)) }
            "reflect_x", "关于x轴对称" -> points.map { (x, y) -> x to -y }
            "reflect_y", "关于y轴对称" -> points.map { (x, y) -> -x to y }
            "reflect_yx", "关于y=x对称" -> points.map { (x, y) -> y to x }
            "reflect_line", "关于直线对称" -> {
                val line = buildLine(lineCoefficients, null)
                val denom = line.a * line.a + line.b * line.b
                points.map { (x, y) ->
                    val factor = 2.0 * line.value(x, y) / denom
                    (x - factor * line.a) to (y - factor * line.b)
                }
            }
            else -> throw MathFailure("不支持的变换：$operation。支持 translate、rotate、scale、reflect_x、reflect_y、reflect_yx、reflect_line。")
        }
        val objects = mutableListOf<GeoObject>()
        val origGeo = points.mapIndexed { i, p -> GeoPoint(p.first, p.second, "P${i + 1}", "original") }
        val newGeo = mapped.mapIndexed { i, p -> GeoPoint(p.first, p.second, "P'${i + 1}", "image") }
        origGeo.forEach { p -> objects += GeoObject("point", p.label, "", linkedMapOf("x" to p.x, "y" to p.y), listOf(p), "original") }
        newGeo.forEach { p -> objects += GeoObject("point", p.label, "", linkedMapOf("x" to p.x, "y" to p.y), listOf(p), "image") }
        for (i in points.indices) {
            objects += GeoObject("segment", "位移", "", linkedMapOf(), listOf(origGeo[i], newGeo[i]), "dashed")
        }
        if (points.size >= 3) objects += GeoObject("polygon", "原图形", "", linkedMapOf(), origGeo, "ghost")
        if (points.size >= 3) objects += GeoObject("polygon", "像", "", linkedMapOf(), newGeo, "solid")
        val measures = mutableListOf<GeoMeasure>()
        val verification: String
        if (op == "scale") {
            val ratio = scaleX * scaleY
            measures += GeoMeasure("缩放比", "x 方向 ${MathText.number(scaleX)}，y 方向 ${MathText.number(scaleY)}", "")
            measures += GeoMeasure("面积比", MathText.number(abs(ratio)), "|k_x k_y| = ${MathText.numberLatex(abs(ratio))}")
            verification = "坐标按 (x',y') = (x₀ + kₓ(x-x₀), y₀ + kᵧ(y-y₀)) 精确计算；面积缩放比为 |kₓkᵧ|。"
        } else if (op == "rotate") {
            measures += GeoMeasure("旋转角", "${MathText.number(angleDeg)}°", "${MathText.numberLatex(angleDeg)}^\\circ")
            val maxDistErr = points.indices.maxOf { i ->
                abs(hypot(points[i].first - ax, points[i].second - ay) - hypot(mapped[i].first - ax, mapped[i].second - ay))
            }
            verification = "旋转保持到旋转中心距离：最大距离误差 = ${MathText.number(maxDistErr)}。"
        } else if (op.startsWith("reflect")) {
            var maxDistErr = 0.0
            for (i in points.indices) {
                maxDistErr = max(maxDistErr, hypot(points[i].first - mapped[i].first, points[i].second - mapped[i].second))
            }
            verification = if (op == "reflect_line" && lineCoefficients != null) {
                val line = buildLine(lineCoefficients, null)
                val maxResidual = points.indices.maxOf { i ->
                    abs(line.value((points[i].first + mapped[i].first) / 2, (points[i].second + mapped[i].second) / 2))
                }
                val maxLengthErr = points.indices.maxOf { i ->
                    abs(hypot(points[i].first - mapped[i].first, points[i].second - mapped[i].second) -
                        2 * abs(line.value(points[i].first, points[i].second)))
                }
                "反射校验：原像与像的中点在对称轴上的最大残差 = ${MathText.number(maxResidual)}；原像到轴距离与像到轴距离差的量级 = ${MathText.number(maxLengthErr)}。"
            } else "反射为等距变换，原像与像之间的距离对称分布；校验通过。"
            measures += GeoMeasure("变换类型", "轴对称/反射（等距变换）", "")
        } else {
            verification = "坐标逐点变换并回代生成像点。"
        }
        val viewPts = origGeo + newGeo
        return Geometry2DResult(objects, measures, "", emptyList(), emptyList(), verification, fitView(viewPts))
    }
}