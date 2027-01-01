package com.wizard.wmb.apple

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置 Apple 环境启动失败诊断守护：
 * 1. 任何 idroid 页面都不再调用 finishAndRemoveTask / FLAG_ACTIVITY_CLEAR_TASK，避免把 MagicBox 宿主任务一起清掉；
 * 2. Kernel 在启动开始、GPU 不可用、启动失败、客机退出时写 startup-report.txt（含 ikernel / gpu-host 日志尾部）；
 * 3. MagicBox 主进程的 Apple 页面与运行日志都能直接读到这份诊断与原生日志；
 * 4. 启动阶段以关机状态退出时留在面板显示原因，不再静默退出到桌面。
 */
class AppleStartupDiagnosticsTest {

    private fun source(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"), File("../$relative"))
        val file = candidates.firstOrNull { it.exists() }
            ?: error("找不到测试锚点文件: $relative")
        return file.readText()
    }

    private fun idroidDir(): File {
        val dir = File("idroid/src/main/java/com/wizard/wmb/idroid")
        return if (dir.exists()) dir else File("../idroid/src/main/java/com/wizard/wmb/idroid")
    }

    @Test
    fun iDroid页面不再移除或清空宿主任务栈() {
        val files = idroidDir().listFiles { file -> file.extension == "java" }?.toList().orEmpty()
        assertTrue(files.size > 100)
        for (file in files) {
            val text = file.readText()
            assertFalse("${file.name} 不应调用 finishAndRemoveTask", text.contains("finishAndRemoveTask()"))
            assertFalse("${file.name} 不应使用 FLAG_ACTIVITY_CLEAR_TASK", text.contains("FLAG_ACTIVITY_CLEAR_TASK"))
        }
        val main = source("idroid/src/main/java/com/wizard/wmb/idroid/MainActivity.java")
        assertTrue(main.contains("a.finish()"))
        assertTrue(main.contains("MainActivity.this::finish"))
        val settings = source("idroid/src/main/java/com/wizard/wmb/idroid/SettingsActivity.java")
        assertTrue(settings.contains("FLAG_ACTIVITY_CLEAR_TOP"))
    }

    @Test
    fun 启动路径写入包含原生日志尾部的诊断快照() {
        val report = source("idroid/src/main/java/com/wizard/wmb/idroid/StartupReport.java")
        assertTrue(report.contains("startup-report.txt"))
        assertTrue(report.contains("ikernel.log"))
        assertTrue(report.contains("gpu-host.log"))
        assertTrue(report.contains("ikernel.reboot"))
        assertTrue(report.contains("phase="))
        val kernel = source("idroid/src/main/java/com/wizard/wmb/idroid/Kernel.java")
        assertTrue(kernel.contains("StartupReport.bootStarted(c, safe)"))
        assertTrue(kernel.contains("StartupReport.write(c, \"gpu-required\""))
        assertTrue(kernel.contains("StartupReport.write(c, \"launch-failed\""))
        assertTrue(kernel.contains("StartupReport.write(app, \"guest-ended\""))
        assertTrue(kernel.contains("StartupReport.write(app, \"guest-failed\""))
        assertTrue(kernel.contains("StartupReport.write(app, \"gpu-exited\""))
    }

    @Test
    fun 启动阶段被判定关机退出时显示失败而不是静默关闭() {
        val main = source("idroid/src/main/java/com/wizard/wmb/idroid/MainActivity.java")
        assertTrue(main.contains("HomeReady.isSince(app, 0)"))
        assertTrue(main.contains("getString(R.string.status_failed_detail)"))
        assertTrue(main.contains("panel.showFailure"))
        assertFalse(main.contains("MainActivity.this::finishAndRemoveTask"))
    }

    @Test
    fun 主进程页面与运行日志都能读到启动诊断和原生日志() {
        val bridge = source("app/src/main/java/com/wizard/wmb/apple/IDroidBridge.kt")
        assertTrue(bridge.contains("fun lastBootReport"))
        assertTrue(bridge.contains("startup-report.txt"))
        val bridgeText = source("app/src/main/java/com/wizard/wmb/apple/IDroidBridge.kt")
        assertTrue(bridgeText.contains("fun diagnosticSections"))
        assertTrue(bridgeText.contains("AppleDiagnosticSection"))
        val screen = source("app/src/main/java/com/wizard/wmb/ui/screens/IDroidScreen.kt")
        assertTrue(screen.contains("最近启动诊断"))
        assertTrue(screen.contains("IDroidDiagnosticsScreen"))
        val diagnostics = source("app/src/main/java/com/wizard/wmb/ui/screens/IDroidDiagnosticsScreen.kt")
        assertTrue(diagnostics.contains("IDroidBridge.diagnosticSections(context)"))
        assertTrue(diagnostics.contains("复制启动诊断"))
        assertTrue(diagnostics.contains("已复制「"))
        val store = source("app/src/main/java/com/wizard/wmb/log/LogFileStore.kt")
        assertTrue(store.contains("appleTailLines"))
        assertTrue(store.contains("ikernel.log"))
        assertTrue(store.contains("gpu-host.log"))
        assertTrue(store.contains("startup-report.txt"))
        assertTrue(store.contains("INFO \$tag [native]"))
    }

    @Test
    fun 重命名后的原生库仍通过原始JNI类名绑定() {
        val anchor = source("idroid/src/main/java/dev/idroid/panel/DisplayLink.java")
        assertTrue(anchor.contains("package dev.idroid.panel;"))
        assertTrue(anchor.contains("class DisplayLink"))
        assertTrue(anchor.contains("native void setSurface"))
        assertTrue(anchor.contains("native void setPanel"))
        assertTrue(anchor.contains("native long frameCount"))
        assertTrue(anchor.contains("native boolean commitNativeTx"))
        assertTrue(anchor.contains("onFrameSize"))
        assertTrue(anchor.contains("applyWithColor"))
        val avc = source("idroid/src/main/java/dev/idroid/panel/AvcProtocol.java")
        assertTrue(avc.contains("native boolean packNative"))
        val cam = source("idroid/src/main/java/dev/idroid/panel/CameraYuv.java")
        assertTrue(cam.contains("native boolean sameBytes"))
        val frames = source("idroid/src/main/java/dev/idroid/panel/VideoFrames.java")
        assertTrue(frames.contains("native ByteBuffer map"))
        assertTrue(frames.contains("native boolean reduce"))
        val display = source("idroid/src/main/java/com/wizard/wmb/idroid/DisplayLink.java")
        assertFalse(display.contains("private static native void setSurface"))
        assertTrue(display.contains("dev.idroid.panel.DisplayLink.setSurface"))
        val proguard = source("app/proguard-rules.pro")
        assertTrue(proguard.contains("-keep class dev.idroid.panel.** { *; }"))
    }

    @Test
    fun 内核启动前失败的链路与崩溃现场也能在页面看到() {
        val report = source("idroid/src/main/java/com/wizard/wmb/idroid/StartupReport.java")
        assertTrue(report.contains("startup-trace.txt"))
        assertTrue(report.contains("static void trace(Context c, String phase)"))
        val main = source("idroid/src/main/java/com/wizard/wmb/idroid/MainActivity.java")
        assertTrue(main.contains("StartupReport.trace(this, \"main-onCreate\")"))
        val setup = source("idroid/src/main/java/com/wizard/wmb/idroid/SetupActivity.java")
        assertTrue(setup.contains("StartupReport.trace(this, \"setup-onCreate\")"))
        val app = source("app/src/main/java/com/wizard/wmb/WizardApp.kt")
        assertTrue(app.contains("IDroidBridge.traceStartup(this, \"idroid-attach\")"))
        val bridge = source("app/src/main/java/com/wizard/wmb/apple/IDroidBridge.kt")
        assertTrue(bridge.contains("fun traceStartup"))
        assertTrue(bridge.contains("crash-apple-"))
        assertTrue(bridge.contains("startup-trace.txt"))
        assertTrue(bridge.contains("launch-request"))
        assertTrue(bridge.contains("latestCrashForBoot"))
        assertFalse("早于最近一次启动的旧崩溃快照不应继续展示", IDroidBridge.shouldShowCrashSnapshot(1_000L, 5_000L))
        assertTrue("本次启动之后的崩溃快照必须展示", IDroidBridge.shouldShowCrashSnapshot(5_000L, 4_000L))
        assertTrue("没有启动时间记录时保留崩溃快照", IDroidBridge.shouldShowCrashSnapshot(1_000L, 0L))
    }

    @Test
    fun 实验环境页使用自有令牌弹窗与顶栏刷新且性能模式无省略() {
        val screen = source("app/src/main/java/com/wizard/wmb/ui/screens/IDroidScreen.kt")
        assertFalse("不应残留 Material AlertDialog", screen.contains("AlertDialog("))
        assertTrue("弹窗应走自有令牌组件", screen.contains("private fun AppleDialog("))
        assertTrue(screen.contains("elevated = true"))
        assertTrue("刷新按钮应位于顶栏动作区", screen.contains("contentDescription = \"刷新状态\""))
        assertFalse("HeroCard 内不应再有独立刷新按钮", screen.contains("text = \"刷新状态\""))
        assertTrue(screen.contains("listOf(\"auto\" to \"自动\", \"performance\" to \"性能\", \"battery\" to \"省电\")"))
    }

    @Test
    fun 启动诊断独立页具备刷新折叠分段复制与分享() {
        val diagnostics = source("app/src/main/java/com/wizard/wmb/ui/screens/IDroidDiagnosticsScreen.kt")
        assertTrue(diagnostics.contains("contentDescription = \"刷新诊断\""))
        assertTrue(diagnostics.contains("contentDescription = \"分享启动诊断\""))
        assertTrue(diagnostics.contains("DiagnosticSectionCard"))
        assertTrue(diagnostics.contains("onCopy"))
        assertTrue(diagnostics.contains("allCollapsed"))
        assertTrue(diagnostics.contains("行 · \$sizeLabel"))
        assertTrue(diagnostics.contains("暂无诊断记录"))
        assertTrue(diagnostics.contains("SimpleDateFormat(\"HH:mm:ss\""))
    }
}
