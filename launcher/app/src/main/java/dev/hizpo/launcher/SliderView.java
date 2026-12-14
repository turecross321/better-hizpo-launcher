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

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final float trackH, thumbR;
    private final int touchSlop;
    private float min = 0, max = 1, value, displayValue, step;
    private float lastNotified = Float.NaN;
    private int accent, track;
    private Listener listener;
    private boolean dragging, movedPastSlop, enabledTrack = true;
    private float downX;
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
            pendingStop = dragging = false;
            suppressExternalUntilMs = 0;
            cancelTapAnim();
            if (scaleAnim != null) scaleAnim.cancel();
            thumbScale = 1f;
        }
        if (dragging) return false;
        setLive(duration > 0);
        setMax(duration);
        setValue(position);
        return !isSettling();
    }

    boolean dragging() {
        return dragging;
    }

    /** True while actively dragged, gliding to a tapped target, or inside the post-tap settle window. */
    boolean isSettling() {
        return dragging || (tapAnim != null && tapAnim.isRunning())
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
        dragging = false;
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
        if (!enabledTrack) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                dragging = true;
                pendingStop = false;
                downX = e.getX();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                if (listener != null) listener.onStart();
                animateThumbScale(1.12f, 120L);
                float grabRadius = Math.max(thumbR * 1.85f, 26f);
                float curThumbX = thumbCenterX(displayValue);
                if (Math.abs(downX - curThumbX) <= grabRadius) {
                    movedPastSlop = true;
                    cancelTapAnim();
                    follow(e);
                } else {
                    movedPastSlop = false;
                    float target = valueAt(downX);
                    value = target;
                    suppressExternalUntilMs = SystemClock.uptimeMillis() + 450L;
                    lastNotified = quantize(displayValue);
                    animateDisplayTo(target);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (dragging) {
                    if (!movedPastSlop && Math.abs(e.getX() - downX) > touchSlop) {
                        movedPastSlop = true;
                        pendingStop = false;
                        cancelTapAnim();
                        follow(e);
                    } else if (movedPastSlop) {
                        follow(e);
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                animateThumbScale(1f, 140L);
                if (dragging) {
                    dragging = false;
                    if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                        if (movedPastSlop) {
                            pendingStop = false;
                            follow(e);
                            suppressExternalUntilMs = SystemClock.uptimeMillis() + 250L;
                            if (listener != null) listener.onStop(value);
                        } else {
                            float target = valueAt(e.getX());
                            value = target;
                            suppressExternalUntilMs = SystemClock.uptimeMillis() + 450L;
                            animateDisplayTo(target);
                            if (tapAnim != null && tapAnim.isRunning()) {
                                // Let the glide finish cleanly before emitting onStop so brightness/seek never flash
                                pendingStop = true;
                            } else if (listener != null) {
                                listener.onStop(value);
                            }
                        }
                    } else {
                        pendingStop = false;
                        cancelTapAnim();
                        value = displayValue = quantize(displayValue);
                        notifyIfChanged(value);
                        if (listener != null) listener.onStop(value);
                    }
                }
                return true;
        }
        return true;
    }
}
