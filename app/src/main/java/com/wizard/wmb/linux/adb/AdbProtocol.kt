package com.wizard.wmb.linux.adb

import org.json.JSONObject
import com.wizard.wmb.util.Base64Codec

/** 本机无线调试服务端点（NSD 发现或手动端口）。 */
data class AdbEndpoint(val host: String, val port: Int) {
    val address: String get() = if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
}

/** `adb devices -l` 中的一项。 */
data class AdbDeviceEntry(
    val serial: String,
    val state: String,
    val model: String = "",
    val product: String = "",
    val device: String = "",
    val transportId: String = "",
)

/** 无线调试连接后的本机设备信息。 */
data class AdbDeviceInfo(
    val manufacturer: String = "",
    val brand: String = "",
    val model: String = "",
    val device: String = "",
    val deviceName: String = "",
    val androidVersion: String = "",
    val sdk: String = "",
    val securityPatch: String = "",
    val abi: String = "",
    val resolution: String = "",
    val densityDpi: Int = 0,
    val batteryLevel: Int = -1,
    val batteryStatus: String = "",
    val batteryTemperatureC: Double = Double.NaN,
) {
    fun displayName(): String {
        val maker = manufacturer.trim()
        val m = model.trim()
        return when {
            m.isEmpty() -> deviceName.ifBlank { "本机设备" }
            maker.isNotEmpty() && !m.startsWith(maker, ignoreCase = true) -> "$maker $m"
            else -> m
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("displayName", displayName())
        .put("manufacturer", manufacturer)
        .put("brand", brand)
        .put("model", model)
        .put("device", device)
        .put("deviceName", deviceName)
        .put("androidVersion", androidVersion)
        .put("sdk", sdk)
        .put("securityPatch", securityPatch)
        .put("abi", abi)
        .put("resolution", resolution)
        .put("densityDpi", densityDpi)
        .put("batteryLevel", batteryLevel)
        .put("batteryStatus", batteryStatus)
        .put("batteryTemperatureC", if (batteryTemperatureC.isNaN()) 25.0 else batteryTemperatureC)

    fun render(): String = buildString {
        appendLine("设备：${displayName()}")
        if (deviceName.isNotBlank() && deviceName != "null") appendLine("设备名：$deviceName")
        appendLine("厂商/型号：${manufacturer.ifBlank { "未知" }} / ${model.ifBlank { "未知" }}")
        if (brand.isNotBlank()) appendLine("品牌：$brand")
        if (device.isNotBlank()) appendLine("代号：$device")
        appendLine("Android：${androidVersion.ifBlank { "未知" }}（SDK ${sdk.ifBlank { "未知" }}）")
        if (securityPatch.isNotBlank()) appendLine("安全补丁：$securityPatch")
        appendLine("ABI：${abi.ifBlank { "未知" }}")
        appendLine("屏幕：${resolution.ifBlank { "未知" }}${if (densityDpi > 0) "，${densityDpi} dpi" else ""}")
        if (batteryLevel >= 0) {
            appendLine("电量：${batteryLevel}%${if (batteryStatus.isBlank()) "" else "（$batteryStatus）"}")
        }
        if (!batteryTemperatureC.isNaN()) appendLine("电池温度：${"%.1f".format(batteryTemperatureC)}°C")
    }.trim()
}

/** 截图命令的文本回执：退出码、写入字节数与 adb 错误摘要。 */
data class ScreenCaptureStatus(
    val exitCode: Int?,
    val bytes: Long,
    val error: String,
)

/** 本机输入法状态快照（默认输入法、已启用与已安装输入法组件）。 */
data class AdbImeInfo(
    val defaultIme: String?,
    val enabled: List<String>,
    val all: List<String>,
) {
    val defaultIsWizard: Boolean get() = AdbProtocol.isWizardImeComponent(defaultIme)
    val wizardInstalled: Boolean get() = all.any { AdbProtocol.isWizardImeComponent(it) }
    val wizardEnabled: Boolean get() = enabled.any { AdbProtocol.isWizardImeComponent(it) }

    /** 可用于恢复的系统输入法：已启用优先，其次全部已安装；都排除内置自动化输入法。 */
    fun fallbackSystemIme(): String? =
        (enabled.asSequence() + all.asSequence()).firstOrNull { !AdbProtocol.isWizardImeComponent(it) }

    fun render(): String = buildString {
        val cur = defaultIme?.takeIf { it.isNotBlank() }
        append("默认输入法：")
        if (cur == null) {
            append("未设置（null，系统没有可用的默认输入法）")
        } else {
            append(cur)
            if (AdbProtocol.isWizardImeComponent(cur)) append("（内置 Wizard 自动化输入法）")
        }
        append('\n')
        append("内置 Wizard 自动化输入法：")
        append("已安装=${if (wizardInstalled) "是" else "否"}，")
        append("已启用=${if (wizardEnabled) "是" else "否"}，")
        append("当前默认=${if (defaultIsWizard) "是" else "否"}").append('\n')
        append("已启用输入法（${enabled.size} 个）")
        if (enabled.isEmpty()) append("：无")
        append('\n')
        enabled.forEach { append("  - ").append(it).append('\n') }
        if (all.isNotEmpty() && all != enabled) {
            append("已安装输入法（${all.size} 个）：\n")
            all.forEach { append("  - ").append(it).append('\n') }
        }
        append("说明：input_text 的 method=auto 会结合默认输入法选择方式——ASCII 且无需覆盖/编辑器动作走 ADB 直接输入；" +
            "中文等非 ASCII、replace=true、editor_action 或默认输入法为内置输入法时走内置输入法（临时切换并等待输入连接，结束后恢复系统原输入法；失败时 ASCII 自动回退直接输入）。")
    }.trim()
}

/** 系统无障碍设置读取结果（enabled_accessibility_services / accessibility_enabled）。 */
data class AdbAccessibilitySettings(
    val enabledServices: String?,
    val accessibilityEnabled: Boolean,
)

object AdbProtocol {
    /** 这些命令中的主机与端口必须由受控解析产生，避免模型/用户输入拼进 shell。 */
    private val SAFE_HOST = Regex("^[A-Za-z0-9._:%\\[\\]-]+$")
    private val SAFE_SERIAL = Regex("^[A-Za-z0-9._:%\\[\\]-]+$")
    private val PAIR_CODE = Regex("^\\d{6}$")
    private val SAFE_GUEST_PATH = Regex("^/[A-Za-z0-9._/-]+$")
    private val SAFE_IME_COMPONENT = Regex("^[A-Za-z0-9._/-]+$")
    private val SAFE_TOKEN = Regex("^[A-Za-z0-9_-]{8,128}$")
    private val SAFE_BASE64 = Regex("^[A-Za-z0-9+/=]+$")

    /** 单引号包裹一个 shell 参数；用于把固定脚本或受控文本安全传给 guest/device shell。 */
    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** 通过 guest 内的 adb 执行一段 Android 设备侧 shell 脚本（脚本整体作为单参数传给 `adb shell`）。 */
    fun shellScriptCommand(serial: String, script: String): String {
        require(safeSerial(serial)) { "非法的 adb 设备序列号" }
        return GUEST_PRELUDE + "adb -s $serial shell " + shellQuote(script)
    }

    fun safeHost(host: String): Boolean = host.isNotBlank() && host.length <= 64 && SAFE_HOST.matches(host)
    fun safeSerial(serial: String): Boolean = serial.isNotBlank() && serial.length <= 64 && SAFE_SERIAL.matches(serial)
    fun safePairCode(code: String): Boolean = PAIR_CODE.matches(code)

    /** 从通知栏等入口收到的原始输入中只保留数字并截到 6 位。 */
    fun sanitizePairCode(raw: String?): String =
        raw.orEmpty().filter { it.isDigit() }.take(6)

    /** 严格解析手动端口（1..65535）。 */
    fun parsePort(raw: String): Int? = raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    /**
     * 在 QEMU 虚拟机内执行 adb 的环境前缀。
     * `/root/.adb` 由数据盘持久化，`/root/.android` 指向它以沿用 adb 默认密钥路径。
     */
    const val GUEST_PRELUDE: String =
        "mkdir -p /root/.adb && chmod 700 /root/.adb 2>/dev/null; " +
            "if [ -d /data/private/adb ] && ! grep -q ' /root/.adb ' /proc/mounts 2>/dev/null; then " +
            "[ -s /data/private/adb/adbkey ] || cp -an /root/.adb/adbkey /data/private/adb/ 2>/dev/null || true; " +
            "mount -o bind /data/private/adb /root/.adb 2>/dev/null || true; fi; " +
            "if [ -d /root/.android ] && [ ! -L /root/.android ]; then " +
            "cp -an /root/.android/. /root/.adb/ 2>/dev/null || true; rm -rf /root/.android; fi; " +
            "[ -e /root/.android ] || ln -s /root/.adb /root/.android; " +
            "export HOME=/root ANDROID_USER_HOME=/root/.adb " +
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH; "

    fun shellCommand(args: String): String = GUEST_PRELUDE + "adb " + args

    /** 在调用任何 adb 子命令前确认 guest 内确实存在可执行的 adb。 */
    fun probeCommand(): String = shellCommand("version")

    fun probeSucceeded(output: String): Boolean =
        output.contains("Android Debug Bridge", ignoreCase = true)

    /** 输出/退出码是否表明 guest 缺少 adb（旧版 Linux 环境）。 */
    fun adbUnavailable(exitCode: Int, output: String): Boolean {
        val s = output.lowercase()
        return exitCode == 127 ||
            s.contains("adb: command not found") ||
            s.contains("adb: not found") ||
            (s.contains("/bin/bash") && s.contains("adb") && s.contains("not found"))
    }

    fun devicesCommand(): String = shellCommand("devices -l")

    fun pairCommand(relayPort: Int, code: String): String {
        require(AdbProtocol.safePairCode(code)) { "配对码必须是 6 位数字" }
        return shellCommand("pair 10.0.2.2:$relayPort $code")
    }

    fun connectCommand(relayPort: Int): String = shellCommand("connect 10.0.2.2:$relayPort")

    fun disconnectCommand(serial: String): String {
        require(safeSerial(serial)) { "非法的 adb 设备序列号" }
        return shellCommand("disconnect $serial")
    }

    fun killServerCommand(): String = shellCommand("kill-server")

    fun forgetKeysCommand(): String =
        GUEST_PRELUDE +
            "rm -f /root/.adb/adbkey /root/.adb/adbkey.pub /root/.adb/adbkey.wmb_tmp /root/.adb/adb_usb.ini " +
            "/root/.android/adbkey /root/.android/adbkey.pub; sync 2>/dev/null || true; true"

    /** 读取 guest 内已持久化的 adb 私钥（Base64 传输，仅用于宿主私有备份，不打印/不落日志）。 */
    fun adbKeyExportCommand(): String =
        GUEST_PRELUDE +
            "f=/root/.adb/adbkey; " +
            "if [ -s \"\$f\" ]; then echo __WMB_ADBKEY_BEGIN__; base64 \"\$f\"; echo; echo __WMB_ADBKEY_END__; " +
            "else echo __WMB_ADBKEY_MISSING__; fi; sync 2>/dev/null || true; true"

    /** 把当前 ADB 密钥写入数据盘并落盘，避免应用进程被杀导致刚配对的密钥未刷盘。 */
    fun adbKeySyncCommand(): String = GUEST_PRELUDE + "sync 2>/dev/null || true; true"

    /** 把宿主私有备份的 ADB 私钥恢复到 guest 的持久化密钥目录并落盘。 */
    fun adbKeyRestoreCommand(base64Key: String): String {
        val clean = base64Key.filterNot { it.isWhitespace() }
        require(clean.isNotEmpty() && clean.length <= 64_000 && SAFE_BASE64.matches(clean)) { "非法的 ADB 密钥数据" }
        return GUEST_PRELUDE +
            "umask 077; " +
            "printf '%s' " + shellQuote(clean) + " | base64 -d > /root/.adb/adbkey.wmb_tmp && " +
            "chmod 600 /root/.adb/adbkey.wmb_tmp && mv -f /root/.adb/adbkey.wmb_tmp /root/.adb/adbkey && " +
            "rm -f /root/.adb/adbkey.pub && sync 2>/dev/null; " +
            "if [ -s /root/.adb/adbkey ]; then echo __WMB_ADBKEY_RESTORED__; " +
            "else rm -f /root/.adb/adbkey.wmb_tmp; echo __WMB_ADBKEY_RESTORE_FAILED__; exit 1; fi"
    }

    /**
     * 从 adbKeyExportCommand 的输出里解析出 adb 私钥原始字节。
     * 密钥必须包含 PRIVATE KEY 头且长度合法，避免把错误输出或截断内容当成有效密钥备份。
     */
    fun parseExportedAdbKey(output: String): ByteArray? {
        val begin = "__WMB_ADBKEY_BEGIN__"
        val end = "__WMB_ADBKEY_END__"
        val start = output.indexOf(begin)
        if (start < 0) return null
        val bodyStart = start + begin.length
        val stop = output.indexOf(end, bodyStart)
        if (stop < 0) return null
        val base64 = output.substring(bodyStart, stop).filterNot { it.isWhitespace() }
        if (base64.isEmpty() || base64.length > 64_000 || !SAFE_BASE64.matches(base64)) return null
        val bytes = runCatching { Base64Codec.decode(base64) }.getOrNull() ?: return null
        if (bytes.size < 200 || bytes.size > 32_768) return null
        val text = String(bytes, Charsets.US_ASCII)
        if (!text.contains("PRIVATE KEY")) return null
        return bytes
    }

    /** adb connect 输出是否明确表示手机拒绝了本机密钥（配对授权已失效，重试无法恢复）。 */
    fun connectAuthRejected(output: String): Boolean {
        val s = output.lowercase()
        return s.contains("failed to authenticate") || s.contains("authentication failed") ||
            s.contains("unauthorized")
    }

    const val INFO_SHELL_COMMAND: String =
        "echo __WMB_PROPS__; getprop; " +
            "echo __WMB_NAME__; settings get global device_name 2>/dev/null || true; " +
            "echo __WMB_WM__; wm size 2>/dev/null; wm density 2>/dev/null; " +
            "echo __WMB_BATTERY__; dumpsys battery 2>/dev/null"

    fun infoCommand(serial: String): String {
        require(safeSerial(serial)) { "非法的 adb 设备序列号" }
        // 固定脚本，不含用户输入；按单引号包裹传给 guest adb shell
        return shellCommand("-s $serial shell '" + INFO_SHELL_COMMAND + "'")
    }

    /**
     * 通过 guest adb 抓取当前屏幕 PNG 到 guest 文件（host 通过 9p 工作区读取并转码，不经过文本输出）。
     * 脚本不包含模型输入，只包含受控的 serial 与 guestPath。
     */
    fun screenCaptureCommand(serial: String, guestPath: String): String {
        require(safeSerial(serial)) { "非法的 adb 设备序列号" }
        require(SAFE_GUEST_PATH.matches(guestPath) && !guestPath.contains("..")) { "非法的截图缓存路径" }
        val q = shellQuote(guestPath)
        val dir = shellQuote(guestPath.substringBeforeLast('/', ""))
        return GUEST_PRELUDE +
            "mkdir -p $dir; rm -f $q; " +
            "err=\$( (adb -s $serial exec-out screencap -p > $q) 2>&1 ); rc=\$?; " +
            "sz=\$(wc -c < $q 2>/dev/null || echo 0); " +
            "printf 'SCREEN_RC=%s\\nSCREEN_BYTES=%s\\n' \"\$rc\" \"\$sz\"; " +
            "if [ -n \"\$err\" ]; then printf 'SCREEN_ERR=%s\\n' \"\$(printf '%s' \"\$err\" | tr '\\n' ' ' | cut -c1-240)\"; fi; true"
    }

    fun parseScreenCaptureOutput(output: String): ScreenCaptureStatus {
        val rc = Regex("""(?:^|\n)SCREEN_RC=(-?\d+)""").find(output)?.groupValues?.get(1)?.toIntOrNull()
        val bytes = Regex("""(?:^|\n)SCREEN_BYTES=(\d+)""").find(output)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val err = Regex("""(?:^|\n)SCREEN_ERR=(.*)""").find(output)?.groupValues?.get(1)?.trim().orEmpty()
        return ScreenCaptureStatus(rc, bytes, err)
    }

    fun isPng(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < 8) return false
        val sig = intArrayOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        return sig.indices.all { bytes[it].toInt() and 0xFF == sig[it] }
    }

    fun tapCommand(serial: String, x: Int, y: Int): String {
        require(x >= 0 && y >= 0) { "坐标不能为负数" }
        return shellScriptCommand(serial, "input tap $x $y")
    }

    fun swipeCommand(serial: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
        require(x1 >= 0 && y1 >= 0 && x2 >= 0 && y2 >= 0) { "坐标不能为负数" }
        require(durationMs in 50..5000) { "滑动时长必须在 50..5000 ms" }
        return shellScriptCommand(serial, "input swipe $x1 $y1 $x2 $y2 $durationMs")
    }

    fun longPressCommand(serial: String, x: Int, y: Int, durationMs: Int = 700): String {
        require(x >= 0 && y >= 0) { "坐标不能为负数" }
        require(durationMs in 300..3000) { "长按时长必须在 300..3000 ms" }
        return shellScriptCommand(serial, "input swipe $x $y $x $y $durationMs")
    }

    fun keyEventCommand(serial: String, keyCode: Int): String {
        require(keyCode in 1..300) { "按键码不合法" }
        return shellScriptCommand(serial, "input keyevent $keyCode")
    }

    /** 系统粘贴键（KEYCODE_PASTE = 279）：把当前剪贴板内容交给当前焦点输入框。 */
    fun pasteKeyCommand(serial: String): String = keyEventCommand(serial, ClipboardPastePolicy.KEYCODE_PASTE)

    /**
     * 优先用 Android 11+ 的 `input keycombination` 执行 Ctrl+A 全选后删除；
     * 不支持或被页面拦截时输出 WMB_SELECT_ALL_FAIL，交由长按菜单兜底。
     */
    fun selectAllAndDeleteCommand(serial: String): String {
        val script = "if input keycombination ${ClipboardPastePolicy.KEYCODE_CTRL_LEFT} ${ClipboardPastePolicy.KEYCODE_A} >/dev/null 2>&1; then " +
            "input keyevent ${ClipboardPastePolicy.KEYCODE_DEL} >/dev/null 2>&1; echo WMB_SELECT_ALL_OK; " +
            "else echo WMB_SELECT_ALL_FAIL; fi"
        return shellScriptCommand(serial, script)
    }

    fun parseSelectAllResult(output: String?): Boolean =
        output.orEmpty().lineSequence().any { it.trim() == "WMB_SELECT_ALL_OK" }

    /** 直接文本输入：仅支持可打印 ASCII，空格转为 input 命令约定的 `%s`。 */
    fun inputTextCommand(serial: String, text: String): String {
        require(text.isNotEmpty() && text.all { it.code in 0x20..0x7E } && !text.contains("%s")) {
            "direct 输入仅支持可打印 ASCII，且不能包含 %s"
        }
        val script = "input text " + shellQuote(text.replace(" ", "%s"))
        return shellScriptCommand(serial, script)
    }

    const val UI_DUMP_PATH = "/data/local/tmp/wmb_ui.xml"

    /** 旧版压缩脚本常量（兼容保留）；新流程按 [UI_DUMP_STRATEGIES] 依次尝试完整/压缩 dump。 */
    const val UI_DUMP_SCRIPT: String =
        "rm -f $UI_DUMP_PATH; " +
            "uiautomator dump --compressed $UI_DUMP_PATH >/dev/null 2>&1; " +
            "cat $UI_DUMP_PATH 2>/dev/null; " +
            "rm -f $UI_DUMP_PATH"

    /** 单次 UI dump 策略：完整（非压缩）优先，失败后压缩回退并带延迟重试。 */
    data class UiDumpStrategy(
        val key: String,
        val label: String,
        val compressed: Boolean,
        val delayBeforeMs: Long,
    )

    val UI_DUMP_STRATEGIES: List<UiDumpStrategy> = listOf(
        UiDumpStrategy("full", "完整 dump", compressed = false, delayBeforeMs = 0),
        UiDumpStrategy("compressed", "压缩 dump", compressed = true, delayBeforeMs = 0),
        UiDumpStrategy("full_retry", "完整 dump 重试", compressed = false, delayBeforeMs = 350),
        UiDumpStrategy("compressed_retry", "压缩 dump 重试", compressed = true, delayBeforeMs = 550),
        UiDumpStrategy("compressed_short_retry", "压缩 dump 短间隔重试", compressed = true, delayBeforeMs = 250),
        UiDumpStrategy("full_backoff", "完整 dump 退避重试", compressed = false, delayBeforeMs = 900),
    )

    /**
     * uiautomator dump 脚本：
     * - 输出 DUMP_RC / DUMP_MSG 诊断信息（有些应用动画中会报 could not get idle state）；
     * - dump 文件存在时才 cat 内容，随后清理临时文件。
     */
    fun uiDumpScript(compressed: Boolean, path: String = UI_DUMP_PATH): String {
        require(SAFE_GUEST_PATH.matches(path) && !path.contains("..")) { "非法的 UI dump 路径" }
        val flag = if (compressed) "--compressed " else ""
        return "rm -f $path; out=\$(uiautomator dump $flag$path 2>&1); rc=\$?; " +
            "echo DUMP_RC=\$rc; echo \"DUMP_MSG=\$(printf '%s' \"\$out\" | tr '\\n' ' ' | cut -c1-240)\"; " +
            "if [ -f $path ]; then cat $path 2>/dev/null; fi; rm -f $path; true"
    }

    fun uiDumpCommand(serial: String, compressed: Boolean = true): String =
        shellScriptCommand(serial, uiDumpScript(compressed))

    fun uiDumpCommand(serial: String, strategy: UiDumpStrategy): String =
        uiDumpCommand(serial, strategy.compressed)

    fun parseUiDumpRc(output: String): Int? =
        Regex("""(?:^|\n)DUMP_RC=(-?\d+)""").find(output)?.groupValues?.get(1)?.toIntOrNull()

    /** 提取 dump 失败时的诊断文本（去掉 XML 与 adb 噪声）。 */
    fun parseUiDumpDiagnostic(output: String): String {
        Regex("""(?:^|\n)DUMP_MSG=(.*)""").find(output)?.groupValues?.get(1)?.trim()?.let { if (it.isNotEmpty()) return it }
        val xml = extractUiXml(output)
        val body = if (xml != null) output.replace(xml, "") else output
        return body.lineSequence()
            .map { it.trim() }
            .filter { line ->
                line.isNotEmpty() && !line.startsWith("* daemon") && !line.startsWith("adb server version") &&
                    !line.startsWith("DUMP_RC=") && !line.startsWith("UI hierchary dumped to")
            }
            .joinToString(" ")
            .take(220)
    }

    /** 从 adb 输出里截出 XML 文档；没有完整 hierarchy 时返回 null。 */
    fun extractUiXml(output: String): String? {
        val start = output.indexOf("<hierarchy")
        if (start < 0) return null
        val end = output.indexOf("</hierarchy>", start)
        if (end < 0) return null
        return output.substring(start, end + "</hierarchy>".length)
    }

    // ---- 内置 Wizard 自动化输入法 ----

    const val WIZARD_IME_PACKAGE = "com.wizard.wmb"
    const val WIZARD_IME_COMPONENT = "com.wizard.wmb/com.wizard.wmb.linux.adb.WizardInputMethodService"
    const val WIZARD_IME_RECEIVER_COMPONENT = "com.wizard.wmb/.linux.adb.WizardImeCommandReceiver"
    const val ACTION_IME_INPUT = "com.wizard.wmb.action.IME_INPUT"

    fun isWizardImeComponent(raw: String?): Boolean =
        raw.orEmpty().contains(WIZARD_IME_PACKAGE) && raw.orEmpty().contains("WizardInputMethodService")

    fun currentImeCommand(serial: String): String =
        shellScriptCommand(serial, "settings get secure default_input_method")

    const val IME_INFO_SCRIPT: String =
        "echo __WMB_IME_DEFAULT__; settings get secure default_input_method; " +
            "echo __WMB_IME_ENABLED__; ime list -s; " +
            "echo __WMB_IME_ALL__; ime list -a -s"

    fun imeInfoCommand(serial: String): String = shellScriptCommand(serial, IME_INFO_SCRIPT)

    /** 解析 `settings get secure default_input_method` / `ime list` 的当前输入法组件。 */
    fun parseImeInfo(raw: String): AdbImeInfo {
        fun section(marker: String, next: String?): String {
            val start = raw.indexOf(marker)
            if (start < 0) return ""
            val bodyStart = start + marker.length
            val end = if (next != null) raw.indexOf(next, bodyStart).let { if (it < 0) raw.length else it } else raw.length
            return raw.substring(bodyStart, end)
        }
        val default = parseCurrentIme(section("__WMB_IME_DEFAULT__", "__WMB_IME_ENABLED__"))
        val enabled = parseImeList(section("__WMB_IME_ENABLED__", "__WMB_IME_ALL__"))
        val all = parseImeList(section("__WMB_IME_ALL__", null)).ifEmpty { enabled }
        return AdbImeInfo(defaultIme = default, enabled = enabled.distinct(), all = all.distinct())
    }

    fun parseCurrentIme(output: String): String? {
        val line = output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: return null
        if (line.equals("null", ignoreCase = true)) return null
        val m = Regex("""[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+""").find(line) ?: return null
        return m.value
    }

    fun parseImeList(output: String): List<String> =
        output.lineSequence().mapNotNull { parseCurrentIme(it) }.distinct().toList()

    fun imeListCommand(serial: String): String = shellScriptCommand(serial, "ime list -a -s")

    fun imeEnableCommand(serial: String, component: String = WIZARD_IME_COMPONENT): String {
        require(SAFE_IME_COMPONENT.matches(component)) { "非法的输入法组件名" }
        return shellScriptCommand(serial, "ime enable $component")
    }

    fun imeDisableCommand(serial: String): String =
        shellScriptCommand(serial, "ime disable $WIZARD_IME_COMPONENT")

    fun imeSetCommand(serial: String, component: String = WIZARD_IME_COMPONENT): String {
        require(SAFE_IME_COMPONENT.matches(component)) { "非法的输入法组件名" }
        return shellScriptCommand(serial, "ime set $component")
    }

    /**
     * 通过显式广播把文本/清空标志/编辑器动作交给内置输入法接收器。
     * token 为当前会话随机值，接收器校验不通过会拒绝执行。
     */
    fun imeInputBroadcastCommand(
        serial: String,
        token: String,
        textBase64: String,
        editorActionCode: Int? = null,
        clear: Boolean = false,
    ): String {
        require(SAFE_TOKEN.matches(token)) { "非法的输入法会话令牌" }
        require(textBase64.isEmpty() || SAFE_BASE64.matches(textBase64)) { "非法的输入法文本编码" }
        require(editorActionCode == null || editorActionCode in 0..20) { "非法的编辑器动作" }
        val script = buildString {
            append("am broadcast -a ").append(ACTION_IME_INPUT)
            append(" -n ").append(WIZARD_IME_RECEIVER_COMPONENT)
            append(" --es token ").append(token)
            if (textBase64.isNotEmpty()) append(" --es b64 ").append(textBase64)
            if (editorActionCode != null) append(" --ei action ").append(editorActionCode)
            if (clear) append(" --ez clear true")
        }
        return shellScriptCommand(serial, script)
    }

    /** 解析 `am broadcast` 结果：内置接收器成功时 resultCode=1。 */
    fun parseBroadcastResult(output: String): Boolean =
        Regex("""result=(-?\d+)""").find(output)?.groupValues?.get(1)?.toIntOrNull() == 1

    const val A11Y_SERVICES_MARKER = "__WMB_A11Y_SERVICES__"
    const val A11Y_ENABLED_MARKER = "__WMB_A11Y_ENABLED__"

    private fun accessibilitySettingsScript(
        putServices: String?,
        accessibilityEnabled: Boolean?,
    ): String = buildString {
        if (putServices != null) {
            append("settings put secure enabled_accessibility_services ")
            append(shellQuote(putServices))
            append("; ")
        }
        if (accessibilityEnabled != null) {
            append("settings put secure accessibility_enabled ")
            append(if (accessibilityEnabled) "1" else "0")
            append("; ")
        }
        append("echo ").append(A11Y_SERVICES_MARKER).append("; ")
        append("settings get secure enabled_accessibility_services; ")
        append("echo ").append(A11Y_ENABLED_MARKER).append("; ")
        append("settings get secure accessibility_enabled")
    }

    fun accessibilitySettingsReadCommand(serial: String): String =
        shellScriptCommand(serial, accessibilitySettingsScript(null, null))

    /** 写入 enabled_accessibility_services；[accessibilityEnabled] 为 null 时不触碰该键，避免误关其他服务。 */
    fun accessibilitySettingsWriteCommand(
        serial: String,
        enabledServices: String,
        accessibilityEnabled: Boolean?,
    ): String = shellScriptCommand(serial, accessibilitySettingsScript(enabledServices, accessibilityEnabled))

    fun parseAccessibilitySettingsOutput(output: String): AdbAccessibilitySettings? {
        val servicesIdx = output.indexOf(A11Y_SERVICES_MARKER)
        val enabledIdx = output.indexOf(A11Y_ENABLED_MARKER)
        if (servicesIdx < 0 || enabledIdx < 0 || enabledIdx <= servicesIdx) return null
        fun firstValue(block: String): String? = block.lineSequence()
            .map { it.trim() }
            .firstOrNull { line ->
                line.isNotEmpty() &&
                    !line.startsWith("* daemon") &&
                    !line.startsWith("adb server version")
            }
        val servicesBlock = output.substring(servicesIdx + A11Y_SERVICES_MARKER.length, enabledIdx)
        val enabledBlock = output.substring(enabledIdx + A11Y_ENABLED_MARKER.length)
        val enabledRaw = firstValue(enabledBlock) ?: return null
        val accessibilityEnabled = when (enabledRaw) {
            "1" -> true
            "0" -> false
            else -> return null
        }
        val servicesRaw = firstValue(servicesBlock)
        val enabledServices = servicesRaw?.takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }
        return AdbAccessibilitySettings(enabledServices, accessibilityEnabled)
    }

    const val FOREGROUND_PACKAGE_SCRIPT: String =
        "dumpsys window 2>/dev/null | grep -e mCurrentFocus -e mFocusedApp | head -5; " +
            "dumpsys activity activities 2>/dev/null | grep -e topResumedActivity -e mResumedActivity | head -5"

    fun foregroundPackageCommand(serial: String): String =
        shellScriptCommand(serial, FOREGROUND_PACKAGE_SCRIPT)

    /** 从 dumpsys window/activity 的焦点/顶层 Activity 行解析前台包名；解析失败返回 null。 */
    fun parseForegroundPackage(output: String): String? {
        val pattern = Regex("""([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)/""")
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val relevant = line.contains("mCurrentFocus") ||
                line.contains("mFocusedApp") ||
                line.contains("topResumedActivity") ||
                line.contains("mResumedActivity") ||
                line.contains("mFocusedWindow")
            if (!relevant) continue
            val match = pattern.find(line) ?: continue
            return match.groupValues[1]
        }
        return null
    }

    fun parseDevices(output: String): List<AdbDeviceEntry> {
        val result = ArrayList<AdbDeviceEntry>()
        var inList = false
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("List of devices attached")) {
                inList = true
                continue
            }
            if (!inList || line.isEmpty() || line.startsWith("*")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 2) continue
            var model = ""
            var product = ""
            var device = ""
            var transportId = ""
            for (p in parts.drop(2)) {
                when {
                    p.startsWith("model:") -> model = p.removePrefix("model:")
                    p.startsWith("product:") -> product = p.removePrefix("product:")
                    p.startsWith("device:") -> device = p.removePrefix("device:")
                    p.startsWith("transport_id:") -> transportId = p.removePrefix("transport_id:")
                }
            }
            result += AdbDeviceEntry(parts[0], parts[1], model, product, device, transportId)
        }
        return result
    }

    /** 在 guest 输出中确认配对成功；adb 可能附带守护进程启动提示。 */
    fun pairSucceeded(output: String): Boolean = output.contains("Successfully paired", ignoreCase = true)

    /** `adb connect` 返回成功；失败时 adb 经常仍以退出码 0 返回，因此必须看文本。 */
    fun connectSucceeded(output: String): Boolean {
        val lines = output.lineSequence().map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return lines.any { (it.startsWith("connected to ") || it.startsWith("already connected to ")) && !it.startsWith("failed") }
    }

    fun connectFailed(output: String): Boolean {
        val s = output.lowercase()
        return s.contains("failed to connect") || s.contains("cannot connect") || s.contains("unable to connect") ||
            s.contains("connection refused") || s.contains("failed to authenticate")
    }

    /** 从 `getprop` 完整输出中提取 `[key]: [value]`。 */
    fun parseProps(text: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        val regex = Regex("^\\[([^]]+)]:\\s*\\[(.*)]$")
        for (line in text.lineSequence()) {
            val m = regex.matchEntire(line.trim()) ?: continue
            map[m.groupValues[1]] = m.groupValues[2]
        }
        return map
    }

    /** 解析 infoCommand 的分段输出。 */
    fun parseDeviceInfo(raw: String): AdbDeviceInfo {
        fun section(name: String, next: String?): String {
            val start = raw.indexOf(name)
            if (start < 0) return ""
            val bodyStart = start + name.length
            val end = if (next != null) raw.indexOf(next, bodyStart).let { if (it < 0) raw.length else it } else raw.length
            return raw.substring(bodyStart, end).trim()
        }
        val propsText = section("__WMB_PROPS__", "__WMB_NAME__")
        val nameText = section("__WMB_NAME__", "__WMB_WM__")
        val wmText = section("__WMB_WM__", "__WMB_BATTERY__")
        val batteryText = section("__WMB_BATTERY__", null)
        val props = parseProps(propsText)

        val wmSize = wmText.lineSequence().map { it.trim() }.toList()
        val overrideSize = wmSize.firstOrNull { it.startsWith("Override size:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()
        val physicalSize = wmSize.firstOrNull { it.startsWith("Physical size:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()
        val resolution = overrideSize?.takeIf { it.isNotBlank() } ?: physicalSize.orEmpty()

        val densityOverride = wmSize.firstOrNull { it.startsWith("Override density:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()?.filter { it.isDigit() }?.toIntOrNull()
        val densityPhysical = wmSize.firstOrNull { it.startsWith("Physical density:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()?.filter { it.isDigit() }?.toIntOrNull()
        val density = densityOverride ?: densityPhysical ?: 0

        var batteryLevel = -1
        var batteryStatus = ""
        var temp = Double.NaN
        for (line in batteryText.lineSequence()) {
            val t = line.trim()
            when {
                t.startsWith("level:") -> batteryLevel = t.substringAfter(":").trim().toIntOrNull() ?: batteryLevel
                t.startsWith("status:") -> batteryStatus = when (t.substringAfter(":").trim().toIntOrNull()) {
                    1 -> "未知"
                    2 -> "充电中"
                    3 -> "放电中"
                    4 -> "未充电"
                    5 -> "已充满"
                    else -> ""
                }
                t.startsWith("temperature:") -> temp = t.substringAfter(":").trim().toIntOrNull()?.let { it / 10.0 } ?: Double.NaN
            }
        }
        val deviceName = nameText.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && it != "null" }.orEmpty()

        return AdbDeviceInfo(
            manufacturer = props["ro.product.manufacturer"].orEmpty(),
            brand = props["ro.product.brand"].orEmpty(),
            model = props["ro.product.model"].orEmpty(),
            device = props["ro.product.device"].orEmpty(),
            deviceName = deviceName,
            androidVersion = props["ro.build.version.release"].orEmpty(),
            sdk = props["ro.build.version.sdk"].orEmpty(),
            securityPatch = props["ro.build.version.security_patch"].orEmpty(),
            abi = props["ro.product.cpu.abi"].orEmpty(),
            resolution = resolution,
            densityDpi = density,
            batteryLevel = batteryLevel,
            batteryStatus = batteryStatus,
            batteryTemperatureC = temp,
        )
    }
}
