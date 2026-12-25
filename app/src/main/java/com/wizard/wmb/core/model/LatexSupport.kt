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

    fun normalize(source: String): String {
        var text = source.trim()
            .removePrefix("$$").removeSuffix("$$")
            .removePrefix("\\[").removeSuffix("\\]")
            .removePrefix("\\(").removeSuffix("\\)")
            .trim()
        if (text.isEmpty()) return text
        text = dfrac.replace(text) { "\\frac" }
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
        "sin", "cos", "tan", "cot", "sec", "csc", "log", "ln", "lg", "exp",
        "lim", "max", "min", "sup", "inf", "det", "deg", "gcd", "lcm", "mod",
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
        ch in "，。；：、！？（）【】《》〈〉「」『』“”‘’…—·"

    private fun isMathBoundary(ch: Char): Boolean =
        isCjk(ch) || isCjkPunctuation(ch) || ch == '$' || ch == '`'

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
     * 裸公式只从已知 LaTeX 命令或 `x^2` 形式的幂次开始识别，遇到中文、中文标点、换行、
     * 队列末尾的完整英文句词或不配对的花括号就停止，避免把整段散文吞进公式。
     */
    fun wrapBareLatex(source: String): String {
        if (source.isEmpty()) return source
        if (source.indexOf('\\') < 0 && source.indexOf('^') < 0) return source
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
                        out.append("$$\n").append(candidate).append("\n$$")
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
                        val inline = candidate.replace(Regex("""\s*\n\s*"""), " ").trim()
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

    private fun isBareMathStart(source: String, index: Int): Boolean {
        val c = source[index]
        if (c == '\\') {
            val command = commandAt(source, index) ?: return false
            return command in knownCommands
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
    private val differential = Regex("""(?:d|\\mathrm\s*\{\s*d\s*\}|[,;]\s*d)\s*[A-Za-z]""")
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
        val unfinishedIntegral = candidate.contains("\\int") && !differential.containsMatchIn(candidate)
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
        while (end > start && source[end - 1] in ".,;:!") end--
        while (end > start && source[end - 1].isWhitespace()) end--
        if (end <= start) return start
        if (source[end - 1] == '\\') return start
        return end
    }
}
