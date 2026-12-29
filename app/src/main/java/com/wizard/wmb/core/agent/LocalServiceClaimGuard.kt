package com.wizard.wmb.core.agent

/**
 * 最终答复里「本地服务已启动/已可访问」类断言的真实性守卫。
 *
 * 模型有时没有调用任何工具（或工具已失败）就直接输出「服务已重启完成 / 监听 8080 / 接口返回 200」，
 * 用户实际访问却打不开。这里在最终答复落定前抽取声称的服务信号，交给容器里真实探测：
 * - HTTP 端口/URL 用 wget 实际请求；
 * - MariaDB 用进程与 mariadb-admin ping 检查。
 * 探测不通过时由对话循环拒绝该最终答复并反馈给模型继续修复，避免把未验证的成功结论交付给用户。
 */
object LocalServiceClaimGuard {

    data class ServiceClaim(
        val ports: List<Int>,
        val urls: List<String>,
        val checkHttp: Boolean,
        val checkMariadb: Boolean,
        val matchedSignals: List<String>,
        /** 声称服务可用但没有给出具体端口/URL：改为探测虚拟机内实际监听端口，不硬编码 8080 */
        val discoverHttp: Boolean = false,
        /** 回复中面向手机宿主的访问地址（不包含明确标注为仅 VM 内访问的地址） */
        val hostUrls: List<String> = emptyList(),
    )

    data class ProbeResult(
        val ok: Boolean,
        val detail: String,
        val rawOutput: String,
    )

    private val LOCAL_SUBJECT = Regex(
        """(?i)(php\d*|mariadb|mysqld|mysql|nginx|apache|web\s*服务|本地服务|后台服务|服务状态|服务(?!器)|网站|网页|接口|api|端口|localhost|127\.0\.0\.1|0\.0\.0\.0|https?://)""",
    )

    private val POSITIVE_CLAIM = Regex(
        """(已重启|重启完成|重启成功|已重新启动|已启动|启动成功|已恢复|恢复正常|运行中|保持运行|正在运行|运行正常|正常监听|无需重启|无需启动|返回\s*(?:HTTP\s*)?200|→\s*200|->\s*200|HTTP\s*200|状态[:：]\s*(?:✅|正常)|一切正常|(?:服务|网站|网页|站点|接口|api|端口|数据库|应用|后台|php\d*|nginx|mariadb|mysql)[^。\n]{0,10}(?:一切)?(?<!不)正常|访问正常|正常访问|访问成功|正常打开|连接正常|响应正常|可访问|可以访问|能访问|可打开|可以打开|能打开|即可访问|即可打开|就能访问|就能打开)""",
    )

    /** 只有明确给出监听地址/端口的句子才算运行声明；配置说明里的「配置为监听端口 8080」不算 */
    private val LISTEN_CLAIM = Regex(
        """(监听\s*(?:0\.0\.0\.0|127\.0\.0\.1|localhost)(?::\d{2,5})?|(?:新进程|PID)\s*\d*\s*监听\s*:?\d{2,5})""",
        RegexOption.IGNORE_CASE,
    )

    /** 「已就绪」可能只是在说命令/工具列表已就绪，只有紧挨着服务或数据库主语时才当作服务成功声明 */
    private val READY_CLAIM = Regex("已就绪")
    private val READY_SUBJECT = Regex(
        """(?i)(mariadb|mysqld|mysql|postgres|php\d*|php-fpm|nginx|apache|数据库|服务|网站|网页|接口|端口|localhost|127\.0\.0\.1)\s*$""",
    )

    /** 强成功信号：即使同一句里出现「无法访问」等负向词，也仍然认为它在宣称服务可用 */
    private val STRONG_POSITIVE = Regex(
        """(已重启|重启完成|重启成功|保持运行|运行中|→\s*200|->\s*200|返回\s*(?:HTTP\s*)?200|HTTP\s*200|监听\s*0\.0\.0\.0)""",
    )

    private val NEGATIVE = Regex(
        """(未启动|没有启动|没启动|未运行|没有运行|未监听|启动失败|启动后退出|无法访问|不能访问|不可访问|无法打开|不能打开|打不开|访问不了|不可达|连接失败|未能启动|已停止|被杀|退出了|不正常|未恢复|尚未恢复|没有恢复)""",
    )

    /** 尚未发生或条件性的未来表述，不是当前状态结论 */
    private val PROSPECTIVE = Regex(
        """(?:启动后|重启后|部署后|安装后|配置后|完成后|修复后|之后|稍后|随后|将来|届时)""",
    )

    /** 明确限定只在虚拟机/容器内部访问的句子，不能当作手机宿主访问地址 */
    private val INTERNAL_CONTEXT = Regex(
        """(?i)(?:VM\s*内|虚拟机\s*(?:内|里|内部)|容器内|guest\s*内|内部访问|本机内部|仅虚拟机|仅在虚拟机|仅容器)""",
    )

    /** 手机端访问语境：与 VM 内访问区分，用于提取需要宿主侧真实探测的地址 */
    private val PHONE_CONTEXT = Regex(
        """(?:手机|宿主|外部访问|访问地址|浏览器)""",
    )

    /** 配置清单/文件说明语境：仅在只有弱成功词时跳过，避免把「配置为…状态：正常」当成运行声明 */
    private val CONFIG_CONTEXT = Regex(
        """(?i)(配置|已安装|安装包|系统镜像|目录|路径|参数|字段|示例|说明|文档|脚本|默认|挂载|端口映射|映射|启动参数|命令)""",
    )

    private val URL_REGEX = Regex(
        """https?://(?:127\.0\.0\.1|localhost|0\.0\.0\.0)(?::\d{2,5})?(?:/[^\s`"'<>）)，,。；;]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private val PORT_REGEX = Regex(
        """(?:127\.0\.0\.1|localhost|0\.0\.0\.0|端口\s*[:：]?)\s*:?\s*(\d{2,5})|:(\d{4,5})\b""",
    )

    private val PHP_SIGNAL = Regex("""(?i)(php\d*|php-fpm|nginx|apache|网站|网页|站点|web\s*服务|本地服务|首页|8080|http://)""")

    /** 只在弱成功词时跳过配置说明的控制模式 */
    private val WEAK_ONLY_CLAIM = Regex("""^(状态[:：]\s*(?:✅|正常)|已就绪|无需重启|无需启动|正常监听)$""")

    /** 虚拟机/容器自身服务不是本地 Web 服务，除非同句明确出现 PHP/数据库/URL 等线索 */
    private val NON_WEB_SERVICE_CONTEXT = Regex(
        """(?i)(容器服务|虚拟机服务|qemu\s*服务|linux\s*服务|系统服务|wmb-agent|agent\s*服务)""",
    )

    /**
     * 手机系统/硬件与网络功能的状态结论（蓝牙、Wi-Fi、ADB、VPN 等）不是本地 Web 服务声明。
     * 只有同句明确出现 PHP/数据库/URL 等 Web 线索时才仍按服务声明处理。
     */
    private val DEVICE_NON_WEB_CONTEXT = Regex(
        """(?i)(蓝牙|bluetooth|wi-?fi|wlan|无线调试|无线网络|无线连接|adb|usb\s*调试|开发者选项|设备控制|nfc|定位|gps|热点|移动数据|蜂窝|飞行模式|电池|电量|充电|屏幕|亮度|音量|震动|铃声|传感器|摄像头|麦克风|指纹|人脸|锁屏|桌面|输入法|通知栏|vpn|代理|隧道|clash|mihomo|内核|节点|订阅|登录状态|流量)""",
    )

    /** 仅用于整段回复主语的窄集合：明确是手机系统/网络功能，不用「内核、节点、代理、屏幕」等易与 Web 服务描述重叠的词 */
    private val DEVICE_TOPIC_ONLY = Regex(
        """(?i)(蓝牙|bluetooth|wi-?fi|wlan|无线调试|无线网络|无线连接|adb|usb\s*调试|开发者选项|设备控制|nfc|\bgps\b|定位服务|位置信息|个人热点|移动数据|蜂窝|飞行模式|电池|电量|充电|震动|铃声|传感器|摄像头|麦克风|指纹|人脸识别|锁屏|输入法|vpn|clash|mihomo)""",
    )

    /** 整段回复出现这些线索时仍按本地 Web/数据库服务声明正常校验，不因设备词早退 */
    private val EXPLICIT_LOCAL_WEB_SIGNAL = Regex(
        """(?i)(php\d*|php-fpm|mariadb|mysqld|mysql|nginx|apache|web\s*服务|本地服务|后台服务|服务器|网站|网页|站点|接口|\bapi\b|端口|localhost|127\.0\.0\.1|0\.0\.0\.0|https?://|数据库)""",
    )

    private val MARIADB_SIGNAL = Regex("""(?i)(mariadb|mysqld|mysql|数据库)""")

    /** 去掉代码块与行内代码，配置内容/命令输出里的字样不当作对用户的自然语言结论 */
    private fun stripCode(text: String): String = buildString {
        var inFence = false
        text.lineSequence().forEach { line ->
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                append('\n')
            } else if (!inFence) {
                append(line).append('\n')
            }
        }
    }.replace(Regex("`[^`]*`"), " ")

    private fun extractUrls(text: String): List<String> =
        URL_REGEX.findAll(text)
            .map { match ->
                match.value.trimEnd('`', '.', ',', '，', '。', ';', '；', '）', ')', ']', '}', '"', '\'')
                    .replace("://0.0.0.0", "://127.0.0.1")
                    .replace("://localhost", "://127.0.0.1")
            }
            .filter { it.length > "http://".length + 3 }
            .toList()

    private fun extractPorts(text: String): List<Int> {
        val result = LinkedHashSet<Int>()
        extractUrls(text).forEach { url ->
            Regex("""127\.0\.0\.1:(\d{2,5})""").find(url)?.groupValues?.get(1)?.toIntOrNull()?.let { result += it }
        }
        PORT_REGEX.findAll(text).forEach { match ->
            val raw = (match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: match.groupValues.getOrNull(2))?.toIntOrNull()
            if (raw != null && raw in 1..65535 && raw !in 1900..2100) result += raw
        }
        return result.toList()
    }

    /** 把回复拆成按行/分句的声明单元：只从含有本地服务主语且带成功断言的分句里提取结论 */
    private fun claimUnits(text: String): List<String> =
        // ASCII 问号/逗号只在后跟空白时分句，避免切断 URL 查询参数（如 ?action=prizes）
        stripCode(text).split(Regex("""[\n。！？；，]+|[!?;,]+(?=\s)"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    fun analyze(reply: String): ServiceClaim? {
        val text = reply.trim()
        if (text.isEmpty()) return null
        // 整段回复只围绕蓝牙/Wi-Fi/ADB/VPN 等设备或网络功能展开时，普通「服务正常」不是本地 Web 服务声明；
        // 避免分句把「当前蓝牙状态：正常，服务运行中」拆开后漏掉上下文造成误判。
        // 用窄主语集合 + 排除一切明确 Web/数据库线索，避免漏掉「服务已启动，内核正常」或「Nginx 反向代理服务」这类真声明。
        if (DEVICE_TOPIC_ONLY.containsMatchIn(text) &&
            !URL_REGEX.containsMatchIn(text) &&
            !EXPLICIT_LOCAL_WEB_SIGNAL.containsMatchIn(text)
        ) {
            return null
        }

        val allSignals = mutableListOf<String>()
        val allUrls = LinkedHashSet<String>()
        val allPorts = LinkedHashSet<Int>()
        var checkMariadb = false
        var httpSpecific = false
        var genericService = false

        for (unit in claimUnits(text)) {
            if (!LOCAL_SUBJECT.containsMatchIn(unit)) continue
            val positives = POSITIVE_CLAIM.findAll(unit).map { it.value }.toMutableList()
            LISTEN_CLAIM.findAll(unit).forEach { positives.add(it.value) }
            READY_CLAIM.findAll(unit).forEach { match ->
                val start = (match.range.first - 12).coerceAtLeast(0)
                val prefix = unit.substring(start, match.range.first)
                if (READY_SUBJECT.containsMatchIn(prefix)) positives.add(match.value)
            }
            if (positives.isEmpty()) continue
            val strong = STRONG_POSITIVE.containsMatchIn(unit) || LISTEN_CLAIM.containsMatchIn(unit)
            if (NEGATIVE.containsMatchIn(unit) && !strong) continue
            // 「重启后即可访问」「部署后服务正常」是未来/条件表述，不是当前状态结论
            if (PROSPECTIVE.containsMatchIn(unit) && !strong) continue

            val unitUrls = extractUrls(unit)
            val unitPorts = extractPorts(unit)
            val unitMaria = MARIADB_SIGNAL.containsMatchIn(unit)
            val unitHttp = PHP_SIGNAL.containsMatchIn(unit) || unitUrls.isNotEmpty() ||
                unitPorts.any { it != 3306 && it != 5432 }
            if (DEVICE_NON_WEB_CONTEXT.containsMatchIn(unit) &&
                !unitMaria && unitUrls.isEmpty() && !PHP_SIGNAL.containsMatchIn(unit)
            ) continue
            if (NON_WEB_SERVICE_CONTEXT.containsMatchIn(unit) && !unitMaria && !unitHttp) continue

            // 配置清单（配置文件/目录/端口映射）里仅有「状态正常/已就绪/正常监听」等弱词时不当作运行结论；
            // 「已启动/已重启/运行中/返回 200」等明确运行断言仍然会触发真实探测。
            val onlyWeak = positives.all { WEAK_ONLY_CLAIM.matches(it.trim()) }
            if (CONFIG_CONTEXT.containsMatchIn(unit) && onlyWeak) continue

            allSignals += positives
            if (unitMaria) checkMariadb = true
            if (unitUrls.isNotEmpty()) allUrls += unitUrls
            allPorts += unitPorts
            if (unitHttp) {
                httpSpecific = true
            } else if (!unitMaria) {
                // 「服务已重启完成」这类没点明具体类型的成功结论按本地 Web 服务验证
                genericService = true
            }
        }

        if (allSignals.isEmpty()) return null
        val checkHttp = httpSpecific || genericService
        // 访问地址常与「已启动」写在同一段但被逗号拆成独立分句（如「服务已启动，访问地址 http://...」），
        // 对非负向分句补扫一次本机 URL，避免漏掉用户实际会点开的手机映射地址。
        if (checkHttp) {
            claimUnits(text)
                .filter { !NEGATIVE.containsMatchIn(it) }
                .flatMap { extractUrls(it) }
                .forEach { allUrls += it }
        }
        val ports = LinkedHashSet(allPorts)
        val urls = LinkedHashSet(allUrls)

        // 没有具体端口但声称 PHP/网站/服务可用：不硬编码 8080（nginx/默认 http 是 80，php -S 常是 8080/8000），
        // 有端口就按端口探测；完全没有端口时交给探测脚本动态发现虚拟机内真实 TCP 监听端口。
        var discoverHttp = false
        if (checkHttp && urls.isEmpty()) {
            val httpPorts = ports.filter { it != 3306 && it != 5432 }
            if (httpPorts.isNotEmpty()) {
                httpPorts.forEach { port -> urls += "http://127.0.0.1:$port/" }
            } else {
                discoverHttp = true
            }
        }
        urls.forEach { url ->
            urlDefaultPort(url)?.let { ports += it }
        }
        // 区分「手机宿主可打开的地址」与「仅明确说明在 VM 内访问的地址」：
        // 后者不要求手机宿主端口映射可达，前者必须由宿主侧真实请求验证。
        val internalOnly = LinkedHashSet<String>()
        val phoneMentioned = LinkedHashSet<String>()
        claimUnits(text).filter { !NEGATIVE.containsMatchIn(it) }.forEach { unit ->
            val unitUrls = extractUrls(unit)
            if (unitUrls.isEmpty()) return@forEach
            val internal = INTERNAL_CONTEXT.containsMatchIn(unit)
            val phone = PHONE_CONTEXT.containsMatchIn(unit)
            if (internal && !phone) {
                internalOnly += unitUrls
            } else if (phone) {
                phoneMentioned += unitUrls
            }
        }
        val hostUrls = urls.filter { it !in internalOnly || it in phoneMentioned }

        return ServiceClaim(
            ports = ports.toList(),
            urls = urls.distinct().take(3),
            checkHttp = checkHttp,
            checkMariadb = checkMariadb,
            matchedSignals = allSignals.distinct().take(6),
            discoverHttp = discoverHttp,
            hostUrls = hostUrls.distinct().take(3),
        )
    }

    /** 解析本机 URL 的端口；没有写端口时按协议补默认 80/443 */
    private fun urlDefaultPort(url: String): Int? {
        val explicit = Regex("""^https?://[^/:]+(?::(\d{2,5}))?""").find(url)?.groupValues?.get(1)?.toIntOrNull()
        if (explicit != null && explicit in 1..65535) return explicit
        return if (url.startsWith("https://", ignoreCase = true)) 443 else 80
    }

    /**
     * 回复里可能是「手机访问地址」http://127.0.0.1:<宿主映射端口>/，该端口只在手机宿主侧监听，
     * 在虚拟机内部探测会误判失败。按端口映射规则（hostPort → guestPort）把这类 URL
     * 还原成虚拟机内可探测的地址；非映射端口保持原样。
     */
    fun remapMappedHostUrls(claim: ServiceClaim, hostPortToGuestPort: Map<Int, Int>): ServiceClaim {
        if (claim.urls.isEmpty() || hostPortToGuestPort.isEmpty()) return claim
        var changed = false
        val mapped = claim.urls.map { url ->
            val match = Regex("""^(https?://(?:127\.0\.0\.1|localhost))(:(\d{2,5}))?(/.*)?$""", RegexOption.IGNORE_CASE)
                .find(url) ?: return@map url
            val scheme = if (url.startsWith("https://", ignoreCase = true)) "https" else "http"
            val explicitPort = match.groupValues[3].toIntOrNull()
            val hostPort = explicitPort ?: if (scheme == "https") 443 else 80
            val guestPort = hostPortToGuestPort[hostPort]
            if (guestPort != null && guestPort != hostPort) {
                changed = true
                val host = match.groupValues[1].replace("localhost", "127.0.0.1", ignoreCase = true)
                "$host:$guestPort" + match.groupValues[4]
            } else {
                url
            }
        }.distinct()
        return if (changed) claim.copy(urls = mapped, discoverHttp = false) else claim
    }

    /** 生成容器内真实探测脚本：输出机器可解析的 KEY=值 行 */
    fun buildProbeScript(claim: ServiceClaim): String = buildString {
        appendLine("echo __WMB_SERVICE_PROBE__")
        if (claim.checkMariadb) {
            appendLine("if pidof mariadbd >/dev/null 2>&1 || pidof mysqld >/dev/null 2>&1 || ps 2>/dev/null | grep -qE '[m]ariadbd|[m]ysqld'; then echo MARIADB_PROC=OK; else echo MARIADB_PROC=MISSING; fi")
            appendLine("if mariadb-admin --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1 || mysqladmin --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then echo MARIADB_PING=OK; else echo MARIADB_PING=FAIL; fi")
        }
        if (claim.checkHttp) {
            appendLine("if pidof php85 >/dev/null 2>&1 || pidof php83 >/dev/null 2>&1 || pidof php >/dev/null 2>&1 || pidof php-fpm >/dev/null 2>&1 || pidof php-fpm85 >/dev/null 2>&1 || pidof nginx >/dev/null 2>&1 || ps 2>/dev/null | grep -qE '[p]hp85|[p]hp83|[p]hp -S|[p]hp-fpm|[n]ginx'; then echo HTTP_PROC=OK; else echo HTTP_PROC=MISSING; fi")
            appendLine("probe_http() { if command -v curl >/dev/null 2>&1; then curl -fsS -m 3 -o /dev/null \"\$1\" >/dev/null 2>&1; elif command -v wget >/dev/null 2>&1; then wget -q -T 3 -O /dev/null \"\$1\" >/dev/null 2>&1; else busybox wget -q -T 3 -O /dev/null \"\$1\" >/dev/null 2>&1; fi; }")
            claim.urls.distinct().take(3).forEachIndexed { index, url ->
                val quoted = "'" + url.replace("'", "'\\''") + "'"
                appendLine("if probe_http $quoted; then echo HTTP_OK_$index=$quoted; else echo HTTP_FAIL_$index=$quoted; fi")
            }
            if (claim.discoverHttp) {
                appendLine("discover_http() {")
                appendLine("  seen=' '")
                appendLine("  for f in /proc/net/tcp /proc/net/tcp6; do")
                appendLine("    [ -r \"\$f\" ] || continue")
                appendLine("    while read -r _sl local_addr _rem st _rest; do")
                appendLine("      [ \"\$st\" = \"0A\" ] || continue")
                appendLine("      hport=\"\${local_addr##*:}\"")
                appendLine("      dport=\$(printf '%d' \"0x\$hport\" 2>/dev/null) || continue")
                appendLine("      case \"\$dport\" in 3306|5432|18080) continue;; esac")
                appendLine("      case \"\$seen\" in *\" \$dport \"*) continue;; esac")
                appendLine("      seen=\"\$seen\$dport \"")
                appendLine("      if probe_http \"http://127.0.0.1:\$dport/\"; then echo \"DYN_HTTP_OK=\$dport\"; else echo \"DYN_HTTP_FAIL=\$dport\"; fi")
                appendLine("    done < \"\$f\"")
                appendLine("  done")
                appendLine("}")
                appendLine("discover_http")
            }
        }
    }

    fun parseProbeOutput(claim: ServiceClaim, output: String, exitCode: Int): ProbeResult {
        val clean = output.replace("\r", "").trim()
        if (exitCode == -1 || clean.isBlank()) {
            return ProbeResult(
                ok = false,
                detail = "probe_no_output exit=$exitCode",
                rawOutput = clean,
            )
        }
        val lines = clean.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        fun value(key: String): String? = lines.firstOrNull { it.startsWith(key + "=") }?.substringAfter("=")
        fun has(key: String): Boolean = lines.any { it == key }

        val details = mutableListOf<String>()
        var ok = true
        if (claim.checkMariadb) {
            val procOk = value("MARIADB_PROC") == "OK"
            val pingOk = value("MARIADB_PING") == "OK"
            if (!procOk && !pingOk) ok = false
            details += "mariadb_process=" + (if (procOk) "ok" else "missing") + " mariadb_ping=" + (if (pingOk) "ok" else "fail")
        }
        if (claim.checkHttp) {
            val urls = claim.urls.distinct().take(3)
            val results = urls.mapIndexed { index, url ->
                val passed = value("HTTP_OK_$index")?.isNotBlank() == true
                Triple(url, passed, index)
            }
            val anyPassed = results.any { it.second }
            if (urls.isNotEmpty() && results.none { it.second }) ok = false
            // 声称了多个地址时，只要有一个已宣称的地址失败就说明结论不实（例如首页 200 但 API 打不开）
            if (results.any { !it.second }) ok = false
            val proc = value("HTTP_PROC")
            results.forEach { (url, passed, _) ->
                details += "http $url=" + (if (passed) "ok" else "fail")
            }
            if (claim.discoverHttp) {
                val dynamicOk = lines.filter { it.startsWith("DYN_HTTP_OK=") }.map { it.substringAfter("=") }
                val dynamicFail = lines.filter { it.startsWith("DYN_HTTP_FAIL=") }.map { it.substringAfter("=") }
                if (dynamicOk.isEmpty()) {
                    ok = false
                    details += "http_discover=not_found failed_ports=" + dynamicFail.joinToString(",")
                } else {
                    details += "http_discover=ok ports=" + dynamicOk.joinToString(",")
                }
            }
            details += "web_process=" + when (proc) {
                "OK" -> "ok"
                "MISSING" -> "missing"
                else -> "unknown"
            }
        }
        if (details.isEmpty()) details += "probe_items=0"
        return ProbeResult(ok = ok, detail = details.joinToString("\n"), rawOutput = clean)
    }

    /** 重试耗尽后给用户看的简短结论：把内部 KEY=值 探测诊断转成自然语言，不直接暴露机器输出。 */
    fun userSafeFailureSummary(detail: String): String {
        val mariaFailed = detail.contains("mariadb_") &&
            (detail.contains("missing") || detail.contains("=fail"))
        val httpFailed = (detail.contains("http ") && detail.contains("=fail")) ||
            detail.contains("http_discover=not_found")
        return when {
            mariaFailed && httpFailed -> "实际检查未通过：数据库与本地 Web 服务暂不可用，请检查服务是否已启动。"
            mariaFailed -> "实际检查未通过：MariaDB 暂不可用，请检查数据库进程与连接状态。"
            httpFailed -> "实际检查未通过：未探测到可访问的本地 Web 服务，请检查服务是否已启动并监听端口。"
            else -> "实际检查未通过：本地服务暂不可用，请检查服务状态后重试。"
        }
    }
}
