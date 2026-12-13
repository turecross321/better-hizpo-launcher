package dev.hizpo.launcher;

import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.StateListAnimator;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;
import java.util.Calendar;
import java.util.Locale;
import java.util.WeakHashMap;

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
        list.addState(new int[0], scale(v, 1f, 120));
        v.setStateListAnimator(list);
    }

    private static AnimatorSet scale(View v, float to, long ms) {
        ObjectAnimator x = ObjectAnimator.ofFloat(v, View.SCALE_X, to);
        ObjectAnimator y = ObjectAnimator.ofFloat(v, View.SCALE_Y, to);
        AnimatorSet set = new AnimatorSet();
        set.playTogether(x, y);
        set.setDuration(ms);
        return set;
    }

    private static final WeakHashMap<View, PendingPanelIn> PENDING_PANEL_IN = new WeakHashMap<>();

    private static final class PendingPanelIn {
        final WeakReference<View> viewRef;
        final ViewTreeObserver.OnPreDrawListener preDraw;
        final Runnable startAnim;
        boolean canceled;

        PendingPanelIn(View v) {
            viewRef = new WeakReference<>(v);
            startAnim = () -> {
                View view = viewRef.get();
                if (view == null) return;
                PENDING_PANEL_IN.remove(view);
                if (canceled || view.getVisibility() != View.VISIBLE) return;
                startPanelInAnim(view);
            };
            preDraw = new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    View view = viewRef.get();
                    if (view == null) return true;
                    ViewTreeObserver o = view.getViewTreeObserver();
                    if (o.isAlive()) o.removeOnPreDrawListener(this);
                    if (canceled || view.getVisibility() != View.VISIBLE) {
                        PENDING_PANEL_IN.remove(view);
                        return true;
                    }
                    view.setPivotX(view.getWidth() * 0.5f);
                    view.setPivotY(view.getHeight() * 0.5f);
                    // Defer past the first measure/layout/layer-prep frame so the 300 ms glide starts at t=0
                    view.postOnAnimation(startAnim);
                    return true;
                }
            };
        }
    }

    private static void cancelPendingPanelIn(View v) {
        PendingPanelIn pending = PENDING_PANEL_IN.remove(v);
        if (pending == null) return;
        pending.canceled = true;
        ViewTreeObserver o = v.getViewTreeObserver();
        if (o.isAlive()) o.removeOnPreDrawListener(pending.preDraw);
        v.removeCallbacks(pending.startAnim);
    }

    private static void startPanelInAnim(View v) {
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(300)
                .setInterpolator(OUT).withLayer().withEndAction(null).start();
    }

    /** A panel arrives: fades in over 300 ms, rising from a hair smaller and 10 px low. */
    static void panelIn(View v) {
        cancelPendingPanelIn(v);
        v.animate().cancel();
        if (v.getVisibility() != View.VISIBLE) {
            v.setAlpha(0f);
            v.setScaleX(.985f);
            v.setScaleY(.985f);
            v.setTranslationY(10f);
            v.setVisibility(View.VISIBLE);
        }
        if (!v.isLaidOut() || v.getWidth() == 0 || v.getHeight() == 0) {
            PendingPanelIn pending = new PendingPanelIn(v);
            PENDING_PANEL_IN.put(v, pending);
            v.getViewTreeObserver().addOnPreDrawListener(pending.preDraw);
        } else {
            v.setPivotX(v.getWidth() * 0.5f);
            v.setPivotY(v.getHeight() * 0.5f);
            startPanelInAnim(v);
        }
    }

    static void panelOut(View v) {
        cancelPendingPanelIn(v);
        v.animate().cancel();
        if (v.getVisibility() != View.VISIBLE) return;
        if (v.getWidth() > 0 && v.getHeight() > 0) {
            v.setPivotX(v.getWidth() * 0.5f);
            v.setPivotY(v.getHeight() * 0.5f);
        }
        v.animate().alpha(0f).scaleX(.985f).scaleY(.985f).translationY(10f).setDuration(180)
                .setInterpolator(IN).withLayer().withEndAction(() -> v.setVisibility(View.GONE)).start();
    }

    /** Gone at once, ready to come back in the same state. */
    static void hideNow(View v) {
        cancelPendingPanelIn(v);
        v.animate().cancel();
        v.setVisibility(View.GONE);
    }

    static void fade(View v, boolean show, long ms) {
        v.animate().cancel();
        if (show) {
            if (v.getVisibility() != View.VISIBLE) {
                v.setAlpha(0f);
                v.setVisibility(View.VISIBLE);
            }
            v.animate().alpha(1f).setDuration(ms).setInterpolator(OUT).withLayer().withEndAction(null).start();
        } else if (v.getVisibility() == View.VISIBLE) {
            v.animate().alpha(0f).setDuration(ms).setInterpolator(IN).withLayer()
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

    /** Hands the palette to every view in the tree that wants it. */
    static void theme(View v, Theme t) {
        if (v instanceof Theme.Themed) ((Theme.Themed) v).applyTheme(t);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0, n = g.getChildCount(); i < n; i++) theme(g.getChildAt(i), t);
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
