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

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;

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
    private static final String TUNING_FILE = "steering.txt";

    // Sideways component at full lock, in g. Drifts in NFS Shift need a sharp roll.
    private float fullLock = 0.75f;
    // Seconds to go from straight to full lock, and to centre again.
    private float rampIn = 0.08f;
    private float rampOut = 0.12f;
    // Joystick: how far the thumb has to slide for full lock, in dp.
    private float joystickRangeDp = 110.0f;
    // Joystick response curve, 0 = linear, 1 = fully cubic (gentle near the middle).
    private float joystickCurve = 0.5f;

    private final ViewGroup parent;
    // The game's surface, which gets the touches the stick zone decides are not steering.
    private final View gameView;
    // Width of the black side bar next to the game image, in px.
    private int barWidth;
    // Pointer id used for touches forwarded to the game, kept clear of real finger ids.
    private static final int FORWARD_POINTER_ID = 9;
    // How long a finger may rest before it counts as a tap or hold for the game.
    private static final long DECIDE_MS = 180;
    private final Button left;
    private final Button right;

    private boolean active;
    private boolean swapped;
    private boolean joystick;
    private float joyValue;
    // Thumb offset before the response curve, only used to draw the knob.
    private float joyRaw;
    private float steer;
    private long lastFrameNanos;

    private final Runnable animator = new Runnable() {
        @Override
        public void run() {
            long now = System.nanoTime();
            float dt = Math.min((now - lastFrameNanos) / 1e9f, 0.05f);
            lastFrameNanos = now;

            float target = target();
            if (joystick && left.held) {
                // Analog input already is the steering angle, no easing while held.
                steer = target;
                sendTilt();
                return;
            }
            float rate = (Math.abs(target) > Math.abs(steer) ? 1.0f / rampIn : 1.0f / rampOut) * dt;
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

    public SteeringView(ViewGroup parent, View gameView) {
        this.parent = parent;
        this.gameView = gameView;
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
        // The scaled game image is about 1.69:1 on a 19.5:9 phone (measured on an S24 FE),
        // so the buttons are sized to that to stay off its edges.
        float bar = (w - h * 1.69f) / 2.0f;
        if (bar < w * 0.10f) {
            bar = w * 0.10f;
        }
        int bw = Math.round(bar);
        barWidth = bw;
        int top = Math.round(h * 0.38f);
        int bh = Math.round(h * 0.58f);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) left.getLayoutParams();
        if (joystick) {
            // A floating stick: a wide lower-left zone where the thumb rests naturally.
            // Nothing is drawn over the game until the thumb is down.
            lp.width = Math.round(Math.max(bar, w * 0.30f));
            lp.topMargin = Math.round(h * 0.45f);
            lp.height = h - lp.topMargin;
        } else {
            lp.width = bw;
            lp.height = bh;
            lp.topMargin = top;
        }
        lp.leftMargin = 0;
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
        joyValue = 0.0f;
        left.setVisibility(enable ? View.VISIBLE : View.GONE);
        right.setVisibility((enable && !joystick) ? View.VISIBLE : View.GONE);
        left.removeCallbacks(animator);
        if (enable) {
            loadTuning();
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

    /**
     * Read optional overrides from steering.txt in the emulator folder, one
     * key=value per line: full_lock (g, 0.1 to 0.98), ramp_in and ramp_out
     * (seconds, 0 to 1), joystick_range (dp of thumb travel for full lock,
     * 5 to 300), joystick_curve (0 linear to 1 cubic). Missing or bad values
     * keep the defaults.
     */
    private void loadTuning() {
        File file = new File(Emulator.getEmulatorDir(), TUNING_FILE);
        if (!file.isFile()) {
            return;
        }
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                float value;
                try {
                    value = Float.parseFloat(line.substring(eq + 1).trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                if (Float.isNaN(value)) {
                    continue;
                }
                switch (key) {
                    case "full_lock":
                        fullLock = Math.max(0.1f, Math.min(value, 0.98f));
                        break;
                    case "ramp_in":
                        rampIn = Math.max(0.001f, Math.min(value, 1.0f));
                        break;
                    case "ramp_out":
                        rampOut = Math.max(0.001f, Math.min(value, 1.0f));
                        break;
                    case "joystick_range":
                        joystickRangeDp = Math.max(5.0f, Math.min(value, 300.0f));
                        break;
                    case "joystick_curve":
                        joystickCurve = Math.max(0.0f, Math.min(value, 1.0f));
                        break;
                    default:
                        break;
                }
            }
        } catch (IOException e) {
            // Keep whatever was read so far.
        }
    }

    /**
     * Use the left bar as an analog joystick (slide sideways to steer) instead of
     * two buttons. The right bar is then left empty.
     */
    public void setJoystick(boolean enable) {
        joystick = enable;
        left.release();
        right.release();
        joyValue = 0.0f;
        joyRaw = 0.0f;
        right.setVisibility((active && !joystick) ? View.VISIBLE : View.GONE);
        place();
        left.invalidate();
        kick();
    }

    public boolean isJoystick() {
        return joystick;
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
        if (joystick) {
            return left.held ? joyValue : 0.0f;
        }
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
        float side = (swapped ? steer : -steer) * fullLock;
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
        private final Paint knob = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean held;
        private int pointerId = -1;
        private float originX;
        private float originY;

        Button(Context context, boolean pointsLeft) {
            super(context);
            this.pointsLeft = pointsLeft;
            float density = context.getResources().getDisplayMetrics().density;
            fill.setStyle(Paint.Style.FILL);
            outline.setStyle(Paint.Style.STROKE);
            outline.setStrokeWidth(2.0f * density);
            arrow.setStyle(Paint.Style.FILL);
            knob.setStyle(Paint.Style.FILL);
            setVisibility(GONE);
        }

        void release() {
            held = false;
            pointerId = -1;
            invalidate();
        }

        private boolean isStick() {
            return joystick && pointsLeft;
        }

        private void drawStick(Canvas canvas) {
            float density = getResources().getDisplayMetrics().density;
            float knobRadius = 24.0f * density;
            float travel = joystickRangeDp * density;
            float cx;
            float cy;
            if (held) {
                cx = originX;
                cy = originY;
            } else {
                // Small hint on the black bar only, so nothing covers the game's own buttons.
                if (barWidth < knobRadius * 3.0f) {
                    return;
                }
                knobRadius = barWidth * 0.14f;
                travel = barWidth * 0.5f - knobRadius * 1.6f;
                cx = barWidth * 0.5f;
                cy = getHeight() * 0.55f;
            }

            // Horizontal track the knob slides along.
            rect.set(cx - travel - knobRadius, cy - knobRadius * 1.15f, cx + travel + knobRadius, cy + knobRadius * 1.15f);
            float radius = rect.height() / 2.0f;
            fill.setColor(held ? 0x33FFFFFF : 0x14FFFFFF);
            outline.setColor(held ? 0x99FFFFFF : 0x40FFFFFF);
            canvas.drawRoundRect(rect, radius, radius, fill);
            canvas.drawRoundRect(rect, radius, radius, outline);

            // Arrows at both ends hint at sliding sideways.
            float size = knobRadius * 0.45f;
            arrow.setColor(held ? 0x99FFFFFF : 0x55FFFFFF);
            arrowPath.reset();
            arrowPath.moveTo(rect.left + size * 0.8f, cy);
            arrowPath.lineTo(rect.left + size * 2.0f, cy - size);
            arrowPath.lineTo(rect.left + size * 2.0f, cy + size);
            arrowPath.close();
            arrowPath.moveTo(rect.right - size * 0.8f, cy);
            arrowPath.lineTo(rect.right - size * 2.0f, cy - size);
            arrowPath.lineTo(rect.right - size * 2.0f, cy + size);
            arrowPath.close();
            canvas.drawPath(arrowPath, arrow);

            // The knob sits under the thumb, so the track shows how hard you are turning.
            float kx = cx - (held ? joyRaw : 0.0f) * travel;
            knob.setColor(held ? 0xE6FFFFFF : 0x66FFFFFF);
            canvas.drawCircle(kx, cy, knobRadius, knob);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float pad = getWidth() * 0.12f;
            rect.set(pad, pad, getWidth() - pad, getHeight() - pad);
            if (isStick()) {
                drawStick(canvas);
                return;
            }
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

        // What the finger in the stick zone turned out to be.
        private static final int GESTURE_NONE = 0;
        private static final int GESTURE_PENDING = 1;
        private static final int GESTURE_STEER = 2;
        private static final int GESTURE_GAME = 3;
        private int gesture = GESTURE_NONE;
        private final int[] myLocation = new int[2];
        private final int[] gameLocation = new int[2];

        private final Runnable decideHold = () -> {
            if (gesture == GESTURE_PENDING) {
                // Resting finger: a press or hold meant for the game under it.
                gesture = GESTURE_GAME;
                forward(originX, originY, 0);
            }
        };

        /** Hand a touch in this view's coordinates to the game surface (0 down, 1 move, 2 up). */
        private void forward(float x, float y, int action) {
            getLocationOnScreen(myLocation);
            gameView.getLocationOnScreen(gameLocation);
            int gx = Math.round(x + myLocation[0] - gameLocation[0]);
            int gy = Math.round(y + myLocation[1] - gameLocation[1]);
            Emulator.touchScreen(gx, gy, (action == 2) ? 0 : 0x7FFFFFFF, action, FORWARD_POINTER_ID);
        }

        private void steerTo(float x) {
            float rangePx = joystickRangeDp * getResources().getDisplayMetrics().density;
            // Sliding left gives a positive value, which steers left.
            float value = (originX - x) / rangePx;
            joyRaw = Math.max(-1.0f, Math.min(value, 1.0f));
            // Blend in a cubic so small slides steer gently and the far end stays sharp.
            joyValue = (1.0f - joystickCurve) * joyRaw + joystickCurve * joyRaw * joyRaw * joyRaw;
        }

        /*
         * The stick zone overlaps the game picture, where the game has its own buttons
         * (dialog crosses, the first menu icons, a slider). So a finger only steers once
         * it slides sideways. A tap, a resting hold or a mostly vertical drag is passed
         * through to the game at the same spot instead.
         */
        private boolean onStickTouch(MotionEvent event) {
            float slop = 12.0f * getResources().getDisplayMetrics().density;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pointerId = event.getPointerId(0);
                    originX = event.getX(0);
                    originY = event.getY(0);
                    joyValue = 0.0f;
                    joyRaw = 0.0f;
                    gesture = GESTURE_PENDING;
                    postDelayed(decideHold, DECIDE_MS);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int index = event.findPointerIndex(pointerId);
                    if (index < 0) {
                        return true;
                    }
                    float x = event.getX(index);
                    float y = event.getY(index);
                    if (gesture == GESTURE_PENDING) {
                        float dx = Math.abs(x - originX);
                        float dy = Math.abs(y - originY);
                        if (dx > slop && dx > dy) {
                            removeCallbacks(decideHold);
                            gesture = GESTURE_STEER;
                            held = true;
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        } else if (dy > slop) {
                            removeCallbacks(decideHold);
                            gesture = GESTURE_GAME;
                            forward(originX, originY, 0);
                        } else {
                            return true;
                        }
                    }
                    if (gesture == GESTURE_GAME) {
                        forward(x, y, 1);
                        return true;
                    }
                    steerTo(x);
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    removeCallbacks(decideHold);
                    int index = Math.max(0, event.findPointerIndex(pointerId));
                    float x = event.getX(index);
                    float y = event.getY(index);
                    if (gesture == GESTURE_PENDING && event.getActionMasked() == MotionEvent.ACTION_UP) {
                        // Quick tap.
                        forward(originX, originY, 0);
                        forward(x, y, 2);
                    } else if (gesture == GESTURE_GAME) {
                        forward(x, y, 2);
                    }
                    gesture = GESTURE_NONE;
                    held = false;
                    pointerId = -1;
                    joyRaw = 0.0f;
                    break;
                }
                default:
                    return true;
            }
            invalidate();
            kick();
            return true;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (isStick()) {
                return onStickTouch(event);
            }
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
