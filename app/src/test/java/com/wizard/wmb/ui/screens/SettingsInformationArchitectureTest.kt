package com.wizard.wmb.ui.screens

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置信息架构边界单测（源码锚点）：
 * 权限管理与运行日志统一归底部「设置」Tab，VPN 设置与对话设置不再重复入口；
 * VPN 设置仍保留「内核组件」快捷入口。
 */
class SettingsInformationArchitectureTest {

    private fun source(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"))
        return candidates.first { it.exists() }.readText()
    }

    private val profile = source("src/main/java/com/wizard/wmb/ui/screens/ProfileScreen.kt")
    private val vpnSettings = source("src/main/java/com/wizard/wmb/ui/screens/profile/VpnSettingsScreen.kt")
    private val chatSettings = source("src/main/java/com/wizard/wmb/ui/screens/profile/ChatSettingsScreen.kt")

    @Test
    fun 设置Tab提供权限管理与运行日志两个全局入口() {
        assertTrue(profile.contains("Permissions"))
        assertTrue(profile.contains("PermissionsScreen"))
        assertTrue(profile.contains("LogsScreen"))
        assertTrue(profile.contains("权限管理"))
        assertTrue(profile.contains("运行日志"))
        assertTrue(profile.contains("AppPermissions.hasPending"))
    }

    @Test
    fun VPN设置不再有日志与权限路由及入口() {
        assertFalse(vpnSettings.contains("LogsScreen"))
        assertFalse(vpnSettings.contains("PermissionsScreen"))
        assertFalse(vpnSettings.contains("SettingPage.Logs"))
        assertFalse(vpnSettings.contains("VpnSettingPage.Logs"))
        assertFalse(vpnSettings.contains("VpnSettingPage.Permissions"))
        assertFalse(vpnSettings.contains("VpnSettingPage.Logs"))
        assertFalse(vpnSettings.contains("title = \"运行日志\""))
        assertFalse(vpnSettings.contains("title = \"连接通知\""))
        assertFalse(vpnSettings.contains("AppPermissions"))
        // 内核组件快捷入口保留
        assertTrue(vpnSettings.contains("VpnSettingPage.Kernel"))
        assertTrue(vpnSettings.contains("内核组件"))
    }

    @Test
    fun 对话设置不再重复运行日志入口() {
        assertFalse(chatSettings.contains("LogsScreen"))
        assertFalse(chatSettings.contains("ChatSettingPage.Logs"))
        assertFalse(chatSettings.contains("title = \"运行日志\""))
        assertTrue(chatSettings.contains("统一在「设置" ) || chatSettings.contains("统一在「设置」"))
    }
}
