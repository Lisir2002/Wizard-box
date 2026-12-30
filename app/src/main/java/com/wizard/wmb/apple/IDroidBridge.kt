package com.wizard.wmb.apple

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import com.wizard.wmb.idroid.IdroidProcess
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
    fun runtimeState(context: Context): IDroidRuntimeState {
        val installed = runCatching { IdroidProcess.hasFirmware(context) }.getOrDefault(false)
        val running = runCatching { IdroidProcess.isGuestRunning(context) }.getOrDefault(false)
        val device = runCatching { IdroidProcess.deviceName(context) }.getOrDefault("iPhone 14")
        return IDroidRuntimeState(firmwareInstalled = installed, running = running, activeDevice = device)
    }

    /** 启动内置 iDroid：未准备好固件时进入它自己的首次配置向导，否则进入 iPhone 环境。 */
    fun launch(context: Context): Boolean =
        if (runtimeState(context).firmwareInstalled) IdroidProcess.launchMain(context)
        else IdroidProcess.launchSetup(context)

    fun launchSetup(context: Context): Boolean = IdroidProcess.launchSetup(context)

    fun launchSettings(context: Context): Boolean = IdroidProcess.launchSettings(context)

    fun stop(context: Context): Boolean = IdroidProcess.requestStop(context)

    fun deleteSystem(context: Context): Boolean = IdroidProcess.requestDeleteSystem(context)

    fun openUrl(context: Context, url: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** iDroid 数据目录大小（files/apple）；由调用方放到 IO 线程执行。 */
    fun appleDataBytes(context: Context): Long {
        val base = File(context.filesDir, "apple")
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
