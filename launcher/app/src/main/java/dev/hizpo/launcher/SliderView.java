package dev.hizpo.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/**
 * A track with a round white thumb. Dragging follows the finger immediately; tapping away from
 * the thumb smoothly animates to the tapped position.
 */
class SliderView extends View implements Theme.Themed {
    interface Listener {
        void onStart();
        /** Fired when the slider's value changes (from user drag or smooth tap glide). */
        void onChange(float value);
        void onStop(float value);
    }

    private static final long TAP_ANIM_MS = 200L;
    static final float HORIZONTAL_BIAS = 1.15f;

    enum MoveResult { PENDING, LOCK_HORIZONTAL, YIELD_VERTICAL, DRAGGING }

    /** Pure-Java touch disambiguation state machine for {@link SliderView}. */
    static final class TouchGate {
        boolean active;
        boolean dragging;
        float downX;
        float downY;

        void onDown(float x, float y) {
            active = true;
            dragging = false;
            downX = x;
            downY = y;
        }

        MoveResult onMove(float x, float y, int touchSlop) {
            if (!active) return MoveResult.YIELD_VERTICAL;
            if (dragging) return MoveResult.DRAGGING;
            float adx = Math.abs(x - downX);
            float ady = Math.abs(y - downY);
            if (adx > touchSlop && adx > ady * HORIZONTAL_BIAS) {
                dragging = true;
                return MoveResult.LOCK_HORIZONTAL;
            }
            if (ady > touchSlop) {
                active = false;
                dragging = false;
                return MoveResult.YIELD_VERTICAL;
            }
            return MoveResult.PENDING;
        }

        boolean shouldTapOnUp(float x, float y, int touchSlop) {
            return active && !dragging
                    && Math.abs(x - downX) <= touchSlop
                    && Math.abs(y - downY) <= touchSlop;
        }

        void reset() {
            active = false;
            dragging = false;
        }
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final float trackH, thumbR;
    private final int touchSlop;
    private final TouchGate touchGate = new TouchGate();
    private float min = 0, max = 1, value, displayValue, step;
    private float lastNotified = Float.NaN;
    private int accent, track;
    private Listener listener;
    private boolean movedPastSlop, enabledTrack = true;
    private float thumbScale = 1f;
    private float tapTarget;
    private boolean pendingStop;
    private String mediaPath;
    private long suppressExternalUntilMs;
    private ValueAnimator tapAnim, scaleAnim;

    SliderView(Context c, float trackH, float thumbR) {
        super(c);
        this.trackH = trackH;
        this.thumbR = thumbR;
        this.touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
        setSoundEffectsEnabled(false);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    SliderView range(float min, float max, float step) {
        this.min = min;
        this.max = max;
        this.step = step;
        this.value = Ui.clamp(this.value, min, max);
        this.displayValue = this.value;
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
        float target = live ? 1f : .4f;
        if (isShown()) animate().alpha(target).setDuration(Ui.DUR_FAST).setInterpolator(Ui.OUT).start();
        else setAlpha(target);
        invalidate();
    }

    /** A delayed seek belongs to one track only. Cancel it when playback changes. */
    boolean syncPlayback(String path, long duration, long position) {
        if (duration <= 0 || !java.util.Objects.equals(mediaPath, path)) {
            mediaPath = path;
            pendingStop = false;
            movedPastSlop = false;
            touchGate.reset();
            suppressExternalUntilMs = 0;
            cancelTapAnim();
            if (scaleAnim != null) scaleAnim.cancel();
            thumbScale = 1f;
        }
        if (touchGate.dragging) return false;
        setLive(duration > 0);
        setMax(duration);
        setValue(position);
        return !isSettling();
    }

    boolean dragging() {
        return touchGate.dragging;
    }

    /** True while actively dragged, gliding to a tapped target, or inside the post-tap settle window. */
    boolean isSettling() {
        return touchGate.dragging || (tapAnim != null && tapAnim.isRunning())
                || SystemClock.uptimeMillis() < suppressExternalUntilMs;
    }

    float value() {
        return value;
    }

    void setMax(float m) {
        if (max == m) return;
        max = m;
        value = Ui.clamp(value, min, max);
        displayValue = Ui.clamp(displayValue, min, max);
        tapTarget = Ui.clamp(tapTarget, min, max);
        invalidate();
    }

    void setValue(float v) {
        v = Ui.clamp(v, min, max);
        float tol = Math.max(step, (max - min) * 0.02f);
        long now = SystemClock.uptimeMillis();
        if (tapAnim != null && tapAnim.isRunning()) {
            if (Math.abs(v - tapTarget) <= tol || now < suppressExternalUntilMs) {
                return;
            }
            pendingStop = false;
            cancelTapAnim();
        } else if (now < suppressExternalUntilMs) {
            // Ignore stale external echoes right after a tap-to-animate lands, but accept once confirmed
            if (Math.abs(v - value) <= tol) {
                suppressExternalUntilMs = 0L;
            } else {
                return;
            }
        }
        if (v == value && v == displayValue) return;
        value = v;
        displayValue = v;
        lastNotified = v;
        invalidate();
    }

    private float fractionFor(float v) {
        return max > min ? Ui.clamp((v - min) / (max - min), 0f, 1f) : 0f;
    }

    private float thumbCenterX(float v) {
        float w = getWidth();
        return thumbR + fractionFor(v) * Math.max(1f, w - 2 * thumbR);
    }

    private float valueAt(float x) {
        float w = getWidth();
        float f = Ui.clamp((x - thumbR) / Math.max(1f, w - 2 * thumbR), 0f, 1f);
        return quantize(min + f * (max - min));
    }

    private float quantize(float v) {
        if (step > 0) v = Math.round(v / step) * step;
        return Ui.clamp(v, min, max);
    }

    private void cancelTapAnim() {
        if (tapAnim != null) {
            tapAnim.cancel();
            tapAnim = null;
        }
    }

    private void animateDisplayTo(float target) {
        if (!isAttachedToWindow() || !isShown()) {
            cancelTapAnim();
            displayValue = target;
            notifyIfChanged(quantize(target));
            invalidate();
            return;
        }
        if (tapAnim != null && tapAnim.isRunning() && Math.abs(tapTarget - target) <= 1e-4f) {
            return;
        }
        cancelTapAnim();
        tapTarget = target;
        if (Math.abs(displayValue - target) <= 1e-4f) {
            displayValue = target;
            notifyIfChanged(quantize(target));
            invalidate();
            return;
        }
        ValueAnimator a = ValueAnimator.ofFloat(displayValue, target);
        a.setDuration(TAP_ANIM_MS);
        a.setInterpolator(Ui.OUT);
        a.addUpdateListener(anim -> {
            displayValue = (float) anim.getAnimatedValue();
            notifyIfChanged(quantize(displayValue));
            invalidate();
        });
        a.addListener(new AnimatorListenerAdapter() {
            private boolean canceled;
            @Override public void onAnimationCancel(Animator animation) { canceled = true; }
            @Override public void onAnimationEnd(Animator animation) {
                if (tapAnim == a) tapAnim = null;
                if (!canceled) {
                    displayValue = target;
                    float finalV = quantize(target);
                    value = finalV;
                    notifyIfChanged(finalV);
                    invalidate();
                    if (pendingStop) {
                        pendingStop = false;
                        suppressExternalUntilMs = SystemClock.uptimeMillis() + 350L;
                        if (listener != null) listener.onStop(value);
                    }
                }
            }
        });
        tapAnim = a;
        a.start();
    }

    private void animateThumbScale(float to, long ms) {
        if (scaleAnim != null) {
            scaleAnim.cancel();
            scaleAnim = null;
        }
        if (!isAttachedToWindow() || !isShown()) {
            thumbScale = to;
            invalidate();
            return;
        }
        if (Math.abs(thumbScale - to) < 0.005f) {
            thumbScale = to;
            return;
        }
        ValueAnimator a = ValueAnimator.ofFloat(thumbScale, to);
        a.setDuration(ms);
        a.setInterpolator(Ui.OUT);
        a.addUpdateListener(anim -> {
            thumbScale = (float) anim.getAnimatedValue();
            invalidate();
        });
        a.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (scaleAnim == a) scaleAnim = null;
            }
        });
        scaleAnim = a;
        a.start();
    }

    private void notifyIfChanged(float v) {
        if (Float.isNaN(lastNotified) || Float.compare(v, lastNotified) != 0) {
            lastNotified = v;
            if (listener != null) listener.onChange(v);
        }
    }

    @Override protected void onDetachedFromWindow() {
        boolean fireStop = pendingStop && mediaPath == null;
        touchGate.reset();
        movedPastSlop = false;
        suppressExternalUntilMs = 0;
        pendingStop = false;
        cancelTapAnim();
        if (scaleAnim != null) {
            scaleAnim.cancel();
            scaleAnim = null;
        }
        thumbScale = 1f;
        if (fireStop) {
            displayValue = value;
            notifyIfChanged(value);
            if (listener != null) listener.onStop(value);
        }
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), cy = getHeight() / 2f;
        float thumbX = thumbR + fractionFor(displayValue) * Math.max(0f, w - 2 * thumbR);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(track);
        r.set(0, cy - trackH / 2, w, cy + trackH / 2);
        c.drawRoundRect(r, trackH / 2, trackH / 2, paint);
        paint.setColor(accent);
        r.set(0, cy - trackH / 2, thumbX, cy + trackH / 2);
        if (enabledTrack && thumbX > 0) c.drawRoundRect(r, trackH / 2, trackH / 2, paint);
        if (!enabledTrack) return;
        float tr = thumbR * thumbScale;
        // The thumb's shadow: a ring and a soft offset disc
        paint.setColor(0x10000000);
        c.drawCircle(thumbX, cy + 1.5f, tr + 2f, paint);
        paint.setColor(0x18000000);
        c.drawCircle(thumbX, cy + 1f, tr + 1f, paint);
        paint.setColor(0xFFFFFFFF);
        c.drawCircle(thumbX, cy, tr, paint);
    }

    private void follow(MotionEvent e) {
        float v = valueAt(e.getX());
        boolean changed = Float.compare(v, value) != 0 || Float.compare(v, displayValue) != 0;
        value = v;
        displayValue = v;
        if (changed) {
            invalidate();
            notifyIfChanged(v);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled() || !enabledTrack) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pendingStop = false;
                movedPastSlop = false;
                touchGate.onDown(e.getX(), e.getY());
                return true;

            case MotionEvent.ACTION_MOVE: {
                MoveResult res = touchGate.onMove(e.getX(), e.getY(), touchSlop);
                if (res == MoveResult.LOCK_HORIZONTAL) {
                    movedPastSlop = true;
                    pendingStop = false;
                    cancelTapAnim();
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    if (listener != null) listener.onStart();
                    animateThumbScale(1.12f, 120L);
                    follow(e);
                    return true;
                }
                if (res == MoveResult.DRAGGING) {
                    follow(e);
                    return true;
                }
                if (res == MoveResult.YIELD_VERTICAL) {
                    movedPastSlop = false;
                    return false;
                }
                return true;
            }

            case MotionEvent.ACTION_UP: {
                float x = e.getX(), y = e.getY();
                if (touchGate.dragging) {
                    touchGate.reset();
                    movedPastSlop = false;
                    animateThumbScale(1f, 140L);
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    pendingStop = false;
                    follow(e);
                    suppressExternalUntilMs = SystemClock.uptimeMillis() + 250L;
                    if (listener != null) listener.onStop(value);
                    return true;
                }
                boolean isTap = touchGate.shouldTapOnUp(x, y, touchSlop);
                touchGate.reset();
                movedPastSlop = false;
                if (!isTap) return false;

                if (listener != null) listener.onStart();
                float target = valueAt(x);
                value = target;
                suppressExternalUntilMs = SystemClock.uptimeMillis() + 450L;
                lastNotified = quantize(displayValue);
                animateDisplayTo(target);
                if (tapAnim != null && tapAnim.isRunning()) {
                    // Let the glide finish cleanly before emitting onStop so brightness/seek never flash
                    pendingStop = true;
                } else if (listener != null) {
                    listener.onStop(value);
                }
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                if (touchGate.dragging) animateThumbScale(1f, 140L);
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                touchGate.reset();
                movedPastSlop = false;
                pendingStop = false;
                return true;
        }
        return false;
    }
}
