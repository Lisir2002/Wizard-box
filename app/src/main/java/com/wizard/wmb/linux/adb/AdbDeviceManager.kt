package com.wizard.wmb.linux.adb

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.linux.runtime.LinuxRuntimeHost
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

/** 设备控制页与模型工具共享的单机无线调试状态。 */
data class AdbDeviceState(
    val supported: Boolean = true,
    val paired: Boolean = false,
    val busy: Boolean = false,
    val action: String? = null,
    val connected: Boolean = false,
    val serial: String? = null,
    val device: AdbDeviceInfo? = null,
    val pairingEndpoint: AdbEndpoint? = null,
    val connectEndpoint: AdbEndpoint? = null,
    val localIpv4: String? = null,
    val message: String? = null,
    val error: String? = null,
)

/**
 * 本机无线调试连接管理：
 * - 宿主持有 NSD 发现与 127.0.0.1 回环中继；
 * - QEMU guest 内的官方 adb 通过 10.0.2.2:中继端口完成配对、连接与设备信息查询；
 * - 私钥保存在数据盘持久化的 /root/.adb 中，不离开应用私有目录。
 */
class AdbDeviceManager(
    context: Context,
    private val runtime: LinuxRuntimeHost,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("wmb_adb_device", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()

    private val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    private val _state = MutableStateFlow(
        AdbDeviceState(
            supported = supported,
            paired = prefs.getBoolean(KEY_PAIRED, false),
            localIpv4 = null,
        ),
    )
    val state: StateFlow<AdbDeviceState> = _state.asStateFlow()

    @Volatile
    private var pageActive = false

    @Volatile
    private var relay: LoopbackTcpRelay? = null

    @Volatile
    private var serial: String? = null

    @Volatile
    private var lastAutoEndpoint: String? = null

    private val discovery = AdbNsdDiscovery(
        appContext,
        onChanged = { pairing, connect -> onDiscoveryChanged(pairing, connect) },
        onError = { msg ->
            if (pageActive) _state.update { it.copy(error = it.error ?: msg) }
        },
    )

    init {
        // 读取一次本机地址用于 UI 提示；调用方随后可再次刷新
        runCatching {
            val locals = discovery.localIpv4Addresses()
            _state.update { it.copy(localIpv4 = locals.firstOrNull()) }
        }
    }

    /** 设备控制页进入：启动 NSD 发现并刷新当前连接状态。 */
    fun onPageOpened() {
        pageActive = true
        if (!supported) return
        runCatching {
            _state.update { it.copy(localIpv4 = discovery.localIpv4Addresses().firstOrNull()) }
        }
        discovery.start()
        scope.launch {
            refreshStatus(silent = true)
        }
    }

    /** 设备控制页离开：不在配对/连接中时停止 NSD 发现，连接本身保持。 */
    fun onPageClosed() {
        pageActive = false
        if (!_state.value.busy) discovery.stop()
    }

    /** 重新开始 NSD 发现，用于用户刚打开无线调试或配对对话框后刷新端点。 */
    fun restartDiscovery() {
        if (!supported) return
        discovery.stop()
        scope.launch {
            delay(350)
            if (pageActive) discovery.start()
        }
    }

    fun openWirelessDebuggingSettings() {
        val intents = listOf(
            Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"),
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        )
        for (intent in intents) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
    }

    private fun onDiscoveryChanged(pairing: AdbEndpoint?, connect: AdbEndpoint?) {
        _state.update {
            it.copy(
                pairingEndpoint = pairing,
                connectEndpoint = connect,
                localIpv4 = discovery.localIpv4Addresses().firstOrNull() ?: it.localIpv4,
            )
        }
        connect?.let { maybeAutoConnect(it) }
    }

    /** 已配对用户重新打开页面或无线调试自动恢复后，发现调试端口即静默重连一次。 */
    private fun maybeAutoConnect(endpoint: AdbEndpoint) {
        val s = _state.value
        if (!pageActive || !s.paired || s.connected || s.busy) return
        if (lastAutoEndpoint == endpoint.address) return
        lastAutoEndpoint = endpoint.address
        scope.launch {
            connectTarget(nsdTarget(endpoint), auto = true)
        }
    }

    private data class Target(val candidates: List<AdbEndpoint>, val label: String)

    private fun nsdTarget(endpoint: AdbEndpoint): Target =
        Target((listOf(endpoint) + localHostTargets(endpoint.port)).distinctBy { it.address }, endpoint.address)

    private fun manualTarget(port: Int): Target {
        val hosts = ArrayList<String>()
        hosts += "127.0.0.1"
        hosts += discovery.localIpv4Addresses()
        val candidates = hosts.distinct().map { AdbEndpoint(it, port) }
        return Target(candidates, "本机端口 $port")
    }

    private fun localHostTargets(port: Int): List<AdbEndpoint> {
        val hosts = LinkedHashSet<String>()
        hosts += "127.0.0.1"
        hosts += discovery.localIpv4Addresses()
        return hosts.map { AdbEndpoint(it, port) }
    }

    /** 刷新连接状态；silent=true 时用于页面首次进入，不覆盖用户正在看的提示。 */
    suspend fun refreshStatus(silent: Boolean = false) {
        if (!supported) return
        opMutex.withLock {
            if (_state.value.busy && silent) return
            _state.update {
                it.copy(busy = true, action = "正在检查连接状态…", error = if (silent) it.error else null)
            }
            try {
                refreshStatusLocked(forceInfo = false)
            } catch (e: Exception) {
                WizardLogger.w("AdbDevice", "刷新状态失败：${e.message}", e)
                _state.update { it.copy(error = "检查连接状态失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
        if (pageActive && _state.value.paired && !_state.value.connected) {
            _state.value.connectEndpoint?.let { maybeAutoConnect(it) }
        }
    }

    private suspend fun refreshStatusLocked(forceInfo: Boolean) {
        val r = runAdb(AdbProtocol.devicesCommand(), 25_000)
        if (r.exitCode != 0) {
            val msg = cleanOutput(r.output).ifBlank { "退出码 ${r.exitCode}" }
            if (r.exitCode == 127) {
                _state.update { it.copy(error = msg, connected = false) }
            } else {
                _state.update { it.copy(error = "读取 adb 设备列表失败：$msg", connected = false) }
            }
            return
        }
        val entries = AdbProtocol.parseDevices(r.output)
        val currentSerial = serial
        val entry = currentSerial?.let { s -> entries.firstOrNull { it.serial == s } }
        val activeRelay = relay
        if (activeRelay == null || entry == null) {
            // 中继端口已不存在或 adb server 已丢失连接：清理旧中继并标记未连接
            if (activeRelay != null && currentSerial != null) {
                runCatching { runAdb(AdbProtocol.disconnectCommand(currentSerial), 8_000) }
            }
            closeRelay()
            serial = null
            _state.update {
                it.copy(connected = false, serial = null, device = null)
            }
            return
        }
        when (entry.state) {
            "device" -> {
                _state.update { it.copy(connected = true, serial = currentSerial, error = null) }
                if (forceInfo || _state.value.device == null) queryInfoLocked(currentSerial)
            }
            "unauthorized" -> {
                _state.update {
                    it.copy(
                        connected = false,
                        serial = currentSerial,
                        error = "已连上调试端口，但等待手机授权：请查看手机上的「允许调试」弹窗并点击允许，然后点“刷新状态”",
                    )
                }
            }
            "offline" -> {
                _state.update {
                    it.copy(connected = false, serial = currentSerial, error = "设备处于 offline 状态，请点“断开”后重新连接")
                }
            }
            else -> {
                _state.update { it.copy(connected = false, serial = currentSerial, error = "设备状态：${entry.state}") }
            }
        }
    }

    /** 配对码配对：发现配对端口 → guest adb pair → 自动发现调试端口并连接。 */
    suspend fun pair(code: String, manualPairPort: Int? = null, manualConnectPort: Int? = null) {
        if (!supported) {
            _state.update { it.copy(error = "需要 Android 11 及以上系统才支持无线调试配对") }
            return
        }
        val trimmed = code.trim()
        if (!AdbProtocol.safePairCode(trimmed)) {
            _state.update { it.copy(error = "配对码应为 6 位数字") }
            return
        }
        opMutex.withLock {
            if (_state.value.busy) return
            _state.update { it.copy(busy = true, action = "正在配对设备…", error = null, message = null) }
            try {
                val endpoint = when {
                    manualPairPort != null -> null
                    _state.value.pairingEndpoint != null -> _state.value.pairingEndpoint
                    else -> null
                }
                val target = when {
                    manualPairPort != null -> Target(localHostTargets(manualPairPort), "本机端口 $manualPairPort")
                    endpoint != null -> nsdTarget(endpoint)
                    else -> {
                        _state.update {
                            it.copy(
                                error = "尚未发现配对服务：请先在系统无线调试页打开「使用配对码配对设备」并保持对话框，等待 1–2 秒；若仍找不到，可在下方填写配对端口。",
                            )
                        }
                        return
                    }
                }
                var pairRelay: LoopbackTcpRelay? = null
                val pairResult = try {
                    pairRelay = LoopbackTcpRelay(target.candidates)
                    runAdb(AdbProtocol.pairCommand(pairRelay.localPort, trimmed), 30_000)
                } catch (e: Exception) {
                    _state.update { it.copy(error = "配对接入失败：${e.message ?: "无法建立本地中继"}") }
                    return
                } finally {
                    runCatching { pairRelay?.close() }
                }
                val pairOutput = cleanOutput(pairResult.output)
                if (pairResult.exitCode != 0 || !AdbProtocol.pairSucceeded(pairOutput)) {
                    val detail = pairOutput.ifBlank { "退出码 ${pairResult.exitCode}" }
                    _state.update { it.copy(error = "配对失败：$detail") }
                    return
                }
                prefs.edit().putBoolean(KEY_PAIRED, true).apply()
                _state.update {
                    it.copy(
                        paired = true,
                        error = null,
                        message = "配对成功，正在查找调试端口并连接…",
                    )
                }
                // 配对服务关闭后，连接服务通常已由系统广播；稍等 NSD 回调拿到最新端口
                var connectEndpoint = _state.value.connectEndpoint
                var connectPort = manualConnectPort
                var waited = 0
                while (connectEndpoint == null && connectPort == null && waited < 12_000) {
                    delay(300)
                    waited += 300
                    connectEndpoint = _state.value.connectEndpoint
                }
                val connectTarget = when {
                    connectEndpoint != null -> nsdTarget(connectEndpoint)
                    connectPort != null -> manualTarget(connectPort)
                    else -> null
                }
                if (connectTarget == null) {
                    _state.update {
                        it.copy(message = "配对成功。暂未发现调试连接端口，请稍候点击“连接设备”，或手动填写调试端口。")
                    }
                    return
                }
                connectTargetLocked(connectTarget)
            } catch (e: Exception) {
                WizardLogger.w("AdbDevice", "配对失败：${e.message}", e)
                _state.update { it.copy(error = "配对失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
    }

    /** 连接已发现或手动指定调试端口。 */
    suspend fun connect(manualConnectPort: Int? = null) {
        if (!supported) {
            _state.update { it.copy(error = "需要 Android 11 及以上系统才支持无线调试") }
            return
        }
        opMutex.withLock {
            if (_state.value.busy) return
            _state.update { it.copy(busy = true, action = "正在连接设备…", error = null, message = null) }
            try {
                val target = when {
                    manualConnectPort != null -> manualTarget(manualConnectPort)
                    _state.value.connectEndpoint != null -> nsdTarget(_state.value.connectEndpoint!!)
                    else -> {
                        _state.update {
                            it.copy(
                                error = "尚未发现调试连接端口：请确认系统无线调试已开启，点“刷新发现”，或手动填写调试端口。",
                            )
                        }
                        return
                    }
                }
                connectTargetLocked(target)
            } catch (e: Exception) {
                WizardLogger.w("AdbDevice", "连接失败：${e.message}", e)
                _state.update { it.copy(error = "连接失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
    }

    private suspend fun connectTarget(target: Target, auto: Boolean) {
        opMutex.withLock {
            if (_state.value.busy || _state.value.connected) return
            if (auto) {
                _state.update { it.copy(busy = true, action = "正在重连已配对设备…") }
            } else {
                _state.update { it.copy(busy = true, action = "正在连接设备…", error = null, message = null) }
            }
            try {
                connectTargetLocked(target)
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        error = if (auto) null else "连接失败：${e.message ?: "未知错误"}",
                        message = if (auto) it.message else it.message,
                    )
                }
            } finally {
                finishAction()
            }
        }
    }

    private suspend fun connectTargetLocked(target: Target) {
        // 连接新端点前先关闭旧中继与旧连接
        val oldSerial = serial
        if (oldSerial != null) runCatching { runAdb(AdbProtocol.disconnectCommand(oldSerial), 6_000) }
        closeRelay()
        serial = null
        val newRelay = LoopbackTcpRelay(target.candidates)
        relay = newRelay
        val newSerial = "10.0.2.2:${newRelay.localPort}"
        serial = newSerial
        val connect = runAdb(AdbProtocol.connectCommand(newRelay.localPort), 30_000)
        val output = cleanOutput(connect.output)
        val looksOk = connect.exitCode == 0 && AdbProtocol.connectSucceeded(output)
        if (!looksOk && AdbProtocol.connectFailed(output)) {
            closeRelay()
            serial = null
            _state.update {
                it.copy(
                    error = "连接 $target.label 失败：${output.ifBlank { "退出码 ${connect.exitCode}" }}",
                )
            }
            return
        }
        if (!looksOk && connect.exitCode != 0) {
            closeRelay()
            serial = null
            _state.update {
                it.copy(error = "连接 $target.label 失败：${output.ifBlank { "退出码 ${connect.exitCode}" }}")
            }
            return
        }
        // adb connect 返回后给 TLS 握手与授权确认一点时间
        var entry: AdbDeviceEntry? = null
        for (attempt in 0 until 8) {
            delay(if (attempt == 0) 350 else 500)
            val list = runAdb(AdbProtocol.devicesCommand(), 15_000)
            entry = AdbProtocol.parseDevices(list.output).firstOrNull { it.serial == newSerial }
            if (entry != null && entry.state != "offline" && entry.state != "connecting") break
        }
        when (entry?.state) {
            "device" -> {
                _state.update {
                    it.copy(
                        connected = true,
                        serial = newSerial,
                        error = null,
                        message = "已连接本机设备",
                        device = null,
                    )
                }
                queryInfoLocked(newSerial)
                _state.update { it.copy(message = null) }
            }
            "unauthorized" -> {
                _state.update {
                    it.copy(
                        connected = false,
                        serial = newSerial,
                        error = "已连上调试端口，但等待手机授权：请查看手机上的「允许调试」弹窗并点击允许，然后点“刷新状态”",
                    )
                }
            }
            else -> {
                closeRelay()
                serial = null
                _state.update {
                    it.copy(
                        connected = false,
                        serial = null,
                        error = if (entry == null && looksOk) {
                            "已建立调试端口中继，但 guest adb 尚未识别到设备（$output）；请点“刷新状态”或重新连接"
                        } else {
                            "连接 $target.label 失败：${output.ifBlank { entry?.state ?: "adb 未识别到设备" }}"
                        },
                    )
                }
            }
        }
    }

    private suspend fun queryInfoLocked(activeSerial: String) {
        val r = runAdb(AdbProtocol.infoCommand(activeSerial), 25_000)
        if (r.exitCode != 0) {
            _state.update {
                it.copy(error = "读取设备信息失败：${cleanOutput(r.output).ifBlank { "退出码 ${r.exitCode}" }}")
            }
            return
        }
        val info = AdbProtocol.parseDeviceInfo(r.output)
        if (info.model.isBlank() && info.androidVersion.isBlank() && info.resolution.isBlank()) {
            _state.update {
                it.copy(error = "读取设备信息失败：adb shell 未返回有效的设备属性")
            }
            return
        }
        _state.update { it.copy(device = info, connected = true, error = null) }
    }

    /** 重新读取已连接设备的型号、系统、分辨率、电量等信息。 */
    suspend fun refreshInfo() {
        if (!supported) return
        opMutex.withLock {
            if (_state.value.busy) return
            val activeSerial = serial ?: _state.value.serial
            if (activeSerial == null || relay == null) {
                refreshStatusLocked(forceInfo = false)
                return
            }
            _state.update { it.copy(busy = true, action = "正在读取设备信息…", error = null) }
            try {
                refreshStatusLocked(forceInfo = true)
            } catch (e: Exception) {
                _state.update { it.copy(error = "读取设备信息失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
    }

    /** 断开当前 adb 连接（保留配对密钥，下次仍可直接连接）。 */
    suspend fun disconnect() {
        if (!supported) return
        opMutex.withLock {
            if (_state.value.busy) return
            _state.update { it.copy(busy = true, action = "正在断开连接…", error = null) }
            try {
                val oldSerial = serial
                if (oldSerial != null) runCatching { runAdb(AdbProtocol.disconnectCommand(oldSerial), 8_000) }
                closeRelay()
                serial = null
                _state.update {
                    it.copy(
                        connected = false,
                        serial = null,
                        device = null,
                        error = null,
                        message = "已断开连接，配对密钥仍保留",
                    )
                }
            } finally {
                finishAction()
            }
        }
    }

    /** 清除本机保存的 ADB 密钥并停止 adb server，之后需要重新配对。 */
    suspend fun forgetAuthorization() {
        if (!supported) return
        opMutex.withLock {
            if (_state.value.busy) return
            _state.update { it.copy(busy = true, action = "正在清除 ADB 授权…", error = null) }
            try {
                val oldSerial = serial
                if (oldSerial != null) runCatching { runAdb(AdbProtocol.disconnectCommand(oldSerial), 6_000) }
                closeRelay()
                serial = null
                runCatching { runAdb(AdbProtocol.killServerCommand(), 8_000) }
                runAdb(AdbProtocol.forgetKeysCommand(), 10_000)
                prefs.edit().putBoolean(KEY_PAIRED, false).apply()
                lastAutoEndpoint = null
                _state.update {
                    it.copy(
                        paired = false,
                        connected = false,
                        serial = null,
                        device = null,
                        error = null,
                        message = "已清除本机 ADB 密钥，下次连接需要重新配对",
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = "清除 ADB 授权失败：${e.message ?: "未知错误"}") }
            } finally {
                finishAction()
            }
        }
    }

    /** 模型只读工具：查看当前真实连接状态与设备信息。 */
    suspend fun deviceTool(action: String): ToolOutcome {
        if (!supported) {
            return ToolOutcome("当前系统版本低于 Android 11，不支持无线调试配对与连接。", true)
        }
        val act = action.trim().lowercase(Locale.ROOT).ifEmpty { "status" }
        when (act) {
            "status" -> {
                refreshStatus(silent = false)
                val s = _state.value
                val guidance = "若需连接：请让用户打开「设置 → 设备控制」，开启系统无线调试并完成配对码配对（只支持本机无线调试，不支持局域网其他设备）。"
                if (s.connected) {
                    val info = s.device
                    val header = "状态：已连接本机设备" + if (info != null) "（${info.displayName()}）" else ""
                    val body = info?.render()
                    return ToolOutcome(
                        buildString {
                            appendLine(header)
                            if (!body.isNullOrBlank()) appendLine(body)
                            append("本工具为只读连接状态查询；截图与操作手机能力属于后续阶段。")
                        },
                    )
                }
                val reason = s.error ?: s.message ?: "尚未配对或未开启无线调试"
                return ToolOutcome("状态：未连接\n说明：$reason\n$guidance")
            }
            "info" -> {
                if (_state.value.connected) {
                    refreshInfo()
                } else {
                    refreshStatus(silent = false)
                }
                val s = _state.value
                val info = s.device
                if (s.connected && info != null) {
                    return ToolOutcome(
                        "连接状态：已连接\n" + info.render() + "\n\n" +
                            "数据来源：QEMU 虚拟机内 adb 通过宿主回环中继读取本机设备属性（只读）。",
                    )
                }
                val reason = s.error ?: s.message ?: "尚未配对或未开启无线调试"
                return ToolOutcome("未连接，无法读取设备信息。\n说明：$reason\n请让用户打开「设置 → 设备控制」完成本机无线调试配对。", false)
            }
            else -> return ToolOutcome("device 工具第一阶段只支持 action=status 或 action=info。", true)
        }
    }

    private suspend fun runAdb(command: String, timeoutMs: Long): com.wizard.wmb.linux.RunResult {
        return try {
            runtime.run(command, timeoutMs)
        } catch (e: Exception) {
            com.wizard.wmb.linux.RunResult("执行 adb 命令失败：${e.message ?: "未知错误"}", 126)
        }
    }

    private fun cleanOutput(raw: String): String {
        return raw.lineSequence()
            .map { it.trimEnd() }
            .filter { line ->
                val t = line.trim()
                t.isNotEmpty() && !t.startsWith("* daemon") && !t.startsWith("adb server version") &&
                    !t.startsWith("* daemon not running")
            }
            .joinToString("\n")
            .trim()
            .take(800)
    }

    private fun closeRelay() {
        val old = relay
        relay = null
        runCatching { old?.close() }
    }

    private fun finishAction() {
        _state.update { it.copy(busy = false, action = null) }
        if (!pageActive) discovery.stop()
    }

    companion object {
        private const val KEY_PAIRED = "paired"
    }
}
