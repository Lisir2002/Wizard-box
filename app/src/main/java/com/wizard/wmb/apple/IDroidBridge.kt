package com.wizard.wmb.apple

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.StatFs
import java.io.File

data class IDroidInstallState(
    val installed: Boolean,
    val versionName: String?,
    val independentUid: Boolean,
    val uid: Int?,
)

/**
 * 与 iDroid 的唯一桥接面。
 *
 * 隔离约束：MagicBox 只查询包信息、打开官网和通过系统 Intent 启动 iDroid。
 * 这里不加载 iDroid 的原生库、不执行它的二进制、不向它传递文件描述符、挂载点或 QEMU 参数；
 * iDroid 由 Android 安装为独立包（[IDroidEnvironment.PACKAGE_NAME]）、独立 UID 的另一个应用沙盒。
 */
object IDroidBridge {
    fun installState(context: Context): IDroidInstallState {
        val pm = context.packageManager
        return try {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(IDroidEnvironment.PACKAGE_NAME, 0)
            val appInfo = info.applicationInfo
            IDroidInstallState(
                installed = true,
                versionName = info.versionName,
                independentUid = appInfo != null && appInfo.uid != Process.myUid(),
                uid = appInfo?.uid,
            )
        } catch (_: PackageManager.NameNotFoundException) {
            IDroidInstallState(
                installed = false,
                versionName = null,
                independentUid = true,
                uid = null,
            )
        }
    }

    /** 只通过系统 Launcher Intent 启动已安装的 iDroid；失败返回 false，由页面如实提示。 */
    fun launch(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(IDroidEnvironment.PACKAGE_NAME)
            ?: return false
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** 打开 iDroid 官方网页；没有可用浏览器时返回 false。 */
    fun openUrl(context: Context, url: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** 读取本机条件，用于入口页的前置检测；不探测也不干预 iDroid 自身进程。 */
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