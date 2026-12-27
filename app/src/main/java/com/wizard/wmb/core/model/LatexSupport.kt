package com.wizard.wmb.core.model

/**
 * 把模型常见的 LaTeX 写法整理成 JLatexMath 稳定支持的形式。
 *
 * 只做无副作用的别名替换、元信息清理与裸露 LaTeX 自动包裹，不改变公式语义；
 * 解析失败时渲染层仍会退回原始 LaTeX，避免整段内容消失。
 */
object LatexSupport {

    private val dfrac = Regex("""\\[dt]frac(?![a-zA-Z])""")
    private val operatorname = Regex("""\\operatorname\{([^{}]*)\}""")
    private val tag = Regex("""\\tag\*?\{([^{}]*)\}""")
    private val label = Regex("""\\label\{[^{}]*\}""")
    private val nonumber = Regex("""\\(?:nonumber|notag)(?![a-zA-Z])""")
    private val standaloneQed = Regex(
        """(?:[$]{2}|[$]|\\\(|\\\[)\s*\\(?:blacksquare|qed|qedhere)\s*(?:[$]{2}|[$]|\\\)|\\\])[ \t]*""",
    )
    private val qedCommand = Regex("""[ \t]*(?:\\quad|\\qquad)?[ \t]*\\(?:blacksquare|qed|qedhere)(?![a-zA-Z])""")

    /** 大算子与上下标之间的空格会让部分 LaTeX 渲染器把 `_` / `^` 当普通字符，统一贴紧。 */
    private val scriptSpacing = Regex("""[ \t]+(?=[_^])|(?<=[_^])[ \t]+""")

    /** 模型偶尔把 `lim_{...}` / `sum_{...}` 写成不带反斜杠的函数名，补回命令。 */
    private val bareScriptOperator = Regex(
        """(?<![\\A-Za-z{])(lim|sum|prod|int|iint|iiint|oint|max|min|sup|inf)(?=[ \t]*[_^])""",
    )

    /** 公式内部的 `ln(...)` / `sin θ` / `sec^2 θ` 等裸函数名补回反斜杠，避免被当作斜体变量。 */
    private val bareMathFunction = Regex(
        """(?<![\\A-Za-z{])(arcsin|arccos|arctan|sinh|cosh|tanh|coth|sin|cos|tan|cot|sec|csc|ln|log|lg|exp|sqrt)(?=[ \t]*[\(\[]|[ \t]*[_^]|[ \t]*[0-9]|[ \t]+\S)""",
    )

    fun normalize(source: String): String {
        var text = source.trim()
            .removePrefix("$$").removeSuffix("$$")
            .removePrefix("\\[").removeSuffix("\\]")
            .removePrefix("\\(").removeSuffix("\\)")
            .trim()
        if (text.isEmpty()) return text
        text = latexifyUnicodeMath(text).trim()
        text = dfrac.replace(text) { "\\frac" }
        text = bareScriptOperator.replace(text) { match -> "\\" + match.groupValues[1] }
        text = bareMathFunction.replace(text) { match -> "\\" + match.groupValues[1] }
        text = scriptSpacing.replace(text, "")
        text = operatorname.replace(text) { match -> "\\mathrm{" + match.groupValues[1] + "}" }
        text = tag.replace(text) { match -> "\\quad (" + match.groupValues[1] + ")" }
        text = label.replace(text, "")
        text = nonumber.replace(text, "")
        text = qedCommand.replace(text, "")
        return text.trim()
    }

    /** 常见 LaTeX 命令；只在遇到这些命令时才把裸公式识别为公式，避免误伤普通反斜杠文本。 */
    private val knownCommands = setOf(
        "frac", "dfrac", "tfrac", "sqrt", "sum", "prod", "int", "iint", "iiint", "oint",
        "lim", "max", "min", "sup", "inf", "sin", "cos", "tan", "cot", "sec", "csc",
        "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh", "ln", "log", "lg", "exp",
        "det", "dim", "ker", "deg", "gcd", "lcm", "bmod", "pmod", "binom", "choose",
        "left", "right", "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr",
        "quad", "qquad", "text", "textrm", "textbf", "textit", "mathrm", "mathbf", "mathit",
        "mathsf", "mathbb", "mathcal", "mathfrak", "operatorname", "boxed", "begin", "end",
        "overline", "underline", "bar", "hat", "widehat", "tilde", "widetilde", "vec",
        "dot", "ddot", "partial", "nabla", "prime", "circ", "degree", "angle", "perp",
        "parallel", "triangle", "square", "therefore", "because", "mid", "vert", "Vert",
        "lvert", "rvert", "langle", "rangle", "lfloor", "rfloor", "lceil", "rceil",
        "lbrace", "rbrace", "setminus", "oplus", "otimes", "cdot", "times", "div", "pm",
        "mp", "le", "leq", "ge", "geq", "ne", "neq", "approx", "sim", "simeq", "propto",
        "equiv", "to", "rightarrow", "leftarrow", "leftrightarrow", "Rightarrow",
        "Leftarrow", "Leftrightarrow", "implies", "iff", "mapsto", "infty", "forall",
        "exists", "nexists", "in", "notin", "subset", "subseteq", "supset", "supseteq",
        "cup", "cap", "emptyset", "varnothing", "cdots", "ldots", "dots", "vdots", "ddots",
        "alpha", "beta", "gamma", "delta", "epsilon", "varepsilon", "zeta", "eta", "theta",
        "vartheta", "iota", "kappa", "lambda", "mu", "nu", "xi", "pi", "rho", "sigma",
        "tau", "upsilon", "phi", "varphi", "chi", "psi", "omega", "Gamma", "Delta", "Theta",
        "Lambda", "Xi", "Pi", "Sigma", "Upsilon", "Phi", "Psi", "Omega",
        "overset", "underset", "stackrel", "substack", "phantom", "hfill", "displaystyle",
        "textstyle", "scriptstyle", "limits", "nolimits", "not", "land", "lor", "neg",
        "oplus", "ominus", "times", "cdots", "colon", "dagger", "star", "ast", "bullet",
        "aligned", "align", "cases", "matrix", "pmatrix", "bmatrix", "vmatrix", "array",
    )

    /** 裸公式里允许跟在空格后的普通 ASCII 数学词，其余 3 字母以上的英文单词视为散文而截断。 */
    private val mathWords = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "coth", "log", "ln", "lg", "exp", "sqrt", "abs",
        "floor", "ceil", "lim", "max", "min", "sup", "inf", "det", "deg", "gcd",
        "lcm", "mod",
    )

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0xF900..0xFAFF) ||
            (code in 0x3040..0x30FF) ||
            (code in 0xAC00..0xD7AF)
    }

    private fun isCjkPunctuation(ch: Char): Boolean =
        ch in "，。；：、！？（）【】《》〈〉「」『』“”‘’…—"

    private fun isMathBoundary(ch: Char): Boolean =
        isCjk(ch) || isCjkPunctuation(ch) || ch == '$' || ch == '`' || ch == '?'

    private val strongUnicodeMathStarts = setOf('∫', '∬', '∭', '∮', '∑', '∏', '∂')

    private val unicodeSuperscripts = mapOf(
        '⁰' to "0", '¹' to "1", '²' to "2", '³' to "3", '⁴' to "4",
        '⁵' to "5", '⁶' to "6", '⁷' to "7", '⁸' to "8", '⁹' to "9", 'ⁿ' to "n",
    )

    /** 思考过程里模型常混写 Unicode 数学符号与伪 LaTeX，包公式前统一换成 TeX 命令。 */
    private val unicodeMathCommands = mapOf(
        '∫' to "\\int ", '∬' to "\\iint ", '∭' to "\\iiint ", '∮' to "\\oint ",
        '∑' to "\\sum ", '∏' to "\\prod ", '∂' to "\\partial ", '∇' to "\\nabla ",
        '∞' to "\\infty ", 'π' to "\\pi ", 'θ' to "\\theta ", 'α' to "\\alpha ",
        'β' to "\\beta ", 'γ' to "\\gamma ", 'δ' to "\\delta ", 'ε' to "\\varepsilon ",
        'ζ' to "\\zeta ", 'η' to "\\eta ", 'ι' to "\\iota ", 'κ' to "\\kappa ",
        'λ' to "\\lambda ", 'μ' to "\\mu ", 'ν' to "\\nu ", 'ξ' to "\\xi ",
        'ρ' to "\\rho ", 'σ' to "\\sigma ", 'τ' to "\\tau ", 'υ' to "\\upsilon ",
        'φ' to "\\varphi ", 'χ' to "\\chi ", 'ψ' to "\\psi ", 'ω' to "\\omega ",
        'Γ' to "\\Gamma ", 'Δ' to "\\Delta ", 'Θ' to "\\Theta ", 'Λ' to "\\Lambda ",
        'Ξ' to "\\Xi ", 'Π' to "\\Pi ", 'Σ' to "\\Sigma ", 'Υ' to "\\Upsilon ",
        'Φ' to "\\Phi ", 'Ψ' to "\\Psi ", 'Ω' to "\\Omega ",
        '→' to "\\to ", '←' to "\\leftarrow ", '↔' to "\\leftrightarrow ",
        '⇒' to "\\Rightarrow ", '⇐' to "\\Leftarrow ", '⇔' to "\\Leftrightarrow ",
        '≤' to "\\le ", '≥' to "\\ge ", '≠' to "\\ne ", '≈' to "\\approx ",
        '≡' to "\\equiv ", '±' to "\\pm ", '∓' to "\\mp ", '×' to "\\times ",
        '÷' to "\\div ", '·' to "\\cdot ", '−' to "-", '∼' to "\\sim ",
        '∝' to "\\propto ", '∈' to "\\in ", '∉' to "\\notin ", '⊂' to "\\subset ",
        '⊆' to "\\subseteq ", '⊃' to "\\supset ", '⊇' to "\\supseteq ",
        '∪' to "\\cup ", '∩' to "\\cap ", '∅' to "\\emptyset ",
        '∀' to "\\forall ", '∃' to "\\exists ", '°' to "^{\\circ}",
        '…' to "\\ldots ", '′' to "'", '″' to "''",
        '∠' to "\\angle ", '⊥' to "\\perp ", '∥' to "\\parallel ",
        '△' to "\\triangle ", '∴' to "\\therefore ", '∵' to "\\because ",
    )

    private fun latexifyUnicodeMath(source: String): String {
        val out = StringBuilder(source.length + 16)
        for (ch in source) {
            out.append(unicodeMathCommands[ch] ?: unicodeSuperscripts[ch]?.let { "^$it" } ?: ch)
        }
        return out.toString()
            .replace(Regex(""" {2,}"""), " ")
            .replace(Regex("""\s+([}\)\]])"""), "$1")
            .replace(Regex("""\s+([,;])"""), "$1")
    }

    private fun commandAt(source: String, index: Int): String? {
        if (index >= source.length || source[index] != '\\' || index + 1 >= source.length) return null
        if (!source[index + 1].isLetter()) return null
        var end = index + 2
        while (end < source.length && source[end].isLetter()) end++
        return source.substring(index + 1, end)
    }

    /**
     * 把模型漏掉定界符的裸 LaTeX 片段包成 `$...$`，让思考过程与正文都能走公式渲染。
     *
     * 已有的 `$...$`、`$$...$$`、`\(...\)`、`\[...\]`、行内代码与代码围栏保持原样；
     * 裸公式从 LaTeX 命令、Unicode 数学符号（`∫ ∑ π θ ∞`）、带上下标的算子/函数
     * （`lim_{...}` / `ln(...)`）、单变量等式（`I = ...`）或 `x^2` 形式开始识别，
     * 遇到中文、中文标点、问号、换行、未写完的英文句词或不配对花括号就停止，避免吞散文。
     */
    fun wrapBareLatex(source: String): String {
        if (source.isEmpty()) return source
        val out = StringBuilder(source.length + 32)
        var i = 0
        var inFence = false
        var atLineStart = true
        while (i < source.length) {
            if (atLineStart) {
                val nl = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                val line = source.substring(i, nl)
                if (line.trimStart().startsWith("```") || inFence) {
                    if (line.trimStart().startsWith("```")) inFence = !inFence
                    out.append(source, i, nl)
                    if (nl < source.length) {
                        out.append('\n')
                        i = nl + 1
                    } else {
                        i = nl
                    }
                    atLineStart = true
                    continue
                }
                atLineStart = false
            }
            if (i >= source.length) break
            val c = source[i]
            if (c == '\n') {
                out.append(c)
                i++
                atLineStart = true
                continue
            }
            if (source.startsWith("$$", i)) {
                i = copyDelimited(source, i, "$$", "$$", out)
                atLineStart = i > 0 && source[i - 1] == '\n'
                continue
            }
            if (source.startsWith("\\[", i)) {
                i = copyDelimited(source, i, "\\[", "\\]", out)
                atLineStart = false
                continue
            }
            if (source.startsWith("\\(", i)) {
                i = copyDelimited(source, i, "\\(", "\\)", out)
                atLineStart = false
                continue
            }
            if (c == '`') {
                val close = source.indexOf('`', i + 1)
                if (close > i + 1) {
                    out.append(source, i, close + 1)
                    i = close + 1
                } else {
                    out.append(c)
                    i++
                }
                atLineStart = false
                continue
            }
            if (c == '$') {
                val close = closingDollar(source, i + 1)
                if (close > i) {
                    out.append(source, i, close + 1)
                    i = close + 1
                } else {
                    out.append(c)
                    i++
                }
                atLineStart = false
                continue
            }
            if (isBareMathStart(source, i)) {
                val end = scanBareMathEnd(source, i)
                if (end > i) {
                    val candidate = source.substring(i, end)
                    if (candidate.contains('\n') && candidate.contains("\\begin")) {
                        // 裸的多行环境（aligned / cases）包成块级公式，而不是行内 $...$
                        if (out.isNotEmpty() && out[out.length - 1] != '\n') out.append('\n')
                        out.append("$$\n").append(latexifyUnicodeMath(candidate)).append("\n$$")
                        if (end < source.length && source[end] == '\n') {
                            out.append('\n')
                            i = end + 1
                            atLineStart = true
                        } else {
                            i = end
                            atLineStart = false
                        }
                    } else {
                        // 积分/长公式被模型换行拆开时合并成同一个行内公式，虚线才能完整覆盖整条公式
                        val inline = latexifyUnicodeMath(candidate.replace(Regex("""\s*\n\s*"""), " ")).trim()
                        out.append('$').append(inline).append('$')
                        i = end
                        atLineStart = false
                    }
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }


    /**
     * 面向数学结果/校验详情等「中文说明 + 可能很长的 LaTeX」混排文本：
     * 先用 [wrapBareLatex] 包裹裸公式，再把超长单行公式在安全运算符边界切成多个短行内公式块，
     * 避免整条公式渲染成一张超宽位图后被缩小到看不清或无法换行。
     */
    fun wrapRichMath(source: String, maxChunkChars: Int = 56): String {
        if (source.isBlank()) return source
        var text = wrapBareLatex(source)
        // 把紧贴公式左侧的负号并进公式内部（如「差：-$x$」→「差：$-x$」），避免负号以文本形式游离
        text = text.replace(Regex("""(^|[\s：:，,（(])-\$""")) { m -> m.groupValues[1] + "$-" }

        val out = StringBuilder(text.length + 32)
        var i = 0
        while (i < text.length) {
            if (text.startsWith("$$", i)) {
                val close = text.indexOf("$$", i + 2)
                if (close > i) {
                    out.append(text, i, close + 2)
                    i = close + 2
                    continue
                }
            }
            if (text[i] == '$') {
                val close = closingDollar(text, i + 1)
                if (close > i) {
                    val latex = text.substring(i + 1, close)
                    if (latex.length > maxChunkChars && !latex.contains("\\begin")) {
                        val chunks = splitLongMathLatex(latex, maxChunkChars)
                        if (chunks.size > 1) {
                            out.append(chunks.joinToString(" ") { chunk -> "$" + chunk + "$" })
                        } else {
                            out.append(text, i, close + 1)
                        }
                    } else {
                        out.append(text, i, close + 1)
                    }
                    i = close + 1
                    continue
                }
            }
            out.append(text[i])
            i++
        }
        return out.toString()
    }

    /**
     * 只在花括号深度为 0 的位置切分公式：优先按二元加减号切，超长乘积再按 \cdot 切；
     * 移除 \left/\right 后括号为基础字号，且绝不拆进 \frac{...}{...} 等花括号组内部。
     */
    internal fun splitLongMathLatex(rawLatex: String, maxChunkChars: Int = 56): List<String> {
        val clean = rawLatex.replace("\\left", "").replace("\\right", "").trim()
        val plusMinus = topLevelOperatorIndices(clean, listOf(" + ", " - "))
        var parts = splitAtIndices(clean, plusMinus)
        if (parts.any { it.length > maxChunkChars }) {
            val refined = mutableListOf<String>()
            parts.forEach { part ->
                if (part.length > maxChunkChars) {
                    val cdot = topLevelOperatorIndices(part, listOf(" \\cdot "))
                    refined += splitAtIndices(part, cdot)
                } else {
                    refined += part
                }
            }
            parts = refined
        }
        val chunks = mutableListOf<String>()
        var current = StringBuilder()
        parts.map { it.trim() }.filter { it.isNotEmpty() }.forEach { part ->
            val candidateLen = if (current.isEmpty()) part.length else current.length + 1 + part.length
            if (current.isNotEmpty() && candidateLen > maxChunkChars) {
                chunks += current.toString()
                current = StringBuilder(part)
            } else {
                if (current.isNotEmpty()) current.append(' ')
                current.append(part)
            }
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks.ifEmpty { listOf(clean) }
    }

    /** 返回指定运算符字符串中起始位置的索引（仅在 {} 深度为 0 处） */
    private fun topLevelOperatorIndices(source: String, operators: List<String>): List<Int> {
        val result = mutableListOf<Int>()
        var depth = 0
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c == '\\') {
                if (i + 1 < source.length && source[i + 1] in "{}") {
                    i += 2
                    continue
                }
            }
            if (c == '{') {
                depth++
                i++
                continue
            }
            if (c == '}') {
                if (depth > 0) depth--
                i++
                continue
            }
            if (depth == 0) {
                val op = operators.firstOrNull { source.startsWith(it, i) }
                if (op != null) {
                    // 跳过运算符内前导空格，让下一段从符号本身开始（+ / - / \cdot）
                    result += (i + (op.length - op.trimStart().length))
                    i += op.length
                    continue
                }
            }
            i++
        }
        return result.sorted()
    }

    private fun splitAtIndices(source: String, indices: List<Int>): List<String> {
        if (indices.isEmpty()) return listOf(source)
        val out = mutableListOf<String>()
        var start = 0
        indices.forEach { idx ->
            if (idx in (start + 1) until source.length) {
                val piece = source.substring(start, idx).trim()
                if (piece.isNotEmpty()) out += piece
                start = idx
            }
        }
        if (start < source.length) {
            val tail = source.substring(start).trim()
            if (tail.isNotEmpty()) out += tail
        }
        return out
    }

    /**
     * 去掉模型在证明末尾附带的 QED 结束符（`\blacksquare` / `\qed`）。
     *
     * JLatexMath 会把这类单独成式的结束符渲染成一个与正文等高的实心黑块，在聊天流里很像
     * 渲染异常；对话场景直接移除，正文证明结论本身已经完整。
     */
    fun stripProofEndMarkers(source: String): String {
        if (source.indexOf("blacksquare") < 0 && source.indexOf("\\qed") < 0) return source
        var text = standaloneQed.replace(source, "")
        text = qedCommand.replace(text, "")
        return text
    }

    private fun copyDelimited(source: String, start: Int, open: String, close: String, out: StringBuilder): Int {
        val end = source.indexOf(close, start + open.length)
        if (end < 0) {
            out.append(open)
            return start + open.length
        }
        out.append(source, start, end + close.length)
        return end + close.length
    }

    private fun closingDollar(source: String, from: Int): Int {
        var j = from
        while (j < source.length && source[j] != '\n') {
            if (source[j] == '$' && source[j - 1] != '\\') return j
            j++
        }
        return -1
    }

    private val bareScriptWords = setOf(
        "lim", "sum", "prod", "int", "iint", "iiint", "oint", "max", "min", "sup", "inf",
    )

    /** 公式起点必须位于行首、空白、中文标点或成对括号/运算符之后，避免把 URL 参数等误当公式。 */
    private fun isMathStartBoundary(source: String, index: Int, strict: Boolean = false): Boolean {
        if (index <= 0) return true
        val prev = source[index - 1]
        if (prev.isWhitespace() || isCjk(prev) || isCjkPunctuation(prev)) return true
        return if (strict) {
            prev in "([{（【「『《,;:."
        } else {
            prev in "([{（【「『《,;:=+-*/·×<>≤≥≈\"'"
        }
    }

    /** 识别没有反斜杠、但紧跟上下标的算子名，如 `lim_{n→∞}` / `sum_{k=0}`。 */
    private fun bareScriptOperatorAt(source: String, index: Int): Boolean {
        if (!source[index].isLetter()) return false
        if (!isMathStartBoundary(source, index)) return false
        var end = index
        while (end < source.length && source[end].isLetter()) end++
        if (source.substring(index, end) !in bareScriptWords) return false
        var next = end
        while (next < source.length && (source[next] == ' ' || source[next] == '\t')) next++
        return next < source.length && (source[next] == '_' || source[next] == '^')
    }

    private val bareFunctionWords = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "coth", "ln", "log", "lg", "exp", "sqrt",
    )

    /** 识别裸函数调用：`ln(...)`、`sec^2 θ`、`cos θ`、`ln2` 等。 */
    private fun bareFunctionAt(source: String, index: Int): Boolean {
        if (!source[index].isLetter()) return false
        if (!isMathStartBoundary(source, index)) return false
        var end = index
        while (end < source.length && source[end].isLetter()) end++
        val word = source.substring(index, end)
        if (word !in bareFunctionWords) return false
        var next = end
        while (next < source.length && (source[next] == ' ' || source[next] == '\t')) next++
        if (next >= source.length) return false
        val ch = source[next]
        return ch == '(' || ch == '[' || ch == '_' || ch == '^' || ch.isDigit() ||
            ch in unicodeSuperscripts || ch in "πθαβγδεζηλμνξρστυφχψωΓΔΘΛΞΠΣΦΨΩ"
    }

    /** 识别单变量赋值/关系式开头（如 `I = ∫...`、`x = tan θ`），避免从公式中段才开始包。 */
    private fun bareVariableEquationAt(source: String, index: Int): Boolean {
        val c = source[index]
        if (!c.isLetter() || c.code > 127) return false
        if (!isMathStartBoundary(source, index, strict = true)) return false
        if (index + 1 < source.length && (source[index + 1].isLetterOrDigit() || source[index + 1] == '_')) return false
        var j = index + 1
        while (j < source.length && (source[j] == ' ' || source[j] == '\t')) j++
        if (j >= source.length) return false
        return source[j] in "=≈<>≤≥≠"
    }

    private fun isBareMathStart(source: String, index: Int): Boolean {
        val c = source[index]
        if (c == '\\') {
            val command = commandAt(source, index) ?: return false
            return command in knownCommands
        }
        if (c in strongUnicodeMathStarts) return true
        if (bareScriptOperatorAt(source, index)) return true
        if (bareFunctionAt(source, index)) return true
        if (bareVariableEquationAt(source, index)) return true
        // 处理裸写的 x²（Unicode 上标）：只有单个基字符且不在词中间时才识别
        if (c.isLetterOrDigit() && index + 1 < source.length && source[index + 1] in unicodeSuperscripts &&
            isMathStartBoundary(source, index, strict = true)
        ) {
            return true
        }
        // 处理裸写的 x^2 / I^2；不处理 snake_case，避免把普通标识符当成公式。
        if (!c.isLetterOrDigit() && c != ')' && c != ']') return false
        if (index + 1 >= source.length || source[index + 1] != '^') return false
        if (index > 0) {
            val prev = source[index - 1]
            if ((prev.code < 128 && prev.isLetterOrDigit()) || prev == '_' || prev == '^') return false
        }
        return true
    }


    private val operatorEnd = Regex(
        """\\(?:cdot|times|div|pm|mp|to|rightarrow|Rightarrow|leftarrow|Leftrightarrow|approx|sim|simeq|equiv|le|leq|ge|geq|ne|neq|implies|iff)$""",
    )
    private val differential = Regex("""(?:d|\\mathrm\s*\{\s*d\s*\}|[,;]\s*d)\s*[A-Za-z\u0370-\u03FF]""")
    private val bigOpEnd = Regex(
        """\\(?:sum|prod|lim)(?:_(?:\{[^{}]*\}|[^\s{}]+))?(?:\^(?:\{[^{}]*\}|[^\s{}]+))?$""",
    )
    private val trailingFunction = Regex(
        """\\(?:sin|cos|tan|cot|sec|csc|arcsin|arccos|arctan|sinh|cosh|tanh|ln|log|lg|exp|sqrt|frac|binom|left|right)$""",
    )
    private val lineStartOperator = Regex("""^[=+\-−*/·×÷<>≤≥≈^_]""")
    private val lineStartOperatorCommand = Regex(
        """^\\(?:cdot|times|div|pm|mp|to|rightarrow|leftarrow|leftrightarrow|Rightarrow|Leftrightarrow|approx|sim|simeq|equiv|le|leq|ge|geq|ne|neq|implies|iff|quad|qquad|right)(?:[^a-zA-Z]|$)""",
    )

    private fun nextNonEmptyLineStart(source: String, from: Int): Int {
        var j = from
        while (j < source.length && (source[j] == ' ' || source[j] == '\t')) j++
        if (j >= source.length || source[j] == '\n' || source[j] == '\r') return -1
        return j
    }

    /** 判断换行后是否仍是同一个裸公式：仅当前一行明显未写完、下一行又以数学内容开头时才合并。 */
    private fun shouldContinueAfterNewline(source: String, start: Int, lastNonSpace: Int, nextStart: Int): Boolean {
        val candidate = source.substring(start, lastNonSpace).trimEnd()
        if (candidate.isEmpty()) return false
        val nextChar = source[nextStart]
        if (isCjk(nextChar) || isCjkPunctuation(nextChar) || nextChar == '$' || nextChar == '`') return false
        val nextLineEnd = source.indexOf('\n', nextStart).let { if (it < 0) source.length else it }
        val nextLine = source.substring(nextStart, nextLineEnd).trim()
        if (nextLine.isEmpty() || nextLine.startsWith("```") || nextLine.startsWith("#") ||
            nextLine.startsWith("> ") || nextLine.startsWith("- ") || nextLine.startsWith("* ")
        ) return false

        val last = candidate.last()
        val endsOperator = last in "=+-−*/·×÷<>^_([{," || operatorEnd.containsMatchIn(candidate)
        val unfinishedIntegral = (candidate.contains("\\int") || candidate.any { it in "∫∬∭∮" }) &&
            !differential.containsMatchIn(candidate)
        val unfinishedBigOp = bigOpEnd.containsMatchIn(candidate)
        val unfinishedFunction = trailingFunction.containsMatchIn(candidate)
        // 下一行以运算符开头（例如上一行是 \frac{1}{2}，下一行是 = 0.5）时视为同一公式续行
        if (lineStartOperator.containsMatchIn(nextLine) || lineStartOperatorCommand.containsMatchIn(nextLine)) {
            return true
        }
        val unfinished = endsOperator || unfinishedIntegral || unfinishedBigOp || unfinishedFunction
        if (!unfinished) return false
        return nextChar == '\\' || nextChar.isLetterOrDigit() ||
            nextChar == '(' || nextChar == '[' || nextChar == '{'
    }

    private fun scanBareMathEnd(source: String, start: Int): Int {
        var i = start
        var depth = 0
        var envDepth = 0
        var lastNonSpace = start
        while (i < source.length) {
            val c = source[i]
            if (c == '\r') break
            if (c == '\n') {
                if (envDepth > 0) {
                    i++
                    lastNonSpace = i
                    continue
                }
                if (depth != 0) break
                val nextStart = nextNonEmptyLineStart(source, i + 1)
                if (nextStart >= 0 && shouldContinueAfterNewline(source, start, lastNonSpace, nextStart)) {
                    i = nextStart
                    continue
                }
                break
            }
            if (c == '\\') {
                if (i + 1 >= source.length) break
                val next = source[i + 1]
                if (next == '\\') {
                    if (depth == 0 && envDepth == 0) break
                    i += 2
                    lastNonSpace = i
                    continue
                }
                if (next.isLetter()) {
                    var j = i + 2
                    while (j < source.length && source[j].isLetter()) j++
                    val command = source.substring(i + 1, j)
                    if (command == "begin") envDepth++ else if (command == "end" && envDepth > 0) envDepth--
                    i = j
                    lastNonSpace = i
                    continue
                }
                if (next in "{}|%$#&_") {
                    i += 2
                    lastNonSpace = i
                    continue
                }
                if (next == ' ' || next == ',' || next == ';' || next == ':' || next == '!') {
                    i += 2
                    lastNonSpace = i
                    continue
                }
                break
            }
            if (c == '{') {
                depth++
                i++
                lastNonSpace = i
                continue
            }
            if (c == '}') {
                if (depth == 0) break
                depth--
                i++
                lastNonSpace = i
                continue
            }
            if (depth == 0 && envDepth == 0) {
                if (isMathBoundary(c)) break
                if (c.isWhitespace()) {
                    var j = i
                    while (j < source.length && (source[j] == ' ' || source[j] == '\t')) j++
                    if (j >= source.length) break
                    // 行尾带空格时不要提前截断，交给换行分支判断是否仍是同一公式
                    if (source[j] == '\n' || source[j] == '\r') {
                        i = j
                        continue
                    }
                    val next = source[j]
                    if (isMathBoundary(next)) break
                    if (next.isLetter()) {
                        var k = j
                        while (k < source.length && source[k].isLetter()) k++
                        val word = source.substring(j, k)
                        if (word.all { it.code < 128 } && word.length >= 3 && word.lowercase() !in mathWords) break
                    }
                    i = j
                    continue
                }
            }
            i++
            if (!c.isWhitespace()) lastNonSpace = i
        }
        if (depth != 0 || envDepth != 0) return start
        var end = lastNonSpace
        while (end > start && source[end - 1] in ".,;:!?") end--
        while (end > start && source[end - 1].isWhitespace()) end--
        if (end <= start) return start
        if (source[end - 1] == '\\') return start
        return end
    }
}
