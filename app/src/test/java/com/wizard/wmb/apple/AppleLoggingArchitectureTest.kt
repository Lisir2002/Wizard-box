package com.wizard.wmb.apple

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Apple 实验环境（iDroid）日志接入守护：
 * 1. :idroid / :idroid_watch 与主进程一样在 attachBaseContext 初始化日志与崩溃捕获；
 * 2. 各进程按前缀分文件落盘，日志页能读到主进程、Apple 环境与崩溃快照；
 * 3. iDroid 模块内所有 android.util.Log 调用统一走 IdroidLog，并由宿主桥接进 WizardLogger。
 */
class AppleLoggingArchitectureTest {

    private fun source(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"), File("../$relative"))
        val file = candidates.firstOrNull { it.exists() }
            ?: error("找不到测试锚点文件: $relative")
        return file.readText()
    }

    @Test
    fun 所有进程都在Application附加阶段初始化日志与崩溃捕获() {
        val app = source("src/main/java/com/wizard/wmb/WizardApp.kt")
        val attach = app.indexOf("override fun attachBaseContext")
        val loggerInit = app.indexOf("WizardLogger.init(this, prefix)")
        val crashInstall = app.indexOf("CrashHandler.install(this)")
        val bridge = app.indexOf("installAppleLogBridge()")
        val onCreate = app.indexOf("override fun onCreate()")
        assertTrue(attach > 0 && loggerInit > attach && crashInstall > loggerInit)
        assertTrue(bridge > attach && bridge < onCreate)
        assertTrue(app.contains("name.endsWith(\":idroid_watch\") -> \"apple-watch\""))
        assertTrue(app.contains("name.endsWith(\":idroid\") -> \"apple\""))
        assertTrue(app.contains("else -> \"app\""))
    }

    @Test
    fun 日志文件按进程前缀分文件且日志页合并读取崩溃快照() {
        val store = source("src/main/java/com/wizard/wmb/log/LogFileStore.kt")
        assertTrue(store.contains("processPrefix: String = \"app\""))
        assertTrue(store.contains("\"\$processPrefix-\$today.log\""))
        assertTrue(store.contains("\"crash-\$processPrefix-"))
        assertTrue(store.contains("it.isFile && it.name.endsWith(\".log\")"))
        assertFalse(store.contains("it.name.startsWith(\"app-\")"))

        val logger = source("src/main/java/com/wizard/wmb/log/WizardLogger.kt")
        assertTrue(logger.contains("fun init(context: Context, processPrefix: String = \"app\")"))
        assertTrue(logger.contains("LogFileStore(app, processPrefix)"))

        val crash = source("src/main/java/com/wizard/wmb/log/CrashHandler.kt")
        assertTrue(store.contains("recentLines: List<String> = emptyList()"))
        assertTrue(store.contains("--- 崩溃前最近日志 ---"))
        assertTrue(crash.contains("WizardLogger.snapshot().takeLast(120)"))
        assertTrue(crash.contains("\"进程: \${currentProcessName()}\""))
        assertTrue(crash.contains("/proc/self/cmdline"))
    }

    @Test
    fun iDroid模块全部日志走统一桥接入口() {
        val dir = File("idroid/src/main/java/com/wizard/wmb/idroid").let {
            if (it.exists()) it else File("../idroid/src/main/java/com/wizard/wmb/idroid")
        }
        val javaFiles = dir.listFiles { file -> file.extension == "java" }?.toList().orEmpty()
        assertTrue(javaFiles.size > 100)
        var callSites = 0
        for (file in javaFiles) {
            val text = file.readText()
            if (file.name == "IdroidLog.java") continue
            assertFalse("${file.name} 不应直接 import android.util.Log", text.contains("import android.util.Log;"))
            assertFalse("${file.name} 不应直接调用 android.util.Log", text.contains("android.util.Log."))
            val matches = Regex("(?<![\\w.])Log\\.(d|i|w|e|v|wtf)\\(").findAll(text).count()
            assertFalse("${file.name} 仍存在裸 Log 调用", matches > 0 && !text.contains("IdroidLog."))
            callSites += Regex("IdroidLog\\.(d|i|w|e|wtf)\\(").findAll(text).count()
        }
        assertTrue("iDroid 模块应有实际日志调用点", callSites > 200)

        val log = source("idroid/src/main/java/com/wizard/wmb/idroid/IdroidLog.java")
        assertTrue(log.contains("public interface Host"))
        assertTrue(log.contains("public static void install(Host h)"))
        assertTrue(log.contains("h.log(level, tag, msg, tr)"))
        assertTrue(log.contains("Log.d(tag, msg, tr)"))
    }

    @Test
    fun iDroid关键生命周期具备可定位日志锚点() {
        val process = source("idroid/src/main/java/com/wizard/wmb/idroid/IdroidProcess.java")
        assertTrue(process.contains("IdroidProcess\", \"onCreate files="))
        assertTrue(process.contains("IdroidProcess\", \"start \" + className"))
        assertTrue(process.contains("IdroidProcess\", \"control action=\" + action"))
        val control = source("idroid/src/main/java/com/wizard/wmb/idroid/IdroidControlService.java")
        assertTrue(control.contains("onStartCommand action="))
        assertTrue(control.contains("shutdownAll begin"))
        assertTrue(control.contains("delete: begin"))
        val kernel = source("idroid/src/main/java/com/wizard/wmb/idroid/Kernel.java")
        assertTrue(kernel.contains("Kernel\", \"boot requested"))
        assertTrue(kernel.contains("Kernel\", \"shutdownAll begin"))
        assertTrue(source("idroid/src/main/java/com/wizard/wmb/idroid/SetupActivity.java").contains("SetupActivity\", \"onCreate\""))
        assertTrue(source("idroid/src/main/java/com/wizard/wmb/idroid/MainActivity.java").contains("MainActivity\", \"onCreate\""))
        assertTrue(source("idroid/src/main/java/com/wizard/wmb/idroid/SettingsActivity.java").contains("SettingsActivity\", \"onCreate\""))
        // 主进程通过反射安装日志桥，不在主进程直接引用 iDroid 类
        val app = source("src/main/java/com/wizard/wmb/WizardApp.kt")
        assertTrue(app.contains("\"DEBUG\" -> LogLevel.DEBUG"))
        assertTrue(app.contains("\"FATAL\" -> LogLevel.FATAL"))
    }
}
