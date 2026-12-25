package com.wizard.wmb.core.math

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.acosh
import kotlin.math.asin
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.atanh
import kotlin.math.ceil
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.round
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/** 数学工具统一抛出的可读错误；调用层捕获后转成 isError=true 的工具结果。 */
class MathFailure(message: String) : Exception(message)

/** 解析后的数学表达式 AST。 */
sealed class Expr {
    data class Num(val value: Double) : Expr()
    data class Var(val name: String) : Expr()
    data class Neg(val value: Expr) : Expr()
    data class Add(val terms: List<Expr>) : Expr()
    data class Mul(val factors: List<Expr>) : Expr()
    data class Pow(val base: Expr, val exponent: Expr) : Expr()
    data class Call(val name: String, val args: List<Expr>) : Expr()
}

data class MathRelation(val lhs: Expr, val rhs: Expr, val op: String)

data class SimpleFraction(val numerator: Long, val denominator: Long) {
    fun toDouble(): Double = numerator.toDouble() / denominator.toDouble()
    fun text(): String = if (denominator == 1L) numerator.toString() else "$numerator/$denominator"
    fun latex(): String = if (denominator == 1L) numerator.toString() else "\\frac{$numerator}{$denominator}"
}

object MathText {
    private val greekToName = mapOf(
        'π' to "pi", 'θ' to "theta", 'α' to "alpha", 'β' to "beta", 'γ' to "gamma",
        'δ' to "delta", 'ε' to "epsilon", 'ζ' to "zeta", 'η' to "eta", 'ι' to "iota",
        'κ' to "kappa", 'λ' to "lambda", 'μ' to "mu", 'ν' to "nu", 'ξ' to "xi",
        'ρ' to "rho", 'σ' to "sigma", 'τ' to "tau", 'υ' to "upsilon", 'χ' to "chi",
        'ψ' to "psi", 'ω' to "omega", 'φ' to "phi", 'Γ' to "Gamma", 'Δ' to "Delta",
        'Θ' to "Theta", 'Λ' to "Lambda", 'Ξ' to "Xi", 'Π' to "Pi", 'Σ' to "Sigma",
        'Φ' to "Phi", 'Ψ' to "Psi", 'Ω' to "Omega",
    )

    private val latexSymbols = mapOf(
        "theta" to "\\theta", "alpha" to "\\alpha", "beta" to "\\beta", "gamma" to "\\gamma",
        "delta" to "\\delta", "epsilon" to "\\epsilon", "lambda" to "\\lambda", "mu" to "\\mu",
        "sigma" to "\\sigma", "phi" to "\\phi", "omega" to "\\omega", "rho" to "\\rho",
        "pi" to "\\pi", "tau" to "\\tau", "Delta" to "\\Delta", "Sigma" to "\\Sigma",
        "Omega" to "\\Omega", "Theta" to "\\Theta", "Gamma" to "\\Gamma", "Lambda" to "\\Lambda",
    )

    /** 将模型/用户常见的 LaTeX 与 Unicode 数学写法归一成解析器可读的纯表达式。 */
    fun normalize(raw: String): String {
        var s = raw.trim()
            .replace("\\left", "")
            .replace("\\right", "")
            .replace("\\,", " ")
            .replace("\\;", " ")
            .replace("\\!", "")
            .replace("\\quad", " ")
            .replace("\\qquad", " ")
            .replace("$", "")
            .replace("\u00A0", " ")
        s = s.replace("\\dfrac", "\\frac").replace("\\tfrac", "\\frac")
        s = s.replace("\\operatorname{", "\\operatorname(")
        s = s.replace(Regex("\\\\operatorname\\{([^}]*)\\}"), "$1")
        // 迭代处理 \frac{}{} 与 \sqrt{}
        repeat(12) {
            val next = s.replace(Regex("\\\\frac\\s*\\{([^{}]*)\\}\\s*\\{([^{}]*)\\}"), "(($1)/($2))")
            if (next == s) return@repeat
            s = next
        }
        repeat(12) {
            val next = s.replace(Regex("\\\\sqrt\\s*\\{([^{}]*)\\}"), "sqrt($1)")
            if (next == s) return@repeat
            s = next
        }
        val replacements = listOf(
            "\\cdot" to "*", "\\times" to "*", "\\div" to "/", "\\pi" to "pi",
            "\\theta" to "theta", "\\alpha" to "alpha", "\\beta" to "beta", "\\gamma" to "gamma",
            "\\delta" to "delta", "\\lambda" to "lambda", "\\mu" to "mu", "\\sigma" to "sigma",
            "\\phi" to "phi", "\\omega" to "omega", "\\rho" to "rho", "\\tau" to "tau",
            "\\Delta" to "Delta", "\\Sigma" to "Sigma", "\\Omega" to "Omega",
            "\\sin" to "sin", "\\cos" to "cos", "\\tan" to "tan", "\\cot" to "cot",
            "\\sec" to "sec", "\\csc" to "csc", "\\arcsin" to "asin", "\\arccos" to "acos",
            "\\arctan" to "atan", "\\sinh" to "sinh", "\\cosh" to "cosh", "\\tanh" to "tanh",
            "\\ln" to "ln", "\\log" to "log", "\\lg" to "lg", "\\exp" to "exp",
            "\\le" to "<=", "\\leq" to "<=", "\\ge" to ">=", "\\geq" to ">=",
            "\\neq" to "!=", "\\ne" to "!=", "\\approx" to "=", "\\to" to "->",
            "\\infty" to "infinity", "\\infty" to "inf",
            "\\" to "",
        )
        replacements.forEach { (from, to) -> s = s.replace(from, to) }
        s = s.replace(Regex("\\^\\s*\\{([^{}]*)\\}"), "^($1)")
        s = s.replace(Regex("_\\s*\\{([^{}]*)\\}"), "_$1")
        s = s.replace("{", "(").replace("}", ")")
        s = s.replace("×", "*").replace("·", "*").replace("∙", "*").replace("÷", "/")
            .replace("−", "-").replace("–", "-").replace("—", "-")
            .replace("²", "^2").replace("³", "^3").replace("√", "sqrt")
        val out = StringBuilder()
        for (ch in s) {
            out.append(greekToName[ch] ?: ch)
        }
        return out.toString()
            .replace(Regex("\\s+"), " ")
            .replace("infinity", "infinity")
            .trim()
    }

    /**
     * 在顶层找关系运算符（=, <, >, <=, >=, !=），返回左右表达式与规范运算符。
     * 括号内不会误切；多个关系符（如连不等式）会显式报错。
     */
    fun relation(raw: String): MathRelation {
        val s = normalize(raw)
        var depth = 0
        var found = -1
        var op = ""
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when (c) {
                '(', '[' -> depth++
                ')', ']' -> depth--
            }
            if (depth == 0) {
                val two = if (i + 1 < s.length) s.substring(i, i + 2) else ""
                val candidate = when {
                    two == "<=" || two == ">=" || two == "!=" || two == "==" -> two
                    c == '=' || c == '<' || c == '>' -> c.toString()
                    else -> ""
                }
                if (candidate.isNotEmpty()) {
                    if (found >= 0) throw MathFailure("一次只能处理一个关系或等号，连不等式请拆成多个不等式。")
                    found = i
                    op = if (candidate == "==") "=" else candidate
                    i += candidate.length
                    continue
                }
            }
            i++
        }
        if (found < 0) throw MathFailure("缺少关系运算符：解方程/不等式需要形如 x^2-1=0 或 x>2 的表达式。")
        val left = s.substring(0, found).trim()
        val right = s.substring(found + op.length).trim()
        if (left.isEmpty() || right.isEmpty()) throw MathFailure("关系运算符两侧都必须有表达式。")
        return MathRelation(MathParser.parse(left), MathParser.parse(right), op)
    }

    fun latexSymbol(name: String): String {
        latexSymbols[name]?.let { return it }
        if (name.contains("_")) {
            val parts = name.split("_", limit = 2)
            return parts[0] + "_{" + parts[1] + "}"
        }
        return name
    }

    fun fraction(value: Double, maxDenominator: Long = 1000L): SimpleFraction? {
        if (!value.isFinite()) return null
        val sign = if (value < 0) -1L else 1L
        val x = abs(value)
        var h1 = 1L
        var h2 = 0L
        var k1 = 0L
        var k2 = 1L
        var b = x
        val maxSteps = 32
        repeat(maxSteps) {
            val a = floor(b).toLong()
            val h = a * h1 + h2
            val k = a * k1 + k2
            val nextB = b - a
            if (abs(nextB) < 1e-12) {
                if (k in 1..maxDenominator) {
                    return SimpleFraction(sign * h, k)
                }
                return null
            }
            b = 1.0 / nextB
            h2 = h1
            h1 = h
            k2 = k1
            k1 = k
            if (k1 > maxDenominator) {
                return if (k2 in 1..maxDenominator && abs(x - h2.toDouble() / k2) < 1e-9) {
                    SimpleFraction(sign * h2, k2)
                } else {
                    null
                }
            }
            if (abs(x - h1.toDouble() / k1) < 1e-10) {
                return SimpleFraction(sign * h1, k1)
            }
        }
        return null
    }

    /** 数值展示：整数不带小数点，有限小数最多 8 位有效数字，简单分数保留为分数。 */
    fun number(value: Double, preferFraction: Boolean = false): String {
        if (value.isNaN()) return "无定义"
        if (value.isInfinite()) return if (value > 0) "∞" else "-∞"
        if (abs(value) < 1e-12) return "0"
        if (preferFraction) {
            fraction(value, 500)?.let { if (abs(it.toDouble() - value) < 1e-9) return it.text() }
        }
        val near = round(value)
        if (abs(value - near) < 1e-10 && abs(near) < 1e15) return near.toLong().toString()
        val bd = BigDecimal(value).round(MathContext(8)).stripTrailingZeros()
        var text = bd.toPlainString()
        if (text.length > 18) {
            text = String.format("%.6g", value)
        }
        return text
    }

    fun numberLatex(value: Double, preferFraction: Boolean = false): String {
        if (value.isNaN()) return "\\text{无定义}"
        if (value.isInfinite()) return if (value > 0) "\\infty" else "-\\infty"
        if (preferFraction) {
            fraction(value, 500)?.let { if (abs(it.toDouble() - value) < 1e-9) return it.latex() }
        }
        val near = round(value)
        if (abs(value - near) < 1e-10 && abs(near) < 1e15) return near.toLong().toString()
        return number(value)
    }
}

private enum class TokType { Number, Ident, Op, LParen, RParen, Comma, End }

private data class Token(val type: TokType, val text: String, val number: Double = 0.0)

object MathParser {
    val FUNCTIONS: Set<String> = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "asin", "acos", "atan", "atan2",
        "sinh", "cosh", "tanh", "asinh", "acosh", "atanh", "ln", "log", "lg", "log10", "log2",
        "exp", "sqrt", "cbrt", "abs", "sign", "floor", "ceil", "round", "min", "max",
        "pow", "mod", "hypot", "gcd", "lcm", "factorial", "percent", "root",
    )
    val CONSTANTS: Map<String, Double> = mapOf(
        "pi" to Math.PI,
        "e" to Math.E,
        "tau" to Math.PI * 2.0,
        "phi" to (1.0 + sqrt(5.0)) / 2.0,
        "infinity" to Double.POSITIVE_INFINITY,
    )

    fun parse(raw: String): Expr {
        val normalized = MathText.normalize(raw)
        if (normalized.isBlank()) throw MathFailure("表达式为空。")
        val parser = Parser(tokenize(normalized))
        val expr = parser.parseExpression()
        parser.expectEnd()
        return expr
    }

    fun parseEquation(raw: String): MathRelation = MathText.relation(raw)

    private fun tokenize(text: String): List<Token> {
        val out = mutableListOf<Token>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() || (c == '.' && i + 1 < text.length && text[i + 1].isDigit()) -> {
                    val start = i
                    while (i < text.length && text[i].isDigit()) i++
                    if (i < text.length && text[i] == '.') {
                        i++
                        while (i < text.length && text[i].isDigit()) i++
                    }
                    if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
                        var j = i + 1
                        if (j < text.length && (text[j] == '+' || text[j] == '-')) j++
                        if (j < text.length && text[j].isDigit()) {
                            i = j
                            while (i < text.length && text[i].isDigit()) i++
                        }
                    }
                    val literal = text.substring(start, i)
                    val number = literal.toDoubleOrNull() ?: throw MathFailure("无法解析数字：$literal")
                    out += Token(TokType.Number, literal, number)
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                    val word = text.substring(start, i)
                    out += Token(TokType.Ident, word)
                }
                c == '(' || c == '[' -> { out += Token(TokType.LParen, "("); i++ }
                c == ')' || c == ']' -> { out += Token(TokType.RParen, ")"); i++ }
                c == ',' -> { out += Token(TokType.Comma, ","); i++ }
                c == '*' && i + 1 < text.length && text[i + 1] == '*' -> {
                    out += Token(TokType.Op, "^"); i += 2
                }
                c in "+-*/^!%" -> { out += Token(TokType.Op, c.toString()); i++ }
                c == '<' || c == '>' || c == '=' -> throw MathFailure("表达式内部不支持关系比较；解方程/不等式请使用 math_solve，绘图分段函数请拆分曲线或使用条件表达式。")
                else -> throw MathFailure("表达式包含不支持的字符：$c")
            }
        }
        out += Token(TokType.End, "")
        return out
    }

    private class Parser(private val tokens: List<Token>) {
        private var index = 0
        private fun peek(): Token = tokens[index]
        private fun advance(): Token = tokens[index++]
        private fun matchOp(op: String): Boolean {
            if (peek().type == TokType.Op && peek().text == op) { index++; return true }
            return false
        }
        private fun startsPrimary(t: Token): Boolean =
            t.type == TokType.Number || t.type == TokType.Ident || t.type == TokType.LParen

        fun parseExpression(): Expr {
            var left = parseTerm()
            val terms = mutableListOf(left)
            while (true) {
                val t = peek()
                if (t.type == TokType.Op && (t.text == "+" || t.text == "-")) {
                    advance()
                    val right = parseTerm()
                    terms += if (t.text == "-") Expr.Neg(right) else right
                } else break
            }
            return if (terms.size == 1) terms[0] else Expr.Add(terms)
        }

        private fun parseTerm(): Expr {
            var left = parseUnary()
            val factors = mutableListOf(left)
            while (true) {
                val t = peek()
                when {
                    t.type == TokType.Op && t.text == "*" -> {
                        advance()
                        factors += parseUnary()
                    }
                    t.type == TokType.Op && t.text == "/" -> {
                        advance()
                        val denominator = parseUnary()
                        factors += Expr.Pow(denominator, Expr.Num(-1.0))
                    }
                    startsPrimary(t) -> {
                        // 隐式乘法：2x、3sin(x)、(x+1)(x-1)
                        factors += parseUnary()
                    }
                    else -> return if (factors.size == 1) left else Expr.Mul(factors)
                }
            }
        }

        private fun parseUnary(): Expr {
            val t = peek()
            if (t.type == TokType.Op && (t.text == "+" || t.text == "-")) {
                advance()
                val operand = parseUnary()
                return if (t.text == "-") Expr.Neg(operand) else operand
            }
            return parsePower()
        }

        private fun parsePower(): Expr {
            val base = parsePostfix()
            if (matchOp("^")) {
                val exponent = parseUnary()
                return Expr.Pow(base, exponent)
            }
            return base
        }

        private fun parsePostfix(): Expr {
            var expr = parsePrimary()
            while (true) {
                if (matchOp("!")) {
                    expr = Expr.Call("factorial", listOf(expr))
                } else if (matchOp("%")) {
                    expr = Expr.Call("percent", listOf(expr))
                } else break
            }
            return expr
        }

        private fun parsePrimary(): Expr {
            val t = advance()
            return when (t.type) {
                TokType.Number -> Expr.Num(t.number)
                TokType.Ident -> {
                    if (peek().type == TokType.LParen) {
                        if (t.text !in FUNCTIONS) {
                            throw MathFailure("不支持的函数「${t.text}」。可用函数：${FUNCTIONS.sorted().joinToString("、")}")
                        }
                        advance()
                        val args = mutableListOf<Expr>()
                        if (peek().type == TokType.RParen) {
                            advance()
                        } else {
                            while (true) {
                                args += parseExpression()
                                if (peek().type == TokType.Comma) { advance(); continue }
                                if (peek().type == TokType.RParen) { advance(); break }
                                throw MathFailure("函数 ${t.text} 的括号不匹配。")
                            }
                        }
                        Expr.Call(t.text, args)
                    } else {
                        Expr.Var(t.text)
                    }
                }
                TokType.LParen -> {
                    val inner = parseExpression()
                    if (peek().type != TokType.RParen) throw MathFailure("括号不匹配。")
                    advance()
                    inner
                }
                else -> throw MathFailure("表达式在「${t.text}」附近无法解析。")
            }
        }

        fun expectEnd() {
            if (peek().type != TokType.End) throw MathFailure("表达式末尾有多余内容：${peek().text}")
        }
    }
}

fun Expr.variables(): Set<String> = when (this) {
    is Expr.Num -> emptySet()
    is Expr.Var -> setOf(name)
    is Expr.Neg -> value.variables()
    is Expr.Add -> terms.flatMap { it.variables() }.toSet()
    is Expr.Mul -> factors.flatMap { it.variables() }.toSet()
    is Expr.Pow -> base.variables() + exponent.variables()
    is Expr.Call -> args.flatMap { it.variables() }.toSet()
}

fun Expr.eval(env: Map<String, Double> = emptyMap()): Double = when (this) {
    is Expr.Num -> value
    is Expr.Var -> env[name] ?: MathParser.CONSTANTS[name] ?: throw MathFailure("未知变量或常量：$name")
    is Expr.Neg -> -value.eval(env)
    is Expr.Add -> terms.sumOf { it.eval(env) }
    is Expr.Mul -> factors.fold(1.0) { acc, f -> acc * f.eval(env) }
    is Expr.Pow -> {
        val b = base.eval(env)
        val p = exponent.eval(env)
        if (b == 0.0 && p < 0.0) throw MathFailure("0 的负数次幂无定义。")
        if (b < 0.0 && abs(p - round(p)) > 1e-10) throw MathFailure("负数不能取非整数次幂（实数范围内无定义）。")
        Math.pow(b, p)
    }
    is Expr.Call -> MathFunctions.call(name, args.map { it.eval(env) })
}

fun Expr.evalSafe(env: Map<String, Double> = emptyMap()): Double? = try {
    eval(env).takeIf { it.isFinite() }
} catch (_: Throwable) {
    null
}

fun Expr.evalAt(x: Double, varName: String = "x"): Double = eval(mapOf(varName to x))

object MathFunctions {
    fun call(name: String, args: List<Double>): Double {
        fun need(count: Int) {
            if (args.size != count) throw MathFailure("函数 $name 需要 $count 个参数，实际收到 ${args.size} 个。")
        }
        return when (name) {
            "sin" -> { need(1); sin(args[0]) }
            "cos" -> { need(1); kotlin.math.cos(args[0]) }
            "tan" -> { need(1); tan(args[0]) }
            "cot" -> { need(1); 1.0 / tan(args[0]) }
            "sec" -> { need(1); 1.0 / kotlin.math.cos(args[0]) }
            "csc" -> { need(1); 1.0 / sin(args[0]) }
            "asin" -> { need(1); asin(args[0]) }
            "acos" -> { need(1); acos(args[0]) }
            "atan" -> { need(1); atan(args[0]) }
            "atan2" -> { need(2); atan2(args[0], args[1]) }
            "sinh" -> { need(1); sinh(args[0]) }
            "cosh" -> { need(1); cosh(args[0]) }
            "tanh" -> { need(1); tanh(args[0]) }
            "asinh" -> { need(1); asinh(args[0]) }
            "acosh" -> { need(1); acosh(args[0]) }
            "atanh" -> { need(1); atanh(args[0]) }
            "ln", "log" -> {
                when (args.size) {
                    1 -> ln(args[0])
                    2 -> ln(args[0]) / ln(args[1])
                    else -> throw MathFailure("函数 $name 需要 1 或 2 个参数。")
                }
            }
            "lg", "log10" -> { need(1); log10(args[0]) }
            "log2" -> { need(1); log2(args[0]) }
            "exp" -> { need(1); exp(args[0]) }
            "sqrt" -> { need(1); if (args[0] < 0) throw MathFailure("负数不能开平方（实数范围内）。"); sqrt(args[0]) }
            "cbrt" -> { need(1); Math.cbrt(args[0]) }
            "root" -> {
                need(2)
                if (args[1] == 0.0) throw MathFailure("根指数不能为 0。")
                if (args[0] < 0 && abs(args[1] - round(args[1])) > 1e-10) throw MathFailure("负数不能开偶次方根。")
                if (args[0] < 0) -Math.pow(-args[0], 1.0 / args[1]) else Math.pow(args[0], 1.0 / args[1])
            }
            "abs" -> { need(1); abs(args[0]) }
            "sign" -> { need(1); sign(args[0]) }
            "floor" -> { need(1); floor(args[0]) }
            "ceil" -> { need(1); ceil(args[0]) }
            "round" -> { need(1); Math.round(args[0]).toDouble() }
            "min" -> { if (args.isEmpty()) throw MathFailure("min 至少需要 1 个参数。"); args.min() }
            "max" -> { if (args.isEmpty()) throw MathFailure("max 至少需要 1 个参数。"); args.max() }
            "pow" -> { need(2); Math.pow(args[0], args[1]) }
            "mod" -> {
                need(2)
                if (args[1] == 0.0) throw MathFailure("取模的除数不能为 0。")
                ((args[0] % args[1]) + args[1]) % args[1]
            }
            "hypot" -> { need(2); hypot(args[0], args[1]) }
            "gcd" -> {
                if (args.size != 2) throw MathFailure("gcd 需要 2 个整数参数。")
                gcdLong(args[0].toLong(), args[1].toLong()).toDouble()
            }
            "lcm" -> {
                if (args.size != 2) throw MathFailure("lcm 需要 2 个整数参数。")
                val a = abs(args[0].toLong()); val b = abs(args[1].toLong())
                if (a == 0L || b == 0L) 0.0 else (a / gcdLong(a, b) * b).toDouble()
            }
            "factorial" -> {
                need(1)
                val n = args[0]
                if (n < 0 || abs(n - round(n)) > 1e-9 || n > 170) throw MathFailure("阶乘只支持 0 到 170 的整数。")
                var acc = 1.0
                for (i in 2..n.toInt()) acc *= i
                acc
            }
            "percent" -> { need(1); args[0] / 100.0 }
            else -> throw MathFailure("不支持的函数：$name")
        }
    }
}

fun gcdLong(a: Long, b: Long): Long {
    var x = abs(a); var y = abs(b)
    while (y != 0L) { val t = x % y; x = y; y = t }
    return x
}

// ———————————————————— 符号化简 ————————————————————

private const val EPS = 1e-12

fun Expr.simplify(): Expr = when (this) {
    is Expr.Num -> if (abs(value) < EPS) Expr.Num(0.0) else this
    is Expr.Var -> this
    is Expr.Neg -> {
        val v = value.simplify()
        when (v) {
            is Expr.Num -> Expr.Num(-v.value)
            is Expr.Neg -> v.value
            else -> Expr.Neg(v)
        }
    }
    is Expr.Add -> simplifyAdd(terms.map { it.simplify() })
    is Expr.Mul -> simplifyMul(factors.map { it.simplify() })
    is Expr.Pow -> simplifyPow(base.simplify(), exponent.simplify())
    is Expr.Call -> simplifyCall(name, args.map { it.simplify() })
}

private fun simplifyAdd(rawTerms: List<Expr>): Expr {
    val flat = mutableListOf<Expr>()
    rawTerms.forEach { term ->
        if (term is Expr.Add) flat += term.terms else flat += term
    }
    val coefficients = LinkedHashMap<Expr, Double>()
    var numeric = 0.0
    flat.forEach { term ->
        val (coeff, rest) = splitCoefficient(term)
        if (rest is Expr.Num && abs(rest.value - 1.0) < EPS) {
            numeric += coeff
        } else {
            coefficients[rest] = (coefficients[rest] ?: 0.0) + coeff
        }
    }
    val symbolic = coefficients.entries
        .filter { abs(it.value) > EPS }
        .sortedBy { it.key.toPlain() }
        .mapNotNull { (rest, coeff) ->
            when {
                abs(coeff - 1.0) < EPS -> rest
                abs(coeff + 1.0) < EPS -> Expr.Neg(rest)
                rest is Expr.Mul -> Expr.Mul(listOf(Expr.Num(coeff)) + rest.factors).simplifyMulOnly()
                else -> Expr.Mul(listOf(Expr.Num(coeff), rest)).simplifyMulOnly()
            }
        }
    val all = if (abs(numeric) > EPS) symbolic + Expr.Num(numeric) else symbolic
    return when (all.size) {
        0 -> Expr.Num(0.0)
        1 -> all[0]
        else -> Expr.Add(all)
    }
}

private fun Expr.simplifyMulOnly(): Expr = simplifyMul(
    when (this) {
        is Expr.Mul -> factors
        else -> listOf(this)
    },
)

private fun splitCoefficient(expr: Expr): Pair<Double, Expr> = when (expr) {
    is Expr.Num -> expr.value to Expr.Num(1.0)
    is Expr.Neg -> {
        val (c, rest) = splitCoefficient(expr.value)
        -c to rest
    }
    is Expr.Mul -> {
        var coeff = 1.0
        val rest = mutableListOf<Expr>()
        expr.factors.forEach { factor ->
            if (factor is Expr.Num) coeff *= factor.value else rest += factor
        }
        val restExpr = when (rest.size) {
            0 -> Expr.Num(1.0)
            1 -> rest[0]
            else -> Expr.Mul(rest).simplifyMulOnly()
        }
        coeff to restExpr
    }
    else -> 1.0 to expr
}

private fun simplifyMul(rawFactors: List<Expr>): Expr {
    val flat = mutableListOf<Expr>()
    rawFactors.forEach { f -> if (f is Expr.Mul) flat += f.factors else flat += f }
    var numeric = 1.0
    val expByBase = LinkedHashMap<Expr, Double>()
    val other = mutableListOf<Expr>()
    flat.forEach { factor ->
        when (factor) {
            is Expr.Num -> numeric *= factor.value
            is Expr.Neg -> {
                numeric *= -1.0
                val inner = factor.value
                when (inner) {
                    is Expr.Num -> numeric *= inner.value
                    is Expr.Pow -> addExponent(expByBase, inner.base, numericExponent(inner.exponent) ?: 1.0)
                    else -> addExponent(expByBase, inner, 1.0)
                }
            }
            is Expr.Pow -> {
                val exp = numericExponent(factor.exponent)
                if (exp != null) addExponent(expByBase, factor.base, exp) else other += factor
            }
            else -> addExponent(expByBase, factor, 1.0)
        }
    }
    if (abs(numeric) < EPS) return Expr.Num(0.0)
    val factors = mutableListOf<Expr>()
    if (abs(numeric - 1.0) > EPS) factors += Expr.Num(numeric)
    val symbolic = mutableListOf<Expr>()
    expByBase.forEach { (base, exp) ->
        if (abs(exp) > EPS) {
            symbolic += if (abs(exp - 1.0) < EPS) base else Expr.Pow(base, Expr.Num(exp))
        }
    }
    symbolic += other
    symbolic.sortBy { it.toPlain() }
    factors += symbolic
    return when (factors.size) {
        0 -> Expr.Num(1.0)
        1 -> factors[0]
        else -> Expr.Mul(factors)
    }
}

private fun addExponent(map: MutableMap<Expr, Double>, base: Expr, exp: Double) {
    map[base] = (map[base] ?: 0.0) + exp
}

private fun numericExponent(expr: Expr): Double? = when (expr) {
    is Expr.Num -> expr.value
    is Expr.Neg -> numericExponent(expr.value)?.let { -it }
    else -> null
}

private fun simplifyPow(base: Expr, exponent: Expr): Expr {
    if (exponent is Expr.Num) {
        val e = exponent.value
        if (abs(e) < EPS) return Expr.Num(1.0)
        if (abs(e - 1.0) < EPS) return base
        if (base is Expr.Num) {
            if (base.value == 0.0 && e > 0) return Expr.Num(0.0)
            if (base.value == 1.0) return Expr.Num(1.0)
            val v = runCatching { Math.pow(base.value, e) }.getOrNull()
            if (v != null && v.isFinite() && abs(e - round(e)) < EPS && abs(e) <= 20 && abs(v) < 1e12) {
                return Expr.Num(v)
            }
            if (v != null && v.isFinite() && abs(v) < 1e9) {
                val frac = MathText.fraction(v, 100)
                if (frac != null && abs(frac.toDouble() - v) < 1e-10) return Expr.Num(v)
            }
        }
        if (base is Expr.Pow && base.exponent is Expr.Num) {
            return simplifyPow(base.base, Expr.Num(base.exponent.value * e))
        }
        return Expr.Pow(base, exponent)
    }
    if (base is Expr.Num && base.value == 1.0) return Expr.Num(1.0)
    if (exponent is Expr.Neg) return Expr.Pow(base, exponent.value)
    return Expr.Pow(base, exponent)
}

private fun simplifyCall(name: String, args: List<Expr>): Expr {
    if (args.all { it is Expr.Num }) {
        val values = args.map { (it as Expr.Num).value }
        when (name) {
            "abs", "sign", "floor", "ceil", "round", "percent" -> {
                val v = runCatching { MathFunctions.call(name, values) }.getOrNull()
                if (v != null && v.isFinite()) return Expr.Num(v)
            }
            "sqrt" -> if (values.size == 1 && values[0] >= 0) {
                val r = sqrt(values[0])
                if (abs(r - round(r)) < 1e-10) return Expr.Num(round(r))
            }
            "ln", "log", "lg", "log10", "log2" -> if (values.size == 1 && abs(values[0] - 1.0) < EPS) return Expr.Num(0.0)
            "exp" -> if (values.size == 1 && abs(values[0]) < EPS) return Expr.Num(1.0)
            "sin", "tan", "sinh", "tanh", "asin", "atan" -> if (values.size == 1 && abs(values[0]) < EPS) return Expr.Num(0.0)
            "cos", "cosh" -> if (values.size == 1 && abs(values[0]) < EPS) return Expr.Num(1.0)
            "min", "max" -> if (values.isNotEmpty()) return Expr.Num(if (name == "min") values.min() else values.max())
        }
    }
    return Expr.Call(name, args)
}

// ———————————————————— 输出格式 ————————————————————

private fun precedence(expr: Expr): Int = when (expr) {
    is Expr.Add -> 1
    is Expr.Mul -> 2
    is Expr.Neg -> 3
    is Expr.Pow -> 4
    is Expr.Call -> 5
    is Expr.Var, is Expr.Num -> 6
}

fun Expr.toPlain(parentPrec: Int = 0): String {
    val text = when (this) {
        is Expr.Num -> MathText.number(value)
        is Expr.Var -> name
        is Expr.Neg -> "-" + value.toPlain(3)
        is Expr.Add -> terms.mapIndexed { index, term ->
            if (index == 0) term.toPlain(1) else renderSigned(term, 1)
        }.joinToString(" ")
        is Expr.Mul -> {
            val parts = factors.mapIndexed { index, factor ->
                val rendered = factor.toPlain(2)
                if (index > 0 && factor is Expr.Num && factor.value < 0 && abs(factor.value + 1.0) > EPS) "($rendered)" else rendered
            }
            parts.joinToString("*")
        }
        is Expr.Pow -> {
            val b = if (precedence(base) < 4) "(${base.toPlain()})" else base.toPlain(4)
            val e = if (precedence(exponent) <= 4) "(${exponent.toPlain()})" else exponent.toPlain(5)
            "$b^$e"
        }
        is Expr.Call -> "$name(${args.joinToString(", ") { it.toPlain() }})"
    }
    return if (precedence(this) < parentPrec) "($text)" else text
}

private fun renderSigned(term: Expr, parentPrec: Int): String {
    return when (term) {
        is Expr.Neg -> "- " + term.value.toPlain(1)
        is Expr.Mul -> {
            val firstNum = term.factors.firstOrNull() as? Expr.Num
            if (firstNum != null && firstNum.value < 0) {
                val rest = if (term.factors.size == 2) term.factors[1].toPlain(2) else Expr.Mul(term.factors.drop(1)).toPlain(2)
                "- " + rest
            } else "+ " + term.toPlain(1)
        }
        else -> "+ " + term.toPlain(1)
    }
}

fun Expr.toLatex(parentPrec: Int = 0): String {
    val text = when (this) {
        is Expr.Num -> MathText.numberLatex(value)
        is Expr.Var -> MathText.latexSymbol(name)
        is Expr.Neg -> "-" + value.toLatex(3)
        is Expr.Add -> terms.mapIndexed { index, term ->
            if (index == 0) term.toLatex(1) else renderLatexSigned(term)
        }.joinToString(" ")
        is Expr.Mul -> latexMul(factors)
        is Expr.Pow -> {
            when {
                exponent == Expr.Num(-1.0) -> "\\frac{1}{${base.latexParen(1)}}"
                exponent == Expr.Num(0.5) -> "\\sqrt{${base.toLatex()}}"
                else -> {
                    val b = if (precedence(base) < 4) "\\left(${base.toLatex()}\\right)" else base.toLatex(4)
                    "$b^{${exponent.toLatex()}}"
                }
            }
        }
        is Expr.Call -> {
            val nameLatex = when (name) {
                "asin" -> "\\arcsin"
                "acos" -> "\\arccos"
                "atan" -> "\\arctan"
                "ln", "log" -> "\\ln"
                "lg", "log10" -> "\\log_{10}"
                "log2" -> "\\log_{2}"
                "sin", "cos", "tan", "cot", "sec", "csc", "sinh", "cosh", "tanh" -> "\\$name"
                else -> "\\operatorname{${name}}"
            }
            "$nameLatex\\left(${args.joinToString(", ") { it.toLatex() }}\\right)"
        }
    }
    return if (precedence(this) < parentPrec) "\\left($text\\right)" else text
}

private fun Expr.latexParen(parentPrec: Int): String =
    if (precedence(this) < parentPrec) "\\left(${toLatex()}\\right)" else toLatex()

private fun renderLatexSigned(term: Expr): String = when (term) {
    is Expr.Neg -> "- ${term.value.toLatex(1)}"
    is Expr.Mul -> {
        val first = term.factors.firstOrNull() as? Expr.Num
        if (first != null && first.value < 0) {
            val rest = if (term.factors.size == 2) term.factors[1].toLatex(2) else Expr.Mul(term.factors.drop(1)).toLatex(2)
            "- " + rest
        } else "+ ${term.toLatex(1)}"
    }
    else -> "+ ${term.toLatex(1)}"
}

private fun latexMul(factors: List<Expr>): String {
    if (factors.isEmpty()) return "1"
    val inverseIndex = factors.indexOfFirst { it is Expr.Pow && it.exponent == Expr.Num(-1.0) }
    if (inverseIndex >= 0) {
        val numerator = factors.filterIndexed { index, _ -> index != inverseIndex }
        val denominator = (factors[inverseIndex] as Expr.Pow).base
        val numLatex = if (numerator.isEmpty()) "1" else Expr.Mul(numerator).toLatex(2).removeSurrounding("\\left(", "\\right)")
        return "\\frac{$numLatex}{${denominator.toLatex()}}"
    }
    var numericNegative = false
    val parts = mutableListOf<String>()
    factors.forEach { factor ->
        if (factor is Expr.Num) {
            if (factor.value < 0) numericNegative = true
            val absVal = abs(factor.value)
            if (abs(absVal - 1.0) < EPS) return@forEach
            parts += MathText.numberLatex(absVal)
        } else {
            parts += factor.latexParen(2)
        }
    }
    if (parts.isEmpty()) return if (numericNegative) "-1" else "1"
    val joined = parts.joinToString(" \\cdot ")
    return if (numericNegative) "-$joined" else joined
}

// ———————————————————— 多项式 ————————————————————

data class Monomial(val powers: Map<String, Int>) : Comparable<Monomial> {
    val totalDegree: Int get() = powers.values.sum()
    override fun compareTo(other: Monomial): Int {
        val keys = (powers.keys + other.powers.keys).sorted()
        if (totalDegree != other.totalDegree) return other.totalDegree.compareTo(totalDegree)
        keys.forEach { key ->
            val a = powers[key] ?: 0
            val b = other.powers[key] ?: 0
            if (a != b) return b.compareTo(a)
        }
        return 0
    }
}

class Poly private constructor(val terms: Map<Monomial, Double>) {
    val degree: Int get() = terms.keys.maxOfOrNull { it.totalDegree } ?: -1
    operator fun plus(other: Poly): Poly {
        val map = LinkedHashMap<Monomial, Double>(terms)
        other.terms.forEach { (m, c) -> map[m] = (map[m] ?: 0.0) + c }
        return of(map.filterValues { abs(it) > EPS })
    }
    operator fun minus(other: Poly): Poly = this + other.scale(-1.0)
    operator fun times(other: Poly): Poly {
        val map = LinkedHashMap<Monomial, Double>()
        terms.forEach { (m1, c1) ->
            other.terms.forEach { (m2, c2) ->
                val powers = LinkedHashMap<String, Int>()
                (m1.powers.keys + m2.powers.keys).forEach { key ->
                    val p = (m1.powers[key] ?: 0) + (m2.powers[key] ?: 0)
                    if (p != 0) powers[key] = p
                }
                val m = Monomial(powers.toSortedMap())
                map[m] = (map[m] ?: 0.0) + c1 * c2
            }
        }
        return of(map.filterValues { abs(it) > EPS })
    }
    fun scale(c: Double): Poly = of(terms.mapValues { it.value * c }.filterValues { abs(it) > EPS })
    fun pow(n: Int): Poly {
        if (n < 0) throw MathFailure("多项式不支持负指数。")
        var result = one()
        repeat(n) { result *= this }
        return result
    }
    fun univariate(variable: String, strict: Boolean = true): DoubleArray? {
        if (terms.isEmpty()) return doubleArrayOf(0.0)
        if (strict && terms.keys.any { m -> m.powers.any { (k, v) -> k != variable && v != 0 } }) return null
        val maxDeg = terms.keys.maxOf { it.powers[variable] ?: 0 }
        val coeffs = DoubleArray(maxDeg + 1)
        terms.forEach { (m, c) -> coeffs[m.powers[variable] ?: 0] += c }
        return coeffs
    }
    fun variables(): Set<String> = terms.keys.flatMap { it.powers.keys }.toSet()
    fun toExpr(): Expr {
        if (terms.isEmpty()) return Expr.Num(0.0)
        val parts = terms.entries.sortedBy { it.key }.map { (monomial, coeff) ->
            val factors = mutableListOf<Expr>()
            if (abs(coeff - 1.0) > EPS || monomial.totalDegree == 0) factors += Expr.Num(coeff)
            monomial.powers.forEach { (variable, power) ->
                val v = Expr.Var(variable)
                factors += if (power == 1) v else Expr.Pow(v, Expr.Num(power.toDouble()))
            }
            when (factors.size) {
                1 -> factors[0]
                else -> Expr.Mul(factors)
            }
        }
        return Expr.Add(parts).simplify()
    }

    companion object {
        fun zero(): Poly = Poly(emptyMap())
        fun one(): Poly = constant(1.0)
        fun constant(c: Double): Poly = if (abs(c) < EPS) zero() else Poly(mapOf(Monomial(emptyMap()) to c))
        fun variable(name: String): Poly = Poly(mapOf(Monomial(mapOf(name to 1)) to 1.0))
        private fun of(map: Map<Monomial, Double>): Poly = Poly(map)
        fun of(expr: Expr): Poly? {
            val simplified = when (expr) {
                is Expr.Num -> return constant(expr.value)
                is Expr.Var -> return variable(expr.name)
                is Expr.Neg -> of(expr.value)?.scale(-1.0)
                is Expr.Add -> {
                    var acc = zero()
                    expr.terms.forEach { term ->
                        val p = of(term) ?: return null
                        acc += p
                    }
                    acc
                }
                is Expr.Mul -> {
                    var acc = one()
                    expr.factors.forEach { factor ->
                        val p = of(factor) ?: return null
                        acc *= p
                    }
                    acc
                }
                is Expr.Pow -> {
                    val basePoly = of(expr.base) ?: return null
                    val exponent = (expr.exponent as? Expr.Num)?.value ?: return null
                    if (abs(exponent - round(exponent)) > 1e-10 || exponent < 0 || exponent > 40) return null
                    basePoly.pow(exponent.toInt())
                }
                is Expr.Call -> null
            }
            return simplified
        }
    }
}

// ———————————————————— 精确有理数 ————————————————————

class Rat private constructor(val numerator: BigInteger, val denominator: BigInteger) : Comparable<Rat> {
    operator fun plus(other: Rat): Rat = of(numerator * other.denominator + other.numerator * denominator, denominator * other.denominator)
    operator fun minus(other: Rat): Rat = this + other.negate()
    operator fun times(other: Rat): Rat = of(numerator * other.numerator, denominator * other.denominator)
    operator fun div(other: Rat): Rat {
        if (other.numerator == BigInteger.ZERO) throw MathFailure("除数不能为 0。")
        return of(numerator * other.denominator, denominator * other.numerator)
    }
    fun negate(): Rat = Rat(-numerator, denominator)
    fun abs(): Rat = Rat(numerator.abs(), denominator)
    fun pow(n: Int): Rat {
        if (n == 0) return of(1, 1)
        val p = numerator.pow(abs(n)); val q = denominator.pow(abs(n))
        return if (n > 0) of(p, q) else of(q, p)
    }
    fun toDouble(): Double = numerator.toDouble() / denominator.toDouble()
    fun isInteger(): Boolean = denominator == BigInteger.ONE
    override fun compareTo(other: Rat): Int = (numerator * other.denominator).compareTo(other.numerator * denominator)
    override fun toString(): String = if (denominator == BigInteger.ONE) numerator.toString() else "$numerator/$denominator"
    fun latex(): String = if (denominator == BigInteger.ONE) numerator.toString() else "\\frac{$numerator}{$denominator}"
    override fun equals(other: Any?): Boolean = other is Rat && numerator == other.numerator && denominator == other.denominator
    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    companion object {
        fun of(num: Long, den: Long = 1L): Rat = of(BigInteger.valueOf(num), BigInteger.valueOf(den))
        fun of(num: BigInteger, den: BigInteger): Rat {
            if (den == BigInteger.ZERO) throw MathFailure("分母不能为 0。")
            val sign = if (den.signum() < 0) -1 else 1
            val n = if (sign < 0) num.negate() else num
            val d = if (sign < 0) den.negate() else den
            val g = n.gcd(d).max(BigInteger.ONE)
            return Rat(n / g, d / g)
        }
    }
}

fun exactEval(expr: Expr): Rat = when (expr) {
    is Expr.Num -> {
        if (!expr.value.isFinite()) throw MathFailure("无法对无穷值做精确计算。")
        val bd = BigDecimal.valueOf(expr.value).stripTrailingZeros()
        val scale = bd.scale()
        if (scale <= 0) Rat.of(bd.toBigIntegerExact(), BigInteger.ONE)
        else Rat.of(bd.unscaledValue(), BigInteger.TEN.pow(scale))
    }
    is Expr.Var -> throw MathFailure("精确计算模式不支持变量或无理常数：${expr.name}")
    is Expr.Neg -> exactEval(expr.value).negate()
    is Expr.Add -> expr.terms.fold(Rat.of(0)) { acc, term -> acc + exactEval(term) }
    is Expr.Mul -> expr.factors.fold(Rat.of(1)) { acc, f -> acc * exactEval(f) }
    is Expr.Pow -> {
        val base = exactEval(expr.base)
        val exp = (expr.exponent as? Expr.Num)?.value ?: throw MathFailure("精确模式只支持数字指数的幂。")
        if (abs(exp - round(exp)) > 1e-10) throw MathFailure("精确模式只支持整数指数幂。")
        if (base.numerator == BigInteger.ZERO && exp < 0) throw MathFailure("0 的负数次幂无定义。")
        base.pow(exp.toInt())
    }
    is Expr.Call -> when (expr.name) {
        "percent" -> if (expr.args.size == 1) exactEval(expr.args[0]) / Rat.of(100) else throw MathFailure("percent 需要 1 个参数。")
        "factorial" -> {
            val value = exactEval(expr.args.singleOrNull() ?: throw MathFailure("factorial 需要 1 个参数。"))
            if (!value.isInteger() || value.numerator < BigInteger.ZERO || value.numerator > BigInteger.valueOf(170)) {
                throw MathFailure("精确阶乘只支持 0 到 170 的整数。")
            }
            var acc = BigInteger.ONE
            var i = 2L
            while (i <= value.numerator.toLong()) { acc *= BigInteger.valueOf(i); i++ }
            Rat.of(acc, BigInteger.ONE)
        }
        "sqrt" -> {
            val value = exactEval(expr.args.singleOrNull() ?: throw MathFailure("sqrt 需要 1 个参数。"))
            if (value.numerator.signum() < 0) throw MathFailure("负数不能开平方（实数范围内）。")
            val nRoot = sqrtBigInt(value.numerator)
            val dRoot = sqrtBigInt(value.denominator)
            if (nRoot * nRoot == value.numerator && dRoot * dRoot == value.denominator) Rat.of(nRoot, dRoot)
            else throw MathFailure("该平方根不是有理数；可改用普通计算获取小数近似。")
        }
        else -> throw MathFailure("精确模式不支持函数 ${expr.name}。")
    }
}

private fun sqrtBigInt(n: BigInteger): BigInteger {
    if (n.signum() <= 0) return BigInteger.ZERO
    var x = BigInteger.ONE.shiftLeft((n.bitLength() + 1) / 2)
    while (true) {
        val y = x.add(n.divide(x)).shiftRight(1)
        if (y >= x) return x
        x = y
    }
}