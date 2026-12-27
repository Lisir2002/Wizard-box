package com.wizard.wmb.core.math

import java.math.BigDecimal
import java.math.BigInteger
import java.util.TreeMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 精确根式数：所有由有理数经 +、-、*、/、整数幂与平方根（开方后提取平方因子）得到的实数，
 * 均可写成 Σ c_i · √sq_i · π^k 的有理线性组合（Besicovitch 平方根基空间）。
 * sq 为无平方因子的正整数（sq=1 且 piPow=0 表示有理部分），系数统一用最简分数 Rat。
 */
data class RadKey(val sq: Long = 1L, val piPow: Int = 0) : Comparable<RadKey> {
    override fun compareTo(other: RadKey): Int =
        if (sq != other.sq) sq.compareTo(other.sq) else piPow.compareTo(other.piPow)
}

class RadSum internal constructor(entries: Map<RadKey, Rat>) {
    internal val terms: TreeMap<RadKey, Rat> = TreeMap<RadKey, Rat>().apply {
        entries.forEach { (k, v) ->
            if (k.piPow in 0..8 && v.numerator.signum() != 0) put(k, v)
        }
    }

    constructor() : this(emptyMap())

    val isZero: Boolean get() = terms.isEmpty()
    val isRational: Boolean get() = asRat() != null

    fun isInteger(): Boolean = asRat()?.isInteger() == true

    fun asRat(): Rat? = when {
        terms.isEmpty() -> Rat.of(0)
        terms.size == 1 && terms.containsKey(RadKey(1, 0)) -> terms[RadKey(1, 0)]
        else -> null
    }

    /** 若整体是 r·π（单个 π 倍项），返回有理数 r；否则返回 null。 */
    fun asPiMultiple(): Rat? {
        if (terms.size != 1) return null
        val e = terms.entries.first()
        return if (e.key.sq == 1L && e.key.piPow == 1) e.value else null
    }

    operator fun plus(other: RadSum): RadSum {
        val map = TreeMap<RadKey, Rat>(terms)
        other.terms.forEach { (k, v) ->
            val merged = (map[k] ?: Rat.of(0)) + v
            if (merged.numerator.signum() == 0) map.remove(k) else map[k] = merged
        }
        return RadSum(map)
    }

    operator fun unaryMinus(): RadSum = RadSum(terms.mapValues { it.value.negate() })

    operator fun minus(other: RadSum): RadSum = this + (-other)

    fun timesRat(r: Rat): RadSum {
        if (r.numerator.signum() == 0 || isZero) return RadSum()
        if (r.numerator == BigInteger.ONE && r.denominator == BigInteger.ONE) return this
        return RadSum(terms.mapValues { it.value * r }.filterValues { it.numerator.signum() != 0 })
    }

    operator fun times(other: RadSum): RadSum {
        if (isZero || other.isZero) return RadSum()
        val acc = mutableMapOf<RadKey, Rat>()
        terms.forEach { (k1, c1) ->
            other.terms.forEach { (k2, c2) ->
                val piPow = k1.piPow + k2.piPow
                if (piPow > 8) throw MathFailure("π 的幂次过高，转为数值近似。")
                val (outFactor, sqFree) = factorSquare(BigInteger.valueOf(k1.sq) * BigInteger.valueOf(k2.sq))
                if (sqFree.bitLength() > 62) throw MathFailure("根式底数过大，转为数值近似。")
                val key = RadKey(sqFree.toLong(), piPow)
                val coeff = c1 * c2 * Rat.of(outFactor, BigInteger.ONE)
                val merged = (acc[key] ?: Rat.of(0)) + coeff
                if (merged.numerator.signum() == 0) acc.remove(key) else acc[key] = merged
            }
        }
        return RadSum(acc)
    }

    /** 除以精确根式数：有理分母直接约分；含根号分母通过共轭逐步有理化并自动合并同类根式。 */
    operator fun div(other: RadSum): RadSum {
        if (other.isZero) throw MathFailure("除数不能为 0。")
        other.asRat()?.let { r -> return timesRat(Rat.of(1) / r) }
        val expected = toDouble() / other.toDouble()
        var num = this
        var den = other
        repeat(12) {
            den.asRat()?.let { r ->
                val res = num.timesRat(Rat.of(1) / r)
                if (abs(res.toDouble() - expected) <= 1e-7 * max(1.0, abs(expected))) return res
                throw MathFailure("根式除法自检未通过，转数值近似。")
            }
            val candidates = mutableListOf<Triple<RadSum, RadSum, Int>>()
            den.terms.keys.filter { it.piPow == 0 }.forEach { key ->
                val coeff = den.terms[key] ?: return@forEach
                val term = RadSum(mapOf(key to coeff))
                // conj = den - 2·t_k，满足 den * conj = Rest² - t_k²（消去 t_k 的全部交叉项）
                val conj = den - term.timesRat(Rat.of(2))
                val nd = runCatching { den.times(conj) }.getOrNull() ?: return@forEach
                if (nd.isZero || nd.terms.size > 48) return@forEach
                val nn = runCatching { num.times(conj) }.getOrNull() ?: return@forEach
                if (nn.terms.size > 48) return@forEach
                candidates += Triple(nn, nd, nd.terms.size)
            }
            val best = candidates.filter { it.second.asRat() != null || it.third < den.terms.size }.minByOrNull { if (it.second.asRat() != null) -1 else it.third }
                ?: throw MathFailure("复杂根式分母暂无法完全有理化。")
            num = best.first
            den = best.second
        }
        throw MathFailure("复杂根式分母有理化步数超限。")
    }

    fun pow(n: Int): RadSum {
        if (n == 0) return ofRat(1)
        if (abs(n) > 64) throw MathFailure("精确模式支持的整数指数范围为 -64..64。")
        if (n < 0) return pow(-n).reciprocal()
        var result = ofRat(1)
        var base = this
        var e = n
        while (e > 0) {
            if (e and 1 == 1) result = result * base
            e = e shr 1
            if (e > 0) base = base * base
        }
        return result
    }

    fun reciprocal(): RadSum = RadSum.of(Rat.of(1)).div(this)

    fun toDouble(): Double = terms.entries.sumOf { (k, c) ->
        c.toDouble() * sqrt(k.sq.toDouble()) * Math.pow(PI, k.piPow.toDouble())
    }

    /** 供工具/模型读取的标准 ASCII 文本，如 sqrt(2)/2、2*sqrt(3)、pi/4。 */
    fun toPlain(): String = formatTerms(
        zero = "0",
        sepPlus = " + ",
        sepMinus = " - ",
        negPrefix = "-",
        radicalOf = { "sqrt($it)" },
        piOf = { p -> if (p == 1) "pi" else "pi^$p" },
        radicalJoin = "*",
    )

    /** 供卡片/界面直接阅读的 Unicode 文本，如 √2/2、2√3、π/4，不含 LaTeX 反斜杠。 */
    fun toDisplayText(): String {
        val sup = mapOf(2 to "²", 3 to "³", 4 to "⁴", 5 to "⁵", 6 to "⁶", 7 to "⁷", 8 to "⁸")
        return formatTerms(
            zero = "0",
            sepPlus = " + ",
            sepMinus = " - ",
            negPrefix = "-",
            radicalOf = { "√$it" },
            piOf = { p -> if (p == 1) "π" else "π" + (sup[p] ?: "^$p") },
            radicalJoin = "",
        )
    }

    /** 标准 LaTeX（不含 $ 定界符），如 \frac{\sqrt{2}}{2}、2\sqrt{3}。 */
    fun toLatex(): String {
        if (isZero) return "0"
        val sb = StringBuilder()
        var first = true
        displayEntries().forEach { (k, c) ->
            val sign = c.numerator.signum()
            val neg = sign < 0
            val nAbs = c.numerator.abs()
            val d = c.denominator
            val mag: String = if (k.sq == 1L && k.piPow == 0) {
                if (d == BigInteger.ONE) nAbs.toString() else "\\frac{$nAbs}{$d}"
            } else {
                val numPrefix = if (nAbs == BigInteger.ONE) "" else nAbs.toString()
                val sqPart = if (k.sq > 1L) "\\sqrt{${k.sq}}" else ""
                val piPart = when {
                    k.piPow == 0 -> ""
                    k.piPow == 1 -> "\\pi"
                    else -> "\\pi^{${k.piPow}}"
                }
                val body = numPrefix + sqPart + piPart
                if (d == BigInteger.ONE) body else "\\frac{$body}{$d}"
            }
            when {
                first -> { if (neg) sb.append('-'); sb.append(mag); first = false }
                neg -> sb.append(" - ").append(mag)
                else -> sb.append(" + ").append(mag)
            }
        }
        return sb.toString()
    }

    private fun formatTerms(
        zero: String,
        sepPlus: String,
        sepMinus: String,
        negPrefix: String,
        radicalOf: (Long) -> String,
        piOf: (Int) -> String,
        radicalJoin: String,
    ): String {
        if (isZero) return zero
        val sb = StringBuilder()
        var first = true
        displayEntries().forEach { (k, c) ->
            val neg = c.numerator.signum() < 0
            val nAbs = c.numerator.abs()
            val d = c.denominator
            val mag: String = if (k.sq == 1L && k.piPow == 0) {
                if (d == BigInteger.ONE) nAbs.toString() else "$nAbs/$d"
            } else {
                val sqPart = if (k.sq > 1L) radicalOf(k.sq) else ""
                val piPart = if (k.piPow > 0) piOf(k.piPow) else ""
                val join = if (sqPart.isNotEmpty() && piPart.isNotEmpty()) radicalJoin else ""
                val coeffJoin = if (nAbs != BigInteger.ONE && (sqPart.isNotEmpty() || piPart.isNotEmpty())) radicalJoin else ""
                val body = (if (nAbs == BigInteger.ONE) "" else nAbs.toString()) + coeffJoin + sqPart + join + piPart
                if (d == BigInteger.ONE) body else "$body/$d"
            }
            when {
                first -> { if (neg) sb.append(negPrefix); sb.append(mag); first = false }
                neg -> sb.append(sepMinus).append(mag)
                else -> sb.append(sepPlus).append(mag)
            }
        }
        return sb.toString()
    }

    private fun displayEntries(): List<Map.Entry<RadKey, Rat>> =
        terms.entries.sortedWith(
            compareBy({ if (it.key.sq == 1L && it.key.piPow == 0) 1 else 0 }, { it.key.sq }, { it.key.piPow }),
        )

    companion object {
        fun of(r: Rat): RadSum = if (r.numerator.signum() == 0) RadSum() else RadSum(mapOf(RadKey(1, 0) to r))
        fun ofRat(num: Long, den: Long = 1L): RadSum = of(Rat.of(num, den))
        fun pi(): RadSum = RadSum(mapOf(RadKey(1, 1) to Rat.of(1)))
    }
}

private val SIEVE_LIMIT = 1_000_000

private val PRIMES: IntArray by lazy {
    val composite = BooleanArray(SIEVE_LIMIT + 1)
    val list = ArrayList<Int>()
    for (i in 2..SIEVE_LIMIT) {
        if (!composite[i]) {
            list.add(i)
            if (i.toLong() * i <= SIEVE_LIMIT) {
                var m = i * i
                while (m <= SIEVE_LIMIT) { composite[m] = true; m += i }
            }
        }
    }
    list.toIntArray()
}

/** 把正整数 n 分解为 n = out² · sqFree（sqFree 无平方因子）。要求 n ≤ 10^18。 */
private fun factorSquare(n: BigInteger): Pair<BigInteger, BigInteger> {
    if (n.signum() <= 0) throw MathFailure("开方数必须为正数。")
    if (n > BigInteger.valueOf(1_000_000_000_000_000_000L)) {
        throw MathFailure("被开方整数过大（超过 10^18），转为数值近似。")
    }
    var rem = n.toLong()
    var out = 1L
    var sqFree = 1L
    for (p in PRIMES) {
        if (rem % p != 0L) continue
        var e = 0
        while (rem % p == 0L) { rem /= p; e++ }
        repeat(e / 2) { out *= p }
        if (e % 2 == 1) sqFree *= p
        if (rem == 1L) break
    }
    if (rem > 1L) {
        val r = sqrt(rem.toDouble()).toLong()
        var adj = r
        while ((adj + 1) * (adj + 1) <= rem) adj++
        while (adj * adj > rem) adj--
        if (adj * adj == rem) {
            out *= adj
        } else {
            // 剩余素因子均 > 10^6，且乘积 ≤ 10^18、非完全平方，故必为无平方因子之积
            sqFree *= rem
        }
    }
    return BigInteger.valueOf(out) to BigInteger.valueOf(sqFree)
}

private fun isqrtExact(n: BigInteger): BigInteger? {
    if (n.signum() < 0) return null
    if (n.signum() == 0) return BigInteger.ZERO
    var x = BigInteger.ONE.shiftLeft((n.bitLength() + 1) / 2)
    while (true) {
        val y = x.add(n.divide(x)).shiftRight(1)
        if (y >= x) return x.takeIf { it * it == n }
        x = y
    }
}

/** √q（q 为非负有理数），自动提取平方因子并分母有理化：√(n/d) = √((n·d)的平方因子部分) / d。 */
fun sqrtRatRadical(q: Rat): RadSum {
    if (q.numerator.signum() < 0) throw MathFailure("负数不能在实数范围内开平方。")
    if (q.numerator.signum() == 0) return RadSum()
    val prod = q.numerator * q.denominator
    val (outFactor, sqFree) = factorSquare(prod)
    if (sqFree == BigInteger.ONE) return RadSum.of(Rat.of(outFactor, q.denominator))
    val key = RadKey(sqFree.toLong(), 0)
    return RadSum(mapOf(key to Rat.of(outFactor, q.denominator)))
}

/** 对 RadSum 开平方：有理数直接开方；两项型根式（如 3+2√2）尝试拆成 (√u ± √v)² 形式。 */
fun sqrtRadSum(value: RadSum): RadSum {
    if (value.isZero) return RadSum()
    value.asRat()?.let { return sqrtRatRadical(it) }
    if (value.toDouble() < -1e-12) throw MathFailure("负数不能在实数范围内开平方。")
    val keys = value.terms.keys.toList()
    if (keys.size == 2) {
        val ratKey = keys.firstOrNull { it.sq == 1L && it.piPow == 0 }
        val radKey = keys.firstOrNull { it.sq > 1L && it.piPow == 0 }
        if (ratKey != null && radKey != null) {
            val a = value.terms.getValue(ratKey)
            val b = value.terms.getValue(radKey)
            val c2 = a * a - b * b * Rat.of(radKey.sq)
            if (c2.numerator.signum() >= 0) {
                val nr = isqrtExact(c2.numerator)
                val dr = isqrtExact(c2.denominator)
                if (nr != null && dr != null) {
                    val c = Rat.of(nr, dr)
                    val two = Rat.of(2)
                    val u = (a + c) / two
                    val v = (a - c) / two
                    if (u.numerator.signum() >= 0 && v.numerator.signum() >= 0) {
                        val posPart = sqrtRadSum(RadSum.of(u))
                        val negPart = sqrtRadSum(RadSum.of(v))
                        val candidate = if (b.numerator.signum() >= 0) posPart + negPart else posPart - negPart
                        val expected = sqrt(value.toDouble())
                        if (abs(candidate.toDouble() - expected) <= 1e-7 * max(1.0, expected)) return candidate
                    }
                }
            }
        }
    }
    throw MathFailure("该根式嵌套暂不能化为简单根式，已转数值计算。")
}

private fun ratFromDoubleLiteral(value: Double): Rat {
    if (!value.isFinite()) throw MathFailure("无穷值不能做精确有理数运算。")
    val bd = BigDecimal.valueOf(value).stripTrailingZeros()
    val scale = bd.scale()
    if (scale !in -20..30 || bd.unscaledValue().bitLength() > 120) throw MathFailure("十进制字面值过大，转数值计算。")
    return if (scale >= 0) Rat.of(bd.unscaledValue(), BigInteger.TEN.pow(scale))
    else Rat.of(bd.unscaledValue() * BigInteger.TEN.pow(-scale), BigInteger.ONE)
}

private fun integerNthRoot(value: BigInteger, degree: Int): BigInteger? {
    if (value.signum() < 0 || degree < 2 || degree > 20) return null
    if (value <= BigInteger.ONE) return value
    var low = BigInteger.ONE
    var high = BigInteger.ONE.shiftLeft(value.bitLength() / degree + 1)
    while (low <= high) {
        val mid = low.add(high).shiftRight(1)
        val p = mid.pow(degree)
        when {
            p == value -> return mid
            p < value -> low = mid.add(BigInteger.ONE)
            else -> high = mid.subtract(BigInteger.ONE)
        }
    }
    return null
}

private fun factorialRat(n: Long): Rat {
    var acc = BigInteger.ONE
    for (i in 2L..n) acc *= BigInteger.valueOf(i)
    return Rat.of(acc, BigInteger.ONE)
}

/** 精确三角函数特殊角（π 的有理倍数，且分母能整除 12，即 15° 的整数倍）。 */
private fun exactTrig(name: String, angle: RadSum): RadSum {
    val mult = angle.asPiMultiple() ?: throw MathFailure("仅特殊角（π 的有理倍数）支持精确三角函数值。")
    // 归一化 u = mult mod 2，范围 [0, 2)
    val d = mult.denominator
    var q = mult.numerator.divide(d)
    if (mult.numerator.remainder(d).signum() < 0) q = q.subtract(BigInteger.ONE)
    val two = Rat.of(2)
    var u = mult - two * Rat.of(q, BigInteger.ONE)
    while (u.compareTo(two) >= 0) u = u - two
    while (u.numerator.signum() < 0) u = u + two

    fun sinQ1(r: Rat): RadSum = when {
        r == Rat.of(0) -> RadSum()
        r == Rat.of(1, 12) -> (sqrtRatRadical(Rat.of(6)) - sqrtRatRadical(Rat.of(2))) * RadSum.ofRat(1, 4)
        r == Rat.of(1, 6) -> RadSum.ofRat(1, 2)
        r == Rat.of(1, 4) -> sqrtRatRadical(Rat.of(1, 2))
        r == Rat.of(1, 3) -> sqrtRatRadical(Rat.of(3)) * RadSum.ofRat(1, 2)
        r == Rat.of(5, 12) -> (sqrtRatRadical(Rat.of(6)) + sqrtRatRadical(Rat.of(2))) * RadSum.ofRat(1, 4)
        r == Rat.of(1, 2) -> RadSum.ofRat(1)
        else -> throw MathFailure("该角度不属于预置特殊角。")
    }
    fun cosQ1(r: Rat): RadSum = when {
        r == Rat.of(0) -> RadSum.ofRat(1)
        r == Rat.of(1, 12) -> (sqrtRatRadical(Rat.of(6)) + sqrtRatRadical(Rat.of(2))) * RadSum.ofRat(1, 4)
        r == Rat.of(1, 6) -> sqrtRatRadical(Rat.of(3)) * RadSum.ofRat(1, 2)
        r == Rat.of(1, 4) -> sqrtRatRadical(Rat.of(1, 2))
        r == Rat.of(1, 3) -> RadSum.ofRat(1, 2)
        r == Rat.of(5, 12) -> (sqrtRatRadical(Rat.of(6)) - sqrtRatRadical(Rat.of(2))) * RadSum.ofRat(1, 4)
        r == Rat.of(1, 2) -> RadSum()
        else -> throw MathFailure("该角度不属于预置特殊角。")
    }

    val half = Rat.of(1, 2)
    val one = Rat.of(1)
    val threeHalf = Rat.of(3, 2)
    val pair = when {
        u <= half -> Pair(sinQ1(u), cosQ1(u))
        u <= one -> { val r = one - u; Pair(sinQ1(r), -cosQ1(r)) }
        u <= threeHalf -> { val r = u - one; Pair(-sinQ1(r), -cosQ1(r)) }
        else -> { val r = two - u; Pair(-sinQ1(r), cosQ1(r)) }
    }
    return when (name) {
        "sin" -> pair.first
        "cos" -> pair.second
        "tan" -> {
            if (pair.second.isZero) throw MathFailure("该角度正切值不存在（cos = 0）。")
            pair.first.div(pair.second)
        }
        else -> throw MathFailure("不支持的精确三角函数 $name。")
    }
}

/** 精确根式求值；不支持的结构抛出 MathFailure，由调用方捕获回退到数值计算。 */
fun exactRadicalEval(expr: Expr, env: Map<String, RadSum> = emptyMap()): RadSum = when (expr) {
    is Expr.Num -> RadSum.of(ratFromDoubleLiteral(expr.value))
    is Expr.Var -> {
        env[expr.name] ?: when (expr.name) {
            "pi", "π" -> RadSum.pi()
            "tau" -> RadSum.pi() * RadSum.ofRat(2)
            "phi" -> (RadSum.ofRat(1) + sqrtRatRadical(Rat.of(5))) * RadSum.ofRat(1, 2)
            else -> throw MathFailure("变量 ${expr.name} 未提供精确值，无法精确求值。")
        }
    }
    is Expr.Neg -> -exactRadicalEval(expr.value, env)
    is Expr.Add -> expr.terms.fold(RadSum()) { acc, t -> acc + exactRadicalEval(t, env) }
    is Expr.Mul -> expr.factors.fold(RadSum.ofRat(1)) { acc, f -> acc * exactRadicalEval(f, env) }
    is Expr.Pow -> {
        val base = exactRadicalEval(expr.base, env)
        val exp = exactRadicalEval(expr.exponent, env).asRat()
            ?: throw MathFailure("精确幂运算的指数必须是精确有理数。")
        if (exp.isInteger()) {
            val n = exp.numerator.intValueExact()
            base.pow(n)
        } else {
            val p = exp.numerator.intValueExact()
            val q = exp.denominator.intValueExact()
            val powered = base.pow(p)
            when (q) {
                2 -> sqrtRadSum(powered)
                3 -> {
                    val r = powered.asRat() ?: throw MathFailure("仅有理数支持非立方数精确开三次方识别。")
                    val nr = integerNthRoot(r.numerator.abs(), 3)
                    val dr = integerNthRoot(r.denominator, 3)
                    if (nr != null && dr != null) {
                        val neg = r.numerator.signum() < 0
                        RadSum.of(Rat.of(if (neg) nr.negate() else nr, dr))
                    } else throw MathFailure("非完全立方数，不硬算小数。")
                }
                else -> throw MathFailure("非平方/立方分数次幂保留数值近似。")
            }
        }
    }
    is Expr.Call -> when (expr.name) {
        "sqrt" -> sqrtRadSum(exactRadicalEval(expr.args.singleOrNull() ?: throw MathFailure("sqrt 需要 1 个参数。"), env))
        "pow" -> {
            if (expr.args.size != 2) throw MathFailure("pow 需要 2 个参数。")
            exactRadicalEval(Expr.Pow(expr.args[0], expr.args[1]), env)
        }
        "root" -> {
            if (expr.args.size != 2) throw MathFailure("root(x, n) 需要 2 个参数。")
            val deg = exactRadicalEval(expr.args[1], env).asRat()?.takeIf { it.isInteger() }?.numerator?.toInt()
                ?: throw MathFailure("root 的根指数必须是整数。")
            val x = exactRadicalEval(expr.args[0], env)
            when {
                deg == 2 -> sqrtRadSum(x)
                deg > 0 && deg <= 20 -> {
                    val r = x.asRat() ?: throw MathFailure("仅精确有理数支持 n 次方根识别。")
                    if (r.numerator.signum() < 0 && deg % 2 == 0) throw MathFailure("负数不能开偶次方。")
                    val nr = integerNthRoot(r.numerator.abs(), deg)
                    val dr = integerNthRoot(r.denominator, deg)
                    if (nr != null && dr != null) {
                        val neg = r.numerator.signum() < 0
                        RadSum.of(Rat.of(if (neg) nr.negate() else nr, dr))
                    } else throw MathFailure("非完全 ${deg} 次方数。")
                }
                else -> throw MathFailure("不支持的根指数 $deg。")
            }
        }
        "percent" -> exactRadicalEval(expr.args.singleOrNull() ?: throw MathFailure("percent 需要 1 个参数。"), env) * RadSum.ofRat(1, 100)
        "factorial" -> {
            val v = exactRadicalEval(expr.args.singleOrNull() ?: throw MathFailure("factorial 需要 1 个参数。"), env).asRat()
            if (v == null || !v.isInteger() || v.numerator.signum() < 0 || v.numerator > BigInteger.valueOf(170)) {
                throw MathFailure("精确阶乘只支持 0..170 的整数。")
            }
            RadSum.of(factorialRat(v.numerator.toLong()))
        }
        "abs" -> {
            val v = exactRadicalEval(expr.args.singleOrNull() ?: throw MathFailure("abs 需要 1 个参数。"), env)
            v.asRat()?.let { RadSum.of(it.abs()) } ?: if (v.toDouble() < -1e-12) -v else v
        }
        "min", "max" -> {
            if (expr.args.isEmpty()) throw MathFailure("${expr.name} 至少 1 个参数。")
            val list = expr.args.map { exactRadicalEval(it, env) }
            val useMin = expr.name == "min"
            list.reduce { acc, r -> if ((acc.toDouble() <= r.toDouble()) == useMin) acc else r }
        }
        "sin", "cos", "tan" -> exactTrig(expr.name, exactRadicalEval(expr.args.singleOrNull() ?: throw MathFailure("${expr.name} 需要 1 个参数。"), env))
        else -> throw MathFailure("函数 ${expr.name} 无通用初等精确根式闭式，已转数值计算。")
    }
}

/** 精确求值并用数值结果做一致性核对，防止 AST/语义差异引入错误精确式。 */
fun evalExactRadicalChecked(
    expr: Expr,
    env: Map<String, RadSum> = emptyMap(),
    expectedDouble: Double? = null,
): RadSum {
    val result = exactRadicalEval(expr, env)
    val approx = result.toDouble()
    if (!approx.isFinite()) throw MathFailure("精确结果非有限实数。")
    val expected = expectedDouble ?: runCatching { expr.eval(emptyMap()) }.getOrNull()
    if (expected != null && expected.isFinite()) {
        if (abs(approx - expected) > 1e-6 * max(1.0, abs(expected))) {
            throw MathFailure("精确结果与数值求值不一致（$approx vs $expected），转数值结果。")
        }
    }
    return result
}
