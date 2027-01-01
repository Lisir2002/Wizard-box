// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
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
        IdroidLog.i(TAG, "onStartCommand action=" + action + " startId=" + id);
        new Thread(() -> {
            try {
                if (ACTION_STOP.equals(action)) {
                    IdroidLog.i(TAG, "stop: shutdownAll begin");
                    Kernel.shutdownAll(getApplicationContext());
                    IdroidLog.i(TAG, "stop: shutdownAll done; returning to Apple lab");
                    // 无论从快捷操作、设置还是宿主“停止 Apple 环境”关闭，都回到 Apple 实验环境页。
                    android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
                    main.post(() -> WizardHost.returnToAppleLab(getApplicationContext()));
                    main.postDelayed(() -> {
                        stopSelf(id);
                        android.os.Process.killProcess(android.os.Process.myPid());
                    }, 700);
                    return;
                }
                if (ACTION_DELETE.equals(action)) {
                    if (DownloadService.running()) {
                        IdroidLog.w(TAG, "delete refused: firmware download/install is running");
                    } else if (Installer.busy()) {
                        IdroidLog.w(TAG, "delete refused: installer is busy");
                    } else {
                        IdroidLog.i(TAG, "delete: begin");
                        boolean moved = Kernel.deleteSystem(getApplicationContext(), Device.current(getApplicationContext()));
                        if (moved) Kernel.finishDeleting(getApplicationContext());
                        IdroidLog.i(TAG, "delete system moved=" + moved);
                    }
                }
            } catch (Throwable t) {
                IdroidLog.w(TAG, "control action failed: " + action, t);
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
