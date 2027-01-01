package com.wizard.wmb.system

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

/** 权限分级：必需、可选、以及清单里的系统级其他权限。 */
enum class PermissionTier(val label: String, val summary: String) {
    Required("必须权限", "核心功能运行必需，不授予时对应能力不可用"),
    Optional("可选权限", "按需开启，拒绝不影响隧道、对话与本地工具"),
    Other("其他权限", "清单声明的系统级权限，不向用户弹出申请，也不会收集多余信息"),
}

enum class PermissionId {
    Vpn,
    Network,
    ForegroundService,
    Notifications,
    InstallPackages,
    Overlay,
    PackageVisibility,
    VpnServiceBinding,
    AppleEnvironment,
}

enum class PermissionState {
    Granted,
    Missing,
}

/** 一次权限申请应该交给哪种系统入口。 */
sealed interface PermissionAction {
    /** 运行期权限，交由 ActivityResultContracts.RequestMultiplePermissions 发起。 */
    data class Runtime(val permissions: List<String>) : PermissionAction

    /** 特殊权限或系统确认页，交由 ActivityResultContracts.StartActivityForResult 发起。 */
    data class Activity(val intent: Intent) : PermissionAction
}

/**
 * 一项权限的完整描述与当前状态。
 *
 * UI、启动提示与业务入口都只读这份快照，不直接散落 checkSelfPermission 或跳转代码。
 */
data class PermissionItem(
    val id: PermissionId,
    val tier: PermissionTier,
    val title: String,
    val description: String,
    val actionLabel: String,
    val state: PermissionState,
    val action: PermissionAction?,
    /** 清单中对应的系统权限名，仅用于界面说明与审计 */
    val manifestPermissions: List<String> = emptyList(),
    /** 拒绝或不再弹窗时，是否可回退到应用系统设置页 */
    val settingsFallback: Boolean = false,
) {
    val granted: Boolean get() = state == PermissionState.Granted
    val requiresUser: Boolean get() = action != null
}

/**
 * 应用权限统一接口。
 *
 * - 必须权限、可选权限、其他权限均在 [snapshot] 中按分级返回，界面不再自己拼权限列表；
 * - [actionFor] 给出系统申请入口（运行期权限 / 特殊权限 Activity），业务代码只按 id 调用；
 * - [settingsIntent] 提供可选权限被拒绝后的系统设置兜底；
 * - 应用只声明实际使用到的权限与服务绑定权限；相机/麦克风/蓝牙/定位/电话状态等由内置 Apple 实验环境
 *   在其「实验室」的向导/设置页按需申请，拒绝不影响 MagicBox 主功能与 Linux 虚拟机。
 */
object AppPermissions {

    private const val PREFS = "wizard_permissions"
    private const val KEY_NOTIFICATION_PROMPTED = "notification_prompted"

    /** 清单声明的普通/特殊权限全集（与 AndroidManifest.xml 一一对应）。 */
    val declaredManifestPermissions: List<String> = listOf(
        Manifest.permission.INTERNET,
        Manifest.permission.ACCESS_NETWORK_STATE,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.FOREGROUND_SERVICE,
        Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE,
        Manifest.permission.WAKE_LOCK,
        Manifest.permission.REQUEST_INSTALL_PACKAGES,
        Manifest.permission.QUERY_ALL_PACKAGES,
        Manifest.permission.SYSTEM_ALERT_WINDOW,
        // 内置 Apple 实验环境（iDroid）按需权限；由 :idroid 进程内的向导/设置页在用户开启对应功能时申请。
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        "android.permission.ACCESS_LOCAL_NETWORK",
        Manifest.permission.CHANGE_NETWORK_STATE,
        Manifest.permission.ACCESS_WIFI_STATE,
        Manifest.permission.CHANGE_WIFI_STATE,
        Manifest.permission.CHANGE_WIFI_MULTICAST_STATE,
        Manifest.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK,
        Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC,
        Manifest.permission.VIBRATE,
        Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.READ_PHONE_STATE,
        "android.permission.READ_BASIC_PHONE_STATE",
        "moe.shizuku.manager.permission.API_V23",
    )

    fun state(context: Context, id: PermissionId): PermissionState = when (id) {
        PermissionId.Vpn -> if (vpnConsentIntent(context) == null) PermissionState.Granted else PermissionState.Missing
        PermissionId.Network -> if (allGranted(context, listOf(Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE))) {
            PermissionState.Granted
        } else {
            PermissionState.Missing
        }
        PermissionId.ForegroundService -> when {
            // 前台服务权限从 Android 8.0 才开始声明，Android 7 无需申请
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O -> PermissionState.Granted
            else -> {
                val required = buildList {
                    add(Manifest.permission.FOREGROUND_SERVICE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        add(Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE)
                    }
                }
                if (allGranted(context, required)) PermissionState.Granted else PermissionState.Missing
            }
        }
        PermissionId.Notifications -> when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> PermissionState.Granted
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED ->
                PermissionState.Granted
            else -> PermissionState.Missing
        }
        PermissionId.InstallPackages -> when {
            // Android 8.0 起才有按应用的「安装未知应用」授权；Android 7 由系统全局开关处理
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O -> PermissionState.Granted
            context.packageManager.canRequestPackageInstalls() -> PermissionState.Granted
            else -> PermissionState.Missing
        }
        PermissionId.Overlay ->
            if (ChatOverlayPermission.isGranted(context)) PermissionState.Granted else PermissionState.Missing
        PermissionId.PackageVisibility -> when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> PermissionState.Granted
            ContextCompat.checkSelfPermission(context, Manifest.permission.QUERY_ALL_PACKAGES) == PackageManager.PERMISSION_GRANTED ->
                PermissionState.Granted
            else -> PermissionState.Missing
        }
        PermissionId.VpnServiceBinding -> PermissionState.Granted
        // 实验环境权限不阻塞主应用；状态在对应向导/设置页内按需检查，这里只做信息展示。
        PermissionId.AppleEnvironment -> PermissionState.Granted
    }

    /** 当前状态对应的系统申请入口；已授予或无需申请时返回 null。 */
    fun actionFor(context: Context, id: PermissionId): PermissionAction? = when (id) {
        PermissionId.Vpn -> vpnConsentIntent(context)?.let { PermissionAction.Activity(it) }
        PermissionId.Notifications -> if (state(context, id) == PermissionState.Missing) {
            PermissionAction.Runtime(listOf(Manifest.permission.POST_NOTIFICATIONS))
        } else {
            null
        }
        PermissionId.InstallPackages -> if (state(context, id) == PermissionState.Missing) {
            PermissionAction.Activity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } else {
            null
        }
        PermissionId.Overlay -> if (state(context, id) == PermissionState.Missing) {
            PermissionAction.Activity(ChatOverlayPermission.requestIntent(context))
        } else {
            null
        }
        PermissionId.Network,
        PermissionId.ForegroundService,
        PermissionId.PackageVisibility,
        PermissionId.VpnServiceBinding,
        PermissionId.AppleEnvironment -> null
    }

    /** 全量权限快照，按「必须 → 可选 → 其他」排列。 */
    fun snapshot(context: Context): List<PermissionItem> {
        val catalog = listOf(
            PermissionItem(
                id = PermissionId.Vpn,
                tier = PermissionTier.Required,
                title = "VPN 隧道授权",
                description = "建立系统 VPN 连接的核心授权。首次连接或切换配置时由系统弹窗确认，拒绝后无法启动隧道。",
                actionLabel = "去授权",
                state = state(context, PermissionId.Vpn),
                action = actionFor(context, PermissionId.Vpn),
                manifestPermissions = listOf("android.permission.BIND_VPN_SERVICE（服务级）"),
            ),
            PermissionItem(
                id = PermissionId.Network,
                tier = PermissionTier.Required,
                title = "网络访问与网络状态",
                description = "用于建立隧道、加载订阅与检查更新，并判断当前网络是否可用。安装时由系统自动授予。",
                actionLabel = "已授予",
                state = state(context, PermissionId.Network),
                action = null,
                manifestPermissions = listOf(Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE),
            ),
            PermissionItem(
                id = PermissionId.ForegroundService,
                tier = PermissionTier.Required,
                title = "前台服务与后台保活",
                description = "连接 VPN 或运行本地容器后台任务（本地 Web 服务、数据库）时以前台服务驻留并持有唤醒锁，避免切到后台后停止响应。安装时由系统自动授予。",
                actionLabel = "已授予",
                state = state(context, PermissionId.ForegroundService),
                action = null,
                manifestPermissions = listOf(
                    Manifest.permission.FOREGROUND_SERVICE,
                    Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE,
                    Manifest.permission.WAKE_LOCK,
                ),
            ),
            PermissionItem(
                id = PermissionId.Notifications,
                tier = PermissionTier.Optional,
                title = "状态通知",
                description = "在通知栏显示隧道连接状态、用时与流量。拒绝后仅不显示状态通知，不影响连接与对话。",
                actionLabel = "允许通知",
                state = state(context, PermissionId.Notifications),
                action = actionFor(context, PermissionId.Notifications),
                manifestPermissions = listOf(Manifest.permission.POST_NOTIFICATIONS),
                settingsFallback = true,
            ),
            PermissionItem(
                id = PermissionId.InstallPackages,
                tier = PermissionTier.Optional,
                title = "安装应用更新",
                description = "仅在应用内下载更新后交给系统安装器安装时使用；不开启仍可手动检查更新与下载安装包。",
                actionLabel = "允许安装更新",
                state = state(context, PermissionId.InstallPackages),
                action = actionFor(context, PermissionId.InstallPackages),
                manifestPermissions = listOf(Manifest.permission.REQUEST_INSTALL_PACKAGES),
                settingsFallback = true,
            ),
            PermissionItem(
                id = PermissionId.Overlay,
                tier = PermissionTier.Optional,
                title = "悬浮对话小窗",
                description = "在屏幕自动化会话进行中退出应用时，用悬浮小窗继续查看对话流与工具进度；只在屏幕会话期间显示，不读取其他应用内容。拒绝后不影响屏幕会话，仅退化为通知栏进度。",
                actionLabel = "允许悬浮显示",
                state = state(context, PermissionId.Overlay),
                action = actionFor(context, PermissionId.Overlay),
                manifestPermissions = listOf(Manifest.permission.SYSTEM_ALERT_WINDOW),
                settingsFallback = true,
            ),
            PermissionItem(
                id = PermissionId.PackageVisibility,
                tier = PermissionTier.Other,
                title = "应用列表可见性",
                description = "分应用代理需要列出已安装应用，供你勾选哪些应用走隧道；app 工具也用它列出可启动应用并按包名打开外部应用；应用不会上传或分析应用列表。",
                actionLabel = "系统授予",
                state = state(context, PermissionId.PackageVisibility),
                action = null,
                manifestPermissions = listOf(Manifest.permission.QUERY_ALL_PACKAGES),
            ),
            PermissionItem(
                id = PermissionId.VpnServiceBinding,
                tier = PermissionTier.Other,
                title = "VPN 服务绑定",
                description = "声明在隧道服务上，只允许系统绑定本应用的服务，防止其他应用伪装或控制隧道。",
                actionLabel = "系统保护",
                state = state(context, PermissionId.VpnServiceBinding),
                action = null,
                manifestPermissions = listOf("android.permission.BIND_VPN_SERVICE"),
            ),
            PermissionItem(
                id = PermissionId.AppleEnvironment,
                tier = PermissionTier.Other,
                title = "Apple 实验环境按需权限",
                description = "仅在「实验室 → Apple 实验环境」中由内置 iDroid 向导或设置页按需申请：相机、麦克风、蓝牙/附近设备、位置、电话状态、本地网络及前台播放/数据同步服务。拒绝后对应硬件直通或后台能力不可用，不影响 MagicBox 主功能、VPN 与 Linux 虚拟机；当前设备不支持或未开启时不会弹出申请。",
                actionLabel = "按需申请",
                state = state(context, PermissionId.AppleEnvironment),
                action = null,
                manifestPermissions = listOf(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    "android.permission.ACCESS_LOCAL_NETWORK",
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.READ_PHONE_STATE,
                    "moe.shizuku.manager.permission.API_V23",
                ),
            ),
        )
        return catalog.sortedBy { it.tier.ordinal }
    }

    /** 是否存在尚未开启且需要用户操作的权限（用于设置页红点与提醒）。 */
    fun hasPending(context: Context): Boolean =
        snapshot(context).any { it.state == PermissionState.Missing && it.action != null }

    /**
     * 启动后是否提示开启通知：只提示一次，用户拒绝或忽略后不再反复打扰；
     * 之后仍可在「权限管理」里主动开启。
     */
    fun launchPrompt(context: Context): PermissionItem? {
        if (!needsNotification(context)) return null
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIFICATION_PROMPTED, false)) return null
        return snapshot(context).firstOrNull { it.id == PermissionId.Notifications }
    }

    fun markPrompted(context: Context, id: PermissionId) {
        if (id != PermissionId.Notifications) return
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_NOTIFICATION_PROMPTED, true).apply()
    }

    fun needsNotification(context: Context): Boolean =
        state(context, PermissionId.Notifications) == PermissionState.Missing

    /**
     * 可选权限被拒绝后的系统设置页。
     * 通知优先去通知设置；安装更新去「安装未知应用」；其余回退到应用详情。
     */
    fun settingsIntent(context: Context, id: PermissionId): Intent {
        val primary = when (id) {
            PermissionId.Notifications -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            } else {
                null
            }
            PermissionId.InstallPackages -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                )
            } else {
                Intent(Settings.ACTION_SECURITY_SETTINGS)
            }
            PermissionId.Overlay -> ChatOverlayPermission.requestIntent(context)
            else -> null
        }
        if (primary != null && primary.resolveActivity(context.packageManager) != null) return primary
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
    }

    private fun allGranted(context: Context, permissions: List<String>): Boolean =
        permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    private fun vpnConsentIntent(context: Context): Intent? = runCatching {
        android.net.VpnService.prepare(context)
    }.getOrNull()
}