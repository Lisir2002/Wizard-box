package com.wizard.wmb.core.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Code Mode 脚本首写准确率支持：零 LLM 往返的本地预检、中文标点容错、工具参数别名容错与纠错建议。
 *
 * 全部纯字符串/JSON 逻辑，不引入额外依赖；字符串与注释内容原样保留，绝不污染 SQL 或正文。
 */
internal object CodeScriptSupport {

    private val META_HELPERS = setOf("call", "try", "data", "batch", "sleep")

    /** 字符串外的中文全角标点/弯引号转 ASCII，避免中文输入法顺手写入导致 Rhino SyntaxError */
    fun normalizePunctuationOutsideStrings(code: String): String = transformScan(code, strip=false)

    /** 把字符串与注释内容替换为空格（保留换行以维持行号），只用于静态扫描，绝不参与执行 */
    fun codeOnlyView(code: String): String = transformScan(code, strip=true)

    private fun transformScan(code: String, strip: Boolean): String {
        val out = StringBuilder(code.length)
        // 模式栈：0=代码，1=单引号串，2=双引号串，3=模板串，4=行注释，5=块注释；>=10 表示模板内 ${} 表达式（10+花括号深度）
        val modes = ArrayDeque<Int>().apply { addLast(0) }
        // 与栈中 mode 1/2 一一对应的闭合引号：ASCII 引号只由同名 ASCII 引号闭合，弯引号串只由对应弯引号闭合
        val quoteClosers = ArrayList<Char>()
        var i = 0
        fun blankKeepNl(c: Char): Char = if (c == '\n') '\n' else ' '
        while (i < code.length) {
            val mode = modes.last()
            val c = code[i]
            when {
                mode == 1 || mode == 2 -> {
                    if (c == '\\' && i + 1 < code.length) {
                        out.append(if (strip) blankKeepNl(c) else c)
                        val next = code[i + 1]
                        out.append(if (strip) blankKeepNl(next) else next)
                        i += 2
                        continue
                    }
                    val closer = quoteClosers.last()
                    val normalizedQuote = if (mode == 2) '"' else '\''
                    if (c == closer) {
                        quoteClosers.removeAt(quoteClosers.lastIndex)
                        modes.removeLast()
                        out.append(if (strip) ' ' else normalizedQuote)
                    } else {
                        out.append(if (strip) blankKeepNl(c) else c)
                    }
                    i++
                }
                mode == 3 -> {
                    if (c == '\\' && i + 1 < code.length) {
                        out.append(if (strip) blankKeepNl(c) else c)
                        val next = code[i + 1]
                        out.append(if (strip) blankKeepNl(next) else next)
                        i += 2
                    } else if (c == '`') {
                        out.append(if (strip) ' ' else c)
                        modes.removeLast()
                        i++
                    } else if (c == '$' && i + 1 < code.length && code[i + 1] == '{') {
                        if (!strip) out.append("\${")
                        modes.addLast(10)
                        i += 2
                    } else {
                        out.append(if (strip) blankKeepNl(c) else c)
                        i++
                    }
                }
                mode == 4 -> {
                    if (c == '\n') {
                        out.append('\n')
                        modes.removeLast()
                    } else {
                        out.append(if (strip) ' ' else c)
                    }
                    i++
                }
                mode == 5 -> {
                    if (c == '*' && i + 1 < code.length && code[i + 1] == '/') {
                        out.append(if (strip) "  " else "*/")
                        modes.removeLast()
                        i += 2
                    } else {
                        out.append(if (strip) blankKeepNl(c) else c)
                        i++
                    }
                }
                else -> {
                    // 普通代码或模板内表达式（mode >= 10）
                    val inTemplateExpr = mode >= 10
                    when {
                        c == '"' || c == '“' -> {
                            modes.addLast(2)
                            quoteClosers.add(if (c == '“') '”' else '"')
                            out.append(if (strip) ' ' else '"')
                            i++
                        }
                        c == '\'' || c == '‘' -> {
                            modes.addLast(1)
                            quoteClosers.add(if (c == '‘') '’' else '\'')
                            out.append(if (strip) ' ' else '\'')
                            i++
                        }
                        c == '`' -> { modes.addLast(3); out.append(if (strip) ' ' else c); i++ }
                        c == '/' && i + 1 < code.length && code[i + 1] == '/' -> {
                            modes.addLast(4); out.append(if (strip) "  " else "//"); i += 2
                        }
                        c == '/' && i + 1 < code.length && code[i + 1] == '*' -> {
                            modes.addLast(5); out.append(if (strip) "  " else "/*"); i += 2
                        }
                        inTemplateExpr && c == '{' -> { modes[modes.lastIndex] = mode + 1; out.append(c); i++ }
                        inTemplateExpr && c == '}' -> {
                            if (mode == 10) { modes.removeLast(); out.append(if (strip) ' ' else '}') }
                            else { modes[modes.lastIndex] = mode - 1; out.append('}') }
                            i++
                        }
                        strip -> { out.append(c); i++ }
                        else -> {
                            when (c) {
                                '（' -> out.append('(')
                                '）' -> out.append(')')
                                '，' -> out.append(',')
                                '；' -> out.append(';')
                                '：' -> out.append(':')
                                else -> out.append(c)
                            }
                            i++
                        }
                    }
                }
            }
        }
        return out.toString()
    }

    /** 扫描 `tools.xxx(` 形式的不存在工具名（不受字符串/注释干扰） */
    fun findUnknownDotTools(codeOnly: String, validNames: Set<String>): List<String> {
        // 若脚本自己声明了局部变量/参数 tools，跳过预检交给运行时处理
        if (Regex("""\b(?:var|let|const)\s+tools\b|\btools\s*=\s*""").containsMatchIn(codeOnly)) return emptyList()
        val known = validNames + META_HELPERS
        return Regex("""\btools\s*\.\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*\(""").findAll(codeOnly)
            .map { it.groupValues[1] }
            .filterNot { it in known }
            .distinct()
            .toList()
    }

    /** 高置信度的不兼容语法/Node API 本地预检，直接给出可替换写法 */
    fun preflightUnsupportedHint(codeOnly: String): String? {
        if (Regex("""(?m)^\s*import\s+""").containsMatchIn(codeOnly) || Regex("""\brequire\s*\(""").containsMatchIn(codeOnly)) {
            return "沙箱是单文件纯同步 JS，不支持 import / require 模块导入（不要引入 Node 模块）。所有能力直接调用 tools.工具名({...})；" +
                "文件读写用 tools.read_file / tools.write_file，HTTP/网页用 tools.web_fetch 或 tools.shell({command:'curl ...'})。" +
                "把这段代码放到本脚本顶层直接执行即可。"
        }
        if (Regex("""\bfetch\s*\(""").containsMatchIn(codeOnly) || Regex("""\bXMLHttpRequest\s*\(|\bnew\s+XMLHttpRequest\b""").containsMatchIn(codeOnly)) {
            return "沙箱不支持 fetch / XMLHttpRequest。抓取网页或接口用 tools.web_fetch({url:...})（不支持需自行处理时用 tools.shell({command:'curl ...'})）。"
        }
        if (Regex("""\bnew\s+Promise\s*\(""").containsMatchIn(codeOnly)) {
            return "沙箱是纯同步 JS，不支持 Promise 异步回调，工具调用本身就是同步返回的：直接写 var r = tools.工具名({...}); 然后使用 r 即可；" +
                "需要等几秒（比如等后台服务启动）直接调用同步的 tools.sleep(毫秒)（或 sleep(毫秒)），例如 tools.sleep(2000)。"
        }
        if (Regex("""\bsetTimeout\s*\(|\bsetInterval\s*\(""").containsMatchIn(codeOnly)) {
            return "沙箱不支持 setTimeout / setInterval 异步定时器：需要等待请直接调用同步的 tools.sleep(毫秒)（或 sleep(毫秒)），例如 tools.sleep(2000)。"
        }
        return null
    }

    fun unknownToolsPreflightMessage(unknown: List<String>, allNames: Collection<String>): String {
        val sb = StringBuilder()
        sb.append("脚本未执行（本地预检发现未知工具名，已阻止脚本执行到一半才报错）。没有名为 ")
        sb.append(unknown.joinToString("、") { "「" + it + "」" })
        sb.append(" 的工具。")
        unknown.forEach { u ->
            val guesses = candidatesByDistance(u, allNames, maxDist = 4).take(2)
            if (guesses.isNotEmpty()) {
                sb.append("\n「").append(u).append("」 你是不是想用：").append(guesses.joinToString(" 或 ") { "tools." + it })
            }
        }
        sb.append("\n全部可用工具名：").append(allNames.sorted().joinToString(" "))
        sb.append("\n辅助函数：tools.call(名,参数)、tools.try(名,参数 或 函数)、tools.data(名,参数)、tools.batch(数组)、tools.sleep(毫秒)。若工具名存在变量里请用 tools.call(变量, {参数})。")
        return sb.toString()
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }

    private val KNOWN_MISNAMES = mapOf(
        "apk_install" to listOf("apk_tool"),
        "apk_add" to listOf("apk_tool"),
        "apk" to listOf("apk_tool"),
        "exec" to listOf("shell"),
        "exec_command" to listOf("shell"),
        "run_command" to listOf("shell"),
        "bash" to listOf("shell"),
        "terminal" to listOf("shell"),
        "read" to listOf("read_file"),
        "write" to listOf("write_file"),
    )

    private fun commonPrefixLen(a: String, b: String): Int {
        var i = 0
        while (i < a.length && i < b.length && a[i] == b[i]) i++
        return i
    }

    private fun candidatesByDistance(name: String, candidates: Collection<String>, maxDist: Int): List<String> {
        val lower = name.lowercase()
        val scored = mutableListOf<Pair<String, Int>>()
        for (cand in candidates) {
            val lc = cand.lowercase()
            val prefix = commonPrefixLen(lower, lc)
            val dist = levenshtein(lower, lc)
            val qualifies = dist <= maxDist || lc.contains(lower) || lower.contains(lc) || (prefix >= 4 && prefix >= minOf(lower.length, lc.length) / 2)
            if (qualifies) scored.add(cand to (dist - prefix.coerceAtMost(6) / 2))
        }
        KNOWN_MISNAMES[lower]?.forEach { hint ->
            if (hint in candidates && scored.none { it.first == hint }) scored.add(hint to -1)
        }
        return scored.sortedWith(compareBy({ it.second }, { it.first.length })).map { it.first }.distinct()
    }

    /** 工具参数别名容错：只在 schema 确实有目标字段且别名本身不是合法字段时映射，避免误伤 */
    fun applyArgAliases(props: JSONObject?, args: JSONObject): JSONObject {
        if (props == null) return args
        val aliases = linkedMapOf<String, List<String>>()
        if (props.has("command")) aliases["command"] = listOf("cmd", "script")
        if (props.has("packages")) aliases["packages"] = listOf("package", "pkg", "pkgs")
        if (props.has("path")) aliases["path"] = listOf("file_path", "filepath", "filename")
        if (props.has("url")) aliases["url"] = listOf("link", "uri")
        if (props.has("query")) aliases["query"] = listOf("q", "keyword", "keywords")
        if (props.has("content") && !props.has("text")) aliases["content"] = listOf("text", "contents", "body")
        if (props.has("old_string")) aliases["old_string"] = listOf("old_str", "old_text")
        if (props.has("new_string")) aliases["new_string"] = listOf("new_str", "new_text")
        if (props.has("action")) aliases["action"] = listOf("mode")
        for ((target, fromList) in aliases) {
            if (props.has(target) && args.opt(target)?.let { it != JSONObject.NULL && it.toString().isNotBlank() } != true) {
                val found = fromList.firstOrNull { alias ->
                    !props.has(alias) && args.has(alias) && args.opt(alias) != null && args.opt(alias) != JSONObject.NULL
                }
                if (found != null) {
                    args.put(target, args.opt(found))
                    args.remove(found)
                }
            }
        }
        return args
    }

    /** 支持 tools.shell("ls -la") 简写：当工具 schema 只有一个必填 string 参数时自动包成对象 */
    fun primaryStringParam(props: JSONObject?, required: JSONArray?): String? {
        if (required == null || required.length() != 1) return null
        val key = required.optString(0).trim()
        if (key.isEmpty() || props == null || !props.has(key)) return null
        val type = props.optJSONObject(key)?.optString("type").orEmpty()
        return if (type.isEmpty() || type == "string") key else null
    }

    /**
     * 针对模型常见 JS 笔误的保守自动修复（只在 Rhino 编译期语法错误、尚未执行任何代码时调用）：
     * - `function foo {` / `function {` 缺少参数括号 → `function foo() {` / `function() {`；
     * - `{ a: 1 b: 2 }` 同一行属性缺逗号，或换行后的下一行属性前少了逗号 → 补一个逗号。
     * 其余语法错误返回 null，由调用方回显行号、源码行和修复提示交模型自行改写。
     */
    fun repairSyntaxError(code: String, rawErrorText: String, zeroBasedErrorLine: Int): String? {
        val lines = code.split('\n').toMutableList()
        if (lines.isEmpty()) return null
        val lineIdx = zeroBasedErrorLine.coerceIn(0, lines.lastIndex)
        var changed = false
        when {
            rawErrorText.contains("missing ( before function parameters") -> {
                val line = lines[lineIdx]
                val codeOnlyLine = codeOnlyView(line)
                val regex = Regex("""\bfunction(?:\s+[A-Za-z_$][A-Za-z0-9_$]*)?\s*\{""")
                val match = regex.find(line)
                val codeMatch = regex.find(codeOnlyLine)
                if (match != null && codeMatch != null && match.range == codeMatch.range) {
                    val head = match.value.trimEnd().removeSuffix("{").trimEnd()
                    val replacement = head + "() {"
                    lines[lineIdx] = line.substring(0, match.range.first) + replacement + line.substring(match.range.last + 1)
                    changed = true
                }
            }
            rawErrorText.contains("missing } after property list") -> {
                val line = lines[lineIdx]
                // 同一行：属性值后直接跟下一个属性键，例如 {a: 1 b: 2} / {action: "write" items: []}
                val inline = Regex("""(["'}\)\]]|[A-Za-z0-9_$])([ \t]+)([A-Za-z_$][A-Za-z0-9_$]*|"[^"]+"|'[^']+')(\s*:)""")
                val match = inline.find(line)
                if (match != null) {
                    val g = match.groupValues
                    lines[lineIdx] = line.substring(0, match.range.first) + g[1] + "," + g[2] + g[3] + g[4] + line.substring(match.range.last + 1)
                    changed = true
                } else {
                    // 跨行：当前报错行是下一个属性键，上一非空行是缺逗号的值结尾
                    val keyRegex = Regex("""^\s*(?:[A-Za-z_$][A-Za-z0-9_$]*|"[^"]+"|'[^']+')\s*:""")
                    if (keyRegex.containsMatchIn(line)) {
                        var prevIdx = lineIdx - 1
                        while (prevIdx >= 0 && lines[prevIdx].isBlank()) prevIdx--
                        if (prevIdx >= 0) {
                            val prev = lines[prevIdx]
                            val trimmed = prev.trimEnd()
                            if (prev.contains("//").not() && trimmed.isNotEmpty()) {
                                val last = trimmed.last()
                                val endsValue = last.isLetterOrDigit() || last == '"' || last == '\'' ||
                                    last == '}' || last == ']' || last == ')'
                                val head = trimmed.trimStart()
                                val badTail = head.endsWith("{") || head.endsWith(",") || head.endsWith("(") ||
                                    head.endsWith("[") || head.endsWith(":") || head.endsWith("=")
                                if (endsValue && !badTail) {
                                    lines[prevIdx] = prev + ","
                                    changed = true
                                }
                            }
                        }
                    }
                }
            }
        }
        return if (changed) lines.joinToString("\n") else null
    }

    /** Rhino 报错附加具体行号、出错源码行与可执行的修复提示 */
    fun formatFailureMessage(rawErrorText: String, lineNumberInWrapped: Int, lineSource: String?, scriptLines: List<String>): String {
        val userLine = (lineNumberInWrapped - 1).coerceAtLeast(1)
        val codeLine = (lineSource?.takeIf { it.isNotBlank() } ?: scriptLines.getOrNull(userLine - 1)).orEmpty().trim()
        val sb = StringBuilder("脚本执行失败：").append(rawErrorText.take(500))
        if (lineNumberInWrapped > 1) {
            sb.append("\n位置：第 ").append(userLine).append(" 行")
            if (codeLine.isNotEmpty()) sb.append("：").append(codeLine.take(180))
        }
        val msg = rawErrorText
        when {
            msg.contains("missing ( before function parameters") -> {
                sb.append("\n修复提示：function 声明缺少参数括号，必须写成 `function 名称(参数) { ... }`（匿名函数写 `function() { ... }`），不能省略 ()；也不要使用 TypeScript 泛型 <T>。")
            }
            msg.contains("missing } after property list") -> {
                sb.append("\n修复提示：对象字面量缺少右花括号 }，或两个属性之间缺少逗号；请检查该行附近每个 `key: value` 之间是否有逗号、括号是否成对。")
            }
            msg.contains("missing ) after formal parameters") -> {
                sb.append("\n修复提示：函数参数列表不合法；Rhino 不支持默认参数（如 a = 1）和 TypeScript 类型标注（如 a: string），请改成普通参数列表。")
            }
            msg.contains("missing ; before statement") -> {
                sb.append("\n修复提示：检查该行是否有未闭合的字符串/括号，或使用了沙箱不支持的 async/await、TypeScript 语法；沙箱只支持纯同步 ES6 子集。")
            }
            msg.contains("SyntaxError") || msg.contains("syntax error") || msg.contains("EvaluatorException") -> {
                sb.append("\n修复提示：沙箱支持同步 ES6 JS（var/let/const、箭头函数、模板字符串均可用），但不支持 TS 类型标注（如 :string）、import/require、JSX 标签和对象里多余的注释外分隔符。请检查该行引号、反引号模板字符串与括号/逗号配对。")
            }
            msg.contains("is not defined") -> {
                val name = Regex(""""([^"]+)" is not defined""").find(msg)?.groupValues?.get(1)
                if (name != null && name in listOf("fetch", "require", "Promise", "XMLHttpRequest", "process", "Buffer", "setTimeout", "setInterval")) {
                    sb.append("\n修复提示：不要调用浏览器/Node 全局 API；网络用 tools.web_fetch 或 tools.shell(curl)，文件用 read_file/write_file；需要等待用同步 sleep(毫秒)。")
                } else {
                    sb.append("\n修复提示：检查变量名拼写与声明顺序；调用工具写 tools.工具名({参数})（或直接 工具名({参数})），动态工具名用 tools.call(变量, {参数})。")
                }
            }
            msg.contains("is not a function") -> {
                sb.append("\n修复提示：检查调用的函数/工具名是否正确（tools.xxx 必须是已注册工具名，数组/字符串方法名是否拼错）。可先用 code_search 核对工具名。")
            }
        }
        return sb.toString()
    }
}
