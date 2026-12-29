package com.wizard.wmb.core.agent

/**
 * ripgrep 搜索参数解析与命令组装（借鉴 AiCode SearchCodeTool / ShellArgs 的白名单思路）。
 *
 * 模型把 rg 参数写进单个 args 参数；这里按 shell 词法拆分，允许末尾追加 `| head [-n N]`
 * 截断输出，其余管道命令一律拒绝。每个 token 都会用单引号转义，避免借参数执行任意命令。
 */
sealed class RgSearchParse {
    data class Ready(val command: String) : RgSearchParse()
    data object MissingArgs : RgSearchParse()
    data object UnterminatedQuote : RgSearchParse()
    data object InvalidPipe : RgSearchParse()
    data object InvalidArgs : RgSearchParse()
}

object RgSearchSupport {

    const val DEFAULT_HOME = "/root"
    const val MAX_ARGS_CHARS = 4_000

    fun build(rawArgs: String, home: String = DEFAULT_HOME): RgSearchParse {
        val raw = rawArgs.trim()
        if (raw.isEmpty()) return RgSearchParse.MissingArgs
        if (raw.length > MAX_ARGS_CHARS) return RgSearchParse.InvalidArgs
        if (raw.any { it == '\u0000' }) return RgSearchParse.InvalidArgs
        val tokens = parseShellWords(raw) ?: return RgSearchParse.UnterminatedQuote
        if (tokens.isEmpty()) return RgSearchParse.MissingArgs
        val (rgTokens, pipeSegments) = splitPipes(tokens) ?: return RgSearchParse.InvalidPipe
        val command = buildString {
            append("rg --line-number --no-heading --with-filename --color never")
            for (token in rgTokens) {
                append(' ').append(ContainerFiles.quote(expandTilde(token, home)))
            }
            for (segment in pipeSegments) {
                val lines = headLinesOf(segment) ?: return RgSearchParse.InvalidPipe
                append(" | head -n ").append(lines)
            }
        }
        return RgSearchParse.Ready(command)
    }

    /** 按 shell 词法拆分参数；引号未闭合返回 null。引号内的 `|` 是字面量。 */
    fun parseShellWords(input: String): List<String>? {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var tokenStarted = false
        var i = 0
        while (i < input.length) {
            val c = input[i]
            when {
                quote == '\'' -> {
                    if (c == '\'') quote = null else current.append(c)
                    tokenStarted = true
                }
                quote == '"' -> {
                    when (c) {
                        '"' -> quote = null
                        '\\' -> {
                            if (i + 1 < input.length) {
                                i++
                                current.append(input[i])
                            } else {
                                current.append(c)
                            }
                        }
                        else -> current.append(c)
                    }
                    tokenStarted = true
                }
                c.isWhitespace() -> {
                    if (tokenStarted) {
                        result.add(current.toString())
                        current.clear()
                        tokenStarted = false
                    }
                }
                c == '\'' || c == '"' -> {
                    quote = c
                    tokenStarted = true
                }
                c == '\\' -> {
                    if (i + 1 < input.length) {
                        i++
                        current.append(input[i])
                    } else {
                        current.append(c)
                    }
                    tokenStarted = true
                }
                c == '|' -> {
                    if (tokenStarted) {
                        result.add(current.toString())
                        current.clear()
                        tokenStarted = false
                    }
                    result.add("|")
                }
                else -> {
                    current.append(c)
                    tokenStarted = true
                }
            }
            i++
        }
        if (quote != null) return null
        if (tokenStarted) result.add(current.toString())
        return result
    }

    /** 把 tokens 按独立的 `|` 拆成 (rg 参数, 管道段)；管道为空或尾随管道返回 null。 */
    fun splitPipes(tokens: List<String>): Pair<List<String>, List<List<String>>>? {
        val firstPipe = tokens.indexOf("|")
        if (firstPipe < 0) return tokens.toList() to emptyList()
        val head = tokens.subList(0, firstPipe).toList()
        if (head.isEmpty()) return null
        val segments = mutableListOf<List<String>>()
        var i = firstPipe
        while (i < tokens.size) {
            if (tokens[i] != "|") return null
            i++
            val start = i
            while (i < tokens.size && tokens[i] != "|") i++
            if (i == start) return null
            segments += tokens.subList(start, i).toList()
        }
        return head to segments
    }

    /** 只放行 head（默认 10 行）、head -N、head -n N，N 必须为纯数字。 */
    fun headLinesOf(segment: List<String>): Int? = when {
        segment.isEmpty() -> null
        segment[0] != "head" -> null
        segment.size == 1 -> 10
        segment.size == 2 -> {
            val value = segment[1]
            if (value.length > 1 && value[0] == '-' && value.drop(1).all(Char::isDigit)) {
                value.drop(1).toIntOrNull()
            } else {
                null
            }
        }
        segment.size == 3 && segment[1] == "-n" -> {
            val value = segment[2]
            if (value.isNotEmpty() && value.all(Char::isDigit)) value.toIntOrNull() else null
        }
        else -> null
    }

    fun expandTilde(arg: String, home: String = DEFAULT_HOME): String = when {
        arg == "~" -> home
        arg.startsWith("~/") -> home.trimEnd('/') + arg.removePrefix("~")
        else -> arg
    }
}