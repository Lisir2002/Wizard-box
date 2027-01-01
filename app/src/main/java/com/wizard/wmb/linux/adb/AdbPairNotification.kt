package com.wizard.wmb.linux.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.core.content.ContextCompat
import com.wizard.wmb.MainActivity
import com.wizard.wmb.R
import com.wizard.wmb.util.NotificationCompatUtil
import com.wizard.wmb.log.WizardLogger

/**
 * 无线调试配对通知：把 6 位配对码输入直接放在通知栏里，
 * 与系统无线调试配对对话框配合，用户不必在设置与应用之间来回切换。
 */
internal class AdbPairNotifier(context: Context) {
    private val appContext = context.applicationContext

    private val notificationManager: NotificationManager? =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    fun showPrompt(
        text: String = "在通知栏直接输入 6 位配对码即可完成配对，无需切回应用。",
    ): Boolean = post(build(text = text, withInput = true))

    fun showBusy(): Boolean {
        ensureChannel()
        val notification = NotificationCompatUtil.builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setLargeIcon(Icon.createWithResource(appContext, R.drawable.ic_momo_avatar))
            .setContentTitle(TITLE)
            .setContentText("正在配对设备，请稍候…")
            .setContentIntent(contentIntent())
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setShowWhen(false)
            .setProgress(0, 0, true)
            .build()
        return post(notification)
    }

    fun showError(message: String): Boolean {
        val safe = message.lineSequence().joinToString(" ").trim().take(120)
        return post(
            build(
                text = "无法完成配对：$safe\n点「输入配对码」可重试。",
                withInput = true,
            ),
        )
    }

    fun cancel() {
        runCatching { notificationManager?.cancel(NOTIFICATION_ID) }
    }

    private fun build(text: String, withInput: Boolean): Notification {
        ensureChannel()
        val builder = NotificationCompatUtil.builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setLargeIcon(Icon.createWithResource(appContext, R.drawable.ic_momo_avatar))
            .setContentTitle(TITLE)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent())
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        if (withInput) {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val replyIntent = Intent(appContext, AdbPairCodeReceiver::class.java).setAction(ACTION_PAIR_CODE)
            val replyPending = PendingIntent.getBroadcast(appContext, REQUEST_CODE_REPLY, replyIntent, flags)
            val input = RemoteInput.Builder(EXTRA_KEY_REPLY)
                .setLabel("输入 6 位配对码")
                .build()
            val action = Notification.Action.Builder(
                Icon.createWithResource(appContext, R.drawable.ic_stat_tunnel),
                "输入配对码",
                replyPending,
            ).addRemoteInput(input).build()
            builder.addAction(action)
        }
        return builder.build()
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(appContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_OPEN,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            notificationManager?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "无线调试配对",
                    NotificationManager.IMPORTANCE_DEFAULT,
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

    private fun post(notification: Notification): Boolean {
        if (!canPost()) return false
        return runCatching {
            notificationManager?.notify(NOTIFICATION_ID, notification)
            true
        }.onFailure { WizardLogger.w(TAG, "配对通知发送失败：${it.message}") }.getOrDefault(false)
    }

    companion object {
        const val ACTION_PAIR_CODE = "com.wizard.wmb.action.ADB_PAIR_CODE"
        const val EXTRA_KEY_REPLY = "adb_pair_code"
        const val CHANNEL_ID = "wmb_adb_pairing"
        const val NOTIFICATION_ID = 0x0ADB
        private const val REQUEST_CODE_OPEN = 0x0AD0
        private const val REQUEST_CODE_REPLY = 0x0AD1
        private const val TITLE = "无线调试配对"
        private const val TAG = "AdbPairNotifier"
    }
}

/** 接收通知栏 RemoteInput 返回的配对码，转交给当前进程内的 [AdbDeviceManager]。 */
class AdbPairCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != AdbPairNotifier.ACTION_PAIR_CODE) return
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val raw = results.getCharSequence(AdbPairNotifier.EXTRA_KEY_REPLY)?.toString()
        AdbDeviceManager.submitCodeFromNotification(raw)
    }
}