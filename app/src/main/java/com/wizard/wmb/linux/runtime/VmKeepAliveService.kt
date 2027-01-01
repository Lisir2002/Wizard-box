package com.wizard.wmb.linux.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import com.wizard.wmb.MainActivity
import com.wizard.wmb.R
import com.wizard.wmb.util.NotificationCompatUtil
import com.wizard.wmb.log.WizardLogger

/**
 * Linux 虚拟机后台保活服务。
 *
 * 仅在 QEMU 处于运行/启动/降级态时由 [LinuxRuntimeHost.syncBackgroundKeepAlive] 拉起：
 * 常驻前台通知降低进程被系统回收和后台冻结的概率，配合 PARTIAL_WAKE_LOCK 保证
 * 宿主机 CPU 不休眠；虚拟机 Stopped/Error 后立即停止。
 */
class VmKeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val promoted = runCatching { promoteToForeground() }.onFailure {
            WizardLogger.w("VmKeepAlive", "虚拟机保活前台服务启动失败：${it.message}")
        }.isSuccess
        if (!promoted) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun promoteToForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "虚拟机运行状态",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompatUtil.builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setLargeIcon(Icon.createWithResource(this, R.drawable.ic_momo_avatar))
            .setContentTitle("Wizard MagicBox")
            .setContentText("Linux 虚拟机运行中")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "wmb_vm_keepalive"
        const val NOTIFICATION_ID = 0x5721
    }
}