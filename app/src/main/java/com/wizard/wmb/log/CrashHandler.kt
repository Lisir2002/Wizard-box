package com.wizard.wmb.log

import android.content.Context
import android.os.Build
import android.os.Looper
import java.io.File
import java.lang.Thread.UncaughtExceptionHandler

/**
 * 全局崩溃捕获：先落一份崩溃快照（机型、系统、线程、完整栈、最近日志），
 * 再交还系统默认处理器，保证崩溃行为与原生一致。
 */
object CrashHandler {

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val deviceInfo = buildDeviceInfo(context)
            WizardLogger.f("Crash", "未捕获异常", throwable)
            runCatching {
                val recent = WizardLogger.snapshot().takeLast(120).map { it.line() }
                WizardLogger.currentStore()?.writeCrash(
                    LogRecord(
                        timestamp = System.currentTimeMillis(),
                        level = LogLevel.FATAL,
                        tag = "Crash",
                        thread = thread.name,
                        message = "未捕获异常",
                        throwable = throwable?.stackTraceToString(),
                    ),
                    deviceInfo,
                    recent,
                )
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun buildDeviceInfo(context: Context): String {
        val fields = listOf(
            "进程: ${currentProcessName()}",
            "应用版本: ${packageVersion(context)}",
            "设备: ${Build.MANUFACTURER} ${Build.MODEL}",
            "系统: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "线程: ${Thread.currentThread().name}",
            "主线程: ${Looper.getMainLooper().thread === Thread.currentThread()}",
        )
        return fields.joinToString("\n")
    }

    private fun currentProcessName(): String {
        runCatching {
            File("/proc/self/cmdline").readText().substringBefore('\u0000').trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { android.app.Application.getProcessName() }.getOrNull()
                ?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return "unknown"
    }

    private fun packageVersion(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.versionName} (${info.versionCode})"
    }.getOrDefault("未知")
}
