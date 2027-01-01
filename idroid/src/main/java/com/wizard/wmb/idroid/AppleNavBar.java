// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Apple 运行时底部的 iOS 风格四键导航：返回、主屏、多任务、关机。
 *
 * <p>作为独立底栏占据宿主底部一条安全区，宿主同时把这条高度从 guest 显示规格中扣除，
 * 因此 iOS 内容永远不会被底栏盖住。底栏的明暗与材质直接跟随 guest 写入系统的
 * 外观状态（{@link GuestAppearance}）：浅色时整条底栏与胶囊为浅色玻璃、深色图标；
 * 深色时切换为深色玻璃与浅色图标，不再依赖 PixelCopy 采样窗口（GPU 图层不会被
 * Window PixelCopy 捕获，旧采样会固定得到黑色）。
 */
final class AppleNavBar extends LinearLayout {
    static final int HEIGHT_DP = 35;

    interface Action {
        void run();
    }

    private static final long THEME_POLL_MS = 200L;

    private final PanelView panel;
    private final Context appContext;
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hairlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF capsule = new RectF();
    private final Path capsuleClip = new Path();
    private final List<ImageButton> buttons = new ArrayList<>();

    private volatile boolean dark;
    private ScheduledExecutorService themeWatcher;

    private final int insetH;
    private final int insetV;
    private final float radius;

    AppleNavBar(Context context, Window window, PanelView panel,
                Action back, Action home, Action switcher, Action power) {
        super(context);
        this.appContext = context.getApplicationContext();
        this.panel = panel;
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER);
        setWillNotDraw(false);
        setClickable(false);
        setBackground(null);
        insetH = dp(18);
        insetV = dp(3);
        radius = Math.max(1f, (dp(HEIGHT_DP) - insetV * 2) / 2f);
        setPadding(insetH, insetV, insetH, insetV);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(insetH, insetV, Math.max(insetH + 1, view.getWidth() - insetH),
                        Math.max(insetV + 1, view.getHeight() - insetV), radius);
            }
        });
        setElevation(dp(2));
        dark = Boolean.TRUE.equals(GuestAppearance.read(context));
        addButton(build(context, R.drawable.ic_nav_back, R.string.nav_back, back, 0.9f));
        addButton(build(context, R.drawable.ic_nav_home, R.string.nav_home, home, 1f));
        addButton(build(context, R.drawable.ic_nav_switcher, R.string.nav_switcher, switcher, 0.9f));
        addButton(build(context, R.drawable.ic_nav_power, R.string.nav_power, power, 0.9f));
        applyIconTheme();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void addButton(ImageButton button) {
        buttons.add(button);
        addView(button, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
    }

    private ImageButton build(Context context, int icon, int label, Action action, float iconAlpha) {
        ImageButton b = new ImageButton(context);
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setContentDescription(context.getString(label));
        b.setTooltipText(context.getString(label));
        b.setPadding(0, 0, 0, 0);
        b.setTag(iconAlpha);
        b.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            action.run();
        });
        return b;
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (Build.VERSION.SDK_INT >= 29 && getWidth() > 0 && getHeight() > 0) {
            // 让 Android 的左右/底部返回手势避开四键区；点击与长按仍由按钮接收。
            setSystemGestureExclusionRects(Collections.singletonList(
                    new Rect(0, 0, getWidth(), getHeight())));
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startThemeWatch();
    }

    @Override protected void onDetachedFromWindow() {
        stopThemeWatch();
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) requestThemeRefresh();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) requestThemeRefresh();
    }

    /**
     * 轮询固定运行在后台单线程上，不随视图可见性/窗口焦点启停，也不占用主线程做文件 IO。
     * 这样即使宿主主线程正忙、通知栏显示或底栏短暂隐藏，重新可见时也能立刻得到最新外观。
     */
    private void startThemeWatch() {
        if (themeWatcher != null) return;
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "apple-nav-appearance");
            t.setDaemon(true);
            return t;
        });
        themeWatcher = executor;
        executor.scheduleWithFixedDelay(this::pollTheme, 0, THEME_POLL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopThemeWatch() {
        ScheduledExecutorService executor = themeWatcher;
        themeWatcher = null;
        if (executor != null) executor.shutdownNow();
    }

    private void requestThemeRefresh() {
        ScheduledExecutorService executor = themeWatcher;
        if (executor == null || executor.isShutdown()) return;
        try { executor.execute(this::pollTheme); } catch (RuntimeException ignored) { }
    }

    /** 每次直接读 guest 偏好内容（GuestAppearance 不做 stat 缓存）；变化时切回主线程重绘。 */
    private void pollTheme() {
        try {
            Boolean value = GuestAppearance.read(appContext);
            if (value == null || value.booleanValue() == dark) return;
            Boolean latest = value;
            post(() -> {
                if (!isAttachedToWindow() || latest.booleanValue() == dark) return;
                dark = latest.booleanValue();
                applyIconTheme();
                IdroidLog.i("AppleNavBar", "iOS appearance -> " + (dark ? "dark" : "light"));
            });
        } catch (Throwable t) {
            IdroidLog.w("AppleNavBar", "appearance poll failed", t);
        }
    }

    private void applyIconTheme() {
        int primary = dark ? 0xFFF7F7FA : 0xFF0B0B0F;
        int rippleColor = dark ? 0x38FFFFFF : 0x1F000000;
        for (ImageButton button : buttons) {
            float alpha = button.getTag() instanceof Float ? (Float) button.getTag() : 1f;
            int alphaByte = Math.max(0, Math.min(255, Math.round(255f * alpha)));
            int tint = (alphaByte << 24) | (primary & 0x00FFFFFF);
            button.setImageTintList(ColorStateList.valueOf(tint));
            GradientDrawable mask = new GradientDrawable();
            mask.setShape(GradientDrawable.RECTANGLE);
            mask.setColor(0xFFFFFFFF);
            mask.setCornerRadius(dp(12));
            Drawable insetMask = new InsetDrawable(mask, dp(4), dp(2), dp(4), dp(2));
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), null, insetMask));
        }
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        // 0) 整条底栏背板：与 iOS 分组背景色一致，浅色/深色随 guest 外观立即切换。
        fillPaint.setShader(null);
        fillPaint.setColor(dark ? 0xFF1C1C1E : 0xFFF2F2F7);
        canvas.drawRect(0, 0, w, h, fillPaint);

        // 1) 顶部分隔发丝线。
        Paint edge = hairlinePaint;
        edge.setShader(null);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(Math.max(1f, dp(0.6f)));
        edge.setColor(dark ? 0x26FFFFFF : 0x1F000000);
        canvas.drawLine(0, edge.getStrokeWidth() * 0.5f, w, edge.getStrokeWidth() * 0.5f, edge);

        float left = insetH;
        float top = insetV;
        float right = Math.max(left + 1, w - insetH);
        float bottom = Math.max(top + 1, h - insetV);
        capsule.set(left, top, right, bottom);

        capsuleClip.rewind();
        capsuleClip.addRoundRect(capsule, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(capsuleClip);

        // 2) 胶囊本体：浅色为乳白玻璃，深色为抬高的深色玻璃。
        fillPaint.setShader(null);
        fillPaint.setColor(dark ? 0xCC2C2C2E : 0xE6FFFFFF);
        canvas.drawRoundRect(capsule, radius, radius, fillPaint);

        // 3) 顶部柔光透镜与竖向明暗，保留 iOS 26 Liquid Glass 的厚薄层次。
        sheenPaint.setShader(new RadialGradient(left + (right - left) * 0.24f, top + (bottom - top) * 0.05f,
                Math.max(1f, (right - left) * 0.40f),
                new int[] { dark ? 0x33FFFFFF : 0xA6FFFFFF, 0x00FFFFFF },
                new float[] { 0f, 1f }, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(capsule, radius, radius, sheenPaint);
        glossPaint.setShader(new LinearGradient(0f, top, 0f, bottom,
                new int[] { dark ? 0x24FFFFFF : 0x66FFFFFF, 0x00FFFFFF, dark ? 0x26000000 : 0x12000000 },
                new float[] { 0f, 0.42f, 1f }, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(capsule, radius, radius, glossPaint);

        // 4) 顶部细镜面高光线。
        Paint line = hairlinePaint;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(Math.max(1f, dp(0.75f)));
        line.setShader(new LinearGradient(left, 0f, right, 0f,
                new int[] { 0x00FFFFFF, dark ? 0x4DFFFFFF : 0xD9FFFFFF, 0x00FFFFFF },
                new float[] { 0.10f, 0.48f, 0.92f }, Shader.TileMode.CLAMP));
        canvas.drawLine(left + radius, top + dp(1.1f), right - radius, top + dp(1.1f), line);
        canvas.restore();

        // 5) 细折射描边 + 极淡外轮廓。
        rimPaint.setStyle(Paint.Style.STROKE);
        rimPaint.setStrokeWidth(Math.max(1f, dp(0.8f)));
        rimPaint.setShader(new LinearGradient(0f, top, 10f, bottom,
                new int[] { dark ? 0x66FFFFFF : 0xE6FFFFFF, dark ? 0x14FFFFFF : 0x40FFFFFF, dark ? 0x33FFFFFF : 0x66FFFFFF },
                new float[] { 0f, 0.5f, 1f }, Shader.TileMode.CLAMP));
        float sw = rimPaint.getStrokeWidth() * 0.5f;
        RectF rim = new RectF(capsule);
        rim.inset(sw, sw);
        canvas.drawRoundRect(rim, Math.max(1f, radius - sw), Math.max(1f, radius - sw), rimPaint);
        hairlinePaint.setShader(null);
        hairlinePaint.setStyle(Paint.Style.STROKE);
        hairlinePaint.setStrokeWidth(Math.max(1f, dp(0.5f)));
        hairlinePaint.setColor(dark ? 0x26FFFFFF : 0x1A000000);
        RectF outer = new RectF(capsule);
        outer.inset(-dp(0.25f), -dp(0.25f));
        canvas.drawRoundRect(outer, radius, radius, hairlinePaint);
        super.onDraw(canvas);
    }
}
