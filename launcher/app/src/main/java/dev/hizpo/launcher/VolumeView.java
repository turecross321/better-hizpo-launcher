package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;

/**
 * The volume dial that appears in the top left corner while the volume changes: a 270 degree ring, a
 * knob, the level and a small speaker. It can be turned with a finger. Drawn in a 152 px window
 * (the dial is 128, with room for its shadow).
 */
final class VolumeView extends View {
    interface Listener {
        void set(int value);
        void hold(boolean down);
        void toggleMute();
    }

    static final int MEDIA = 14, GUIDE = 15, CALL = 16;
    private static final float CX = 76, CY = 76, RADIUS = 48, START = 135, SWEEP = 270;

    private final Listener listener;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint value = Ui.text(Ui.BOLD, 30);
    private final RectF oval = new RectF(CX - RADIUS, CY - RADIUS, CX + RADIUS, CY + RADIUS);
    private final Drawable[] speaker = new Drawable[3];
    private final Drawable phone, guide;
    private final CardDrawable disc = new CardDrawable(64);
    private Theme theme = Theme.DAY;
    private int kind = MEDIA, current, max = 40;
    private String currentText = "0";
    private boolean dragging, shown, drawn, centerTap;
    private float ring = -1f; // the level as drawn, 0..1: it glides to the real one
    private long ringAt;
    private boolean gliding;
    private long kickAt = -1; // when the dial last hit an end stop, and which way it pushed
    private int kickDir;

    /** How long the dial takes to leave (VolumeOverlay removes its window after this). */
    static final int EXIT_MS = 220;

    VolumeView(Context c, Listener l) {
        super(c);
        listener = l;
        value.setTextAlign(Paint.Align.CENTER);
        paint.setStrokeCap(Paint.Cap.ROUND);
        speaker[0] = c.getDrawable(R.drawable.ic_vol_0).mutate();
        speaker[1] = c.getDrawable(R.drawable.ic_vol_1).mutate();
        speaker[2] = c.getDrawable(R.drawable.ic_vol_2).mutate();
        phone = c.getDrawable(R.drawable.ic_phone).mutate();
        guide = c.getDrawable(R.drawable.ic_guide).mutate();
        disc.setBounds(12, 12, 140, 140);
        setAlpha(0f);
        setScaleX(.86f);
        setScaleY(.86f);
        applyTheme(Theme.DAY);
    }

    private void applyTheme(Theme t) {
        theme = t;
        disc.theme(t);
        value.setColor(t.ink);
        int tint = Theme.alpha(t.ink, .7f);
        for (Drawable d : speaker) d.setTint(tint);
        phone.setTint(tint);
        guide.setTint(tint);
        invalidate();
    }

    void show(int level, int limit, int type, boolean night) {
        if (night != theme.night) applyTheme(Theme.of(night));
        max = Math.max(1, limit);
        kind = type;
        if (!dragging && level != current) {
            current = level;
            currentText = String.valueOf(level);
            invalidate();
        } else if (!dragging) {
            // The same level again at an end: the buttons are still being pushed against the stop
            if (level <= 0 || level >= max) bump(level <= 0 ? -1 : 1, drawn && shown ? 0 : 160);
            invalidate();
        }
        appear();
    }

    /** The knob is pushed past the end and springs back; a little squeeze goes with it. */
    private void bump(int dir, int delay) {
        long now = android.os.SystemClock.uptimeMillis();
        if (kickAt >= 0 && now - kickAt < 260 && delay == 0) return; // one spring at a time
        kickAt = now + delay;
        kickDir = dir;
        postInvalidateOnAnimation();
    }

    /** True from the moment it starts to leave until it is shown again. */
    boolean leaving() {
        return !shown;
    }

    /**
     * Comes in: from nothing, a hair smaller, or from wherever a leaving dial has got to, so that
     * a change in the middle of the exit turns it round instead of restarting it.
     */
    void appear() {
        if (shown) return;
        shown = true;
        animate().cancel();
        if (getAlpha() < .02f) {
            ring = -1f; // it comes in at its level, not sweeping to it
            setScaleX(.86f);
            setScaleY(.86f);
        }
        if (drawn) comeIn();
        else Ui.afterFirstFrame(this, () -> { // a window's first frame is long: start after it, or it pops in
            if (shown) comeIn();
        });
    }

    private void comeIn() {
        animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240).setInterpolator(Ui.POP).withLayer().withEndAction(null).start();
    }

    @Override protected void onDetachedFromWindow() {
        drawn = false; // the next window has a first frame of its own
        super.onDetachedFromWindow();
    }

    /** Fades and shrinks away (EXIT_MS), slowly at first. */
    void hide() {
        if (!shown) return;
        shown = false;
        animate().cancel();
        animate().alpha(0f).scaleX(.88f).scaleY(.88f).setDuration(EXIT_MS).setInterpolator(Ui.IN).withLayer()
                .withEndAction(null).start();
    }

    @Override protected void onDraw(Canvas c) {
        drawn = true;
        disc.draw(c);
        float goal = Ui.clamp(current / (float) max, 0f, 1f);
        long now = android.os.SystemClock.uptimeMillis();
        if (ring < 0f) ring = goal;
        else {
            float dt = gliding ? Math.min(now - ringAt, 40) : 16;
            ring += (goal - ring) * (1f - (float) Math.exp(-dt / (dragging ? 45f : 85f)));
        }
        ringAt = now;
        gliding = Math.abs(goal - ring) > .0008f;
        if (!gliding) ring = goal;
        else postInvalidateOnAnimation();
        float kick = 0f, squeeze = 0f;
        if (kickAt >= 0) {
            float e = now - kickAt;
            if (e > 520) kickAt = -1;
            else if (e >= 0) { // out and back with one small overshoot
                float k = (float) (Math.exp(-e / 105f) * Math.sin(e / 42f));
                kick = kickDir * .05f * k;
                squeeze = Math.abs(k);
                postInvalidateOnAnimation();
            } else postInvalidateOnAnimation();
        }
        c.save();
        c.scale(1f - .035f * squeeze, 1f - .035f * squeeze, CX, CY);
        float t = ring + kick;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(8);
        paint.setColor(theme.fill);
        c.drawArc(oval, START, SWEEP, false, paint);
        if (t > 0f) {
            paint.setColor(theme.accent);
            c.drawArc(oval, START, SWEEP * t, false, paint);
        }
        double rad = Math.toRadians(START + t * SWEEP);
        float kx = CX + RADIUS * (float) Math.cos(rad), ky = CY + RADIUS * (float) Math.sin(rad);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(theme.surface);
        c.drawCircle(kx, ky, 5, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3);
        paint.setColor(theme.accent);
        c.drawCircle(kx, ky, 5, paint);
        c.drawText(currentText, CX, 12 + 66, value);
        Drawable icon = kind == CALL ? phone : kind == GUIDE ? guide
                : speaker[current == 0 ? 0 : current > max / 2 ? 2 : 1];
        int ix = (int) CX - 9, iy = 12 + 73;
        icon.setBounds(ix, iy, ix + 18, iy + 18);
        icon.draw(c);
        c.restore();
    }

    private void slide(MotionEvent e) {
        float dx = e.getX() - CX, dy = e.getY() - CY;
        if (Math.hypot(dx, dy) < 10) return;
        double deg = Math.toDegrees(Math.atan2(dy, dx)); // 0 = right, 90 = down
        if (deg < 0) deg += 360;
        // The ring covers 135..360 and 0..45 degrees; the gap at the bottom counts as the nearer end
        double rel;
        if (deg >= START) rel = deg - START;
        else if (deg <= 45) rel = deg + (360 - START);
        else rel = deg < 90 ? SWEEP : 0;
        int v = (int) Math.round(Math.max(0, Math.min(1, rel / SWEEP)) * max);
        if (v == current) {
            if (v <= 0 || v >= max) bump(v <= 0 ? -1 : 1, 0); // still turning against the stop
            return;
        }
        current = v;
        currentText = String.valueOf(v);
        invalidate();
        listener.set(v);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float dist = (float) Math.hypot(e.getX() - CX, e.getY() - CY);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (dist < 28f) {
                    centerTap = true;
                    dragging = false;
                    listener.hold(true);
                } else {
                    centerTap = false;
                    dragging = true;
                    listener.hold(true);
                    slide(e);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (centerTap) {
                    if (dist >= 32f) centerTap = false;
                } else if (dragging) {
                    slide(e);
                }
                return true;
            case MotionEvent.ACTION_UP: {
                boolean tap = centerTap && dist < 32f;
                centerTap = false;
                dragging = false;
                listener.hold(false);
                if (tap) listener.toggleMute();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                centerTap = false;
                dragging = false;
                listener.hold(false);
                return true;
        }
        return true;
    }
}
