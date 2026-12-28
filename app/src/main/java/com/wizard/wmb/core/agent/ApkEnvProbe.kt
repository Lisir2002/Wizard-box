package com.wizard.wmb.core.agent

/**
 * 一次容器会话完成环境与运行时快检的脚本构造和紧凑结果排版。
 *
 * 性能设计：在 proot（PROOT_NO_SECCOMP=1 纯 ptrace 路径翻译）下，真跑 mariadbd(23MB)/php83(8.4MB)
 * 的 --version 或逐个起 pidof / apk info / timeout / head 子进程都要承担昂贵的 fork/exec 与动态库加载。
 * 因此快检脚本只使用 shell 内建能力：版本号一次从 /lib/apk/db/installed 文本读入内存，命令路径用内建
 * command -v 探测，不执行任何被查程序的 --version。进程检查由宿主侧按应用 UID 读 /proc 合并提供
 * （proot 内有意不绑宿主 /proc 以防 /proc/self/root 暴露宿主路径，安全边界保持不变）。
 */
object ApkEnvProbe {

    private val baseCommands = listOf(
        "php", "php85", "php83", "php-fpm", "php-fpm85", "php-fpm83", "composer",
        "mariadbd", "mariadb", "mysql", "psql", "sqlite3",
        "python3", "pip3", "node", "npm", "nginx", "httpd", "apache2",
        "git", "curl", "wget", "gcc", "g++", "make", "cmake", "go", "java", "javac",
    )

    private val aliasExpansions = mapOf(
        "php" to listOf("php", "php85", "php83", "php-fpm", "php-fpm85", "php-fpm83", "composer"),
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

    /** 快检关注的服务进程名前缀 */
    private val watchedServicePrefixes = listOf(
        "mariadbd", "mysqld", "postgres", "nginx", "httpd", "apache2", "php-fpm",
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

    /**
     * 宿主侧按 Android 应用独立 UID 扫描 /proc，找出本应用容器内正在运行的服务进程。
     * 只读 status 的 Uid 行与 comm 文件，零 fork/exec，毫秒级完成，无需在 guest 里绑定 /proc。
     */
    fun probeHostServiceProcesses(procRoot: java.io.File = java.io.File("/proc"), appUid: Int? = null): List<String> {
        val uid = appUid ?: runCatching { android.os.Process.myUid() }.getOrNull() ?: return emptyList()
        return runCatching {
            val dirs = procRoot.listFiles { f -> f.isDirectory && f.name.all { it.isDigit() } } ?: return emptyList()
            val byName = linkedMapOf<String, MutableList<String>>()
            dirs.forEach { dir ->
                runCatching {
                    val status = java.io.File(dir, "status")
                    val firstLineUid = status.useLines { lines ->
                        lines.firstOrNull { it.startsWith("Uid:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
                    } ?: return@forEach
                    if (firstLineUid != uid) return@forEach
                    val comm = java.io.File(dir, "comm").readText().trim()
                    if (comm.isEmpty()) return@forEach
                    if (watchedServicePrefixes.none { comm.startsWith(it) }) return@forEach
                    byName.getOrPut(comm) { mutableListOf() }.add(dir.name)
                }
            }
            byName.entries.sortedBy { it.key }.map { (name, ids) -> "$name(pid ${ids.sorted().joinToString("、")})" }
        }.getOrDefault(emptyList())
    }

    /** 生成纯 POSIX sh 快检脚本；模板用 § 代表 shell 的 $，避免 Kotlin 字符串模板误解析，命令名全部白名单校验 */
    fun buildScript(filterTokens: List<String>): String {
        val validName = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")
        val cleanTokens = filterTokens.filter { it.matches(validName) }
        val commands = selectCommands(cleanTokens)
        val pkgBlock = if (cleanTokens.isNotEmpty()) {
            """
            echo '## PKGS'
            for pkg in ${cleanTokens.joinToString(" ")}; do
              hit=""
              for mode in exact main prefix; do
                for entry in §PKGLIST; do
                  name=§{entry%%:*}
                  case "§mode" in
                    exact) [ "§name" = "§pkg" ] || continue ;;
                    main) case "§name" in "§pkg"[0-9]*) case "§name" in *-*) continue ;; esac ;; *) continue ;; esac ;;
                    prefix) case "§name" in "§pkg"-*) ;; *) continue ;; esac ;;
                  esac
                  hit="§entry"
                  break
                done
                [ -n "§hit" ] && break
              done
              if [ -n "§hit" ]; then
                n=§{hit%%:*}; v=§{hit#*:}
                printf 'PKG_OK %s | %s-%s\n' "§pkg" "§n" "§v"
              else
                printf 'PKG_NO %s\n' "§pkg"
              fi
            done
            """.trimIndent()
        } else ""

        val script = """
            PKGLIST=""
            apkg=""
            if [ -r /lib/apk/db/installed ]; then
              while IFS= read -r ln; do
                case "§ln" in
                  P:*) apkg="§{ln#P:}" ;;
                  V:*) if [ -n "§apkg" ]; then PKGLIST="§PKGLIST§apkg:§{ln#V:} "; apkg=""; fi ;;
                esac
              done < /lib/apk/db/installed
            fi
            lookup_pkg_ver() {
              VER_OUT=""
              want="§1"
              for e in §PKGLIST; do
                n=§{e%%:*}
                if [ "§n" = "§want" ]; then VER_OUT=§{e#*:}; return 0; fi
              done
              for e in §PKGLIST; do
                n=§{e%%:*}
                case "§n" in "§want"[0-9]*) case "§n" in *-*) ;; *) VER_OUT=§{e#*:}; return 0 ;; esac ;; esac
              done
              for e in §PKGLIST; do
                n=§{e%%:*}
                case "§n" in "§want"-*) VER_OUT=§{e#*:}; return 0 ;; esac
              done
              return 0
            }
            lookup_cmd_ver() {
              VER_OUT=""
              case "§1" in
                mariadbd|mysqld) lookup_pkg_ver mariadb ;;
                mysql|mariadb) lookup_pkg_ver mariadb-client; [ -z "§VER_OUT" ] && lookup_pkg_ver mariadb ;;
                mysqladmin|mariadb-admin) lookup_pkg_ver mariadb-client ;;
                php|php-cli) lookup_pkg_ver php ;;
                php-fpm83|php-fpm84|php-fpm85) lookup_pkg_ver "php§{1#php-fpm}" ;;
                php-fpm) lookup_pkg_ver php ;;
                python|python3) lookup_pkg_ver python3 ;;
                *) lookup_pkg_ver "§1" ;;
              esac
            }
            echo '## OS'
            if [ -r /etc/os-release ]; then . /etc/os-release 2>/dev/null; fi
            printf '%s
' "§{PRETTY_NAME:-Alpine Linux}"
            echo '## ARCH'
            printf 'ARCH '
            uname -m 2>/dev/null || echo unknown
            echo '## REPOS'
            if [ -r /etc/apk/repositories ]; then
              while IFS= read -r ln; do
                case "§ln" in
                  ''|'#'*) ;;
                  *) printf '%s ' "§ln" ;;
                esac
              done < /etc/apk/repositories
              printf '
'
            fi
            echo '## DISK'
            stat -f -c 'DISK_STAT total_blocks=%b free_blocks=%f block_size=%S' / 2>/dev/null || echo 'DISK_UNAVAILABLE'
            echo '## CMDS'
            for c in ${commands.joinToString(" ")}; do
              p=""
              rpath="§PATH:"
              while [ -n "§rpath" ]; do
                d="§{rpath%%:*}"
                rpath="§{rpath#*:}"
                [ -n "§d" ] || continue
                if [ -x "§d/§c" ] && [ ! -d "§d/§c" ]; then p="§d/§c"; break; fi
              done
              if [ -n "§p" ]; then
                lookup_cmd_ver "§c"
                if [ -n "§VER_OUT" ]; then
                  printf 'OK %s | %s | 版本 %s
' "§c" "§p" "§VER_OUT"
                else
                  printf 'OK %s | %s | 路径已就绪
' "§c" "§p"
                fi
              else
                printf 'NO %s
' "§c"
              fi
            done
            $pkgBlock
            echo '## PROCS'
            if [ -S /run/mysqld/mysqld.sock ]; then echo 'SOCK_MYSQL READY'; else echo 'SOCK_MYSQL NO'; fi
        """.trimIndent()
        return script.replace('§', '$')
    }

    /** 解析 stat -f 输出的磁盘信息，兼容旧版 df 原始行与不可用占位 */
    private fun formatDiskLine(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return "未知"
        if (text == "DISK_UNAVAILABLE") return "未知"
        if (text.startsWith("DISK_STAT")) {
            val totalBlocks = Regex("total_blocks=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
            val freeBlocks = Regex("free_blocks=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
            val blockSize = Regex("block_size=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
            if (totalBlocks != null && freeBlocks != null && blockSize != null && blockSize > 0) {
                return "可用 " + formatDiskSize(freeBlocks * blockSize) + " / 共 " + formatDiskSize(totalBlocks * blockSize)
            }
            return "未知"
        }
        return text
    }

    private fun formatDiskSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < units.size - 1) {
            value /= 1024.0
            unit++
        }
        return if (unit == 0) bytes.toString() + " B" else String.format(java.util.Locale.US, "%.1f", value) + " " + units[unit]
    }

    /** 把探针原始标记行排成紧凑中文摘要，方便模型直接判断缺什么、是否已运行 */
    fun formatSummary(
        cleanOutput: String,
        hostProcesses: List<String> = emptyList(),
        elapsedMs: Long? = null,
    ): String {
        val sections = linkedMapOf<String, MutableList<String>>()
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
        val okCmdNames = sections["CMDS"].orEmpty().filter { it.startsWith("OK ") }.map {
            it.removePrefix("OK ").substringBefore(" |").trim()
        }
        val pkgOk = sections["PKGS"].orEmpty().filter { it.startsWith("PKG_OK") }.map { line ->
            line.removePrefix("PKG_OK").trim().replace(" | ", " 版本 ")
        }
        val pkgNo = sections["PKGS"].orEmpty().filter { it.startsWith("PKG_NO") }.map { it.removePrefix("PKG_NO").trim() }
        val procGroups = linkedMapOf<String, MutableList<String>>()
        sections["PROCS"].orEmpty().filter { it.startsWith("RUN ") }.forEach { line ->
            val parts = line.removePrefix("RUN ").split("|").map { it.trim() }
            if (parts.size >= 2) procGroups.getOrPut(parts[0]) { mutableListOf() }.add(parts[1])
        }
        val procs = procGroups.map { (name, ids) -> "$name(pid ${ids.joinToString("、")})" } + hostProcesses
        val sockMysql = sections["PROCS"].orEmpty().lastOrNull { it.startsWith("SOCK_MYSQL") }?.endsWith("READY") == true
        val diskLine = formatDiskLine(
            sections["DISK"].orEmpty().lastOrNull { it.startsWith("DISK_STAT") || it.startsWith("DISK_UNAVAILABLE") }
                ?: sections["DISK"].orEmpty().lastOrNull {
                    !it.startsWith("Filesystem") && !it.startsWith("文件系统")
                }.orEmpty(),
        )

        val tips = mutableListOf<String>()
        missing.forEach { m ->
            if (m.any { it.isDigit() }) return@forEach
            val versioned = okCmdNames.filter { ok -> ok.length > m.length && ok.startsWith(m) && ok[m.length].isDigit() }
            if (versioned.isNotEmpty()) {
                tips.add("$m 无同名软链接，但可直接调用已安装的版本化命令：${versioned.joinToString("、")}（不要据此判定未安装）")
            }
        }
        if ("mariadb" in missing && "mariadbd" in okCmdNames) {
            tips.add("MariaDB 服务端 mariadbd 已装，但 mariadb 客户端命令缺失（客户端在 mariadb-client 包）：SQL 建库建表可装 mariadb-client，或用 apk_tool(action:'service', packages:'mariadb') 自动检查/补齐并拉起服务")
        }
        if (procs.isEmpty() && sockMysql) {
            tips.add("MariaDB socket 文件存在但未枚举到 mariadbd 进程（可能是残留 socket），可用 mariadb-admin ping 确认是否真正存活")
        }

        return buildString {
            append("环境快检（单次容器会话完成")
            if (elapsedMs != null) append("，耗时 ").append(String.format(java.util.Locale.US, "%.2f", elapsedMs / 1000.0)).append(" 秒")
            append("）：\n")
            append("- 系统：").append(sections["OS"].orEmpty().joinToString(" / ")).append('\n')
            append("- 软件源：").append(sections["REPOS"].orEmpty().firstOrNull { it.trim().isNotEmpty() }.orEmpty().trim().take(160)).append('\n')
            append("- 磁盘剩余：").append(diskLine).append('\n')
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
            append("- MariaDB/MySQL socket：").append(if (sockMysql) "已就绪 /run/mysqld/mysqld.sock" else "未检测到 socket（未启动或目录不同）")
            if (tips.isNotEmpty()) {
                append("\n- 直接结论提示：\n")
                tips.forEach { append("  * ").append(it).append('\n') }
            }
        }.trimEnd()
    }
}
