/*
 * Copyright (c) 2026 EKA2L1 Team
 *
 * This file is part of EKA2L1 project.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.github.eka2l1.emu.overlay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.github.eka2l1.emu.Emulator;

/**
 * Left/right touch buttons that steer tilt controlled games.
 *
 * The buttons sit in the side bars next to a 16:9 game image, so they do not cover
 * anything the game draws. Each button is its own small view: a finger that lands
 * anywhere else still goes to the game, even while the other thumb is steering.
 *
 * While enabled, the device accelerometer is replaced by a synthetic reading: level
 * for straight ahead, rolled sideways while a button is held.
 */
public class SteeringView {
    private static final float GRAVITY = 9.80665f;
    // Sideways component at full lock, in g. 0.45 g already gives a hard turn.
    private static final float FULL_LOCK = 0.5f;
    // Seconds to go from straight to full lock, and to centre again.
    private static final float RAMP_IN = 0.16f;
    private static final float RAMP_OUT = 0.10f;

    private final ViewGroup parent;
    private final Button left;
    private final Button right;

    private boolean active;
    private boolean swapped;
    private float steer;
    private long lastFrameNanos;

    private final Runnable animator = new Runnable() {
        @Override
        public void run() {
            long now = System.nanoTime();
            float dt = Math.min((now - lastFrameNanos) / 1e9f, 0.05f);
            lastFrameNanos = now;

            float target = target();
            float rate = (Math.abs(target) > Math.abs(steer) ? 1.0f / RAMP_IN : 1.0f / RAMP_OUT) * dt;
            if (Math.abs(target - steer) <= rate) {
                steer = target;
            } else {
                steer += Math.signum(target - steer) * rate;
            }

            sendTilt();
            if (steer != target) {
                left.postOnAnimation(this);
            }
        }
    };

    public SteeringView(ViewGroup parent) {
        this.parent = parent;
        Context context = parent.getContext();
        left = new Button(context, true);
        right = new Button(context, false);
        parent.addView(left, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.START));
        parent.addView(right, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.START));
        parent.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                v.post(this::place);
            }
        });
        place();
    }

    private void place() {
        int w = parent.getWidth();
        int h = parent.getHeight();
        if (w == 0 || h == 0) {
            return;
        }
        float bar = (w - h * 16.0f / 9.0f) / 2.0f;
        if (bar < w * 0.10f) {
            bar = w * 0.10f;
        }
        int bw = Math.round(bar);
        int top = Math.round(h * 0.38f);
        int bh = Math.round(h * 0.58f);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) left.getLayoutParams();
        lp.width = bw;
        lp.height = bh;
        lp.leftMargin = 0;
        lp.topMargin = top;
        left.setLayoutParams(lp);

        lp = (FrameLayout.LayoutParams) right.getLayoutParams();
        lp.width = bw;
        lp.height = bh;
        lp.leftMargin = w - bw;
        lp.topMargin = top;
        right.setLayoutParams(lp);
    }

    public void setActive(boolean enable) {
        if (active == enable) {
            return;
        }
        active = enable;
        left.release();
        right.release();
        steer = 0.0f;
        left.setVisibility(enable ? View.VISIBLE : View.GONE);
        right.setVisibility(enable ? View.VISIBLE : View.GONE);
        left.removeCallbacks(animator);
        if (enable) {
            left.bringToFront();
            right.bringToFront();
            sendTilt();
        } else {
            Emulator.setTiltOverride(false, 0, 0, 0);
        }
    }

    public boolean isActive() {
        return active;
    }

    /** Flip which way the buttons turn, for games that read the roll the other way. */
    public void setSwapped(boolean swap) {
        swapped = swap;
        sendTilt();
    }

    public boolean isSwapped() {
        return swapped;
    }

    private float target() {
        float t = 0.0f;
        if (left.held) t += 1.0f;
        if (right.held) t -= 1.0f;
        return t;
    }

    private void sendTilt() {
        if (!active) {
            return;
        }
        // In NFS Shift a negative Y component turns the car left.
        float side = (swapped ? steer : -steer) * FULL_LOCK;
        float down = (float) Math.sqrt(Math.max(0.0f, 1.0f - side * side));
        Emulator.setTiltOverride(true, 0.0f, side * GRAVITY, down * GRAVITY);
    }

    private void kick() {
        lastFrameNanos = System.nanoTime();
        left.removeCallbacks(animator);
        left.postOnAnimation(animator);
    }

    private class Button extends View {
        private final boolean pointsLeft;
        private final RectF rect = new RectF();
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrowPath = new Path();
        boolean held;

        Button(Context context, boolean pointsLeft) {
            super(context);
            this.pointsLeft = pointsLeft;
            float density = context.getResources().getDisplayMetrics().density;
            fill.setStyle(Paint.Style.FILL);
            outline.setStyle(Paint.Style.STROKE);
            outline.setStrokeWidth(2.0f * density);
            arrow.setStyle(Paint.Style.FILL);
            setVisibility(GONE);
        }

        void release() {
            held = false;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float pad = getWidth() * 0.12f;
            rect.set(pad, pad, getWidth() - pad, getHeight() - pad);
            float radius = Math.min(rect.width(), rect.height()) * 0.25f;
            fill.setColor(held ? 0x66FFFFFF : 0x22FFFFFF);
            outline.setColor(held ? 0xCCFFFFFF : 0x66FFFFFF);
            arrow.setColor(held ? 0xFFFFFFFF : 0xB3FFFFFF);
            canvas.drawRoundRect(rect, radius, radius, fill);
            canvas.drawRoundRect(rect, radius, radius, outline);

            float cx = rect.centerX();
            float cy = rect.centerY();
            float size = Math.min(rect.width(), rect.height()) * 0.28f;
            arrowPath.reset();
            if (pointsLeft) {
                arrowPath.moveTo(cx - size, cy);
                arrowPath.lineTo(cx + size * 0.6f, cy - size);
                arrowPath.lineTo(cx + size * 0.6f, cy + size);
            } else {
                arrowPath.moveTo(cx + size, cy);
                arrowPath.lineTo(cx - size * 0.6f, cy - size);
                arrowPath.lineTo(cx - size * 0.6f, cy + size);
            }
            arrowPath.close();
            canvas.drawPath(arrowPath, arrow);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    held = true;
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    invalidate();
                    kick();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    held = false;
                    invalidate();
                    kick();
                    return true;
                default:
                    return true;
            }
        }
    }
}
