package com.wizard.wmb.vpn

import android.content.Context
import com.wizard.wmb.BuildConfig
import com.github.kr328.clash.core.bridge.Bridge
import com.github.kr328.clash.core.bridge.LogcatInterface
import com.github.kr328.clash.core.bridge.TunInterface
import com.wizard.wmb.log.Diagnostics
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.net.SecretStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import org.json.JSONObject

/** 内核启动结果，失败时带上内核给出的原因 */
data class CoreStartResult(val ok: Boolean, val error: String? = null)

/**
 * 内核生命周期与配置文件。
 *
 * 架构对齐持续维护的 ClashMetaForAndroid（mihomo）：
 * - 内核本体使用其发布包中维护中的 libclash.so + libbridge.so；
 * - 配置加载（nativeLoad）与虚拟网卡启动（nativeStartTun）分离：
 *   配置阶段内核不碰 TUN，加载完成后由 VpnService 把建立好的隧道描述符交给 startTun，
 *   出站 socket 通过 markSocket 回调交给 VpnService.protect，避免流量回环；
 * - 控制面仍走 mihomo 自带的 external-controller（由 override 注入），
 *   节点选择、延迟探测、流量与日志继续复用 [CoreApi]。
 */
object CoreManager {

    private const val CONTROLLER = "127.0.0.1:9099"
    private const val SECRET_KEY = "core_secret"
    private const val TAG = "CoreManager"

    /** 与 VpnService 建立隧道时写入的地址、网关、虚拟 DNS 保持一致（对齐 CMFA TunService） */
    private const val TUN_STACK = "mips"
    private const val TUN_GATEWAY = "172.19.0.1/30"
    private const val TUN_PORTAL = "172.19.0.2"
    private const val TUN_DNS = "0.0.0.0"

    @Volatile
    private var runningFlag = false

    @Volatile
    private var logcatSubscribed = false

    /** 内核最近日志（带序号与级别），用于捕获 nativeStartTun 被丢弃的失败原因 */
    private data class CoreLogEntry(val seq: Long, val level: String, val message: String)

    private val coreLogLock = Any()
    private val coreLogEntries = ArrayDeque<CoreLogEntry>()
    private var coreLogSeq = 0L

    private fun recordCoreLog(level: String, message: String) {
        synchronized(coreLogLock) {
            coreLogSeq++
            coreLogEntries.addLast(CoreLogEntry(coreLogSeq, level.lowercase(), message))
            while (coreLogEntries.size > MAX_CORE_LOG_ENTRIES) coreLogEntries.removeFirst()
        }
    }

    internal fun coreLogCursor(): Long = synchronized(coreLogLock) { coreLogSeq }

    /**
     * 取出游标之后内核在建立 TUN 时输出的错误。
     *
     * CMFA 桥接层的 nativeStartTun 丢弃了 Go 侧 startTun 的返回值，失败时只会经内核日志
     * 输出一条 `TUN: <原因>`；这里根据 logcat 回调把它识别出来，避免失败后仍继续做数据面探测。
     */
    internal fun tunStartErrorsSince(cursor: Long): List<String> = synchronized(coreLogLock) {
        coreLogEntries
            .filter { it.seq > cursor && isTunStartFailure(it.level, it.message) }
            .map { it.message }
    }

    internal fun isTunStartFailure(level: String, message: String): Boolean {
        if (level != "error" && level != "fatal") return false
        val upper = message.uppercase()
        return upper.contains("TUN:") || upper.contains("TUN ") ||
            message.contains("sing-tun", ignoreCase = true) ||
            message.contains("tun interface", ignoreCase = true) ||
            message.contains("file descriptor", ignoreCase = true)
    }

    /** 内核原生日志（含 sing-tun / 配置加载错误）直接转存到应用日志，便于真机定位 */
    private val logcatCallback = object : LogcatInterface {
        override fun received(jsonPayload: String) {
            val obj = runCatching { JSONObject(jsonPayload) }.getOrNull()
            val level = obj?.optString("level", "info")?.takeIf { it.isNotBlank() } ?: "info"
            val rawMessage = obj?.optString("message").orEmpty().ifBlank { jsonPayload }
            val cleanMessage = rawMessage.replace(Regex("\u001B\\[[0-9;]*[A-Za-z]"), "").trim()
            recordCoreLog(level, cleanMessage)
            WizardLogger.i("core", "[$level] $cleanMessage")
        }
    }

    fun configFile(context: Context): File = File(context.filesDir, "config.yaml")

    /** 内核 profile 目录：CMFA 内核从 <profile>/config.yaml 读取配置 */
    private fun profileDir(context: Context): File =
        File(context.filesDir, "clash/profile").apply { mkdirs() }

    private fun runtimeConfig(context: Context): File = File(profileDir(context), "config.yaml")

    /** 删除本地订阅配置与运行时配置，退出登录时调用，避免换账号后沿用旧订阅 */
    fun clearLocalConfig(context: Context) {
        listOf(configFile(context), runtimeConfig(context)).forEach { file ->
            runCatching {
                if (file.exists() && !file.delete()) {
                    WizardLogger.w(TAG, "删除配置文件失败：" + file.name)
                }
            }
        }
    }

    /** 控制接口凭据，只存在本机，随机生成一次后复用 */
    fun secret(store: SecretStore): String {
        store.get(SECRET_KEY)?.let { return it }
        val generated = java.util.UUID.randomUUID().toString().replace("-", "")
        store.put(SECRET_KEY, generated)
        return generated
    }

    /** 内核是否在运行 */
    fun running(): Boolean = runningFlag

    /**
     * 把内核组件里的 Geo 规则数据释放到 mihomo 的 home 目录：
     * 规则数据随 VPN 核心一起按需下载，不在安装包里。
     */
    private fun ensureGeoAssets(context: Context) {
        val home = clashHome(context)
        home.mkdirs()
        val kernelDir = KernelManager.kernelDir(context)
        val installed = KernelManager.installedPackage(context)
        val stamp = File(home, ".geo-stamp")
        val current = runCatching { BuildConfig.BUILD_STAMP }.getOrDefault("") + "-geo4-" +
            (installed?.bundleSha256 ?: "builtin")
        if (stamp.exists() && runCatching { stamp.readText() }.getOrNull() == current &&
            KernelManifest.geoFiles.all { File(home, it).length() > 0 }
        ) {
            return
        }
        // mihomo 用 EqualFold 在 home 里找 GeoSite.dat；早期版本可能留下大小写变体，统一清掉
        runCatching { File(home, "geosite.dat").delete() }
        runCatching { File(home, "GeoSite.dat").delete() }
        runCatching { File(home, "GeoIP.dat").delete() }
        KernelManifest.geoFiles.forEach { name ->
            val source = File(kernelDir, name)
            if (!source.isFile || source.length() == 0L) {
                throw IllegalStateException("内核组件缺少规则数据：$name")
            }
            val target = File(home, name)
            val temp = File(home, ".$name.tmp")
            source.inputStream().use { input ->
                java.io.FileOutputStream(temp).use { output -> input.copyTo(output) }
            }
            if (target.exists() && !target.delete()) throw IllegalStateException("无法替换规则数据：$name")
            if (!temp.renameTo(target)) {
                temp.delete()
                throw IllegalStateException("无法写入规则数据：$name")
            }
        }
        runCatching { stamp.writeText(current) }
    }

    private fun clashHome(context: Context): File = File(context.filesDir, "clash").apply { mkdirs() }

    suspend fun ensureConfig(context: Context): Boolean = withContext(Dispatchers.IO) {
        val file = configFile(context)
        file.exists() && file.length() > 0
    }

    /** 用 data 层已拉取的订阅原文覆盖本地配置；vpn 层不感知订阅地址与门户协议 */
    suspend fun installSubscription(context: Context, yaml: String): Boolean =
        withContext(Dispatchers.IO) {
            repeat(2) {
                runCatching { configFile(context).writeText(yaml) }
                    .onSuccess { return@withContext true }
                    .onFailure { WizardLogger.e(TAG, "写入配置失败", it) }
            }
            false
        }

    /**
     * 只加载内核配置与控制面，不建立虚拟网卡。
     * 这样节点探测可以在系统 VPN 图标出现之前完成，界面状态与图标不会错位。
     */
    suspend fun load(context: Context, store: SecretStore): CoreStartResult = withContext(Dispatchers.IO) {
        if (runningFlag) stopInternal()
        // 内核组件（核心库 + Geo 规则数据）按需下载，未安装或校验失败时先给出明确提示
        val kernel = runCatching { KernelManager.ensureLoaded(context) }
        if (kernel.isFailure) {
            val message = kernel.exceptionOrNull()?.message ?: "内核组件不可用"
            WizardLogger.e(TAG, message, kernel.exceptionOrNull())
            return@withContext CoreStartResult(false, message)
        }
        // 先释放 Geo 数据库，避免内核初始化时联网下载 GeoSite.dat 失败导致配置加载超时
        val geo = runCatching { ensureGeoAssets(context) }
        if (geo.isFailure) {
            val message = "规则数据准备失败：${geo.exceptionOrNull()?.message ?: "未知错误"}"
            WizardLogger.e(TAG, message, geo.exceptionOrNull())
            return@withContext CoreStartResult(false, message)
        }
        val initialized = runCatching { Bridge.init(context) }
        if (initialized.isFailure) {
            val message = "内核初始化失败：${initialized.exceptionOrNull()?.message}"
            WizardLogger.e(TAG, message, initialized.exceptionOrNull())
            return@withContext CoreStartResult(false, message)
        }

        if (!logcatSubscribed) {
            runCatching { Bridge.nativeSubscribeLogcat(logcatCallback) }
                .onSuccess { logcatSubscribed = true }
                .onFailure { WizardLogger.w(TAG, "订阅内核日志失败：${it.message}") }
        }
        // 占位文件避免 mihomo 检测到 external-ui 目录为空后联网下载 metacubexd（拖慢启动并产生无关 GitHub 请求）
        runCatching {
            val uiDir = File(profileDir(context), "ui").apply { mkdirs() }
            val placeholder = File(uiDir, "index.html")
            if (!placeholder.exists()) placeholder.writeText("<!doctype html><title>Wizard MagicBox</title>")
        }
        val controllerSecret = secret(store)
        val runtime = runtimeConfig(context)
        WizardLogger.i(TAG, "生成运行配置")
        if (!prepareRuntimeConfig(configFile(context), runtime, controllerSecret)) {
            return@withContext CoreStartResult(false, "无法生成运行配置")
        }

        // CMFA 内核会清空 config.yaml 里的 external-controller，只接受 Override 槽位里的设置
        val override = JSONObject()
            .put("external-controller", CONTROLLER)
            .put("secret", controllerSecret)
            .put("allow-lan", false)
            .toString()
        runCatching { Bridge.nativeWriteOverride(0, override) }
            .onFailure { WizardLogger.e(TAG, "写入控制面覆盖配置失败", it) }

        val loaded = CompletableDeferred<Unit>()
        val loadStarted = System.currentTimeMillis()
        WizardLogger.i(TAG, "加载内核配置：${runtime.absolutePath}")
        val loadError = runCatching {
            Bridge.nativeLoad(loaded, profileDir(context).absolutePath)
            withTimeoutOrNull(CONFIG_LOAD_TIMEOUT_MILLIS) { loaded.await() }
        }.exceptionOrNull()
        if (loadError != null) {
            val message = "配置加载失败：${loadError.message ?: loadError.javaClass.simpleName}"
            WizardLogger.e(TAG, message, loadError)
            Diagnostics.note("core", message)
            return@withContext CoreStartResult(false, message)
        }
        if (!loaded.isCompleted || loaded.isCancelled) {
            val message = "配置加载超时（${CONFIG_LOAD_TIMEOUT_MILLIS / 1000}s）"
            WizardLogger.e(TAG, message)
            return@withContext CoreStartResult(false, message)
        }
        WizardLogger.i(TAG, "内核配置加载完成，耗时 ${System.currentTimeMillis() - loadStarted}ms")
        runningFlag = true
        WizardLogger.i(TAG, "内核已就绪，控制器 $CONTROLLER（尚未建立虚拟网卡）")
        CoreStartResult(true)
    }

    /** 接管 VpnService 建好的虚拟网卡（内核配置需先经 [load] 加载完成） */
    suspend fun startTun(
        tunFd: Int,
        tun: TunInterface,
        stack: String = TUN_STACK,
    ): CoreStartResult = withContext(Dispatchers.IO) {
        if (!Bridge.isInitialized()) return@withContext CoreStartResult(false, "内核尚未初始化")
        val result = startNativeTun(tunFd, tun, stack)
        if (result.ok) runningFlag = true
        result
    }

    /** 兼容旧调用：加载配置后立即接管虚拟网卡 */
    suspend fun start(
        context: Context,
        store: SecretStore,
        tunFd: Int,
        tun: TunInterface,
    ): CoreStartResult {
        val loaded = load(context, store)
        if (!loaded.ok) return loaded
        return startTun(tunFd, tun)
    }

    /**
     * 仅重建原生 TUN（内核配置保持已加载状态），用于数据面自检失败时切换协议栈重试。
     * 原生 startTun 会先关闭旧 TUN 再接管新 fd。
     */
    suspend fun restartTun(tunFd: Int, tun: TunInterface, stack: String): CoreStartResult =
        withContext(Dispatchers.IO) {
            if (!Bridge.isInitialized()) return@withContext CoreStartResult(false, "内核尚未初始化")
            val result = startNativeTun(tunFd, tun, stack)
            if (result.ok) runningFlag = true
            result
        }

    private suspend fun startNativeTun(tunFd: Int, tun: TunInterface, stack: String): CoreStartResult {
        WizardLogger.i(TAG, "启动虚拟网卡：fd=$tunFd stack=$stack gateway=$TUN_GATEWAY portal=$TUN_PORTAL dns=$TUN_DNS")
        val logCursor = coreLogCursor()
        val tunResult = runCatching {
            Bridge.nativeStartTun(tunFd, stack, TUN_GATEWAY, TUN_PORTAL, TUN_DNS, tun)
        }
        if (tunResult.isFailure) {
            val message = "虚拟网卡启动失败：${tunResult.exceptionOrNull()?.message}"
            WizardLogger.e(TAG, message, tunResult.exceptionOrNull())
            return CoreStartResult(false, message)
        }
        // 给 sing-tun 一点时间完成协议栈与 TUN 读写协程的启动
        delay(300)
        // 桥接层不会把 Go 侧 startTun 的失败抛回 Kotlin，只能从内核日志确认是否真的挂接成功
        val tunErrors = tunStartErrorsSince(logCursor)
        if (tunErrors.isNotEmpty()) {
            val message = "虚拟网卡启动失败：${tunErrors.last()}"
            WizardLogger.e(TAG, message)
            return CoreStartResult(false, message)
        }
        return CoreStartResult(true)
    }

    private fun prepareRuntimeConfig(
        source: File,
        target: File,
        controllerSecret: String,
    ): Boolean = runCatching {
        val raw = source.readText()
        // 随包 geosite.dat 采用 v2fly 约定：分类名全大写（YOUTUBE/CN），
        // 订阅规则普遍写小写（GEOSITE,youtube），mihomo 按精确键查找，这里统一成大写
        val cleaned = normalizeGeoSiteRules(SubscriptionSanitizer.sanitize(raw))
        val hosts = SubscriptionSanitizer.safeHosts(raw)
        if (hosts.isNotEmpty()) {
            WizardLogger.i(TAG, "保留节点服务器 hosts 映射 ${hosts.size} 条")
        }
        target.parentFile?.mkdirs()
        target.writeText(composeRuntimeConfig(cleaned, controllerSecret, hosts))
        true
    }.getOrElse {
        WizardLogger.e(TAG, "写入运行配置失败", it)
        false
    }

    /** 拼装交给内核的完整运行配置：订阅净化结果 + 受控控制面、DNS 与受控 hosts 段（TUN 不再写进配置） */
    internal fun composeRuntimeConfig(
        cleaned: String,
        controllerSecret: String,
        hosts: Map<String, String> = emptyMap(),
    ): String {
        val head = if (cleaned.endsWith("\n")) cleaned else cleaned + "\n"
        return head + hostsSection(hosts) + controlSection(controllerSecret) + dnsSection() + "\n"
    }

    private val GEOSITE_RULE = Regex("""^(\s*-\s*['"]?)(GEOSITE)(\s*,\s*)([^,@'"\s]+)(.*)$""", RegexOption.IGNORE_CASE)

    /** 把 GEOSITE 规则的分类名转成与随包 geosite.dat 一致的大写形式（属性后缀保持原样） */
    internal fun normalizeGeoSiteRules(yaml: String): String = yaml.lineSequence().joinToString("\n") { line ->
        val m = GEOSITE_RULE.matchEntire(line)
        if (m == null) {
            line
        } else {
            m.groupValues[1] + m.groupValues[2] + m.groupValues[3] +
                m.groupValues[4].uppercase() + m.groupValues[5]
        }
    }

    /** 仅包含节点服务器域名的受控 hosts 映射；为空时不输出该段 */
    private fun hostsSection(hosts: Map<String, String>): String {
        if (hosts.isEmpty()) return ""
        return buildString {
            appendLine("hosts:")
            hosts.forEach { (host, ip) -> appendLine("  $host: $ip") }
        }
    }

    /**
     * 订阅 rules 段里兜底 MATCH 规则指向的分组名，也就是通常承载全部流量的主分组。
     * 读取失败或规则里没有 MATCH 时返回 null，由调用方回退到默认分组名。
     */
    suspend fun mainGroup(context: Context): String? = withContext(Dispatchers.IO) {
        runCatching {
            if (!configFile(context).exists()) return@runCatching null
            mainGroupFromYaml(SubscriptionSanitizer.sanitize(configFile(context).readText()))
        }.getOrNull()
    }

    internal fun mainGroupFromYaml(yaml: String): String? {
        var target: String? = null
        var inRules = false
        for (line in yaml.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (!line.first().isWhitespace()) {
                inRules = line.startsWith("rules:")
                continue
            }
            if (!inRules) continue
            val body = line.trim().removePrefix("-").trim().trim('\'', '"')
            if (!body.startsWith("MATCH", ignoreCase = true)) continue
            val rest = body.substring(5).trimStart()
            if (!rest.startsWith(",")) continue
            val name = rest.removePrefix(",").substringBefore('#').trim()
                .trim('\'', '"').substringBefore(',').trim()
            if (name.isNotEmpty()) target = name
        }
        return target
    }

    private fun controlSection(secret: String): String = """
        external-controller: $CONTROLLER
        allow-lan: false
        secret: $secret

    """.trimIndent() + "\n"

    private fun dnsSection(): String = """
        dns:
          enable: true
          ipv6: false
          enhanced-mode: fake-ip
          fake-ip-range: 198.18.0.1/16
          fake-ip-filter:
            - '*.lan'
            - '*.local'
            - '*.arpa'
            - 'localhost.ptlogin2.qq.com'
            - '+.msftconnecttest.com'
            - '+.msftncsi.com'
            - 'time.*.com'
            - 'ntp.*.com'
            - '+.time.edu.cn'
            - '+.ntp.org.cn'
            - '+.pool.ntp.org'
            - '+.market.xiaomi.com'
          default-nameserver:
            - 223.5.5.5
            - 119.29.29.29
          nameserver:
            - https://doh.pub/dns-query
            - https://dns.alidns.com/dns-query
            - 223.5.5.5
            - 119.29.29.29
          proxy-server-nameserver:
            - 223.5.5.5
            - 119.29.29.29
    """.trimIndent() + "\n"

    fun stop() {
        if (!Bridge.isInitialized()) return
        stopInternal()
    }

    private fun stopInternal() {
        runningFlag = false
        runCatching { Bridge.nativeStopTun() }
        runCatching { Bridge.nativeStopHttp() }
        runCatching { Bridge.nativeReset() }
    }

    private const val CONFIG_LOAD_TIMEOUT_MILLIS = 20_000L
    private const val MAX_CORE_LOG_ENTRIES = 200
}
