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
import androidx.compose.ui.graphics.StrokeJoin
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
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

private data class Vec3f(val x: Float, val y: Float, val z: Float)

@Composable
internal fun SolidView(
    spec: JSONObject,
    modifier: Modifier = Modifier,
    interactive: Boolean = false,
) {
    val t = LocalTokens.current
    val vertices = remember(spec) {
        val arr = spec.optJSONArray("vertices") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val a = arr.optJSONArray(i) ?: return@mapNotNull null
            Vec3f(a.optDouble(0).toFloat(), a.optDouble(1).toFloat(), a.optDouble(2).toFloat())
        }
    }
    val faces = remember(spec) {
        val arr = spec.optJSONArray("faces") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val idx = o.optJSONArray("indices") ?: return@mapNotNull null
            val list = (0 until idx.length()).map { idx.optInt(it) }
            list to o.optString("kind")
        }
    }
    val edges = remember(spec) {
        val arr = spec.optJSONArray("edges") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val a = arr.optJSONArray(i) ?: return@mapNotNull null
            if (a.length() < 2) null else Triple(a.optInt(0), a.optInt(1), a.optString(2))
        }
    }
    val auxEdges = remember(spec) {
        val arr = spec.optJSONArray("auxEdges") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val a = arr.optJSONArray(i) ?: return@mapNotNull null
            if (a.length() < 2) null else Triple(a.optInt(0), a.optInt(1), a.optString(2))
        }
    }
    val labels = remember(spec) {
        val arr = spec.optJSONArray("labels") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val point = o.optJSONArray("point")?.let { p -> Vec3f(p.optDouble(0).toFloat(), p.optDouble(1).toFloat(), p.optDouble(2).toFloat()) }
            val vertex = if (o.has("vertex") && !o.isNull("vertex")) o.optInt("vertex") else null
            Triple(o.optString("text"), point, vertex)
        }
    }
    val auxLabels = remember(spec) {
        val arr = spec.optJSONArray("auxLabels") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val point = o.optJSONArray("point")?.let { p -> Vec3f(p.optDouble(0).toFloat(), p.optDouble(1).toFloat(), p.optDouble(2).toFloat()) } ?: return@mapNotNull null
            o.optString("text") to point
        }
    }
    val center = remember(vertices) {
        if (vertices.isEmpty()) Vec3f(0f, 0f, 0f) else Vec3f(
            (vertices.minOf { it.x } + vertices.maxOf { it.x }) / 2f,
            (vertices.minOf { it.y } + vertices.maxOf { it.y }) / 2f,
            (vertices.minOf { it.z } + vertices.maxOf { it.z }) / 2f,
        )
    }
    val radius = remember(vertices, center) {
        vertices.maxOfOrNull { v ->
            val dx = v.x - center.x; val dy = v.y - center.y; val dz = v.z - center.z
            sqrt(dx * dx + dy * dy + dz * dz)
        }?.coerceAtLeast(0.1f) ?: 1f
    }
    var yaw by remember(spec) { mutableStateOf(-0.62f) }
    var pitch by remember(spec) { mutableStateOf(0.42f) }
    var zoom by remember(spec) { mutableStateOf(1f) }
    val gestureModifier = if (interactive) {
        modifier
            .pointerInput(spec) {
                detectTapGestures(onDoubleTap = { yaw = -0.62f; pitch = 0.42f; zoom = 1f })
            }
            .pointerInput(spec) {
                detectTransformGestures { _, pan, gestureZoom, _ ->
                    yaw += pan.x * 0.011f
                    pitch = (pitch + pan.y * 0.008f).coerceIn(-1.35f, 1.35f)
                    zoom = (zoom * gestureZoom).coerceIn(0.5f, 3.2f)
                }
            }
    } else modifier

    Canvas(modifier = gestureModifier) {
        val w = size.width; val h = size.height
        if (w <= 0f || h <= 0f || vertices.isEmpty()) return@Canvas
        val cy = cos(yaw); val sy = sin(yaw)
        val cp = cos(pitch); val sp = sin(pitch)
        val baseScale = min(w, h) * 0.36f * zoom / radius
        fun rotate(v: Vec3f): Vec3f {
            val x = v.x - center.x; val y = v.y - center.y; val z = v.z - center.z
            val x1 = x * cy - y * sy
            val y1 = x * sy + y * cy
            val z1 = z
            val y2 = y1 * cp - z1 * sp
            val z2 = y1 * sp + z1 * cp
            return Vec3f(x1, y2, z2)
        }
        fun project(r: Vec3f): Offset = Offset(w / 2f + r.x * baseScale, h / 2f - r.z * baseScale)
        val rotated = vertices.map { rotate(it) }
        val projected = rotated.map { project(it) }

        // 背景轻微渐变由页面背景承担；这里画一个柔和的落地椭圆阴影，增强立体落点
        if (rotated.isNotEmpty()) {
            val lowest = rotated.minOf { it.z }
            val shadowCenter = Offset(w / 2f, (h / 2f - lowest * baseScale + 8.dp.toPx()).coerceAtMost(h - 4.dp.toPx()))
            drawOval(t.textPrimary.copy(alpha = 0.045f), topLeft = Offset(shadowCenter.x - radius * baseScale * 0.7f, shadowCenter.y - radius * baseScale * 0.12f),
                size = androidx.compose.ui.geometry.Size(radius * baseScale * 1.4f, radius * baseScale * 0.24f))
        }

        val accent = MathPalette[0]
        val lightDir = Vec3f(0.35f, -0.55f, 0.76f)
        val lightLen = sqrt(lightDir.x * lightDir.x + lightDir.y * lightDir.y + lightDir.z * lightDir.z)
        data class FaceDraw(val indices: List<Int>, val depth: Float, val shade: Float)
        val faceDraws = mutableListOf<FaceDraw>()
        faces.forEach { (indices, _) ->
            if (indices.size < 3) return@forEach
            val rs = indices.mapNotNull { rotated.getOrNull(it) }
            if (rs.size < 3) return@forEach
            val depth = rs.map { it.y }.average().toFloat()
            // 法向量（旋转后坐标，y 为深度）
            val a = rs[0]; val b = rs[1]; val c = rs[2]
            val ux = b.x - a.x; val uy = b.y - a.y; val uz = b.z - a.z
            val vx = c.x - a.x; val vy = c.y - a.y; val vz = c.z - a.z
            val nx = uy * vz - uz * vy
            val ny = uz * vx - ux * vz
            val nz = ux * vy - uy * vx
            val nLen = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
            val dot = abs((nx * lightDir.x + ny * lightDir.y + nz * lightDir.z) / (nLen * lightLen))
            faceDraws += FaceDraw(indices, depth, dot.coerceIn(0f, 1f))
        }
        faceDraws.sortedByDescending { it.depth }.forEach { face ->
            val path = Path()
            face.indices.forEachIndexed { i, idx ->
                val p = projected.getOrNull(idx) ?: return@forEachIndexed
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            path.close()
            val alpha = 0.07f + face.shade * 0.20f
            val tint = Color(
                red = (0.18f + 0.32f * face.shade) * 0.9f + 0.05f,
                green = (0.36f + 0.42f * face.shade) * 0.9f + 0.05f,
                blue = (0.62f + 0.38f * face.shade),
                alpha = alpha,
            )
            drawPath(path, tint)
            drawPath(path, accent.copy(alpha = 0.30f + 0.25f * face.shade), style = Stroke(width = 0.9.dp.toPx(), join = StrokeJoin.Round))
        }

        // 主边
        edges.forEach { (a, b, style) ->
            val p0 = projected.getOrNull(a) ?: return@forEach
            val p1 = projected.getOrNull(b) ?: return@forEach
            val dashed = style == "dashed" || style == "aux"
            drawLine(
                accent.copy(alpha = if (dashed) 0.55f else 0.95f), p0, p1,
                strokeWidth = (if (style == "major") 1.9.dp else 1.35.dp).toPx(), cap = StrokeCap.Round,
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 5.dp.toPx())) else null,
            )
        }
        // 辅助线（高、半径、坐标轴等）
        auxEdges.forEach { (a, b, _) ->
            val p0 = projected.getOrNull(a) ?: return@forEach
            val p1 = projected.getOrNull(b) ?: return@forEach
            drawLine(MathPalette[2].copy(alpha = 0.75f), p0, p1, strokeWidth = 1.2.dp.toPx(), cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())))
        }

        // 标签
        val labelPaint = Paint().apply {
            color = t.textPrimary.copy(alpha = 0.88f).toArgb()
            textSize = 11.dp.toPx()
            isAntiAlias = true
            setShadowLayer(3.dp.toPx(), 0f, 1.dp.toPx(), t.bgBase.copy(alpha = 0.8f).toArgb())
        }
        val auxPaint = Paint().apply {
            color = t.textTertiary.toArgb()
            textSize = 10.dp.toPx()
            isAntiAlias = true
        }
        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            labels.take(48).forEach { (text, point, vertex) ->
                val p = when {
                    vertex != null && vertex in projected.indices -> projected[vertex]
                    point != null -> project(rotate(point))
                    else -> null
                } ?: return@forEach
                nc.drawText(text, p.x + 5.dp.toPx(), p.y - 5.dp.toPx(), labelPaint)
            }
            auxLabels.take(16).forEach { (text, point) ->
                val p = project(rotate(point))
                nc.drawText(text.take(14), p.x + 5.dp.toPx(), p.y - 5.dp.toPx(), auxPaint)
            }
        }
    }
}