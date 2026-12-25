package com.wizard.wmb.core.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// ———————————————————— 线性代数 ————————————————————

data class LinearSolveResult(
    val status: String,
    val solution: DoubleArray? = null,
    val particular: DoubleArray? = null,
    val nullSpace: List<DoubleArray> = emptyList(),
    val freeVariables: List<Int> = emptyList(),
    val rrefLatex: String = "",
)

data class EigenPair(
    val eigenvalue: ComplexNumber,
    val vectors: List<List<ComplexNumber>>,
)

data class EigenResult(
    val pairs: List<EigenPair>,
    val characteristicLatex: String,
    val warnings: List<String>,
)

data class LeastSquaresResult(
    val coefficients: DoubleArray,
    val residualNorm: Double,
    val fitted: DoubleArray,
)

object MathLinearAlgebraEngine {

    fun matrixLatex(rows: Array<DoubleArray>): String {
        val body = rows.joinToString(" \\\\ ") { row ->
            row.joinToString(" & ") { MathText.numberLatex(it) }
        }
        return "\\left[\\begin{matrix}$body\\end{matrix}\\right]"
    }

    private fun checkRect(rows: Array<DoubleArray>) {
        if (rows.isEmpty()) throw MathFailure("矩阵不能为空。")
        val cols = rows[0].size
        if (cols == 0) throw MathFailure("矩阵的列数不能为 0。")
        rows.forEach { row ->
            if (row.size != cols) throw MathFailure("矩阵各行列数必须一致。")
            row.forEach { if (!it.isFinite()) throw MathFailure("矩阵含有非有限数值。") }
        }
    }

    fun determinant(input: Array<DoubleArray>): Double {
        checkRect(input)
        val n = input.size
        if (n != input[0].size) throw MathFailure("行列式只适用于方阵。")
        val a = Array(n) { input[it].copyOf() }
        var sign = 1.0
        var det = 1.0
        for (col in 0 until n) {
            var pivot = col
            for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[pivot][col])) pivot = r
            if (abs(a[pivot][col]) < 1e-12) return 0.0
            if (pivot != col) { val tmp = a[pivot]; a[pivot] = a[col]; a[col] = tmp; sign = -sign }
            val p = a[col][col]
            det *= p
            for (r in col + 1 until n) {
                val factor = a[r][col] / p
                for (c in col until n) a[r][c] -= factor * a[col][c]
            }
        }
        return sign * det
    }

    fun inverse(input: Array<DoubleArray>): Array<DoubleArray> {
        checkRect(input)
        val n = input.size
        if (n != input[0].size) throw MathFailure("逆矩阵只适用于方阵。")
        val a = Array(n) { input[it].copyOf() }
        val inv = Array(n) { i -> DoubleArray(n) { j -> if (i == j) 1.0 else 0.0 } }
        for (col in 0 until n) {
            var pivot = col
            for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[pivot][col])) pivot = r
            if (abs(a[pivot][col]) < 1e-12) throw MathFailure("矩阵不可逆（行列式为 0 或数值奇异）。")
            if (pivot != col) { val t = a[pivot]; a[pivot] = a[col]; a[col] = t; val ti = inv[pivot]; inv[pivot] = inv[col]; inv[col] = ti }
            val p = a[col][col]
            for (j in 0 until n) { a[col][j] /= p; inv[col][j] /= p }
            for (r in 0 until n) if (r != col) {
                val f = a[r][col]
                if (abs(f) > 1e-14) for (j in 0 until n) { a[r][j] -= f * a[col][j]; inv[r][j] -= f * inv[col][j] }
            }
        }
        return inv
    }

    fun transpose(input: Array<DoubleArray>): Array<DoubleArray> {
        checkRect(input)
        val r = input.size; val c = input[0].size
        return Array(c) { i -> DoubleArray(r) { j -> input[j][i] } }
    }

    fun multiply(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> {
        checkRect(a); checkRect(b)
        if (a[0].size != b.size) throw MathFailure("矩阵乘法维度不匹配：左矩阵列数 ${a[0].size}，右矩阵行数 ${b.size}。")
        return Array(a.size) { i ->
            DoubleArray(b[0].size) { j ->
                var sum = 0.0
                for (k in b.indices) sum += a[i][k] * b[k][j]
                sum
            }
        }
    }

    fun trace(input: Array<DoubleArray>): Double {
        checkRect(input)
        val n = min(input.size, input[0].size)
        var sum = 0.0
        for (i in 0 until n) sum += input[i][i]
        return sum
    }

    private fun rrefAugmented(rows: Array<DoubleArray>, vars: Int): List<Int> {
        val m = rows.size
        val totalCols = rows[0].size
        val pivots = mutableListOf<Int>()
        var row = 0
        for (col in 0 until vars) {
            if (row >= m) break
            var pivot = row
            for (r in row + 1 until m) if (abs(rows[r][col]) > abs(rows[pivot][col])) pivot = r
            if (abs(rows[pivot][col]) < 1e-10) continue
            if (pivot != row) { val t = rows[pivot]; rows[pivot] = rows[row]; rows[row] = t }
            val p = rows[row][col]
            for (c in 0 until totalCols) rows[row][c] /= p
            for (r in 0 until m) if (r != row) {
                val f = rows[r][col]
                if (abs(f) > 1e-14) for (c in 0 until totalCols) rows[r][c] -= f * rows[row][c]
            }
            pivots += col
            row++
        }
        return pivots
    }

    fun rref(input: Array<DoubleArray>): Pair<Array<DoubleArray>, List<Int>> {
        checkRect(input)
        val copy = Array(input.size) { input[it].copyOf() }
        val pivots = rrefAugmented(copy, input[0].size)
        return copy to pivots
    }

    fun rank(input: Array<DoubleArray>): Int = rref(input).second.size

    fun solveLinear(aInput: Array<DoubleArray>, b: DoubleArray): LinearSolveResult {
        checkRect(aInput)
        if (aInput.size != b.size) throw MathFailure("线性方程组 A 的行数（${aInput.size}）必须等于 b 的长度（${b.size}）。")
        val vars = aInput[0].size
        val m = aInput.size
        val aug = Array(m) { i -> DoubleArray(vars + 1) { j -> if (j < vars) aInput[i][j] else b[i] } }
        val pivots = rrefAugmented(aug, vars)
        val rrefLatex = matrixLatex(aug)
        for (r in 0 until m) {
            val coeffZero = (0 until vars).all { abs(aug[r][it]) < 1e-9 }
            if (coeffZero && abs(aug[r][vars]) > 1e-7) {
                return LinearSolveResult(status = "inconsistent", rrefLatex = rrefLatex)
            }
        }
        val free = (0 until vars).filter { it !in pivots }
        if (free.isEmpty()) {
            val x = DoubleArray(vars)
            pivots.forEachIndexed { row, col -> x[col] = aug[row][vars] }
            return LinearSolveResult(status = "unique", solution = x, rrefLatex = rrefLatex)
        }
        // 特解：自由变量取 0
        val particular = DoubleArray(vars)
        pivots.forEachIndexed { row, col -> particular[col] = aug[row][vars] }
        val nullBasis = free.map { freeCol ->
            val vec = DoubleArray(vars)
            vec[freeCol] = 1.0
            pivots.forEachIndexed { row, col -> vec[col] = -aug[row][freeCol] }
            vec
        }
        return LinearSolveResult(
            status = "infinite",
            particular = particular,
            nullSpace = nullBasis,
            freeVariables = free,
            rrefLatex = rrefLatex,
        )
    }

    fun leastSquares(aInput: Array<DoubleArray>, b: DoubleArray): LeastSquaresResult {
        checkRect(aInput)
        if (aInput.size != b.size) throw MathFailure("最小二乘要求 A 的行数等于 b 的长度。")
        val at = transpose(aInput)
        val ata = multiply(at, aInput)
        val atb = DoubleArray(at.size) { i ->
            var sum = 0.0
            for (j in b.indices) sum += at[i][j] * b[j]
            sum
        }
        val solved = solveLinear(ata, atb)
        if (solved.status != "unique" || solved.solution == null) throw MathFailure("正规方程奇异或欠定，无法给出唯一最小二乘解。")
        val x = solved.solution
        val fitted = DoubleArray(aInput.size) { i ->
            var sum = 0.0
            for (j in x.indices) sum += aInput[i][j] * x[j]
            sum
        }
        var residual = 0.0
        for (i in b.indices) residual += (fitted[i] - b[i]).pow(2)
        return LeastSquaresResult(x, sqrt(residual), fitted)
    }

    fun eigen(input: Array<DoubleArray>): EigenResult {
        checkRect(input)
        val n = input.size
        if (n != input[0].size) throw MathFailure("特征值只适用于方阵。")
        if (n > 6) throw MathFailure("当前特征值求解支持 6 阶以内矩阵（数值方法），更高阶请分块或使用数值软件。")
        // Faddeev–LeVerrier 求特征多项式：λ^n + c1 λ^(n-1) + ... + cn
        val coefficients = DoubleArray(n + 1)
        coefficients[0] = 1.0
        var b = Array(n) { i -> DoubleArray(n) { j -> if (i == j) 1.0 else 0.0 } }
        for (k in 1..n) {
            val ab = multiply(input, b)
            val ck = -trace(ab) / k
            coefficients[k] = ck
            b = Array(n) { i -> DoubleArray(n) { j -> ab[i][j] + (if (i == j) ck else 0.0) } }
        }
        val charLatex = characteristicLatex(coefficients)
        // polynomialRoots 需要升幂系数；特征多项式是降幂 coefficients
        val roots = polynomialRoots(coefficients.reversedArray())
        val pairs = mutableListOf<EigenPair>()
        val warnings = mutableListOf<String>()
        roots.forEach { lambda ->
            val vectors = complexNullspace(input, lambda)
            if (vectors.isEmpty()) warnings += "特征值 ${MathText.number(lambda.re)} 的特征向量数值求解失败。"
            pairs += EigenPair(lambda, vectors)
        }
        if (n > 1 && roots.any { !it.isReal() }) warnings += "复特征值与特征向量按数值结果给出；重根可能使特征向量数量少于代数重数。"
        return EigenResult(pairs, charLatex, warnings)
    }

    private fun characteristicLatex(coeffs: DoubleArray): String {
        val n = coeffs.size - 1
        val parts = mutableListOf<String>()
        coeffs.forEachIndexed { index, c ->
            if (abs(c) < 1e-10) return@forEachIndexed
            val power = n - index
            val coeffText = when {
                power == 0 -> MathText.numberLatex(abs(c))
                abs(abs(c) - 1.0) < 1e-10 -> ""
                else -> MathText.numberLatex(abs(c))
            }
            val lambdaPart = when (power) {
                0 -> ""
                1 -> "\\lambda"
                else -> "\\lambda^{$power}"
            }
            val sign = if (parts.isEmpty()) (if (c < 0) "-" else "") else (if (c < 0) " - " else " + ")
            parts += sign + coeffText + lambdaPart
        }
        return (parts.joinToString("").ifEmpty { "0" }) + " = 0"
    }

    private fun complexNullspace(a: Array<DoubleArray>, lambda: ComplexNumber): List<List<ComplexNumber>> {
        val n = a.size
        val m = Array(n) { i ->
            Array(n) { j ->
                ComplexNumber(a[i][j] - (if (i == j) lambda.re else 0.0), if (i == j) -lambda.im else 0.0)
            }
        }
        val pivots = mutableListOf<Int>()
        var row = 0
        for (col in 0 until n) {
            if (row >= n) break
            var pivot = row
            for (r in row + 1 until n) if (m[r][col].absValue() > m[pivot][col].absValue()) pivot = r
            if (m[pivot][col].absValue() < 1e-8) continue
            if (pivot != row) { val t = m[pivot]; m[pivot] = m[row]; m[row] = t }
            val p = m[row][col]
            for (c in 0 until n) m[row][c] = m[row][c] / p
            for (r in 0 until n) if (r != row) {
                val f = m[r][col]
                if (f.absValue() > 1e-12) for (c in 0 until n) m[r][c] = m[r][c] - f * m[row][c]
            }
            pivots += col
            row++
        }
        val free = (0 until n).filter { it !in pivots }
        if (free.isEmpty()) return emptyList()
        return free.map { freeCol ->
            val vec = Array(n) { ComplexNumber(0.0) }
            vec[freeCol] = ComplexNumber(1.0)
            pivots.forEachIndexed { r, col ->
                vec[col] = ComplexNumber(0.0) - m[r][freeCol]
            }
            vec.toList()
        }
    }
}

// ———————————————————— 概率统计 ————————————————————

data class DescribeStats(
    val count: Int,
    val sum: Double,
    val mean: Double,
    val median: Double,
    val minimum: Double,
    val maximum: Double,
    val varianceSample: Double?,
    val variancePopulation: Double,
    val stdSample: Double?,
    val stdPopulation: Double,
    val q1: Double,
    val q3: Double,
    val iqr: Double,
)

data class TTestResult(
    val testName: String,
    val statistic: Double,
    val degreesOfFreedom: Double,
    val pValue: Double,
    val difference: Double,
    val conclusion: String,
    val details: List<String>,
)

data class RegressionResult(
    val coefficients: DoubleArray,
    val rSquared: Double,
    val rmse: Double,
    val fitted: DoubleArray,
)

object MathStatsEngine {

    // —— 特殊函数 ——

    fun erf(x: Double): Double {
        val sign = if (x < 0) -1.0 else 1.0
        val t = 1.0 / (1.0 + 0.3275911 * abs(x))
        val y = 1.0 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * exp(-x * x)
        return sign * y
    }

    fun normalPdf(x: Double, mu: Double = 0.0, sigma: Double = 1.0): Double {
        if (sigma <= 0) throw MathFailure("正态分布的标准差必须为正。")
        val z = (x - mu) / sigma
        return exp(-0.5 * z * z) / (sigma * sqrt(2 * Math.PI))
    }

    fun normalCdf(x: Double, mu: Double = 0.0, sigma: Double = 1.0): Double {
        if (sigma <= 0) throw MathFailure("正态分布的标准差必须为正。")
        val z = (x - mu) / (sigma * sqrt(2.0))
        return 0.5 * (1.0 + erf(z))
    }

    fun inverseNormal(p: Double): Double {
        if (p <= 0.0 || p >= 1.0) throw MathFailure("概率 p 必须在 (0, 1) 内。")
        // Acklam 近似
        val a = doubleArrayOf(-3.969683028665376e+01, 2.209460984245205e+02, -2.759285104469687e+02, 1.383577518672690e+02, -3.066479806614716e+01, 2.506628277459239e+00)
        val b = doubleArrayOf(-5.447609879822406e+01, 1.615858368580409e+02, -1.556989798598866e+02, 6.680131188771972e+01, -1.328068155288572e+01)
        val c = doubleArrayOf(-7.784894002430293e-03, -3.223964580411365e-01, -2.400758277161838e+00, -2.549732539343734e+00, 4.374664141464968e+00, 2.938163982698783e+00)
        val d = doubleArrayOf(7.784695709041462e-03, 3.224671290700398e-01, 2.445134137142996e+00, 3.754408661907416e+00)
        val pLow = 0.02425
        val pHigh = 1.0 - pLow
        var x: Double
        when {
            p < pLow -> {
                val q = sqrt(-2.0 * ln(p))
                x = (((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5]) /
                    (((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + d[4]) * q + 1.0)
            }
            p <= pHigh -> {
                val q = p - 0.5
                val r = q * q
                x = (((((a[0] * r + a[1]) * r + a[2]) * r + a[3]) * r + a[4]) * r + a[5]) * q /
                    (((((b[0] * r + b[1]) * r + b[2]) * r + b[3]) * r + b[4]) * r + 1.0)
            }
            else -> {
                val q = sqrt(-2.0 * ln(1.0 - p))
                x = -(((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5]) /
                    (((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + d[4]) * q + 1.0)
            }
        }
        // 一步 Halley 修正
        val e = 0.5 * erfc(-x / sqrt(2.0))
        val u = (e - p) / normalPdf(x)
        return x - u / (1.0 + x * u / 2.0)
    }

    private fun erfc(x: Double): Double = 1.0 - erf(x)

    fun logGamma(x: Double): Double {
        if (x <= 0.0) throw MathFailure("Gamma 函数参数必须为正。")
        val g = 7.0
        val c = doubleArrayOf(
            0.99999999999980993, 676.5203681218851, -1259.1392167224028, 771.32342877765313,
            -176.61502916214059, 12.507343278686905, -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7,
        )
        if (x < 0.5) {
            return ln(Math.PI / sin(Math.PI * x)) - logGamma(1.0 - x)
        }
        val z = x - 1.0
        var a = c[0]
        val t = z + g + 0.5
        for (i in 1 until c.size) a += c[i] / (z + i)
        return 0.5 * ln(2 * Math.PI) + (z + 0.5) * ln(t) - t + ln(a)
    }

    fun gamma(x: Double): Double = exp(logGamma(x))

    private fun regularizedGammaP(a: Double, x: Double): Double {
        if (x <= 0.0) return 0.0
        if (x < a + 1.0) {
            var ap = a
            var sum = 1.0 / a
            var del = sum
            repeat(300) {
                ap += 1.0
                del *= x / ap
                sum += del
                if (abs(del) < abs(sum) * 1e-14) return sum * exp(-x + a * ln(x) - logGamma(a))
            }
            return sum * exp(-x + a * ln(x) - logGamma(a))
        }
        // 连分式求 Q，再 1-Q
        val q = gammaQContinued(a, x)
        return 1.0 - q
    }

    private fun gammaQContinued(a: Double, x: Double): Double {
        val tiny = 1e-300
        var b = x + 1.0 - a
        var c = 1.0 / tiny
        var d = 1.0 / b
        var h = d
        for (i in 1..300) {
            val an = -i * (i - a)
            b += 2.0
            d = an * d + b
            if (abs(d) < tiny) d = tiny
            c = b + an / c
            if (abs(c) < tiny) c = tiny
            d = 1.0 / d
            val del = d * c
            h *= del
            if (abs(del - 1.0) < 1e-14) break
        }
        return exp(-x + a * ln(x) - logGamma(a)) * h
    }

    private fun betaContinuedFraction(a: Double, b: Double, x: Double): Double {
        val maxIter = 300
        val eps = 3e-14
        val fpMin = 1e-300
        val qab = a + b
        val qap = a + 1.0
        val qam = a - 1.0
        var c = 1.0
        var d = 1.0 - qab * x / qap
        if (abs(d) < fpMin) d = fpMin
        d = 1.0 / d
        var h = d
        for (m in 1..maxIter) {
            val m2 = 2 * m
            var aa = m * (b - m) * x / ((qam + m2) * (a + m2))
            d = 1.0 + aa * d
            if (abs(d) < fpMin) d = fpMin
            c = 1.0 + aa / c
            if (abs(c) < fpMin) c = fpMin
            d = 1.0 / d
            h *= d * c
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
            d = 1.0 + aa * d
            if (abs(d) < fpMin) d = fpMin
            c = 1.0 + aa / c
            if (abs(c) < fpMin) c = fpMin
            d = 1.0 / d
            val del = d * c
            h *= del
            if (abs(del - 1.0) < eps) break
        }
        return h
    }

    private fun regularizedBetaI(x: Double, a: Double, b: Double): Double {
        if (x <= 0.0) return 0.0
        if (x >= 1.0) return 1.0
        val lnBeta = logGamma(a) + logGamma(b) - logGamma(a + b)
        val front = exp(a * ln(x) + b * ln(1.0 - x) - lnBeta)
        return if (x < (a + 1.0) / (a + b + 2.0)) front * betaContinuedFraction(a, b, x) / a
        else 1.0 - front * betaContinuedFraction(b, a, 1.0 - x) / b
    }

    fun tPdf(t: Double, df: Double): Double {
        if (df <= 0) throw MathFailure("t 分布自由度必须为正。")
        return exp(logGamma((df + 1.0) / 2.0) - logGamma(df / 2.0)) / sqrt(df * Math.PI) *
            (1.0 + t * t / df).pow(-(df + 1.0) / 2.0)
    }

    fun tCdf(t: Double, df: Double): Double {
        if (df <= 0) throw MathFailure("t 分布自由度必须为正。")
        val x = df / (df + t * t)
        val ib = regularizedBetaI(x, df / 2.0, 0.5)
        return if (t >= 0) 1.0 - 0.5 * ib else 0.5 * ib
    }

    fun tQuantile(p: Double, df: Double): Double {
        if (p <= 0.0 || p >= 1.0) throw MathFailure("概率 p 必须在 (0, 1) 内。")
        var lo = -1000.0; var hi = 1000.0
        repeat(120) {
            val mid = (lo + hi) / 2.0
            if (tCdf(mid, df) < p) lo = mid else hi = mid
        }
        return (lo + hi) / 2.0
    }

    fun chiSquarePdf(x: Double, df: Double): Double {
        if (x < 0) return 0.0
        if (df <= 0) throw MathFailure("卡方分布自由度必须为正。")
        if (x == 0.0) return if (df < 2) Double.POSITIVE_INFINITY else if (df == 2.0) 0.5 else 0.0
        return exp((df / 2.0 - 1.0) * ln(x) - x / 2.0 - (df / 2.0) * ln(2.0) - logGamma(df / 2.0))
    }

    fun chiSquareCdf(x: Double, df: Double): Double {
        if (x <= 0.0) return 0.0
        if (df <= 0) throw MathFailure("卡方分布自由度必须为正。")
        return regularizedGammaP(df / 2.0, x / 2.0)
    }

    fun chiSquareQuantile(p: Double, df: Double): Double {
        if (p <= 0.0 || p >= 1.0) throw MathFailure("概率 p 必须在 (0, 1) 内。")
        var lo = 0.0
        var hi = max(1000.0, df * 20.0)
        while (chiSquareCdf(hi, df) < p && hi < 1e12) hi *= 2
        repeat(120) {
            val mid = (lo + hi) / 2.0
            if (chiSquareCdf(mid, df) < p) lo = mid else hi = mid
        }
        return (lo + hi) / 2.0
    }

    fun binomialPmf(k: Int, n: Int, p: Double): Double {
        if (n < 0 || k < 0 || k > n) return 0.0
        if (p < 0 || p > 1) throw MathFailure("二项分布的 p 必须在 [0, 1]。")
        return exp(logGamma(n + 1.0) - logGamma(k + 1.0) - logGamma(n - k + 1.0) + k * ln(p.coerceAtLeast(1e-300)) + (n - k) * ln((1 - p).coerceAtLeast(1e-300)))
    }

    fun binomialCdf(k: Double, n: Int, p: Double): Double {
        val limit = floor(k).toInt().coerceIn(-1, n)
        var sum = 0.0
        for (i in 0..limit) sum += binomialPmf(i, n, p)
        return sum.coerceIn(0.0, 1.0)
    }

    fun poissonPmf(k: Int, lambda: Double): Double {
        if (k < 0) return 0.0
        if (lambda <= 0) throw MathFailure("泊松分布的 λ 必须为正。")
        return exp(-lambda + k * ln(lambda) - logGamma(k + 1.0))
    }

    fun poissonCdf(k: Double, lambda: Double): Double {
        val limit = floor(k).toInt().coerceAtLeast(-1)
        var sum = 0.0
        for (i in 0..limit) sum += poissonPmf(i, lambda)
        return sum.coerceIn(0.0, 1.0)
    }

    fun distributionPdf(name: String, params: Map<String, Double>, x: Double): Double = when (name.lowercase()) {
        "normal", "正态" -> normalPdf(x, params["mu"] ?: params["mean"] ?: 0.0, params["sigma"] ?: params["std"] ?: 1.0)
        "binomial", "二项" -> {
            val n = (params["n"] ?: throw MathFailure("二项分布需要参数 n。")).toInt()
            binomialPmf(x.roundToInt(), n, params["p"] ?: throw MathFailure("二项分布需要参数 p。"))
        }
        "poisson", "泊松" -> poissonPmf(x.roundToInt(), params["lambda"] ?: throw MathFailure("泊松分布需要参数 lambda。"))
        "uniform", "均匀" -> {
            val a = params["a"] ?: 0.0; val b = params["b"] ?: 1.0
            if (b <= a) throw MathFailure("均匀分布需要 a < b。")
            if (x in a..b) 1.0 / (b - a) else 0.0
        }
        "exponential", "指数" -> {
            val l = params["lambda"] ?: 1.0
            if (l <= 0) throw MathFailure("指数分布的 lambda 必须为正。")
            if (x < 0) 0.0 else l * exp(-l * x)
        }
        "t" -> tPdf(x, params["df"] ?: throw MathFailure("t 分布需要 df。"))
        "chi2", "chisquare", "卡方" -> chiSquarePdf(x, params["df"] ?: throw MathFailure("卡方分布需要 df。"))
        else -> throw MathFailure("不支持的分布：$name。支持 normal、binomial、poisson、uniform、exponential、t、chi2。")
    }

    fun distributionCdf(name: String, params: Map<String, Double>, x: Double): Double = when (name.lowercase()) {
        "normal", "正态" -> normalCdf(x, params["mu"] ?: params["mean"] ?: 0.0, params["sigma"] ?: params["std"] ?: 1.0)
        "binomial", "二项" -> binomialCdf(x, (params["n"] ?: throw MathFailure("二项分布需要 n。")).toInt(), params["p"] ?: throw MathFailure("二项分布需要 p。"))
        "poisson", "泊松" -> poissonCdf(x, params["lambda"] ?: throw MathFailure("泊松分布需要 lambda。"))
        "uniform", "均匀" -> {
            val a = params["a"] ?: 0.0; val b = params["b"] ?: 1.0
            if (b <= a) throw MathFailure("均匀分布需要 a < b。")
            ((x - a) / (b - a)).coerceIn(0.0, 1.0)
        }
        "exponential", "指数" -> {
            val l = params["lambda"] ?: 1.0
            if (l <= 0) throw MathFailure("指数分布的 lambda 必须为正。")
            if (x < 0) 0.0 else 1.0 - exp(-l * x)
        }
        "t" -> tCdf(x, params["df"] ?: throw MathFailure("t 分布需要 df。"))
        "chi2", "chisquare", "卡方" -> chiSquareCdf(x, params["df"] ?: throw MathFailure("卡方分布需要 df。"))
        else -> throw MathFailure("不支持的分布：$name。")
    }

    fun distributionQuantile(name: String, params: Map<String, Double>, p: Double): Double = when (name.lowercase()) {
        "normal", "正态" -> {
            val mu = params["mu"] ?: params["mean"] ?: 0.0
            val sigma = params["sigma"] ?: params["std"] ?: 1.0
            mu + sigma * inverseNormal(p)
        }
        "uniform", "均匀" -> {
            val a = params["a"] ?: 0.0; val b = params["b"] ?: 1.0
            a + p * (b - a)
        }
        "exponential", "指数" -> {
            val l = params["lambda"] ?: 1.0
            -ln(1.0 - p) / l
        }
        "t" -> tQuantile(p, params["df"] ?: throw MathFailure("t 分布需要 df。"))
        "chi2", "chisquare", "卡方" -> chiSquareQuantile(p, params["df"] ?: throw MathFailure("卡方分布需要 df。"))
        "binomial", "二项" -> {
            val n = (params["n"] ?: throw MathFailure("二项分布需要 n。")).toInt()
            val prob = params["p"] ?: throw MathFailure("二项分布需要 p。")
            var k = 0
            while (k <= n && binomialCdf(k.toDouble(), n, prob) < p) k++
            k.toDouble()
        }
        "poisson", "泊松" -> {
            val lambda = params["lambda"] ?: throw MathFailure("泊松分布需要 lambda。")
            var k = 0
            while (poissonCdf(k.toDouble(), lambda) < p && k < 100000) k++
            k.toDouble()
        }
        else -> throw MathFailure("不支持的分布：$name。")
    }

    // —— 描述统计与推断 ——

    private fun quantileSorted(sorted: DoubleArray, q: Double): Double {
        if (sorted.isEmpty()) throw MathFailure("数据不能为空。")
        if (q < 0.0 || q > 1.0) throw MathFailure("分位数 q 必须在 [0, 1]。")
        val pos = (sorted.size - 1) * q
        val lo = floor(pos).toInt()
        val hi = ceil(pos).toInt()
        if (lo == hi) return sorted[lo]
        val frac = pos - lo
        return sorted[lo] * (1 - frac) + sorted[hi] * frac
    }

    fun describe(data: DoubleArray): DescribeStats {
        if (data.isEmpty()) throw MathFailure("数据不能为空。")
        data.forEach { if (!it.isFinite()) throw MathFailure("数据包含非有限数值。") }
        val sorted = data.sortedArray()
        val n = data.size
        val sum = data.sum()
        val mean = sum / n
        val median = quantileSorted(sorted, 0.5)
        val variancePopulation = if (n > 0) data.sumOf { (it - mean).pow(2) } / n else 0.0
        val varianceSample = if (n > 1) data.sumOf { (it - mean).pow(2) } / (n - 1) else null
        return DescribeStats(
            count = n, sum = sum, mean = mean, median = median,
            minimum = sorted.first(), maximum = sorted.last(),
            varianceSample = varianceSample, variancePopulation = variancePopulation,
            stdSample = varianceSample?.let { sqrt(it) }, stdPopulation = sqrt(variancePopulation),
            q1 = quantileSorted(sorted, 0.25), q3 = quantileSorted(sorted, 0.75),
            iqr = quantileSorted(sorted, 0.75) - quantileSorted(sorted, 0.25),
        )
    }

    fun confidenceInterval(data: DoubleArray, confidence: Double, knownSigma: Double? = null): Pair<Double, Double> {
        if (data.size < 2) throw MathFailure("置信区间至少需要 2 个样本点。")
        if (confidence <= 0.0 || confidence >= 1.0) throw MathFailure("置信水平必须在 (0, 1) 内，例如 0.95。")
        val mean = data.average()
        val alpha = 1.0 - confidence
        return if (knownSigma != null && knownSigma > 0) {
            val z = inverseNormal(1.0 - alpha / 2.0)
            val margin = z * knownSigma / sqrt(data.size.toDouble())
            (mean - margin) to (mean + margin)
        } else {
            val s = sqrt(data.sumOf { (it - mean).pow(2) } / (data.size - 1))
            val t = tQuantile(1.0 - alpha / 2.0, (data.size - 1).toDouble())
            val margin = t * s / sqrt(data.size.toDouble())
            (mean - margin) to (mean + margin)
        }
    }

    fun oneSampleT(data: DoubleArray, mu: Double): TTestResult {
        if (data.size < 2) throw MathFailure("单样本 t 检验至少需要 2 个样本。")
        val mean = data.average()
        val sd = sqrt(data.sumOf { (it - mean).pow(2) } / (data.size - 1))
        if (sd == 0.0) throw MathFailure("样本标准差为 0，无法进行 t 检验。")
        val t = (mean - mu) / (sd / sqrt(data.size.toDouble()))
        val df = (data.size - 1).toDouble()
        val p = 2.0 * (1.0 - tCdf(abs(t), df))
        return TTestResult(
            testName = "单样本 t 检验（H0: μ = ${MathText.number(mu)}）",
            statistic = t, degreesOfFreedom = df, pValue = p, difference = mean - mu,
            conclusion = significanceConclusion(p),
            details = listOf("样本均值 = ${MathText.number(mean)}", "样本标准差 = ${MathText.number(sd)}", "样本量 n = ${data.size}"),
        )
    }

    fun twoSampleT(a: DoubleArray, b: DoubleArray, paired: Boolean = false): TTestResult {
        if (paired) {
            if (a.size != b.size || a.size < 2) throw MathFailure("配对 t 检验要求两组数据长度相同且至少 2 对。")
            val diff = DoubleArray(a.size) { a[it] - b[it] }
            val result = oneSampleT(diff, 0.0)
            return result.copy(
                testName = "配对样本 t 检验（H0: 差值均值 = 0）",
                details = listOf("平均差值 = ${MathText.number(diff.average())}", "配对数 = ${a.size}"),
            )
        }
        if (a.size < 2 || b.size < 2) throw MathFailure("两独立样本 t 检验每组至少需要 2 个样本。")
        val meanA = a.average(); val meanB = b.average()
        val varA = a.sumOf { (it - meanA).pow(2) } / (a.size - 1)
        val varB = b.sumOf { (it - meanB).pow(2) } / (b.size - 1)
        if (varA + varB == 0.0) throw MathFailure("两组样本方差都为 0，无法进行 t 检验。")
        val se2 = varA / a.size + varB / b.size
        val t = (meanA - meanB) / sqrt(se2)
        // Welch–Satterthwaite
        val df = se2 * se2 / ((varA / a.size).pow(2) / (a.size - 1) + (varB / b.size).pow(2) / (b.size - 1))
        val p = 2.0 * (1.0 - tCdf(abs(t), df))
        return TTestResult(
            testName = "Welch 两独立样本 t 检验（H0: μ1 = μ2）",
            statistic = t, degreesOfFreedom = df, pValue = p, difference = meanA - meanB,
            conclusion = significanceConclusion(p),
            details = listOf(
                "样本1：均值 ${MathText.number(meanA)}，方差 ${MathText.number(varA)}，n=${a.size}",
                "样本2：均值 ${MathText.number(meanB)}，方差 ${MathText.number(varB)}，n=${b.size}",
            ),
        )
    }

    private fun significanceConclusion(p: Double): String = when {
        p < 0.01 -> "p < 0.01，在 0.01 水平下显著拒绝原假设"
        p < 0.05 -> "p < 0.05，在 0.05 水平下拒绝原假设"
        p < 0.10 -> "0.05 ≤ p < 0.10，仅在 0.10 水平下边缘显著"
        else -> "p ≥ 0.10，没有足够证据拒绝原假设"
    }

    fun correlation(x: DoubleArray, y: DoubleArray): Pair<Double, Double> {
        if (x.size != y.size || x.size < 2) throw MathFailure("相关系数要求两组数据长度相同且至少 2 对。")
        val mx = x.average(); val my = y.average()
        val cov = x.indices.sumOf { (x[it] - mx) * (y[it] - my) } / (x.size - 1)
        val sx = sqrt(x.sumOf { (it - mx).pow(2) } / (x.size - 1))
        val sy = sqrt(y.sumOf { (it - my).pow(2) } / (y.size - 1))
        if (sx == 0.0 || sy == 0.0) throw MathFailure("存在常数序列，相关系数无定义。")
        return (cov / (sx * sy)) to cov
    }

    fun regression(x: DoubleArray, y: DoubleArray, degree: Int = 1): RegressionResult {
        if (x.size != y.size || x.size < 2) throw MathFailure("回归要求 x、y 长度相同且至少 2 个点。")
        if (degree < 1 || degree > 8) throw MathFailure("多项式回归次数必须在 1 到 8 之间。")
        if (x.size <= degree) throw MathFailure("样本点数必须大于多项式次数，否则会过拟合且矩阵奇异。")
        val design = Array(x.size) { i -> DoubleArray(degree + 1) { j -> x[i].pow(j) } }
        val fit = MathLinearAlgebraEngine.leastSquares(design, y)
        val meanY = y.average()
        val sst = y.sumOf { (it - meanY).pow(2) }
        val sse = y.indices.sumOf { (y[it] - fit.fitted[it]).pow(2) }
        val r2 = if (sst > 1e-12) 1.0 - sse / sst else 1.0
        return RegressionResult(fit.coefficients, r2, sqrt(sse / y.size), fit.fitted)
    }
}