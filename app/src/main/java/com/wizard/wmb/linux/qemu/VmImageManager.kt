package com.wizard.wmb.linux.qemu

import android.content.Context
import com.wizard.wmb.linux.RootfsRemoteAsset
import com.wizard.wmb.linux.RootfsSource
import com.wizard.wmb.linux.RootfsStore
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.vpn.DownloadMirrors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

object VmPathConstants {
    const val ROOT_DIR = "linux-vm"
    const val DEFAULT_WORKSPACE_GUEST = "/root"
    const val HOSTSHARE_GUEST = "/mnt/host"
    const val DATA_MOUNT = "/data"
    const val AGENT_PORT_NAME = "org.wizard.agent"
    const val DATA_DISK_LABEL = "wmb-data"
    const val SYSTEM_DISK_LABEL = "wmb-system"
}

data class VmPaths(
    val rootDir: File,
    val imagesDir: File,
    val disksDir: File,
    val backupsDir: File,
    val runDir: File,
    val logsDir: File,
    val systemDisk: File,
    val dataDisk: File,
    val diagnosticsDir: File = File(rootDir, "diagnostics"),
) {
    val qmpSocket: File get() = File(runDir, "qmp.sock")
    val agentSocket: File get() = File(runDir, "agent.sock")
    val pidFile: File get() = File(runDir, "vm.pid")
    val serialLog: File get() = File(logsDir, "serial.log")
    val qemuLog: File get() = File(logsDir, "qemu.log")
    val agentLog: File get() = File(logsDir, "agent.log")
    val manifestFile: File get() = File(rootDir, "manifest.json")
    val portRulesFile: File get() = File(rootDir, "port-rules.json")
    val systemMarkerFile: File get() = File(disksDir, "system.marker.json")
}

enum class ImageInstallPhase(val label: String) {
    DOWNLOADING("下载虚拟机运行时"),
    VERIFYING("校验运行时资源"),
    STAGING("准备数据盘"),
    COMMITTING("写入虚拟机镜像标记"),
}

data class VmImageStatus(
    val installed: Boolean,
    val activeVersion: String?,
    val previousVersion: String?,
    val dataDiskExists: Boolean,
    val dataDiskBytes: Long,
    val dataFormatVersion: Int?,
)

data class VmInstallResult(
    val version: String,
    val installedAtMs: Long,
    val dataDiskCreated: Boolean,
)

interface VmImageManager {
    suspend fun status(): VmImageStatus

    /**
     * 确保 QEMU 运行时就绪：
     * 1. 若系统镜像尚未安装则先从 GitHub Release 下载解压为 system.ext4；
     * 2. 下载/校验内核、initramfs 与数据盘模板；
     * 3. 若数据盘不存在则解压数据盘模板并按目标容量扩容。
     */
    suspend fun prepare(
        onProgress: (phase: ImageInstallPhase, doneBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> },
    ): Result<VmInstallResult>

    suspend fun ensureDataDisk(sizeBytes: Long): Result<Unit>
    suspend fun resizeDataDisk(newSizeBytes: Long): Result<Unit>
    fun paths(): VmPaths
}

/**
 * QEMU 镜像管理器。
 *
 * 系统盘直接下载 GitHub Release 上预构建的 `wizard-system-*.ext4.gz`
 * （由 RootfsStore 解压为 system.ext4）；内核、initramfs 与 64MB 数据盘模板
 * 来自同一 Release。数据盘模板解压后稀疏增长到目标容量，guest 启动时由
 * initramfs 执行 resize2fs 扩展。
 */
class RootfsVmImageManager(
    private val context: Context,
    private val rootfs: RootfsStore,
) : VmImageManager {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followSslRedirects(true)
        .build()

    private val _paths = VmPaths(
        rootDir = File(context.filesDir, VmPathConstants.ROOT_DIR),
        imagesDir = File(File(context.filesDir, VmPathConstants.ROOT_DIR), "images"),
        disksDir = File(File(context.filesDir, VmPathConstants.ROOT_DIR), "disks"),
        backupsDir = File(File(context.filesDir, VmPathConstants.ROOT_DIR), "backups"),
        runDir = File(File(context.filesDir, VmPathConstants.ROOT_DIR), "run"),
        logsDir = File(File(context.filesDir, VmPathConstants.ROOT_DIR), "logs"),
        systemDisk = File(File(File(context.filesDir, VmPathConstants.ROOT_DIR), "disks"), "system.ext4"),
        dataDisk = File(File(File(context.filesDir, VmPathConstants.ROOT_DIR), "disks"), "data.ext4"),
    )

    override fun paths(): VmPaths = _paths

    private fun currentVersion(): String {
        val manifest = rootfs.manifest()
        val rootfsVer = manifest?.rootfsVersion?.takeIf { it.isNotBlank() } ?: "unknown"
        val vmVer = manifest?.vmVersion?.takeIf { it.isNotBlank() }
        return if (vmVer != null && vmVer != rootfsVer) "$rootfsVer+vm$vmVer" else rootfsVer
    }

    override suspend fun status(): VmImageStatus = withContext(Dispatchers.IO) {
        val version = currentVersion()
        val versionDir = File(_paths.imagesDir, version)
        val kernel = File(versionDir, "vmlinuz")
        val initramfs = File(versionDir, "initramfs.cpio")
        val manifest = rootfs.manifest()
        val rootfsSha = manifest?.rootfsSha256.orEmpty()
        val installed = rootfs.isInstalled() && rootfsSha.isNotBlank() &&
            kernel.isFile && initramfs.isFile &&
            _paths.systemDisk.isFile && _paths.systemDisk.length() > 0L
        val active = readJson(_paths.manifestFile)?.optString("activeSystemVersion")?.takeIf { it.isNotBlank() }
        VmImageStatus(
            installed = installed,
            activeVersion = active ?: version,
            previousVersion = null,
            dataDiskExists = _paths.dataDisk.isFile,
            dataDiskBytes = if (_paths.dataDisk.isFile) _paths.dataDisk.length() else 0L,
            dataFormatVersion = 1,
        )
    }

    override suspend fun prepare(
        onProgress: (phase: ImageInstallPhase, doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<VmInstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            ensureDirs()
            if (!rootfs.isInstalled()) {
                WizardLogger.i("RootfsVmImageManager", "系统镜像尚未安装，先从 GitHub Release 下载单一系统包")
                val installed = rootfs.install()
                check(installed) { "系统镜像下载或安装失败，请重试" }
            }
            val manifest = rootfs.manifest() ?: error("环境清单缺失")
            val kernelAsset = manifest.vmKernel ?: error("环境清单缺少 QEMU 内核下载地址（vm.kernel）")
            val initramfsAsset = manifest.vmInitramfs ?: error("环境清单缺少 QEMU initramfs 下载地址（vm.initramfs）")
            val version = currentVersion()
            val versionDir = File(_paths.imagesDir, version).apply { mkdirs() }
            val totalBytes = (kernelAsset.size + initramfsAsset.size).coerceAtLeast(1L)
            var lastReported = -1L
            var doneBytes = 0L
            fun report(phase: ImageInstallPhase) {
                if (doneBytes != lastReported || phase != ImageInstallPhase.DOWNLOADING) {
                    lastReported = doneBytes
                    onProgress(phase, doneBytes, totalBytes)
                }
            }
            report(ImageInstallPhase.DOWNLOADING)
            downloadAsset(kernelAsset, File(versionDir, "vmlinuz")) { delta ->
                doneBytes += delta
                report(ImageInstallPhase.DOWNLOADING)
            }
            downloadAsset(initramfsAsset, File(versionDir, "initramfs.cpio")) { delta ->
                doneBytes += delta
                report(ImageInstallPhase.DOWNLOADING)
            }
            report(ImageInstallPhase.VERIFYING)
            require(kernelAsset.sha256.isBlank() || sha256(File(versionDir, "vmlinuz")) == kernelAsset.sha256) {
                "QEMU 内核 SHA-256 校验失败"
            }
            require(initramfsAsset.sha256.isBlank() || sha256(File(versionDir, "initramfs.cpio")) == initramfsAsset.sha256) {
                "QEMU initramfs SHA-256 校验失败"
            }
            report(ImageInstallPhase.STAGING)
            val dataCreated = ensureDataDiskLocked(DEFAULT_DATA_DISK_BYTES)
            report(ImageInstallPhase.COMMITTING)
            val now = System.currentTimeMillis()
            writeJson(
                _paths.manifestFile,
                JSONObject()
                    .put("activeSystemVersion", version)
                    .put("rootfsVersion", manifest.rootfsVersion)
                    .put("rootfsSha256", manifest.rootfsSha256)
                    .put("kernelSha256", kernelAsset.sha256)
                    .put("initramfsSha256", initramfsAsset.sha256)
                    .put("dataFormatVersion", 1)
                    .put("installedAtMs", now),
            )
            writeJson(
                _paths.systemMarkerFile,
                JSONObject()
                    .put("rootfsVersion", manifest.rootfsVersion)
                    .put("rootfsSha256", manifest.rootfsSha256),
            )
            WizardLogger.i("RootfsVmImageManager", "QEMU 运行时就绪：$version（dataCreated=$dataCreated）")
            VmInstallResult(version, now, dataCreated)
        }
    }

    override suspend fun ensureDataDisk(sizeBytes: Long): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            ensureDirs()
            ensureDataDiskLocked(DEFAULT_DATA_DISK_BYTES)
            val target = sizeBytes.coerceAtLeast(_paths.dataDisk.length())
            if (target > _paths.dataDisk.length()) {
                java.io.RandomAccessFile(_paths.dataDisk, "rw").use { it.setLength(target) }
            }
            Unit
        }
    }

    override suspend fun resizeDataDisk(newSizeBytes: Long): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(newSizeBytes > 0) { "数据盘大小必须大于 0" }
            val current = if (_paths.dataDisk.isFile) _paths.dataDisk.length() else 0L
            require(newSizeBytes >= current) { "数据盘不支持缩容：当前 $current，目标 $newSizeBytes" }
            _paths.dataDisk.parentFile?.mkdirs()
            java.io.RandomAccessFile(_paths.dataDisk, "rw").use { it.setLength(newSizeBytes) }
            Unit
        }
    }

    /** 若数据盘不存在则从 Release 下载 64MB 模板并解压，再稀疏增长到目标容量 */
    private suspend fun ensureDataDiskLocked(sizeBytes: Long): Boolean {
        if (_paths.dataDisk.isFile && _paths.dataDisk.length() > 0L) return false
        val manifest = rootfs.manifest() ?: error("环境清单缺失")
        val asset = manifest.vmData ?: error("环境清单缺少数据盘模板下载地址（vm.data）")
        val template = File(_paths.imagesDir, "data.ext4.gz")
        val templateAsset = asset.copy(
            sha256 = asset.sha256,
            size = asset.size,
        )
        downloadAsset(templateAsset, template) {}
        require(asset.sha256.isBlank() || sha256(template) == asset.sha256) { "数据盘模板 SHA-256 校验失败" }
        val temp = File(_paths.disksDir, "data.ext4.new")
        temp.delete()
        try {
            GZIPInputStream(FileInputStream(template), 64 * 1024).use { gzip ->
                FileOutputStream(temp).use { output -> gzip.copyTo(output, 64 * 1024) }
            }
            if (temp.length() < 1024L * 1024L) error("数据盘模板解压结果异常（${temp.length()} 字节）")
            if (_paths.dataDisk.exists()) _paths.dataDisk.delete()
            if (!temp.renameTo(_paths.dataDisk)) error("无法启用数据盘")
        } finally {
            temp.delete()
        }
        val target = sizeBytes.coerceAtLeast(2L * 1024 * 1024 * 1024)
        java.io.RandomAccessFile(_paths.dataDisk, "rw").use { it.setLength(target) }
        WizardLogger.i("RootfsVmImageManager", "数据盘模板已展开并扩容到 ${_paths.dataDisk.length()} 字节")
        return true
    }

    private suspend fun downloadAsset(asset: RootfsRemoteAsset, dest: File, onBytes: (Long) -> Unit) {
        currentCoroutineContext().ensureActive()
        dest.parentFile?.mkdirs()
        if (dest.isFile && dest.length() > 0L && (asset.sha256.isBlank() || sha256(dest) == asset.sha256)) return
        if (asset.url.startsWith("asset://")) {
            val path = asset.url.removePrefix("asset://")
            context.assets.open(path).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            dest.setReadable(true, false)
            return
        }
        val part = File(dest.parentFile, dest.name + ".part")
        val sources = assetSources(asset)
        var lastError: Throwable? = null
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            try {
                downloadAssetFrom(source, asset, part, dest)
                onBytes(dest.length())
                return
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                lastError = t
                WizardLogger.w("RootfsVmImageManager", "运行时资源下载源失败（${source.name} ${source.url}）：${t.message}")
                // 校验失败或源不可用：清掉本次半成品，换下一个来源重试
                part.delete()
            }
        }
        throw lastError ?: IOException("运行时资源下载失败：" + asset.url)
    }

    /** 与系统镜像清单共用 GitHub 代理镜像；未开启镜像或非 GitHub 地址时只保留原始直连 */
    private fun assetSources(asset: RootfsRemoteAsset): List<RootfsSource> {
        val candidates = mutableListOf<RootfsSource>()
        if (DownloadMirrors.enabled) {
            val fileName = asset.url.substringAfterLast('/')
            val releaseMarker = "/releases/download/"
            rootfs.manifest()?.sources?.forEach { source ->
                val idx = source.url.indexOf(releaseMarker)
                if (idx > 0 && fileName.isNotBlank()) {
                    val base = source.url.substring(0, source.url.lastIndexOf('/') + 1)
                    candidates.add(RootfsSource(source.name, base + fileName))
                }
            }
        }
        candidates.add(RootfsSource("GitHub 直连", asset.url))
        return candidates.distinctBy { it.url }
    }

    private suspend fun downloadAssetFrom(
        source: RootfsSource,
        asset: RootfsRemoteAsset,
        part: File,
        dest: File,
    ) {
        var existing = if (part.isFile) part.length() else 0L
        if (asset.size > 0 && existing >= asset.size) {
            if (asset.sha256.isBlank() || sha256(part) == asset.sha256) {
                if (!part.renameTo(dest)) {
                    dest.delete()
                    if (!part.renameTo(dest)) part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                dest.setReadable(true, false)
                return
            }
            part.delete()
            existing = 0L
        }
        val builder = Request.Builder().url(source.url).header("User-Agent", "Wizard MagicBox")
        if (existing > 0) builder.header("Range", "bytes=$existing-")
        val call = client.newCall(builder.build())
        val job = currentCoroutineContext().job
        val cancelHandle = job?.invokeOnCompletion { cause -> if (cause != null) runCatching { call.cancel() } }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("下载失败 HTTP ${response.code}：${source.url}")
                val append = response.code == 206 && existing > 0
                if (!append) existing = 0L
                val body = response.body ?: throw IOException("下载内容为空")
                FileOutputStream(part, append).use { output ->
                    body.source().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (asset.size > 0 && part.length() != asset.size) {
                    throw IOException("下载大小不完整（期望 ${asset.size}，实际 ${part.length()}）")
                }
                if (asset.sha256.isNotBlank() && sha256(part) != asset.sha256) {
                    throw IOException("SHA-256 校验失败")
                }
                if (!part.renameTo(dest)) {
                    dest.delete()
                    if (!part.renameTo(dest)) part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                dest.setReadable(true, false)
            }
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun ensureDirs() {
        listOf(
            _paths.rootDir, _paths.imagesDir, _paths.disksDir, _paths.backupsDir,
            _paths.runDir, _paths.logsDir, _paths.diagnosticsDir,
        ).forEach { it.mkdirs() }
    }

    private fun readJson(file: File): JSONObject? = runCatching {
        if (!file.isFile) null else JSONObject(file.readText())
    }.getOrNull()

    private fun writeJson(file: File, json: JSONObject) {
        file.parentFile?.mkdirs()
        file.writeText(json.toString(2))
    }

    private fun sha256(file: File): String {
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

    private companion object {
        const val DEFAULT_DATA_DISK_BYTES = 8L * 1024 * 1024 * 1024
    }
}
