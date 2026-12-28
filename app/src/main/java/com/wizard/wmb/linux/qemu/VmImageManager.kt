package com.wizard.wmb.linux.qemu

import android.content.Context
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

object VmPathConstants {
    const val ROOT_DIR = "linux-vm"
    const val SHARED_DOCUMENTS_DIR = "WizardMagicBox"
    const val DEFAULT_WORKSPACE_GUEST = "/root"
    const val HOSTSHARE_GUEST = "/mnt/host"
    const val DATA_MOUNT = "/data"
    const val AGENT_PORT_NAME = "org.wizard.agent"
    const val DATA_DISK_LABEL = "wmb-data"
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
}

data class VmAsset(
    val url: String,
    val mirrors: List<String> = emptyList(),
    val sha256: String = "",
    val size: Long = 0,
)

data class QemuVmManifest(
    val version: String,
    val alpine: String,
    val qemuVersion: String,
    val kernel: VmAsset,
    val initramfs: VmAsset,
    val system: VmAsset,
    val dataTemplate: VmAsset? = null,
    val dataTemplateSizeBytes: Long = 8L * 1024 * 1024 * 1024,
)

enum class ImageInstallPhase { DOWNLOADING, VERIFYING, STAGING, COMMITTING }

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
    suspend fun install(
        manifest: QemuVmManifest,
        onProgress: (phase: ImageInstallPhase, doneBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> },
    ): Result<VmInstallResult>

    suspend fun upgrade(
        manifest: QemuVmManifest,
        onProgress: (ImageInstallPhase) -> Unit = {},
    ): Result<Unit>

    suspend fun rollbackToPrevious(): Result<Unit>
    suspend fun ensureDataDisk(sizeBytes: Long): Result<Unit>
    suspend fun resizeDataDisk(newSizeBytes: Long): Result<Unit>
    fun paths(): VmPaths
}

/**
 * QEMU 镜像与数据盘管理（Phase 1 内置资产版）。
 *
 * Phase 1 先使用 APK 内置的 kernel/initramfs/system/data 模板完成系统层闭环；
 * 接口与 manifest 字段按正式设计保留，Phase 2 切换为远端 Release 下载与断点续传。
 */
class BundledVmImageManager(
    private val context: Context,
    private val rootDir: File = File(context.filesDir, VmPathConstants.ROOT_DIR),
) : VmImageManager {

    private val _paths = VmPaths(
        rootDir = rootDir,
        imagesDir = File(rootDir, "images"),
        disksDir = File(rootDir, "disks"),
        backupsDir = File(rootDir, "backups"),
        runDir = File(rootDir, "run"),
        logsDir = File(rootDir, "logs"),
        systemDisk = File(File(rootDir, "disks"), "system.ext4"),
        dataDisk = File(File(rootDir, "disks"), "data.ext4"),
    )

    override fun paths(): VmPaths = _paths

    override suspend fun status(): VmImageStatus = withContext(Dispatchers.IO) {
        val manifest = readManifest()
        val active = manifest?.optString("activeSystemVersion")?.takeIf { it.isNotBlank() }
        val previous = manifest?.optString("previousSystemVersion")?.takeIf { it.isNotBlank() }
        val systemOk = active != null && File(File(_paths.imagesDir, active), "vmlinuz").isFile &&
            File(File(_paths.imagesDir, active), "initramfs.cpio").isFile &&
            File(File(_paths.imagesDir, active), "system.ext4").isFile
        VmImageStatus(
            installed = systemOk,
            activeVersion = active,
            previousVersion = previous,
            dataDiskExists = _paths.dataDisk.isFile,
            dataDiskBytes = if (_paths.dataDisk.isFile) _paths.dataDisk.length() else 0L,
            dataFormatVersion = manifest?.optInt("dataFormatVersion")?.takeIf { it > 0 } ?: 1,
        )
    }

    override suspend fun install(
        manifest: QemuVmManifest,
        onProgress: (ImageInstallPhase, Long, Long) -> Unit,
    ): Result<VmInstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            ensureDirs()
            val versionDir = File(_paths.imagesDir, manifest.version)
            val total = listOf(manifest.kernel.size, manifest.initramfs.size, manifest.system.size)
                .sum().takeIf { it > 0 } ?: 1L
            var done = 0L
            onProgress(ImageInstallPhase.DOWNLOADING, 0, total)
            val staging = File(_paths.imagesDir, ".staging-${manifest.version}")
            staging.deleteRecursively()
            staging.mkdirs()
            copyAssetTo(manifest.kernel, File(staging, "vmlinuz")) { done += it; onProgress(ImageInstallPhase.DOWNLOADING, done, total) }
            copyAssetTo(manifest.initramfs, File(staging, "initramfs.cpio")) { done += it; onProgress(ImageInstallPhase.DOWNLOADING, done, total) }
            copyAssetTo(manifest.system, File(staging, "system.ext4")) { done += it; onProgress(ImageInstallPhase.DOWNLOADING, done, total) }
            onProgress(ImageInstallPhase.VERIFYING, done, total)
            listOf("vmlinuz", "initramfs.cpio", "system.ext4").forEach { name ->
                val file = File(staging, name)
                require(file.isFile && file.length() > 0) { "镜像组件缺失或为空：$name" }
            }
            onProgress(ImageInstallPhase.STAGING, done, total)
            val oldActive = readManifest()?.optString("activeSystemVersion")?.takeIf { it.isNotBlank() }
            if (versionDir.exists()) versionDir.deleteRecursively()
            if (!staging.renameTo(versionDir)) {
                staging.copyRecursively(versionDir, overwrite = true)
                staging.deleteRecursively()
            }
            if (_paths.systemDisk.exists()) _paths.systemDisk.delete()
            val systemCopy = File(versionDir, "system.ext4")
            // 系统盘是 512MB 稀疏 ext4 模板；按空洞复制，避免把未使用块实际写入 App 私有目录
            copyFileSparse(systemCopy, _paths.systemDisk)
            val dataCreated = ensureDataDiskLocked(manifest)
            onProgress(ImageInstallPhase.COMMITTING, total, total)
            val previous = oldActive?.takeIf { it != manifest.version }
            if (previous != null) {
                val oldSystem = File(File(_paths.imagesDir, previous), "system.ext4")
                if (oldSystem.isFile) runCatching {
                    copyFileSparse(oldSystem, File(_paths.backupsDir, "system-$previous.ext4"))
                }
            }
            val now = System.currentTimeMillis()
            writeManifest(
                JSONObject()
                    .put("activeSystemVersion", manifest.version)
                    .put("previousSystemVersion", previous ?: JSONObject.NULL)
                    .put("kernelSha256", manifest.kernel.sha256)
                    .put("initramfsSha256", manifest.initramfs.sha256)
                    .put("systemSha256", manifest.system.sha256)
                    .put("dataFormatVersion", 1)
                    .put("installedAtMs", now),
            )
            WizardLogger.i("VmImageManager", "QEMU 镜像已安装：${manifest.version}（dataCreated=$dataCreated）")
            VmInstallResult(manifest.version, now, dataCreated)
        }
    }

    override suspend fun upgrade(
        manifest: QemuVmManifest,
        onProgress: (ImageInstallPhase) -> Unit,
    ): Result<Unit> = install(manifest) { phase, _, _ -> onProgress(phase) }.map { Unit }

    override suspend fun rollbackToPrevious(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val manifest = readManifest() ?: throw IllegalStateException("没有可回滚的镜像记录")
            val current = manifest.optString("activeSystemVersion")
            val previous = manifest.optString("previousSystemVersion")
            if (previous.isBlank()) throw IllegalStateException("没有上一版系统镜像")
            val prevDir = File(_paths.imagesDir, previous)
            val prevSystem = File(prevDir, "system.ext4")
            if (!prevSystem.isFile) throw IllegalStateException("上一版系统盘不存在：$previous")
            copyFileSparse(prevSystem, _paths.systemDisk)
            manifest.put("activeSystemVersion", previous)
            manifest.put("previousSystemVersion", current)
            writeManifest(manifest)
        }
    }

    override suspend fun ensureDataDisk(sizeBytes: Long): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            ensureDirs()
            if (!_paths.dataDisk.exists()) {
                val template = bundledDataTemplate()
                template.copyTo(_paths.dataDisk, overwrite = false)
            }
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

    private fun ensureDataDiskLocked(manifest: QemuVmManifest): Boolean {
        if (_paths.dataDisk.isFile) return false
        val template = manifest.dataTemplate ?: BUNDLED_MANIFEST.dataTemplate
            ?: error("数据盘模板缺失")
        copyAssetTo(template, _paths.dataDisk) {}
        return true
    }

    private fun bundledDataTemplate(): File {
        val dest = File(File(context.cacheDir, "qemu-template"), "data.ext4")
        if (dest.isFile && dest.length() > 0) return dest
        dest.parentFile?.mkdirs()
        context.assets.open("qemu/phase0/data.ext4").use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        }
        return dest
    }

    private fun copyFileSparse(source: File, dest: File) {
        dest.parentFile?.mkdirs()
        java.io.RandomAccessFile(dest, "rw").use { out ->
            out.setLength(0)
            source.inputStream().use { input -> SparseFileCopy.copy(input, out) }
            out.setLength(source.length())
        }
    }

    private fun copyAssetTo(asset: VmAsset, dest: File, onBytes: (Long) -> Unit) {
        dest.parentFile?.mkdirs()
        val url = asset.url
        if (url.startsWith("asset://")) {
            val assetPath = url.removePrefix("asset://")
            context.assets.open(assetPath).use { input ->
                java.io.RandomAccessFile(dest, "rw").use { out ->
                    out.setLength(0)
                    // 512MB 模板按 4MB 聚合进度，避免数千次 Preparing 状态更新阻塞主线程
                    var pending = 0L
                    SparseFileCopy.copy(input, out) { read ->
                        pending += read
                        if (pending >= PROGRESS_REPORT_BYTES) {
                            onBytes(pending)
                            pending = 0
                        }
                    }
                    if (pending > 0) onBytes(pending)
                    if (out.length() <= 0L) error("资产为空：$assetPath")
                }
            }
            return
        }
        throw UnsupportedOperationException("Phase 1 仅支持 APK 内置镜像资产，远端下载在 Phase 2 接入：$url")
    }

    private fun ensureDirs() {
        listOf(
            _paths.rootDir, _paths.imagesDir, _paths.disksDir, _paths.backupsDir,
            _paths.runDir, _paths.logsDir, _paths.diagnosticsDir,
        ).forEach { it.mkdirs() }
    }

    private fun readManifest(): JSONObject? = runCatching {
        if (!_paths.manifestFile.isFile) null else JSONObject(_paths.manifestFile.readText())
    }.getOrNull()

    private fun writeManifest(json: JSONObject) {
        _paths.rootDir.mkdirs()
        _paths.manifestFile.writeText(json.toString(2))
    }

    companion object {
        private const val PROGRESS_REPORT_BYTES = 4L * 1024 * 1024
        const val BUNDLED_VERSION = "phase1-1"

        val BUNDLED_MANIFEST = QemuVmManifest(
            version = BUNDLED_VERSION,
            alpine = "3.25.1",
            qemuVersion = "11.1.2",
            kernel = VmAsset("asset://qemu/phase0/vmlinuz", sha256 = "53f822dc351163cb7390fcee702a6f89edcac0d26a6224f9d861592eeea4873c", size = 15_094_764),
            initramfs = VmAsset("asset://qemu/phase0/initramfs.cpio", sha256 = "c85c7f5e90e7efe663430d991787b0a72d8947fe1877e2319da4117188523910", size = 4_631_779),
            system = VmAsset("asset://qemu/phase0/system.ext4", sha256 = "0e526f09c15b74ae902801be11776297d9e1a83e21968fb07c81b0bdd04e4c43", size = 536_870_912),
            dataTemplate = VmAsset("asset://qemu/phase0/data.ext4", sha256 = "556cc950a8f7cf125fd6357928990ee8ae6d594b9aa05e22da4e0b65e513c738", size = 33_554_432),
        )
    }
}