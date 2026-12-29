package com.wizard.wmb.linux.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.core.content.ContextCompat
import com.wizard.wmb.MainActivity
import com.wizard.wmb.R
import com.wizard.wmb.log.WizardLogger

/**
 * 屏幕自动化会话通知：授权生效或在等待用户确认时展示当前权限档与采样方式，并提供一键停止。
 * 没有通知权限时静默跳过（聊天顶部横幅与设备控制页仍然可见）。
 */
internal class AdbScreenNotifier(context: Context) {
    private val appContext = context.applicationContext
    private val notificationManager: NotificationManager? =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    fun update(state: AdbScreenState, liveLine: String? = null) {
        val active = state.activeMode != ScreenAccessMode.NONE
        val pending = state.request != null
        if (!active && !pending) {
            cancel()
            return
        }
        if (!canPost()) return
        runCatching { ensureChannel() }
            .onFailure { WizardLogger.w("AdbScreenNotifier", "创建屏幕会话通知渠道失败：${it.message}", it); return }
        val modeLabel = when (state.activeMode) {
            ScreenAccessMode.CONTROL -> "可操作"
            ScreenAccessMode.VIEW -> "仅查看"
            ScreenAccessMode.NONE -> "等待确认"
        }
        val progress = liveLine?.trim()?.takeIf { it.isNotEmpty() }?.take(96)
        val text = if (state.request != null && !active) {
            "等待确认：${state.request.title}（${state.request.action}）→ 打开应用查看确认弹窗"
        } else {
            buildString {
                append("屏幕会话进行中：").append(modeLabel).append(" · ").append(state.streamMode.label)
                if (state.imeActive) append(" · 输入法输入中")
                if (progress != null) {
                    append("\n实时进度：").append(progress).append("（悬浮小窗不可用，退到后台时仅显示进度）")
                }
                append("\n仅当前对话有效，点「停止」可随时结束")
            }
        }
        val contentText = if (active && state.request == null && progress != null) {
            "实时进度：$progress"
        } else {
            text.lineSequence().firstOrNull().orEmpty()
        }
        val stopIntent = Intent(appContext, AdbScreenStopReceiver::class.java)
            .setAction(ACTION_STOP)
        val stopPending = PendingIntent.getBroadcast(
            appContext,
            REQUEST_CODE_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = Intent(appContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openPending = PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setLargeIcon(Icon.createWithResource(appContext, R.drawable.ic_momo_avatar))
            .setContentTitle("Wizard 屏幕自动化")
            .setContentText(contentText)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openPending)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setShowWhen(false)
            .setOngoing(active)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(appContext, R.drawable.ic_stat_tunnel),
                    "停止屏幕会话",
                    stopPending,
                ).build(),
            )
            .build()
        runCatching { notificationManager?.notify(NOTIFICATION_ID, notification) }
            .onFailure { WizardLogger.w(TAG, "屏幕会话通知发送失败：${it.message}") }
    }

    fun cancel() {
        runCatching { notificationManager?.cancel(NOTIFICATION_ID) }
    }

    private fun ensureChannel() {
        runCatching {
            notificationManager?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "屏幕自动化会话",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
        }
    }

    private fun canPost(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return runCatching { notificationManager?.areNotificationsEnabled() == true }.getOrDefault(false)
    }

    companion object {
        const val ACTION_STOP = "com.wizard.wmb.action.ADB_SCREEN_STOP"
        const val CHANNEL_ID = "wmb_adb_screen"
        const val NOTIFICATION_ID = 0x0ADC
        private const val REQUEST_CODE_STOP = 0x0ADD
        private const val REQUEST_CODE_OPEN = 0x0ADE
        private const val TAG = "AdbScreenNotifier"
    }
}

/** 通知栏「停止屏幕会话」动作：立即撤销授权、停止采样并通知正在等待的模型调用。 */
class AdbScreenStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != AdbScreenNotifier.ACTION_STOP) return
        runCatching {
            val manager = context?.applicationContext?.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(AdbScreenNotifier.NOTIFICATION_ID)
        }
        AdbDeviceManager.stopScreenFromNotification()
    }
}