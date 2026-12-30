package dev.hizpo.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * Self-contained car accessories card for {@link SettingsSheetView}: header with animated active-count
 * pill, per-accessory toggle rows with animated pill switches, and smoothly expanding 60 fps
 * configuration sub-panels (mount slot, illumination trigger mode, and 3D model readiness note).
 * Width is fixed to 332 px to match every other card in Settings.
 */
final class AccessoriesSettingsCard extends FrameLayout implements Theme.Themed {
    interface Listener {
        void onAccessoriesChanged(CarAccessories.State state);
    }

    static final int CARD_W = 332;
    private static final int MARGIN_X = 19;
    private static final int CONTENT_W = CARD_W - MARGIN_X * 2; // 294 px
    private static final int RIGHT_X = CARD_W - MARGIN_X;       // 313 px
    private static final int HEADER_H = 38;
    private static final int ROW_H = 66;
    private static final int BOTTOM_PAD = 6;
    private static final long EXPAND_MS = 240L;
    private static final long COLLAPSE_MS = Ui.DUR_EXIT;

    private final CardDrawable card = new CardDrawable(22);
    private final Paint headerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF badgeRect = new RectF();
    private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f);
    private final TextPaint badgeText = Ui.text(Ui.BOLD, 11.5f);

    private final List<ItemSection> sections = new ArrayList<>();

    private Theme theme = Theme.DAY;
    private CarAccessories.State state = CarAccessories.State.DEFAULT;
    private Listener listener;
    private Runnable heightListener;
    private boolean binding;
    private boolean boundOnce;

    // Animated header count badge state (zero allocations in onDraw)
    private int shownCount = 0;
    private String badgeLabel = "None";
    private String prevBadgeLabel = "None";
    private float badgeW;
    private float prevBadgeW;
    private float badgeActiveT = 0f;
    private float badgeCrossT = 1f;
    private float badgeBaselineDy;
    private ValueAnimator badgeAnim;
    private int badgeIdleFill, badgeIdleBorder, badgeIdleInk;
    private int badgeOnFill, badgeOnBorder, badgeOnInk;

    AccessoriesSettingsCard(Context c) {
        this(c, null);
    }

    AccessoriesSettingsCard(Context c, Listener listener) {
        super(c);
        this.listener = listener;
        setWillNotDraw(false);
        setClipChildren(false);
        setContentDescription("Accessories");
        badgeText.setTextAlign(Paint.Align.CENTER);
        Paint.FontMetrics fm = badgeText.getFontMetrics();
        badgeBaselineDy = -(fm.ascent + fm.descent) / 2f;
        badgeW = prevBadgeW = measureBadgeWidth(badgeLabel);

        List<CarAccessories.Descriptor> catalog = CarAccessories.catalog();
        for (int i = 0, n = catalog.size(); i < n; i++) {
            ItemSection sec = new ItemSection(c, catalog.get(i));
            sections.add(sec);
        }
        layoutSections();
        applyTheme(Theme.DAY);
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    void onHeightChanged(Runnable listener) {
        this.heightListener = listener;
    }

    CarAccessories.State state() {
        return state;
    }

    /** Total height of this card in pixels, matching {@link SettingsSheetView}'s 332 px card grid. */
    int cardHeight() {
        int y = HEADER_H;
        for (int i = 0, n = sections.size(); i < n; i++) {
            y += ROW_H + sections.get(i).extraPx;
        }
        return y + BOTTOM_PAD;
    }

    /** Updates all rows and sub-panels to reflect {@code next} without firing {@link Listener}. */
    void bind(CarAccessories.State next) {
        CarAccessories.State clean = next != null ? next : CarAccessories.State.DEFAULT;
        boolean animate = boundOnce && isAttachedToWindow() && isShown();
        boundOnce = true;
        state = clean;
        binding = true;
        try {
            updateBadge(clean.enabledCount(), animate);
            for (int i = 0, n = sections.size(); i < n; i++) {
                sections.get(i).sync(clean, animate);
            }
            layoutSections();
        } finally {
            binding = false;
        }
        invalidate();
    }

    private void commitState(CarAccessories.State next) {
        if (next == null || next.equals(state)) return;
        state = next;
        boolean animate = isAttachedToWindow() && isShown();
        binding = true;
        try {
            updateBadge(next.enabledCount(), animate);
            for (int i = 0, n = sections.size(); i < n; i++) {
                sections.get(i).sync(next, animate);
            }
            layoutSections();
        } finally {
            binding = false;
        }
        invalidate();
        if (listener != null) {
            listener.onAccessoriesChanged(state);
        }
    }

    private void layoutSections() {
        int y = HEADER_H;
        for (int i = 0, n = sections.size(); i < n; i++) {
            ItemSection sec = sections.get(i);
            Ui.move(sec.row, 0, y, CARD_W, ROW_H);
            y += ROW_H;
            if (sec.extraPx <= 0 && !sec.expanded) {
                if (sec.clipHost.getVisibility() != GONE) {
                    sec.clipHost.setVisibility(GONE);
                }
                Ui.move(sec.clipHost, 0, y, CARD_W, 0);
            } else {
                if (sec.clipHost.getVisibility() != VISIBLE) {
                    sec.clipHost.setVisibility(VISIBLE);
                }
                Ui.move(sec.clipHost, 0, y, CARD_W, Math.max(1, sec.extraPx));
            }
            y += sec.extraPx;
        }
        int totalH = y + BOTTOM_PAD;
        if (getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
            if (lp.height != totalH) {
                lp.height = totalH;
                setLayoutParams(lp);
            }
        }
        if (heightListener != null) heightListener.run();
    }

    private float measureBadgeWidth(String text) {
        return Math.max(52f, badgeText.measureText(text) + 22f);
    }

    private void updateBadge(int nextCount, boolean animate) {
        String nextLabel = nextCount <= 0 ? "None" : (nextCount + " active");
        float targetActive = nextCount > 0 ? 1f : 0f;
        if (boundOnce && nextCount == shownCount && nextLabel.equals(badgeLabel)
                && Math.abs(badgeActiveT - targetActive) < 0.001f) {
            return;
        }
        boolean labelChanged = !nextLabel.equals(badgeLabel);
        shownCount = nextCount;
        if (badgeAnim != null) {
            badgeAnim.cancel();
            badgeAnim = null;
        }
        if (!animate || !labelChanged) {
            prevBadgeLabel = badgeLabel = nextLabel;
            prevBadgeW = badgeW = measureBadgeWidth(nextLabel);
            badgeActiveT = targetActive;
            badgeCrossT = 1f;
            invalidate(180, 6, CARD_W, HEADER_H);
            return;
        }
        prevBadgeLabel = badgeLabel;
        prevBadgeW = badgeW;
        badgeLabel = nextLabel;
        final float targetW = measureBadgeWidth(nextLabel);
        final float startW = prevBadgeW;
        final float startActive = badgeActiveT;
        badgeCrossT = 0f;
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f).setDuration(180L);
        a.setInterpolator(Ui.OUT);
        a.addUpdateListener(anim -> {
            float f = (float) anim.getAnimatedValue();
            badgeCrossT = f;
            badgeW = startW + (targetW - startW) * f;
            badgeActiveT = startActive + (targetActive - startActive) * f;
            invalidate(180, 6, CARD_W, HEADER_H);
        });
        a.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (badgeAnim == animation) badgeAnim = null;
            }
        });
        badgeAnim = a;
        a.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (badgeAnim != null) {
            badgeAnim.cancel();
            badgeAnim = null;
        }
        badgeCrossT = 1f;
        badgeActiveT = shownCount > 0 ? 1f : 0f;
        badgeW = measureBadgeWidth(badgeLabel);
        for (int i = 0, n = sections.size(); i < n; i++) {
            sections.get(i).cancelAnimations();
        }
        super.onDetachedFromWindow();
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        card.theme(t);
        eyebrow.setColor(t.ink3);
        badgeIdleFill = t.surface2;
        badgeIdleBorder = t.hairline;
        badgeIdleInk = t.ink3;
        badgeOnFill = t.accentSoft;
        badgeOnBorder = Theme.alpha(t.accent, t.night ? 0.50f : 0.34f);
        badgeOnInk = t.accent;
        for (int i = 0, n = sections.size(); i < n; i++) {
            sections.get(i).applyTheme(t);
        }
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        card.setBounds(0, 0, w, h);
    }

    @Override protected void onDraw(Canvas c) {
        card.setBounds(0, 0, getWidth(), getHeight());
        card.draw(c);
        c.drawText("ACCESSORIES", MARGIN_X, 27f, eyebrow);

        // Top-right active count pill
        float pillT = 11f, pillB = 33f;
        float pillL = RIGHT_X - badgeW;
        int fill = Ui.lerpColor(badgeIdleFill, badgeOnFill, badgeActiveT);
        int border = Ui.lerpColor(badgeIdleBorder, badgeOnBorder, badgeActiveT);
        int ink = Ui.lerpColor(badgeIdleInk, badgeOnInk, badgeActiveT);

        headerPaint.setStyle(Paint.Style.FILL);
        headerPaint.setColor(fill);
        badgeRect.set(pillL, pillT, RIGHT_X, pillB);
        c.drawRoundRect(badgeRect, 11f, 11f, headerPaint);

        headerPaint.setStyle(Paint.Style.STROKE);
        headerPaint.setStrokeWidth(1f);
        headerPaint.setColor(border);
        badgeRect.set(pillL + 0.5f, pillT + 0.5f, RIGHT_X - 0.5f, pillB - 0.5f);
        c.drawRoundRect(badgeRect, 10.5f, 10.5f, headerPaint);

        float cx = (pillL + RIGHT_X) * 0.5f;
        float cy = (pillT + pillB) * 0.5f + badgeBaselineDy;
        if (badgeCrossT >= 1f) {
            badgeText.setColor(ink);
            c.drawText(badgeLabel, cx, cy, badgeText);
        } else {
            float dir = shownCount > 0 ? 1f : -1f;
            float outA = Ui.clamp(1f - badgeCrossT * 2.2f, 0f, 1f);
            float inA = Ui.clamp((badgeCrossT - 0.15f) / 0.85f, 0f, 1f);
            if (outA > 0.01f) {
                badgeText.setColor(Theme.alpha(ink, outA));
                c.drawText(prevBadgeLabel, cx, cy - dir * 5f * badgeCrossT, badgeText);
            }
            if (inA > 0.01f) {
                badgeText.setColor(Theme.alpha(ink, inA));
                c.drawText(badgeLabel, cx, cy + dir * 5f * (1f - badgeCrossT), badgeText);
            }
        }
    }

    // =========================================================================
    // Per-Accessory Section (Header Toggle Row + Clipped Expanding Sub-Panel)
    // =========================================================================

    private final class ItemSection implements Theme.Themed {
        final CarAccessories.Descriptor desc;
        final AccessoryRow row;
        final FrameLayout clipHost;
        final ConfigSubPanel panel;
        final int panelFullH;

        boolean expanded;
        float expandT;
        int extraPx;
        private ValueAnimator expandAnim;

        ItemSection(Context c, CarAccessories.Descriptor desc) {
            this.desc = desc;
            this.row = new AccessoryRow(c, desc, on -> {
                if (binding) return;
                commitState(state.withEnabled(desc.id, on));
            });
            Ui.place(AccessoriesSettingsCard.this, row, 0, HEADER_H, CARD_W, ROW_H);

            this.clipHost = new FrameLayout(c) {
                @Override public boolean hasOverlappingRendering() { return false; }
            };
            this.clipHost.setClipChildren(true);
            this.clipHost.setVisibility(GONE);
            Ui.place(AccessoriesSettingsCard.this, clipHost, 0, HEADER_H + ROW_H, CARD_W, 0);

            this.panel = new ConfigSubPanel(c, desc,
                    mount -> {
                        if (binding) return;
                        commitState(state.withMount(desc.id, mount));
                    },
                    mode -> {
                        if (binding) return;
                        commitState(state.withLightMode(desc.id, mode));
                    });
            this.panelFullH = panel.fullHeight();
            Ui.place(clipHost, panel, 0, 0, CARD_W, panelFullH);
            // Prewarm layout once so first expansion has zero frame-0 measure/layout work
            int wSpec = MeasureSpec.makeMeasureSpec(CARD_W, MeasureSpec.EXACTLY);
            int hSpec = MeasureSpec.makeMeasureSpec(panelFullH, MeasureSpec.EXACTLY);
            panel.measure(wSpec, hSpec);
            panel.layout(0, 0, CARD_W, panelFullH);
        }

        void sync(CarAccessories.State s, boolean animate) {
            boolean on = s.isEnabled(desc.id);
            CarAccessories.Mount mount = s.mount(desc.id);
            CarAccessories.LightMode mode = s.lightMode(desc.id);
            row.bind(on, desc.subtitleFor(mount), animate);
            panel.bind(mount, mode, animate && expanded);
            setExpanded(on, animate);
        }

        private void setExpanded(boolean wantExpanded, boolean animate) {
            if (expanded == wantExpanded && (expandAnim != null || expandT == (wantExpanded ? 1f : 0f))) {
                return;
            }
            expanded = wantExpanded;
            if (expandAnim != null) {
                expandAnim.cancel();
                expandAnim = null;
            }
            if (!animate) {
                expandT = wantExpanded ? 1f : 0f;
                applyExpandProgress();
                return;
            }
            if (wantExpanded && clipHost.getVisibility() != VISIBLE) {
                clipHost.setVisibility(VISIBLE);
            }
            ValueAnimator a = ValueAnimator.ofFloat(expandT, wantExpanded ? 1f : 0f);
            a.setDuration(wantExpanded ? EXPAND_MS : COLLAPSE_MS);
            a.setInterpolator(Ui.OUT);
            a.addUpdateListener(anim -> {
                expandT = (float) anim.getAnimatedValue();
                applyExpandProgress();
                layoutSections();
                AccessoriesSettingsCard.this.invalidate();
            });
            a.addListener(new AnimatorListenerAdapter() {
                private boolean canceled;
                @Override public void onAnimationCancel(Animator animation) {
                    canceled = true;
                }
                @Override public void onAnimationEnd(Animator animation) {
                    if (expandAnim == animation) expandAnim = null;
                    if (!canceled) {
                        expandT = expanded ? 1f : 0f;
                        applyExpandProgress();
                        layoutSections();
                        AccessoriesSettingsCard.this.invalidate();
                    }
                }
            });
            expandAnim = a;
            a.start();
        }

        private void applyExpandProgress() {
            extraPx = Math.round(panelFullH * expandT);
            float fade = Ui.clamp((expandT - 0.06f) / 0.94f, 0f, 1f);
            panel.setAlpha(fade);
            panel.setTranslationY(-8f * (1f - expandT));
        }

        void cancelAnimations() {
            if (expandAnim != null) {
                expandAnim.cancel();
                expandAnim = null;
            }
            expandT = expanded ? 1f : 0f;
            applyExpandProgress();
        }

        @Override public void applyTheme(Theme t) {
            row.applyTheme(t);
            panel.applyTheme(t);
        }
    }

    // =========================================================================
    // Accessory Header Row with Scroll-Safe Animated Pill Switch
    // =========================================================================

    private static final class AccessoryRow extends View implements Theme.Themed {
        interface ToggleListener { void onToggle(boolean on); }

        private static final float SWITCH_W = 48f;
        private static final float SWITCH_H = 28f;
        private static final float SWITCH_R = 14f;
        private static final float SWITCH_LEFT = RIGHT_X - SWITCH_W; // 265
        private static final float SWITCH_TOP = (ROW_H - SWITCH_H) * 0.5f; // 19
        private static final float THUMB_D = 22f;
        private static final float THUMB_PAD = 3f;
        private static final float SUBTITLE_MAX_W = SWITCH_LEFT - MARGIN_X - 10f; // 236 px

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final TextPaint titlePaint = Ui.text(Ui.MEDIUM, 18f);
        private final TextPaint subPaint = Ui.text(Ui.REGULAR, 12.5f);
        private final String title;
        private final ToggleListener listener;
        private final int touchSlop;

        private boolean on;
        private float switchT;
        private float pressT;
        private ValueAnimator switchAnim;
        private ValueAnimator pressAnim;

        private String rawSubtitle = "";
        private String fittedSubtitle = "";
        private String prevFittedSubtitle = "";
        private float subCrossT = 1f;
        private ValueAnimator subAnim;

        private float downX, downY;
        private boolean movedBeyondSlop;

        private int hairline, offTrack, onTrack, offBorder, thumbRim, pressedRowFill, subColor;

        AccessoryRow(Context c, CarAccessories.Descriptor desc, ToggleListener listener) {
            super(c);
            this.title = desc.name;
            this.listener = listener;
            this.touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
            this.rawSubtitle = desc.subtitle;
            this.fittedSubtitle = this.prevFittedSubtitle = Ui.fit(desc.subtitle, subPaint, SUBTITLE_MAX_W);
            setClickable(true);
            setSoundEffectsEnabled(false);
            setHapticFeedbackEnabled(false);
            setContentDescription(desc.name);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void bind(boolean nextOn, String nextSubtitle, boolean animate) {
            if (nextSubtitle != null && !nextSubtitle.equals(rawSubtitle)) {
                rawSubtitle = nextSubtitle;
                String nextFit = Ui.fit(nextSubtitle, subPaint, SUBTITLE_MAX_W);
                if (!nextFit.equals(fittedSubtitle)) {
                    if (subAnim != null) {
                        subAnim.cancel();
                        subAnim = null;
                    }
                    if (animate && isAttachedToWindow() && isShown()) {
                        prevFittedSubtitle = fittedSubtitle;
                        fittedSubtitle = nextFit;
                        subCrossT = 0f;
                        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f).setDuration(160L);
                        a.setInterpolator(Ui.OUT);
                        a.addUpdateListener(x -> {
                            subCrossT = (float) x.getAnimatedValue();
                            invalidate();
                        });
                        subAnim = a;
                        a.start();
                    } else {
                        prevFittedSubtitle = fittedSubtitle = nextFit;
                        subCrossT = 1f;
                        invalidate();
                    }
                }
            }
            setOn(nextOn, animate);
        }

        private void setOn(boolean nextOn, boolean animate) {
            if (on == nextOn && (switchAnim != null || switchT == (nextOn ? 1f : 0f))) {
                return;
            }
            on = nextOn;
            if (switchAnim != null) {
                switchAnim.cancel();
                switchAnim = null;
            }
            float target = nextOn ? 1f : 0f;
            if (animate && isAttachedToWindow() && isShown()) {
                ValueAnimator a = ValueAnimator.ofFloat(switchT, target).setDuration(180L);
                a.setInterpolator(Ui.OUT);
                a.addUpdateListener(x -> {
                    switchT = (float) x.getAnimatedValue();
                    invalidate();
                });
                switchAnim = a;
                a.start();
            } else {
                switchT = target;
                invalidate();
            }
        }

        private void animatePress(boolean pressed) {
            if (pressAnim != null) {
                pressAnim.cancel();
                pressAnim = null;
            }
            float target = pressed ? 1f : 0f;
            if (!isAttachedToWindow() || !isShown()) {
                pressT = target;
                invalidate();
                return;
            }
            ValueAnimator a = ValueAnimator.ofFloat(pressT, target).setDuration(pressed ? 90L : 140L);
            a.setInterpolator(Ui.OUT);
            a.addUpdateListener(x -> {
                pressT = (float) x.getAnimatedValue();
                invalidate();
            });
            pressAnim = a;
            a.start();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    downY = e.getY();
                    movedBeyondSlop = false;
                    setPressed(true);
                    animatePress(true);
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (!movedBeyondSlop) {
                        float dx = Math.abs(e.getX() - downX);
                        float dy = Math.abs(e.getY() - downY);
                        if (dx > touchSlop || dy > touchSlop
                                || e.getX() < -8f || e.getX() > getWidth() + 8f
                                || e.getY() < -8f || e.getY() > getHeight() + 8f) {
                            movedBeyondSlop = true;
                            setPressed(false);
                            animatePress(false);
                        }
                    }
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    movedBeyondSlop = true;
                    setPressed(false);
                    animatePress(false);
                    return true;

                case MotionEvent.ACTION_UP: {
                    boolean validTap = isPressed() && !movedBeyondSlop
                            && e.getX() >= -8f && e.getX() <= getWidth() + 8f
                            && e.getY() >= -8f && e.getY() <= getHeight() + 8f;
                    setPressed(false);
                    animatePress(false);
                    if (validTap) {
                        boolean next = !on;
                        setOn(next, true);
                        if (listener != null) listener.onToggle(next);
                        performClick();
                    }
                    return true;
                }
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        @Override protected void onDetachedFromWindow() {
            if (switchAnim != null) { switchAnim.cancel(); switchAnim = null; }
            if (pressAnim != null) { pressAnim.cancel(); pressAnim = null; }
            if (subAnim != null) { subAnim.cancel(); subAnim = null; }
            switchT = on ? 1f : 0f;
            pressT = 0f;
            subCrossT = 1f;
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme t) {
            hairline = t.hairline;
            titlePaint.setColor(t.ink);
            subColor = t.ink3;
            subPaint.setColor(subColor);
            offTrack = t.night ? 0x29FFFFFF : 0x26787880;
            offBorder = t.hairline;
            onTrack = t.accent;
            thumbRim = 0x1E000000;
            pressedRowFill = t.night ? 0x10FFFFFF : 0x0C000000;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            if (pressT > 0.01f) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Theme.alpha(pressedRowFill, pressT));
                rect.set(8f, 3f, getWidth() - 8f, getHeight() - 3f);
                c.drawRoundRect(rect, 14f, 14f, paint);
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(hairline);
            c.drawRect(MARGIN_X, 0f, RIGHT_X, 1f, paint);

            c.drawText(title, MARGIN_X, 29f, titlePaint);
            if (subCrossT >= 1f) {
                subPaint.setColor(subColor);
                c.drawText(fittedSubtitle, MARGIN_X, 49f, subPaint);
            } else {
                float outA = Ui.clamp(1f - subCrossT * 2.1f, 0f, 1f);
                float inA = Ui.clamp((subCrossT - 0.15f) / 0.85f, 0f, 1f);
                if (outA > 0.01f) {
                    subPaint.setColor(Theme.alpha(subColor, outA));
                    c.drawText(prevFittedSubtitle, MARGIN_X, 49f - 4f * subCrossT, subPaint);
                }
                if (inA > 0.01f) {
                    subPaint.setColor(Theme.alpha(subColor, inA));
                    c.drawText(fittedSubtitle, MARGIN_X, 49f + 4f * (1f - subCrossT), subPaint);
                }
            }

            // Animated pill switch
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Ui.lerpColor(offTrack, onTrack, switchT));
            rect.set(SWITCH_LEFT, SWITCH_TOP, RIGHT_X, SWITCH_TOP + SWITCH_H);
            c.drawRoundRect(rect, SWITCH_R, SWITCH_R, paint);

            if (switchT < 0.99f) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1f);
                paint.setColor(Theme.alpha(offBorder, 1f - switchT));
                rect.set(SWITCH_LEFT + 0.5f, SWITCH_TOP + 0.5f,
                        RIGHT_X - 0.5f, SWITCH_TOP + SWITCH_H - 0.5f);
                c.drawRoundRect(rect, SWITCH_R - 0.5f, SWITCH_R - 0.5f, paint);
            }

            float travel = SWITCH_W - THUMB_PAD * 2f - THUMB_D; // 20 px
            float stretch = 3f * pressT;
            float thumbLeft = SWITCH_LEFT + THUMB_PAD + travel * switchT - stretch * switchT;
            float thumbRight = thumbLeft + THUMB_D + stretch;
            float thumbTop = SWITCH_TOP + THUMB_PAD;
            float thumbBottom = thumbTop + THUMB_D;
            float thumbRad = THUMB_D * 0.5f;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFFFFFFF);
            rect.set(thumbLeft, thumbTop, thumbRight, thumbBottom);
            c.drawRoundRect(rect, thumbRad, thumbRad, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(thumbRim);
            rect.set(thumbLeft + 0.5f, thumbTop + 0.5f, thumbRight - 0.5f, thumbBottom - 0.5f);
            c.drawRoundRect(rect, thumbRad - 0.5f, thumbRad - 0.5f, paint);
        }
    }

    // =========================================================================
    // Expandable Accessory Configuration Sub-Panel
    // =========================================================================

    private static final class ConfigSubPanel extends FrameLayout implements Theme.Themed {
        interface MountListener { void onMountSelected(CarAccessories.Mount mount); }
        interface LightListener { void onLightModeSelected(CarAccessories.LightMode mode); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF noteRect = new RectF();
        private final TextPaint labelPaint = Ui.text(Ui.MEDIUM, 16f);
        private final TextPaint hintPaint = Ui.text(Ui.REGULAR, 12.5f);
        private final TextPaint notePaint = Ui.text(Ui.MEDIUM, 12.5f);

        private final CarAccessories.Descriptor desc;
        private final ScrollSafeSegmentBar mountBar;
        private final ScrollSafeSegmentBar lightBar;

        private final boolean hasMountRow;
        private final boolean stackMountRow;
        private final boolean hasLightRow;
        private final boolean showPendingNote;
        private final int mountLabelY;
        private final int lightLabelY;
        private final int noteTopY;
        private final int totalH;
        private final String fittedPendingNote;
        private final float noteBaselineDy;

        private String activeHint = "";
        private String prevHint = "";
        private float hintCrossT = 1f;
        private ValueAnimator hintAnim;

        private int hairline, hintColor, noteFill, noteBorder, noteDot, noteInk;

        ConfigSubPanel(Context c, CarAccessories.Descriptor desc,
                       MountListener mountListener, LightListener lightListener) {
            super(c);
            this.desc = desc;
            setWillNotDraw(false);
            setClipChildren(false);
            hintPaint.setTextAlign(Paint.Align.RIGHT);
            Paint.FontMetrics nfm = notePaint.getFontMetrics();
            noteBaselineDy = -(nfm.ascent + nfm.descent) / 2f;

            int y = 10;

            List<CarAccessories.Mount> mounts = desc.supportedMounts;
            hasMountRow = mounts.size() > 1;
            stackMountRow = mounts.size() > 2;
            if (hasMountRow) {
                String[] mLabels = new String[mounts.size()];
                for (int i = 0; i < mounts.size(); i++) mLabels[i] = mounts.get(i).label;
                if (stackMountRow) {
                    mountLabelY = y + 15;
                    mountBar = Ui.place(this, new ScrollSafeSegmentBar(c, mLabels, idx -> {
                        if (idx >= 0 && idx < mounts.size()) mountListener.onMountSelected(mounts.get(idx));
                    }), MARGIN_X, y + 22, CONTENT_W, 38);
                    y += 22 + 38 + 10;
                } else {
                    mountLabelY = y + 25;
                    mountBar = Ui.place(this, new ScrollSafeSegmentBar(c, mLabels, idx -> {
                        if (idx >= 0 && idx < mounts.size()) mountListener.onMountSelected(mounts.get(idx));
                    }), CARD_W - MARGIN_X - 196, y, 196, 38);
                    y += 38 + 12;
                }
                mountBar.setContentDescription(desc.name + " mount position");
            } else {
                mountLabelY = 0;
                mountBar = null;
            }

            List<CarAccessories.LightMode> modes = desc.uiLightModes;
            hasLightRow = desc.isLighting() && !modes.isEmpty();
            if (hasLightRow) {
                lightLabelY = y + 14;
                String[] lLabels = new String[modes.size()];
                for (int i = 0; i < modes.size(); i++) lLabels[i] = modes.get(i).label;
                lightBar = Ui.place(this, new ScrollSafeSegmentBar(c, lLabels, idx -> {
                    if (idx >= 0 && idx < modes.size()) lightListener.onLightModeSelected(modes.get(idx));
                }), MARGIN_X, y + 22, CONTENT_W, 38);
                lightBar.setContentDescription(desc.name + " illumination mode");
                activeHint = prevHint = desc.defaultLightMode.hint;
                y += 22 + 38 + 10;
            } else {
                lightLabelY = 0;
                lightBar = null;
            }

            showPendingNote = !desc.modelReady;
            if (showPendingNote) {
                noteTopY = y;
                fittedPendingNote = Ui.fit("3D model pending \u00b7 Ready for stage", notePaint, CONTENT_W - 32f);
                y += 28 + 10;
            } else {
                noteTopY = 0;
                fittedPendingNote = "";
            }

            totalH = y;
        }

        int fullHeight() {
            return totalH;
        }

        void bind(CarAccessories.Mount mount, CarAccessories.LightMode mode, boolean animate) {
            if (mountBar != null) {
                int mIdx = desc.supportedMounts.indexOf(mount);
                mountBar.select(mIdx >= 0 ? mIdx : 0, animate);
            }
            if (lightBar != null) {
                int lIdx = desc.uiLightModes.indexOf(mode);
                if (lIdx < 0 && mode == CarAccessories.LightMode.HIGH_BEAM) {
                    lIdx = desc.uiLightModes.indexOf(CarAccessories.LightMode.WITH_HEADLIGHTS);
                }
                lightBar.select(lIdx >= 0 ? lIdx : 0, animate);
                setHint(mode != null ? mode.hint : "", animate);
            }
        }

        private void setHint(String next, boolean animate) {
            if (next.equals(activeHint)) return;
            if (hintAnim != null) {
                hintAnim.cancel();
                hintAnim = null;
            }
            if (animate && isAttachedToWindow() && isShown()) {
                prevHint = activeHint;
                activeHint = next;
                hintCrossT = 0f;
                ValueAnimator a = ValueAnimator.ofFloat(0f, 1f).setDuration(160L);
                a.setInterpolator(Ui.OUT);
                a.addUpdateListener(x -> {
                    hintCrossT = (float) x.getAnimatedValue();
                    invalidate();
                });
                hintAnim = a;
                a.start();
            } else {
                prevHint = activeHint = next;
                hintCrossT = 1f;
                invalidate();
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (hintAnim != null) {
                hintAnim.cancel();
                hintAnim = null;
            }
            hintCrossT = 1f;
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme t) {
            hairline = t.hairline;
            labelPaint.setColor(t.ink);
            hintColor = t.ink3;
            hintPaint.setColor(hintColor);
            noteFill = t.surface2;
            noteBorder = t.hairline;
            noteDot = Theme.alpha(t.amber, t.night ? 0.90f : 0.85f);
            noteInk = t.ink2;
            notePaint.setColor(noteInk);
            if (mountBar != null) mountBar.applyTheme(t);
            if (lightBar != null) lightBar.applyTheme(t);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(hairline);
            c.drawRect(MARGIN_X, 0f, RIGHT_X, 1f, paint);

            if (hasMountRow) {
                c.drawText("Mount", MARGIN_X, mountLabelY, labelPaint);
            }
            if (hasLightRow) {
                c.drawText("Illumination", MARGIN_X, lightLabelY, labelPaint);
                if (hintCrossT >= 1f) {
                    hintPaint.setColor(hintColor);
                    c.drawText(activeHint, RIGHT_X, lightLabelY, hintPaint);
                } else {
                    float outA = Ui.clamp(1f - hintCrossT * 2.1f, 0f, 1f);
                    float inA = Ui.clamp((hintCrossT - 0.15f) / 0.85f, 0f, 1f);
                    if (outA > 0.01f) {
                        hintPaint.setColor(Theme.alpha(hintColor, outA));
                        c.drawText(prevHint, RIGHT_X, lightLabelY - 4f * hintCrossT, hintPaint);
                    }
                    if (inA > 0.01f) {
                        hintPaint.setColor(Theme.alpha(hintColor, inA));
                        c.drawText(activeHint, RIGHT_X, lightLabelY + 4f * (1f - hintCrossT), hintPaint);
                    }
                }
            }
            if (showPendingNote) {
                float top = noteTopY;
                float bot = top + 28f;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(noteFill);
                noteRect.set(MARGIN_X, top, RIGHT_X, bot);
                c.drawRoundRect(noteRect, 10f, 10f, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1f);
                paint.setColor(noteBorder);
                noteRect.set(MARGIN_X + 0.5f, top + 0.5f, RIGHT_X - 0.5f, bot - 0.5f);
                c.drawRoundRect(noteRect, 9.5f, 9.5f, paint);

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(noteDot);
                float cy = (top + bot) * 0.5f;
                c.drawCircle(MARGIN_X + 12f, cy, 3f, paint);
                c.drawText(fittedPendingNote, MARGIN_X + 22f, cy + noteBaselineDy, notePaint);
            }
        }
    }

    // =========================================================================
    // Scroll-Safe Animated Segmented Control matching SettingsSheetView.SegmentBar
    // =========================================================================

    private static final class ScrollSafeSegmentBar extends View implements Theme.Themed {
        interface SelectListener { void onSelect(int index); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = Ui.text(Ui.BOLD, 14f);
        private final RectF r = new RectF();
        private final String[] labels;
        private final SelectListener listener;
        private final int touchSlop;

        private int selected;
        private float indicatorPos;
        private float baselineDy;
        private ValueAnimator anim;
        private float downX, downY;
        private boolean movedBeyondSlop;

        private int trackFill, hairline, activeFill, activeStroke, activeInk, idleInk;

        ScrollSafeSegmentBar(Context c, String[] labels, SelectListener listener) {
            super(c);
            this.labels = labels;
            this.listener = listener;
            this.touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
            text.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = text.getFontMetrics();
            baselineDy = -(fm.ascent + fm.descent) / 2f;
            setClickable(true);
            setSoundEffectsEnabled(false);
            setHapticFeedbackEnabled(false);
            applyTheme(Theme.DAY);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void select(int index, boolean animate) {
            setIndex(index, false, animate);
        }

        private void setIndex(int idx, boolean notify, boolean animate) {
            if (idx < 0 || idx >= labels.length) return;
            boolean changed = selected != idx;
            selected = idx;
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            if (animate && isAttachedToWindow() && isShown()) {
                ValueAnimator a = ValueAnimator.ofFloat(indicatorPos, idx).setDuration(180L);
                a.setInterpolator(Ui.OUT);
                a.addUpdateListener(v -> {
                    indicatorPos = (float) v.getAnimatedValue();
                    invalidate();
                });
                anim = a;
                a.start();
            } else {
                indicatorPos = idx;
                invalidate();
            }
            if (changed && notify && listener != null) {
                listener.onSelect(idx);
            }
        }

        @Override public void applyTheme(Theme t) {
            trackFill = t.surface2;
            hairline = t.hairline;
            activeFill = t.accentSoft;
            activeStroke = Theme.alpha(t.accent, t.night ? 0.55f : 0.40f);
            activeInk = t.accent;
            idleInk = t.ink2;
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    downY = e.getY();
                    movedBeyondSlop = false;
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (!movedBeyondSlop) {
                        if (Math.abs(e.getX() - downX) > touchSlop
                                || Math.abs(e.getY() - downY) > touchSlop) {
                            movedBeyondSlop = true;
                        }
                    }
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    movedBeyondSlop = true;
                    return true;

                case MotionEvent.ACTION_UP:
                    if (!movedBeyondSlop && getWidth() > 0) {
                        float x = e.getX(), y = e.getY();
                        if (x >= 0f && x <= getWidth() && y >= -8f && y <= getHeight() + 8f) {
                            int idx = Math.max(0, Math.min(labels.length - 1,
                                    (int) (x * labels.length / getWidth())));
                            setIndex(idx, true, true);
                            performClick();
                        }
                    }
                    return true;
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        @Override protected void onDetachedFromWindow() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            indicatorPos = selected;
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(trackFill);
            r.set(0f, 0f, w, h);
            c.drawRoundRect(r, 12f, 12f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(hairline);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, 11.5f, 11.5f, paint);

            float segW = w / (float) labels.length;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(hairline);
            for (int i = 1; i < labels.length; i++) {
                if (Math.abs(indicatorPos - (i - 1)) < 0.45f || Math.abs(indicatorPos - i) < 0.45f) continue;
                float x = i * segW;
                c.drawRect(x - 0.5f, 9f, x + 0.5f, h - 9f, paint);
            }

            float pillL = indicatorPos * segW + 3f;
            float pillR = (indicatorPos + 1f) * segW - 3f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(activeFill);
            r.set(pillL, 3f, pillR, h - 3f);
            c.drawRoundRect(r, 9.5f, 9.5f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(activeStroke);
            r.set(pillL + 0.5f, 3.5f, pillR - 0.5f, h - 3.5f);
            c.drawRoundRect(r, 9f, 9f, paint);

            float base = h * 0.5f + baselineDy;
            for (int i = 0; i < labels.length; i++) {
                float activeWeight = Ui.clamp(1f - Math.abs(indicatorPos - i), 0f, 1f);
                text.setColor(Ui.lerpColor(idleInk, activeInk, activeWeight));
                c.drawText(labels[i], (i + 0.5f) * segW, base, text);
            }
        }
    }
}
