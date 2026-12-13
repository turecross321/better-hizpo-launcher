package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/** A track with a round white thumb. The finger is followed; the parent is kept from scrolling. */
class SliderView extends View implements Theme.Themed {
    interface Listener {
        void onStart();
        /** fromUser is false for changes made with setValue. */
        void onChange(float value);
        void onStop(float value);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final float trackH, thumbR;
    private float min = 0, max = 1, value, step;
    private int accent, track;
    private Listener listener;
    private boolean dragging, enabledTrack = true;
    private boolean darkThumbShadow = true;

    SliderView(Context c, float trackH, float thumbR) {
        super(c);
        this.trackH = trackH;
        this.thumbR = thumbR;
        setSoundEffectsEnabled(false);
    }

    SliderView range(float min, float max, float step) {
        this.min = min;
        this.max = max;
        this.step = step;
        return this;
    }

    SliderView listener(Listener l) {
        listener = l;
        return this;
    }

    SliderView colors(int accent, int track) {
        this.accent = accent;
        this.track = track;
        invalidate();
        return this;
    }

    @Override public void applyTheme(Theme t) {
        colors(t.accent, t.fill);
    }

    /** Whether it follows touches and shows its thumb (a seek bar has none with nothing playing). */
    void setLive(boolean live) {
        if (enabledTrack == live) return;
        enabledTrack = live;
        setAlpha(live ? 1f : .4f);
        invalidate();
    }

    boolean dragging() {
        return dragging;
    }

    float value() {
        return value;
    }

    void setMax(float m) {
        if (max == m) return;
        max = m;
        invalidate();
    }

    void setValue(float v) {
        v = Ui.clamp(v, min, max);
        if (v == value) return;
        value = v;
        invalidate();
    }

    private float fraction() {
        return max > min ? (value - min) / (max - min) : 0f;
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), cy = getHeight() / 2f;
        float thumbX = thumbR + fraction() * (w - 2 * thumbR);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(track);
        r.set(0, cy - trackH / 2, w, cy + trackH / 2);
        c.drawRoundRect(r, trackH / 2, trackH / 2, paint);
        paint.setColor(accent);
        r.set(0, cy - trackH / 2, thumbX, cy + trackH / 2);
        if (enabledTrack && thumbX > 0) c.drawRoundRect(r, trackH / 2, trackH / 2, paint);
        if (!enabledTrack) return;
        // The thumb's shadow: a ring and a soft offset disc
        paint.setColor(0x10000000);
        c.drawCircle(thumbX, cy + 1.5f, thumbR + 2f, paint);
        paint.setColor(0x18000000);
        c.drawCircle(thumbX, cy + 1f, thumbR + 1f, paint);
        paint.setColor(0xFFFFFFFF);
        c.drawCircle(thumbX, cy, thumbR, paint);
    }

    private void follow(MotionEvent e) {
        float w = getWidth();
        float f = Ui.clamp((e.getX() - thumbR) / Math.max(1f, w - 2 * thumbR), 0f, 1f);
        float v = min + f * (max - min);
        if (step > 0) v = Math.round(v / step) * step;
        if (v != value) {
            value = v;
            invalidate();
            if (listener != null) listener.onChange(v);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!enabledTrack) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = true;
                getParent().requestDisallowInterceptTouchEvent(true);
                if (listener != null) listener.onStart();
                follow(e);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragging) follow(e);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging) {
                    dragging = false;
                    if (e.getActionMasked() == MotionEvent.ACTION_UP) follow(e);
                    if (listener != null) listener.onStop(value);
                }
                return true;
        }
        return true;
    }
}
