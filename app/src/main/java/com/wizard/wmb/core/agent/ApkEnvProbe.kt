package com.wizard.wmb.core.agent

/**
 * 一次容器会话完成环境与运行时快检的脚本构造和紧凑结果排版。
 *
 * 目标：替代模型连开十几次 shell 跑 command -v / apk info -e / pgrep，单次 1–3 秒返回结构化清单。
 */
object ApkEnvProbe {

    private val baseCommands = listOf(
        "php", "php83", "php-fpm", "php-fpm83", "composer",
        "mariadbd", "mariadb", "mysql", "psql", "sqlite3",
        "python3", "pip3", "node", "npm", "nginx", "httpd", "apache2",
        "git", "curl", "wget", "gcc", "g++", "make", "cmake", "go", "java", "javac",
    )

    private val aliasExpansions = mapOf(
        "php" to listOf("php", "php83", "php-fpm", "php-fpm83", "composer"),
        "mariadb" to listOf("mariadbd", "mariadb", "mysql"),
        "mysql" to listOf("mariadbd", "mariadb", "mysql"),
        "postgres" to listOf("psql"),
        "postgresql" to listOf("psql"),
        "apache" to listOf("httpd", "apache2"),
        "httpd" to listOf("httpd", "apache2"),
        "node" to listOf("node", "npm"),
        "npm" to listOf("node", "npm"),
        "python" to listOf("python3", "pip3"),
        "python3" to listOf("python3", "pip3"),
        "pip" to listOf("python3", "pip3"),
        "java" to listOf("java", "javac"),
        "jdk" to listOf("java", "javac"),
        "c++" to listOf("g++", "gcc", "make"),
        "g++" to listOf("g++", "gcc", "make"),
    )

    fun selectCommands(filterTokens: List<String>): List<String> {
        val validName = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")
        val cleanTokens = filterTokens.map { it.trim().lowercase() }.filter { it.matches(validName) }
        if (cleanTokens.isEmpty()) return baseCommands
        val selected = LinkedHashSet<String>()
        cleanTokens.forEach { token ->
            selected.add(token)
            aliasExpansions[token]?.let { selected.addAll(it) }
            baseCommands.forEach { cmd -> if (cmd.contains(token)) selected.add(cmd) }
        }
        return selected.toList()
    }

    /** 生成纯 POSIX sh 脚本；模板用 § 代表 shell 的 $，避免 Kotlin 字符串模板误解析，命令名全部白名单校验 */
    fun buildScript(filterTokens: List<String>): String {
        val validName = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")
        val cleanTokens = filterTokens.filter { it.matches(validName) }
        val commands = selectCommands(cleanTokens)
        val pkgBlock = if (cleanTokens.isNotEmpty()) {
            """
            echo '## PKGS'
            for pkg in ${cleanTokens.joinToString(" ")}; do
              pv=$(apk info -v -e "§pkg" 2>/dev/null | head -n 1)
              if [ -n "§pv" ]; then printf 'PKG_OK %s | %s\n' "§pkg" "§pv"; else printf 'PKG_NO %s\n' "§pkg"; fi
            done
            """.trimIndent()
        } else ""

        val script = """
            echo '## OS'
            (. /etc/os-release 2>/dev/null && echo "§PRETTY_NAME") || uname -sr
            echo "ARCH §(uname -m)"
            echo '## REPOS'
            tr '\n' ' ' < /etc/apk/repositories 2>/dev/null; echo ''
            echo '## DISK'
            df -h / 2>/dev/null | tail -n 1
            echo '## CMDS'
            for c in ${commands.joinToString(" ")}; do
              p=$(command -v "§c" 2>/dev/null || true)
              if [ -n "§p" ]; then
                case "§c" in httpd|apache2) vf=-v ;; *) vf=--version ;; esac
                if command -v timeout >/dev/null 2>&1; then v=$(timeout 3 "§c" "§vf" 2>&1 | head -n 1); else v=$("§c" "§vf" 2>&1 | head -n 1); fi
                printf 'OK %s | %s | %s\n' "§c" "§p" "§v"
              else
                printf 'NO %s\n' "§c"
              fi
            done
            $pkgBlock
            echo '## PROCS'
            found=0
            for proc in mariadbd mysqld postgres nginx httpd apache2 php-fpm83 php-fpm python3 node java; do
              ids=$(pidof "§proc" 2>/dev/null || true)
              if [ -n "§ids" ]; then printf 'RUN %s | %s\n' "§proc" "§ids"; found=1; fi
            done
            if [ "§found" = "0" ]; then echo 'NONE'; fi
            if [ -S /run/mysqld/mysqld.sock ]; then echo 'SOCK_MYSQL READY'; else echo 'SOCK_MYSQL NO'; fi
        """.trimIndent()
        return script.replace('§', '$')
    }

    /** 把探针原始标记行排成紧凑中文摘要，方便模型直接判断缺什么、是否已运行 */
    fun formatSummary(cleanOutput: String): String {
        val sections = mutableMapOf<String, MutableList<String>>()
        var current = ""
        cleanOutput.lines().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("## ")) {
                current = line.removePrefix("## ")
                sections.getOrPut(current) { mutableListOf() }
            } else if (line.isNotEmpty()) {
                sections.getOrPut(current) { mutableListOf() }.add(line)
            }
        }
        val missing = sections["CMDS"].orEmpty().filter { it.startsWith("NO ") }.map { it.removePrefix("NO ").trim() }
        val okCmds = sections["CMDS"].orEmpty().filter { it.startsWith("OK ") }.map { line ->
            val body = line.removePrefix("OK ")
            val parts = body.split("|").map { it.trim() }
            if (parts.size >= 3) "${parts[0]} -> ${parts[1]}（${parts[2].take(60)}）" else body
        }
        val pkgOk = sections["PKGS"].orEmpty().filter { it.startsWith("PKG_OK") }.map { line ->
            line.removePrefix("PKG_OK").trim().replace(" | ", " 版本 ")
        }
        val pkgNo = sections["PKGS"].orEmpty().filter { it.startsWith("PKG_NO") }.map { it.removePrefix("PKG_NO").trim() }
        val procs = sections["PROCS"].orEmpty().filter { it.startsWith("RUN ") }.map { line ->
            val p = line.removePrefix("RUN ").split("|").map { it.trim() }
            "${p[0]}(pid ${p.getOrElse(1) { "" }})"
        }
        val sockMysql = sections["PROCS"].orEmpty().lastOrNull { it.startsWith("SOCK_MYSQL") }?.endsWith("READY") == true

        return buildString {
            append("环境快检（单次容器会话完成）：\n")
            append("- 系统：").append(sections["OS"].orEmpty().joinToString(" / ")).append('\n')
            append("- 软件源：").append(sections["REPOS"].orEmpty().firstOrNull().orEmpty().take(160)).append('\n')
            append("- 磁盘剩余：").append(sections["DISK"].orEmpty().firstOrNull().orEmpty()).append('\n')
            append("- 已找到命令（").append(okCmds.size).append("）：")
            if (okCmds.isEmpty()) {
                append("无\n")
            } else {
                append('\n')
                okCmds.forEach { append("  - ").append(it).append('\n') }
            }
            append("- 未找到命令（").append(missing.size).append("）：").append(if (missing.isEmpty()) "无" else missing.joinToString(", ")).append('\n')
            if (sections["PKGS"] != null) {
                append("- 指定包安装状态：已装 ").append(pkgOk.size).append(" 个")
                if (pkgOk.isNotEmpty()) append("（").append(pkgOk.joinToString("、")).append("）")
                append("；未装 ").append(pkgNo.size).append(" 个")
                if (pkgNo.isNotEmpty()) append("（").append(pkgNo.joinToString("、")).append("）")
                append('\n')
            }
            append("- 运行中服务进程：").append(if (procs.isEmpty()) "未检测到 mariadbd/postgres/nginx 等服务进程" else procs.joinToString("、")).append('\n')
            append("- MariaDB/MySQL socket：").append(if (sockMysql) "已就绪 /run/mysqld/mysqld.sock" else "未检测到 socket（未启动或目录不同）").append('\n')
        }.trimEnd()
    }
}
