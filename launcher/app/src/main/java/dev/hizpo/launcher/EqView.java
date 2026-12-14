package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/**
 * Smooth 60 fps three-bar equalizer visualizer. Animates via {@link #postOnAnimation(Runnable)}
 * using monotonic uptime phases while attached, visible, and running, and rests cleanly when paused.
 */
class EqView extends View {
    private static final float[] REST_FRAC = {0.28f, 0.48f, 0.34f};
    private static final float[] MIN_FRAC = {0.24f, 0.24f, 0.24f};
    private static final float[] MAX_FRAC = {0.86f, 1.00f, 0.92f};
    private static final float[] SPEED_RAD_PER_MS = {0.0068f, 0.0089f, 0.0076f};
    private static final float[] PHASE_RAD = {0f, 1.9f, 3.7f};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private boolean running;
    private boolean attached;
    private boolean animScheduled;
    private int color = 0xFF007AFF;

    private final Runnable frame = new Runnable() {
        @Override public void run() {
            animScheduled = false;
            if (!shouldAnimate()) return;
            invalidate();
            scheduleFrame();
        }
    };

    EqView(Context c) {
        super(c);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    void setColor(int c) {
        if (color == c) return;
        color = c;
        invalidate();
    }

    void setRunning(boolean on) {
        if (running == on) {
            if (on && !animScheduled && shouldAnimate()) scheduleFrame();
            return;
        }
        running = on;
        if (shouldAnimate()) {
            scheduleFrame();
        } else {
            cancelFrame();
        }
        invalidate();
    }

    boolean isRunning() {
        return running;
    }

    private boolean shouldAnimate() {
        return running && attached && isShown();
    }

    private void scheduleFrame() {
        if (animScheduled || !shouldAnimate()) return;
        animScheduled = true;
        postOnAnimation(frame);
    }

    private void cancelFrame() {
        animScheduled = false;
        removeCallbacks(frame);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        if (shouldAnimate()) scheduleFrame();
    }

    @Override protected void onDetachedFromWindow() {
        attached = false;
        cancelFrame();
        super.onDetachedFromWindow();
    }

    @Override public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        if (isVisible && shouldAnimate()) {
            scheduleFrame();
            invalidate();
        } else {
            cancelFrame();
        }
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE && shouldAnimate()) {
            scheduleFrame();
            invalidate();
        } else if (visibility != VISIBLE) {
            cancelFrame();
        }
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) return;

        paint.setColor(color);
        float barW = Math.max(2f, w / 5f);
        float gap = (w - 3f * barW) / 2f;
        float rad = barW * 0.5f;
        boolean animateNow = shouldAnimate();
        long nowMs = animateNow ? SystemClock.uptimeMillis() : 0L;

        for (int i = 0; i < 3; i++) {
            float frac;
            if (animateNow) {
                float wave = 0.5f + 0.5f * (float) Math.sin(nowMs * SPEED_RAD_PER_MS[i] + PHASE_RAD[i]);
                frac = MIN_FRAC[i] + (MAX_FRAC[i] - MIN_FRAC[i]) * wave;
            } else {
                frac = REST_FRAC[i];
            }
            float barH = Math.max(barW, h * frac);
            float x = i * (barW + gap);
            r.set(x, h - barH, x + barW, h);
            c.drawRoundRect(r, rad, rad, paint);
        }
        if (animateNow && !animScheduled) {
            scheduleFrame();
        }
    }
}
