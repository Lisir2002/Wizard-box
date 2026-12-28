package com.wizard.wmb.linux

import android.content.Context
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.vpn.DownloadMirrors
import com.wizard.wmb.vpn.RootfsUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLException

/** 安装进行到哪一阶段 */
enum class RootfsPhase(val label: String) {
    Connecting("连接下载源"),
    Downloading("正在下载系统镜像"),
    Verifying("正在校验系统镜像"),
    Extracting("正在写入系统盘"),
    Provisioning("正在初始化记忆库"),
}

/** 本地 Linux 环境的状态 */
sealed interface RootfsState {
    /** 还没装系统镜像，也没有残留的下载 */
    data object Absent : RootfsState

    /** 下载到一半取消了，已下载的部分留着下次接着下 */
    data class Paused(val progress: Int, val downloaded: Long, val total: Long) : RootfsState

    /** 正在下载、校验或写入系统盘 */
    data class Installing(
        val phase: RootfsPhase,
        val progress: Int,
        val message: String,
        val downloaded: Long = 0L,
        val total: Long = 0L,
        val speedBps: Long = 0L,
        val source: String = "",
        val attempt: Int = 1,
        val attemptMax: Int = 1,
    ) : RootfsState

    /** 可以用了 */
    data object Ready : RootfsState

    /** 出问题了 */
    data class Failed(val message: String) : RootfsState
}

/** GitHub Release 上的运行时资源（系统盘、数据盘、内核与 initramfs） */
data class RootfsRemoteAsset(
    val url: String,
    val sha256: String = "",
    val size: Long = 0L,
)

/** 下载来源：名称 + 地址，内容都用同一份 SHA-256 校验 */
data class RootfsSource(
    val name: String,
    val url: String,
)

/** 环境清单：QEMU 系统镜像来源与校验，以及同页发布的 VM 运行时资源 */
data class RootfsManifest(
    val rootfsVersion: String,
    val rootfsUrl: String,
    val rootfsSha256: String,
    val rootfsSize: Long,
    val sources: List<RootfsSource>,
    val alpineVersion: String = "",
    val postgresVersion: String = "",
    val pgvectorVersion: String = "",
    val vmVersion: String = "",
    val vmKernel: RootfsRemoteAsset? = null,
    val vmInitramfs: RootfsRemoteAsset? = null,
    val vmData: RootfsRemoteAsset? = null,
)

/**
 * 解析环境清单 JSON：随包 assets/linux-env.json 与远端签名 rootfs.json 共用这份结构。
 * 缺少必要字段返回 null。
 */
internal fun parseRootfsManifest(text: String): RootfsManifest? = runCatching {
    val root = JSONObject(text)
    val rootfs = root.getJSONObject("rootfs")
    val vm = root.optJSONObject("vm") ?: JSONObject()
    val sources = mutableListOf<RootfsSource>()
    rootfs.optJSONArray("mirrors")?.let { mirrors ->
        for (index in 0 until mirrors.length()) {
            val item = mirrors.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (url.isNotEmpty()) {
                sources.add(RootfsSource(item.optString("name", "镜像"), url))
            }
        }
    }
    val primaryUrl = rootfs.getString("url")
    if (sources.none { it.url == primaryUrl }) {
        sources.add(0, RootfsSource("GitHub 直连", primaryUrl))
    }
    RootfsManifest(
        rootfsVersion = rootfs.optString("version"),
        rootfsUrl = primaryUrl,
        rootfsSha256 = rootfs.getString("sha256"),
        rootfsSize = rootfs.optLong("size", 0L),
        sources = sources,
        alpineVersion = rootfs.optString("alpine", "3.25.1"),
        postgresVersion = rootfs.optString("postgres", "19.0"),
        pgvectorVersion = rootfs.optString("pgvector", "0.8.7"),
        vmVersion = vm.optString("version", ""),
        vmKernel = parseVmAsset(vm.optJSONObject("kernel")),
        vmInitramfs = parseVmAsset(vm.optJSONObject("initramfs")),
        vmData = parseVmAsset(vm.optJSONObject("data")),
    ).takeIf { it.rootfsVersion.isNotBlank() && it.rootfsSha256.isNotBlank() && it.rootfsUrl.isNotBlank() }
}.getOrNull()

private fun parseVmAsset(item: JSONObject?): RootfsRemoteAsset? {
    if (item == null) return null
    val url = item.optString("url")
    if (url.isBlank()) return null
    return RootfsRemoteAsset(url = url, sha256 = item.optString("sha256"), size = item.optLong("size", 0L))
}

/**
 * QEMU 系统镜像的下载与安装。
 *
 * 应用不再下载并解包 rootfs 目录，也不运行 proot：唯一安装物是 GitHub Release 上
 * 预构建好的 `wizard-system-*.ext4.gz`，校验 SHA-256 后直接解压为持久系统盘
 * `files/linux-vm/disks/system.ext4`。支持断点续传与多下载源轮换。
 */
class RootfsStore(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // 只允许 https 内部跳转，禁止被重定向降级到明文
        .followSslRedirects(false)
        .build()

    val envDir: File = File(context.filesDir, "linux")
    val systemDisk: File = File(File(context.filesDir, "linux-vm/disks"), "system.ext4")
    private val stageFile: File = File(File(context.filesDir, "linux-vm/disks"), "system.ext4.new")
    private val backupFile: File = File(File(context.filesDir, "linux-vm/disks"), "system.ext4.prev")
    private val markerFile: File = File(envDir, "rootfs.json")
    private val prevMarkerFile: File = File(envDir, "rootfs.prev.json")
    private val partFile: File = File(envDir, "system.ext4.gz.part")

    private val _state = MutableStateFlow<RootfsState>(RootfsState.Absent)
    val state: StateFlow<RootfsState> = _state.asStateFlow()

    private val manifestCache: RootfsManifest? by lazy { loadManifest() }

    /** 远端更新清单：检查更新发现新版本后生效，安装时优先使用 */
    @Volatile
    private var remoteManifest: RootfsManifest? = null

    private val _updateNotice = MutableStateFlow<String?>(null)

    /** 最近一次检查环境更新的结果文案（发现新版本/已是最新/失败原因） */
    val updateNotice: StateFlow<String?> = _updateNotice.asStateFlow()

    init {
        recoverInterruptedInstall()
        _state.value = initialState()
    }

    /** 读随包清单 */
    private fun loadManifest(): RootfsManifest? = runCatching {
        val text = context.assets.open("linux-env.json").use { it.readBytes().toString(Charsets.UTF_8) }
        parseRootfsManifest(text)
    }.getOrNull()

    /** 当前生效清单：检查到更新的远端清单时优先用它，否则用随包清单 */
    fun manifest(): RootfsManifest? = remoteManifest ?: manifestCache

    /** 随 APK 内置的清单，用于展示与版本比较 */
    fun bundledManifest(): RootfsManifest? = manifestCache

    /** 系统镜像版本号，展示用：已安装显示本机版本，否则显示目标版本 */
    fun rootfsVersion(): String = installedVersion() ?: manifest()?.rootfsVersion ?: "—"

    /** 远端可更新的目标版本号（仅检查更新发现新版本后有值） */
    fun targetVersion(): String? = manifest()?.rootfsVersion

    /** 本机已安装的系统盘版本（从 rootfs.json 标记读取） */
    fun installedVersion(): String? = readMarker()?.optString("version")?.takeIf { it.isNotBlank() }

    /** 本机已安装的系统盘 SHA-256 */
    fun installedSha256(): String? = readMarker()?.optString("sha256")?.takeIf { it.isNotBlank() }

    /** 系统镜像压缩包大小，展示用 */
    fun rootfsSizeBytes(): Long = manifest()?.rootfsSize ?: 0L

    private fun readMarker(): JSONObject? =
        runCatching { JSONObject(markerFile.readText()) }.getOrNull()

    /** 磁盘上存在旧系统镜像，但还没更新到当前清单 */
    fun upgradePending(): Boolean {
        val manifest = manifest() ?: return false
        if (!isInstalled()) return false
        return !isUpToDate() && !hasPendingUpgrade()
    }

    /** 本机已安装版本是否已与当前清单一致 */
    fun isUpToDate(): Boolean {
        val manifest = manifest() ?: return false
        val marker = readMarker() ?: return false
        return marker.optString("sha256") == manifest.rootfsSha256 &&
            marker.optString("version") == manifest.rootfsVersion
    }

    /**
     * 检查 Linux 环境更新：拉取并验签远端 rootfs.json，比本机已装版本新则切换为待更新清单。
     * 返回 Result.success(新版本号 或 null 表示已是最新)；失败时 updateNotice 给出原因。
     */
    suspend fun checkUpdate(): Result<String?> = withContext(Dispatchers.IO) {
        _updateNotice.value = "正在检查环境更新…"
        val result = RootfsUpdater.latest()
        result.fold(
            onSuccess = { remote ->
                val installedVer = installedVersion()
                val installedSha = installedSha256().orEmpty()
                val bundled = manifest() ?: bundledManifest()
                val baseVersion = installedVer ?: bundled?.rootfsVersion ?: "0.0.0"
                val baseSha = installedSha.ifEmpty { bundled?.rootfsSha256.orEmpty() }
                val newer = RootfsUpdater.compareVersions(remote.rootfsVersion, baseVersion) > 0 ||
                    (RootfsUpdater.compareVersions(remote.rootfsVersion, baseVersion) == 0 &&
                        remote.rootfsSha256.isNotBlank() && remote.rootfsSha256 != baseSha)
                if (newer && remote.rootfsSha256 != baseSha) {
                    remoteManifest = remote
                    _updateNotice.value = "发现新版本 ${remote.rootfsVersion}（当前 $baseVersion）"
                    refreshState()
                    WizardLogger.i(TAG, "发现 Linux 环境新版本：${remote.rootfsVersion}，当前 $baseVersion")
                    Result.success(remote.rootfsVersion)
                } else {
                    if (installedVer != null) {
                        if (remote.rootfsSha256 == installedSha) remoteManifest = remote
                    } else if (RootfsUpdater.compareVersions(remote.rootfsVersion, baseVersion) >= 0) {
                        remoteManifest = remote
                    }
                    _updateNotice.value = "Linux 环境已是最新版本（${installedVer ?: baseVersion}）"
                    refreshState()
                    Result.success(null)
                }
            },
            onFailure = { error ->
                val message = "检查更新失败：" + (error.message ?: "请检查网络")
                _updateNotice.value = message
                WizardLogger.w(TAG, message)
                Result.failure(error)
            },
        )
    }

    fun clearUpdateNotice() {
        _updateNotice.value = null
    }

    /** 新系统盘已替换但尚未通过首次启动健康检查，可回滚到旧系统盘 */
    fun hasPendingUpgrade(): Boolean = backupFile.isFile

    /** 新系统盘启动与记忆库健康检查通过后确认升级，释放备份盘 */
    fun confirmUpgrade(): Boolean {
        if (!hasPendingUpgrade()) return true
        val ok = runCatching {
            val marker = JSONObject(markerFile.readText())
            marker.put("verifiedAtMs", System.currentTimeMillis())
            val tmp = File(envDir, "rootfs.json.tmp")
            tmp.writeText(marker.toString())
            if (!tmp.renameTo(markerFile)) {
                markerFile.delete()
                if (!tmp.renameTo(markerFile)) error("无法更新系统镜像标记")
            }
            backupFile.delete()
            prevMarkerFile.delete()
            true
        }.getOrElse {
            WizardLogger.w(TAG, "确认系统镜像升级失败：" + (it.message ?: "未知原因"), it)
            false
        }
        if (ok) WizardLogger.i(TAG, "新系统镜像已通过健康检查，升级确认")
        return ok
    }

    /** 新系统盘首次启动/健康检查失败时回滚到旧系统盘与旧标记 */
    fun rollbackPendingUpgrade(): Boolean {
        if (!backupFile.isFile) return false
        return runCatching {
            if (systemDisk.exists() && !systemDisk.delete()) error("无法移除新系统盘")
            if (!backupFile.renameTo(systemDisk)) error("无法恢复旧系统盘")
            systemDisk.setReadable(true, false)
            systemDisk.setWritable(true, false)
            if (prevMarkerFile.isFile) {
                if (!prevMarkerFile.renameTo(markerFile)) {
                    prevMarkerFile.copyTo(markerFile, overwrite = true)
                    prevMarkerFile.delete()
                }
            } else {
                markerFile.delete()
            }
            stageFile.delete()
            _state.value = initialState()
            WizardLogger.w(TAG, "已回滚到旧系统镜像")
            true
        }.getOrElse {
            WizardLogger.e(TAG, "回滚旧系统镜像失败：" + (it.message ?: "未知原因"), it)
            false
        }
    }

    /** 准备宿主侧目录 */
    fun prepareDirs(): Boolean = runCatching {
        envDir.mkdirs()
        systemDisk.parentFile?.mkdirs()
        systemDisk.parentFile?.setReadable(true, false)
        systemDisk.parentFile?.setExecutable(true, false)
        true
    }.getOrElse {
        WizardLogger.e(TAG, "系统镜像目录准备失败", it)
        _state.value = RootfsState.Failed("系统镜像目录准备失败：" + (it.message ?: "未知原因"))
        false
    }

    /**
     * 系统镜像是否已经装好（任意版本，可启动）。
     * 是否与最新清单一致由 [isUpToDate] / [upgradePending] 判断，
     * 这样应用升级或远端发现新版本时旧系统盘仍可用并展示「可更新」而不是「未安装」。
     */
    fun isInstalled(): Boolean {
        if (!systemDisk.isFile || systemDisk.length() <= 0L) return false
        val marker = readMarker() ?: return false
        return marker.optString("sha256").isNotBlank() && marker.optString("version").isNotBlank()
    }

    private fun initialState(): RootfsState {
        if (isInstalled()) return RootfsState.Ready
        return pausedState()
    }

    private fun pausedState(): RootfsState {
        val partial = if (partFile.exists()) partFile.length() else 0L
        if (partial <= 0L) return RootfsState.Absent
        val total = manifest()?.rootfsSize ?: 0L
        val percent = if (total > 0L && partial < total) {
            ((partial * 100) / total).toInt().coerceIn(0, 99)
        } else {
            99
        }
        return RootfsState.Paused(percent, partial, if (total > 0L) total else partial)
    }

    /** 重新读一遍磁盘状态，安装中或已有失败诊断时保持原样 */
    fun refreshState() {
        val current = _state.value
        if (current is RootfsState.Installing || current is RootfsState.Failed) return
        _state.value = initialState()
    }

    /**
     * 下载并写入 QEMU 系统镜像。
     *
     * 先下到 .part 文件，支持断点续传与多镜像轮换；下完校验 SHA-256，
     * 通过后解压 gzip 到临时系统盘，再原子替换旧系统盘并写标记。
     */
    suspend fun install(): Boolean = withContext(Dispatchers.IO) {
        if (isInstalled() && !upgradePending()) {
            runCatching { prepareDirs() }
            _state.value = RootfsState.Ready
            return@withContext true
        }
        val manifest = manifest()
        if (manifest == null) {
            WizardLogger.e(TAG, "环境清单缺失，无法安装")
            _state.value = RootfsState.Failed("环境清单缺失，请重新安装应用")
            return@withContext false
        }
        if (!prepareDirs()) return@withContext false
        // 旧版 proot rootfs 目录不再使用，安装时清出空间（不做旧数据迁移）
        runCatching { File(envDir, "rootfs").deleteRecursively() }
        stageFile.delete()
        val manifestTotal = manifest.rootfsSize
        val sources = if (DownloadMirrors.enabled) {
            manifest.sources.ifEmpty { listOf(RootfsSource("GitHub 直连", manifest.rootfsUrl)) }
        } else {
            listOf(RootfsSource("GitHub 直连", manifest.rootfsUrl))
        }
        val maxAttempts = sources.size.coerceAtLeast(1)
        var lastError = "下载失败，请检查网络后重试"
        WizardLogger.i(
            TAG,
            "开始安装 QEMU 系统镜像：${manifest.rootfsVersion}，${manifestTotal} 字节，下载源 ${sources.size} 个",
        )

        try {
            // 上次已经下完（例如取消在写入系统盘阶段）时先本地校验，通过就直接写入系统盘
            val existing = if (partFile.exists()) partFile.length() else 0L
            if (existing > 0L && (manifestTotal <= 0L || existing >= manifestTotal)) {
                _state.value = RootfsState.Installing(
                    phase = RootfsPhase.Verifying,
                    progress = 82,
                    message = "正在校验已下载的系统镜像",
                    downloaded = existing,
                    total = existing,
                    source = "本地缓存",
                    attempt = 1,
                    attemptMax = maxAttempts,
                )
                if (sha256(partFile) == manifest.rootfsSha256) {
                    WizardLogger.i(TAG, "本地缓存校验通过，直接写入系统盘：$existing 字节")
                    extractToSystemDisk(manifest)
                    _state.value = RootfsState.Ready
                    WizardLogger.i(TAG, "QEMU 系统镜像安装完成")
                    return@withContext true
                }
                WizardLogger.w(TAG, "本地缓存校验不通过，删除后重新下载")
                partFile.delete()
            }

            var attempt = 1
            while (attempt <= maxAttempts) {
                val source = sources[(attempt - 1) % sources.size]
                val current = if (partFile.exists()) partFile.length() else 0L
                val startProgress = if (manifestTotal > 0L) {
                    (5 + (current * 75 / manifestTotal).toInt()).coerceIn(5, 80)
                } else {
                    5
                }
                _state.value = RootfsState.Installing(
                    phase = RootfsPhase.Connecting,
                    progress = startProgress,
                    message = "正在连接 " + source.name,
                    downloaded = current,
                    total = manifestTotal,
                    source = source.name,
                    attempt = attempt,
                    attemptMax = maxAttempts,
                )
                WizardLogger.i(
                    TAG,
                    "尝试下载源（$attempt/$maxAttempts）：${source.name} ${source.url}，已有 $current 字节",
                )
                try {
                    downloadFrom(source, manifest, attempt, maxAttempts)
                    val downloadedTotal = if (partFile.exists()) partFile.length() else 0L
                    _state.value = RootfsState.Installing(
                        phase = RootfsPhase.Verifying,
                        progress = 82,
                        message = "正在校验系统镜像完整性",
                        downloaded = downloadedTotal,
                        total = downloadedTotal,
                        source = source.name,
                        attempt = attempt,
                        attemptMax = maxAttempts,
                    )
                    val digest = sha256(partFile)
                    if (digest != manifest.rootfsSha256) {
                        WizardLogger.w(TAG, "文件校验不通过：期望 ${manifest.rootfsSha256}，实际 $digest")
                        partFile.delete()
                        throw DownloadError("文件校验不通过")
                    }
                    WizardLogger.i(TAG, "文件校验通过，开始写入系统盘：$downloadedTotal 字节")
                    extractToSystemDisk(manifest)
                    _state.value = RootfsState.Ready
                    WizardLogger.i(TAG, "QEMU 系统镜像安装完成")
                    return@withContext true
                } catch (cancel: CancellationException) {
                    WizardLogger.i(TAG, "安装已取消，保留已下载部分")
                    _state.value = pausedState()
                    throw cancel
                } catch (error: DownloadError) {
                    currentCoroutineContext().ensureActive()
                    lastError = error.message ?: "下载失败"
                    WizardLogger.w(TAG, "下载源失败（${source.name}）：$lastError")
                    attempt += 1
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    lastError = friendlyNetworkError(error)
                    WizardLogger.w(TAG, "下载源网络失败（${source.name}）：${error.message}", error)
                    attempt += 1
                } catch (error: ExtractionError) {
                    WizardLogger.e(TAG, "写入系统盘失败：${error.message}", error.cause ?: error)
                    _state.value = RootfsState.Failed("写入系统盘失败：" + (error.message ?: "未知原因"))
                    return@withContext false
                }
            }
            val message = if (lastError.contains("请")) lastError else lastError + "，请稍后重试"
            WizardLogger.e(TAG, "QEMU 系统镜像安装失败：$message")
            _state.value = RootfsState.Failed(message)
            false
        } catch (cancel: CancellationException) {
            WizardLogger.i(TAG, "安装已取消，保留已下载部分")
            _state.value = pausedState()
            throw cancel
        } catch (error: ExtractionError) {
            WizardLogger.e(TAG, "写入系统盘失败：${error.message}", error.cause ?: error)
            _state.value = RootfsState.Failed("写入系统盘失败：" + (error.message ?: "未知原因"))
            false
        } catch (error: Throwable) {
            WizardLogger.e(TAG, "QEMU 系统镜像安装异常", error)
            _state.value = RootfsState.Failed("环境安装失败：" + (error.message ?: "未知原因"))
            false
        }
    }

    /** 从某个来源下载到 .part 文件，支持从已有长度续传；是否完整以 SHA-256 为准 */
    private suspend fun downloadFrom(
        source: RootfsSource,
        manifest: RootfsManifest,
        attempt: Int,
        maxAttempts: Int,
    ) {
        currentCoroutineContext().ensureActive()
        val manifestTotal = manifest.rootfsSize
        val existing = if (partFile.exists()) partFile.length() else 0L
        val wantResume = existing > 0L && (manifestTotal <= 0L || existing < manifestTotal)
        val builder = Request.Builder()
            .url(source.url)
            .header("User-Agent", "Wizard MagicBox")
            .header("Accept-Encoding", "identity")
        if (wantResume) {
            builder.header("Range", "bytes=" + existing + "-")
        }
        val call = client.newCall(builder.build())
        val job = currentCoroutineContext()[Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { call.cancel() }
        }
        try {
            WizardLogger.i(TAG, "请求下载：${source.name}，已有 $existing 字节，续传=$wantResume")
            call.execute().use { response ->
                val code = response.code
                val append: Boolean
                when {
                    code == 206 && wantResume -> append = true
                    code == 200 -> {
                        if (partFile.exists()) partFile.delete()
                        append = false
                    }

                    code == 416 -> {
                        partFile.delete()
                        throw DownloadError("下载进度失效")
                    }

                    code in 200..299 -> {
                        if (partFile.exists()) partFile.delete()
                        append = false
                    }

                    code == 403 || code == 404 -> throw DownloadError("下载源不可用（HTTP " + code + "）")
                    code == 429 || code >= 500 -> throw DownloadError("下载源繁忙（HTTP " + code + "）")
                    else -> throw DownloadError("下载失败（HTTP " + code + "）")
                }
                WizardLogger.i(TAG, "下载响应：${source.name} HTTP $code，续传=$append，长度=${response.body?.contentLength() ?: 0L}")
                val body = response.body ?: throw DownloadError("下载内容为空")
                val startOffset = if (append) existing else 0L
                val remaining = body.contentLength()
                val serverTotal = if (remaining > 0L) startOffset + remaining else 0L
                val total = if (serverTotal > 0L) serverTotal else manifestTotal
                var downloaded = startOffset
                val startedAt = System.currentTimeMillis()
                var lastPublish = 0L
                FileOutputStream(partFile, append).use { output ->
                    body.source().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastPublish >= 100L) {
                                lastPublish = now
                                val elapsed = (now - startedAt).coerceAtLeast(1L)
                                val speed = ((downloaded - startOffset) * 1000L) / elapsed
                                val progress = if (total > 0L) {
                                    (5 + (downloaded * 75 / total).toInt()).coerceIn(5, 80)
                                } else {
                                    5
                                }
                                _state.value = RootfsState.Installing(
                                    phase = RootfsPhase.Downloading,
                                    progress = progress,
                                    message = "正在下载系统镜像",
                                    downloaded = downloaded,
                                    total = total,
                                    speedBps = speed,
                                    source = source.name,
                                    attempt = attempt,
                                    attemptMax = maxAttempts,
                                )
                            }
                        }
                    }
                }
                if (serverTotal > 0L && downloaded < serverTotal) {
                    WizardLogger.w(TAG, "下载中断：已收 $downloaded / $serverTotal 字节")
                    throw DownloadError("下载中断")
                }
                WizardLogger.i(TAG, "下载完成：$downloaded 字节，来源 ${source.name}")
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val speed = ((downloaded - startOffset) * 1000L) / elapsed
                val progress = if (total > 0L) {
                    (5 + (downloaded * 75 / total).toInt()).coerceIn(5, 80)
                } else {
                    5
                }
                _state.value = RootfsState.Installing(
                    phase = RootfsPhase.Downloading,
                    progress = progress,
                    message = "正在下载系统镜像",
                    downloaded = downloaded,
                    total = total,
                    speedBps = speed,
                    source = source.name,
                    attempt = attempt,
                    attemptMax = maxAttempts,
                )
            }
        } finally {
            cancelHandle?.dispose()
        }
    }

    /** 校验通过后把 gzip ext4 镜像解压到临时文件，再替换正式系统盘并写标记 */
    private suspend fun extractToSystemDisk(manifest: RootfsManifest) {
        val archiveLength = partFile.length().coerceAtLeast(1L)
        if (!prepareDirs()) throw ExtractionError("无法准备系统盘目录")
        stageFile.delete()
        var consumed = 0L
        var lastPublish = 0L
        WizardLogger.i(TAG, "开始写入系统盘：$archiveLength 字节压缩镜像")
        try {
            FileInputStream(partFile).use { raw ->
                GZIPInputStream(raw, 64 * 1024).use { gzip ->
                    FileOutputStream(stageFile).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = gzip.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            consumed += read
                            val now = System.currentTimeMillis()
                            if (now - lastPublish >= 120L) {
                                lastPublish = now
                                val progress = if (archiveLength > 0L) {
                                    (84 + (consumed * 15 / archiveLength).toInt()).coerceIn(84, 99)
                                } else {
                                    90
                                }
                                _state.value = RootfsState.Installing(
                                    phase = RootfsPhase.Extracting,
                                    progress = progress,
                                    message = "正在写入系统盘",
                                    downloaded = consumed,
                                    total = archiveLength,
                                )
                            }
                        }
                        output.fd.sync()
                    }
                }
            }
            if (stageFile.length() < 1024L * 1024L) {
                throw IOException("系统镜像解压结果异常（${stageFile.length()} 字节）")
            }
        } catch (cancel: CancellationException) {
            WizardLogger.i(TAG, "写入系统盘已取消")
            stageFile.delete()
            throw cancel
        } catch (error: ExtractionError) {
            stageFile.delete()
            throw error
        } catch (error: Throwable) {
            stageFile.delete()
            throw ExtractionError(error.message ?: "系统镜像无法解压", error)
        }

        val hadOld = systemDisk.exists()
        backupFile.delete()
        prevMarkerFile.delete()
        if (hadOld) {
            runCatching {
                if (markerFile.isFile) markerFile.copyTo(prevMarkerFile, overwrite = true)
            }
        }
        if (hadOld && !systemDisk.renameTo(backupFile)) {
            stageFile.delete()
            prevMarkerFile.delete()
            throw ExtractionError("无法替换旧系统盘")
        }
        if (!stageFile.renameTo(systemDisk)) {
            if (hadOld) backupFile.renameTo(systemDisk)
            stageFile.delete()
            prevMarkerFile.delete()
            throw ExtractionError("无法启用新系统盘")
        }
        systemDisk.setReadable(true, false)
        systemDisk.setWritable(true, false)
        val markerWritten = runCatching {
            val tmp = File(envDir, "rootfs.json.tmp")
            tmp.writeText(
                JSONObject().apply {
                    put("version", manifest.rootfsVersion)
                    put("sha256", manifest.rootfsSha256)
                    put("size", systemDisk.length())
                    put("installedAtMs", System.currentTimeMillis())
                    if (hadOld) put("pendingHealth", true)
                }.toString(),
            )
            if (!tmp.renameTo(markerFile)) {
                markerFile.delete()
                if (!tmp.renameTo(markerFile)) error("无法启用新标记")
            }
        }.isSuccess
        if (!markerWritten) {
            runCatching { systemDisk.delete() }
            if (hadOld) backupFile.renameTo(systemDisk)
            if (prevMarkerFile.isFile) {
                runCatching { prevMarkerFile.copyTo(markerFile, overwrite = true) }
            }
            prevMarkerFile.delete()
            throw ExtractionError("无法写入系统镜像标记")
        }
        runCatching { partFile.delete() }
        WizardLogger.i(
            TAG,
            "系统盘已启用：${systemDisk.absolutePath}（${systemDisk.length()} 字节，旧盘已保留待健康检查）",
        )
    }

    /**
     * 恢复被中断的替换：临时文件清理；旧盘存在而正式盘缺失时恢复旧盘。
     * 若正式盘与备份盘同时存在，说明新系统盘尚未通过首次启动健康检查，
     * 必须保留备份盘等待确认或回滚，不能在这里直接删除。
     */
    private fun recoverInterruptedInstall() {
        runCatching { stageFile.delete() }
        if (!systemDisk.exists() && backupFile.isFile) {
            if (runCatching { backupFile.renameTo(systemDisk) }.getOrDefault(false)) {
                if (prevMarkerFile.isFile) {
                    runCatching {
                        prevMarkerFile.copyTo(markerFile, overwrite = true)
                        prevMarkerFile.delete()
                    }
                }
            }
        }
        if (!backupFile.isFile) runCatching { prevMarkerFile.delete() }
    }

    private fun friendlyNetworkError(error: IOException): String = when (error) {
        is UnknownHostException -> "无法连接下载源，请检查网络"
        is SocketTimeoutException -> "下载超时，请检查网络后重试"
        is ConnectException -> "连接下载源失败，请检查网络后重试"
        is SSLException -> "安全连接失败，请检查系统时间与网络代理"
        else -> "网络中断，请检查网络后重试"
    }

    /** 文件的 SHA-256 */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private class DownloadError(message: String) : Exception(message)

    private class ExtractionError(message: String, cause: Throwable? = null) : Exception(message, cause)

    private companion object {
        const val TAG = "RootfsStore"
    }
}
