package com.wizard.wmb.core.math

import kotlin.math.PI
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

data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Double) = Vec3(x * k, y * k, z * k)
    fun dot(o: Vec3): Double = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3): Vec3 = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun norm(): Double = sqrt(x * x + y * y + z * z)
    fun normalized(): Vec3 {
        val n = norm()
        if (n < 1e-14) throw MathFailure("零向量无法归一化。")
        return Vec3(x / n, y / n, z / n)
    }
}

data class SolidFace(val indices: List<Int>, val kind: String = "side")
data class SolidEdge(val a: Int, val b: Int, val style: String = "solid")
data class SolidLabel(val text: String, val point: Vec3, val vertex: Int? = null, val kind: String = "vertex")
data class SectionPlane(val normal: Vec3, val point: Vec3)
data class SolidMetric(val title: String, val plain: String, val latex: String)

data class SolidPart(
    val shape: String,
    val params: Map<String, Double>,
    val offset: Vec3 = Vec3(0.0, 0.0, 0.0),
    val name: String = "",
    val profile: List<Pair<Double, Double>>? = null,
    val polyhedron: String = "",
)

data class SolidResult(
    val shape: String,
    val vertices: List<Vec3>,
    val faces: List<SolidFace>,
    val edges: List<SolidEdge>,
    val auxEdges: List<SolidEdge>,
    val labels: List<SolidLabel>,
    val auxLabels: List<SolidLabel>,
    val metrics: List<SolidMetric>,
    val steps: List<MathStep>,
    val warnings: List<String>,
    val verification: String,
    val section: SectionPlane?,
    val parts: List<SolidResult> = emptyList(),
    val volume: Double? = null,
    val surfaceArea: Double? = null,
)

object MathSolidEngine {

    private class Builder(val interior: Vec3) {
        val vertices = mutableListOf<Vec3>()
        val faces = mutableListOf<SolidFace>()
        val edges = mutableListOf<SolidEdge>()
        val auxEdges = mutableListOf<SolidEdge>()
        val labels = mutableListOf<SolidLabel>()
        val auxLabels = mutableListOf<SolidLabel>()

        fun addVertex(v: Vec3): Int {
            vertices += v
            return vertices.size - 1
        }

        fun addFace(rawIndices: List<Int>, kind: String = "side") {
            if (rawIndices.size < 3) return
            val duplicates = rawIndices.distinct().size != rawIndices.size
            if (duplicates) return
            var indices = rawIndices
            val p0 = vertices[indices[0]]
            var normal = Vec3(0.0, 0.0, 0.0)
            var found = false
            for (i in 1 until indices.size - 1) {
                val n = (vertices[indices[i]] - p0).cross(vertices[indices[i + 1]] - p0)
                if (n.norm() > 1e-12) { normal = n; found = true; break }
            }
            if (!found) return
            val centroid = indices.map { vertices[it] }.reduce { a, b -> a + b } * (1.0 / indices.size)
            if (normal.dot(centroid - interior) < 0) indices = indices.reversed()
            faces += SolidFace(indices, kind)
        }

        fun addEdge(a: Int, b: Int, style: String = "solid") {
            if (a == b) return
            val exists = edges.any { (it.a == a && it.b == b) || (it.a == b && it.b == a) }
            if (!exists) edges += SolidEdge(a, b, style)
        }

        fun addAuxEdge(a: Int, b: Int) {
            if (a == b) return
            if (auxEdges.none { (it.a == a && it.b == b) || (it.a == b && it.b == a) }) auxEdges += SolidEdge(a, b)
        }

        fun label(text: String, point: Vec3, kind: String = "vertex", vertex: Int? = null) {
            labels += SolidLabel(text, point, vertex, kind)
        }

        fun auxLabel(text: String, point: Vec3) {
            auxLabels += SolidLabel(text, point, null, "aux")
        }
    }

    private fun ring(b: Builder, z: Double, n: Int, radius: Double, phase: Double = 0.0): IntArray =
        IntArray(n) { i ->
            val theta = phase + 2 * PI * i / n
            b.addVertex(Vec3(radius * cos(theta), radius * sin(theta), z))
        }

    private fun round(v: Double, digits: Int = 8): Double = Math.round(v * 10.0.pow(digits)) / 10.0.pow(digits)
    private fun num(v: Double): String = MathText.number(v)
    private fun lx(v: Double): String = MathText.numberLatex(v)

    private fun vertexLetter(i: Int): String = if (i < 26) ('A'.code + i).toChar().toString() else "V${i + 1}"

    // —— 网格自检与结果封装 ——

    private fun triangulate(face: SolidFace): List<Triple<Int, Int, Int>> {
        val result = mutableListOf<Triple<Int, Int, Int>>()
        for (i in 1 until face.indices.size - 1) result += Triple(face.indices[0], face.indices[i], face.indices[i + 1])
        return result
    }

    private fun meshVolume(vertices: List<Vec3>, faces: List<SolidFace>): Double {
        var sum = 0.0
        for (face in faces) for ((a, b, c) in triangulate(face)) {
            sum += vertices[a].dot(vertices[b].cross(vertices[c])) / 6.0
        }
        return abs(sum)
    }

    private fun meshArea(vertices: List<Vec3>, faces: List<SolidFace>): Double {
        var sum = 0.0
        for (face in faces) for ((a, b, c) in triangulate(face)) {
            sum += (vertices[b] - vertices[a]).cross(vertices[c] - vertices[a]).norm() / 2.0
        }
        return sum
    }

    private fun finish(
        shape: String,
        b: Builder,
        metrics: List<SolidMetric>,
        steps: List<MathStep>,
        warnings: List<String>,
        section: SectionPlane?,
        expectedVolume: Double? = null,
        expectedArea: Double? = null,
        extraVerification: String = "",
        parts: List<SolidResult> = emptyList(),
    ): SolidResult {
        val meshV = meshVolume(b.vertices, b.faces)
        val meshS = meshArea(b.vertices, b.faces)
        val verifyParts = mutableListOf<String>()
        if (expectedVolume != null) {
            val err = abs(meshV - expectedVolume)
            verifyParts += "体积公式 ${num(expectedVolume)} vs 网格积分 ${num(meshV)}（偏差 ${num(err)}）"
        }
        if (expectedArea != null) {
            val err = abs(meshS - expectedArea)
            verifyParts += "表面积公式 ${num(expectedArea)} vs 网格累加 ${num(meshS)}（偏差 ${num(err)}）"
        }
        val euler = b.vertices.size - b.edges.size + b.faces.size
        val verification = buildString {
            if (verifyParts.isNotEmpty()) append("网格自检：").append(verifyParts.joinToString("；")).append("。")
            if (extraVerification.isNotBlank()) append("；").append(extraVerification)
        }.ifBlank { "三维场景已生成。" }
        return SolidResult(
            shape = shape,
            vertices = b.vertices,
            faces = b.faces,
            edges = b.edges,
            auxEdges = b.auxEdges,
            labels = b.labels,
            auxLabels = b.auxLabels,
            metrics = metrics,
            steps = steps,
            warnings = warnings,
            verification = verification,
            section = section,
            parts = parts,
            volume = expectedVolume,
            surfaceArea = expectedArea,
        )
    }

    // —— 柱 / 锥 / 台 ——

    fun prism(radius: Double, height: Double, sides: Int, oblique: Double = 0.0): SolidResult {
        val n = sides.coerceIn(3, 8)
        if (radius <= 0 || height <= 0) throw MathFailure("棱柱的底面外接圆半径和高度必须为正。")
        val b = Builder(Vec3(0.0, 0.0, 0.0))
        val bottom = ring(b, -height / 2, n, radius)
        val top = ring(b, height / 2, n, radius)
        val sideEdges = mutableListOf<Int>()
        for (i in 0 until n) {
            val j = (i + 1) % n
            b.addFace(listOf(bottom[i], bottom[j], top[j], top[i]), "side")
            b.addEdge(bottom[i], bottom[j]); b.addEdge(top[i], top[j]); b.addEdge(bottom[i], top[i])
        }
        b.addFace(bottom.toList(), "base"); b.addFace(top.toList(), "top")
        for (i in 0 until n) {
            b.label(vertexLetter(i), b.vertices[bottom[i]], "vertex", bottom[i])
            b.label(vertexLetter(i) + "′", b.vertices[top[i]], "vertex", top[i])
        }
        val side = 2 * radius * sin(PI / n)
        val baseArea = 0.5 * n * radius * radius * sin(2 * PI / n)
        val perimeter = n * side
        val volume = baseArea * height
        val lateral = perimeter * height
        val total = 2 * baseArea + lateral
        val metrics = listOf(
            SolidMetric("底面边长", num(side), lx(side)),
            SolidMetric("底面积", num(baseArea), lx(baseArea)),
            SolidMetric("侧面积", num(lateral), lx(lateral)),
            SolidMetric("表面积", num(total), lx(total)),
            SolidMetric("体积", num(volume), lx(volume)),
        )
        val steps = listOf(
            MathStep("底面积", "S = \\frac12 n R^2 \\sin\\frac{2\\pi}{n} = ${lx(baseArea)}", "正 n 边形面积"),
            MathStep("体积", "V = S_{底} \\cdot h = ${lx(baseArea)} \\times ${lx(height)} = ${lx(volume)}", "柱体体积公式"),
            MathStep("侧面积", "S_{侧} = 底面周长 \\times 高 = ${lx(perimeter)} \\times ${lx(height)} = ${lx(lateral)}", "直棱柱侧面积"),
        )
        return finish("prism", b, metrics, steps, emptyList(), SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)
    }

    fun cylinder(radius: Double, height: Double): SolidResult {
        if (radius <= 0 || height <= 0) throw MathFailure("圆柱的半径和高度必须为正。")
        val n = 48
        val b = Builder(Vec3(0.0, 0.0, 0.0))
        val bottom = ring(b, -height / 2, n, radius)
        val top = ring(b, height / 2, n, radius)
        for (i in 0 until n) {
            val j = (i + 1) % n
            b.addFace(listOf(bottom[i], bottom[j], top[j], top[i]), "side")
            b.addEdge(bottom[i], bottom[j]); b.addEdge(top[i], top[j])
        }
        for (i in 0 until n step (n / 4)) { if (i + n / 4 < n) b.addEdge(bottom[i], top[i]) }
        b.addFace(bottom.toList(), "base"); b.addFace(top.toList(), "top")
        val ob = b.addVertex(Vec3(0.0, 0.0, -height / 2)); val ot = b.addVertex(Vec3(0.0, 0.0, height / 2))
        b.addAuxEdge(ob, ot); b.addAuxEdge(ob, bottom[0])
        b.auxLabel("O", Vec3(0.0, 0.0, -height / 2)); b.auxLabel("O′", Vec3(0.0, 0.0, height / 2))
        b.auxLabel("h", Vec3(0.0, 0.0, 0.0).let { Vec3(0.22, 0.0, 0.0) }); b.auxLabel("r", Vec3(radius / 2, 0.0, -height / 2 + 0.18))
        val baseArea = PI * radius * radius
        val lateral = 2 * PI * radius * height
        val total = 2 * baseArea + lateral
        val volume = baseArea * height
        val diagonal = hypot(2 * radius, height)
        val metrics = listOf(
            SolidMetric("底面半径 r", num(radius), lx(radius)),
            SolidMetric("底面积", num(baseArea), lx(baseArea)),
            SolidMetric("侧面积", num(lateral), lx(lateral)),
            SolidMetric("表面积", num(total), lx(total)),
            SolidMetric("体积", num(volume), lx(volume)),
            SolidMetric("轴截面面积", num(2 * radius * height), lx(2 * radius * height)),
            SolidMetric("轴截面对角线", num(diagonal), lx(diagonal)),
        )
        val steps = listOf(
            MathStep("底面积", "S_{底} = \\pi r^2 = ${lx(baseArea)}", "圆面积"),
            MathStep("侧面积", "S_{侧} = 2\\pi r h = ${lx(lateral)}", "圆柱侧面积展开为矩形"),
            MathStep("体积", "V = \\pi r^2 h = ${lx(volume)}", "柱体体积公式"),
        )
        return finish("cylinder", b, metrics, steps, emptyList(), SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)
    }

    fun pyramid(radius: Double, height: Double, sides: Int): SolidResult {
        val n = sides.coerceIn(3, 8)
        if (radius <= 0 || height <= 0) throw MathFailure("棱锥的底面外接圆半径和高度必须为正。")
        val b = Builder(Vec3(0.0, 0.0, -height / 6))
        val base = ring(b, -height / 2, n, radius)
        val apex = b.addVertex(Vec3(0.0, 0.0, height / 2))
        for (i in 0 until n) {
            val j = (i + 1) % n
            b.addFace(listOf(base[i], base[j], apex), "side")
            b.addEdge(base[i], base[j]); b.addEdge(base[i], apex)
        }
        b.addFace(base.toList(), "base")
        for (i in 0 until n) b.label(vertexLetter(i), b.vertices[base[i]], "vertex", base[i])
        b.label("S", Vec3(0.0, 0.0, height / 2), "vertex", apex)
        val side = 2 * radius * sin(PI / n)
        val apothem = radius * cos(PI / n)
        val slant = sqrt(height * height + apothem * apothem)
        val lateralEdge = sqrt(height * height + radius * radius)
        val baseArea = 0.5 * n * radius * radius * sin(2 * PI / n)
        val perimeter = n * side
        val lateral = perimeter * slant / 2
        val total = baseArea + lateral
        val volume = baseArea * height / 3
        val metrics = listOf(
            SolidMetric("底面边长", num(side), lx(side)),
            SolidMetric("底面积", num(baseArea), lx(baseArea)),
            SolidMetric("斜高（侧面高）", num(slant), lx(slant)),
            SolidMetric("侧棱长", num(lateralEdge), lx(lateralEdge)),
            SolidMetric("侧面积", num(lateral), lx(lateral)),
            SolidMetric("表面积", num(total), lx(total)),
            SolidMetric("体积", num(volume), lx(volume)),
        )
        val steps = listOf(
            MathStep("斜高", "l = \\sqrt{h^2 + a_p^2} = ${lx(slant)}", "勾股定理", detail = "a_p 为底面正 n 边形的边心距 ${num(apothem)}。"),
            MathStep("侧面积", "S_{侧} = \\frac12 P l = ${lx(lateral)}", "正棱锥侧面积"),
            MathStep("体积", "V = \\frac13 S_{底} h = ${lx(volume)}", "锥体体积公式"),
        )
        return finish("pyramid", b, metrics, steps, emptyList(), SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)
    }

    fun cone(radius: Double, height: Double): SolidResult {
        if (radius <= 0 || height <= 0) throw MathFailure("圆锥的半径和高度必须为正。")
        val n = 48
        val b = Builder(Vec3(0.0, 0.0, -height / 6))
        val base = ring(b, -height / 2, n, radius)
        val apex = b.addVertex(Vec3(0.0, 0.0, height / 2))
        for (i in 0 until n) {
            val j = (i + 1) % n
            b.addFace(listOf(base[i], base[j], apex), "side")
            b.addEdge(base[i], base[j])
        }
        for (i in 0 until n step (n / 4)) b.addEdge(base[i], apex)
        b.addFace(base.toList(), "base")
        val ob = b.addVertex(Vec3(0.0, 0.0, -height / 2))
        b.addAuxEdge(ob, apex); b.addAuxEdge(ob, base[0])
        b.auxLabel("O", Vec3(0.0, 0.0, -height / 2)); b.label("S", Vec3(0.0, 0.0, height / 2), "vertex", apex)
        b.auxLabel("h", Vec3(0.22, 0.0, 0.0)); b.auxLabel("r", Vec3(radius / 2, 0.0, -height / 2 + 0.18))
        val slant = sqrt(radius * radius + height * height)
        val baseArea = PI * radius * radius
        val lateral = PI * radius * slant
        val total = baseArea + lateral
        val volume = baseArea * height / 3
        val sectorAngle = 2 * PI * radius / slant
        val metrics = listOf(
            SolidMetric("底面半径 r", num(radius), lx(radius)),
            SolidMetric("母线长 l", num(slant), lx(slant)),
            SolidMetric("底面积", num(baseArea), lx(baseArea)),
            SolidMetric("侧面积", num(lateral), lx(lateral)),
            SolidMetric("表面积", num(total), lx(total)),
            SolidMetric("体积", num(volume), lx(volume)),
            SolidMetric("侧面展开扇形圆心角", num(Math.toDegrees(sectorAngle)) + "°", lx(Math.toDegrees(sectorAngle)) + "^\\circ"),
        )
        val steps = listOf(
            MathStep("母线", "l = \\sqrt{r^2 + h^2} = ${lx(slant)}", "勾股定理"),
            MathStep("侧面积", "S_{侧} = \\pi r l = ${lx(lateral)}", "圆锥侧面积"),
            MathStep("体积", "V = \\frac13 \\pi r^2 h = ${lx(volume)}", "锥体体积公式"),
        )
        return finish("cone", b, metrics, steps, emptyList(), SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)
    }

    fun frustum(r1: Double, r2: Double, height: Double, sides: Int? = null): SolidResult {
        if (r1 <= 0 || r2 < 0 || height <= 0) throw MathFailure("圆台/棱台要求 r1>0、r2≥0、height>0。")
        if (abs(r1 - r2) < 1e-12) throw MathFailure("上下底面半径相等时为柱体，请使用 cylinder/prism。")
        if (r2 == 0.0) return cone(r1, height)
        val n = sides?.coerceIn(3, 12) ?: 48
        val isCircle = sides == null
        val b = Builder(Vec3(0.0, 0.0, 0.0))
        val bottom = ring(b, -height / 2, n, r1)
        val top = ring(b, height / 2, n, r2)
        for (i in 0 until n) {
            val j = (i + 1) % n
            b.addFace(listOf(bottom[i], bottom[j], top[j], top[i]), "side")
            b.addEdge(bottom[i], bottom[j]); b.addEdge(top[i], top[j])
        }
        if (isCircle) {
            for (i in 0 until n step (n / 4)) b.addEdge(bottom[i], top[i])
        } else {
            for (i in 0 until n) b.addEdge(bottom[i], top[i])
        }
        b.addFace(bottom.toList(), "base"); b.addFace(top.toList(), "top")
        if (!isCircle) {
            for (i in 0 until n) {
                b.label(vertexLetter(i), b.vertices[bottom[i]], "vertex", bottom[i])
                b.label(vertexLetter(i) + "′", b.vertices[top[i]], "vertex", top[i])
            }
        } else {
            val ob = b.addVertex(Vec3(0.0, 0.0, -height / 2)); val ot = b.addVertex(Vec3(0.0, 0.0, height / 2))
            b.addAuxEdge(ob, ot); b.addAuxEdge(ob, bottom[0]); b.addAuxEdge(ot, top[0])
            b.auxLabel("O", Vec3(0.0, 0.0, -height / 2)); b.auxLabel("O′", Vec3(0.0, 0.0, height / 2))
            b.auxLabel("h", Vec3(0.22, 0.0, 0.0)); b.auxLabel("r", Vec3(r1 / 2, 0.0, -height / 2 + 0.18))
            b.auxLabel("r′", Vec3(r2 / 2, 0.0, height / 2 + 0.18))
        }
        val apothem1 = r1 * cos(PI / n); val apothem2 = r2 * cos(PI / n)
        val slant = sqrt(height * height + (if (isCircle) (r1 - r2).pow(2) else (apothem1 - apothem2).pow(2)))
        val baseArea = if (isCircle) PI * r1 * r1 else 0.5 * n * r1 * r1 * sin(2 * PI / n)
        val topArea = if (isCircle) PI * r2 * r2 else 0.5 * n * r2 * r2 * sin(2 * PI / n)
        val perimeter1 = if (isCircle) 2 * PI * r1 else 2 * n * r1 * sin(PI / n)
        val perimeter2 = if (isCircle) 2 * PI * r2 else 2 * n * r2 * sin(PI / n)
        val lateral = 0.5 * (perimeter1 + perimeter2) * slant
        val total = baseArea + topArea + lateral
        val volume = height / 3.0 * (baseArea + topArea + sqrt(baseArea * topArea))
        val metrics = listOf(
            SolidMetric("母线/斜高 l", num(slant), lx(slant)),
            SolidMetric("下底面积 S₁", num(baseArea), lx(baseArea)),
            SolidMetric("上底面积 S₂", num(topArea), lx(topArea)),
            SolidMetric("侧面积", num(lateral), lx(lateral)),
            SolidMetric("表面积", num(total), lx(total)),
            SolidMetric("体积", num(volume), lx(volume)),
            SolidMetric("体积（中截面近似式）", num(0.5 * (baseArea + topArea) * height), "\\text{近似}"),
        )
        val steps = listOf(
            MathStep("母线", "l = \\sqrt{h^2 + (r_1-r_2)^2} = ${lx(slant)}", "勾股定理"),
            MathStep("侧面积", "S_{侧} = \\frac12 (C_1 + C_2) l = ${lx(lateral)}", "台体侧面积"),
            MathStep("体积", "V = \\frac{h}{3}(S_1 + S_2 + \\sqrt{S_1S_2}) = ${lx(volume)}", "台体体积公式", detail = "公式同样适用于棱台（S₁、S₂ 为上下底面积）。"),
        )
        return finish(if (isCircle) "frustum" else "pyramid_frustum", b, metrics, steps, emptyList(), SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)
    }

    // —— 球与半球 ——

    fun sphere(radius: Double): SolidResult {
        if (radius <= 0) throw MathFailure("球的半径必须为正。")
        val slices = 32; val stacks = 16
        val b = Builder(Vec3(0.0, 0.0, 0.0))
        val top = b.addVertex(Vec3(0.0, 0.0, radius))
        val rings = mutableListOf<IntArray>()
        for (latIndex in 1 until stacks) {
            val lat = PI / 2 - PI * latIndex / stacks
            val z = radius * sin(lat); val rr = radius * cos(lat)
            rings += ring(b, z, slices, rr)
        }
        val bottom = b.addVertex(Vec3(0.0, 0.0, -radius))
        // 顶盖
        for (j in 0 until slices) {
            val j2 = (j + 1) % slices
            b.addFace(listOf(rings[0][j], rings[0][j2], top), "side")
        }
        for (i in 0 until rings.size - 1) {
            for (j in 0 until slices) {
                val j2 = (j + 1) % slices
                b.addFace(listOf(rings[i][j], rings[i][j2], rings[i + 1][j2], rings[i + 1][j]), "side")
            }
        }
        for (j in 0 until slices) {
            val j2 = (j + 1) % slices
            b.addFace(listOf(rings.last()[j2], rings.last()[j], bottom), "side")
        }
        // 赤道与两条经线
        val equator = ring(b, 0.0, slices, radius)
        for (j in 0 until slices) b.addEdge(equator[j], equator[(j + 1) % slices])
        for (plane in listOf(0.0, PI / 2)) {
            val prev = mutableListOf<Int>()
            for (k in 0..stacks) {
                val lat = -PI / 2 + PI * k / stacks
                if (k == 0) prev += bottom
                else if (k == stacks) prev += top
                else {
                    val z = radius * sin(lat); val rr = radius * cos(lat)
                    prev += b.addVertex(Vec3(rr * cos(plane), rr * sin(plane), z))
                }
            }
            for (k in 1 until prev.size) b.addEdge(prev[k - 1], prev[k])
        }
        val center = b.addVertex(Vec3(0.0, 0.0, 0.0)); val surf = b.addVertex(Vec3(radius, 0.0, 0.0))
        b.addAuxEdge(center, surf)
        b.auxLabel("O", Vec3(0.0, 0.0, 0.0)); b.auxLabel("r", Vec3(radius / 2, 0.0, 0.18))
        val volume = 4.0 / 3.0 * PI * radius.pow(3)
        val area = 4 * PI * radius * radius
        val metrics = listOf(
            SolidMetric("半径 r", num(radius), lx(radius)),
            SolidMetric("直径 d", num(2 * radius), lx(2 * radius)),
            SolidMetric("表面积", num(area), lx(area)),
            SolidMetric("体积", num(volume), lx(volume)),
            SolidMetric("大圆面积", num(PI * radius * radius), lx(PI * radius * radius)),
        )
        val steps = listOf(
            MathStep("表面积", "S = 4\\pi r^2 = ${lx(area)}", "球面面积公式"),
            MathStep("体积", "V = \\frac43 \\pi r^3 = ${lx(volume)}", "球体体积公式"),
        )
        return finish("sphere", b, metrics, steps, emptyList(), SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, area)
    }

    fun hemisphere(radius: Double): SolidResult {
        if (radius <= 0) throw MathFailure("半球的半径必须为正。")
        val slices = 32; val stacks = 8
        val b = Builder(Vec3(0.0, 0.0, radius / 4))
        val rings = mutableListOf<IntArray>()
        val bottomRing = ring(b, 0.0, slices, radius)
        for (latIndex in 1 until stacks) {
            val lat = PI * latIndex / (2 * stacks)
            val z = radius * sin(lat); val rr = radius * cos(lat)
            rings += ring(b, z, slices, rr)
        }
        val top = b.addVertex(Vec3(0.0, 0.0, radius))
        for (j in 0 until slices) {
            val j2 = (j + 1) % slices
            b.addFace(listOf(bottomRing[j], bottomRing[j2], rings[0][j2], rings[0][j]), "side")
        }
        for (i in 0 until rings.size - 1) {
            for (j in 0 until slices) {
                val j2 = (j + 1) % slices
                b.addFace(listOf(rings[i][j], rings[i][j2], rings[i + 1][j2], rings[i + 1][j]), "side")
            }
        }
        for (j in 0 until slices) {
            val j2 = (j + 1) % slices
            b.addFace(listOf(rings.last()[j], rings.last()[j2], top), "side")
        }
        b.addFace(bottomRing.toList(), "base")
        for (j in 0 until slices) b.addEdge(bottomRing[j], bottomRing[(j + 1) % slices])
        for (plane in listOf(0.0, PI / 2)) {
            val prev = mutableListOf<Int>()
            val startIndex = ((plane / (2 * PI)) * slices).toInt().coerceIn(0, slices - 1)
            for (k in 0..stacks) {
                val lat = PI / 2 * k / stacks
                if (k == stacks) prev += top
                else if (k == 0) prev += bottomRing[startIndex]
                else {
                    val z = radius * sin(lat); val rr = radius * cos(lat)
                    prev += b.addVertex(Vec3(rr * cos(plane), rr * sin(plane), z))
                }
            }
            for (k in 1 until prev.size) b.addEdge(prev[k - 1], prev[k])
        }
        b.auxLabel("O", Vec3(0.0, 0.0, 0.0)); b.auxLabel("r", Vec3(radius / 2, 0.0, 0.12))
        val volume = 2.0 / 3.0 * PI * radius.pow(3)
        val curved = 2 * PI * radius * radius
        val total = 3 * PI * radius * radius
        val metrics = listOf(
            SolidMetric("半径 r", num(radius), lx(radius)),
            SolidMetric("曲面面积", num(curved), lx(curved)),
            SolidMetric("底面积", num(PI * radius * radius), lx(PI * radius * radius)),
            SolidMetric("表面积", num(total), lx(total)),
            SolidMetric("体积", num(volume), lx(volume)),
        )
        val steps = listOf(
            MathStep("表面积", "S = 2\\pi r^2 + \\pi r^2 = ${lx(total)}", "半球曲面 + 底面圆"),
            MathStep("体积", "V = \\frac23 \\pi r^3 = ${lx(volume)}", "半球体积"),
        )
        return finish("hemisphere", b, metrics, steps, emptyList(), SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)
    }

    // —— 正多面体 ——

    private fun icosahedronVertices(): List<Vec3> {
        val phi = (1 + sqrt(5.0)) / 2
        val list = mutableListOf<Vec3>()
        for (s1 in listOf(-1.0, 1.0)) for (s2 in listOf(-1.0, 1.0)) {
            list += Vec3(0.0, s1, s2 * phi)
            list += Vec3(s1, s2 * phi, 0.0)
            list += Vec3(s2 * phi, 0.0, s1)
        }
        return list
    }

    private fun dodecahedronVertices(): List<Vec3> {
        val phi = (1 + sqrt(5.0)) / 2
        val inv = 1.0 / phi
        val list = mutableListOf<Vec3>()
        for (s1 in listOf(-1.0, 1.0)) for (s2 in listOf(-1.0, 1.0)) for (s3 in listOf(-1.0, 1.0)) list += Vec3(s1, s2, s3)
        for (s1 in listOf(-1.0, 1.0)) for (s2 in listOf(-1.0, 1.0)) {
            list += Vec3(0.0, s1 * inv, s2 * phi)
            list += Vec3(s1 * inv, s2 * phi, 0.0)
            list += Vec3(s2 * phi, 0.0, s1 * inv)
        }
        return list
    }

    fun regularPolyhedron(name: String, edge: Double): SolidResult {
        if (edge <= 0) throw MathFailure("正多面体的棱长必须为正。")
        val key = name.lowercase()
        val b = Builder(Vec3(0.0, 0.0, 0.0))
        var labelsCount = 0
        var faceKinds: List<List<Int>>
        var volumeFormula: Double
        var areaFormula: Double
        var volumeLatex: String
        var areaLatex: String
        var diagNote = ""
        var charFaces = 0
        when (key) {
            "tetrahedron", "tetra", "正四面体" -> {
                val raw = listOf(Vec3(1.0, 1.0, 1.0), Vec3(1.0, -1.0, -1.0), Vec3(-1.0, 1.0, -1.0), Vec3(-1.0, -1.0, 1.0))
                val scale = edge / (2 * sqrt(2.0))
                val ids = raw.map { b.addVertex(it * scale) }
                faceKinds = listOf(listOf(0, 1, 2), listOf(0, 1, 3), listOf(0, 2, 3), listOf(1, 2, 3))
                labelsCount = 4; charFaces = 4
                volumeFormula = edge.pow(3) / (6 * sqrt(2.0)); areaFormula = sqrt(3.0) * edge * edge
                volumeLatex = "\\frac{a^3}{6\\sqrt2} = ${lx(volumeFormula)}"; areaLatex = "\\sqrt3 a^2 = ${lx(areaFormula)}"
                // 补上顶点标签
                ids.forEachIndexed { i, id -> b.label(vertexLetter(i), b.vertices[id], "vertex", id) }
            }
            "cube", "hexahedron", "正方体", "立方体" -> {
                val s = edge / 2
                val raw = listOf(
                    Vec3(-s, -s, -s), Vec3(s, -s, -s), Vec3(s, s, -s), Vec3(-s, s, -s),
                    Vec3(-s, -s, s), Vec3(s, -s, s), Vec3(s, s, s), Vec3(-s, s, s),
                )
                val ids = raw.map { b.addVertex(it) }
                faceKinds = listOf(
                    listOf(0, 1, 2, 3), listOf(4, 5, 6, 7),
                    listOf(0, 1, 5, 4), listOf(1, 2, 6, 5), listOf(2, 3, 7, 6), listOf(3, 0, 4, 7),
                )
                labelsCount = 8; charFaces = 6
                volumeFormula = edge.pow(3); areaFormula = 6 * edge * edge
                volumeLatex = "a^3 = ${lx(volumeFormula)}"; areaLatex = "6a^2 = ${lx(areaFormula)}"
                diagNote = "面对角线 √2a = ${num(edge * sqrt(2.0))}，体对角线 √3a = ${num(edge * sqrt(3.0))}"
                ids.forEachIndexed { i, id -> b.label(vertexLetter(i), b.vertices[id], "vertex", id) }
            }
            "octahedron", "octa", "正八面体" -> {
                val scale = edge / sqrt(2.0)
                val raw = listOf(Vec3(1.0, 0.0, 0.0), Vec3(-1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, -1.0, 0.0), Vec3(0.0, 0.0, 1.0), Vec3(0.0, 0.0, -1.0))
                raw.forEach { b.addVertex(it * scale) }
                faceKinds = listOf(
                    listOf(0, 2, 4), listOf(2, 1, 4), listOf(1, 3, 4), listOf(3, 0, 4),
                    listOf(2, 0, 5), listOf(1, 2, 5), listOf(3, 1, 5), listOf(0, 3, 5),
                )
                labelsCount = 6; charFaces = 8
                volumeFormula = sqrt(2.0) / 3 * edge.pow(3); areaFormula = 2 * sqrt(3.0) * edge * edge
                volumeLatex = "\\frac{\\sqrt2}{3} a^3 = ${lx(volumeFormula)}"; areaLatex = "2\\sqrt3 a^2 = ${lx(areaFormula)}"
                for (i in 0 until 6) b.label(vertexLetter(i), b.vertices[i], "vertex", i)
            }
            "dodecahedron", "dodeca", "正十二面体" -> {
                val raw = dodecahedronVertices()
                // 边长 = 2/φ → 缩放
                val phi = (1 + sqrt(5.0)) / 2
                val scale = edge / (2.0 / phi)
                raw.forEach { b.addVertex(it * scale) }
                val normals = icosahedronVertices().map { it.normalized() }
                faceKinds = mutableListOf()
                val eps = 1e-6
                for (n in normals) {
                    val dots = raw.map { it.dot(n) }
                    val maxDot = dots.maxOrNull() ?: 0.0
                    val faceVertices = raw.indices.filter { abs(dots[it] - maxDot) < 1e-5 }
                    if (faceVertices.size != 5) continue
                    // 以法向为轴排序
                    val center = faceVertices.map { raw[it] }.reduce { a, c -> a + c } * 0.2
                    val helper = if (abs(n.z) < 0.9) Vec3(0.0, 0.0, 1.0) else Vec3(1.0, 0.0, 0.0)
                    val ux = helper.cross(n).normalized()
                    val uy = n.cross(ux).normalized()
                    val sorted = faceVertices.sortedBy { id ->
                        val d = raw[id] - center
                        atan2(d.dot(uy), d.dot(ux))
                    }
                    faceKinds += sorted
                }
                if (faceKinds.size != 12) throw MathFailure("正十二面体面生成失败（得到 ${faceKinds.size} 个面）。")
                charFaces = 12
                volumeFormula = (15 + 7 * sqrt(5.0)) / 4 * edge.pow(3)
                areaFormula = 3 * sqrt(25 + 10 * sqrt(5.0)) * edge * edge
                volumeLatex = "\\frac{15+7\\sqrt5}{4} a^3 = ${lx(volumeFormula)}"; areaLatex = "3\\sqrt{25+10\\sqrt5} a^2 = ${lx(areaFormula)}"
            }
            "icosahedron", "icosa", "正二十面体" -> {
                val raw = icosahedronVertices()
                val scale = edge / 2.0
                raw.forEach { b.addVertex(it * scale) }
                val edgeDist = 2.0
                val faces = mutableListOf<List<Int>>()
                for (i in raw.indices) for (j in i + 1 until raw.size) for (k in j + 1 until raw.size) {
                    if (abs(raw[i].minus(raw[j]).norm() - edgeDist) < 1e-4 &&
                        abs(raw[i].minus(raw[k]).norm() - edgeDist) < 1e-4 &&
                        abs(raw[j].minus(raw[k]).norm() - edgeDist) < 1e-4) {
                        faces += listOf(i, j, k)
                    }
                }
                if (faces.size != 20) throw MathFailure("正二十面体面生成失败（得到 ${faces.size} 个面）。")
                faceKinds = faces
                charFaces = 20
                volumeFormula = 5 * (3 + sqrt(5.0)) / 12 * edge.pow(3)
                areaFormula = 5 * sqrt(3.0) * edge * edge
                volumeLatex = "\\frac{5(3+\\sqrt5)}{12} a^3 = ${lx(volumeFormula)}"; areaLatex = "5\\sqrt3 a^2 = ${lx(areaFormula)}"
            }
            else -> throw MathFailure("不支持的正多面体：$name。支持 tetrahedron、cube、octahedron、dodecahedron、icosahedron。")
        }
        for (face in faceKinds) {
            b.addFace(face, "side")
            for (i in face.indices) b.addEdge(face[i], face[(i + 1) % face.size])
        }
        val eulerV = b.vertices.size; val eulerE = b.edges.size; val eulerF = b.faces.size
        val metrics = listOf(
            SolidMetric("棱长 a", num(edge), lx(edge)),
            SolidMetric("顶点数 V / 棱数 E / 面数 F", "$eulerV / $eulerE / $eulerF", "V-E+F=$eulerF"),
            SolidMetric("表面积", num(areaFormula), areaLatex),
            SolidMetric("体积", num(volumeFormula), volumeLatex),
        )
        val steps = listOf(
            MathStep("欧拉公式", "V - E + F = $eulerV - $eulerE + $eulerF = ${eulerV - eulerE + eulerF}", "凸多面体欧拉公式"),
            MathStep("表面积", areaLatex, "正多面体面积公式"),
            MathStep("体积", volumeLatex, "正多面体体积公式"),
        )
        val verificationExtra = "欧拉公式 V-E+F = ${eulerV - eulerE + eulerF}；面数 ${charFaces}，顶点数 $eulerV，棱数 $eulerE。" + if (diagNote.isNotBlank()) " $diagNote。" else ""
        return finish(key, b, metrics, steps, emptyList(), SectionPlane(Vec3(1.0, -1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volumeFormula, areaFormula, verificationExtra)
    }

    // —— 旋转体（平面图形绕轴旋转） ——

    fun revolution(profile: List<Pair<Double, Double>>, slices: Int = 48): SolidResult {
        if (profile.size < 2) throw MathFailure("旋转体需要至少 2 个母线采样点 [[x,r],...]。")
        val normalized = if (profile.first().first <= profile.last().first) profile else profile.reversed()
        normalized.forEach { (x, r) ->
            if (!x.isFinite() || !r.isFinite()) throw MathFailure("母线坐标必须为有限数。")
            if (r < -1e-9) throw MathFailure("母线的半径坐标 r 不能为负（旋转轴为 x 轴）。")
            if (abs(r) < 1e-9) {}
        }
        val xs = normalized.map { it.first }
        if (xs.zipWithNext().any { (a, b) -> abs(b - a) < 1e-12 }) throw MathFailure("母线相邻点的 x 坐标不能相同（会出现竖直悬壁）。")
        val n = slices.coerceIn(12, 96)
        val rMax = normalized.maxOf { it.second }
        if (rMax < 1e-9) throw MathFailure("母线半径为 0，退化为一维线段。")
        val xMin = xs.first(); val xMax = xs.last()
        val centerX = (xMin + xMax) / 2
        val b = Builder(Vec3(centerX, 0.0, 0.0))
        val rings = mutableListOf<IntArray?>()
        for ((x, r) in normalized) {
            if (r < 1e-9) rings += null else rings += ring(b, 0.0, n, r, 0.0).also { ids ->
                // ring() 生成的是 z=常数；这里改用绕 x 轴：直接覆盖顶点位置
                for (i in 0 until n) {
                    val theta = 2 * PI * i / n
                    b.vertices[ids[i]] = Vec3(x - centerX, r * cos(theta), r * sin(theta))
                }
            }
        }
        val poles = normalized.mapIndexed { idx, (x, r) -> if (r < 1e-9) b.addVertex(Vec3(x - centerX, 0.0, 0.0)) else -1 }
        fun ringOrPole(index: Int, j: Int): Int = rings[index]?.get(j) ?: poles[index]
        for (i in 0 until normalized.size - 1) {
            val ringA = rings[i]; val ringB = rings[i + 1]
            for (j in 0 until n) {
                val j2 = (j + 1) % n
                val a1 = ringOrPole(i, j); val a2 = ringOrPole(i, j2)
                val b1 = ringOrPole(i + 1, j); val b2 = ringOrPole(i + 1, j2)
                val face = listOf(a1, a2, b2, b1).distinct()
                if (face.size >= 3) b.addFace(face, "side")
                if (ringA != null) b.addEdge(ringA[j], ringA[j2]) else { /* 极点无环 */ }
                if (ringB != null) b.addEdge(ringB[j], ringB[j2])
            }
            if (i == 0 || i == normalized.size - 2) {
                // 端点圆环已画
            }
        }
        // 端点封口（若端点半径 > 0）
        val startRing = rings.first(); val endRing = rings.last()
        if (startRing != null) b.addFace(startRing.toList(), "base")
        if (endRing != null) b.addFace(endRing.toList(), "top")
        // 结构母线（外轮廓线）：x 轴端点连线在 theta=0 与 theta=π 两条
        for (thetaIndex in listOf(0, n / 2)) {
            val chain = mutableListOf<Int>()
            for (i in normalized.indices) chain += ringOrPole(i, thetaIndex)
            for (k in 1 until chain.size) if (chain[k] != chain[k - 1]) b.addEdge(chain[k - 1], chain[k])
        }
        // 轴线
        val axisStart = b.addVertex(Vec3(xMin - centerX, 0.0, 0.0))
        val axisEnd = b.addVertex(Vec3(xMax - centerX, 0.0, 0.0))
        b.addAuxEdge(axisStart, axisEnd)
        var volume = 0.0
        var lateral = 0.0
        var slantTotal = 0.0
        for (i in 0 until normalized.size - 1) {
            val (x1, r1) = normalized[i]; val (x2, r2) = normalized[i + 1]
            val h = x2 - x1
            val slant = hypot(h, r2 - r1)
            slantTotal += slant
            volume += PI * h / 3.0 * (r1 * r1 + r1 * r2 + r2 * r2)
            lateral += PI * (r1 + r2) * slant
        }
        val capArea = (if (normalized.first().second > 1e-9) PI * normalized.first().second.pow(2) else 0.0) +
            (if (normalized.last().second > 1e-9) PI * normalized.last().second.pow(2) else 0.0)
        val totalSurface = lateral + capArea
        val metrics = listOf(
            SolidMetric("旋转轴", "x 轴（截面中为水平轴）", ""),
            SolidMetric("轴向长度", num(xMax - xMin), lx(xMax - xMin)),
            SolidMetric("最大半径", num(rMax), lx(rMax)),
            SolidMetric("侧面积（旋转曲面）", num(lateral), lx(lateral)),
            SolidMetric("表面积（含端盖）", num(totalSurface), lx(totalSurface)),
            SolidMetric("体积", num(volume), lx(volume)),
        )
        val steps = listOf(
            MathStep("体积（圆台切片法）", "V = \\sum \\frac{\\pi \\Delta x_i}{3}(r_i^2+r_ir_{i+1}+r_{i+1}^2) = ${lx(volume)}", "旋转体体积圆台近似/数值积分"),
            MathStep("侧面积", "S_{侧} = \\sum \\pi(r_i+r_{i+1})l_i = ${lx(lateral)}", "旋转曲面面积"),
        )
        val warnings = listOf("母线用直线段近似，曲线边界请增加采样点；计算使用圆台分段求和，采样点足够多时收敛到精确值。")
        return finish("revolution", b, metrics, steps, warnings, SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, totalSurface)
    }

    // —— 组合体 ——

    fun composite(parts: List<SolidPart>): SolidResult {
        if (parts.isEmpty()) throw MathFailure("组合体至少需要一个组成部分。")
        if (parts.size > 8) throw MathFailure("组合体最多支持 8 个组成部件。")
        val results = parts.map { part -> build(part).let { child ->
            if (part.offset.x == 0.0 && part.offset.y == 0.0 && part.offset.z == 0.0) child
            else shiftSolid(child, part.offset)
        } }
        val b = Builder(Vec3(0.0, 0.0, 0.0))
        val warnings = mutableListOf<String>()
        warnings += "组合体按各部件独立拼接渲染与度量；体积、表面积按部件求和，假设各部件互不重叠。"
        var totalV = 0.0; var totalS = 0.0
        val metrics = mutableListOf<SolidMetric>()
        val steps = mutableListOf<MathStep>()
        results.forEachIndexed { index, child ->
            val vertexOffset = b.vertices.size
            b.vertices += child.vertices
            child.faces.forEach { b.faces += SolidFace(it.indices.map { i -> i + vertexOffset }, it.kind) }
            child.edges.forEach { b.edges += SolidEdge(it.a + vertexOffset, it.b + vertexOffset, it.style) }
            child.auxEdges.forEach { b.auxEdges += SolidEdge(it.a + vertexOffset, it.b + vertexOffset, it.style) }
            child.labels.forEach { label -> b.labels += SolidLabel("${index + 1}:${label.text}", label.point, label.vertex?.plus(vertexOffset), label.kind) }
            child.auxLabels.forEach { label -> b.auxLabels += SolidLabel("${index + 1}:${label.text}", label.point, null, label.kind) }
            // 直接从 metrics 中提取体积/表面积数字
            val v = child.volume ?: meshVolume(child.vertices, child.faces)
            val s = child.surfaceArea ?: meshArea(child.vertices, child.faces)
            totalV += v; totalS += s
            metrics += SolidMetric("部件 ${index + 1}（${child.shape}）体积", num(v), lx(v))
            metrics += SolidMetric("部件 ${index + 1}（${child.shape}）表面积", num(s), lx(s))
        }
        metrics.add(0, SolidMetric("总体积（拼接和）", num(totalV), lx(totalV)))
        metrics.add(1, SolidMetric("总表面积（拼接和）", num(totalS), lx(totalS)))
        steps += MathStep("组合体度量", "V = \\sum V_i = ${lx(totalV)},\\quad S = \\sum S_i = ${lx(totalS)}", "分部件求和")
        val vCheck = abs(meshVolume(b.vertices, b.faces) - totalV)
        val sCheck = abs(meshArea(b.vertices, b.faces) - totalS)
        val verification = "网格自检：拼接后网格体积 ${num(meshVolume(b.vertices, b.faces))} 与公式和 ${num(totalV)} 偏差 ${num(vCheck)}；网格表面积 ${num(meshArea(b.vertices, b.faces))} 与公式和 ${num(totalS)} 偏差 ${num(sCheck)}。"
        // 组合体不设置统一剖面
        return SolidResult(
            shape = "composite", vertices = b.vertices, faces = b.faces, edges = b.edges, auxEdges = b.auxEdges,
            labels = b.labels, auxLabels = b.auxLabels, metrics = metrics, steps = steps, warnings = warnings,
            verification = verification, section = null, parts = results,
        )
    }

    private fun shiftSolid(child: SolidResult, offset: Vec3): SolidResult = child.copy(
        vertices = child.vertices.map { it + offset },
        labels = child.labels.map { it.copy(point = it.point + offset) },
        auxLabels = child.auxLabels.map { it.copy(point = it.point + offset) },
        section = child.section?.let { SectionPlane(it.normal, it.point + offset) },
        parts = child.parts.map { shiftSolid(it, offset) },
    )

    fun build(part: SolidPart): SolidResult = when (part.shape.lowercase()) {
        "prism", "棱柱" -> prism(part.params["radius"] ?: part.params["r"] ?: throw MathFailure("prism 需要 radius。"), part.params["height"] ?: part.params["h"] ?: throw MathFailure("prism 需要 height。"), (part.params["sides"] ?: part.params["n"] ?: 4.0).toInt())
        "cylinder", "圆柱" -> cylinder(part.params["radius"] ?: part.params["r"] ?: throw MathFailure("cylinder 需要 radius。"), part.params["height"] ?: part.params["h"] ?: throw MathFailure("cylinder 需要 height。"))
        "pyramid", "棱锥" -> pyramid(part.params["radius"] ?: part.params["r"] ?: throw MathFailure("pyramid 需要 radius。"), part.params["height"] ?: part.params["h"] ?: throw MathFailure("pyramid 需要 height。"), (part.params["sides"] ?: part.params["n"] ?: 4.0).toInt())
        "cone", "圆锥" -> cone(part.params["radius"] ?: part.params["r"] ?: throw MathFailure("cone 需要 radius。"), part.params["height"] ?: part.params["h"] ?: throw MathFailure("cone 需要 height。"))
        "frustum", "pyramid_frustum", "圆台", "棱台" -> {
            val sides = part.params["sides"]?.toInt() ?: if (part.shape.lowercase() == "pyramid_frustum") 4 else null
            frustum(part.params["r1"] ?: throw MathFailure("frustum 需要 r1。"), part.params["r2"] ?: throw MathFailure("frustum 需要 r2。"), part.params["height"] ?: part.params["h"] ?: throw MathFailure("frustum 需要 height。"), sides)
        }
        "sphere", "球" -> sphere(part.params["radius"] ?: part.params["r"] ?: throw MathFailure("sphere 需要 radius。"))
        "hemisphere", "半球" -> hemisphere(part.params["radius"] ?: part.params["r"] ?: throw MathFailure("hemisphere 需要 radius。"))
        "regular_polyhedron", "polyhedron", "正多面体" -> regularPolyhedron(part.polyhedron.ifBlank { throw MathFailure("正多面体需要 polyhedron 名称（tetrahedron/cube/octahedron/dodecahedron/icosahedron）。") }, part.params["edge"] ?: part.params["a"] ?: throw MathFailure("正多面体需要 edge 棱长。"))
        "tetrahedron", "cube", "octahedron", "dodecahedron", "icosahedron" -> regularPolyhedron(part.shape, part.params["edge"] ?: part.params["a"] ?: throw MathFailure("正多面体需要 edge 棱长。"))
        "revolution", "旋转体" -> revolution(part.profile ?: throw MathFailure("旋转体需要 profile 母线点列 [[x,r],...]。"), (part.params["slices"] ?: 48.0).toInt())
        "composite", "组合体" -> throw MathFailure("嵌套组合体不支持；请在 composite 的 parts 中直接列出各几何体。")
        else -> throw MathFailure("不支持的立体类型：${part.shape}。支持 prism、cylinder、pyramid、cone、frustum、sphere、hemisphere、tetrahedron、cube、octahedron、dodecahedron、icosahedron、revolution、composite。")
    }
}