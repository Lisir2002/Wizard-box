// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/**
 * 运行在 :idroid 进程内的控制服务：由 MagicBox 主进程的独立页面发来停止/删除指令，
 * 实际调用 iDroid 自身的 Kernel.shutdownAll() / Kernel.deleteSystem()，
 * 避免主进程直接触碰 iDroid 的静态运行态。
 */
public class IdroidControlService extends Service {
    public static final String ACTION_STOP = "com.wizard.wmb.idroid.action.STOP";
    public static final String ACTION_DELETE = "com.wizard.wmb.idroid.action.DELETE";
    private static final String TAG = "IdroidControl";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final String action = intent == null ? null : intent.getAction();
        final int id = startId;
        new Thread(() -> {
            try {
                if (ACTION_STOP.equals(action)) {
                    Kernel.shutdownAll(getApplicationContext());
                    // 让 shutdownAll 的收尾完成后再结束 :idroid 进程，回收全部内存。
                    android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
                    main.postDelayed(() -> {
                        stopSelf(id);
                        android.os.Process.killProcess(android.os.Process.myPid());
                    }, 700);
                    return;
                }
                if (ACTION_DELETE.equals(action)) {
                    if (DownloadService.running()) {
                        Log.w(TAG, "delete refused: firmware download/install is running");
                    } else if (Installer.busy()) {
                        Log.w(TAG, "delete refused: installer is busy");
                    } else {
                        boolean moved = Kernel.deleteSystem(getApplicationContext(), Device.current(getApplicationContext()));
                        if (moved) Kernel.finishDeleting(getApplicationContext());
                        Log.i(TAG, "delete system moved=" + moved);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "control action failed: " + action, t);
            } finally {
                if (!ACTION_STOP.equals(action)) stopSelf(id);
            }
        }, "idroid-control").start();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
