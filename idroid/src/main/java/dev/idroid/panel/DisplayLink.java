// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.view.Surface;
import android.view.SurfaceControl;

/**
 * JNI 符号锚点：libidroidpanel.so 导出的是 {@code Java_dev_idroid_panel_DisplayLink_*}，
 * 原生方法查找依赖原始类名 dev.idroid.panel.DisplayLink。内置版把 Java 实现迁到了
 * com.wizard.wmb.idroid，这里只保留同名原生声明与回调转发，避免 UnsatisfiedLinkError。
 * 本类必须由 R8 keep，禁止混淆或合并。
 */
public final class DisplayLink {
    public static native void setSurface(Surface surface, SurfaceControl parent, boolean companion);

    public static native void onPress(long periodNanos);

    public static native void setPacing(long periodNanos, long durationNanos, boolean drag);

    public static native void setFrameRate(float hz);

    public static native void setPanel(int left, int top, int width, int height, int quarterTurns, boolean on);

    public static native void setAlpha(float alpha);

    public static native long frameCount();

    public static native long frameSizeNative();

    public static native boolean onScreenNative();

    public static native boolean commitNativeTx(long nativeCtx, SurfaceControl.Transaction tx);

    public static native float[] bakedColorNative();

    public static native void setCursorImage(int width, int height, byte[] rgba);

    public static native void setCursorPos(
            int x, int y, int w, int h, int panelW, int panelH, boolean visible);

    public static native boolean listeningNative(String path);

    public static native void setDisplayRefreshRate(int displayId, float modeHz, float liveHz, boolean capped);

    // 原生库通过 GetStaticMethodID(env, cls, ...) 回调这几个方法，cls 是本类。
    public static void onFrameSize() {
        com.wizard.wmb.idroid.DisplayLink.onFrameSize();
    }

    public static void onLayerShown() {
        com.wizard.wmb.idroid.DisplayLink.onLayerShown();
    }

    public static void onColorApplied() {
        com.wizard.wmb.idroid.DisplayLink.onColorApplied();
    }

    public static boolean applyWithColor(float[] baked, long nativeCtx) {
        return com.wizard.wmb.idroid.DisplayLink.applyWithColor(baked, nativeCtx);
    }

    private DisplayLink() {}
}
