package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;

/**
 * The volume dial that floats over the active screen while the volume changes: a 270-degree ring,
 * a knob, tabular numerals, and a speaker/phone/guidance icon. Drawn in a 152x152 px window
 * (128 px circular card with 12 px shadow/animation inset).
 */
final class VolumeView extends View {
    interface Listener {
        void set(int value);
        void hold(boolean down);
        void toggleMute();
    }

    static final int MEDIA = 14, GUIDE = 15, CALL = 16;
    static final int WINDOW_SIZE = 152, DISC_INSET = 12, DISC_SIZE = 128;
    private static final float CX = 76f, CY = 76f, RADIUS = 48f, START = 135f, SWEEP = 270f;
    private static final float ENTRY_SCALE = 0.88f, REANCHOR_SCALE = 0.90f;
    private static final long ENTER_MS = 220L, REANCHOR_OUT_MS = 110L, REANCHOR_IN_MS = 190L;

    /** How long the dial takes to leave (VolumeOverlay detaches its window when this finishes). */
    static final int EXIT_MS = 220;

    private static final String[] LEVEL_TEXT = new String[101];
    static {
        for (int i = 0; i < LEVEL_TEXT.length; i++) {
            LEVEL_TEXT[i] = Integer.toString(i);
        }
    }

    private static String formatLevel(int level) {
        return level >= 0 && level < LEVEL_TEXT.length ? LEVEL_TEXT[level] : Integer.toString(level);
    }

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
    private boolean dragging, centerTap, shown, drawn, reanchoring;
    private float ring = -1f; // rendered arc fraction 0..1, smoothly tracking goal
    private float dragGoal = -1f; // continuous finger angle fraction 0..1 while dragging
    private long ringAt;
    private boolean gliding;
    private long kickAt = -1L; // end-stop spring timestamp
    private int kickDir;

    private ViewTreeObserver.OnPreDrawListener pendingPreDraw;
    private final Runnable startEnter = this::runEnterAnimation;
    private Runnable pendingReanchorBloom;

    VolumeView(Context c, Listener l) {
        super(c);
        listener = l;
        value.setTextAlign(Paint.Align.CENTER);
        value.setFontFeatureSettings("tnum");
        paint.setStrokeCap(Paint.Cap.ROUND);
        speaker[0] = c.getDrawable(R.drawable.ic_vol_0).mutate();
        speaker[1] = c.getDrawable(R.drawable.ic_vol_1).mutate();
        speaker[2] = c.getDrawable(R.drawable.ic_vol_2).mutate();
        phone = c.getDrawable(R.drawable.ic_phone).mutate();
        guide = c.getDrawable(R.drawable.ic_guide).mutate();
        disc.setBounds(DISC_INSET, DISC_INSET, DISC_INSET + DISC_SIZE, DISC_INSET + DISC_SIZE);
        setPivotX(CX);
        setPivotY(CY);
        setAlpha(0f);
        setScaleX(ENTRY_SCALE);
        setScaleY(ENTRY_SCALE);
        applyTheme(Theme.DAY);
    }

    /**
     * Maps a touch offset {@code (dx, dy)} from the dial center to a normalized {@code 0..1} arc
     * fraction, or {@code -1f} if the touch should not move the volume (inside the 10 px center
     * dead-spot or an initial tap inside the bottom 66-degree dead gap below the speaker icon).
     * While dragging, clamps excursions into the bottom gap so overshooting 0 or max never wraps
     * across 90 degrees to the opposite extreme.
     */
    static float touchFraction(float dx, float dy, boolean initialTouch, float prevFrac) {
        if (dx * dx + dy * dy < 100f) return -1f;
        double deg = Math.toDegrees(Math.atan2(dy, dx)); // 0 = right, 90 = down
        if (deg < 0.0) deg += 360.0;
        if (deg >= START) {
            return Ui.clamp((float) ((deg - START) / SWEEP), 0f, 1f);
        }
        if (deg <= 45.0) {
            return Ui.clamp((float) ((deg + (360.0 - START)) / SWEEP), 0f, 1f);
        }
        // Bottom 90-degree dead gap (45 < deg < 135)
        if (initialTouch) {
            if (deg <= 57.0) return 1f;
            if (deg >= 123.0) return 0f;
            return -1f;
        }
        if (prevFrac >= 0.72f && deg < 125.0) return 1f;
        if (prevFrac <= 0.28f && deg > 55.0) return 0f;
        return deg < 90.0 ? 1f : 0f;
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

    /** Updates day/night palette live if the car's headlights toggle while the dial is visible. */
    void setNight(boolean night) {
        if (night != theme.night) applyTheme(Theme.of(night));
    }

    void show(int level, int limit, int type, boolean night) {
        setNight(night);
        max = Math.max(1, limit);
        kind = type;
        int clamped = Math.max(0, Math.min(max, level));
        if (!dragging && clamped != current) {
            current = clamped;
            currentText = formatLevel(clamped);
            invalidate();
        } else if (!dragging) {
            if (!currentText.equals(formatLevel(clamped))) {
                current = clamped;
                currentText = formatLevel(clamped);
            }
            // Repeated step against 0 or max end stop: trigger subtle spring squeeze
            if (clamped <= 0 || clamped >= max) bump(clamped <= 0 ? -1 : 1, drawn && shown ? 0 : 140);
            invalidate();
        }
        appear();
    }

    /** Pushes the knob slightly past an end stop and springs it back with a gentle disc squeeze. */
    private void bump(int dir, int delay) {
        long frameMs = getDrawingTime();
        long now = frameMs > 0L ? frameMs : SystemClock.uptimeMillis();
        if (kickAt >= 0L && now - kickAt < 260L && delay == 0) return;
        kickAt = now + delay;
        kickDir = dir;
        postInvalidateOnAnimation();
    }

    /** True from the moment exit begins until shown again. */
    boolean leaving() {
        return !shown;
    }

    boolean isReanchoring() {
        return reanchoring;
    }

    private void cancelPendingEnter() {
        if (pendingPreDraw != null) {
            ViewTreeObserver o = getViewTreeObserver();
            if (o.isAlive()) o.removeOnPreDrawListener(pendingPreDraw);
            pendingPreDraw = null;
        }
        removeCallbacks(startEnter);
        if (pendingReanchorBloom != null) {
            removeCallbacks(pendingReanchorBloom);
            pendingReanchorBloom = null;
        }
    }

    private void resetHiddenState() {
        drawn = false;
        shown = false;
        reanchoring = false;
        dragging = false;
        centerTap = false;
        gliding = false;
        ring = -1f;
        dragGoal = -1f;
        ringAt = 0L;
        kickAt = -1L;
        setAlpha(0f);
        setScaleX(ENTRY_SCALE);
        setScaleY(ENTRY_SCALE);
    }

    /**
     * Enters from hidden (frame-aligned after window surface setup so frame 0 never pops), or
     * smoothly reverses an in-flight exit from its current alpha/scale.
     */
    void appear() {
        if (shown) return;
        shown = true;
        reanchoring = false;
        cancelPendingEnter();
        animate().cancel();
        if (getAlpha() < 0.02f) {
            ring = -1f; // enter directly at the current level rather than sweeping from an old one
            setScaleX(ENTRY_SCALE);
            setScaleY(ENTRY_SCALE);
        }
        if (drawn) {
            runEnterAnimation();
        } else {
            pendingPreDraw = new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    ViewTreeObserver o = getViewTreeObserver();
                    if (o.isAlive()) o.removeOnPreDrawListener(this);
                    if (pendingPreDraw == this) pendingPreDraw = null;
                    if (shown && !reanchoring) {
                        postOnAnimation(startEnter);
                    }
                    return true;
                }
            };
            getViewTreeObserver().addOnPreDrawListener(pendingPreDraw);
        }
    }

    private void runEnterAnimation() {
        if (!shown || reanchoring || !isAttachedToWindow()) return;
        setPivotX(CX);
        setPivotY(CY);
        animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(ENTER_MS).setInterpolator(Ui.POP).withLayer()
                .withEndAction(null).start();
    }

    /**
     * Re-anchors the visible dial to a new screen slot without multi-frame {@code updateViewLayout}
     * jitter: ducks out on a GPU layer, commits a single {@code updateViewLayout} while invisible
     * ({@code alpha == 0}), and blooms back in on the next animation frame.
     */
    void reanchor(Runnable moveWindow) {
        if (!isAttachedToWindow() || !drawn || getAlpha() < 0.05f) {
            if (moveWindow != null) moveWindow.run();
            return;
        }
        if (reanchoring) {
            return; // Beat 1 is already fading to 0 and will commit the latest target position
        }
        reanchoring = true;
        cancelPendingEnter();
        animate().cancel();
        setPivotX(CX);
        setPivotY(CY);
        animate().alpha(0f).scaleX(REANCHOR_SCALE).scaleY(REANCHOR_SCALE)
                .setDuration(REANCHOR_OUT_MS).setInterpolator(Ui.IN).withLayer()
                .withEndAction(() -> {
                    reanchoring = false;
                    if (!isAttachedToWindow()) return;
                    if (moveWindow != null) moveWindow.run();
                    if (!shown) return;
                    setScaleX(ENTRY_SCALE);
                    setScaleY(ENTRY_SCALE);
                    pendingReanchorBloom = () -> {
                        pendingReanchorBloom = null;
                        if (!shown || reanchoring || !isAttachedToWindow()) return;
                        setPivotX(CX);
                        setPivotY(CY);
                        animate().alpha(1f).scaleX(1f).scaleY(1f)
                                .setDuration(REANCHOR_IN_MS).setInterpolator(Ui.POP).withLayer()
                                .withEndAction(null).start();
                    };
                    postOnAnimation(pendingReanchorBloom);
                }).start();
    }

    @Override protected void onDetachedFromWindow() {
        cancelPendingEnter();
        animate().cancel();
        resetHiddenState();
        super.onDetachedFromWindow();
    }

    /** Fades and shrinks away on a GPU layer, invoking {@code onHidden} once completely invisible. */
    void hide(Runnable onHidden) {
        if (!shown) return;
        shown = false;
        reanchoring = false;
        cancelPendingEnter();
        animate().cancel();
        if (!isAttachedToWindow() || !drawn || getAlpha() < 0.02f) {
            resetHiddenState();
            if (onHidden != null) onHidden.run();
            return;
        }
        setPivotX(CX);
        setPivotY(CY);
        animate().alpha(0f).scaleX(ENTRY_SCALE).scaleY(ENTRY_SCALE)
                .setDuration(EXIT_MS).setInterpolator(Ui.IN).withLayer()
                .withEndAction(() -> {
                    if (!shown) {
                        resetHiddenState();
                        if (onHidden != null) onHidden.run();
                    }
                }).start();
    }

    @Override protected void onDraw(Canvas c) {
        drawn = true;
        disc.draw(c);
        float goal = dragging && dragGoal >= 0f ? dragGoal : Ui.clamp(current / (float) max, 0f, 1f);
        long frameMs = getDrawingTime();
        long now = frameMs > 0L ? frameMs : SystemClock.uptimeMillis();
        if (ring < 0f) {
            ring = goal;
            gliding = false;
        } else {
            float dt = gliding && ringAt > 0L ? Ui.clamp(now - ringAt, 1L, 40L) : 16f;
            float tau = dragging ? 24f : 75f;
            ring += (goal - ring) * (1f - (float) Math.exp(-dt / tau));
            gliding = Math.abs(goal - ring) > 0.0008f;
            if (!gliding) ring = goal;
        }
        ringAt = now;
        if (gliding) postInvalidateOnAnimation();

        float kick = 0f, squeeze = 0f;
        if (kickAt >= 0L) {
            float e = now - kickAt;
            if (e > 520f) {
                kickAt = -1L;
            } else if (e >= 0f) {
                float k = (float) (Math.exp(-e / 105f) * Math.sin(e / 42f));
                kick = kickDir * 0.05f * k;
                squeeze = Math.abs(k);
                postInvalidateOnAnimation();
            } else {
                postInvalidateOnAnimation();
            }
        }

        c.save();
        if (squeeze > 0.0005f) {
            c.scale(1f - 0.035f * squeeze, 1f - 0.035f * squeeze, CX, CY);
        }
        float t = ring + kick;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(8f);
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
        c.drawCircle(kx, ky, 5f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3f);
        paint.setColor(theme.accent);
        c.drawCircle(kx, ky, 5f, paint);
        c.drawText(currentText, CX, DISC_INSET + 66f, value);
        Drawable icon = kind == CALL ? phone : kind == GUIDE ? guide
                : speaker[current == 0 ? 0 : current > max / 2 ? 2 : 1];
        int ix = (int) CX - 9, iy = DISC_INSET + 73;
        icon.setBounds(ix, iy, ix + 18, iy + 18);
        icon.draw(c);
        c.restore();
    }

    private void slide(MotionEvent e, boolean initialTouch) {
        float prevFrac = dragGoal >= 0f ? dragGoal : Ui.clamp(current / (float) max, 0f, 1f);
        float frac = touchFraction(e.getX() - CX, e.getY() - CY, initialTouch, prevFrac);
        if (frac < 0f) return;
        boolean arcMoved = Math.abs(frac - dragGoal) > 0.001f;
        dragGoal = frac;
        int v = Math.round(frac * max);
        if (v == current) {
            if (!initialTouch && (v <= 0 || v >= max) && (frac <= 0.001f || frac >= 0.999f)) {
                bump(v <= 0 ? -1 : 1, 0);
            }
            if (arcMoved) invalidate();
            return;
        }
        current = v;
        currentText = formatLevel(v);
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
                    dragGoal = -1f;
                    listener.hold(true);
                } else {
                    centerTap = false;
                    dragging = true;
                    dragGoal = Ui.clamp(current / (float) max, 0f, 1f);
                    listener.hold(true);
                    slide(e, true);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (centerTap) {
                    if (dist >= 32f) {
                        centerTap = false;
                        dragging = true;
                        dragGoal = Ui.clamp(current / (float) max, 0f, 1f);
                        slide(e, true);
                    }
                } else if (dragging) {
                    slide(e, false);
                }
                return true;
            case MotionEvent.ACTION_UP: {
                boolean tap = centerTap && dist < 32f;
                boolean wasDragging = dragging;
                centerTap = false;
                dragging = false;
                dragGoal = -1f;
                if (wasDragging) invalidate();
                listener.hold(false);
                if (tap) listener.toggleMute();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                boolean wasDragging = dragging;
                centerTap = false;
                dragging = false;
                dragGoal = -1f;
                if (wasDragging) invalidate();
                listener.hold(false);
                return true;
            }
        }
        return true;
    }
}
