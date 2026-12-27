package com.wizard.wmb.core.agent

/**
 * apk 输出清洗与失败诊断解析（纯 Kotlin，便于 JVM 单测）。
 *
 * 背景：apk 在 PTY 或 --progress 模式下会输出 ANSI 光标控制序列与 \r 进度条，
 * 新版进度界面甚至只给「N errors」汇总而吞掉逐条 ERROR 详情；叠加尾部截断后模型无法排查。
 */
object ApkOutputSupport {

    private val ANSI_CSI = Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val ANSI_OSC = Regex("\\u001B\\][^\\u0007\\u001B]*(\\u0007|\\u001B\\\\)")
    private val NO_SUCH_PACKAGE = Regex("([A-Za-z0-9][A-Za-z0-9._+-]*)\\s*\\(no such package\\)")
    private val WORLD_REQUIRED_BY = Regex("""world\[([A-Za-z0-9._+-]+)\]""")
    private val SPINNER_ONLY = Regex("""^[\s|/\\\-+#=.\d%]*$""")
    private val APK_PROGRESS_STEP = Regex("""^\(\s*\d+\s*/\s*\d+\s*\)""")
    private val BRACKET_PROGRESS = Regex("""^\[?\s*\d{1,3}%\s*[\]=#-]*\]?$""")

    /** 去掉 ANSI 控制码并把 \r 覆盖式进度行拆成普通行，去掉纯进度条噪声与连续空行，绝不丢弃含 ERROR 的行 */
    fun stripControlCodes(raw: String): String {
        if (raw.isEmpty()) return ""
        val noAnsi = ANSI_CSI.replace(ANSI_OSC.replace(raw, ""), "").replace('\u0008', ' ')
        val lines = noAnsi.replace("\r\n", "\n").replace('\r', '\n')
            .lines()
            .map { it.trim() }
            .filter { line ->
                if (line.isEmpty()) return@filter false
                if (line.contains("ERROR", ignoreCase = true)) return@filter true
                if (SPINNER_ONLY.matches(line) || BRACKET_PROGRESS.matches(line)) return@filter false
                // 去掉 apk 的 `( 12/40) Downloading xxx [34%]` 类逐步进度噪声，保留最终 Installing/汇总说明
                if (APK_PROGRESS_STEP.containsMatchIn(line)) return@filter false
                true
            }
        return lines.joinToString("\n").trim()
    }

    fun errorLines(text: String, maxLines: Int = 20): List<String> =
        text.lines().map { it.trim() }.filter { it.contains("ERROR:") || it.contains("error:") }.distinct().take(maxLines)

    /** 从 apk 的 `pkg (no such package)` 报错里提取不存在/无法选择的包名 */
    fun missingPackageNames(text: String): List<String> =
        NO_SUCH_PACKAGE.findAll(text).map { it.groupValues[1] }.distinct().toList()

    /** 从 `required by: world[pkg]` 提取哪些失败项是被 /etc/apk/world 残留记录拖进来的 */
    fun worldConstrainedPackages(text: String): Set<String> =
        WORLD_REQUIRED_BY.findAll(text).map { it.groupValues[1] }.toSet()

    /** world 行对应的包名键（去掉 >= / <= / = / ~ / @ 等约束后缀），用于与报错包名匹配 */
    fun worldLinePackageKey(line: String): String =
        line.trim().substringBefore(">").substringBefore("<").substringBefore("=").substringBefore("~").substringBefore("@").trim()

    /**
     * 清理 /etc/apk/world 中确认不存在的包名残留；返回 Pair(保留的原始行, 被移除的行)。
     * 保留行原样写回（含版本约束与标签），绝不误删合法 world 条目。
     */
    fun cleanWorldLines(worldLines: List<String>, missingPackageNames: Set<String>): Pair<List<String>, List<String>> {
        val kept = worldLines.filter { worldLinePackageKey(it) !in missingPackageNames }
        val removed = worldLines.filter { worldLinePackageKey(it) in missingPackageNames }
        return kept to removed
    }

    /**
     * 头部 + 尾部保留截断：非零退出的报错详情通常在末尾，只保留开头会把 ERROR 行剪光。
     */
    fun clipHeadTail(body: String, limit: Int, preferTail: Boolean): String {
        val safeLimit = limit.coerceAtLeast(256)
        if (body.length <= safeLimit) return body
        if (!preferTail) return body.take(safeLimit).trimEnd() + "\n\n…（输出已截断）"
        val headLen = (safeLimit * 3) / 10
        val tailLen = safeLimit - headLen - 40
        val head = body.take(headLen).trimEnd()
        val tail = body.takeLast(tailLen.coerceAtLeast(80)).trimStart()
        return "$head\n\n…（中间非关键输出已省略，完整保留末尾报错详情）…\n\n$tail"
    }
}
