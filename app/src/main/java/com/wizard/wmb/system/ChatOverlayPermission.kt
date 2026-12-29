package com.wizard.wmb.system

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** 悬浮对话小窗所需的“显示在其他应用上层”特殊权限入口。 */
object ChatOverlayPermission {
    fun isGranted(context: Context): Boolean = runCatching {
        Settings.canDrawOverlays(context.applicationContext)
    }.getOrDefault(false)

    fun requestIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}