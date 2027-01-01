// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;

/** 从 :idroid 返回 MagicBox 主界面的 Apple 实验环境页。 */
final class WizardHost {
    static final String ACTION_OPEN_APPLE_LAB = "com.wizard.wmb.action.OPEN_APPLE_LAB";
    private static final String TAG = "iDroid";

    private WizardHost() { }

    /**
     * 离开 Apple 环境前退出 Android 屏幕固定，保证实验室和 iOS 以外的应用可正常操作。
     * 若系统设置为「退出固定屏幕时锁屏」，解除固定会立刻锁住宿主屏幕，此时保持固定不解除，
     * 由同任务的 CLEAR_TOP 直接回到实验室，避免关机后锁屏。
     */
    static void releaseScreenPin(Context c) {
        if (c == null) return;
        try {
            ActivityManager am = c.getSystemService(ActivityManager.class);
            if (am != null && am.getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_NONE) return;
            if (ScreenPinGuard.unpinLocksScreen(c)) {
                IdroidLog.i(TAG, "releaseScreenPin skipped: unpin would lock the device");
                return;
            }
            if (c instanceof Activity) ((Activity) c).stopLockTask();
        } catch (IllegalStateException | SecurityException e) {
            IdroidLog.w(TAG, "releaseScreenPin failed", e);
        }
    }

    static boolean returnToAppleLab(Context c) {
        if (c == null) return false;
        releaseScreenPin(c);
        try {
            Intent intent = new Intent(ACTION_OPEN_APPLE_LAB)
                    .setClassName(c.getPackageName(), "com.wizard.wmb.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            c.startActivity(intent);
            return true;
        } catch (RuntimeException e) {
            IdroidLog.w(TAG, "returnToAppleLab failed", e);
            return false;
        }
    }
}
