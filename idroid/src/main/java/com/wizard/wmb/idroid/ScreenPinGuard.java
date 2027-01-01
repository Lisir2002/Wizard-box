// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.app.KeyguardManager;
import android.content.Context;
import android.provider.Settings;

/**
 * Android 固定屏幕（Screen pinning）的系统退出策略。
 *
 * <p>系统设置「退出固定屏幕时锁屏」开启（或未写入该值且设备设有安全锁屏）时，
 * {@code stopLockTask()} 会让 WindowManager 立刻锁屏并要求重新验证。Apple 运行时的
 * 关机、返回实验室和临时唤出状态栏都需要解除固定，因此必须先判断这一策略：
 * 走出固定会锁屏的设备不再自动进入固定屏幕，避免关机退出后把宿主屏幕锁住。
 */
final class ScreenPinGuard {
    static final String LOCK_TO_APP_EXIT_LOCKED = "lock_to_app_exit_locked";

    private ScreenPinGuard() { }

    /** 解除固定屏幕是否会被系统判定为需要立刻锁屏。 */
    static boolean unpinLocksScreen(Context c) {
        if (c == null) return false;
        try {
            int value = Settings.Secure.getInt(c.getContentResolver(),
                    LOCK_TO_APP_EXIT_LOCKED, -1);
            if (value >= 0) return value != 0;
        } catch (RuntimeException ignored) {
            // Some vendor ROMs restrict reading Secure settings; fall through to keyguard state.
        }
        KeyguardManager keyguard = c.getSystemService(KeyguardManager.class);
        return keyguard != null && keyguard.isDeviceSecure();
    }
}
