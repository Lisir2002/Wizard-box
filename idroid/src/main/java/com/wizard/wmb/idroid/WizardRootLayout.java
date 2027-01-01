// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.content.Context;
import android.view.MotionEvent;
import android.widget.FrameLayout;

/**
 * 观察面板顶部的连续两次快速下滑，不消费触摸事件，事件仍交给 PanelView / iOS。
 *
 * <p>只有两次「从极顶部起手、短促快划」才唤出 Android 状态栏：iOS 通知中心展开后的
 * 连续下拉滚动通常更慢、第二下起手也不在极顶部，不应被误判成双划而吞掉手势。
 */
final class WizardRootLayout extends FrameLayout {
    interface Listener {
        void onDoubleTopSwipe();
    }

    private static final long MAX_DURATION_MS = 320L;
    private static final long MAX_GAP_MS = 320L;

    private final Listener listener;
    private final float topZonePx;
    private final float minDistancePx;
    private final float maxHorizontalDriftPx;
    private boolean tracking;
    private boolean armed;
    private float downX, downY;
    private long downTime;
    private long lastSwipeAt;
    private boolean triggered;

    WizardRootLayout(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        float density = context.getResources().getDisplayMetrics().density;
        topZonePx = 24f * density;
        minDistancePx = 56f * density;
        maxHorizontalDriftPx = 24f * density;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        observe(ev);
        return super.dispatchTouchEvent(ev);
    }

    private void resetPair() {
        lastSwipeAt = 0;
        armed = false;
    }

    private void observe(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            tracking = false;
            triggered = false;
            armed = false;
            float y = ev.getY();
            long now = ev.getEventTime();
            if (y <= getPaddingTop() + topZonePx) {
                tracking = true;
                downX = ev.getX();
                downY = y;
                downTime = now;
                armed = lastSwipeAt > 0 && now >= lastSwipeAt && now - lastSwipeAt <= MAX_GAP_MS;
            } else {
                resetPair();
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (tracking && ev.getEventTime() - downTime > MAX_DURATION_MS) {
                // 慢速长拖（例如拉开/滚动通知中心）不是「双划唤出状态栏」的候选。
                resetPair();
            }
        } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && tracking) {
            boolean up = action == MotionEvent.ACTION_UP;
            tracking = false;
            if (!up) {
                resetPair();
                return;
            }
            float dx = Math.abs(ev.getX() - downX);
            float dy = ev.getY() - downY;
            long elapsed = ev.getEventTime() - downTime;
            boolean quickFlick = dy >= minDistancePx && dx <= maxHorizontalDriftPx
                    && elapsed >= 0 && elapsed <= MAX_DURATION_MS;
            if (!quickFlick) {
                resetPair();
                return;
            }
            long now = ev.getEventTime();
            if (armed && !triggered) {
                triggered = true;
                resetPair();
                if (listener != null) listener.onDoubleTopSwipe();
            } else {
                lastSwipeAt = now;
            }
        }
    }
}
