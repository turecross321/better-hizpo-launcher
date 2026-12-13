package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextPaint;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** The compass strip at the top of the stage: N, NE, E ... slide past a blue dot as the car turns. */
final class CompassView extends View implements Theme.Themed {
    private static final String[] NAMES = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

    private final TextPaint name = Ui.text(Ui.MEDIUM, 11);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int ink2, ink3, accent;
    private float heading = Float.NaN, drawn = Float.NaN, from, delta;
    private int target = HomeState.NONE;
    private boolean odd;
    private ValueAnimator turn;

    CompassView(Context c) {
        super(c);
        name.setTextAlign(Paint.Align.CENTER);
        setAlpha(0f);
        setVisibility(GONE);
    }

    @Override public void applyTheme(Theme t) {
        ink2 = t.ink2;
        ink3 = t.ink3;
        accent = t.accent;
        invalidate();
    }

    /** HomeState.NONE hides it. */
    void setHeading(int h) {
        if (h == target) return;
        target = h;
        if (turn != null) turn.cancel();
        if (h == HomeState.NONE) {
            animate().alpha(0f).setDuration(600).withEndAction(() -> setVisibility(GONE)).start();
            return;
        }
        if (Float.isNaN(heading) || getVisibility() != VISIBLE) {
            heading = h;
            drawn = h;
            setVisibility(VISIBLE);
            animate().cancel();
            animate().alpha(.75f).setDuration(600).withEndAction(null).start();
            invalidate();
            return;
        }
        // Glides to the new heading by the shorter way, over the second until the next fix
        float d = h - heading;
        while (d > 180) d -= 360;
        while (d < -180) d += 360;
        from = heading;
        delta = d;
        turn = ValueAnimator.ofFloat(0f, 1f).setDuration(900);
        turn.setInterpolator(new LinearInterpolator());
        turn.addUpdateListener(a -> {
            heading = (from + delta * (float) a.getAnimatedValue() + 720f) % 360f;
            odd = !odd; // 30 frames a second are plenty for something this slow
            if (odd && angle(heading, drawn) >= 1f) {
                drawn = heading;
                invalidate();
            }
        });
        turn.start();
    }

    private static float angle(float a, float b) {
        float d = Math.abs(a - b) % 360f;
        return d > 180 ? 360 - d : d;
    }

    @Override protected void onDetachedFromWindow() {
        if (turn != null) turn.cancel();
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas c) {
        if (Float.isNaN(drawn)) return;
        float cx = getWidth() / 2f;
        for (int i = 0; i < 24; i++) {
            float d = i * 15f - drawn;
            if (d > 180) d -= 360;
            if (d < -180) d += 360;
            float a = Math.max(0f, 1f - Math.abs(d) / 62f);
            if (a <= 0f) continue;
            float x = cx + d * 3.5f;
            if (i % 3 == 0) {
                name.setColor(ink2);
                name.setAlpha(Math.round(255 * a));
                c.drawText(NAMES[i / 3], x, 27f, name);
            } else {
                paint.setColor(ink3);
                paint.setAlpha(Math.round(255 * a));
                c.drawRect(x - .5f, 22f, x + .5f, 27f, paint);
            }
        }
        paint.setColor(accent);
        c.drawCircle(cx, 36.5f, 1.5f, paint);
    }
}
