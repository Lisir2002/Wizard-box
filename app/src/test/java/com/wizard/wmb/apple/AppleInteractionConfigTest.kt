package com.wizard.wmb.apple

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Apple 实验环境性能、显示、导航与关机回实验室的契约守护。 */
class AppleInteractionConfigTest {

    private fun file(relative: String): File {
        val candidates = listOf(File(relative), File("app/$relative"), File("../$relative"))
        return candidates.firstOrNull { it.exists() } ?: error("找不到测试锚点文件: $relative")
    }

    private fun text(relative: String): String = file(relative).readText()

    @Test
    fun 宿主与iDroid共享配置键和默认值一致() {
        val config = text("idroid/src/main/java/com/wizard/wmb/idroid/WizardConfig.java")
        for (key in listOf("perf_mode", "bottom_nav", "back_previous", "gesture_shield",
                "double_swipe_status", "pacga_fast", "glass_compat")) {
            assertTrue("WizardConfig 缺少配置键 $key", config.contains("\"$key\""))
        }
        assertTrue(config.contains("static final String PERF_AUTO = \"auto\""))
        for ((getter, key) in listOf(
            "bottomNav" to "BOTTOM_NAV",
            "backToPrevious" to "BACK_PREVIOUS",
            "gestureShield" to "GESTURE_SHIELD",
            "doubleSwipeStatus" to "DOUBLE_SWIPE_STATUS",
            "pacgaFast" to "PACGA_FAST",
        )) {
            assertTrue("$getter 应默认开启", config.contains("$getter(Context c) {\n        return getBoolean(c, KEY_$key, true);"))
        }
        assertTrue("glassCompat 应默认关闭以保留原生 Liquid Glass",
            config.contains("getBoolean(c, KEY_GLASS_COMPAT, false)"))
        val bridge = text("src/main/java/com/wizard/wmb/apple/IDroidBridge.kt")
        assertTrue(bridge.contains("wizard-config.properties"))
        assertTrue(bridge.contains("fun readAppleConfig"))
        assertTrue(bridge.contains("fun writeAppleConfig"))
        assertTrue(bridge.contains("File(appleRoot(context), CONFIG_NAME)"))
    }

    @Test
    fun 关机与停止Apple环境统一回到Apple实验室() {
        val hostAction = "com.wizard.wmb.action.OPEN_APPLE_LAB"
        assertTrue(text("idroid/src/main/java/com/wizard/wmb/idroid/WizardHost.java")
            .contains("ACTION_OPEN_APPLE_LAB = \"$hostAction\""))
        val host = text("src/main/java/com/wizard/wmb/MainActivity.kt")
        assertTrue(host.contains("ACTION_OPEN_APPLE_LAB = \"$hostAction\""))
        assertTrue(host.contains("handleAppleLabIntent(intent)"))
        assertTrue(host.contains("intent.action = null"))
        val root = text("src/main/java/com/wizard/wmb/ui/AppRoot.kt")
        assertTrue(root.contains("if (appleLabRequest > 0)"))
        assertTrue(root.contains("idroidOpen = true"))
        val settings = text("idroid/src/main/java/com/wizard/wmb/idroid/SettingsActivity.java")
        assertTrue(settings.contains("WizardHost.returnToAppleLab(this)"))
        val service = text("idroid/src/main/java/com/wizard/wmb/idroid/IdroidControlService.java")
        assertTrue(service.contains("WizardHost.returnToAppleLab(getApplicationContext())"))
        val main = text("idroid/src/main/java/com/wizard/wmb/idroid/MainActivity.java")
        assertTrue(main.contains("confirmAppleShutdown"))
        assertTrue(main.contains("shutdownAppleEnvironment"))
        assertTrue(main.contains("Kernel.shutdownAll(this)"))
        val nav = text("idroid/src/main/java/com/wizard/wmb/idroid/AppleNavBar.java")
        assertTrue(nav.contains("R.string.nav_power"))
        assertTrue(main.contains("unpinIfPinned()"))
        assertTrue(text("idroid/src/main/java/com/wizard/wmb/idroid/WizardHost.java")
            .contains("releaseScreenPin"))
        val panel = text("idroid/src/main/java/com/wizard/wmb/idroid/PanelView.java")
        assertTrue(panel.contains("WizardConfig.neutralColor(getContext())"))
        assertTrue(text("idroid/src/main/java/com/wizard/wmb/idroid/AmbientLight.java")
            .contains("neutralColor ? DAYLIGHT_K : value"))
        assertFalse("底栏不应再用取不到 GPU 图层的 PixelCopy 判主题", nav.contains("PixelCopy.request"))
        assertTrue(nav.contains("GuestAppearance.read"))
        assertTrue(main.contains("bottomMargin = margin"))
    }

    @Test
    fun 性能显示导航与PAC加速都接到运行入口() {
        val gpu = text("idroid/src/main/java/com/wizard/wmb/idroid/Gpu.java")
        assertTrue(gpu.contains("CA_VIBRANT_CLAMP_LIMIT=1"))
        assertTrue(gpu.contains("WizardConfig.isBattery(c)"))
        val device = text("idroid/src/main/java/com/wizard/wmb/idroid/Device.java")
        assertTrue(device.contains("prefer2x"))
        assertTrue(device.contains("battery || performance"))
        val kernel = text("idroid/src/main/java/com/wizard/wmb/idroid/Kernel.java")
        assertTrue(kernel.contains("while (extra.remove(\"--pacga-trap\"))"))
        assertTrue(kernel.contains("if (!WizardConfig.pacgaFast(c)) extra.add(\"--pacga-trap\")"))
        assertTrue(kernel.contains("Locales.reduceTransparency(c, root, cpuDisplay || WizardConfig.glassCompat(c))"))

        val main = text("idroid/src/main/java/com/wizard/wmb/idroid/MainActivity.java")
        assertTrue(main.contains("new WizardRootLayout(this, this::onDoubleTopSwipe)"))
        assertTrue(main.contains("new AppleNavBar(this"))
        assertTrue(main.contains("statusBarRevealUntil"))
        assertTrue(main.contains("repinAfterRevealNeeded"))
        assertTrue(main.contains("showsAppleNavBar()"))
        val manifest = text("idroid/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("android:enableOnBackInvokedCallback=\"true\""))

        val screen = text("src/main/java/com/wizard/wmb/ui/screens/IDroidScreen.kt")
        assertTrue(screen.contains("WizardSegmented"))
        for (key in listOf("perf_mode", "glass_compat", "bottom_nav", "gesture_shield",
                "double_swipe_status", "back_previous", "pacga_fast", "neutral_color")) {
            assertTrue("配置页缺少 $key", screen.contains("\"$key\""))
        }
        val wizardConfig = text("idroid/src/main/java/com/wizard/wmb/idroid/WizardConfig.java")
        assertEquals(1, Regex("KEY_GLASS_COMPAT = \"glass_compat\"").findAll(wizardConfig).count())
    }

    @Test
    fun 底栏主题直接读取iOS外观plist而不是采样窗口像素() {
        val appearance = text("idroid/src/main/java/com/wizard/wmb/idroid/GuestAppearance.java")
        assertTrue(appearance.contains("AppleInterfaceStyle"))
        assertTrue(appearance.contains("UserInterfaceStyleMode"))
        assertTrue(appearance.contains("MostRecentAutomaticMode"))
        assertTrue(appearance.contains(".GlobalPreferences.plist"))
        assertTrue(appearance.contains("com.apple.uikitservices.userInterfaceStyleMode.plist"))
        assertTrue(appearance.contains("bplist"))
        val nav = text("idroid/src/main/java/com/wizard/wmb/idroid/AppleNavBar.java")
        assertFalse(nav.contains("PixelCopy.request"))
        assertFalse(nav.contains("BitmapShader"))
        assertTrue(nav.contains("THEME_POLL_MS"))
        assertTrue("浅色底栏应跟随 iOS 浅色分组背景", nav.contains("0xFFF2F2F7"))
        assertTrue("深色底栏应跟随 iOS 深色分组背景", nav.contains("0xFF1C1C1E"))
        assertTrue(nav.contains("applyIconTheme()"))
    }

    @Test
    fun 底栏外观同步不靠mtime缓存且后台轮询不会被可见性暂停() {
        val appearance = text("idroid/src/main/java/com/wizard/wmb/idroid/GuestAppearance.java")
        assertFalse("不能再按 mtime/size 命中缓存", appearance.contains("slot.attempted"))
        assertFalse("不能再按 mtime/size 命中缓存", appearance.contains("slot.modified"))
        assertTrue(appearance.contains("readDirectory(File home)"))
        assertTrue(appearance.contains("Boolean.TRUE.equals(auto) && style.stamp >= gStamp"))
        val nav = text("idroid/src/main/java/com/wizard/wmb/idroid/AppleNavBar.java")
        assertTrue("后台单线程轮询外观", nav.contains("ScheduledExecutorService"))
        assertTrue(nav.contains("scheduleWithFixedDelay(this::pollTheme"))
        assertTrue("变化后切回主线程重绘", nav.contains("post(() ->"))
        assertFalse("轮询不能随可见性停掉", nav.contains("stopThemeWatch();\n        super.onDetachedFromWindow") && nav.contains("updateThemeWatchState"))
        assertFalse(nav.contains("updateThemeWatchState"))
        assertTrue(nav.contains("THEME_POLL_MS = 200L"))
    }

    @Test
    fun 通知中心连续下拉不会被双划状态栏吞掉且触摸立即收回() {
        val layout = text("idroid/src/main/java/com/wizard/wmb/idroid/WizardRootLayout.java")
        assertTrue(layout.contains("MAX_DURATION_MS"))
        assertTrue(layout.contains("MAX_GAP_MS"))
        assertTrue(layout.contains("armed && !triggered"))
        assertTrue(layout.contains("quickFlick"))
        val main = text("idroid/src/main/java/com/wizard/wmb/idroid/MainActivity.java")
        assertTrue(main.contains("cancelStatusBarRevealForTouch()"))
        assertTrue(main.contains("finishCancelledStatusBarReveal()"))
        assertTrue(main.contains("if (statusBarRevealUntil > now) return;"))
    }

    @Test
    fun 关机返回实验室不会因解除固定屏幕而锁住宿主() {
        val guard = text("idroid/src/main/java/com/wizard/wmb/idroid/ScreenPinGuard.java")
        assertTrue(guard.contains("lock_to_app_exit_locked"))
        assertTrue(guard.contains("isDeviceSecure()"))
        val main = text("idroid/src/main/java/com/wizard/wmb/idroid/MainActivity.java")
        assertTrue(main.contains("screen pin skipped: system lock-on-unpin is enabled"))
        assertTrue(main.contains("if (ScreenPinGuard.unpinLocksScreen(this))"))
        val host = text("idroid/src/main/java/com/wizard/wmb/idroid/WizardHost.java")
        assertTrue(host.contains("if (ScreenPinGuard.unpinLocksScreen(c))"))
        val settings = text("idroid/src/main/java/com/wizard/wmb/idroid/SettingsActivity.java")
        assertFalse("SettingsActivity 不应直接调用 goToSleep/lockNow", settings.contains("lockNow"))
        val service = text("idroid/src/main/java/com/wizard/wmb/idroid/IdroidControlService.java")
        assertFalse(service.contains("lockNow"))
        assertFalse(main.contains("KEYCODE_POWER"))
        assertFalse(main.contains("lockNow"))
        assertFalse(main.contains("goToSleep"))
        val bridge = text("src/main/java/com/wizard/wmb/apple/IDroidBridge.kt")
        assertTrue(bridge.contains("fun appleScreenPinWouldLock"))
        val screen = text("src/main/java/com/wizard/wmb/ui/screens/IDroidScreen.kt")
        assertTrue(screen.contains("appleScreenPinWouldLock"))
    }
}
