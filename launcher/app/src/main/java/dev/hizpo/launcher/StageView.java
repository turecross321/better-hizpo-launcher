package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;

/**
 * The part of the screen the car is seen through (576x600, beside the rail). It draws only the
 * fade into the right column, and hands one finger's drags to the car.
 */
final class StageView extends View implements Theme.Themed {
    interface Pointer { void onPointer(int action, float x, float y); }

    private final Paint paint = new Paint();
    private final Paint leftPaint = new Paint();
    private static final int EDGE_W = 46;
    private final int offsetX;
    private final Pointer pointer;
    private int pointerId = -1;
    private int bg = Theme.DAY.bg;
    private boolean fade = true;
    private float fadeAlpha = 1f;
    private ValueAnimator fadeAnim;

    StageView(Context c, int offsetX, Pointer pointer) {
        super(c);
        this.offsetX = offsetX;
        this.pointer = pointer;
        setSoundEffectsEnabled(false);
    }

    @Override public void applyTheme(Theme t) {
        if (bg == t.bg && paint.getShader() != null) return;
        bg = t.bg;
        buildShader();
        invalidate();
    }

    /** The fade is not drawn while reversing, when the car shows through the right column too. */
    void setFade(boolean on) {
        if (fade == on) return;
        fade = on;
        float target = on ? 1f : 0f;
        if (fadeAnim != null) fadeAnim.cancel();
        if (!isShown()) {
            fadeAlpha = target;
            invalidate();
            return;
        }
        fadeAnim = ValueAnimator.ofFloat(fadeAlpha, target);
        fadeAnim.setDuration(Ui.DUR_MEDIUM);
        fadeAnim.setInterpolator(on ? Ui.OUT : Ui.IN);
        fadeAnim.addUpdateListener(a -> {
            fadeAlpha = (float) a.getAnimatedValue();
            invalidate();
        });
        fadeAnim.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (fadeAnim != null) fadeAnim.cancel();
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        buildShader();
    }

    private void buildShader() {
        int w = getWidth();
        if (w == 0) return;
        int rgb = bg & 0x00FFFFFF;
        paint.setShader(new LinearGradient(w - EDGE_W, 0, w, 0,
                new int[]{rgb, rgb | 0x38000000, rgb | 0xA8000000, bg, bg},
                new float[]{0f, .32f, .68f, .94f, 1f}, Shader.TileMode.CLAMP));
        leftPaint.setShader(new LinearGradient(0, 0, EDGE_W, 0,
                new int[]{bg, bg, rgb | 0xA8000000, rgb | 0x38000000, rgb},
                new float[]{0f, .06f, .32f, .68f, 1f}, Shader.TileMode.CLAMP));
    }

    @Override protected void onDraw(Canvas c) {
        if (fadeAlpha <= 0.005f) return;
        int a = Math.round(255f * fadeAlpha);
        leftPaint.setAlpha(a);
        paint.setAlpha(a);
        int h = getHeight();
        c.drawRect(0, 0, EDGE_W, h, leftPaint);
        c.drawRect(getWidth() - EDGE_W, 0, getWidth(), h, paint);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (pointerId != -1) return true;
                pointerId = e.getPointerId(0);
                pointer.onPointer(MotionEvent.ACTION_DOWN, e.getX() + offsetX, e.getY());
                return true;
            case MotionEvent.ACTION_MOVE: {
                int i = e.findPointerIndex(pointerId);
                if (i >= 0) pointer.onPointer(MotionEvent.ACTION_MOVE, e.getX(i) + offsetX, e.getY(i));
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                int i = Math.max(0, e.findPointerIndex(pointerId));
                if (pointerId != -1) {
                    pointer.onPointer(e.getActionMasked(), e.getX(i) + offsetX, e.getY(i));
                    pointerId = -1;
                }
                return true;
            }
        }
        return true;
    }
}
