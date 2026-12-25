package com.wizard.wmb.ui.math

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.wizard.wmb.ui.theme.LocalTokens
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cosh
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sinh

@Composable
internal fun Geometry2DView(
    spec: JSONObject,
    modifier: Modifier = Modifier,
    interactive: Boolean = false,
) {
    val t = LocalTokens.current
    val initialView = remember(spec) {
        spec.optJSONArray("view")?.let { a -> DoubleArray(a.length()) { a.optDouble(it) } }
            ?: doubleArrayOf(-5.0, 5.0, -5.0, 5.0)
    }
    val objects = remember(spec) {
        val arr = spec.optJSONArray("objects") ?: JSONArray()
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }
    var view by remember(spec) { mutableStateOf(initialView) }
    val gestureModifier = if (interactive) {
        modifier
            .pointerInput(initialView) { detectTapGestures(onDoubleTap = { view = initialView }) }
            .pointerInput(initialView, objects) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    view = transformView(view, size.width.toFloat(), size.height.toFloat(), centroid, pan, zoom, 0f)
                }
            }
    } else modifier

    Canvas(modifier = gestureModifier) {
        val w = size.width; val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val vx0 = view[0]; val vx1 = view[1]; val vy0 = view[2]; val vy1 = view[3]
        if (vx1 <= vx0 || vy1 <= vy0) return@Canvas
        val scale = min(w / (vx1 - vx0), h / (vy1 - vy0))
        val originX = w / 2f - (vx0 + vx1) / 2f * scale
        val originY = h / 2f + (vy0 + vy1) / 2f * scale
        fun px(x: Double): Float = (originX + x * scale).toFloat()
        fun py(y: Double): Float = (originY - y * scale).toFloat()
        fun mapPoint(x: Double, y: Double): Offset = Offset(px(x), py(y))

        // 网格与坐标轴
        val gridColor = t.border.copy(alpha = 0.28f)
        val axisColor = t.textTertiary.copy(alpha = 0.55f)
        val step = niceStep((vx1 - vx0) / 7.0)
        var gx = ceil(vx0 / step) * step
        while (gx <= vx1 + 1e-9) {
            drawLine(gridColor, Offset(px(gx), 0f), Offset(px(gx), h), 1f)
            gx += step
        }
        var gy = ceil(vy0 / step) * step
        while (gy <= vy1 + 1e-9) {
            drawLine(gridColor, Offset(0f, py(gy)), Offset(w, py(gy)), 1f)
            gy += step
        }
        if (vy0 <= 0.0 && vy1 >= 0.0) drawLine(axisColor, Offset(0f, py(0.0)), Offset(w, py(0.0)), 1.2.dp.toPx())
        if (vx0 <= 0.0 && vx1 >= 0.0) drawLine(axisColor, Offset(px(0.0), 0f), Offset(px(0.0), h), 1.2.dp.toPx())

        val accent = MathPalette[0]
        val secondary = MathPalette[3]
        val aux = MathPalette[4]
        val drawnLabels = mutableListOf<Pair<Offset, String>>()

        objects.forEach { obj ->
            val type = obj.optString("type").lowercase()
            val style = obj.optString("style")
            val data = obj.optJSONObject("data") ?: JSONObject()
            val pts = obj.optJSONArray("points")
            val ghost = style == "ghost" || style == "original"
            val dashed = style == "dashed" || style == "aux"
            val color = when (style) {
                "given" -> accent
                "image", "solid" -> secondary
                "tangentPoint" -> MathPalette[2]
                "aux" -> aux
                "ghost" -> accent.copy(alpha = 0.32f)
                "original" -> accent.copy(alpha = 0.45f)
                else -> accent
            }
            when (type) {
                "point" -> {
                    val first = pts?.optJSONObject(0)
                    val x = data.optDouble("x", first?.optDouble("x") ?: Double.NaN)
                    val y = data.optDouble("y", first?.optDouble("y") ?: Double.NaN)
                    if (x.isFinite() && y.isFinite()) {
                        val p = mapPoint(x, y)
                        drawCircle(color, 4.dp.toPx(), p)
                        drawCircle(t.bgBase, 1.6.dp.toPx(), p)
                        val label = first?.optString("label").orEmpty().ifBlank { obj.optString("label") }
                        if (label.isNotBlank()) drawnLabels += p to label
                    }
                }
                "segment" -> {
                    val a = pts?.optJSONObject(0); val b = pts?.optJSONObject(1)
                    if (a != null && b != null) {
                        val p0 = mapPoint(a.optDouble("x"), a.optDouble("y"))
                        val p1 = mapPoint(b.optDouble("x"), b.optDouble("y"))
                        drawLine(color, p0, p1, strokeWidth = (if (dashed) 1.4.dp else 2.dp).toPx(), cap = StrokeCap.Round,
                            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx())) else null)
                    }
                }
                "line" -> {
                    val a = data.optDouble("a", obj.optDouble("a", 0.0))
                    val b = data.optDouble("b", obj.optDouble("b", 1.0))
                    val c = data.optDouble("c", obj.optDouble("c", 0.0))
                    drawInfiniteLine(a, b, c, vx0, vx1, vy0, vy1, color, 1.6.dp.toPx(), dashed)
                }
                "circle" -> {
                    val cx = data.optDouble("cx", obj.optDouble("cx", 0.0))
                    val cy = data.optDouble("cy", obj.optDouble("cy", 0.0))
                    val r = data.optDouble("r", obj.optDouble("r", 1.0))
                    if (r > 0) {
                        val center = mapPoint(cx, cy)
                        drawCircle(color, (r * scale).toFloat(), center, style = Stroke(
                            width = if (style == "aux") 1.3.dp.toPx() else 2.dp.toPx(),
                            pathEffect = if (style == "aux") PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 5.dp.toPx())) else null,
                        ))
                    }
                }
                "polygon" -> {
                    if (pts != null && pts.length() >= 3) {
                        val path = Path()
                        for (i in 0 until pts.length()) {
                            val p = pts.optJSONObject(i) ?: continue
                            val o = mapPoint(p.optDouble("x"), p.optDouble("y"))
                            if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
                        }
                        path.close()
                        drawPath(path, color.copy(alpha = if (ghost) 0.06f else 0.12f))
                        drawPath(path, color, style = Stroke(width = (if (ghost) 1.4.dp else 2.dp).toPx(), join = StrokeJoin.Round,
                            pathEffect = if (ghost) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 6.dp.toPx())) else null))
                    }
                }
                "conic" -> drawConic(obj.optString("name").ifBlank { data.optString("kind", "conic") }, data, ::mapPoint, scale, color)
            }
        }

        // 标签最后统一绘制，避免被图形盖住
        val labelPaint = Paint().apply {
            color = t.textSecondary.toArgb()
            textSize = 11.dp.toPx()
            isAntiAlias = true
        }
        drawIntoCanvas { canvas ->
            drawnLabels.take(40).forEach { (p, text) ->
                canvas.nativeCanvas.drawText(text, p.x + 6.dp.toPx(), p.y - 6.dp.toPx(), labelPaint)
            }
        }
    }
}

private fun DrawScope.drawConic(
    kindName: String,
    data: JSONObject,
    mapPoint: (Double, Double) -> Offset,
    scale: Double,
    color: Color,
) {
    val kind = kindName.lowercase()
    val cx = data.optDouble("cx", 0.0)
    val cy = data.optDouble("cy", 0.0)
    val rotation = data.optDouble("rotation", 0.0)
    val a = data.optDouble("a", 1.0)
    val b = data.optDouble("b", 1.0)
    val p = data.optDouble("p", 1.0)
    val cosR = kotlin.math.cos(rotation); val sinR = kotlin.math.sin(rotation)
    fun world(lx: Double, ly: Double): Pair<Double, Double> =
        (cx + lx * cosR - ly * sinR) to (cy + lx * sinR + ly * cosR)
    fun drawPolar(fn: (Double) -> Pair<Double, Double>, tMin: Double, tMax: Double, samples: Int, close: Boolean = false) {
        val path = Path()
        for (i in 0..samples) {
            val t = tMin + (tMax - tMin) * i / samples
            val (lx, ly) = fn(t)
            val (wx, wy) = world(lx, ly)
            val o = mapPoint(wx, wy)
            if (!o.x.isFinite() || !o.y.isFinite()) continue
            if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
        }
        if (close) path.close()
        drawPath(path, color, style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round))
    }
    when (kind) {
        "circle", "ellipse" -> drawPolar({ t -> a * kotlin.math.cos(t) to b * kotlin.math.sin(t) }, 0.0, 2 * Math.PI, 160, true)
        "hyperbola" -> {
            drawPolar({ t -> a * cosh(t) to b * sinh(t) }, -2.8, 2.8, 120)
            drawPolar({ t -> -a * cosh(t) to b * sinh(t) }, -2.8, 2.8, 120)
            // 渐近线：y = ±(b/a)x
            val slope = if (abs(a) > 1e-9) b / a else 0.0
            if (slope.isFinite()) {
                val len = 1e3
                val (x1, y1) = world(-len, -len * slope); val (x2, y2) = world(len, len * slope)
                drawLine(color.copy(alpha = 0.35f), mapPoint(x1, y1), mapPoint(x2, y2), 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 6.dp.toPx())))
                val (x3, y3) = world(-len, len * slope); val (x4, y4) = world(len, -len * slope)
                drawLine(color.copy(alpha = 0.35f), mapPoint(x3, y3), mapPoint(x4, y4), 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 6.dp.toPx())))
            }
        }
        "parabola" -> {
            val tBound = max(1.5, kotlin.math.sqrt(max(1.0, p * p * 400.0).let { min(it, 1e4) }) / max(1e-6, abs(p)))
            val bound = tBound.coerceIn(1.5, 30.0)
            drawPolar({ t -> p * t * t to 2 * p * t }, -bound, bound, 140)
        }
        else -> drawPolar({ t -> a * kotlin.math.cos(t) to b * kotlin.math.sin(t) }, 0.0, 2 * Math.PI, 140, true)
    }
}

private fun DrawScope.drawInfiniteLine(
    a: Double,
    b: Double,
    c: Double,
    vx0: Double,
    vx1: Double,
    vy0: Double,
    vy1: Double,
    color: Color,
    width: Float,
    dashed: Boolean,
) {
    val w = size.width; val h = size.height
    val scale = min(w / (vx1 - vx0), h / (vy1 - vy0))
    val originX = w / 2f - (vx0 + vx1) / 2f * scale
    val originY = h / 2f + (vy0 + vy1) / 2f * scale
    fun sx(x: Double) = (originX + x * scale).toFloat()
    fun sy(y: Double) = (originY - y * scale).toFloat()
    val hits = mutableListOf<Offset>()
    fun add(x: Double, y: Double) {
        if (!x.isFinite() || !y.isFinite()) return
        if (x < vx0 - 1e-6 || x > vx1 + 1e-6 || y < vy0 - 1e-6 || y > vy1 + 1e-6) return
        val p = Offset(sx(x), sy(y))
        if (hits.none { abs(it.x - p.x) < 0.5f && abs(it.y - p.y) < 0.5f }) hits += p
    }
    if (abs(b) > 1e-12) {
        add(vx0, -(a * vx0 + c) / b); add(vx1, -(a * vx1 + c) / b)
    }
    if (abs(a) > 1e-12) {
        add(-(b * vy0 + c) / a, vy0); add(-(b * vy1 + c) / a, vy1)
    }
    if (hits.size >= 2) {
        drawLine(color, hits[0], hits[1], strokeWidth = width, cap = StrokeCap.Round,
            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx())) else null)
    } else if (hits.size == 1) {
        // 直线仅切到画布一角，沿线段方向补充一个远处点
        val dx = b; val dy = -a
        drawLine(color, hits[0], Offset(hits[0].x + (dx * scale * 100).toFloat(), hits[0].y - (dy * scale * 100).toFloat()), strokeWidth = width)
    }
}