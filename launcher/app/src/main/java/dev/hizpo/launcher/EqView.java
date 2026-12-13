package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * Three level bars, 15x14 px. They move in steps of a pixel on a shared 90 ms beat, which looks as
 * smooth as 60 fps at this size and costs 11 small redraws a second. It only runs while told to.
 */
class EqView extends View {
    private static final int[] N = {10, 7, 8}, OFFSET = {0, 3, 2};
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private int tick;
    private boolean running, attached;
    private int color = 0xFF007AFF;
    private final Runnable beat = new Runnable() {
        @Override public void run() {
            if (!running || !attached) return;
            tick++;
            invalidate();
            postDelayed(this, 90);
        }
    };

    EqView(Context c) {
        super(c);
    }

    void setColor(int c) {
        color = c;
        invalidate();
    }

    void setRunning(boolean on) {
        if (running == on) return;
        running = on;
        removeCallbacks(beat);
        if (on && attached) postDelayed(beat, 90);
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        if (running) postDelayed(beat, 90);
    }

    @Override protected void onDetachedFromWindow() {
        attached = false;
        removeCallbacks(beat);
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas c) {
        paint.setColor(color);
        float h = getHeight();
        for (int i = 0; i < 3; i++) {
            float bar;
            if (running) {
                int n = N[i], k = (tick + OFFSET[i]) % (2 * n);
                if (k >= n) k = 2 * n - 1 - k;
                bar = 3.5f + 10.5f * k / n;
            } else {
                bar = 3.5f;
            }
            r.set(i * 6f, h - bar, i * 6f + 3f, h);
            c.drawRoundRect(r, 1.5f, 1.5f, paint);
        }
    }
}
