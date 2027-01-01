package com.wizard.wmb.util

import android.app.Notification
import android.content.Context
import android.os.Build

/** Android 8.0 以下没有通知渠道，Notification.Builder 需要退回旧构造器。 */
internal object NotificationCompatUtil {
    fun builder(context: Context, channelId: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context).setPriority(Notification.PRIORITY_LOW)
        }
}
