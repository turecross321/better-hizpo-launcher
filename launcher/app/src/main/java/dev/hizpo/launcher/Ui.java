package dev.hizpo.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.StateListAnimator;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewPropertyAnimator;
import android.view.ViewTreeObserver;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

/**
 * Shared drawing helpers. The head unit is 1024x600 at 160 dpi, where 1 dp is 1 px, so every
 * coordinate in this package is in pixels and nothing is scaled.
 */
final class Ui {
    private Ui() {}

    // The unit has no Roboto SemiBold: CSS weight 600 already rendered as Bold there
    static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    static final Typeface BOLD = Typeface.create("sans-serif", Typeface.BOLD);

    static final Interpolator OUT = new PathInterpolator(.22f, 1f, .36f, 1f);
    static final Interpolator IN = new PathInterpolator(.4f, 0f, 1f, 1f);
    static final Interpolator POP = new PathInterpolator(.2f, .8f, .2f, 1f);
    static final Interpolator EASE = new PathInterpolator(.4f, 0f, .2f, 1f);

    static final long DUR_FAST = 160L;
    static final long DUR_EXIT = 180L;
    static final long DUR_MEDIUM = 240L;
    static final long DUR_PANEL_IN = 260L;
    static final long DUR_ENTER = 300L;
    /** Max view area (px^2) eligible for temporary withLayer() FBO on PowerVR GE8300 (<= 256x256 = 256 KB). */
    static final long MAX_LAYER_AREA = 64_000L;

    static TextPaint text(Typeface face, float size) {
        return text(face, size, 0f);
    }

    /** letterSpacing in em, as CSS has it. */
    static TextPaint text(Typeface face, float size, float letterSpacing) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTypeface(face);
        p.setTextSize(size);
        p.setLetterSpacing(letterSpacing);
        return p;
    }

    static String fit(CharSequence s, TextPaint p, float width) {
        if (s == null) return "";
        return TextUtils.ellipsize(s, p, width, TextUtils.TruncateAt.END).toString();
    }

    /** A child at an absolute place in a FrameLayout. */
    static <V extends View> V place(ViewGroup parent, V view, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = x;
        lp.topMargin = y;
        parent.addView(view, lp);
        return view;
    }

    static void move(View view, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (lp.leftMargin == x && lp.topMargin == y && lp.width == w && lp.height == h) return;
        lp.leftMargin = x;
        lp.topMargin = y;
        lp.width = w;
        lp.height = h;
        view.setLayoutParams(lp);
    }

    /** No click sound or buzz from a button, and a press that shrinks it a little (80 ms). */
    static void press(View v) {
        v.setSoundEffectsEnabled(false);
        v.setHapticFeedbackEnabled(false);
        StateListAnimator list = new StateListAnimator();
        list.addState(new int[]{android.R.attr.state_pressed}, scale(v, .95f, 80));
        list.addState(new int[0], scale(v, 1f, 140));
        v.setStateListAnimator(list);
    }

    private static AnimatorSet scale(View v, float to, long ms) {
        ObjectAnimator x = ObjectAnimator.ofFloat(v, View.SCALE_X, to);
        ObjectAnimator y = ObjectAnimator.ofFloat(v, View.SCALE_Y, to);
        AnimatorSet set = new AnimatorSet();
        set.playTogether(x, y);
        set.setDuration(ms);
        set.setInterpolator(OUT);
        return set;
    }

    // The start action captures its view. Keep the mapping weak on both sides
    // in case the window goes away before its first pre-draw.
    private static final WeakHashMap<View, WeakReference<PendingEnter>> PENDING_ENTER = new WeakHashMap<>();
    private static final WeakHashMap<View, ObjectAnimator> ACTIVE_FADE = new WeakHashMap<>();

    private static final class PendingEnter {
        final WeakReference<View> viewRef;
        final ViewTreeObserver.OnPreDrawListener preDraw;
        final Runnable startAnim;
        boolean canceled;

        PendingEnter(View v, boolean centerPivot, Runnable onStart) {
            viewRef = new WeakReference<>(v);
            startAnim = () -> {
                View view = viewRef.get();
                if (view == null) return;
                PENDING_ENTER.remove(view);
                if (canceled || view.getVisibility() != View.VISIBLE) return;
                if (centerPivot && view.getWidth() > 0 && view.getHeight() > 0) {
                    view.setPivotX(view.getWidth() * 0.5f);
                    view.setPivotY(view.getHeight() * 0.5f);
                }
                onStart.run();
            };
            preDraw = new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    View view = viewRef.get();
                    if (view == null) return true;
                    ViewTreeObserver o = view.getViewTreeObserver();
                    if (o.isAlive()) o.removeOnPreDrawListener(this);
                    if (canceled || view.getVisibility() != View.VISIBLE) {
                        PENDING_ENTER.remove(view);
                        return true;
                    }
                    if (centerPivot) {
                        view.setPivotX(view.getWidth() * 0.5f);
                        view.setPivotY(view.getHeight() * 0.5f);
                    }
                    // Defer past the first measure/layout/layer-prep frame so the glide starts cleanly at t=0
                    view.postOnAnimation(startAnim);
                    return true;
                }
            };
        }
    }

    /** Cancels any queued pre-draw enter, tracked fade, and in-flight ViewPropertyAnimator on v. */
    static void cancelAnim(View v) {
        if (v == null) return;
        WeakReference<PendingEnter> ref = PENDING_ENTER.remove(v);
        PendingEnter pending = ref == null ? null : ref.get();
        if (pending != null) {
            pending.canceled = true;
            ViewTreeObserver o = v.getViewTreeObserver();
            if (o.isAlive()) o.removeOnPreDrawListener(pending.preDraw);
            v.removeCallbacks(pending.startAnim);
        }
        ObjectAnimator fade = ACTIVE_FADE.remove(v);
        if (fade != null) fade.cancel();
        v.animate().cancel();
    }

    private static void startTrackedFadeIn(View v, long ms, Runnable onOpaque) {
        ObjectAnimator prev = ACTIVE_FADE.remove(v);
        if (prev != null) prev.cancel();
        if (v.getAlpha() >= 0.999f) {
            v.setAlpha(1f);
            if (onOpaque != null) onOpaque.run();
            return;
        }
        long fadeMs = Math.max(40L, Math.round(ms * (1f - v.getAlpha())));
        ObjectAnimator fade = ObjectAnimator.ofFloat(v, View.ALPHA, v.getAlpha(), 1f);
        fade.setDuration(fadeMs);
        fade.setInterpolator(OUT);
        fade.addListener(new AnimatorListenerAdapter() {
            private boolean canceled;
            @Override public void onAnimationCancel(Animator animation) {
                canceled = true;
            }
            @Override public void onAnimationEnd(Animator animation) {
                if (ACTIVE_FADE.get(v) == animation) ACTIVE_FADE.remove(v);
                if (!canceled && onOpaque != null) onOpaque.run();
            }
        });
        ACTIVE_FADE.put(v, fade);
        fade.start();
    }

    private static void scheduleEnter(View v, boolean wasHidden, boolean centerPivot, Runnable startAction) {
        if (wasHidden || !v.isLaidOut() || v.getWidth() == 0 || v.getHeight() == 0) {
            PendingEnter pending = new PendingEnter(v, centerPivot, startAction);
            PENDING_ENTER.put(v, new WeakReference<>(pending));
            v.getViewTreeObserver().addOnPreDrawListener(pending.preDraw);
        } else {
            if (centerPivot) {
                v.setPivotX(v.getWidth() * 0.5f);
                v.setPivotY(v.getHeight() * 0.5f);
            }
            startAction.run();
        }
    }

    /**
     * Pre-measures and lays out a GONE view at its exact bounds while idle so its first tab switch
     * does not pay for initial measure/layout/onSizeChanged/StaticLayout/Path setup on frame 0.
     */
    static void prewarmLayout(View v, int left, int top, int width, int height) {
        if (v == null || width <= 0 || height <= 0 || v.getVisibility() != View.GONE) return;
        int wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY);
        int hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY);
        v.measure(wSpec, hSpec);
        v.layout(left, top, left + width, top + height);
    }

    /**
     * True only for compact views where a temporary RGBA8 FBO fits in PowerVR GE8300 on-chip tile memory.
     * Large panels/columns/cards skip {@code withLayer()} and use {@code forceHasOverlappingRendering(false)}
     * so SkiaGL multiplies alpha directly in a single pass without FBO allocation or double-pass resolve stalls.
     */
    static boolean shouldUseLayer(View v) {
        if (v == null) return false;
        int w = v.getWidth();
        int h = v.getHeight();
        if (w <= 0 || h <= 0) {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp != null) {
                w = lp.width;
                h = lp.height;
            }
        }
        return w > 0 && h > 0 && (long) w * (long) h <= MAX_LAYER_AREA;
    }

    private static ViewPropertyAnimator applyFadeLayer(View v, ViewPropertyAnimator anim) {
        if (v.getLayerType() == View.LAYER_TYPE_HARDWARE) {
            return anim; // already has a persistent pre-warmed hardware layer; animate directly at 60 fps
        }
        if (shouldUseLayer(v)) {
            anim.withLayer();
        } else {
            v.forceHasOverlappingRendering(false);
        }
        return anim;
    }

    /** Returns an immutable ARGB_8888 copy of {@code src} (recycling {@code src}) for zero-copy SkiaGL texture caching. */
    static Bitmap freezeBitmap(Bitmap src) {
        if (src == null || !src.isMutable()) return src;
        Bitmap copy = src.copy(Bitmap.Config.ARGB_8888, false);
        if (copy != null) {
            src.recycle();
            return copy;
        }
        return src;
    }

    /**
     * Bakes rounded corners into a fresh immutable ARGB_8888 bitmap (recycling {@code src}) so UI views
     * can blit with plain {@code Canvas.drawBitmap()} instead of per-frame {@code BitmapShader} + {@code drawRoundRect}.
     */
    static Bitmap roundCorners(Bitmap src, float radius) {
        if (src == null || src.isRecycled()) return null;
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 0 || h <= 0 || radius <= 0f) return freezeBitmap(src);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        p.setShader(new BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        c.drawRoundRect(new RectF(0f, 0f, w, h), radius, radius, p);
        p.setShader(null);
        src.recycle();
        return freezeBitmap(out);
    }

    /**
     * Staggers {@link Bitmap#prepareToDraw()} in small batches during idle frames so RenderThread
     * uploads icon/logo textures to SkiaGL's GPU cache before a tab switch's first draw.
     */
    static void prewarmBitmaps(Handler ui, List<Bitmap> bitmaps, int batchSize, long spacingMs, BooleanSupplier alive) {
        prewarmBitmaps(ui, bitmaps, batchSize, spacingMs, alive, null);
    }

    static void prewarmBitmaps(Handler ui, List<Bitmap> bitmaps, int batchSize, long spacingMs,
                               BooleanSupplier alive, BooleanSupplier paused) {
        if (ui == null || bitmaps == null || bitmaps.isEmpty()) return;
        prewarmBitmapBatch(ui, bitmaps, 0, Math.max(1, batchSize), Math.max(0L, spacingMs), alive, paused);
    }

    private static void prewarmBitmapBatch(Handler ui, List<Bitmap> bitmaps, int start, int step,
                                           long spacingMs, BooleanSupplier alive, BooleanSupplier paused) {
        if (start >= bitmaps.size()) return;
        if (alive != null && !alive.getAsBoolean()) return;
        Looper.myQueue().addIdleHandler(() -> {
            if (alive != null && !alive.getAsBoolean()) return false;
            if (paused != null && paused.getAsBoolean()) {
                ui.postDelayed(() -> prewarmBitmapBatch(ui, bitmaps, start, step, spacingMs, alive, paused), 240L);
                return false;
            }
            int end = Math.min(bitmaps.size(), start + step);
            for (int i = start; i < end; i++) {
                Bitmap b = bitmaps.get(i);
                if (b != null && !b.isRecycled()) {
                    b.prepareToDraw();
                }
            }
            if (end < bitmaps.size()) {
                ui.postDelayed(() -> prewarmBitmapBatch(ui, bitmaps, end, step, spacingMs, alive, paused), spacingMs);
            }
            return false;
        });
    }

    private static void startPanelInAnim(View v, Runnable onOpaque, Runnable onEnd) {
        if (!shouldUseLayer(v)) {
            v.forceHasOverlappingRendering(false);
            startTrackedFadeIn(v, 110L, onOpaque);
            v.animate().translationY(0f).setDuration(DUR_PANEL_IN)
                    .setInterpolator(OUT).withEndAction(onEnd).start();
            return;
        }
        Runnable finish = (onOpaque == null && onEnd == null) ? null : () -> {
            if (onOpaque != null) onOpaque.run();
            if (onEnd != null) onEnd.run();
        };
        applyFadeLayer(v, v.animate().alpha(1f).translationY(0f).setDuration(DUR_PANEL_IN)
                .setInterpolator(OUT)).withEndAction(finish).start();
    }

    /** A panel arrives: fades and glides smoothly into place at 1:1 scale (no FBO thrash or glyph-atlas scale miss). */
    static void panelIn(View v) {
        panelIn(v, null, null);
    }

    static void panelIn(View v, Runnable onEnd) {
        panelIn(v, null, onEnd);
    }

    static void panelIn(View v, Runnable onOpaque, Runnable onEnd) {
        cancelAnim(v);
        boolean wasHidden = v.getVisibility() != View.VISIBLE;
        if (wasHidden) {
            v.forceHasOverlappingRendering(false);
            v.setAlpha(0f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setTranslationY(22f);
            v.setVisibility(View.VISIBLE);
        }
        if (!v.isShown()) {
            v.setAlpha(1f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setTranslationY(0f);
            if (onOpaque != null) onOpaque.run();
            if (onEnd != null) onEnd.run();
            return;
        }
        scheduleEnter(v, wasHidden, false, () -> startPanelInAnim(v, onOpaque, onEnd));
    }

    static void panelOut(View v) {
        cancelAnim(v);
        if (v.getVisibility() != View.VISIBLE) return;
        if (!v.isShown()) {
            hideNow(v);
            return;
        }
        long dur = shouldUseLayer(v) ? DUR_EXIT : 130L;
        applyFadeLayer(v, v.animate().alpha(0f).translationY(10f).setDuration(dur)
                .setInterpolator(IN)).withEndAction(() -> {
            v.setVisibility(View.GONE);
            v.setTranslationY(0f);
        }).start();
    }

    /** A sheet or column slides in smoothly from (fromX, fromY) while fading, aligned after first pre-draw. */
    static void slideIn(View v, float fromX, float fromY, long ms) {
        cancelAnim(v);
        boolean wasHidden = v.getVisibility() != View.VISIBLE;
        if (wasHidden) {
            if (!shouldUseLayer(v)) v.forceHasOverlappingRendering(false);
            v.setAlpha(0f);
            v.setTranslationX(fromX);
            v.setTranslationY(fromY);
            v.setVisibility(View.VISIBLE);
        }
        if (!v.isShown()) {
            v.setAlpha(1f);
            v.setTranslationX(0f);
            v.setTranslationY(0f);
            return;
        }
        scheduleEnter(v, wasHidden, false, () -> {
            if (!shouldUseLayer(v) && v.getLayerType() != View.LAYER_TYPE_HARDWARE) {
                v.forceHasOverlappingRendering(false);
                startTrackedFadeIn(v, Math.min(110L, ms), null);
                v.animate().translationX(0f).translationY(0f).setDuration(ms)
                        .setInterpolator(OUT).withEndAction(null).start();
            } else {
                applyFadeLayer(v, v.animate().alpha(1f).translationX(0f).translationY(0f).setDuration(ms)
                        .setInterpolator(OUT)).withEndAction(null).start();
            }
        });
    }

    /** Glides an already-visible view (e.g. after a bounds resize) on the next frame after layout/pre-draw. */
    static void glideIn(View v, float fromAlpha, float fromX, long ms) {
        cancelAnim(v);
        if (!v.isShown()) {
            v.setAlpha(1f);
            v.setTranslationX(0f);
            return;
        }
        if (!shouldUseLayer(v)) v.forceHasOverlappingRendering(false);
        v.setAlpha(fromAlpha);
        v.setTranslationX(fromX);
        scheduleEnter(v, true, false, () ->
                applyFadeLayer(v, v.animate().alpha(1f).translationX(0f).setDuration(ms)
                        .setInterpolator(OUT)).withEndAction(null).start());
    }

    /** Slides a sheet or column out to (toX, toY) while fading, then hides it. */
    static void slideOut(View v, float toX, float toY, long ms) {
        cancelAnim(v);
        if (v.getVisibility() != View.VISIBLE) return;
        if (!v.isShown()) {
            hideNow(v);
            return;
        }
        applyFadeLayer(v, v.animate().alpha(0f).translationX(toX).translationY(toY).setDuration(ms)
                .setInterpolator(IN)).withEndAction(() -> {
            v.setVisibility(View.GONE);
            v.setTranslationX(0f);
            v.setTranslationY(0f);
        }).start();
    }

    /** An in-card modal sheet (e.g. TunerSheet, SavedSongsSheet) rises gently into view. */
    static void sheetIn(View v) {
        slideIn(v, 0f, 14f, 220L);
    }

    /** Dismisses an in-card modal sheet with a smooth downward fade. */
    static void sheetOut(View v) {
        slideOut(v, 0f, 12f, DUR_FAST);
    }

    /** A floating pill, badge, or button pops in smoothly with scale + rise + fade. */
    static void popIn(View v, long ms) {
        cancelAnim(v);
        boolean wasHidden = v.getVisibility() != View.VISIBLE;
        if (wasHidden) {
            if (!shouldUseLayer(v)) v.forceHasOverlappingRendering(false);
            v.setAlpha(0f);
            v.setScaleX(0.92f);
            v.setScaleY(0.92f);
            v.setTranslationY(10f);
            v.setVisibility(View.VISIBLE);
        }
        if (!v.isShown()) {
            v.setAlpha(1f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setTranslationY(0f);
            return;
        }
        scheduleEnter(v, wasHidden, true, () ->
                applyFadeLayer(v, v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(ms)
                        .setInterpolator(OUT)).withEndAction(null).start());
    }

    /** Dismisses a floating pill, badge, or button with subtle scale-down + fade. */
    static void popOut(View v, long ms) {
        cancelAnim(v);
        if (v.getVisibility() != View.VISIBLE) return;
        if (!v.isShown()) {
            hideNow(v);
            return;
        }
        if (v.getWidth() > 0 && v.getHeight() > 0) {
            v.setPivotX(v.getWidth() * 0.5f);
            v.setPivotY(v.getHeight() * 0.5f);
        }
        applyFadeLayer(v, v.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).translationY(8f).setDuration(ms)
                .setInterpolator(IN)).withEndAction(() -> {
            v.setVisibility(View.GONE);
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setTranslationY(0f);
        }).start();
    }

    /** Gone at once, ready to come back in the same state. */
    static void hideNow(View v) {
        cancelAnim(v);
        v.setAlpha(1f);
        v.setScaleX(1f);
        v.setScaleY(1f);
        v.setTranslationX(0f);
        v.setTranslationY(0f);
        v.setVisibility(View.GONE);
    }

    static void fade(View v, boolean show, long ms) {
        cancelAnim(v);
        if (show) {
            boolean wasHidden = v.getVisibility() != View.VISIBLE;
            if (wasHidden) {
                if (!shouldUseLayer(v)) v.forceHasOverlappingRendering(false);
                v.setAlpha(0f);
                v.setVisibility(View.VISIBLE);
            }
            if (!v.isShown()) {
                v.setAlpha(1f);
                return;
            }
            scheduleEnter(v, wasHidden, false, () ->
                    applyFadeLayer(v, v.animate().alpha(1f).setDuration(ms).setInterpolator(OUT))
                            .withEndAction(null).start());
        } else if (v.getVisibility() == View.VISIBLE) {
            if (!v.isShown()) {
                hideNow(v);
                return;
            }
            applyFadeLayer(v, v.animate().alpha(0f).setDuration(ms).setInterpolator(IN))
                    .withEndAction(() -> v.setVisibility(View.GONE)).start();
        }
    }

    /**
     * Runs r two frames after the view has first been drawn. A window that has just been added takes
     * a long first frame (the surface and the renderer have to be made), and an animation started with
     * it has run its course by the time anything is on screen: it pops in. Started after that frame, it
     * is seen from its first step.
     */
    static void afterFirstFrame(View v, Runnable r) {
        v.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                android.view.ViewTreeObserver o = v.getViewTreeObserver();
                if (o.isAlive()) o.removeOnPreDrawListener(this);
                android.view.Choreographer c = android.view.Choreographer.getInstance();
                c.postFrameCallback(t -> c.postFrameCallback(t2 -> r.run()));
                return true;
            }
        });
    }

    /**
     * Shows a card-based dialog with a smooth GPU-composited rise/scale/fade entrance aligned after the
     * window's first frame so it never pops in abruptly.
     */
    static void showDialog(Dialog dialog, View card) {
        if (dialog == null) return;
        if (card != null) {
            card.setAlpha(0f);
            card.setScaleX(0.94f);
            card.setScaleY(0.94f);
            card.setTranslationY(12f);
        }
        dialog.show();
        if (card != null) {
            afterFirstFrame(card, () -> {
                if (!dialog.isShowing() || DISMISSING_DIALOGS.containsKey(dialog)) return;
                if (card.getWidth() > 0 && card.getHeight() > 0) {
                    card.setPivotX(card.getWidth() * 0.5f);
                    card.setPivotY(card.getHeight() * 0.5f);
                }
                applyFadeLayer(card, card.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                        .setDuration(DUR_MEDIUM).setInterpolator(OUT)).withEndAction(null).start();
            });
        }
    }

    private static final WeakHashMap<Dialog, Boolean> DISMISSING_DIALOGS = new WeakHashMap<>();

    /** Dismisses a card-based dialog smoothly (fade + gentle scale down) before closing the window. */
    static void dismissDialog(Dialog dialog, View card, Runnable afterDismiss) {
        if (dialog == null || !dialog.isShowing()) return;
        if (card == null || !card.isShown()) {
            DISMISSING_DIALOGS.remove(dialog);
            dialog.dismiss();
            if (afterDismiss != null) afterDismiss.run();
            return;
        }
        if (Boolean.TRUE.equals(DISMISSING_DIALOGS.put(dialog, Boolean.TRUE))) return;
        card.animate().cancel();
        if (card.getWidth() > 0 && card.getHeight() > 0) {
            card.setPivotX(card.getWidth() * 0.5f);
            card.setPivotY(card.getHeight() * 0.5f);
        }
        applyFadeLayer(card, card.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).translationY(8f)
                .setDuration(DUR_FAST).setInterpolator(IN))
                .withEndAction(() -> {
                    DISMISSING_DIALOGS.remove(dialog);
                    if (dialog.isShowing()) dialog.dismiss();
                    if (afterDismiss != null) afterDismiss.run();
                }).start();
    }

    /** Hands the palette to every view in the tree that wants it. */
    static void theme(View v, Theme t) {
        if (v instanceof Theme.Themed) ((Theme.Themed) v).applyTheme(t);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0, n = g.getChildCount(); i < n; i++) theme(g.getChildAt(i), t);
        }
    }

    /** Hands the palette only to currently visible views (skips GONE/INVISIBLE subtrees during 60 fps fades). */
    static void themeVisible(View v, Theme t) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        if (v instanceof Theme.Themed) ((Theme.Themed) v).applyTheme(t);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0, n = g.getChildCount(); i < n; i++) themeVisible(g.getChildAt(i), t);
        }
    }

    static String clock() {
        Calendar c = Calendar.getInstance();
        return String.format(Locale.US, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
    }

    /** 3:07, or 1:02:03 from an hour. */
    static String duration(long ms) {
        if (ms <= 0) return "0:00";
        long total = ms / 1000, h = total / 3600, m = total % 3600 / 60, s = total % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, s) : String.format(Locale.US, "%d:%02d", m, s);
    }

    /** Each channel of a to b, t from 0 to 1, with no allocation (ARGB, so hairlines blend too). */
    static int lerpColor(int a, int b, float t) {
        if (t >= 1f) return b;
        if (t <= 0f) return a;
        int al = Math.round(((a >>> 24) & 255) + (((b >>> 24) & 255) - ((a >>> 24) & 255)) * t);
        int r = Math.round(((a >> 16) & 255) + (((b >> 16) & 255) - ((a >> 16) & 255)) * t);
        int g = Math.round(((a >> 8) & 255) + (((b >> 8) & 255) - ((a >> 8) & 255)) * t);
        int bl = Math.round((a & 255) + ((b & 255) - (a & 255)) * t);
        return al << 24 | r << 16 | g << 8 | bl;
    }

    static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

}
