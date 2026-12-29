package com.wizard.wmb.linux.adb

import org.json.JSONObject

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

object AdbProtocol {
    /** 这些命令中的主机与端口必须由受控解析产生，避免模型/用户输入拼进 shell。 */
    private val SAFE_HOST = Regex("^[A-Za-z0-9._:%\\[\\]-]+$")
    private val SAFE_SERIAL = Regex("^[A-Za-z0-9._:%\\[\\]-]+$")
    private val PAIR_CODE = Regex("^\\d{6}$")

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
        "rm -f /root/.adb/adbkey /root/.adb/adbkey.pub /root/.adb/adb_usb.ini /root/.android/adbkey /root/.android/adbkey.pub"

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
