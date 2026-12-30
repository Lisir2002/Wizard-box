// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.graphics.Canvas;
import android.graphics.Paint;

/**
 * MagicBox 内置 Apple 实验环境的等待动画。
 *
 * 上游 iDroid 的启动画面（Android 机器人抱苹果）属于其保留图案，按 TRADEMARKS.md /
 * GPL-3.0 第 7(e) 条不得用于修改版；这里改为中性的三点脉冲与圆环，仍保持原有布局常量，
 * 让 PanelView 的启动/状态文字排版无需改变。
 */
final class BootAnimation {
    /** Seconds after which the intro is considered finished. */
    static final float INTRO = 4.3f;
    /** Bounds in old drawing units, kept for PanelView layout. */
    static final float WIDTH = 232, TOP = -150, BOTTOM = 74;

    private static final int FG = 0xFFD7D9E3;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);

    BootAnimation() {
        fill.setColor(FG);
        ring.setColor(FG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeCap(Paint.Cap.ROUND);
        ring.setStrokeWidth(7f);
    }

    /** Draws a neutral pulsing mark at {cx, cy}, `unit` pixels per old drawing unit. */
    void draw(Canvas c, float cx, float cy, float unit, float t) {
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);
        float fadeIn = Math.max(0f, Math.min(1f, t / 0.45f));
        float pulse = 0.5f + 0.5f * (float) Math.sin(t * 2.4f);
        ring.setAlpha((int) (150 * fadeIn * (0.55f + 0.45f * pulse)));
        c.drawCircle(0, -28, 62 + 8 * pulse, ring);
        fill.setAlpha((int) (235 * fadeIn));
        for (int i = -1; i <= 1; i++) {
            float phase = 0.5f + 0.5f * (float) Math.sin(t * 3.0f - i * 0.9f);
            fill.setAlpha((int) ((90 + 165 * phase) * fadeIn));
            c.drawCircle(i * 44, -28, 9 + 2 * phase, fill);
        }
        c.restore();
    }
}
