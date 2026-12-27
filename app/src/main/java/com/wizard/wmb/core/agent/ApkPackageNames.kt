package com.wizard.wmb.core.agent

/**
 * Alpine 包名预纠错、单会话本地索引批量解析与 apk 数据库互斥辅助。
 *
 * 设计原则：
 * - 静态别名表只负责「提议候选名」，是否真实存在于当前软件源完全由 apk 本地索引判定（FOUND/INSTALLED），不盲信映射表；
 * - 一次 shell 会话探测全部候选包名，安装可用项、跳过已装项，不因一个错误包名让整批包回滚；
 * - 容器层用 BusyBox flock（语法 flock FILE PROG ARGS，不支持 -w）+ apk --wait 30 防并发抢数据库锁。
 */
object ApkPackageNames {

    private val VALID_PKG = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")
    private val LOCK_FILE = "/var/tmp/wizard-apk.lock"

    private val aliasMap: Map<String, List<String>> = mapOf(
        "mariadb-server" to listOf("mariadb"),
        "mysqld" to listOf("mariadb"),
        "mysql-server" to listOf("mariadb"),
        "mysql" to listOf("mariadb", "mariadb-client"),
        "mysql-client" to listOf("mariadb-client"),
        "httpd" to listOf("apache2"),
        "apache" to listOf("apache2"),
        "build-essential" to listOf("build-base"),
        "postgresql-server" to listOf("postgresql"),
        "php-cli" to listOf("php83", "php"),
        "php83-cli" to listOf("php83"),
        "php82-cli" to listOf("php82"),
        "php84-cli" to listOf("php84"),
        "php85-cli" to listOf("php85"),
        "php-fpm" to listOf("php83-fpm", "php84-fpm"),
        "php-json" to listOf("php83", "php"),
        "php83-json" to listOf("php83"),
        "php82-json" to listOf("php82"),
        "php84-json" to listOf("php84"),
        "php-mysql" to listOf("php83-mysqli", "php83-pdo_mysql"),
        "php-pdo-mysql" to listOf("php83-pdo_mysql"),
        "php83-pdo-mysql" to listOf("php83-pdo_mysql"),
        "libapache2-mod-php" to listOf("php83-apache2"),
    )

    fun parseTokens(raw: String): List<String> =
        raw.split(Regex("[\\s,，]+")).map { it.trim() }.filter { it.matches(VALID_PKG) }.distinct()

    fun isValidToken(token: String): Boolean = token.matches(VALID_PKG)

    /** 原包名在本地索引不存在时的候选 Alpine 名（按优先级排序，仍需 apk 索引验证存在） */
    fun aliasCandidates(token: String): List<String> {
        val lower = token.lowercase()
        aliasMap[lower]?.let { return it }
        Regex("^php(\\d{2})-cli$").find(lower)?.let { return listOf("php" + it.groupValues[1]) }
        Regex("^php(\\d{2})-json$").find(lower)?.let { return listOf("php" + it.groupValues[1]) }
        Regex("^php(\\d{2})-pdo-mysql$").find(lower)?.let { return listOf("php${it.groupValues[1]}-pdo_mysql") }
        return emptyList()
    }

    private fun searchStem(token: String): String {
        val cleaned = token.lowercase().substringBefore('-').replace(Regex("\\d+$"), "")
        val stem = if (cleaned.length >= 2) cleaned else token.lowercase().substringBefore('-')
        return if (VALID_PKG.matches(stem)) stem else token.lowercase()
    }

    /**
     * 生成单个 POSIX sh 会话脚本：探测所有请求包与候选别名的 INSTALLED / FOUND / MISSING 状态，
     * 并为请求包各给出本地索引中相近的最多 5 个真实包名建议。模板用 § 代表 shell 的 $。
     */
    fun buildResolutionScript(requested: List<String>): String {
        val cleanRequested = requested.filter { VALID_PKG.matches(it) }
        require(cleanRequested.isNotEmpty()) { "requested 不能为空" }
        val candidates = linkedSetOf<String>()
        cleanRequested.forEach { t ->
            candidates.add(t)
            candidates.addAll(aliasCandidates(t))
        }
        val safeCandidates = candidates.filter { VALID_PKG.matches(it) }.joinToString(" ")
        val reqList = cleanRequested.joinToString(" ")
        val reqStems = cleanRequested.associate { it to searchStem(it) }
        val script = """
            cache_files=$(ls -A /var/cache/apk 2>/dev/null || true)
            if [ -z "§cache_files" ]; then
              apk --no-progress --wait 30 update >/dev/null 2>&1 || true
            fi
            echo '## STATE'
            for b in $safeCandidates; do
              if apk info -e "§b" >/dev/null 2>&1; then
                echo "INSTALLED:§b"
              elif v=$(apk --no-progress search -q -x "§b" 2>/dev/null | head -n 1) && [ -n "§v" ]; then
                echo "FOUND:§b"
              else
                echo "MISSING:§b"
              fi
            done
            echo '## SUGGEST'
            for t in $reqList; do
              case "§t" in
${cleanRequested.joinToString("\n") { "                $it) stem=${reqStems[it]} ;;" }}
              esac
              s=$(apk --no-progress search -q "§stem" 2>/dev/null | head -n 5 | tr '\n' ' ')
              echo "SUGGEST:§t:§s"
            done
        """.trimIndent()
        return script.replace('§', '$')
    }

    data class DroppedPackage(val requested: String, val suggestions: List<String>)

    data class Resolution(
        val alreadyInstalled: List<String>,
        val toInstall: List<String>,
        val mappings: List<Pair<String, String>>,
        val dropped: List<DroppedPackage>,
    )

    fun parseResolution(output: String, requested: List<String>): Resolution {
        val installed = mutableSetOf<String>()
        val found = mutableSetOf<String>()
        val suggestions = mutableMapOf<String, List<String>>()
        output.lines().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("INSTALLED:") -> installed.add(line.removePrefix("INSTALLED:").trim())
                line.startsWith("FOUND:") -> found.add(line.removePrefix("FOUND:").trim())
                line.startsWith("SUGGEST:") -> {
                    val body = line.removePrefix("SUGGEST:")
                    val idx = body.indexOf(':')
                    if (idx > 0) {
                        val orig = body.substring(0, idx).trim()
                        val list = body.substring(idx + 1).trim().split(Regex("\\s+"))
                            .filter { it.matches(VALID_PKG) }.take(5)
                        suggestions[orig] = list
                    }
                }
            }
        }
        val already = LinkedHashSet<String>()
        val toInstall = LinkedHashSet<String>()
        val mappings = mutableListOf<Pair<String, String>>()
        val dropped = mutableListOf<DroppedPackage>()
        val invalidRequested = mutableListOf<String>()

        for (t in requested) {
            if (!VALID_PKG.matches(t)) {
                invalidRequested.add(t)
                continue
            }
            if (t in installed) {
                already.add(t)
                continue
            }
            val cands = listOf(t) + aliasCandidates(t)
            var resolved = false
            for (c in cands) {
                when {
                    c in found -> {
                        toInstall.add(c)
                        if (c != t) mappings.add(t to c)
                        resolved = true
                        break
                    }
                    c in installed -> {
                        already.add(c)
                        if (c != t) mappings.add(t to c)
                        resolved = true
                        break
                    }
                }
            }
            if (!resolved) {
                val sugg = (suggestions[t].orEmpty() + aliasCandidates(t)).distinct()
                    .filter { it !in already && it !in toInstall }.take(4)
                dropped.add(DroppedPackage(t, sugg))
            }
        }
        dropped.addAll(invalidRequested.map { DroppedPackage(it, emptyList()) })
        return Resolution(already.toList(), toInstall.toList(), mappings, dropped)
    }

    /** 识别 shell 命令里是否会修改/更新 apk 数据库（用于宿主串行锁，避免误判纯文本命令也只会多一次串行，不影响正确性） */
    fun containsApkMutation(command: String): Boolean {
        val mutationRegex = Regex("""\bapk\s+(?:--[A-Za-z0-9=_-]+\s+)*?(?:add|del|fix|update|upgrade)\b""")
        return mutationRegex.containsMatchIn(command)
    }

    /** 用容器内 BusyBox flock 包裹命令（阻塞等锁，跨前台 shell、后台 job 与并行协程统一互斥） */
    fun wrapWithFlock(command: String, timeoutSec: Int = 240): String {
        val trimmed = command.trim()
        if (trimmed.startsWith("flock ") && trimmed.contains(LOCK_FILE)) return trimmed
        val escaped = "'" + trimmed.replace("'", "'\\''") + "'"
        return "flock $LOCK_FILE /bin/sh -c $escaped"
    }
}
