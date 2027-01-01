// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Properties;

/**
 * MagicBox Apple 实验环境与 iDroid 之间的共享配置。
 *
 * <p>宿主与 :idroid 分属两个进程，Android 的 SharedPreferences 不做多进程同步；这里把
 * 配置放在 files/apple/wizard-config.properties，由宿主原子写入，iDroid 按文件修改时间
 * 读取，避免进程间缓存导致配置不生效。所有配置都只在下次启动 Apple 环境时生效。
 */
final class WizardConfig {
    static final String FILE = "wizard-config.properties";
    static final String PERF_AUTO = "auto";
    static final String PERF_PERFORMANCE = "performance";
    static final String PERF_BATTERY = "battery";

    static final String KEY_PERF_MODE = "perf_mode";
    static final String KEY_BOTTOM_NAV = "bottom_nav";
    static final String KEY_BACK_PREVIOUS = "back_previous";
    static final String KEY_GESTURE_SHIELD = "gesture_shield";
    static final String KEY_DOUBLE_SWIPE_STATUS = "double_swipe_status";
    static final String KEY_PACGA_FAST = "pacga_fast";
    static final String KEY_GLASS_COMPAT = "glass_compat";
    static final String KEY_NEUTRAL_COLOR = "neutral_color";

    private static long cachedModified = Long.MIN_VALUE;
    private static int cachedLength = -1;
    private static Properties cached;

    private WizardConfig() { }

    static synchronized String get(Context c, String key, String fallback) {
        Properties p = load(c);
        String value = p == null ? null : p.getProperty(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    static synchronized boolean getBoolean(Context c, String key, boolean fallback) {
        String value = get(c, key, null);
        if (value == null) return fallback;
        return "true".equalsIgnoreCase(value) || "1".equals(value) || "yes".equalsIgnoreCase(value);
    }

    static String perfMode(Context c) {
        String mode = get(c, KEY_PERF_MODE, PERF_AUTO);
        if (PERF_PERFORMANCE.equals(mode) || PERF_BATTERY.equals(mode)) return mode;
        return PERF_AUTO;
    }

    static boolean isPerformance(Context c) {
        return PERF_PERFORMANCE.equals(perfMode(c));
    }

    static boolean isBattery(Context c) {
        return PERF_BATTERY.equals(perfMode(c));
    }

    static boolean bottomNav(Context c) {
        return getBoolean(c, KEY_BOTTOM_NAV, true);
    }

    static boolean backToPrevious(Context c) {
        return getBoolean(c, KEY_BACK_PREVIOUS, true);
    }

    static boolean gestureShield(Context c) {
        return getBoolean(c, KEY_GESTURE_SHIELD, true);
    }

    static boolean doubleSwipeStatus(Context c) {
        return getBoolean(c, KEY_DOUBLE_SWIPE_STATUS, true);
    }

    static boolean pacgaFast(Context c) {
        return getBoolean(c, KEY_PACGA_FAST, true);
    }

    static boolean glassCompat(Context c) {
        // 默认关闭：GPU 模式下保留 iOS 原生 Liquid Glass 高级材质；仅兼容或省电场景手动开启。
        return getBoolean(c, KEY_GLASS_COMPAT, false);
    }

    static boolean neutralColor(Context c) {
        // 默认开启：中和 iOS 原彩显示/夜览和暖色传感器读数造成的整体偏黄。
        return getBoolean(c, KEY_NEUTRAL_COLOR, true);
    }

    private static Properties load(Context c) {
        if (c == null) return cached;
        File file = new File(IdroidProcess.filesDir(c), FILE);
        long modified = file.lastModified();
        int length = (int) file.length();
        if (cached != null && modified == cachedModified && length == cachedLength) return cached;
        Properties loaded = new Properties();
        if (file.isFile()) {
            try (FileInputStream in = new FileInputStream(file)) {
                loaded.load(in);
            } catch (IOException e) {
                // 读取失败时沿用上一次成功值，避免半写入或临时文件影响启动。
                if (cached != null) return cached;
            }
        }
        cached = loaded;
        cachedModified = modified;
        cachedLength = length;
        return cached;
    }
}
