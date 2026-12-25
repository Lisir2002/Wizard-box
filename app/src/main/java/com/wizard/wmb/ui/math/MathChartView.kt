package com.wizard.wmb.ui.math

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.wizard.wmb.ui.theme.LocalTokens
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private data class ChartSeriesUi(val name: String, val values: List<Double>)

@Composable
internal fun ChartView(
    spec: JSONObject,
    modifier: Modifier = Modifier,
    interactive: Boolean = false,
) {
    val t = LocalTokens.current
    val kind = remember(spec) { spec.optString("kind", "bar").lowercase() }
    val title = remember(spec) { spec.optString("title") }
    val categories = remember(spec) {
        val arr = spec.optJSONArray("categories")
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.optString(it) }
    }
    val series = remember(spec) {
        val arr = spec.optJSONArray("series")
        if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val valuesArr = o.optJSONArray("values") ?: return@mapNotNull null
            ChartSeriesUi(o.optString("name", "数据"), (0 until valuesArr.length()).map { valuesArr.optDouble(it, 0.0) })
        }
    }
    val bins = remember(spec) {
        val arr = spec.optJSONArray("histogram_bins")
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.optDouble(it) }
    }

    Canvas(modifier = modifier) {
        val w = size.width; val h = size.height
        if (w <= 0f || h <= 0f || series.isEmpty()) return@Canvas
        val textPaint = Paint().apply {
            color = t.textSecondary.toArgb()
            textSize = (if (interactive) 11.dp else 9.dp).toPx()
            isAntiAlias = true
        }
        val tinyPaint = Paint().apply {
            color = t.textTertiary.toArgb()
            textSize = (if (interactive) 10.dp else 8.dp).toPx()
            isAntiAlias = true
        }
        val strongPaint = Paint().apply {
            color = t.textPrimary.toArgb()
            textSize = (if (interactive) 11.dp else 9.dp).toPx()
            isAntiAlias = true
            isFakeBoldText = true
        }
        val gridColor = t.border.copy(alpha = 0.32f)
        val axisColor = t.border.copy(alpha = 0.65f)

        if (kind == "pie") {
            val values = series.firstOrNull()?.values ?: return@Canvas
            val total = values.sumOf { max(it, 0.0) }
            if (total <= 0.0) return@Canvas
            val legendW = if (interactive) w * 0.36f else 0f
            val chartW = w - legendW
            val radius = min(chartW, h) * 0.36f
            val center = Offset(chartW / 2f, h / 2f)
            val rect = Rect(center.x - radius, center.y - radius, center.x + radius, center.y + radius)
            var start = -90f
            values.forEachIndexed { i, value ->
                val sweep = (max(value, 0.0) / total * 360.0).toFloat()
                if (sweep > 0f) {
                    val color = MathPalette[i % MathPalette.size]
                    drawArc(color, start, sweep - 1.2f, useCenter = true, topLeft = rect.topLeft, size = rect.size)
                    if (sweep > 26f) {
                        val mid = Math.toRadians((start + sweep / 2f).toDouble())
                        val label = String.format("%.0f%%", value / total * 100)
                        drawIntoCanvas { canvas ->
                            val tx = center.x + cos(mid).toFloat() * radius * 0.62f
                            val ty = center.y + sin(mid).toFloat() * radius * 0.62f + 4.dp.toPx()
                            canvas.nativeCanvas.drawText(label, tx - strongPaint.measureText(label) / 2f, ty, strongPaint)
                        }
                    }
                    start += sweep
                }
            }
            if (interactive) {
                val top = center.y - radius
                values.forEachIndexed { i, value ->
                    if (i >= 12) return@forEachIndexed
                    val y = top + i * 24.dp.toPx()
                    val color = MathPalette[i % MathPalette.size]
                    drawRoundRect(color, Offset(chartW + 8.dp.toPx(), y + 2.dp.toPx()), Size(10.dp.toPx(), 10.dp.toPx()), CornerRadius(3.dp.toPx()))
                    val label = (categories.getOrNull(i) ?: "项目 ${i + 1}") + "  " + trimNumber(value) + "（" + String.format("%.1f%%", value / total * 100) + "）"
                    drawIntoCanvas { it.nativeCanvas.drawText(label.take(24), chartW + 24.dp.toPx(), y + 11.dp.toPx(), textPaint) }
                }
            }
            return@Canvas
        }

        val topPad = (if (title.isNotBlank()) 22.dp else 12.dp).toPx()
        val bottomPad = (if (interactive) 34.dp else 22.dp).toPx()
        val leftPad = (if (interactive) 42.dp else 30.dp).toPx()
        val rightPad = 12.dp.toPx()
        val plotLeft = leftPad
        val plotRight = w - rightPad
        val plotTop = topPad
        val plotBottom = h - bottomPad
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(1f)

        val allValues = series.flatMap { it.values }
        var minV = allValues.minOrNull() ?: 0.0
        var maxV = allValues.maxOrNull() ?: 1.0
        if (kind == "histogram") minV = 0.0
        if (minV > 0.0) minV = 0.0
        if (maxV < 0.0) maxV = 0.0
        if (abs(maxV - minV) < 1e-12) { maxV += 1.0 }
        val span = maxV - minV
        minV -= span * 0.06
        maxV += span * 0.12
        val valueSpan = maxV - minV
        fun yOf(v: Double): Float = (plotBottom - ((v - minV) / valueSpan * plotH)).toFloat()
        val baseline = yOf(0.0).coerceIn(plotTop, plotBottom)

        // 水平网格与 Y 轴刻度
        val step = niceStep((maxV - minV) / 4.0)
        var tick = ceil(minV / step) * step
        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            while (tick <= maxV + 1e-9) {
                val y = yOf(tick)
                if (y in plotTop..plotBottom) {
                    drawLine(gridColor, Offset(plotLeft, y), Offset(plotRight, y), 1f)
                    if (abs(tick) > step * 1e-6 || kind != "bar") {
                        val txt = trimNumber(tick)
                        nc.drawText(txt, (leftPad - 5.dp.toPx() - textPaint.measureText(txt)).coerceAtLeast(2f), y + 4.dp.toPx(), textPaint)
                    }
                }
                tick += step
            }
        }
        drawLine(axisColor, Offset(plotLeft, baseline), Offset(plotRight, baseline), 1.3.dp.toPx())

        if (title.isNotBlank() && interactive) {
            drawIntoCanvas { it.nativeCanvas.drawText(title.take(32), plotLeft, 15.dp.toPx(), strongPaint) }
        }

        val count = max(categories.size, series.maxOfOrNull { it.values.size } ?: 0)
        val groupW = plotW / count.coerceAtLeast(1)

        fun xCenter(index: Int): Float = plotLeft + groupW * (index + 0.5f)

        when (kind) {
            "bar" -> {
                val groups = series.size
                val barW = (groupW * 0.68f / groups).coerceAtLeast(2f)
                for (i in 0 until count) {
                    val groupStart = xCenter(i) - barW * groups / 2f
                    series.forEachIndexed { s, sr ->
                        val v = sr.values.getOrNull(i) ?: 0.0
                        val x = groupStart + s * barW
                        val y0 = yOf(v); val y1 = baseline
                        val top = min(y0, y1); val bottom = max(y0, y1)
                        val color = MathPalette[s % MathPalette.size]
                        drawRoundRect(color.copy(alpha = 0.85f), Offset(x + 1f, top), Size((barW - 2f).coerceAtLeast(1f), (bottom - top).coerceAtLeast(1f)), CornerRadius(min(3.dp.toPx(), barW / 3f)))
                        if (interactive && groups <= 3) {
                            val txt = trimNumber(v)
                            drawIntoCanvas { canvas ->
                                val ty = if (top - 5.dp.toPx() > plotTop) top - 4.dp.toPx() else top + 12.dp.toPx()
                                canvas.nativeCanvas.drawText(txt, x + barW / 2f - tinyPaint.measureText(txt) / 2f, ty, tinyPaint)
                            }
                        }
                    }
                }
            }
            "line", "area", "scatter" -> {
                series.forEachIndexed { s, sr ->
                    val color = MathPalette[s % MathPalette.size]
                    val points = sr.values.mapIndexed { i, v -> Offset(xCenter(i), yOf(v)) }
                    if (kind != "scatter" && points.size >= 2) {
                        if (kind == "area") {
                            val path = Path()
                            path.moveTo(points.first().x, baseline)
                            points.forEach { path.lineTo(it.x, it.y) }
                            path.lineTo(points.last().x, baseline)
                            path.close()
                            drawPath(path, color.copy(alpha = 0.14f))
                        }
                        val path = Path()
                        points.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
                        drawPath(path, color, style = Stroke(width = (if (interactive) 2.2.dp else 1.7.dp).toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                    points.forEach { p ->
                        drawCircle(t.bgBase, (if (kind == "scatter") 4.2.dp else 3.2.dp).toPx(), p)
                        drawCircle(color, (if (kind == "scatter") 3.4.dp else 2.2.dp).toPx(), p)
                    }
                }
            }
            "histogram" -> {
                val values = series.firstOrNull()?.values ?: return@Canvas
                val n = values.size
                val stepW = if (bins.size > 1) (plotRight - plotLeft) / (bins.size - 1) else plotW / n.coerceAtLeast(1)
                val maxFreq = values.maxOrNull() ?: 1.0
                values.forEachIndexed { i, v ->
                    val x = plotLeft + stepW * i
                    val top = (plotBottom - (v / maxFreq) * plotH).toFloat()
                    val color = MathPalette[i % MathPalette.size]
                    drawRect(color.copy(alpha = 0.55f), Offset(x + 1.5f, top), Size((stepW - 3f).coerceAtLeast(1f), (plotBottom - top).coerceAtLeast(1f)))
                    drawRect(color, Offset(x + 1.5f, top), Size((stepW - 3f).coerceAtLeast(1f), (plotBottom - top).coerceAtLeast(1f)), style = Stroke(1.2.dp.toPx()))
                    if (interactive) {
                        val txt = trimNumber(v)
                        drawIntoCanvas { canvas ->
                            canvas.nativeCanvas.drawText(txt, x + stepW / 2f - tinyPaint.measureText(txt) / 2f, (top - 4.dp.toPx()).coerceAtLeast(plotTop), tinyPaint)
                        }
                    }
                }
                if (bins.size > 1) {
                    val labels = listOf(bins.first(), (bins.first() + bins.last()) / 2, bins.last())
                    val positions = listOf(plotLeft, (plotLeft + plotRight) / 2, plotRight)
                    drawIntoCanvas { canvas ->
                        labels.zip(positions).forEach { (v, x) ->
                            val txt = trimNumber(v)
                            canvas.nativeCanvas.drawText(txt, x - tinyPaint.measureText(txt) / 2f, plotBottom + 14.dp.toPx(), tinyPaint)
                        }
                    }
                }
            }
        }

        // X 轴分类标签
        if (kind != "histogram") {
            val maxLabels = if (groupW < 34.dp.toPx()) (plotW / 34.dp.toPx()).toInt().coerceAtLeast(2) else count
            val stride = ceil(count.toDouble() / maxLabels.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            drawIntoCanvas { canvas ->
                val nc = canvas.nativeCanvas
                for (i in 0 until count step stride) {
                    val raw = categories.getOrNull(i) ?: (i + 1).toString()
                    val txt = raw.take(if (interactive) 8 else 5)
                    val x = (xCenter(i) - textPaint.measureText(txt) / 2f).coerceIn(plotLeft, plotRight - textPaint.measureText(txt))
                    nc.drawText(txt, x, plotBottom + 14.dp.toPx(), textPaint)
                }
            }
        }

        // 图例（多序列时）
        if (interactive && series.size > 1 && kind != "histogram") {
            var lx = plotLeft
            series.forEachIndexed { s, sr ->
                val color = MathPalette[s % MathPalette.size]
                val y = plotTop - 10.dp.toPx()
                drawCircle(color, 4.dp.toPx(), Offset(lx + 4.dp.toPx(), y))
                drawIntoCanvas { it.nativeCanvas.drawText(sr.name.take(10), lx + 12.dp.toPx(), y + 3.5.dp.toPx(), textPaint) }
                lx += 12.dp.toPx() + textPaint.measureText(sr.name.take(10)) + 12.dp.toPx()
            }
        }
    }
}

private fun trimNumber(value: Double): String {
    if (!value.isFinite()) return "—"
    val absV = abs(value)
    return when {
        absV >= 1e9 -> String.format("%.2e", value)
        absV >= 10000 -> String.format("%.1f", value)
        abs(value - Math.round(value)) < 1e-9 -> Math.round(value).toString()
        absV >= 10 -> String.format("%.1f", value)
        absV >= 0.1 -> String.format("%.2f", value)
        else -> String.format("%.3g", value)
    }
}

@Suppress("unused")
private fun polarToCartesian(center: Offset, radius: Float, angleDeg: Double): Offset {
    val rad = Math.toRadians(angleDeg)
    return Offset(center.x + cos(rad).toFloat() * radius, center.y + sin(rad).toFloat() * radius)
}

@Suppress("unused")
private fun angleDegBetween(cx: Float, cy: Float, x: Float, y: Float): Double =
    Math.toDegrees(atan2((y - cy).toDouble(), (x - cx).toDouble()))