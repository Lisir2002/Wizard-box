package com.wizard.wmb.core.math

import java.math.BigInteger
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

// ———————————————————— 离散数学与数论 ————————————————————

data class GraphEdge(val u: String, val v: String, val weight: Double = 1.0)

data class ShortestPathResult(
    val path: List<String>,
    val distance: Double,
) {
    fun distanceText(): String = if (distance == Double.POSITIVE_INFINITY) "不可达" else MathText.number(distance)
}

data class GraphSummary(
    val vertexCount: Int,
    val edgeCount: Int,
    val isConnected: Boolean,
    val components: List<List<String>>,
    val bipartite: Boolean,
    val degreeSequence: List<Pair<String, Int>>,
)

data class TruthTable(
    val variables: List<String>,
    val rows: List<Pair<Map<String, Boolean>, Boolean>>,
    val isTautology: Boolean,
    val isContradiction: Boolean,
)

object MathDiscreteEngine {

    // —— 数论 ——

    fun gcd(a: BigInteger, b: BigInteger): BigInteger {
        var x = a.abs(); var y = b.abs()
        while (y != BigInteger.ZERO) {
            val t = x % y
            x = y
            y = t
        }
        return x
    }

    fun extendedGcd(a: BigInteger, b: BigInteger): Triple<BigInteger, BigInteger, BigInteger> {
        var oldR = a; var r = b
        var oldS = BigInteger.ONE; var s = BigInteger.ZERO
        var oldT = BigInteger.ZERO; var t = BigInteger.ONE
        while (r != BigInteger.ZERO) {
            val q = oldR / r
            val tr = oldR - q * r; oldR = r; r = tr
            val ts = oldS - q * s; oldS = s; s = ts
            val tt = oldT - q * t; oldT = t; t = tt
        }
        return Triple(oldR, oldS, oldT)
    }

    fun modInverse(a: BigInteger, m: BigInteger): BigInteger {
        if (m <= BigInteger.ONE) throw MathFailure("模数 m 必须大于 1。")
        val (g, x, _) = extendedGcd(a, m)
        if (g != BigInteger.ONE) throw MathFailure("$a 在模 $m 下没有乘法逆元（gcd=${g}）。")
        return x.mod(m)
    }

    fun modPow(base: BigInteger, exponent: BigInteger, modulus: BigInteger): BigInteger {
        if (modulus <= BigInteger.ZERO) throw MathFailure("模数必须为正。")
        if (exponent < BigInteger.ZERO) throw MathFailure("模幂指数必须为非负整数。")
        return base.mod(modulus).modPow(exponent, modulus)
    }

    /** 一般中国剩余定理（模数不必互素）。返回 (最小非负解 x, lcm)，无解返回 null。 */
    fun crt(congruences: List<Pair<BigInteger, BigInteger>>): Pair<BigInteger, BigInteger>? {
        if (congruences.isEmpty()) throw MathFailure("至少需要一个同余式。")
        var (x, m) = congruences[0].let { (a, mod) ->
            if (mod <= BigInteger.ONE) throw MathFailure("模数必须大于 1。")
            a.mod(mod) to mod
        }
        for (i in 1 until congruences.size) {
            val (a, n) = congruences[i]
            if (n <= BigInteger.ONE) throw MathFailure("模数必须大于 1。")
            val g = gcd(m, n)
            val diff = a - x
            if (diff % g != BigInteger.ZERO) return null
            val m1 = m / g
            val n1 = n / g
            val k = (diff / g).mod(n1) * modInverse(m1.mod(n1), n1) % n1
            x += m * k
            m = m1 * n * g
            x = x.mod(m)
        }
        return x to m
    }

    fun isPrime(n: BigInteger): Boolean = n >= BigInteger.TWO && n.isProbablePrime(60)

    fun factorize(nRaw: BigInteger): List<Pair<BigInteger, Int>> {
        if (nRaw <= BigInteger.ONE) throw MathFailure("分解质因数需要整数 n ≥ 2。")
        val factors = mutableListOf<BigInteger>()
        var n = nRaw
        fun factorRec(value: BigInteger) {
            if (value == BigInteger.ONE) return
            if (value.isProbablePrime(50)) { factors += value; return }
            val d = pollardRho(value)
            factorRec(d)
            factorRec(value / d)
        }
        // 先除小质数，避免 Pollard Rho 在小数上反复调用
        val smallPrimes = intArrayOf(2, 3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37, 41, 43, 47)
        for (p in smallPrimes) {
            val bp = BigInteger.valueOf(p.toLong())
            while (n % bp == BigInteger.ZERO) { factors += bp; n /= bp }
        }
        if (n > BigInteger.ONE) factorRec(n)
        return factors.groupingBy { it }.eachCount().toList().sortedBy { it.first }
    }

    private fun pollardRho(n: BigInteger): BigInteger {
        if (n % BigInteger.TWO == BigInteger.ZERO) return BigInteger.TWO
        var c = BigInteger.ONE
        while (true) {
            var x = BigInteger.TWO
            var y = BigInteger.TWO
            var d = BigInteger.ONE
            var steps = 0
            while (d == BigInteger.ONE && steps < 200000) {
                x = (x * x + c) % n
                y = (y * y + c) % n
                y = (y * y + c) % n
                d = gcd((x - y).abs(), n)
                steps++
            }
            if (d != n && d != BigInteger.ONE) return d
            c += BigInteger.ONE
        }
    }

    fun factorialBig(n: Int): BigInteger {
        if (n < 0 || n > 100000) throw MathFailure("阶乘参数需在 0 到 100000 之间。")
        var result = BigInteger.ONE
        for (i in 2..n) result *= BigInteger.valueOf(i.toLong())
        return result
    }

    fun nCr(n: Int, k: Int): BigInteger {
        if (n < 0 || k < 0 || k > n) throw MathFailure("组合数要求 0 ≤ k ≤ n。")
        val kk = min(k, n - k)
        var result = BigInteger.ONE
        for (i in 1..kk) {
            result = result * BigInteger.valueOf((n - kk + i).toLong()) / BigInteger.valueOf(i.toLong())
        }
        return result
    }

    fun nPr(n: Int, k: Int): BigInteger {
        if (n < 0 || k < 0 || k > n) throw MathFailure("排列数要求 0 ≤ k ≤ n。")
        var result = BigInteger.ONE
        for (i in 0 until k) result *= BigInteger.valueOf((n - i).toLong())
        return result
    }

    /** 快速倍增求斐波那契 F(n)，返回 (F(n), F(n+1))。 */
    fun fibonacciPair(n: Long): Pair<BigInteger, BigInteger> {
        if (n < 0) throw MathFailure("斐波那契下标必须为非负整数。")
        if (n == 0L) return BigInteger.ZERO to BigInteger.ONE
        val (a, b) = fibonacciPair(n / 2)
        val c = a * (b * BigInteger.TWO - a)
        val d = a * a + b * b
        return if (n % 2 == 0L) c to d else d to (c + d)
    }

    // —— 集合 ——

    fun parseSet(text: String): List<String> =
        text.trim().removePrefix("{").removeSuffix("}").split(",", "，", " ")
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

    fun setOperation(aText: String, bText: String, op: String): List<String> {
        val a = parseSet(aText).toSet()
        val b = parseSet(bText).toSet()
        return when (op.lowercase()) {
            "union", "并", "并集" -> (a + b).sorted()
            "intersection", "交", "交集" -> (a intersect b).sorted()
            "difference", "差", "差集" -> (a - b).sorted()
            "symmetric_difference", "对称差" -> ((a - b) + (b - a)).sorted()
            "cartesian", "笛卡尔积" -> a.sorted().flatMap { x -> b.sorted().map { y -> "($x, $y)" } }
            else -> throw MathFailure("不支持的集合运算：$op。支持 union、intersection、difference、symmetric_difference、cartesian。")
        }
    }

    // —— 命题逻辑真值表 ——

    private class BoolParser(input: String, private val variables: List<String>) {
        private val tokens = tokenize(input)
        private var pos = 0

        private fun tokenize(raw: String): List<String> {
            val s = raw.replace("¬", "!").replace("∧", "&&").replace("∨", "||")
                .replace("→", "->").replace("↔", "<->").replace("⇒", "->")
            val result = mutableListOf<String>()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c.isWhitespace() -> i++
                    c == '(' || c == ')' || c == '!' -> { result += c.toString(); i++ }
                    c == '&' -> { result += "&&"; i += if (i + 1 < s.length && s[i + 1] == '&') 2 else 1 }
                    c == '|' -> { result += "||"; i += if (i + 1 < s.length && s[i + 1] == '|') 2 else 1 }
                    c == '^' -> { result += "^"; i++ }
                    c == '-' && i + 1 < s.length && s[i + 1] == '>' -> { result += "->"; i += 2 }
                    c == '<' && i + 2 < s.length && s[i + 1] == '-' && s[i + 2] == '>' -> { result += "<->"; i += 3 }
                    c.isLetterOrDigit() || c == '_' -> {
                        var j = i
                        while (j < s.length && (s[j].isLetterOrDigit() || s[j] == '_')) j++
                        val word = s.substring(i, j)
                        val lower = word.lowercase()
                        val mapped = when (lower) {
                            "and", "not", "or", "xor", "true", "false" -> lower
                            else -> word
                        }
                        result += mapped
                        i = j
                    }
                    else -> throw MathFailure("命题逻辑表达式中出现无法识别的字符：$c")
                }
            }
            return result
        }

        private fun peek(): String? = tokens.getOrNull(pos)
        private fun next(): String = tokens.getOrNull(pos++) ?: throw MathFailure("命题逻辑表达式不完整。")
        fun parse(): Boolean {
            val v = parseEquiv()
            if (pos != tokens.size) throw MathFailure("命题逻辑表达式在 ${tokens[pos]} 处无法解析。")
            return v
        }
        private fun parseEquiv(): Boolean {
            var left = parseImplies()
            while (peek() == "<->") { next(); val right = parseImplies(); left = left == right }
            return left
        }
        private fun parseImplies(): Boolean {
            val left = parseOr()
            if (peek() == "->") {
                next()
                val right = parseImplies()
                return !left || right
            }
            return left
        }
        private fun parseOr(): Boolean {
            var left = parseXor()
            while (peek() == "||" || peek()?.lowercase() == "or") { next(); val right = parseXor(); left = left || right }
            return left
        }
        private fun parseXor(): Boolean {
            var left = parseAnd()
            while (peek() == "^" || peek()?.lowercase() == "xor") { next(); val right = parseAnd(); left = left xor right }
            return left
        }
        private fun parseAnd(): Boolean {
            var left = parseNot()
            while (peek() == "&&" || peek()?.lowercase() == "and") { next(); val right = parseNot(); left = left && right }
            return left
        }
        private fun parseNot(): Boolean {
            if (peek() == "!" || peek()?.lowercase() == "not") { next(); return !parseNot() }
            return parsePrimary()
        }
        private fun parsePrimary(): Boolean {
            val token = next()
            return when {
                token == "(" -> {
                    val v = parseEquiv()
                    if (next() != ")") throw MathFailure("命题逻辑表达式缺少右括号。")
                    v
                }
                token.equals("true", true) || token == "1" -> true
                token.equals("false", true) || token == "0" -> false
                variables.contains(token) -> values[token] ?: throw MathFailure("变量 $token 缺少赋值。")
                else -> throw MathFailure("命题逻辑表达式中出现未知符号：$token。可用变量：${variables.joinToString()}。")
            }
        }
        var values: Map<String, Boolean> = emptyMap()
    }

    fun truthTable(expression: String): TruthTable {
        val cleaned = expression.replace("¬", "!").replace("∧", "&&").replace("∨", "||")
            .replace("→", "->").replace("↔", "<->")
        val varRegex = Regex("[A-Za-z_][A-Za-z0-9_]*")
        val keywords = setOf("and", "or", "not", "xor", "true", "false")
        val variables = varRegex.findAll(cleaned).map { it.value }.filter { it.lowercase() !in keywords }.distinct().sorted().toList()
        if (variables.size > 12) throw MathFailure("真值表最多支持 12 个变量（当前 ${variables.size} 个）。")
        val rows = mutableListOf<Pair<Map<String, Boolean>, Boolean>>()
        val total = 1 shl variables.size
        for (mask in 0 until total) {
            val assignment = variables.mapIndexed { i, name -> name to (((mask shr (variables.size - 1 - i)) and 1) == 1) }.toMap()
            val parser = BoolParser(cleaned, variables)
            parser.values = assignment
            rows += assignment to parser.parse()
        }
        return TruthTable(
            variables = variables,
            rows = rows,
            isTautology = rows.all { it.second },
            isContradiction = rows.none { it.second },
        )
    }

    // —— 基础图论 ——

    fun graphSummary(verticesInput: List<String>, edges: List<GraphEdge>): GraphSummary {
        val vertices = (verticesInput.ifEmpty { edges.flatMap { listOf(it.u, it.v) } }).distinct()
        if (vertices.isEmpty()) throw MathFailure("图至少需要一个顶点。")
        val adjacency = vertices.associateWith { mutableListOf<Pair<String, Double>>() }.toMutableMap()
        edges.forEach { e ->
            if (e.u !in vertices || e.v !in vertices) throw MathFailure("边 (${e.u}, ${e.v}) 引用了不存在的顶点。")
            adjacency[e.u]!!.add(e.v to e.weight)
            if (e.u != e.v) adjacency[e.v]!!.add(e.u to e.weight)
        }
        // 连通分量 + 二分图
        val visited = mutableSetOf<String>()
        val components = mutableListOf<List<String>>()
        val color = mutableMapOf<String, Int>()
        var bipartite = true
        for (start in vertices) {
            if (start in visited) continue
            val comp = mutableListOf<String>()
            val queue = ArrayDeque<String>()
            queue += start; visited += start; color[start] = 0
            while (queue.isNotEmpty()) {
                val u = queue.removeFirst()
                comp += u
                for ((v, _) in adjacency[u]!!) {
                    if (v !in visited) { visited += v; queue += v }
                    val expected = 1 - (color[u] ?: 0)
                    if (color[v] == null) color[v] = expected else if (color[v] == color[u]) bipartite = false
                }
            }
            components += comp.sorted()
        }
        val degrees = vertices.map { it to adjacency[it]!!.size }.sortedByDescending { it.second }
        return GraphSummary(
            vertexCount = vertices.size,
            edgeCount = edges.size,
            isConnected = components.size <= 1,
            components = components,
            bipartite = bipartite,
            degreeSequence = degrees,
        )
    }

    fun shortestPath(verticesInput: List<String>, edges: List<GraphEdge>, start: String, end: String, directed: Boolean = false): ShortestPathResult {
        val vertices = (verticesInput.ifEmpty { edges.flatMap { listOf(it.u, it.v) } }).distinct()
        if (start !in vertices || end !in vertices) throw MathFailure("起点或终点不在顶点集中。")
        edges.forEach { e ->
            if (e.u !in vertices || e.v !in vertices) throw MathFailure("边 (${e.u}, ${e.v}) 引用了不存在的顶点。")
            if (e.weight < 0) throw MathFailure("Dijkstra 算法不支持负权边；请改用 Bellman–Ford。")
        }
        val adjacency = vertices.associateWith { mutableListOf<Pair<String, Double>>() }.toMutableMap()
        edges.forEach { e ->
            adjacency[e.u]!!.add(e.v to e.weight)
            if (!directed && e.u != e.v) adjacency[e.v]!!.add(e.u to e.weight)
        }
        val dist = mutableMapOf<String, Double>().withDefault { Double.POSITIVE_INFINITY }
        val previous = mutableMapOf<String, String>()
        val done = mutableSetOf<String>()
        dist[start] = 0.0
        val queue = PriorityQueue<Pair<Double, String>>(compareBy { it.first })
        queue += 0.0 to start
        while (queue.isNotEmpty()) {
            val (d, u) = queue.poll()
            if (u in done) continue
            done += u
            if (u == end) break
            for ((v, w) in adjacency[u]!!) {
                val nd = d + w
                if (nd < dist.getValue(v) - 1e-12) {
                    dist[v] = nd
                    previous[v] = u
                    queue += nd to v
                }
            }
        }
        val total = dist.getValue(end)
        if (!total.isFinite()) return ShortestPathResult(emptyList(), total)
        val path = mutableListOf<String>()
        var cur: String? = end
        while (cur != null) {
            path += cur
            cur = if (cur == start) null else previous[cur]
        }
        return ShortestPathResult(path.reversed(), total)
    }

    fun minimumSpanningTree(verticesInput: List<String>, edges: List<GraphEdge>): Pair<Double, List<GraphEdge>> {
        val vertices = (verticesInput.ifEmpty { edges.flatMap { listOf(it.u, it.v) } }).distinct()
        if (vertices.isEmpty()) throw MathFailure("图至少需要一个顶点。")
        val parent = vertices.associateWith { it }.toMutableMap()
        fun find(x: String): String {
            var r = x
            while (parent[r] != r) r = parent[r]!!
            var cur = x
            while (parent[cur] != r) { val nxt = parent[cur]!!; parent[cur] = r; cur = nxt }
            return r
        }
        val selected = mutableListOf<GraphEdge>()
        var total = 0.0
        for (e in edges.sortedBy { it.weight }) {
            if (e.u !in parent || e.v !in parent) throw MathFailure("边 (${e.u}, ${e.v}) 引用了不存在的顶点。")
            val ru = find(e.u); val rv = find(e.v)
            if (ru != rv) {
                parent[ru] = rv
                selected += e
                total += e.weight
            }
        }
        return total to selected
    }

    // —— 数列 ——

    fun fibonacci(n: Long): BigInteger = fibonacciPair(n).first

    fun fibonacciSum(n: Long): BigInteger {
        // sum_{k=1}^n F(k) = F(n+2) - 1
        if (n < 0) throw MathFailure("n 必须为非负整数。")
        return fibonacciPair(n + 2).first - BigInteger.ONE
    }
}

// ———————————————————— 数学优化 ————————————————————

data class LpConstraint(val coefficients: DoubleArray, val sense: String, val rhs: Double)

data class LinearProgramResult(
    val status: String,
    val solution: DoubleArray?,
    val value: Double?,
    val verticesChecked: Int,
    val warnings: List<String>,
)

data class NumericOptimizeResult(
    val point: DoubleArray,
    val value: Double,
    val iterations: Int,
    val converged: Boolean,
    val warnings: List<String>,
)

object MathOptimizeEngine {

    fun linearProgram(
        objective: DoubleArray,
        maximize: Boolean,
        constraints: List<LpConstraint>,
        nonNegative: Boolean = true,
    ): LinearProgramResult {
        val n = objective.size
        if (n == 0) throw MathFailure("目标函数系数不能为空。")
        if (n > 4) throw MathFailure("顶点枚举法最多支持 4 个决策变量；更高维线性规划请使用单纯形求解器。")
        if (constraints.size > 12) throw MathFailure("约束数量过多（最多 12 条），请精简约束。")
        constraints.forEach {
            if (it.coefficients.size != n) throw MathFailure("约束系数维度必须与目标函数变量个数一致。")
            if (!it.rhs.isFinite()) throw MathFailure("约束右端项必须为有限数。")
            if (it.sense !in setOf("<=", ">=", "=", "≤", "≥", "==")) throw MathFailure("不支持的约束关系：${it.sense}。")
        }
        val normSense = constraints.map {
            when (it.sense) {
                "≤" -> "<="; "≥" -> ">="; "==" -> "="; else -> it.sense
            }
        }
        // 枚举所有可能的顶点：n 个边界（约束等式 + 非负边界 x_j = 0）的排列组合
        val boundaries = mutableListOf<Pair<DoubleArray, Double>>()
        constraints.forEach { boundaries += it.coefficients.copyOf() to it.rhs }
        if (nonNegative) {
            for (j in 0 until n) {
                val row = DoubleArray(n); row[j] = 1.0
                boundaries += row to 0.0
            }
        }
        val indices = IntArray(n) { it }
        val best = BestHolder()
        var checked = 0
        fun evaluate(point: DoubleArray) {
            for (i in constraints.indices) {
                var lhs = 0.0
                for (j in 0 until n) lhs += constraints[i].coefficients[j] * point[j]
                val rhs = constraints[i].rhs
                val tolerance = 1e-7 * max(1.0, abs(rhs))
                when (normSense[i]) {
                    "<=" -> if (lhs > rhs + tolerance) return
                    ">=" -> if (lhs < rhs - tolerance) return
                    "=" -> if (abs(lhs - rhs) > tolerance) return
                }
            }
            if (nonNegative && point.any { it < -1e-7 }) return
            checked++
            var value = 0.0
            for (j in 0 until n) value += objective[j] * point[j]
            val score = if (maximize) value else -value
            best.offer(score, value, point)
        }
        fun search(depth: Int, start: Int, chosen: IntArray) {
            if (depth == n) {
                val a = Array(n) { i -> boundaries[chosen[i]].first.copyOf() }
                val b = DoubleArray(n) { i -> boundaries[chosen[i]].second }
                try {
                    val res = MathLinearAlgebraEngine.solveLinear(a, b)
                    if (res.status == "unique" && res.solution != null) evaluate(res.solution)
                } catch (_: MathFailure) { /* 奇异边界组合跳过 */ }
                return
            }
            for (i in start..boundaries.size - (n - depth)) {
                chosen[depth] = i
                search(depth + 1, i + 1, chosen)
            }
        }
        if (boundaries.size >= n) search(0, 0, IntArray(n))
        val warnings = mutableListOf<String>()
        warnings += "采用顶点枚举法（精确覆盖有界线性规划的顶点）；若可行域无界且目标无界，请补充约束或使用单纯形法。"
        if (best.point == null) {
            return LinearProgramResult("infeasible", null, null, checked, warnings)
        }
        return LinearProgramResult(
            status = if (best.unboundedSuspected) "optimal-with-caveat" else "optimal",
            solution = best.point, value = best.value, verticesChecked = checked, warnings = warnings,
        )
    }

    private class BestHolder {
        var score = Double.NEGATIVE_INFINITY
        var value: Double? = null
        var point: DoubleArray? = null
        var unboundedSuspected = false
        fun offer(score: Double, realValue: Double, candidate: DoubleArray) {
            if (score > this.score + 1e-10) {
                this.score = score
                this.value = realValue
                this.point = candidate.copyOf()
            }
        }
    }

    fun numericOptimize(
        expression: String,
        variables: List<String>,
        initial: DoubleArray,
        maximize: Boolean = false,
        bounds: List<Pair<Double, Double>>? = null,
        maxIterations: Int = 2000,
        tolerance: Double = 1e-9,
    ): NumericOptimizeResult {
        val vars = variables.ifEmpty { listOf("x") }
        val expr = MathParser.parse(expression)
        val actualVars = expr.variables().toList()
        if (actualVars.any { it !in vars }) throw MathFailure("表达式包含未声明变量：${actualVars.filter { it !in vars }.joinToString()}。")
        if (initial.size != vars.size) throw MathFailure("初始点维度（${initial.size}）必须等于变量个数（${vars.size}）。")
        if (bounds != null) {
            if (bounds.size != vars.size) throw MathFailure("边界数量必须等于变量个数。")
            bounds.forEach { (lo, hi) -> if (hi < lo) throw MathFailure("边界下界不能大于上界。") }
        }
        fun clip(x: DoubleArray): DoubleArray = DoubleArray(x.size) { i ->
            val b = bounds?.get(i); if (b == null) x[i] else x[i].coerceIn(b.first, b.second)
        }
        fun rawEval(x: DoubleArray): Double {
            if (bounds != null) for (i in vars.indices) { if (x[i] < bounds[i].first - 1e-12 || x[i] > bounds[i].second + 1e-12) return Double.POSITIVE_INFINITY }
            val env = vars.indices.associate { vars[it] to x[it] }
            val value = expr.evalSafe(env) ?: return Double.POSITIVE_INFINITY
            if (!value.isFinite()) return Double.POSITIVE_INFINITY
            return if (maximize) -value else value
        }
        val n = vars.size
        var simplex = Array(n + 1) { i -> clip(initial.copyOf().also { p -> if (i > 0) p[i - 1] += 0.15 * max(1.0, abs(p[i - 1])) }) }
        var values = DoubleArray(n + 1) { rawEval(simplex[it]) }
        // 若某方向越界导致无穷，退化为向内扰动
        val alpha = 1.0; val gamma = 2.0; val rho = 0.5; val sigma = 0.5
        var iterations = 0
        var converged = false
        while (iterations < maxIterations) {
            iterations++
            val order = (0..n).sortedBy { values[it] }
            simplex = Array(n + 1) { simplex[order[it]] }
            values = DoubleArray(n + 1) { values[order[it]] }
            val spread = (0..n).maxOf { kotlin.math.abs(values[it] - values[0]) }
            val xSpread = (0..n).maxOf { i -> (0 until n).maxOf { j -> kotlin.math.abs(simplex[i][j] - simplex[0][j]) } }
            if (spread < tolerance && xSpread < sqrt(tolerance)) { converged = true; break }
            val centroid = DoubleArray(n) { j -> (0 until n).sumOf { i -> simplex[i][j] } / n }
            val worst = simplex[n]
            val reflectedRaw = DoubleArray(n) { j -> centroid[j] + alpha * (centroid[j] - worst[j]) }
            val reflected = clip(reflectedRaw)
            val reflectedValue = rawEval(reflected)
            when {
                reflectedValue < values[0] -> {
                    val expanded = clip(DoubleArray(n) { j -> centroid[j] + gamma * (reflected[j] - centroid[j]) })
                    val expandedValue = rawEval(expanded)
                    if (expandedValue < reflectedValue) { simplex[n] = expanded; values[n] = expandedValue }
                    else { simplex[n] = reflected; values[n] = reflectedValue }
                }
                reflectedValue < values[n - 1] -> { simplex[n] = reflected; values[n] = reflectedValue }
                else -> {
                    val contractedRaw = if (reflectedValue < values[n]) {
                        DoubleArray(n) { j -> centroid[j] + rho * (reflected[j] - centroid[j]) }
                    } else {
                        DoubleArray(n) { j -> centroid[j] + rho * (worst[j] - centroid[j]) }
                    }
                    val contracted = clip(contractedRaw)
                    val contractedValue = rawEval(contracted)
                    if (contractedValue < min(values[n], reflectedValue)) {
                        simplex[n] = contracted; values[n] = contractedValue
                    } else {
                        for (i in 1..n) {
                            simplex[i] = clip(DoubleArray(n) { j -> simplex[0][j] + sigma * (simplex[i][j] - simplex[0][j]) })
                            values[i] = rawEval(simplex[i])
                        }
                    }
                }
            }
        }
        val bestIndex = values.indices.minByOrNull { values[it] } ?: 0
        val bestPoint = simplex[bestIndex]
        val realValue = if (maximize) -values[bestIndex] else values[bestIndex]
        if (!realValue.isFinite()) throw MathFailure("目标函数在初始点附近无有限取值，无法优化。")
        return NumericOptimizeResult(
            point = bestPoint, value = realValue, iterations = iterations, converged = converged,
            warnings = listOf("Nelder–Mead 是局部无导数优化方法，结果为局部最优候选；多峰问题请尝试多个初始点。"),
        )
    }
}