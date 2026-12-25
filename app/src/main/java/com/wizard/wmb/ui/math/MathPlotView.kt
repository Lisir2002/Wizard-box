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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.wizard.wmb.core.math.MathPlotEngine
import com.wizard.wmb.core.math.PlotCurve
import com.wizard.wmb.core.math.PlotResult
import com.wizard.wmb.core.math.PlotShading
import com.wizard.wmb.core.math.PlotSlider
import com.wizard.wmb.core.math.PlotTangent
import com.wizard.wmb.ui.theme.LocalTokens
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

internal val MathPalette = listOf(
    Color(0xFF4DA3FF), Color(0xFF7BD88F), Color(0xFFFFB454), Color(0xFFFF7A90),
    Color(0xFFB18CFF), Color(0xFF4DD8E6),
)

internal fun parsePlotCurves(spec: JSONObject): List<PlotCurve> {
    val arr = spec.optJSONArray("curves") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val range = o.optJSONArray("range")?.let { r ->
            DoubleArray(r.length()) { r.optDouble(it) }
        }
        PlotCurve(
            kind = o.optString("kind", "explicit"),
            expr = o.optString("expr"),
            xExpr = o.optString("x_expr"),
            yExpr = o.optString("y_expr"),
            varName = o.optString("var", "x").ifBlank { "x" },
            color = o.optInt("color", i),
            range = range,
        )
    }
}

internal fun parsePlotParams(spec: JSONObject): Map<String, Double> {
    val o = spec.optJSONObject("params") ?: return emptyMap()
    return o.keys().asSequence().associateWith { k -> o.optDouble(k, 0.0) }
}

private data class PreparedCurve(
    val kind: String,
    val color: Int,
    val pieces: List<List<Pair<Double, Double>>> = emptyList(),
    val segments: List<Pair<Pair<Double, Double>, Pair<Double, Double>>> = emptyList(),
    val mask: BooleanArray? = null,
)

@Composable
internal fun PlotView(
    spec: JSONObject,
    modifier: Modifier = Modifier,
    interactive: Boolean = false,
    sliderValuesOverride: Map<String, Double>? = null,
) {
    val t = LocalTokens.current
    val initialView = remember(spec) {
        spec.optJSONArray("view")?.let { a -> DoubleArray(a.length()) { a.optDouble(it) } }
            ?: doubleArrayOf(-10.0, 10.0, -10.0, 10.0)
    }
    val curves = remember(spec) { parsePlotCurves(spec) }
    val initialParams = remember(spec) { parsePlotParams(spec) }
    val sliders = remember(spec) {
        spec.optJSONArray("sliders")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { o -> PlotSlider(o.optString("name"), o.optDouble("min", -5.0), o.optDouble("max", 5.0), o.optDouble("value", 0.0)) }
            }
        } ?: emptyList()
    }
    val tangentRequests = remember(spec) {
        spec.optJSONArray("tangents")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { o -> o.optInt("curve_index", 0) to o.optDouble("x", 0.0) }
            }
        } ?: emptyList()
    }
    val shadingRequests = remember(spec) {
        spec.optJSONArray("shading")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { o -> Triple(o.optInt("curve_index", 0), o.optDouble("a", 0.0), o.optDouble("b", 1.0)) }
            }
        } ?: emptyList()
    }
    var localSliderValues by remember(spec) { mutableStateOf(sliders.associate { it.name to it.value }) }
    val sliderValues = sliderValuesOverride ?: localSliderValues
    val params = remember(initialParams, sliderValues) { initialParams + sliderValues }
    var view by remember(spec) { mutableStateOf(initialView) }

    val result: PlotResult? = remember(curves, params, initialView) {
        runCatching {
            MathPlotEngine.build(
                title = "",
                curvesInput = curves,
                requestedView = initialView,
                params = params,
                sliders = sliders.map { it.copy(value = sliderValues[it.name] ?: it.value) },
                tangentRequests = tangentRequests,
                shadingRequests = shadingRequests,
                computeFeatures = true,
            )
        }.getOrNull()
    }

    // 采样只依赖曲线、参数与初始视窗；平移/缩放时只做坐标映射，避免每一帧重复求值
    val prepared = remember(result, initialView) {
        result?.let { r ->
            r.curves.map { curve ->
                when (curve.kind) {
                    "explicit" -> PreparedCurve("explicit", curve.color, pieces = runCatching { MathPlotEngine.sampleExplicit(curve, initialView, r.params, 1000) }.getOrDefault(emptyList()))
                    "parametric" -> PreparedCurve("parametric", curve.color, pieces = runCatching { MathPlotEngine.sampleParametric(curve, r.params, 900) }.getOrDefault(emptyList()))
                    "polar" -> PreparedCurve("polar", curve.color, pieces = runCatching { MathPlotEngine.samplePolar(curve, r.params, 1000) }.getOrDefault(emptyList()))
                    "implicit" -> PreparedCurve("implicit", curve.color, segments = runCatching { MathPlotEngine.implicitSegments(curve.expr, initialView, r.params, 90) }.getOrDefault(emptyList()))
                    "inequality" -> PreparedCurve("inequality", curve.color, mask = runCatching { MathPlotEngine.inequalityMask(curve.expr, initialView, r.params, 64, 64) }.getOrDefault(BooleanArray(0)))
                    else -> PreparedCurve(curve.kind, curve.color)
                }
            }
        } ?: emptyList()
    }
    val preparedShading = remember(result, initialView) {
        result?.let { r ->
            r.shading.mapNotNull { shade ->
                val baseCurve = r.curves.getOrNull(shade.curveIndex) ?: return@mapNotNull null
                if (baseCurve.kind != "explicit") return@mapNotNull null
                val pieces = runCatching {
                    MathPlotEngine.sampleExplicit(baseCurve.copy(range = doubleArrayOf(shade.a, shade.b)), initialView, r.params, 220)
                }.getOrDefault(emptyList())
                Triple(baseCurve.color, shade, pieces)
            }
        } ?: emptyList()
    }

    val gridColor = t.border.copy(alpha = 0.35f)
    val axisColor = t.textTertiary.copy(alpha = 0.65f)
    val labelColor = t.textTertiary
    val plotModifier = if (interactive) {
        modifier
            .pointerInput(initialView) {
                detectTapGestures(onDoubleTap = { view = initialView })
            }
            .pointerInput(initialView, result) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val padPx = 22.dp.toPx()
                    view = transformView(view, size.width.toFloat(), size.height.toFloat(), centroid, pan, zoom, padPx)
                }
            }
    } else {
        modifier
    }
    Canvas(modifier = plotModifier) {
        val r = result ?: return@Canvas
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val pad = 22.dp.toPx()
        val innerW = (w - pad * 2).coerceAtLeast(1f)
        val innerH = (h - pad * 2).coerceAtLeast(1f)
        val vx0 = view[0]; val vx1 = view[1]; val vy0 = view[2]; val vy1 = view[3]
        if (vx1 <= vx0 || vy1 <= vy0) return@Canvas
        val scale = min(innerW / (vx1 - vx0), innerH / (vy1 - vy0))
        val originX = w / 2f - (vx0 + vx1) / 2f * scale
        val originY = h / 2f + (vy0 + vy1) / 2f * scale
        fun px(x: Double): Float = (originX + x * scale).toFloat()
        fun py(y: Double): Float = (originY - y * scale).toFloat()

        // 网格
        val stepX = niceStep((vx1 - vx0) / 6.0)
        val stepY = niceStep((vy1 - vy0) / 6.0)
        var gx = ceil(vx0 / stepX) * stepX
        while (gx <= vx1 + 1e-9) {
            val x = px(gx)
            drawLine(gridColor, Offset(x, pad * 0.4f), Offset(x, h - pad * 0.4f), strokeWidth = 1f)
            gx += stepX
        }
        var gy = ceil(vy0 / stepY) * stepY
        while (gy <= vy1 + 1e-9) {
            val y = py(gy)
            drawLine(gridColor, Offset(pad * 0.4f, y), Offset(w - pad * 0.4f, y), strokeWidth = 1f)
            gy += stepY
        }
        // 坐标轴
        if (vy0 <= 0.0 && vy1 >= 0.0) drawLine(axisColor, Offset(pad * 0.3f, py(0.0)), Offset(w - pad * 0.3f, py(0.0)), strokeWidth = 1.4.dp.toPx())
        if (vx0 <= 0.0 && vx1 >= 0.0) drawLine(axisColor, Offset(px(0.0), pad * 0.3f), Offset(px(0.0), h - pad * 0.3f), strokeWidth = 1.4.dp.toPx())
        // 刻度文字
        val tickPaint = Paint().apply {
            color = labelColor.toArgb()
            textSize = 10.dp.toPx()
            isAntiAlias = true
        }
        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            gx = ceil(vx0 / stepX) * stepX
            while (gx <= vx1 + 1e-9) {
                val tx = px(gx)
                if (tx in pad..(w - pad * 0.6f) && abs(gx) > stepX * 1e-6) {
                    val text = formatTick(gx, stepX)
                    nc.drawText(text, tx - tickPaint.measureText(text) / 2f, (py(0.0) + 13.dp.toPx()).coerceIn(pad, h - 3.dp.toPx()), tickPaint)
                }
                gx += stepX
            }
            gy = ceil(vy0 / stepY) * stepY
            while (gy <= vy1 + 1e-9) {
                val ty = py(gy)
                if (ty in pad..(h - pad * 0.4f) && abs(gy) > stepY * 1e-6) {
                    val text = formatTick(gy, stepY)
                    nc.drawText(text, 2.dp.toPx(), ty + 3.dp.toPx(), tickPaint)
                }
                gy += stepY
            }
        }

        // 不等式区域：网格采样在初始视窗内完成，这里按当前视窗逐格映射
        prepared.forEach { item ->
            if (item.kind != "inequality") return@forEach
            val mask = item.mask ?: return@forEach
            if (mask.size != 64 * 64) return@forEach
            val color = MathPalette[item.color % MathPalette.size]
            val cellW = (initialView[1] - initialView[0]) / 64.0
            val cellH = (initialView[3] - initialView[2]) / 64.0
            for (j in 0 until 64) for (i in 0 until 64) {
                if (!mask[j * 64 + i]) continue
                val x0 = initialView[0] + i * cellW; val x1 = x0 + cellW
                val y0 = initialView[2] + j * cellH; val y1 = y0 + cellH
                val sx = px(x0); val sy = py(y1)
                if (sx > w || sy > h || px(x1) < 0f || py(y0) < 0f) continue
                drawRect(color.copy(alpha = 0.13f), Offset(sx, sy), androidx.compose.ui.geometry.Size(((x1 - x0) * scale).toFloat() + 0.5f, ((y1 - y0) * scale).toFloat() + 0.5f))
            }
        }

        // 积分阴影
        preparedShading.forEach { (colorIndex, shade, pieces) ->
            val color = MathPalette[colorIndex % MathPalette.size]
            val baseline = if (vy0 <= 0 && vy1 >= 0) 0.0 else (if (shade.area > 0) vy0 else vy1)
            pieces.forEach { piece ->
                if (piece.size < 2) return@forEach
                val path = Path()
                path.moveTo(px(piece.first().first), py(baseline))
                piece.forEach { (x, y) -> path.lineTo(px(x), py(y)) }
                path.lineTo(px(piece.last().first), py(baseline))
                path.close()
                drawPath(path, color.copy(alpha = 0.17f))
            }
        }

        // 曲线
        prepared.forEach { item ->
            val color = MathPalette[item.color % MathPalette.size]
            when (item.kind) {
                "implicit" -> {
                    item.segments.forEach { seg ->
                        drawLine(color, Offset(px(seg.first.first), py(seg.first.second)), Offset(px(seg.second.first), py(seg.second.second)), strokeWidth = 1.8.dp.toPx(), cap = StrokeCap.Round)
                    }
                }
                "inequality" -> Unit
                else -> {
                    item.pieces.forEach { piece ->
                        if (piece.size < 2) return@forEach
                        val path = Path()
                        var started = false
                        piece.forEach { (x, y) ->
                            val sx = px(x); val sy = py(y)
                            if (!sx.isFinite() || !sy.isFinite() || abs(sx) > w * 12 || abs(sy) > h * 12) { started = false } else {
                                if (!started) { path.moveTo(sx, sy); started = true } else path.lineTo(sx, sy)
                            }
                        }
                        drawPath(path, color, style = Stroke(width = 2.1.dp.toPx(), cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                    }
                }
            }
        }

        // 切线
        r.tangents.forEach { tangent ->
            val color = MathPalette[(r.curves.getOrNull(tangent.curveIndex)?.color ?: 0) % MathPalette.size]
            if (tangent.slope.isFinite()) {
                val x1 = vx0; val x2 = vx1
                val y1 = tangent.y + tangent.slope * (x1 - tangent.x)
                val y2 = tangent.y + tangent.slope * (x2 - tangent.x)
                drawLine(color.copy(alpha = 0.72f), Offset(px(x1), py(y1)), Offset(px(x2), py(y2)), strokeWidth = 1.3.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(9.dp.toPx(), 6.dp.toPx())))
            }
            drawCircle(color, 4.dp.toPx(), Offset(px(tangent.x), py(tangent.y)))
        }

        // 特征点
        val featurePaint = Paint().apply {
            color = labelColor.toArgb()
            textSize = 10.dp.toPx()
            isAntiAlias = true
        }
        r.features.take(12).forEachIndexed { i, feature ->
            val sx = px(feature.x); val sy = py(feature.y)
            if (sx !in 0f..w || sy !in 0f..h) return@forEachIndexed
            val color = MathPalette[(r.curves.firstOrNull()?.color ?: 0) % MathPalette.size]
            drawCircle(color, 3.2.dp.toPx(), Offset(sx, sy))
            if (interactive || i < 4) {
                drawIntoCanvas { canvas ->
                    val text = feature.label.take(18)
                    val ty = if (sy > 28.dp.toPx()) sy - 7.dp.toPx() else sy + 15.dp.toPx()
                    canvas.nativeCanvas.drawText(text, (sx + 5.dp.toPx()).coerceAtMost(w - featurePaint.measureText(text) - 2f), ty, featurePaint)
                }
            }
        }
    }
}

internal fun niceStep(raw: Double): Double {
    if (!raw.isFinite() || raw <= 0.0) return 1.0
    val exp = floor(log10(raw))
    val base = raw / 10.0.pow(exp)
    val nice = when {
        base <= 1.0 -> 1.0
        base <= 2.0 -> 2.0
        base <= 5.0 -> 5.0
        else -> 10.0
    }
    return nice * 10.0.pow(exp)
}

private fun formatTick(value: Double, step: Double): String {
    val absValue = abs(value)
    return when {
        absValue >= 1e6 || (absValue in 1e-9..1e-4) -> String.format("%.1e", value)
        step >= 1.0 -> String.format("%.0f", value)
        step >= 0.1 -> String.format("%.1f", value)
        else -> String.format("%.2f", value)
    }
}

/** 画布内缩放平移：围绕手势中心缩放，再按拖动量平移视图范围（不改变公式区间）。 */
internal fun transformView(
    view: DoubleArray,
    width: Float,
    height: Float,
    centroid: Offset,
    pan: Offset,
    zoom: Float,
    padPx: Float = 0f,
): DoubleArray {
    if (width <= 0f || height <= 0f || view.size < 4 || view[1] <= view[0] || view[3] <= view[2]) return view
    val vx0 = view[0]; val vx1 = view[1]; val vy0 = view[2]; val vy1 = view[3]
    val pad = padPx.coerceAtLeast(0f)
    val innerW = (width - pad * 2).coerceAtLeast(1f)
    val innerH = (height - pad * 2).coerceAtLeast(1f)
    val scale = min(innerW / (vx1 - vx0), innerH / (vy1 - vy0))
    val originX = width / 2f - (vx0 + vx1) / 2f * scale
    val originY = height / 2f + (vy0 + vy1) / 2f * scale
    val dataX = ((centroid.x - originX) / scale)
    val dataY = ((originY - centroid.y) / scale)
    val z = zoom.coerceIn(0.2f, 5f).toDouble()
    var nx0 = dataX + (vx0 - dataX) / z
    var nx1 = dataX + (vx1 - dataX) / z
    var ny0 = dataY + (vy0 - dataY) / z
    var ny1 = dataY + (vy1 - dataY) / z
    val newScale = scale * z
    val shiftX = -pan.x / newScale
    val shiftY = pan.y / newScale
    nx0 += shiftX; nx1 += shiftX; ny0 += shiftY; ny1 += shiftY
    // 限制极端缩放
    if (nx1 - nx0 < 1e-7 || ny1 - ny0 < 1e-7) return view
    return doubleArrayOf(nx0, nx1, ny0, ny1)
}