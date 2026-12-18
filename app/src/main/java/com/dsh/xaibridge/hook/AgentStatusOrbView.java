package com.dsh.xaibridge.hook;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Dynamic, state-reactive status indicator for the AI operation overlay.
 * Renders a smooth flowing luminous ring during idle/thinking and reacts with
 * color-coded speed bursts and ripples whenever the agent performs an action.
 */
final class AgentStatusOrbView extends View {

    static final String ACTION_IDLE = "idle";
    static final String ACTION_TOUCH = "touch";
    static final String ACTION_INPUT = "input";
    static final String ACTION_LAUNCH = "launch";
    static final String ACTION_OBSERVE = "observe";
    static final String ACTION_ACT = "act";

    private static final long PULSE_DURATION_MS = 720L;
    private static final long TINT_HOLD_MS = 1050L;

    private static final int[] BASE_RING_COLORS = new int[]{
            0x0038BDF8,
            0xB038BDF8,
            0xFF4F7CFF,
            0xFF9B5CFF,
            0xFFE879F9,
            0xD038BDF8,
            0x0038BDF8
    };
    private static final float[] BASE_RING_POSITIONS = new float[]{
            0.00f, 0.16f, 0.40f, 0.64f, 0.80f, 0.93f, 1.00f
    };

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix sweepMatrix = new Matrix();

    private SweepGradient sweepShader;
    private float cachedCx = -1f;
    private float cachedCy = -1f;

    private ValueAnimator animator;
    private boolean active = false;
    private long lastTickMs = 0L;
    private float angleDeg = 0f;
    private float breathPhase = 0f;

    private long actionStartMs = 0L;
    private int actionAccentColor = 0xFF38BDF8;

    AgentStatusOrbView(Context context) {
        super(context);
        float d = context.getResources().getDisplayMetrics().density;

        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(2.4f * d);
        trackPaint.setColor(0x181A1D24);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2.6f * d);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);

        corePaint.setStyle(Paint.Style.FILL);
        corePaint.setColor(0xFF4F7CFF);

        ripplePaint.setStyle(Paint.Style.STROKE);
        ripplePaint.setStrokeWidth(1.6f * d);
        ripplePaint.setColor(0xFF38BDF8);
    }

    void setActive(boolean active) {
        if (this.active == active) return;
        this.active = active;
        if (active && isAttachedToWindow()) {
            startAnim();
        } else {
            stopAnim();
        }
        invalidate();
    }

    void pulseAction(String kind) {
        this.actionAccentColor = colorForAction(kind);
        this.actionStartMs = SystemClock.uptimeMillis();
        if (active && isAttachedToWindow() && (animator == null || !animator.isRunning())) {
            startAnim();
        }
        invalidate();
    }

    private static int colorForAction(String kind) {
        if (ACTION_TOUCH.equals(kind)) return 0xFF0EA5E9;
        if (ACTION_INPUT.equals(kind)) return 0xFF8B5CF6;
        if (ACTION_LAUNCH.equals(kind)) return 0xFFF59E0B;
        if (ACTION_OBSERVE.equals(kind)) return 0xFF10B981;
        if (ACTION_ACT.equals(kind)) return 0xFF3B82F6;
        return 0xFF4F7CFF;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (active) {
            startAnim();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnim();
        super.onDetachedFromWindow();
    }

    private void startAnim() {
        if (animator != null && animator.isRunning()) return;
        lastTickMs = SystemClock.uptimeMillis();
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(1000L);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            long now = SystemClock.uptimeMillis();
            long dtMs = Math.max(0L, Math.min(64L, now - lastTickMs));
            lastTickMs = now;
            float dt = dtMs / 1000f;

            float boost = 1f;
            if (actionStartMs > 0L) {
                long elapsed = now - actionStartMs;
                if (elapsed < PULSE_DURATION_MS) {
                    float t = elapsed / (float) PULSE_DURATION_MS;
                    boost = 1f + 2.2f * (1f - t) * (1f - t);
                }
            }
            angleDeg = (angleDeg + 175f * boost * dt) % 360f;
            breathPhase = (breathPhase + 2.6f * dt) % ((float) (Math.PI * 2.0));
            invalidate();
        });
        animator.start();
    }

    private void stopAnim() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float minDim = Math.min(w, h);
        float ringRadius = minDim * 0.38f;

        if (sweepShader == null || cx != cachedCx || cy != cachedCy) {
            sweepShader = new SweepGradient(cx, cy, BASE_RING_COLORS, BASE_RING_POSITIONS);
            ringPaint.setShader(sweepShader);
            cachedCx = cx;
            cachedCy = cy;
        }

        // Subtle base track
        canvas.drawCircle(cx, cy, ringRadius, trackPaint);

        // Rotating flowing gradient ring
        sweepMatrix.setRotate(angleDeg, cx, cy);
        sweepShader.setLocalMatrix(sweepMatrix);
        canvas.drawCircle(cx, cy, ringRadius, ringPaint);

        long now = SystemClock.uptimeMillis();
        long actionElapsed = actionStartMs > 0L ? (now - actionStartMs) : Long.MAX_VALUE;

        // Breathing inner core tinted by recent action
        float breath = 0.5f + 0.5f * (float) Math.sin(breathPhase);
        float coreScale = 1f;
        int coreColor = 0xFF4F7CFF;
        if (actionElapsed < TINT_HOLD_MS) {
            float blend = 1f - (actionElapsed / (float) TINT_HOLD_MS);
            coreColor = blendColor(0xFF4F7CFF, actionAccentColor, blend);
            coreScale = 1f + 0.25f * blend;
        }
        corePaint.setColor(coreColor);
        corePaint.setAlpha((int) (175 + 65 * breath));
        float coreRadius = minDim * (0.135f + 0.025f * breath) * coreScale;
        canvas.drawCircle(cx, cy, coreRadius, corePaint);

        // Expanding ripple on live action
        if (actionElapsed < PULSE_DURATION_MS) {
            float t = actionElapsed / (float) PULSE_DURATION_MS;
            float easeOut = 1f - (1f - t) * (1f - t) * (1f - t);
            float rippleRadius = minDim * (0.16f + 0.31f * easeOut);
            ripplePaint.setColor(actionAccentColor);
            ripplePaint.setAlpha((int) (210 * (1f - t)));
            canvas.drawCircle(cx, cy, rippleRadius, ripplePaint);
        }
    }

    private static int blendColor(int from, int to, float ratio) {
        float r = Math.max(0f, Math.min(1f, ratio));
        float inv = 1f - r;
        int a = (int) (Color.alpha(from) * inv + Color.alpha(to) * r);
        int red = (int) (Color.red(from) * inv + Color.red(to) * r);
        int green = (int) (Color.green(from) * inv + Color.green(to) * r);
        int blue = (int) (Color.blue(from) * inv + Color.blue(to) * r);
        return Color.argb(a, red, green, blue);
    }
}
