package com.wizard.wmb.linux.adb

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.provider.Settings as AndroidSettings

/** 微信兼容界面读取（内置无障碍服务）的系统设置、组件识别与路由策略。 */
object WechatA11ySettings {
    const val WECHAT_PACKAGE = "com.tencent.mm"
    const val APP_PACKAGE = "com.wizard.wmb"
    const val SERVICE_FQCN = "com.google.android.accessibility.selecttospeak.SelectToSpeakService"
    const val COMPONENT = "$APP_PACKAGE/$SERVICE_FQCN"

    const val SOURCE_WECHAT_A11Y = "wechat_a11y"
    const val SOURCE_ADB_DUMP = "adb_uiautomator"

    const val REASON_DISABLED = "wechat_a11y_disabled"
    const val REASON_NOT_CONNECTED = "wechat_a11y_not_connected"
    const val REASON_WITHHELD = "wechat_a11y_withheld"
    const val REASON_EMPTY = "wechat_a11y_empty"
    const val REASON_NOT_WECHAT = "wechat_a11y_not_wechat"
    const val REASON_ERROR = "wechat_a11y_error"

    /** 拆分 `enabled_accessibility_services`：可能为 null/空/冒号分隔多服务。 */
    fun parseServices(raw: String?): List<String> {
        if (raw == null) return emptyList()
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return emptyList()
        return trimmed.split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    /**
     * 判断条目是否指向本应用内置的微信兼容无障碍服务。
     * 兼容长组件名 `com.wizard.wmb/com.google.android.accessibility.selecttospeak.SelectToSpeakService`
     * 以及系统/ROM 可能写出的短写法（`/.SelectToSpeakService`、`.google.android...` 等）。
     */
    fun isOwnComponent(entry: String): Boolean {
        val trimmed = entry.trim()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return false
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash == trimmed.lastIndex) return false
        val pkg = trimmed.substring(0, slash).trim()
        if (pkg != APP_PACKAGE) return false
        val cls = trimmed.substring(slash + 1).trim()
        if (cls == SERVICE_FQCN) return true
        val expanded = if (cls.startsWith(".")) pkg + cls else cls
        return expanded == SERVICE_FQCN ||
            expanded == "$APP_PACKAGE.SelectToSpeakService" ||
            expanded == "$APP_PACKAGE.google.android.accessibility.selecttospeak.SelectToSpeakService" ||
            cls == "SelectToSpeakService" ||
            cls == ".SelectToSpeakService" ||
            cls == "google.android.accessibility.selecttospeak.SelectToSpeakService"
    }

    /**
     * 向现有列表追加本应用组件：保留其他所有无障碍服务、去重；已有本应用短/长写法时
     * 规范化为唯一标准组件名，绝不覆盖或删除其他服务。
     */
    fun mergeEnabledServices(current: String?): String {
        val result = ArrayList<String>()
        var ownAdded = false
        for (entry in parseServices(current)) {
            if (isOwnComponent(entry)) {
                if (!ownAdded) {
                    result += COMPONENT
                    ownAdded = true
                }
                continue
            }
            if (entry !in result) result += entry
        }
        if (!ownAdded) result += COMPONENT
        return result.joinToString(":")
    }

    /** 关闭时只移除本应用组件，完整保留其他无障碍服务；可能返回空字符串。 */
    fun removeOwnComponent(current: String?): String {
        val result = ArrayList<String>()
        for (entry in parseServices(current)) {
            if (isOwnComponent(entry)) continue
            if (entry !in result) result += entry
        }
        return result.joinToString(":")
    }

    fun isOwnComponentEnabled(current: String?): Boolean =
        parseServices(current).any(::isOwnComponent)

    /**
     * 关闭后 `accessibility_enabled` 的写入值：仅当移除本组件后列表为空才置 0；
     * 列表仍有其他无障碍服务时返回 null（不写该键，避免误关其他读屏/无障碍服务）。
     */
    fun accessibilityEnabledAfterDisable(remaining: String): Boolean? =
        if (parseServices(remaining).isEmpty()) false else null

    /** 从系统 Settings.Secure / AccessibilityManager 实时读取本应用无障碍服务是否已启用。 */
    fun isEnabledInSystem(context: Context): Boolean {
        runCatching {
            val raw = AndroidSettings.Secure.getString(
                context.contentResolver,
                AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
            if (isOwnComponentEnabled(raw)) return true
        }
        runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                as? android.view.accessibility.AccessibilityManager ?: return@runCatching
            if (!am.isEnabled) return@runCatching
            val services = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            for (info in services) {
                val si = info.resolveInfo?.serviceInfo
                if (si != null) {
                    val flattened = ComponentName(si.packageName, si.name).flattenToString()
                    if (isOwnComponent(flattened)) return true
                }
                if (isOwnComponent(info.id.orEmpty())) return true
            }
        }
        return false
    }

    fun statusFor(enabledInSystem: Boolean, connected: Boolean): WechatA11yStatus = when {
        connected -> WechatA11yStatus.Connected
        enabledInSystem -> WechatA11yStatus.EnabledNotConnected
        else -> WechatA11yStatus.Disabled
    }

    fun status(context: Context): WechatA11yStatus =
        statusFor(isEnabledInSystem(context), WechatA11yBridge.isConnected())

    fun failureReason(status: WechatA11yStatus): String? = when (status) {
        WechatA11yStatus.Disabled -> REASON_DISABLED
        WechatA11yStatus.EnabledNotConnected -> REASON_NOT_CONNECTED
        WechatA11yStatus.Connected -> null
    }

    /** 抓到 UI 树前的前台包名路由：微信走内置兼容无障碍，其他应用保持原 ADB dump。 */
    fun selectUiTreePath(foregroundPackage: String?): UiTreePath =
        if (foregroundPackage == WECHAT_PACKAGE) UiTreePath.WECHAT_A11Y else UiTreePath.ADB_UIAUTOMATOR

    fun accessibilitySettingsIntent(): android.content.Intent =
        android.content.Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
}

enum class WechatA11yStatus { Disabled, EnabledNotConnected, Connected }

enum class UiTreePath { ADB_UIAUTOMATOR, WECHAT_A11Y }

sealed interface WechatA11yToggleResult {
    data class Success(
        val enabled: Boolean,
        val enabledServices: String,
        val accessibilityEnabled: Boolean,
        val message: String,
    ) : WechatA11yToggleResult

    data class Error(
        val code: String,
        val message: String,
        val canOpenSystemSettings: Boolean = true,
    ) : WechatA11yToggleResult
}