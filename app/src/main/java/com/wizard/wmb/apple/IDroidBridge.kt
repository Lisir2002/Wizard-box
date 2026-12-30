package com.wizard.wmb.apple

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import java.io.File

/** MagicBox 内置 Apple 实验环境的运行状态。 */
data class IDroidRuntimeState(
    val firmwareInstalled: Boolean,
    val running: Boolean,
    val activeDevice: String,
)

/**
 * MagicBox 主进程访问内置 iDroid 的唯一桥接面。
 *
 * iDroid 的代码、资源与原生库已编入同一个 APK，但全部 Activity/Service/Provider 都固定在
 * `:idroid` / `:idroid_watch` 进程，数据目录固定在 `files/apple` 与 `cache/apple`。
 * 这里只负责状态查询、启动内部页面和向 :idroid 进程的控制服务发送停止/删除指令，
 * 不在主进程加载 iDroid 原生库，也不与 QEMU/Linux 虚拟机共享任何参数或文件。
 */
object IDroidBridge {
    private const val PROCESS_SERVICE = "com.wizard.wmb.idroid.IdroidControlService"
    private const val ACTION_STOP = "com.wizard.wmb.idroid.action.STOP"
    private const val ACTION_DELETE = "com.wizard.wmb.idroid.action.DELETE"
    private const val LAST_REPORT_CHARS = 24000

    private fun appleRoot(context: Context): File = File(context.filesDir, "apple")

    private fun deviceModel(context: Context): String = runCatching {
        val file = File(appleRoot(context), "device")
        if (file.exists()) file.readText().trim() else ""
    }.getOrDefault("").ifEmpty { "iPhone14,7" }

    private fun deviceSubdir(model: String): String? = when (model) {
        "iPad14,1" -> "pad"
        "MacBookAir10,1" -> "mac"
        "Watch7,1" -> "watch"
        "AppleTV14,1" -> "tv"
        "HomeAccessory17,1" -> "homeview"
        "RealityDevice14,1" -> "vision"
        else -> null
    }

    /** 与内置 iDroid 的 Kernel.hasFirmware 等价，但主进程只读文件系统，不加载 iDroid 类。 */
    private fun hasFirmware(context: Context): Boolean {
        val sub = deviceSubdir(deviceModel(context))
        val home = if (sub == null) appleRoot(context) else File(appleRoot(context), sub)
        return File(home, "root/sbin/launchd").exists()
    }

    /** 扫描 /proc/<pid>/exe 判断是否有 libikernel.so 在运行（同一 UID，不依赖跨进程静态状态）。 */
    private fun isGuestRunning(): Boolean {
        val entries = File("/proc").listFiles() ?: return false
        for (entry in entries) {
            val first = entry.name.firstOrNull() ?: continue
            if (!first.isDigit()) continue
            try {
                val target = File(entry, "exe").canonicalPath
                if (target.endsWith("/libikernel.so") || target.endsWith("!/lib/arm64-v8a/libikernel.so")) {
                    return true
                }
            } catch (_: Throwable) {
                // 其他进程或无权限读取的条目直接跳过
            }
        }
        return false
    }

    private fun deviceName(model: String): String = when (model) {
        "iPhone14,7" -> "iPhone 14"
        "iPad14,1" -> "iPad mini (6th generation)"
        "MacBookAir10,1" -> "MacBook Air"
        "Watch7,1" -> "Apple Watch Series 9"
        "AppleTV14,1" -> "Apple TV 4K"
        "HomeAccessory17,1" -> "Apple HomeView"
        "RealityDevice14,1" -> "Apple Vision Pro"
        else -> model
    }

    fun runtimeState(context: Context): IDroidRuntimeState {
        val installed = runCatching { hasFirmware(context) }.getOrDefault(false)
        val running = runCatching { isGuestRunning() }.getOrDefault(false)
        val device = runCatching { deviceName(deviceModel(context)) }.getOrDefault("iPhone 14")
        return IDroidRuntimeState(firmwareInstalled = installed, running = running, activeDevice = device)
    }

    private fun startInternal(context: Context, className: String): Boolean = runCatching {
        traceStartup(context, "launch-request class=$className running=${isGuestRunning()}")
        if (className == "MainActivity") {
            // 旧报告会让“本次没有写出报告”与“上次失败”混淆；新一次启动只保留链路追踪。
            runCatching { File(appleRoot(context), "startup-report.txt").delete() }
        }
        val intent = Intent().setClassName(context.packageName, "com.wizard.wmb.idroid.$className")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        traceStartup(context, "launch-issued class=$className")
        true
    }.onFailure { traceStartup(context, "launch-failed class=$className: ${it.javaClass.name}: ${it.message}") }
        .getOrDefault(false)

    private fun startControl(context: Context, action: String): Boolean = runCatching {
        val intent = Intent().setClassName(context.packageName, PROCESS_SERVICE).setAction(action)
        context.startService(intent)
        true
    }.getOrDefault(false)

    /** 启动内置 iDroid：未准备好固件时进入它自己的首次配置向导，否则进入 iPhone 环境。 */
    fun launch(context: Context): Boolean =
        if (runtimeState(context).firmwareInstalled) startInternal(context, "MainActivity")
        else startInternal(context, "SetupActivity")

    fun launchSetup(context: Context): Boolean = startInternal(context, "SetupActivity")

    fun launchSettings(context: Context): Boolean = startInternal(context, "SettingsActivity")

    fun stop(context: Context): Boolean = startControl(context, ACTION_STOP)

    fun deleteSystem(context: Context): Boolean = startControl(context, ACTION_DELETE)

    fun openUrl(context: Context, url: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** 最近一次 Apple 启动诊断（由 :idroid 进程写入 files/apple/startup-report.txt）。 */
    private const val TRACE_NAME = "startup-trace.txt"
    private const val TRACE_MAX_CHARS = 16000

    /** 启动链路里程碑：主进程与 :idroid 进程共用同一份追加文件，任何一步退出都能留下现场。 */
    fun traceStartup(context: Context, phase: String) {
        runCatching {
            val root = appleRoot(context)
            if (!root.exists()) root.mkdirs()
            val file = File(root, TRACE_NAME)
            val line = "${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())}" +
                " pid=${runCatching { android.os.Process.myPid() }.getOrDefault(-1)}" +
                " tid=${Thread.currentThread().name} $phase\n"
            val bytes = line.toByteArray(Charsets.UTF_8)
            java.io.RandomAccessFile(file, "rw").use { raf ->
                var len = raf.length()
                val keep = (TRACE_MAX_CHARS - bytes.size).coerceAtLeast(0).toLong()
                if (len > keep) {
                    raf.seek(len - keep)
                    val tail = ByteArray(keep.toInt())
                    raf.readFully(tail)
                    raf.setLength(0)
                    raf.seek(0)
                    raf.write(tail)
                    len = keep
                }
                raf.seek(len)
                raf.write(bytes)
            }
        }
    }

    private fun tailText(file: File, maxChars: Int): String = runCatching {
        if (!file.isFile) return@runCatching ""
        java.io.RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val n = minOf(len, maxChars.toLong()).toInt()
            val buf = ByteArray(n)
            raf.seek(len - n)
            raf.readFully(buf)
            String(buf, Charsets.UTF_8).trim()
        }
    }.getOrDefault("")

    private fun newestLog(context: Context, prefix: String): File? = runCatching {
        File(context.filesDir, "logs").listFiles()
            ?.filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".log") }
            ?.maxByOrNull { it.lastModified() }
    }.getOrNull()

    /**
     * 最近一次启动的全部现场：崩溃快照、启动链路、启动报告、Apple 进程日志。
     * 即使失败发生在 Kernel.boot 之前，也没有 startup-report.txt，页面仍会显示链路与崩溃记录。
     */
    fun lastBootReport(context: Context): String? = runCatching {
        val root = appleRoot(context)
        val trace = tailText(File(root, TRACE_NAME), 4000)
        val crash = latestCrashForBoot(context, root, trace)
        val report = tailText(File(root, "startup-report.txt"), LAST_REPORT_CHARS)
        val processLog = newestLog(context, "apple-")?.let { tailText(it, 3000) }.orEmpty()
        val out = StringBuilder()
        if (crash.isNotEmpty()) out.append("--- 崩溃快照 ---\n").append(crash).append("\n\n")
        if (trace.isNotEmpty()) out.append("--- 启动链路 ---\n").append(trace).append("\n\n")
        if (report.isNotEmpty()) out.append("--- 启动报告 ---\n").append(report).append("\n\n")
        if (processLog.isNotEmpty()) out.append("--- Apple 进程日志尾部 ---\n").append(processLog).append('\n')
        out.toString().trim().take(LAST_REPORT_CHARS).ifEmpty { null }
    }.getOrNull()

    /**
     * 只把属于最近一次启动的崩溃快照放进诊断卡；早于最近一次 launch-request / 启动报告的历史崩溃
     * 不应在环境已经成功启动并正常退出后继续显示，避免把旧版本问题误判为本次崩溃。
     */
    private fun latestCrashForBoot(context: Context, root: File, trace: String): String {
        val file = newestLog(context, "crash-apple-") ?: return ""
        var latestLaunchMs = trace.lineSequence()
            .filter { it.contains("launch-request") || it.contains("idroid-attach") }
            .mapNotNull { traceTimeMs(it) }
            .maxOrNull() ?: 0L
        val reportFile = File(root, "startup-report.txt")
        if (reportFile.isFile && tailText(reportFile, 1500).contains("phase=")) {
            latestLaunchMs = maxOf(latestLaunchMs, reportFile.lastModified())
        }
        if (!shouldShowCrashSnapshot(file.lastModified(), latestLaunchMs)) return ""
        return tailText(file, 5000)
    }

    private fun traceTimeMs(line: String): Long? = runCatching {
        if (line.length < 23) return null
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .parse(line.substring(0, 23))?.time
    }.getOrNull()

    internal fun shouldShowCrashSnapshot(crashAtMs: Long, latestLaunchMs: Long): Boolean =
        latestLaunchMs <= 0L || crashAtMs + 1_000L >= latestLaunchMs

    /** iDroid 数据目录大小（files/apple）；由调用方放到 IO 线程执行。 */
    fun appleDataBytes(context: Context): Long {
        val base = appleRoot(context)
        if (!base.exists()) return 0L
        return runCatching {
            base.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    /** 读取本机条件，用于内置环境页的前置检测；不探测也不干预 iDroid 自身进程。 */
    fun deviceProfile(context: Context): DeviceProfile {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memoryInfo)

        val availableStorage = runCatching {
            StatFs(context.filesDir.absolutePath).availableBytes
        }.getOrDefault(0L)

        val kernel = System.getProperty("os.version")?.trim().orEmpty().ifEmpty {
            runCatching {
                File("/proc/version").readText().trim().substringBefore(" ")
            }.getOrDefault("")
        }

        return DeviceProfile(
            androidApi = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            totalRamBytes = if (activityManager != null) memoryInfo.totalMem else 0L,
            availableStorageBytes = availableStorage,
            kernelVersionRaw = kernel,
        )
    }
}
