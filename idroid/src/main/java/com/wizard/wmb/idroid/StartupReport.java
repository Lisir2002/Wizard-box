// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 内置环境的启动诊断快照：固定写入 files/apple/startup-report.txt。
 *
 * iDroid 的 ikernel、GPU host 都是原生进程，崩溃或退出时不会经过 Java 的 CrashHandler；
 * 这里在每次启动开始与退出/失败时落一份纯文本报告（退出码、持续时间、启动标记与两份原生
 * 日志尾部），MagicBox 主进程的 Apple 页面和运行日志都直接读取同一个文件。
 */
final class StartupReport {

    private static final String NAME = "startup-report.txt";
    private static final String TRACE_NAME = "startup-trace.txt";
    private static final int TRACE_MAX_CHARS = 16000;
    private static final int IKERNEL_TAIL_CHARS = 6000;
    private static final int GPU_TAIL_CHARS = 3000;

    private StartupReport() { }


    /** 启动链路里程碑：独立追加写，保证在 Kernel.boot 之前崩溃/退出时也能留下现场。 */
    static void trace(Context c, String phase) {
        synchronized (StartupReport.class) {
            try {
                File f = new File(IdroidProcess.filesDir(c), TRACE_NAME);
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                String line = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"))
                        + " pid=" + android.os.Process.myPid()
                        + " tid=" + Thread.currentThread().getName()
                        + " " + phase + "\n";
                byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
                try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
                    long len = raf.length();
                    long keep = Math.max(0, TRACE_MAX_CHARS - bytes.length);
                    if (len > keep) {
                        raf.seek(len - keep);
                        byte[] tail = new byte[(int) keep];
                        raf.readFully(tail);
                        raf.setLength(0);
                        raf.seek(0);
                        raf.write(tail);
                        len = keep;
                    }
                    raf.seek(len);
                    raf.write(bytes);
                }
            } catch (Throwable t) {
                IdroidLog.w("StartupReport", "cannot append trace: " + phase, t);
            }
        }
    }

    private static File file(Context c) {
        return new File(IdroidProcess.filesDir(c), NAME);
    }

    /** 新一次启动开始时先落一份不含旧日志尾部的头，避免上一次失败内容混淆本次。 */
    static void bootStarted(Context c, boolean safe) {
        synchronized (StartupReport.class) {
            try {
                File f = file(c);
                String text = header(c, "boot-start", "safe=" + safe + " setupNeeded=" + safeNeeded(c)
                        + " phantom=" + safePhantom(c));
                writeText(f, text);
            } catch (Throwable t) {
                IdroidLog.w("StartupReport", "cannot write boot-start report", t);
            }
        }
    }

    /** 启动过程中任何失败、GPU 退出、客机退出（含正常关机/重启）都刷新为带原生日志尾部的报告。 */
    static void write(Context c, String phase, String detail) {
        synchronized (StartupReport.class) {
            try {
                File home = Kernel.home(c);
                StringBuilder b = new StringBuilder(header(c, phase, detail));
                b.append("--- ikernel.reboot ---\n").append(text(new File(home, "ikernel.reboot"), 200)).append('\n');
                b.append("--- ikernel.log tail ---\n").append(tail(new File(home, "ikernel.log"), IKERNEL_TAIL_CHARS)).append('\n');
                b.append("--- gpu-host.log tail ---\n").append(tail(new File(home, "gpu-host.log"), GPU_TAIL_CHARS)).append('\n');
                String args = text(new File(home, "ikernel.args"), 1200);
                if (!args.isEmpty()) b.append("--- ikernel.args ---\n").append(args).append('\n');
                String run = text(new File(home, "ikernel.run"), 1200);
                if (!run.isEmpty()) b.append("--- ikernel.run ---\n").append(run).append('\n');
                writeText(file(c), b.toString());
            } catch (Throwable t) {
                IdroidLog.w("StartupReport", "cannot write startup report", t);
            }
        }
    }

    private static String header(Context c, String phase, String detail) {
        File home = Kernel.home(c);
        StringBuilder b = new StringBuilder(512);
        b.append("time=").append(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)).append('\n');
        b.append("phase=").append(phase).append('\n');
        b.append("detail=").append(detail == null ? "" : detail).append('\n');
        b.append("system=").append(safeSystem(c)).append('\n');
        b.append("android=").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        try {
            b.append("nativeLib=").append(c.getApplicationInfo().nativeLibraryDir).append('\n');
        } catch (Throwable ignored) { }
        b.append("filesDir=").append(home.getAbsolutePath()).append('\n');
        b.append("rootLaunchd=").append(new File(home, "root/sbin/launchd").exists()).append('\n');
        b.append("setupDone=").append(safeSetupDone(c)).append('\n');
        b.append("phantom=").append(safePhantom(c)).append('\n');
        return b.toString();
    }

    private static boolean safeSetupDone(Context c) {
        try {
            return c.getSharedPreferences("setup", Context.MODE_PRIVATE).getBoolean("done", false);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean safeNeeded(Context c) {
        try {
            return Setup.needed(c);
        } catch (Throwable t) {
            return true;
        }
    }

    private static String safePhantom(Context c) {
        try {
            return String.valueOf(Setup.phantom(c));
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String safeSystem(Context c) {
        try {
            return Device.current(c).system;
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String tail(File f, int maxChars) {
        if (!f.isFile()) return "(missing)";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            int n = (int) Math.min(len, maxChars);
            byte[] buf = new byte[n];
            raf.seek(len - n);
            raf.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "(unreadable: " + t + ")";
        }
    }

    private static String text(File f, int maxChars) {
        if (!f.isFile()) return "";
        return tail(f, maxChars);
    }

    private static void writeText(File f, String text) {
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            java.nio.file.Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            IdroidLog.w("StartupReport", "write failed: " + f, t);
        }
    }
}