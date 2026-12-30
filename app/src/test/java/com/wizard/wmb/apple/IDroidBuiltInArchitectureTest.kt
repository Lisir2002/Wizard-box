package com.wizard.wmb.apple

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置 Apple 实验环境（iDroid）的架构边界守护：
 * 运行环境必须编进同一 APK，所有组件固定在独立 :idroid / :idroid_watch 进程，
 * 不再依赖外部 iDroid App，且 MagicBox 主进程不得初始化 QEMU/Linux 容器。
 */
class IDroidBuiltInArchitectureTest {

    private fun source(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"), File("../$relative"))
        val file = candidates.firstOrNull { it.exists() }
            ?: error("找不到测试锚点文件: $relative")
        return file.readText()
    }

    @Test
    fun 内置模块已接入应用构建() {
        val settings = source("settings.gradle.kts")
        val appBuild = source("build.gradle.kts")
        assertTrue(settings.contains("include(\":idroid\")"))
        assertTrue(appBuild.contains("implementation(project(\":idroid\"))"))
    }

    @Test
    fun 所有iDroid组件固定在独立进程且不再有桌面入口或分享入口() {
        val manifest = source("idroid/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("android:process=\":idroid\""))
        assertTrue(manifest.contains("android:process=\":idroid_watch\""))
        assertFalse(manifest.contains("dev.idroid.panel"))
        assertFalse(manifest.contains("android.intent.category.LAUNCHER"))
        assertFalse(manifest.contains("android.intent.action.SEND"))
        assertTrue(manifest.contains("com.wizard.wmb.idroid.files"))
        assertTrue(manifest.contains("com.wizard.wmb.idroid.shizuku"))
        assertTrue(manifest.contains(".IdroidControlService"))
        assertTrue(manifest.contains("android:theme=\"@style/Panel\""))
    }

    @Test
    fun 主进程只桥接不加载外部App且iDroid进程跳过MagicBox初始化() {
        val bridge = source("src/main/java/com/wizard/wmb/apple/IDroidBridge.kt")
        assertFalse(bridge.contains("getLaunchIntentForPackage"))
        assertFalse(bridge.contains("dev.idroid.panel"))
        assertFalse(bridge.contains("import com.wizard.wmb.idroid"))
        assertFalse(bridge.contains("IdroidProcess"))
        assertTrue(bridge.contains("com.wizard.wmb.idroid.\$className"))
        assertTrue(bridge.contains("com.wizard.wmb.idroid.IdroidControlService"))

        val app = source("src/main/java/com/wizard/wmb/WizardApp.kt")
        assertFalse(app.contains("import com.wizard.wmb.idroid"))
        assertFalse(app.contains("IdroidProcess.isIdroidProcess"))
        val attach = app.indexOf("override fun attachBaseContext")
        val loggerInit = app.indexOf("WizardLogger.init(this, prefix)")
        val crashInstall = app.indexOf("CrashHandler.install(this)")
        val container = app.indexOf("container = AppContainer(this)")
        val reflectIdroid = app.indexOf("Class.forName(\"com.wizard.wmb.idroid.IdroidProcess\")")
        assertTrue(attach >= 0 && loggerInit > attach && crashInstall > loggerInit && container > crashInstall)
        assertTrue(reflectIdroid > attach)
        assertTrue(app.contains("com.wizard.wmb.idroid.IdroidLog"))
        assertTrue(app.contains("appleRuntimeReady"))

        val mainManifest = source("src/main/AndroidManifest.xml")
        assertTrue(mainManifest.contains("android:extractNativeLibs=\"true\""))
    }

    @Test
    fun 数据目录与上游品牌合规产物已落地() {
        val process = source("idroid/src/main/java/com/wizard/wmb/idroid/IdroidProcess.java")
        assertTrue(process.contains("DIR_NAME = \"apple\""))
        assertTrue(process.contains("isGuestRunning"))
        assertTrue(process.contains(":idroid_watch"))

        assertTrue(source("idroid/NOTICE.md").contains("80bc3041164a58d7b3b6eb9b5d65a943c41d2015"))
        assertTrue(source("THIRD_PARTY_NOTICES.md").contains("Apple 实验环境"))
        val gpl = listOf(File("licenses/iDroid-LICENSE.txt"), File("../licenses/iDroid-LICENSE.txt"))
        assertTrue(gpl.any { it.exists() && it.readText().contains("GNU GENERAL PUBLIC LICENSE") })

        val boot = source("idroid/src/main/java/com/wizard/wmb/idroid/BootAnimation.java")
        assertFalse(boot.contains("drawApple"))
        assertTrue(boot.contains("WIDTH = 232"))
    }
}
