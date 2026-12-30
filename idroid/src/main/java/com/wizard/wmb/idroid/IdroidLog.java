// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.util.Log;

/**
 * 内置 Apple 环境统一日志入口。
 *
 * :idroid / :idroid_watch 进程启动时由宿主 WizardApp 通过 {@link Host} 接入 MagicBox 的
 * 全局日志系统（运行日志页、滚动文件、崩溃快照共用同一套记录与环形缓冲）。
 * 未安装宿主时（例如脱离 MagicBox 单独调试该模块）回退到 Android logcat，保证任何环境都有输出。
 */
public final class IdroidLog {
    /** 宿主日志桥：level 为 DEBUG/INFO/WARN/ERROR/FATAL，tag 为模块标签。 */
    public interface Host {
        void log(String level, String tag, String message, Throwable throwable);
    }

    private static volatile Host host;

    private IdroidLog() { }

    public static void install(Host h) {
        host = h;
    }

    public static void d(String tag, String msg) {
        write("DEBUG", tag, msg, null, Log.DEBUG);
    }

    public static void d(String tag, String msg, Throwable tr) {
        write("DEBUG", tag, msg, tr, Log.DEBUG);
    }

    public static void i(String tag, String msg) {
        write("INFO", tag, msg, null, Log.INFO);
    }

    public static void i(String tag, String msg, Throwable tr) {
        write("INFO", tag, msg, tr, Log.INFO);
    }

    public static void w(String tag, String msg) {
        write("WARN", tag, msg, null, Log.WARN);
    }

    public static void w(String tag, String msg, Throwable tr) {
        write("WARN", tag, msg, tr, Log.WARN);
    }

    public static void e(String tag, String msg) {
        write("ERROR", tag, msg, null, Log.ERROR);
    }

    public static void e(String tag, String msg, Throwable tr) {
        write("ERROR", tag, msg, tr, Log.ERROR);
    }

    public static void wtf(String tag, String msg) {
        write("FATAL", tag, msg, null, Log.ASSERT);
    }

    public static void wtf(String tag, String msg, Throwable tr) {
        write("FATAL", tag, msg, tr, Log.ASSERT);
    }

    public static String getStackTraceString(Throwable tr) {
        return Log.getStackTraceString(tr);
    }

    private static void write(String level, String tag, String msg, Throwable tr, int androidLevel) {
        Host h = host;
        if (h != null) {
            try {
                h.log(level, tag, msg, tr);
                return;
            } catch (Throwable ignored) {
                // 宿主日志异常不能影响 iDroid 本体，回退到 logcat
            }
        }
        switch (androidLevel) {
            case Log.DEBUG: Log.d(tag, msg, tr); break;
            case Log.INFO: Log.i(tag, msg, tr); break;
            case Log.WARN: Log.w(tag, msg, tr); break;
            case Log.ERROR: Log.e(tag, msg, tr); break;
            default: Log.wtf(tag, msg, tr); break;
        }
    }
}
