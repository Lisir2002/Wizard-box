// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Build;

import java.io.File;

/**
 * MagicBox 内置 iDroid 的进程入口与存储隔离工具。
 *
 * iDroid 的全部 Activity / Service / ContentProvider 都声明在 :idroid 或 :idroid_watch 进程；
 * WizardApp 发现自己是 iDroid 进程时只调用这里完成初始化，不创建 MagicBox 的 QEMU/Linux 容器。
 * iDroid 的固件根目录、日志与缓存全部收拢到 app 私有目录下的 apple/ 子目录，
 * 与 MagicBox 的 files/linux、files/linux-vm 等完全分离。
 */
public final class IdroidProcess {
    private static final String DIR_NAME = "apple";
    private static volatile String localizedTag = "";
    private static volatile Context localized;

    private IdroidProcess() { }

    public static void onCreate(Application app) {
        try {
            IdroidLog.i("IdroidProcess", "onCreate files=" + filesDir(app) + " cache=" + cacheDir(app)
                    + " firmware=" + hasFirmware(app) + " guestRunning=" + isGuestRunning(app));
        } catch (Throwable t) {
            IdroidLog.w("IdroidProcess", "onCreate state probe failed", t);
        }
        HostPrivilege.init(app);
        IdroidLog.i("IdroidProcess", "onCreate done");
    }

    /** 与 iDroid 原 IdroidApp 相同的应用级语言包装，但由 MagicBox 的 WizardApp 在 :idroid 进程调用。 */
    public static Resources wrapResources(Application app, Resources base) {
        String tag = AppLanguage.saved(app);
        if (tag.isEmpty()) return base;
        Context c = localized;
        if (c == null || !tag.equals(localizedTag)) {
            synchronized (IdroidProcess.class) {
                if (localized == null || !tag.equals(localizedTag)) {
                    localized = AppLanguage.wrap(app.getBaseContext(), tag);
                    localizedTag = tag;
                }
                c = localized;
            }
        }
        return c.getResources();
    }

    public static File filesDir(Context c) {
        return subDir(c, "files");
    }

    public static File cacheDir(Context c) {
        return subDir(c, "cache");
    }

    private static File subDir(Context c, String kind) {
        File base = c == null ? null : ("files".equals(kind) ? c.getFilesDir() : c.getCacheDir());
        if (base == null && c != null && c.getApplicationContext() != null) {
            Context app = c.getApplicationContext();
            base = "files".equals(kind) ? app.getFilesDir() : app.getCacheDir();
        }
        if (base == null) {
            base = new File(System.getProperty("java.io.tmpdir", "/data/local/tmp"));
        }
        File dir = new File(base, DIR_NAME);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }


    /** 当前选中的设备人类可读名称，不初始化 iDroid 的 WatchActivity 等运行态。 */
    public static String deviceName(Context c) {
        try {
            File choice = new File(filesDir(c), "device");
            String model = choice.exists()
                    ? new String(java.nio.file.Files.readAllBytes(choice.toPath()), "UTF-8").trim()
                    : "iPhone14,7";
            switch (model) {
                case "iPhone14,7": return "iPhone 14";
                case "iPad14,1": return "iPad mini (6th generation)";
                case "MacBookAir10,1": return "MacBook Air";
                case "Watch7,1": return "Apple Watch Series 9";
                case "AppleTV14,1": return "Apple TV 4K";
                case "HomeAccessory17,1": return "Apple HomeView";
                case "RealityDevice14,1": return "Apple Vision Pro";
                default: return model.isEmpty() ? "iPhone 14" : model;
            }
        } catch (Throwable t) {
            return "iPhone 14";
        }
    }

    private static String deviceSubdir(Context c) {
        try {
            File choice = new File(filesDir(c), "device");
            if (!choice.exists()) return null;
            String model = new String(java.nio.file.Files.readAllBytes(choice.toPath()), "UTF-8").trim();
            switch (model) {
                case "iPad14,1": return "pad";
                case "MacBookAir10,1": return "mac";
                case "Watch7,1": return "watch";
                case "AppleTV14,1": return "tv";
                case "HomeAccessory17,1": return "homeview";
                case "RealityDevice14,1": return "vision";
                default: return null;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前设备是否已经把 iOS 根文件系统准备好（对应 Kernel.hasFirmware）。 */
    public static boolean hasFirmware(Context c) {
        File base = filesDir(c);
        String sub = deviceSubdir(c);
        File home = sub == null ? base : new File(base, sub);
        return new File(home, "root/sbin/launchd").exists();
    }

    /** 是否有 iDroid 的 ikernel 进程在运行；通过 /proc 检查 exe 名，不依赖跨进程静态字段。 */
    public static boolean isGuestRunning(Context c) {
        File proc = new File("/proc");
        File[] entries = proc.listFiles();
        if (entries == null) return false;
        for (File entry : entries) {
            String name = entry.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            try {
                File exe = new File(entry, "exe");
                String target = exe.getCanonicalPath();
                if (target.endsWith("/libikernel.so") || target.endsWith("!/lib/arm64-v8a/libikernel.so")) {
                    return true;
                }
            } catch (Throwable ignored) { }
        }
        return false;
    }

    public static boolean launchSetup(Context c) {
        return startInternal(c, "com.wizard.wmb.idroid.SetupActivity");
    }

    public static boolean launchMain(Context c) {
        return startInternal(c, "com.wizard.wmb.idroid.MainActivity");
    }

    public static boolean launchSettings(Context c) {
        return startInternal(c, "com.wizard.wmb.idroid.SettingsActivity");
    }

    private static boolean startInternal(Context c, String className) {
        try {
            Intent intent = new Intent();
            intent.setClassName(c.getPackageName(), className);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(intent);
            IdroidLog.i("IdroidProcess", "start " + className);
            return true;
        } catch (Throwable t) {
            IdroidLog.e("IdroidProcess", "start failed: " + className, t);
            return false;
        }
    }

    public static boolean requestStop(Context c) {
        return startControl(c, IdroidControlService.ACTION_STOP);
    }

    public static boolean requestDeleteSystem(Context c) {
        return startControl(c, IdroidControlService.ACTION_DELETE);
    }

    private static boolean startControl(Context c, String action) {
        try {
            Intent intent = new Intent(c, IdroidControlService.class).setAction(action);
            c.startService(intent);
            IdroidLog.i("IdroidProcess", "control action=" + action);
            return true;
        } catch (Throwable t) {
            IdroidLog.e("IdroidProcess", "control action failed: " + action, t);
            return false;
        }
    }

    /** 当前进程是否为 iDroid 的独立进程（API 28+ 用系统进程名，旧版读 cmdline）。 */
    public static boolean isIdroidProcess(Application app) {
        String name = null;
        if (Build.VERSION.SDK_INT >= 28) {
            name = Application.getProcessName();
        }
        if (name == null || name.isEmpty()) {
            try {
                name = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/proc/self/cmdline")), "UTF-8").trim();
                int zero = name.indexOf('\0');
                if (zero >= 0) name = name.substring(0, zero);
            } catch (Throwable ignored) { }
        }
        if (name == null) return false;
        return name.endsWith(":idroid") || name.endsWith(":idroid_watch");
    }
}
