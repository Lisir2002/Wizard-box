package com.wizard.wmb.linux.qemu

import android.content.Context
import com.wizard.wmb.linux.RootfsRemoteAsset
import com.wizard.wmb.linux.RootfsStore
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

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
    DOWNLOADING("下载 QEMU 运行时"),
    VERIFYING("校验运行时资源"),
    STAGING("生成虚拟机系统盘"),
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
     * 1. 若 rootfs 尚未安装则先从 GitHub Release 安装（与极速模式共用同一 rootfs 包）；
     * 2. 从同一个 GitHub Release 下载/校验内核与 initramfs；
     * 3. 用已安装 rootfs 通过 mke2fs 生成持久系统盘（rootfs 更新时自动重建）；
     * 4. 准备空数据盘文件系统。
     */
    suspend fun prepare(
        onProgress: (phase: ImageInstallPhase, doneBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> },
    ): Result<VmInstallResult>

    suspend fun ensureDataDisk(sizeBytes: Long): Result<Unit>
    suspend fun resizeDataDisk(newSizeBytes: Long): Result<Unit>
    fun paths(): VmPaths
}

/**
 * 从单一 rootfs 包派生的 QEMU 镜像管理器。
 *
 * 不再内置第二套精简 system.ext4：VM 的内核/initramfs 从 GitHub Release 下载，
 * 持久化系统盘直接由已安装的 rootfs 目录通过 mke2fs -d 生成，两个引擎因此共享同一份
 * 系统内容；工作区由宿主统一目录经 9p 挂载给 guest。
 */
class RootfsVmImageManager(
    private val context: Context,
    private val rootfs: RootfsStore,
    private val diskBuilder: suspend (dest: File, label: String, sizeBytes: Long, sourceDir: File?) -> Result<Unit>,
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
        return if (vmVer != null) "$rootfsVer+vm$vmVer" else rootfsVer
    }

    override suspend fun status(): VmImageStatus = withContext(Dispatchers.IO) {
        val version = currentVersion()
        val versionDir = File(_paths.imagesDir, version)
        val kernel = File(versionDir, "vmlinuz")
        val initramfs = File(versionDir, "initramfs.cpio")
        val rootfsSha = rootfs.manifest()?.rootfsSha256.orEmpty()
        val marker = readJson(_paths.systemMarkerFile)
        val systemFresh = _paths.systemDisk.isFile && _paths.systemDisk.length() > 0L &&
            marker?.optString("rootfsSha256") == rootfsSha && marker?.optString("rootfsVersion") == rootfs.manifest()?.rootfsVersion
        val installed = rootfs.isInstalled() && rootfsSha.isNotBlank() &&
            kernel.isFile && initramfs.isFile && systemFresh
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
                WizardLogger.i("RootfsVmImageManager", "rootfs 尚未安装，先从 GitHub Release 安装单一 rootfs 包")
                val installed = rootfs.install()
                check(installed) { "rootfs 包下载或安装失败，请重试" }
            }
            val manifest = rootfs.manifest() ?: error("rootfs 清单缺失")
            val kernelAsset = manifest.vmKernel ?: error("rootfs 清单缺少 QEMU 内核下载地址（vm.kernel）")
            val initramfsAsset = manifest.vmInitramfs ?: error("rootfs 清单缺少 QEMU initramfs 下载地址（vm.initramfs）")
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
            val rootfsVer = manifest.rootfsVersion
            val marker = readJson(_paths.systemMarkerFile)
            val systemFresh = _paths.systemDisk.isFile && marker?.optString("rootfsSha256") == manifest.rootfsSha256 &&
                marker?.optString("rootfsVersion") == rootfsVer
            if (!systemFresh) {
                val sourceBytes = rootfsTreeBytes(rootfs.rootfsDir)
                val targetBytes = ((sourceBytes + 768L * 1024 * 1024) / (256L * 1024 * 1024) * (256L * 1024 * 1024))
                    .coerceAtLeast(2L * 1024 * 1024 * 1024)
                WizardLogger.i(
                    "RootfsVmImageManager",
                    "由同一 rootfs 生成持久系统盘：${rootfsVer}，源 ${sourceBytes} 字节，逻辑大小 ${targetBytes} 字节",
                )
                diskBuilder(_paths.systemDisk, VmPathConstants.SYSTEM_DISK_LABEL, targetBytes, rootfs.rootfsDir)
                    .getOrElse { error("生成 QEMU 系统盘失败：${it.message}") }
                writeJson(
                    _paths.systemMarkerFile,
                    JSONObject()
                        .put("rootfsVersion", rootfsVer)
                        .put("rootfsSha256", manifest.rootfsSha256)
                        .put("builtAtMs", System.currentTimeMillis()),
                )
            }
            report(ImageInstallPhase.COMMITTING)
            val now = System.currentTimeMillis()
            writeJson(
                _paths.manifestFile,
                JSONObject()
                    .put("activeSystemVersion", version)
                    .put("rootfsVersion", rootfsVer)
                    .put("rootfsSha256", manifest.rootfsSha256)
                    .put("kernelSha256", kernelAsset.sha256)
                    .put("initramfsSha256", initramfsAsset.sha256)
                    .put("dataFormatVersion", 1)
                    .put("installedAtMs", now),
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

    private suspend fun ensureDataDiskLocked(sizeBytes: Long): Boolean {
        if (_paths.dataDisk.isFile && _paths.dataDisk.length() > 0L) return false
        val target = sizeBytes.coerceAtLeast(2L * 1024 * 1024 * 1024)
        diskBuilder(_paths.dataDisk, VmPathConstants.DATA_DISK_LABEL, target, null)
            .getOrElse { error("生成 QEMU 数据盘失败：${it.message}") }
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
        var existing = if (part.isFile) part.length() else 0L
        if (asset.size > 0 && existing >= asset.size) {
            if (asset.sha256.isBlank() || sha256(part) == asset.sha256) {
                part.renameTo(dest)
                return
            }
            part.delete()
            existing = 0L
        }
        val builder = Request.Builder().url(asset.url).header("User-Agent", "Wizard MagicBox")
        if (existing > 0) builder.header("Range", "bytes=$existing-")
        val call = client.newCall(builder.build())
        val job = currentCoroutineContext().job
        val cancelHandle = job?.invokeOnCompletion { cause -> if (cause != null) runCatching { call.cancel() } }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("下载失败 HTTP ${response.code}：${asset.url}")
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
                            onBytes(read.toLong())
                        }
                    }
                }
            }
            if (!part.renameTo(dest)) {
                dest.delete()
                if (!part.renameTo(dest)) part.copyTo(dest, overwrite = true)
                part.delete()
            }
            dest.setReadable(true, false)
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun rootfsTreeBytes(dir: File): Long = runCatching {
        dir.walkTopDown().filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.sumOf { it.length() }
    }.getOrDefault(0L)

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
