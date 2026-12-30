package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/**
 * Native head-unit audio mixing card for {@link SettingsSheetView}: A/B DSP profile switcher,
 * 10-band digital graphic EQ ({@link DspEqController}), collapsible hardware tone (FM) preset
 * cycler + 3-band EQ curve, loudness toggle, and 2D balance/fader sound stage pad. Width is fixed
 * to 332 px to match every other card in Settings.
 */
final class SoundSettingsCard extends FrameLayout implements Theme.Themed {
    private static final int CARD_W = 332;
    private static final int ROW_H = 54;
    private static final int PROFILE_BAR_W = 294;
    private static final int PROFILE_BAR_H = 44;
    private static final int TEN_BAND_W = 308;
    private static final int TEN_BAND_H = 144;
    private static final int EQ_CURVE_W = 308;
    private static final int EQ_CURVE_H = 118;
    private static final int STAGE_W = 308;
    private static final int STAGE_H = 172;

    private static final int PROFILE_BAR_Y = 38;
    private static final int TEN_BAND_Y = PROFILE_BAR_Y + PROFILE_BAR_H + 10;
    private static final int DSP_NOTE_Y = TEN_BAND_Y + TEN_BAND_H + 16;
    private static final int HW_TONE_Y = TEN_BAND_Y + TEN_BAND_H + 26;
    private static final int HW_TONE_PANEL_Y = HW_TONE_Y + ROW_H;
    private static final int HW_TONE_EXTRA_H = ROW_H + EQ_CURVE_H + 12;
    private static final int BASE_LOUDNESS_Y = HW_TONE_Y + ROW_H;
    private static final int BASE_STABILIZER_Y = BASE_LOUDNESS_Y + ROW_H;
    private static final int BASE_STAGE_HEADER_Y = BASE_STABILIZER_Y + ROW_H;
    private static final int BASE_STAGE_Y = BASE_STAGE_HEADER_Y + ROW_H;
    private static final int BASE_CARD_H = BASE_STAGE_Y + STAGE_H + 16;

    private static final long INTERACTION_HOLD_MS = 600L;
    private static final long HW_TONE_EXPAND_MS = 220L;
    private static final String DSP_NOTE_TEXT = "10-band DSP for Android Auto & media";

    private final CardDrawable card = new CardDrawable(22);
    private final Paint dividerPaint = new Paint();
    private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f);
    private final TextPaint dspNote = Ui.text(Ui.REGULAR, 10.5f);
    private final TextPaint rowLabel = Ui.text(Ui.MEDIUM, 18);
    private final String fittedDspNote;

    private final SettingsSheetView.SegmentBar profileBar;
    private final TenBandEqView tenBandEq;
    private final HwToneHeaderRow hwToneHeader;
    private final FrameLayout hwTonePanel;
    private final EqRow eqRow;
    private final EqCurveView eqCurve;
    private final ToggleRow loudnessRow;
    private final ToggleRow stabilizerRow;
    private final Btn centerBtn;
    private final SoundStageView stageView;

    private Theme theme = Theme.DAY;
    private int hairlineColor;
    private boolean binding;
    private boolean stageCentered = true;
    private boolean snapshotApplied;
    private boolean hwToneExpanded;
    private float hwToneExpandT;
    private int hwToneExtraPx;
    private ValueAnimator hwToneAnim;
    private Runnable heightListener;
    private long lastEqInteractionMs;
    private long lastStageInteractionMs;
    private ContentObserver settingsObserver;
    private final Runnable observerRefresh = () -> {
        if (isAttachedToWindow() && isShown()) refresh();
    };

    SoundSettingsCard(Context c) {
        super(c);
        setWillNotDraw(false);
        setClipChildren(false);
        fittedDspNote = Ui.fit(DSP_NOTE_TEXT, dspNote, 294f);

        profileBar = Ui.place(this, new SettingsSheetView.SegmentBar(c, DspEqController.PROFILE_LABELS,
                this::onProfileSelected), 19, PROFILE_BAR_Y, PROFILE_BAR_W, PROFILE_BAR_H);
        profileBar.setContentDescription("10-band DSP EQ profile");
        profileBar.select(DspEqController.profile(c));

        tenBandEq = Ui.place(this, new TenBandEqView(c, this::onTenBandChanged),
                (CARD_W - TEN_BAND_W) / 2, TEN_BAND_Y, TEN_BAND_W, TEN_BAND_H);
        tenBandEq.setProfileAndBands(DspEqController.profile(c), DspEqController.activeBands(c), false, -1);

        hwToneHeader = Ui.place(this, new HwToneHeaderRow(c, () -> setHwToneExpanded(!hwToneExpanded, true)),
                0, HW_TONE_Y, CARD_W, ROW_H);

        hwTonePanel = new FrameLayout(c);
        hwTonePanel.setVisibility(GONE);
        hwTonePanel.setAlpha(0f);
        Ui.place(this, hwTonePanel, 0, HW_TONE_PANEL_Y, CARD_W, 0);

        eqRow = Ui.place(hwTonePanel, new EqRow(c, preset -> {
            lastEqInteractionMs = SystemClock.uptimeMillis();
            Context ctx = getContext();
            HeadUnitSettings.setEqPreset(ctx, preset);
            int[] bands = HeadUnitSettings.presetBands(ctx, preset);
            if (preset == HeadUnitSettings.EQ_USER) {
                HeadUnitSettings.setBass(ctx, bands[HeadUnitSettings.BAND_BASS]);
                HeadUnitSettings.setMid(ctx, bands[HeadUnitSettings.BAND_MID]);
                HeadUnitSettings.setTreble(ctx, bands[HeadUnitSettings.BAND_TREBLE]);
            }
            hwToneHeader.setPreset(preset);
            updateEqCurve(bands[0], bands[1], bands[2], true);
        }), 0, 0, CARD_W, ROW_H);

        eqCurve = Ui.place(hwTonePanel, new EqCurveView(c, (bandIndex, value, allBands) -> {
            if (binding) return;
            lastEqInteractionMs = SystemClock.uptimeMillis();
            Context ctx = getContext();
            if (eqRow.preset() != HeadUnitSettings.EQ_USER) {
                eqRow.setPreset(HeadUnitSettings.EQ_USER);
                hwToneHeader.setPreset(HeadUnitSettings.EQ_USER);
                HeadUnitSettings.setUserBands(ctx, allBands[0], allBands[1], allBands[2]);
            } else {
                HeadUnitSettings.setUserBand(ctx, bandIndex, value);
            }
        }), (CARD_W - EQ_CURVE_W) / 2, ROW_H, EQ_CURVE_W, EQ_CURVE_H);

        loudnessRow = Ui.place(this, new ToggleRow(c, "Loudness", on -> {
            if (binding) return;
            lastEqInteractionMs = SystemClock.uptimeMillis();
            HeadUnitSettings.setLoudness(getContext(), on);
        }), 0, BASE_LOUDNESS_Y, CARD_W, ROW_H);

        stabilizerRow = Ui.place(this, new ToggleRow(c, "Stabilize volume knob", on -> {
            if (binding) return;
            HeadUnitSettings.setKnobStabilizer(getContext(), on);
        }), 0, BASE_STABILIZER_Y, CARD_W, ROW_H);

        centerBtn = Ui.place(this, new Btn(c).label("Center", Ui.text(Ui.BOLD, 14f)).radius(-1f),
                313 - 82, BASE_STAGE_HEADER_Y + (ROW_H - 34) / 2, 82, 34);
        centerBtn.setContentDescription("Center sound stage");
        centerBtn.skin((b, th) -> {
            if (stageCentered) {
                b.colors(th.fill, th.fill, th.ink3).stroke(0, 0f);
            } else {
                b.colors(th.accentSoft, Theme.alpha(th.accent, th.night ? 0.38f : 0.28f), th.accent)
                        .stroke(Theme.alpha(th.accent, th.night ? 0.55f : 0.40f), 1f);
            }
        });
        centerBtn.setOnClickListener(v -> resetStageToCenter());

        stageView = Ui.place(this, new SoundStageView(c, (bal, fad, balChanged, fadChanged) -> {
            if (binding) return;
            lastStageInteractionMs = SystemClock.uptimeMillis();
            Context ctx = getContext();
            if (balChanged) HeadUnitSettings.setBalance(ctx, bal);
            if (fadChanged) HeadUnitSettings.setFader(ctx, fad);
            syncCenterButton(bal, fad);
        }), (CARD_W - STAGE_W) / 2, BASE_STAGE_Y, STAGE_W, STAGE_H);

        applyTheme(Theme.DAY);
    }

    void onHeightChanged(Runnable listener) {
        heightListener = listener;
    }

    /** Total height of this card in pixels, matching {@link SettingsSheetView}'s 332 px card grid. */
    int cardHeight() {
        return BASE_CARD_H + hwToneExtraPx;
    }

    private void setHwToneExpanded(boolean expanded, boolean animate) {
        if (hwToneExpanded == expanded) return;
        hwToneExpanded = expanded;
        if (hwToneAnim != null) {
            hwToneAnim.cancel();
            hwToneAnim = null;
        }
        boolean doAnim = animate && isAttachedToWindow() && isShown();
        if (!doAnim) {
            hwToneExpandT = expanded ? 1f : 0f;
            applyHwToneLayout();
            if (heightListener != null) heightListener.run();
            return;
        }
        if (expanded && hwTonePanel.getVisibility() != VISIBLE) {
            hwTonePanel.setVisibility(VISIBLE);
            hwTonePanel.setAlpha(hwToneExpandT);
        }
        ValueAnimator a = ValueAnimator.ofFloat(hwToneExpandT, expanded ? 1f : 0f);
        a.setDuration(expanded ? HW_TONE_EXPAND_MS : Ui.DUR_EXIT);
        a.setInterpolator(Ui.OUT);
        a.addUpdateListener(anim -> {
            hwToneExpandT = (float) anim.getAnimatedValue();
            applyHwToneLayout();
            if (heightListener != null) heightListener.run();
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean canceled;
            @Override public void onAnimationCancel(android.animation.Animator animation) {
                canceled = true;
            }
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (hwToneAnim == animation) hwToneAnim = null;
                if (!canceled) {
                    hwToneExpandT = hwToneExpanded ? 1f : 0f;
                    applyHwToneLayout();
                    if (heightListener != null) heightListener.run();
                }
            }
        });
        hwToneAnim = a;
        a.start();
    }

    private void applyHwToneLayout() {
        int extra = Math.round(HW_TONE_EXTRA_H * hwToneExpandT);
        hwToneExtraPx = extra;
        hwToneHeader.setExpandProgress(hwToneExpandT);
        if (extra <= 0 && !hwToneExpanded) {
            hwTonePanel.setVisibility(GONE);
            hwTonePanel.setAlpha(0f);
            Ui.move(hwTonePanel, 0, HW_TONE_PANEL_Y, CARD_W, 0);
        } else {
            if (hwTonePanel.getVisibility() != VISIBLE) hwTonePanel.setVisibility(VISIBLE);
            Ui.move(hwTonePanel, 0, HW_TONE_PANEL_Y, CARD_W, Math.max(1, extra));
            hwTonePanel.setAlpha(hwToneExpandT);
        }
        Ui.move(loudnessRow, 0, BASE_LOUDNESS_Y + extra, CARD_W, ROW_H);
        Ui.move(stabilizerRow, 0, BASE_STABILIZER_Y + extra, CARD_W, ROW_H);
        Ui.move(centerBtn, 313 - 82, BASE_STAGE_HEADER_Y + extra + (ROW_H - 34) / 2, 82, 34);
        Ui.move(stageView, (CARD_W - STAGE_W) / 2, BASE_STAGE_Y + extra, STAGE_W, STAGE_H);
        invalidate();
    }

    private void onProfileSelected(int idx) {
        if (binding) return;
        lastEqInteractionMs = SystemClock.uptimeMillis();
        Context ctx = getContext();
        DspEqController.selectProfile(ctx, idx);
        if (tenBandEq != null) {
            tenBandEq.setProfileAndBands(idx, DspEqController.activeBands(ctx), true, -1);
        }
        if (idx != DspEqController.PROFILE_CUSTOM) {
            if (eqRow != null) eqRow.setPreset(HeadUnitSettings.EQ_FLAT);
            if (hwToneHeader != null) hwToneHeader.setPreset(HeadUnitSettings.EQ_FLAT);
            updateEqCurve(HeadUnitSettings.TONE_CENTER, HeadUnitSettings.TONE_CENTER,
                    HeadUnitSettings.TONE_CENTER, true);
        }
    }

    private void onTenBandChanged(int bandIndex, int db) {
        if (binding) return;
        lastEqInteractionMs = SystemClock.uptimeMillis();
        Context ctx = getContext();
        boolean switched = DspEqController.profile(ctx) != DspEqController.PROFILE_CUSTOM;
        DspEqController.setCustomBand(ctx, bandIndex, db);
        if (switched) {
            if (profileBar != null) profileBar.select(DspEqController.PROFILE_CUSTOM);
            if (tenBandEq != null) {
                tenBandEq.setProfileAndBands(DspEqController.PROFILE_CUSTOM,
                        DspEqController.activeBands(ctx), true, bandIndex);
            }
        }
    }

    private void updateEqCurve(int bass, int mid, int treble, boolean animate) {
        if (eqCurve != null) eqCurve.setBands(bass, mid, treble, animate);
    }

    private void resetStageToCenter() {
        if (stageCentered) return;
        lastStageInteractionMs = SystemClock.uptimeMillis();
        int b = HeadUnitSettings.BALANCE_CENTER;
        int f = HeadUnitSettings.FADER_CENTER;
        if (stageView != null) stageView.setStage(b, f, true);
        syncCenterButton(b, f);
        HeadUnitSettings.setBalanceFader(getContext(), b, f);
    }

    private void syncCenterButton(int balance, int fader) {
        boolean centered = balance == HeadUnitSettings.BALANCE_CENTER
                && fader == HeadUnitSettings.FADER_CENTER;
        if (stageCentered == centered) return;
        stageCentered = centered;
        centerBtn.setEnabled(!centered);
        centerBtn.setClickable(!centered);
        centerBtn.applyTheme(theme);
    }

    /** Re-reads all audio settings off the main thread and updates the card controls when ready. */
    void refresh() {
        HeadUnitSettings.readSoundSnapshotAsync(getContext(), this::applySnapshot);
    }

    private void applySnapshot(HeadUnitSettings.SoundSnapshot snap) {
        if (snap == null) return;
        boolean animate = snapshotApplied && isAttachedToWindow() && isShown();
        snapshotApplied = true;
        binding = true;
        try {
            long now = SystemClock.uptimeMillis();
            boolean dspBusy = tenBandEq.dragging()
                    || (lastEqInteractionMs != 0 && now - lastEqInteractionMs < INTERACTION_HOLD_MS);
            if (!dspBusy) {
                Context ctx = getContext();
                int prof = DspEqController.profile(ctx);
                profileBar.select(prof);
                tenBandEq.setProfileAndBands(prof, DspEqController.activeBands(ctx), animate, -1);
            }

            boolean eqBusy = eqCurve.dragging()
                    || (lastEqInteractionMs != 0 && now - lastEqInteractionMs < INTERACTION_HOLD_MS);
            if (!eqBusy) {
                hwToneHeader.setPreset(snap.eqPreset);
                eqRow.setPreset(snap.eqPreset);
                eqCurve.setBands(snap.eqBands[0], snap.eqBands[1], snap.eqBands[2], animate);
                loudnessRow.set(snap.loudness);
            }

            stabilizerRow.set(snap.knobStabilizer);

            boolean stageBusy = stageView.dragging()
                    || (lastStageInteractionMs != 0 && now - lastStageInteractionMs < INTERACTION_HOLD_MS);
            if (!stageBusy) {
                stageView.setStage(snap.balance, snap.fader, animate);
                syncCenterButton(snap.balance, snap.fader);
            }
        } finally {
            binding = false;
        }
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (settingsObserver == null) {
            settingsObserver = HeadUnitSettings.observe(getContext(), () -> {
                removeCallbacks(observerRefresh);
                postDelayed(observerRefresh, 60L);
            });
        }
        if (isShown()) refresh();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(observerRefresh);
        HeadUnitSettings.unobserve(getContext(), settingsObserver);
        settingsObserver = null;
        if (hwToneAnim != null) {
            hwToneAnim.cancel();
            hwToneAnim = null;
            hwToneExpandT = hwToneExpanded ? 1f : 0f;
            applyHwToneLayout();
        }
        tenBandEq.cancelAnimation();
        eqCurve.cancelAnimation();
        stageView.cancelAnimation();
        super.onDetachedFromWindow();
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        card.theme(t);
        hairlineColor = t.hairline;
        eyebrow.setColor(t.ink3);
        dspNote.setColor(t.ink3);
        rowLabel.setColor(t.ink);
        profileBar.applyTheme(t);
        tenBandEq.applyTheme(t);
        hwToneHeader.applyTheme(t);
        eqRow.applyTheme(t);
        eqCurve.applyTheme(t);
        loudnessRow.applyTheme(t);
        stabilizerRow.applyTheme(t);
        centerBtn.applyTheme(t);
        stageView.applyTheme(t);
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        card.setBounds(0, 0, w, h);
    }

    @Override protected void onDraw(Canvas c) {
        card.draw(c);
        c.drawText("SOUND & MIXER", 19, 27, eyebrow);
        c.drawText(fittedDspNote, 19, DSP_NOTE_Y, dspNote);
        dividerPaint.setColor(hairlineColor);
        int stageHeaderY = BASE_STAGE_HEADER_Y + hwToneExtraPx;
        c.drawRect(19, stageHeaderY, 313, stageHeaderY + 1, dividerPaint);
        c.drawText("Sound stage", 19, stageHeaderY + ROW_H / 2f + 6.5f, rowLabel);
    }

    // -------------------------------------------------------------------------
    // Card row & pad views (self-contained, zero allocations in onDraw)
    // -------------------------------------------------------------------------

    enum PadMove { PENDING, LOCK_HORIZONTAL, YIELD_VERTICAL, DRAGGING, IGNORED }
    enum PadUp { TAP, END_DRAG, IGNORED }

    /**
     * Touch disambiguation for 2D / vertical-axis controls inside {@link BounceScrollView}:
     * never mutates or disallows intercept on {@code ACTION_DOWN}, captures vertical knob drags
     * only after a brief hold near the handle (or immediately on horizontal scrub), yields
     * cleanly on vertical scroll swipes, and treats within-slop lifts as taps.
     */
    static final class PadTouchGate {
        static final long HOLD_CAPTURE_MS = 120L;

        private final int touchSlop;
        boolean touchActive;
        boolean dragging;
        boolean holdCaptured;
        float downX;
        float downY;

        PadTouchGate(int touchSlop) {
            this.touchSlop = Math.max(0, touchSlop);
        }

        boolean onDown(float x, float y, boolean inBounds) {
            touchActive = inBounds;
            dragging = false;
            holdCaptured = false;
            downX = x;
            downY = y;
            return inBounds;
        }

        boolean triggerHoldCapture() {
            if (!touchActive || dragging) return false;
            holdCaptured = true;
            dragging = true;
            return true;
        }

        PadMove onMove(float x, float y) {
            if (!touchActive) return PadMove.IGNORED;
            if (dragging) return PadMove.DRAGGING;
            float adx = Math.abs(x - downX);
            float ady = Math.abs(y - downY);
            if (adx > touchSlop && adx > ady * SliderView.HORIZONTAL_BIAS) {
                dragging = true;
                holdCaptured = false;
                return PadMove.LOCK_HORIZONTAL;
            }
            if (ady > touchSlop) {
                touchActive = false;
                dragging = false;
                holdCaptured = false;
                return PadMove.YIELD_VERTICAL;
            }
            return PadMove.PENDING;
        }

        PadUp onUp(float x, float y) {
            if (!touchActive) return PadUp.IGNORED;
            boolean wasDragging = dragging;
            boolean tap = !wasDragging
                    && Math.abs(x - downX) <= touchSlop
                    && Math.abs(y - downY) <= touchSlop;
            reset();
            if (wasDragging) return PadUp.END_DRAG;
            return tap ? PadUp.TAP : PadUp.IGNORED;
        }

        void reset() {
            touchActive = false;
            dragging = false;
            holdCaptured = false;
        }
    }

    private static final class HwToneHeaderRow extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint chevronPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 18);
        private final TextPaint summary = Ui.text(Ui.MEDIUM, 16);
        private final Path chevronPath = new Path();
        private final BounceScrollView.TapGuard tapGuard;
        private int preset = HeadUnitSettings.EQ_FLAT;
        private float expandProgress;
        private int hairline, summaryColor, accentColor, chevronColor;

        HwToneHeaderRow(Context c, Runnable onToggle) {
            super(c);
            this.tapGuard = new BounceScrollView.TapGuard(ViewConfiguration.get(c).getScaledTouchSlop());
            summary.setTextAlign(Paint.Align.RIGHT);
            chevronPaint.setStyle(Paint.Style.STROKE);
            chevronPaint.setStrokeWidth(1.8f);
            chevronPaint.setStrokeCap(Paint.Cap.ROUND);
            chevronPaint.setStrokeJoin(Paint.Join.ROUND);
            chevronPath.moveTo(-4f, -2f);
            chevronPath.lineTo(0f, 2f);
            chevronPath.lineTo(4f, -2f);
            Ui.press(this);
            setClickable(true);
            setContentDescription("Hardware tone (FM)");
            setOnClickListener(v -> onToggle.run());
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            return tapGuard.onClickableTouch(e,
                    isEnabled() && e.getX() >= 0f && e.getX() <= getWidth()
                            && e.getY() >= 0f && e.getY() <= getHeight(),
                    super::onTouchEvent);
        }

        void setPreset(int nextPreset) {
            int clamped = HeadUnitSettings.clampEqPreset(nextPreset);
            if (preset == clamped) return;
            preset = clamped;
            invalidate();
        }

        void setExpandProgress(float progress) {
            float clamped = Ui.clamp(progress, 0f, 1f);
            if (expandProgress == clamped) return;
            expandProgress = clamped;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            label.setColor(t.ink);
            hairline = t.hairline;
            summaryColor = t.ink2;
            accentColor = t.accent;
            chevronColor = t.ink3;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setColor(hairline);
            c.drawRect(19, 0, 313, 1, paint);
            float base = ROW_H / 2f + 6.5f;
            c.drawText("Hardware tone (FM)", 19, base, label);

            boolean active = expandProgress > 0.5f;
            summary.setColor(active ? accentColor : summaryColor);
            c.drawText(HeadUnitSettings.eqPresetLabel(preset), 295f, base, summary);

            chevronPaint.setColor(active ? accentColor : chevronColor);
            c.save();
            c.translate(306f, ROW_H * 0.5f);
            c.rotate(180f * expandProgress);
            c.drawPath(chevronPath, chevronPaint);
            c.restore();
        }
    }

    private static final class ToggleRow extends View implements Theme.Themed {
        interface Listener { void onToggle(boolean on); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 18);
        private final TextPaint value = Ui.text(Ui.MEDIUM, 17);
        private final String title;
        private final BounceScrollView.TapGuard tapGuard;
        private boolean on;
        private float animT = 1f;
        private ValueAnimator anim;
        private int hairline, onColor, offColor;

        ToggleRow(Context c, String title, Listener listener) {
            super(c);
            this.title = title;
            this.tapGuard = new BounceScrollView.TapGuard(ViewConfiguration.get(c).getScaledTouchSlop());
            value.setTextAlign(Paint.Align.RIGHT);
            Ui.press(this);
            setClickable(true);
            setContentDescription(title);
            setOnClickListener(v -> {
                set(!on);
                listener.onToggle(on);
            });
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            return tapGuard.onClickableTouch(e,
                    isEnabled() && e.getX() >= 0f && e.getX() <= getWidth()
                            && e.getY() >= 0f && e.getY() <= getHeight(),
                    super::onTouchEvent);
        }

        void set(boolean next) {
            if (this.on == next) return;
            this.on = next;
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            if (isAttachedToWindow() && isShown()) {
                animT = 0f;
                ValueAnimator a = ValueAnimator.ofFloat(0f, 1f).setDuration(180L);
                a.setInterpolator(Ui.OUT);
                a.addUpdateListener(x -> {
                    animT = (float) x.getAnimatedValue();
                    invalidate();
                });
                anim = a;
                a.start();
            } else {
                animT = 1f;
                invalidate();
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            animT = 1f;
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme t) {
            label.setColor(t.ink);
            onColor = t.accent;
            offColor = t.ink2;
            hairline = t.hairline;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setColor(hairline);
            c.drawRect(19, 0, 313, 1, paint);
            float base = ROW_H / 2f + 6.5f;
            c.drawText(title, 19, base, label);
            if (animT >= 0.999f) {
                value.setColor(on ? onColor : offColor);
                c.drawText(on ? "On" : "Off", 313, base, value);
            } else {
                float dir = on ? 1f : -1f;
                float outA = Math.max(0f, 1f - animT * 2.2f);
                if (outA > 0f) {
                    value.setColor(Theme.alpha(on ? offColor : onColor, outA));
                    c.drawText(on ? "Off" : "On", 313, base - dir * 8f * animT, value);
                }
                float inA = Math.max(0f, (animT - 0.15f) / 0.85f);
                if (inA > 0f) {
                    value.setColor(Theme.alpha(on ? onColor : offColor, inA));
                    c.drawText(on ? "On" : "Off", 313, base + dir * 8f * (1f - animT), value);
                }
            }
        }
    }

    private static final class EqRow extends View implements Theme.Themed {
        interface Listener { void onSelect(int preset); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 18);
        private final TextPaint pillText = Ui.text(Ui.BOLD, 14.5f);
        private final RectF pillRect = new RectF();
        private final BounceScrollView.TapGuard tapGuard;
        private int preset = 1;
        private int pillFill, pillStroke, pillInk;

        EqRow(Context c, Listener listener) {
            super(c);
            this.tapGuard = new BounceScrollView.TapGuard(ViewConfiguration.get(c).getScaledTouchSlop());
            pillText.setTextAlign(Paint.Align.CENTER);
            Ui.press(this);
            setClickable(true);
            setContentDescription("EQ preset");
            setOnClickListener(v -> {
                preset = HeadUnitSettings.nextEqPreset(preset);
                invalidate();
                listener.onSelect(preset);
            });
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            return tapGuard.onClickableTouch(e,
                    isEnabled() && e.getX() >= 0f && e.getX() <= getWidth()
                            && e.getY() >= 0f && e.getY() <= getHeight(),
                    super::onTouchEvent);
        }

        int preset() {
            return preset;
        }

        void setPreset(int preset) {
            int clamped = HeadUnitSettings.clampEqPreset(preset);
            if (this.preset == clamped) return;
            this.preset = clamped;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            label.setColor(t.ink);
            pillFill = t.accentSoft;
            pillStroke = Theme.alpha(t.accent, t.night ? 0.55f : 0.40f);
            pillInk = t.accent;
            pillText.setColor(pillInk);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float base = ROW_H / 2f + 6.5f;
            c.drawText("EQ preset", 19, base, label);

            float pillW = 104f, pillH = 34f;
            float pillL = 313f - pillW;
            float pillT = (ROW_H - pillH) / 2f;
            pillRect.set(pillL, pillT, 313f, pillT + pillH);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pillFill);
            c.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(pillStroke);
            pillRect.set(pillL + 0.5f, pillT + 0.5f, 312.5f, pillT + pillH - 0.5f);
            c.drawRoundRect(pillRect, (pillH - 1f) / 2f, (pillH - 1f) / 2f, paint);

            Paint.FontMetrics fm = pillText.getFontMetrics();
            float textBase = ROW_H / 2f - (fm.ascent + fm.descent) / 2f;
            c.drawText(HeadUnitSettings.eqPresetLabel(preset), pillL + pillW / 2f, textBase, pillText);
        }
    }

    private static final class EqCurveView extends View implements Theme.Themed {
        interface Listener { void onBandChanged(int bandIndex, int value, int[] allBands); }

        private static final float RADIUS = 14f;
        private static final float PLOT_TOP = 16f;
        private static final float PLOT_BOTTOM = 70f;
        private static final float PLOT_MID = (PLOT_TOP + PLOT_BOTTOM) * 0.5f;
        private static final float KNOB_R = 11f;
        private static final float HALO_R = 16f;
        private static final float KNOB_GRAB_R = 28f;
        private static final float DB_BASE_Y = 95.5f;
        private static final float LABEL_BASE_Y = 109.5f;
        private static final long ANIM_DURATION_MS = 220L;
        private static final float[] BAND_X_FRAC = {0.20f, 0.50f, 0.80f};
        private static final String[] BAND_NAMES = {"Bass", "Mid", "Treble"};

        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint zeroPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knobRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint dbText = Ui.text(Ui.BOLD, 12f);
        private final TextPaint bandText = Ui.text(Ui.MEDIUM, 11f);

        private final RectF cardRect = new RectF();
        private final RectF borderRect = new RectF();
        private final Path clipPath = new Path();
        private final Path zeroPath = new Path();
        private final Path curvePath = new Path();
        private final Path fillPath = new Path();

        private final Listener listener;
        private final PadTouchGate touchGate;
        private final int[] bands = {7, 7, 7};
        private final float[] displayBands = {7f, 7f, 7f};
        private final float[] animStart = {7f, 7f, 7f};
        private final float[] animTarget = {7f, 7f, 7f};

        private int candidateBand = -1;
        private int activeBand = -1;
        private boolean animating;
        private long animStartMs;

        private final Runnable holdCaptureTask = new Runnable() {
            @Override public void run() {
                if (!touchGate.triggerHoldCapture()) return;
                activeBand = candidateBand;
                cancelAnimation();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                invalidate();
            }
        };

        private int accentColor, inkColor, ink2Color, ink3Color;
        private int fillTopColor, fillBottomColor;

        private final Runnable animTick = new Runnable() {
            @Override public void run() {
                if (!animating) return;
                long elapsed = SystemClock.uptimeMillis() - animStartMs;
                float t = Ui.clamp(elapsed / (float) ANIM_DURATION_MS, 0f, 1f);
                float inv = 1f - t;
                float ease = 1f - inv * inv * inv;
                for (int i = 0; i < 3; i++) {
                    displayBands[i] = animStart[i] + (animTarget[i] - animStart[i]) * ease;
                }
                invalidate();
                if (t < 1f) {
                    postOnAnimation(this);
                } else {
                    animating = false;
                    for (int i = 0; i < 3; i++) {
                        displayBands[i] = animTarget[i];
                    }
                }
            }
        };

        EqCurveView(Context c, Listener listener) {
            super(c);
            this.listener = listener;
            this.touchGate = new PadTouchGate(ViewConfiguration.get(c).getScaledTouchSlop());
            bgPaint.setStyle(Paint.Style.FILL);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(1f);
            guidePaint.setStyle(Paint.Style.STROKE);
            guidePaint.setStrokeWidth(1f);
            zeroPaint.setStyle(Paint.Style.STROKE);
            zeroPaint.setStrokeWidth(1f);
            zeroPaint.setPathEffect(new DashPathEffect(new float[]{5f, 5f}, 0f));
            fillPaint.setStyle(Paint.Style.FILL);
            curvePaint.setStyle(Paint.Style.STROKE);
            curvePaint.setStrokeWidth(3f);
            curvePaint.setStrokeCap(Paint.Cap.ROUND);
            curvePaint.setStrokeJoin(Paint.Join.ROUND);
            knobPaint.setStyle(Paint.Style.FILL);
            knobRingPaint.setStyle(Paint.Style.STROKE);
            knobRingPaint.setStrokeWidth(2f);
            haloPaint.setStyle(Paint.Style.FILL);
            dbText.setTextAlign(Paint.Align.CENTER);
            bandText.setTextAlign(Paint.Align.CENTER);
            setClickable(true);
            setSoundEffectsEnabled(false);
            setContentDescription("EQ graphic curve");
        }

        boolean dragging() {
            return touchGate.dragging;
        }

        void cancelAnimation() {
            animating = false;
            removeCallbacks(animTick);
        }

        void setBands(int bass, int mid, int treble, boolean animate) {
            int b = HeadUnitSettings.clampTone(bass);
            int m = HeadUnitSettings.clampTone(mid);
            int tr = HeadUnitSettings.clampTone(treble);
            if (bands[0] == b && bands[1] == m && bands[2] == tr
                    && (animating || (displayBands[0] == b && displayBands[1] == m && displayBands[2] == tr))) {
                return;
            }
            bands[0] = b;
            bands[1] = m;
            bands[2] = tr;
            if (!animate) {
                cancelAnimation();
                displayBands[0] = b;
                displayBands[1] = m;
                displayBands[2] = tr;
                invalidate();
                return;
            }
            animStart[0] = displayBands[0];
            animStart[1] = displayBands[1];
            animStart[2] = displayBands[2];
            animTarget[0] = b;
            animTarget[1] = m;
            animTarget[2] = tr;
            animStartMs = SystemClock.uptimeMillis();
            animating = true;
            removeCallbacks(animTick);
            postOnAnimation(animTick);
        }

        @Override public void applyTheme(Theme t) {
            bgPaint.setColor(t.surface2);
            borderPaint.setColor(t.hairline);
            guidePaint.setColor(Theme.alpha(t.hairline, t.night ? 0.7f : 0.85f));
            zeroPaint.setColor(Theme.alpha(t.ink3, t.night ? 0.45f : 0.38f));
            accentColor = t.accent;
            curvePaint.setColor(t.accent);
            knobPaint.setColor(t.accent);
            knobRingPaint.setColor(t.surface);
            haloPaint.setColor((t.accent & 0x00FFFFFF) | 0x28000000);
            fillTopColor = (t.accent & 0x00FFFFFF) | 0x36000000;
            fillBottomColor = (t.accent & 0x00FFFFFF) | 0x04000000;
            inkColor = t.ink;
            ink2Color = t.ink2;
            ink3Color = t.ink3;
            updateFillShader();
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            cardRect.set(0f, 0f, w, h);
            borderRect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            clipPath.reset();
            clipPath.addRoundRect(cardRect, RADIUS, RADIUS, Path.Direction.CW);
            zeroPath.reset();
            zeroPath.moveTo(12f, PLOT_MID);
            zeroPath.lineTo(w - 12f, PLOT_MID);
            updateFillShader();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(holdCaptureTask);
            touchGate.reset();
            activeBand = -1;
            candidateBand = -1;
            cancelAnimation();
            super.onDetachedFromWindow();
        }

        private static int bandAtX(float x, int width) {
            return x < width / 3f ? 0 : (x < (2f * width) / 3f ? 1 : 2);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            int w = getWidth();
            if (w <= 0) return false;
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    removeCallbacks(holdCaptureTask);
                    boolean inPlot = x >= 0f && x <= w && y >= PLOT_TOP - 14f && y <= PLOT_BOTTOM + 18f;
                    if (!touchGate.onDown(x, y, inPlot)) {
                        candidateBand = -1;
                        activeBand = -1;
                        return false;
                    }
                    candidateBand = bandAtX(x, w);
                    activeBand = -1;
                    float kx = w * BAND_X_FRAC[candidateBand];
                    float ky = bandToY(displayBands[candidateBand]);
                    if (Math.abs(x - kx) <= KNOB_GRAB_R && Math.abs(y - ky) <= KNOB_GRAB_R) {
                        postDelayed(holdCaptureTask, PadTouchGate.HOLD_CAPTURE_MS);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    PadMove move = touchGate.onMove(x, y);
                    if (move == PadMove.LOCK_HORIZONTAL) {
                        removeCallbacks(holdCaptureTask);
                        activeBand = bandAtX(x, w);
                        cancelAnimation();
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                        follow(e);
                        invalidate();
                        return true;
                    }
                    if (move == PadMove.DRAGGING) {
                        if (!touchGate.holdCaptured) {
                            activeBand = bandAtX(x, w);
                        }
                        follow(e);
                        return true;
                    }
                    if (move == PadMove.YIELD_VERTICAL) {
                        removeCallbacks(holdCaptureTask);
                        candidateBand = -1;
                        activeBand = -1;
                        return false;
                    }
                    return move == PadMove.PENDING;
                }
                case MotionEvent.ACTION_UP: {
                    removeCallbacks(holdCaptureTask);
                    PadUp up = touchGate.onUp(x, y);
                    if (up == PadUp.END_DRAG) {
                        follow(e);
                        activeBand = -1;
                        candidateBand = -1;
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                        invalidate();
                        performClick();
                        return true;
                    }
                    if (up == PadUp.TAP && candidateBand >= 0) {
                        activeBand = candidateBand;
                        cancelAnimation();
                        follow(e);
                        activeBand = -1;
                        candidateBand = -1;
                        invalidate();
                        performClick();
                        return true;
                    }
                    activeBand = -1;
                    candidateBand = -1;
                    invalidate();
                    return false;
                }
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(holdCaptureTask);
                    touchGate.reset();
                    activeBand = -1;
                    candidateBand = -1;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    invalidate();
                    return true;
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        private void follow(MotionEvent e) {
            if (activeBand < 0 || activeBand > 2) return;
            int val = yToBand(e.getY());
            if (bands[activeBand] != val || displayBands[activeBand] != val) {
                boolean changed = bands[activeBand] != val;
                bands[activeBand] = val;
                displayBands[activeBand] = val;
                invalidate();
                if (changed && listener != null) {
                    listener.onBandChanged(activeBand, val, bands);
                }
            }
        }

        private void updateFillShader() {
            fillPaint.setShader(new LinearGradient(
                    0f, PLOT_TOP, 0f, PLOT_BOTTOM, fillTopColor, fillBottomColor, Shader.TileMode.CLAMP));
        }

        private static float bandToY(float val) {
            float norm = Ui.clamp(val / (float) HeadUnitSettings.TONE_MAX, 0f, 1f);
            return PLOT_BOTTOM - norm * (PLOT_BOTTOM - PLOT_TOP);
        }

        private static int yToBand(float y) {
            float norm = Ui.clamp((PLOT_BOTTOM - y) / (PLOT_BOTTOM - PLOT_TOP), 0f, 1f);
            return Math.round(norm * HeadUnitSettings.TONE_MAX);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth();
            c.drawRoundRect(cardRect, RADIUS, RADIUS, bgPaint);

            // Plot and labels stay clear of the 14 px rounded corners, so clipRect avoids a GPU stencil buffer.
            c.save();
            c.clipRect(0f, 0f, getWidth(), getHeight());

            // +7 / -7 guide lines and 0 dB dashed centerline
            c.drawLine(12f, PLOT_TOP, w - 12f, PLOT_TOP, guidePaint);
            c.drawLine(12f, PLOT_BOTTOM, w - 12f, PLOT_BOTTOM, guidePaint);
            c.drawPath(zeroPath, zeroPaint);

            float x0 = w * BAND_X_FRAC[0];
            float x1 = w * BAND_X_FRAC[1];
            float x2 = w * BAND_X_FRAC[2];
            float y0 = bandToY(displayBands[0]);
            float y1 = bandToY(displayBands[1]);
            float y2 = bandToY(displayBands[2]);

            float dx = (x1 - x0) * 0.45f;
            float d01 = y1 - y0;
            float d12 = y2 - y1;
            float dyMid = 0f;
            if (d01 * d12 > 0f) {
                float maxDy = Math.min(Math.abs(d01), Math.abs(d12)) * 0.45f;
                dyMid = Ui.clamp((y2 - y0) * 0.225f, -maxDy, maxDy);
            }

            curvePath.reset();
            curvePath.moveTo(0f, y0);
            curvePath.lineTo(x0, y0);
            curvePath.cubicTo(x0 + dx, y0, x1 - dx, y1 - dyMid, x1, y1);
            curvePath.cubicTo(x1 + dx, y1 + dyMid, x2 - dx, y2, x2, y2);
            curvePath.lineTo(w, y2);

            fillPath.set(curvePath);
            fillPath.lineTo(w, PLOT_BOTTOM);
            fillPath.lineTo(0f, PLOT_BOTTOM);
            fillPath.close();

            c.drawPath(fillPath, fillPaint);
            c.drawPath(curvePath, curvePaint);

            for (int i = 0; i < 3; i++) {
                float cx = w * BAND_X_FRAC[i];
                float cy = bandToY(displayBands[i]);
                if (activeBand == i) {
                    c.drawCircle(cx, cy, HALO_R, haloPaint);
                }
                c.drawCircle(cx, cy, KNOB_R, knobPaint);
                c.drawCircle(cx, cy, KNOB_R, knobRingPaint);

                int shownVal = Math.round(displayBands[i]);
                dbText.setColor(activeBand == i || shownVal != HeadUnitSettings.TONE_CENTER
                        ? accentColor : ink2Color);
                c.drawText(HeadUnitSettings.formatBandDb(shownVal), cx, DB_BASE_Y, dbText);

                bandText.setColor(activeBand == i ? inkColor : ink3Color);
                c.drawText(BAND_NAMES[i], cx, LABEL_BASE_Y, bandText);
            }

            c.restore();
            c.drawRoundRect(borderRect, RADIUS - 0.5f, RADIUS - 0.5f, borderPaint);
        }
    }

    /** 2D Balance (L/R) & Fader (Front/Rear) touch pad with top-down car cabin guide. */
    private static final class SoundStageView extends View implements Theme.Themed {
        interface Listener {
            void onStageChanged(int balance, int fader, boolean balanceChanged, boolean faderChanged);
        }

        private static final float RADIUS = 14f;
        private static final float PLOT_LEFT = 42f;
        private static final float PLOT_RIGHT = 266f;
        private static final float PLOT_TOP = 33f;
        private static final float PLOT_BOTTOM = 119f;
        private static final float PLOT_MID_X = (PLOT_LEFT + PLOT_RIGHT) * 0.5f;
        private static final float PLOT_MID_Y = (PLOT_TOP + PLOT_BOTTOM) * 0.5f;
        private static final float KNOB_R = 11f;
        private static final float HALO_R = 16f;
        private static final float KNOB_GRAB_R = 28f;
        private static final float FRONT_BASE_Y = 16f;
        private static final float REAR_BASE_Y = 145f;
        private static final float SUMMARY_BASE_Y = 162f;
        private static final float SIDE_LABEL_LEFT_X = 17f;
        private static final float SIDE_LABEL_RIGHT_X = 291f;
        private static final long ANIM_DURATION_MS = 220L;

        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint crosshairPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cabinFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cabinStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint seatFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint seatStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint speakerFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint acousticInnerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint acousticOuterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knobRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint edgeLabel = Ui.text(Ui.BOLD, 10.5f, 0.08f);
        private final TextPaint summaryPaint = Ui.text(Ui.BOLD, 12.5f);

        private final RectF cardRect = new RectF();
        private final RectF borderRect = new RectF();
        private final RectF arcRect = new RectF();
        private final RectF seatRect = new RectF();
        private final Path clipPath = new Path();
        private final Path crosshairPath = new Path();
        private final Path cabinPath = new Path();
        private final Path glassPath = new Path();
        private final Path seatsPath = new Path();
        private final Path speakerArcPath = new Path();

        private final Listener listener;
        private final PadTouchGate touchGate;
        private int balance = HeadUnitSettings.BALANCE_CENTER;
        private int fader = HeadUnitSettings.FADER_CENTER;
        private float displayBalance = HeadUnitSettings.BALANCE_CENTER;
        private float displayFader = HeadUnitSettings.FADER_CENTER;
        private float animStartBal = HeadUnitSettings.BALANCE_CENTER;
        private float animStartFad = HeadUnitSettings.FADER_CENTER;
        private float animTargetBal = HeadUnitSettings.BALANCE_CENTER;
        private float animTargetFad = HeadUnitSettings.FADER_CENTER;

        private boolean animating;
        private long animStartMs;

        private final Runnable holdCaptureTask = new Runnable() {
            @Override public void run() {
                if (!touchGate.triggerHoldCapture()) return;
                cancelAnimation();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                invalidate();
            }
        };
        private float sideLabelBaseY = PLOT_MID_Y + 4f;
        private int accentColor, ink2Color;
        private int cachedSummaryBal = -1, cachedSummaryFad = -1;
        private String cachedSummary = "Center";

        private final Runnable animTick = new Runnable() {
            @Override public void run() {
                if (!animating) return;
                long elapsed = SystemClock.uptimeMillis() - animStartMs;
                float t = Ui.clamp(elapsed / (float) ANIM_DURATION_MS, 0f, 1f);
                float inv = 1f - t;
                float ease = 1f - inv * inv * inv;
                displayBalance = animStartBal + (animTargetBal - animStartBal) * ease;
                displayFader = animStartFad + (animTargetFad - animStartFad) * ease;
                invalidate();
                if (t < 1f) {
                    postOnAnimation(this);
                } else {
                    animating = false;
                    displayBalance = animTargetBal;
                    displayFader = animTargetFad;
                }
            }
        };

        SoundStageView(Context c, Listener listener) {
            super(c);
            this.listener = listener;
            this.touchGate = new PadTouchGate(ViewConfiguration.get(c).getScaledTouchSlop());
            bgPaint.setStyle(Paint.Style.FILL);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(1f);
            crosshairPaint.setStyle(Paint.Style.STROKE);
            crosshairPaint.setStrokeWidth(1f);
            crosshairPaint.setPathEffect(new DashPathEffect(new float[]{4f, 4f}, 0f));
            cabinFillPaint.setStyle(Paint.Style.FILL);
            cabinStrokePaint.setStyle(Paint.Style.STROKE);
            cabinStrokePaint.setStrokeWidth(1.5f);
            cabinStrokePaint.setStrokeCap(Paint.Cap.ROUND);
            cabinStrokePaint.setStrokeJoin(Paint.Join.ROUND);
            seatFillPaint.setStyle(Paint.Style.FILL);
            seatStrokePaint.setStyle(Paint.Style.STROKE);
            seatStrokePaint.setStrokeWidth(1f);
            speakerFillPaint.setStyle(Paint.Style.FILL);
            acousticInnerPaint.setStyle(Paint.Style.STROKE);
            acousticInnerPaint.setStrokeWidth(1.2f);
            acousticOuterPaint.setStyle(Paint.Style.STROKE);
            acousticOuterPaint.setStrokeWidth(1.1f);
            knobPaint.setStyle(Paint.Style.FILL);
            knobRingPaint.setStyle(Paint.Style.STROKE);
            knobRingPaint.setStrokeWidth(2f);
            haloPaint.setStyle(Paint.Style.FILL);
            edgeLabel.setTextAlign(Paint.Align.CENTER);
            summaryPaint.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = edgeLabel.getFontMetrics();
            sideLabelBaseY = PLOT_MID_Y - (fm.ascent + fm.descent) * 0.5f;
            setClickable(true);
            setSoundEffectsEnabled(false);
            setContentDescription("Sound stage balance and fader pad");
        }

        boolean dragging() {
            return touchGate.dragging;
        }

        void cancelAnimation() {
            animating = false;
            removeCallbacks(animTick);
        }

        void setStage(int bal, int fad, boolean animate) {
            int b = HeadUnitSettings.clampBalance(bal);
            int f = HeadUnitSettings.clampFader(fad);
            if (balance == b && fader == f
                    && (animating || (displayBalance == b && displayFader == f))) {
                return;
            }
            balance = b;
            fader = f;
            if (!animate) {
                cancelAnimation();
                displayBalance = b;
                displayFader = f;
                invalidate();
                return;
            }
            animStartBal = displayBalance;
            animStartFad = displayFader;
            animTargetBal = b;
            animTargetFad = f;
            animStartMs = SystemClock.uptimeMillis();
            animating = true;
            removeCallbacks(animTick);
            postOnAnimation(animTick);
        }

        @Override public void applyTheme(Theme t) {
            bgPaint.setColor(t.surface2);
            borderPaint.setColor(t.hairline);
            crosshairPaint.setColor(Theme.alpha(t.ink3, t.night ? 0.42f : 0.34f));
            cabinFillPaint.setColor(Theme.alpha(t.ink3, t.night ? 0.09f : 0.06f));
            cabinStrokePaint.setColor(Theme.alpha(t.ink3, t.night ? 0.34f : 0.28f));
            seatFillPaint.setColor(Theme.alpha(t.ink3, t.night ? 0.14f : 0.10f));
            seatStrokePaint.setColor(Theme.alpha(t.ink3, t.night ? 0.26f : 0.20f));
            speakerFillPaint.setColor(Theme.alpha(t.ink3, t.night ? 0.44f : 0.36f));
            acousticInnerPaint.setColor(Theme.alpha(t.accent, t.night ? 0.28f : 0.22f));
            acousticOuterPaint.setColor(Theme.alpha(t.accent, t.night ? 0.14f : 0.11f));
            accentColor = t.accent;
            ink2Color = t.ink2;
            edgeLabel.setColor(t.ink3);
            knobPaint.setColor(t.accent);
            knobRingPaint.setColor(t.surface);
            haloPaint.setColor((t.accent & 0x00FFFFFF) | 0x28000000);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            cardRect.set(0f, 0f, w, h);
            borderRect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            clipPath.reset();
            clipPath.addRoundRect(cardRect, RADIUS, RADIUS, Path.Direction.CW);

            crosshairPath.reset();
            crosshairPath.moveTo(PLOT_LEFT, PLOT_MID_Y);
            crosshairPath.lineTo(PLOT_RIGHT, PLOT_MID_Y);
            crosshairPath.moveTo(PLOT_MID_X, PLOT_TOP);
            crosshairPath.lineTo(PLOT_MID_X, PLOT_BOTTOM);

            // Top-down car cabin silhouette centered on (PLOT_MID_X, PLOT_MID_Y), front up
            float cx = PLOT_MID_X;
            cabinPath.reset();
            cabinPath.moveTo(cx, 38f);
            cabinPath.cubicTo(cx + 22f, 38f, cx + 44f, 44f, cx + 48f, 58f);
            cabinPath.lineTo(cx + 48f, 100f);
            cabinPath.cubicTo(cx + 48f, 110f, cx + 38f, 114f, cx + 24f, 114f);
            cabinPath.lineTo(cx - 24f, 114f);
            cabinPath.cubicTo(cx - 38f, 114f, cx - 48f, 110f, cx - 48f, 100f);
            cabinPath.lineTo(cx - 48f, 58f);
            cabinPath.cubicTo(cx - 44f, 44f, cx - 22f, 38f, cx, 38f);
            cabinPath.close();

            // Windshield (top) and rear glass (bottom) arcs
            glassPath.reset();
            glassPath.moveTo(cx - 34f, 57f);
            glassPath.quadTo(cx, 48f, cx + 34f, 57f);
            glassPath.moveTo(cx - 32f, 99f);
            glassPath.quadTo(cx, 105f, cx + 32f, 99f);

            // Rounded front-seat and rear-bench silhouettes inside cabin
            seatsPath.reset();
            seatRect.set(cx - 28f, 61f, cx - 6f, 77f);
            seatsPath.addRoundRect(seatRect, 4.5f, 4.5f, Path.Direction.CW);
            seatRect.set(cx + 6f, 61f, cx + 28f, 77f);
            seatsPath.addRoundRect(seatRect, 4.5f, 4.5f, Path.Direction.CW);
            seatRect.set(cx - 30f, 82f, cx + 30f, 96f);
            seatsPath.addRoundRect(seatRect, 5f, 5f, Path.Direction.CW);

            // Inward-facing acoustic arcs at the 4 speaker corners
            speakerArcPath.reset();
            addSpeakerArc(cx - 39f, 53f, 0f);
            addSpeakerArc(cx + 39f, 53f, 90f);
            addSpeakerArc(cx + 39f, 102f, 180f);
            addSpeakerArc(cx - 39f, 102f, 270f);
        }

        private void addSpeakerArc(float sx, float sy, float startDeg) {
            arcRect.set(sx - 6f, sy - 6f, sx + 6f, sy + 6f);
            speakerArcPath.addArc(arcRect, startDeg + 10f, 70f);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(holdCaptureTask);
            touchGate.reset();
            cancelAnimation();
            super.onDetachedFromWindow();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            int w = getWidth();
            if (w <= 0) return false;
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    removeCallbacks(holdCaptureTask);
                    boolean inPlot = x >= PLOT_LEFT - 20f && x <= PLOT_RIGHT + 20f
                            && y >= PLOT_TOP - 18f && y <= PLOT_BOTTOM + 18f;
                    if (!touchGate.onDown(x, y, inPlot)) return false;
                    float kx = balanceToX(displayBalance);
                    float ky = faderToY(displayFader);
                    float dx = x - kx, dy = y - ky;
                    if (dx * dx + dy * dy <= KNOB_GRAB_R * KNOB_GRAB_R) {
                        postDelayed(holdCaptureTask, PadTouchGate.HOLD_CAPTURE_MS);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    PadMove move = touchGate.onMove(x, y);
                    if (move == PadMove.LOCK_HORIZONTAL) {
                        removeCallbacks(holdCaptureTask);
                        cancelAnimation();
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                        follow(e);
                        invalidate();
                        return true;
                    }
                    if (move == PadMove.DRAGGING) {
                        follow(e);
                        return true;
                    }
                    if (move == PadMove.YIELD_VERTICAL) {
                        removeCallbacks(holdCaptureTask);
                        return false;
                    }
                    return move == PadMove.PENDING;
                }
                case MotionEvent.ACTION_UP: {
                    removeCallbacks(holdCaptureTask);
                    PadUp up = touchGate.onUp(x, y);
                    if (up == PadUp.END_DRAG) {
                        follow(e);
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                        invalidate();
                        performClick();
                        return true;
                    }
                    if (up == PadUp.TAP) {
                        int nextBal = xToBalance(x);
                        int nextFad = yToFader(y);
                        boolean balChanged = balance != nextBal;
                        boolean fadChanged = fader != nextFad;
                        setStage(nextBal, nextFad, true);
                        if ((balChanged || fadChanged) && listener != null) {
                            listener.onStageChanged(nextBal, nextFad, balChanged, fadChanged);
                        }
                        performClick();
                        return true;
                    }
                    invalidate();
                    return false;
                }
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(holdCaptureTask);
                    touchGate.reset();
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    invalidate();
                    return true;
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        private void follow(MotionEvent e) {
            int nextBal = xToBalance(e.getX());
            int nextFad = yToFader(e.getY());
            boolean balChanged = balance != nextBal;
            boolean fadChanged = fader != nextFad;
            if (balChanged || fadChanged || displayBalance != nextBal || displayFader != nextFad) {
                balance = nextBal;
                fader = nextFad;
                displayBalance = nextBal;
                displayFader = nextFad;
                invalidate();
                if ((balChanged || fadChanged) && listener != null) {
                    listener.onStageChanged(nextBal, nextFad, balChanged, fadChanged);
                }
            }
        }

        private static float balanceToX(float bal) {
            float norm = Ui.clamp(bal / (float) HeadUnitSettings.BALANCE_MAX, 0f, 1f);
            return PLOT_LEFT + norm * (PLOT_RIGHT - PLOT_LEFT);
        }

        private static float faderToY(float fad) {
            float norm = Ui.clamp(fad / (float) HeadUnitSettings.FADER_MAX, 0f, 1f);
            return PLOT_TOP + norm * (PLOT_BOTTOM - PLOT_TOP);
        }

        private static int xToBalance(float x) {
            float norm = Ui.clamp((x - PLOT_LEFT) / (PLOT_RIGHT - PLOT_LEFT), 0f, 1f);
            return Math.round(norm * HeadUnitSettings.BALANCE_MAX);
        }

        private static int yToFader(float y) {
            float norm = Ui.clamp((y - PLOT_TOP) / (PLOT_BOTTOM - PLOT_TOP), 0f, 1f);
            return Math.round(norm * HeadUnitSettings.FADER_MAX);
        }

        private String summaryFor(int bal, int fad) {
            if (cachedSummaryBal != bal || cachedSummaryFad != fad) {
                cachedSummaryBal = bal;
                cachedSummaryFad = fad;
                cachedSummary = HeadUnitSettings.formatStageSummary(bal, fad);
            }
            return cachedSummary;
        }

        @Override protected void onDraw(Canvas c) {
            c.drawRoundRect(cardRect, RADIUS, RADIUS, bgPaint);

            // Plot and labels stay clear of the 14 px rounded corners, so clipRect avoids a GPU stencil buffer.
            c.save();
            c.clipRect(0f, 0f, getWidth(), getHeight());

            // Top-down car cabin guide, seats, 4 speaker corners, and dashed center crosshairs
            c.drawPath(cabinPath, cabinFillPaint);
            c.drawPath(seatsPath, seatFillPaint);
            c.drawPath(seatsPath, seatStrokePaint);
            c.drawPath(cabinPath, cabinStrokePaint);
            c.drawPath(glassPath, cabinStrokePaint);
            c.drawPath(speakerArcPath, cabinStrokePaint);

            float cx = PLOT_MID_X;
            c.drawCircle(cx - 39f, 53f, 2.2f, speakerFillPaint);
            c.drawCircle(cx + 39f, 53f, 2.2f, speakerFillPaint);
            c.drawCircle(cx - 39f, 102f, 2.2f, speakerFillPaint);
            c.drawCircle(cx + 39f, 102f, 2.2f, speakerFillPaint);

            c.drawPath(crosshairPath, crosshairPaint);

            // Edge labels
            c.drawText("FRONT", cx, FRONT_BASE_Y, edgeLabel);
            c.drawText("REAR", cx, REAR_BASE_Y, edgeLabel);
            c.drawText("L", SIDE_LABEL_LEFT_X, sideLabelBaseY, edgeLabel);
            c.drawText("R", SIDE_LABEL_RIGHT_X, sideLabelBaseY, edgeLabel);

            // Draggable sound-stage knob + faint concentric acoustic rings + drag halo
            float kx = balanceToX(displayBalance);
            float ky = faderToY(displayFader);
            c.save();
            c.clipRect(28f, 22f, getWidth() - 28f, 132f);
            c.drawCircle(kx, ky, 18f, acousticInnerPaint);
            c.drawCircle(kx, ky, 27f, acousticOuterPaint);
            c.restore();
            if (touchGate.dragging) {
                c.drawCircle(kx, ky, HALO_R, haloPaint);
            }
            c.drawCircle(kx, ky, KNOB_R, knobPaint);
            c.drawCircle(kx, ky, KNOB_R, knobRingPaint);

            // Live summary at bottom
            int shownBal = Math.round(displayBalance);
            int shownFad = Math.round(displayFader);
            boolean centered = shownBal == HeadUnitSettings.BALANCE_CENTER
                    && shownFad == HeadUnitSettings.FADER_CENTER;
            summaryPaint.setColor(touchGate.dragging || !centered ? accentColor : ink2Color);
            c.drawText(summaryFor(shownBal, shownFad), cx, SUMMARY_BASE_Y, summaryPaint);

            c.restore();
            c.drawRoundRect(borderRect, RADIUS - 0.5f, RADIUS - 0.5f, borderPaint);
        }
    }

    /** 10-band digital graphic EQ curve for {@link DspEqController} (-10..+10 dB). */
    private static final class TenBandEqView extends View implements Theme.Themed {
        interface Listener { void onBandChanged(int bandIndex, int db); }

        private static final int N = DspEqController.BAND_COUNT;
        private static final float RADIUS = 14f;
        private static final float RAIL_LEFT = 30f;
        private static final float PLOT_LEFT = 35f;
        private static final float PLOT_RIGHT = 294f;
        private static final float PLOT_TOP = 34f;
        private static final float PLOT_BOTTOM = 116f;
        private static final float PLOT_MID = (PLOT_TOP + PLOT_BOTTOM) * 0.5f;
        private static final float SCALE_X = 27f;
        private static final float KNOB_R = 7f;
        private static final float ACTIVE_KNOB_R = 8.5f;
        private static final float HALO_R = 13f;
        private static final float KNOB_GRAB_R = 24f;
        private static final float BADGE_TOP = 7f;
        private static final float BADGE_BOTTOM = 27f;
        private static final float LABEL_BASE_Y = 135f;
        private static final long ANIM_DURATION_MS = 220L;

        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint activeTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint zeroPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knobRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint statusText = Ui.text(Ui.BOLD, 10.5f);
        private final TextPaint scaleText = Ui.text(Ui.MEDIUM, 9.5f);
        private final TextPaint bandText = Ui.text(Ui.MEDIUM, 10.5f);

        private final RectF cardRect = new RectF();
        private final RectF borderRect = new RectF();
        private final RectF badgeRect = new RectF();
        private final Path zeroPath = new Path();
        private final Path curvePath = new Path();
        private final Path fillPath = new Path();

        private final Listener listener;
        private final PadTouchGate touchGate;
        private final int[] bands = new int[N];
        private final float[] displayBands = new float[N];
        private final float[] animStart = new float[N];
        private final float[] animTarget = new float[N];
        private final float[] xs = new float[N];
        private final float[] ys = new float[N];
        private final float scaleCenterOffset;
        private final float badgeBaseY;

        private int profile = DspEqController.PROFILE_CALIBRATED;
        private boolean dspEnabled = true;
        private int candidateBand = -1;
        private int activeBand = -1;
        private String badgeLabel = "10-Band DSP";
        private float badgeTextW;
        private boolean animating;
        private long animStartMs;

        private final Runnable holdCaptureTask = new Runnable() {
            @Override public void run() {
                if (!touchGate.triggerHoldCapture()) return;
                activeBand = candidateBand;
                cancelAnimation();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                syncBadge();
                invalidate();
            }
        };

        private int accentColor, accentSoftColor, dimAccentColor, fillBgColor, inkColor, ink2Color, ink3Color;
        private int fillTopColor, fillBottomColor, dimFillTopColor;

        private final Runnable animTick = new Runnable() {
            @Override public void run() {
                if (!animating) return;
                long elapsed = SystemClock.uptimeMillis() - animStartMs;
                float t = Ui.clamp(elapsed / (float) ANIM_DURATION_MS, 0f, 1f);
                float inv = 1f - t;
                float ease = 1f - inv * inv * inv;
                for (int i = 0; i < N; i++) {
                    if (i == activeBand) continue;
                    displayBands[i] = animStart[i] + (animTarget[i] - animStart[i]) * ease;
                }
                invalidate();
                if (t < 1f) {
                    postOnAnimation(this);
                } else {
                    animating = false;
                    for (int i = 0; i < N; i++) {
                        if (i == activeBand) continue;
                        displayBands[i] = animTarget[i];
                    }
                }
            }
        };

        TenBandEqView(Context c, Listener listener) {
            super(c);
            this.listener = listener;
            this.touchGate = new PadTouchGate(ViewConfiguration.get(c).getScaledTouchSlop());
            bgPaint.setStyle(Paint.Style.FILL);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(1f);
            guidePaint.setStyle(Paint.Style.STROKE);
            guidePaint.setStrokeWidth(1f);
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(2f);
            trackPaint.setStrokeCap(Paint.Cap.ROUND);
            activeTrackPaint.setStyle(Paint.Style.STROKE);
            activeTrackPaint.setStrokeWidth(2f);
            activeTrackPaint.setStrokeCap(Paint.Cap.ROUND);
            zeroPaint.setStyle(Paint.Style.STROKE);
            zeroPaint.setStrokeWidth(1f);
            zeroPaint.setPathEffect(new DashPathEffect(new float[]{5f, 5f}, 0f));
            fillPaint.setStyle(Paint.Style.FILL);
            curvePaint.setStyle(Paint.Style.STROKE);
            curvePaint.setStrokeWidth(2.6f);
            curvePaint.setStrokeCap(Paint.Cap.ROUND);
            curvePaint.setStrokeJoin(Paint.Join.ROUND);
            knobPaint.setStyle(Paint.Style.FILL);
            knobRingPaint.setStyle(Paint.Style.STROKE);
            knobRingPaint.setStrokeWidth(1.8f);
            haloPaint.setStyle(Paint.Style.FILL);
            badgeBgPaint.setStyle(Paint.Style.FILL);
            statusText.setTextAlign(Paint.Align.CENTER);
            scaleText.setTextAlign(Paint.Align.RIGHT);
            bandText.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics sfm = scaleText.getFontMetrics();
            scaleCenterOffset = -(sfm.ascent + sfm.descent) * 0.5f;
            Paint.FontMetrics bfm = statusText.getFontMetrics();
            badgeBaseY = (BADGE_TOP + BADGE_BOTTOM) * 0.5f - (bfm.ascent + bfm.descent) * 0.5f;
            float step = (PLOT_RIGHT - PLOT_LEFT) / (float) (N - 1);
            for (int i = 0; i < N; i++) {
                xs[i] = PLOT_LEFT + i * step;
            }
            syncBadge();
            setClickable(true);
            setSoundEffectsEnabled(false);
            setContentDescription("10-band digital graphic EQ");
        }

        boolean dragging() {
            return touchGate.dragging;
        }

        void cancelAnimation() {
            animating = false;
            removeCallbacks(animTick);
        }

        void setProfileAndBands(int nextProfile, int[] nextBands, boolean animate, int immediateBand) {
            int p = DspEqController.clampProfile(nextProfile);
            boolean nextEnabled = DspEqController.isDspEnabledForProfile(p);
            boolean sameValues = (profile == p && dspEnabled == nextEnabled);
            if (sameValues && nextBands != null && nextBands.length == N) {
                for (int i = 0; i < N; i++) {
                    int c = DspEqController.clampDb(nextBands[i]);
                    if (bands[i] != c || (!animating && displayBands[i] != c)) {
                        sameValues = false;
                        break;
                    }
                }
            } else {
                sameValues = false;
            }
            if (sameValues) return;

            profile = p;
            dspEnabled = nextEnabled;
            for (int i = 0; i < N; i++) {
                bands[i] = (nextBands != null && nextBands.length == N)
                        ? DspEqController.clampDb(nextBands[i]) : 0;
            }
            syncBadge();
            updateFillShader();

            if (!animate) {
                cancelAnimation();
                for (int i = 0; i < N; i++) {
                    displayBands[i] = bands[i];
                }
                invalidate();
                return;
            }

            for (int i = 0; i < N; i++) {
                if (i == immediateBand) {
                    displayBands[i] = bands[i];
                    animStart[i] = bands[i];
                    animTarget[i] = bands[i];
                } else {
                    animStart[i] = displayBands[i];
                    animTarget[i] = bands[i];
                }
            }
            animStartMs = SystemClock.uptimeMillis();
            animating = true;
            removeCallbacks(animTick);
            postOnAnimation(animTick);
        }

        @Override public void applyTheme(Theme t) {
            bgPaint.setColor(t.surface2);
            borderPaint.setColor(t.hairline);
            guidePaint.setColor(Theme.alpha(t.hairline, t.night ? 0.65f : 0.75f));
            trackPaint.setColor(Theme.alpha(t.ink3, t.night ? 0.16f : 0.14f));
            activeTrackPaint.setColor(Theme.alpha(t.accent, t.night ? 0.40f : 0.32f));
            zeroPaint.setColor(Theme.alpha(t.ink3, t.night ? 0.45f : 0.38f));
            accentColor = t.accent;
            accentSoftColor = t.accentSoft;
            dimAccentColor = Theme.alpha(t.ink3, t.night ? 0.65f : 0.55f);
            fillBgColor = t.fill;
            knobRingPaint.setColor(t.surface);
            haloPaint.setColor((t.accent & 0x00FFFFFF) | 0x28000000);
            fillTopColor = (t.accent & 0x00FFFFFF) | 0x34000000;
            fillBottomColor = (t.accent & 0x00FFFFFF) | 0x04000000;
            dimFillTopColor = (t.ink3 & 0x00FFFFFF) | 0x18000000;
            inkColor = t.ink;
            ink2Color = t.ink2;
            ink3Color = t.ink3;
            scaleText.setColor(t.ink3);
            updateFillShader();
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            cardRect.set(0f, 0f, w, h);
            borderRect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            zeroPath.reset();
            zeroPath.moveTo(RAIL_LEFT, PLOT_MID);
            zeroPath.lineTo(w - 10f, PLOT_MID);
            updateFillShader();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(holdCaptureTask);
            touchGate.reset();
            activeBand = -1;
            candidateBand = -1;
            cancelAnimation();
            super.onDetachedFromWindow();
        }

        private static int bandAtX(float x) {
            float step = (PLOT_RIGHT - PLOT_LEFT) / (float) (N - 1);
            int idx = Math.round((x - PLOT_LEFT) / step);
            return Math.max(0, Math.min(N - 1, idx));
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            int w = getWidth();
            if (w <= 0) return false;
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    removeCallbacks(holdCaptureTask);
                    boolean inPlot = x >= RAIL_LEFT - 10f && x <= w - 4f
                            && y >= PLOT_TOP - 14f && y <= PLOT_BOTTOM + 14f;
                    if (!touchGate.onDown(x, y, inPlot)) {
                        candidateBand = -1;
                        activeBand = -1;
                        return false;
                    }
                    candidateBand = bandAtX(x);
                    activeBand = -1;
                    float kx = xs[candidateBand];
                    float ky = dbToY(displayBands[candidateBand]);
                    if (Math.abs(x - kx) <= KNOB_GRAB_R && Math.abs(y - ky) <= KNOB_GRAB_R) {
                        postDelayed(holdCaptureTask, PadTouchGate.HOLD_CAPTURE_MS);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    PadMove move = touchGate.onMove(x, y);
                    if (move == PadMove.LOCK_HORIZONTAL) {
                        removeCallbacks(holdCaptureTask);
                        activeBand = bandAtX(x);
                        cancelAnimation();
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                        follow(e);
                        invalidate();
                        return true;
                    }
                    if (move == PadMove.DRAGGING) {
                        if (!touchGate.holdCaptured) {
                            activeBand = bandAtX(x);
                        }
                        follow(e);
                        return true;
                    }
                    if (move == PadMove.YIELD_VERTICAL) {
                        removeCallbacks(holdCaptureTask);
                        candidateBand = -1;
                        activeBand = -1;
                        return false;
                    }
                    return move == PadMove.PENDING;
                }
                case MotionEvent.ACTION_UP: {
                    removeCallbacks(holdCaptureTask);
                    PadUp up = touchGate.onUp(x, y);
                    if (up == PadUp.END_DRAG) {
                        follow(e);
                        activeBand = -1;
                        candidateBand = -1;
                        syncBadge();
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                        invalidate();
                        performClick();
                        return true;
                    }
                    if (up == PadUp.TAP && candidateBand >= 0) {
                        activeBand = candidateBand;
                        cancelAnimation();
                        follow(e);
                        activeBand = -1;
                        candidateBand = -1;
                        syncBadge();
                        invalidate();
                        performClick();
                        return true;
                    }
                    activeBand = -1;
                    candidateBand = -1;
                    syncBadge();
                    invalidate();
                    return false;
                }
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(holdCaptureTask);
                    touchGate.reset();
                    activeBand = -1;
                    candidateBand = -1;
                    syncBadge();
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    invalidate();
                    return true;
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        private void follow(MotionEvent e) {
            if (activeBand < 0 || activeBand >= N) return;
            int val = yToDb(e.getY());
            boolean changed = bands[activeBand] != val || !dspEnabled;
            bands[activeBand] = val;
            displayBands[activeBand] = val;
            animStart[activeBand] = val;
            animTarget[activeBand] = val;
            syncBadge();
            invalidate();
            if (changed && listener != null) {
                listener.onBandChanged(activeBand, val);
            }
        }

        private void syncBadge() {
            String next;
            if (touchGate.dragging && activeBand >= 0) {
                String lbl = DspEqController.BAND_LABELS[activeBand];
                String freq = lbl.endsWith("k")
                        ? lbl.substring(0, lbl.length() - 1) + " kHz"
                        : lbl + " Hz";
                next = freq + " \u00b7 " + DspEqController.formatDb(bands[activeBand]) + " dB";
            } else if (!dspEnabled) {
                next = "Bypassed";
            } else {
                next = "10-Band DSP";
            }
            if (!next.equals(badgeLabel)) {
                badgeLabel = next;
                badgeTextW = statusText.measureText(next);
            } else if (badgeTextW <= 0f) {
                badgeTextW = statusText.measureText(next);
            }
        }

        private void updateFillShader() {
            fillPaint.setShader(new LinearGradient(
                    0f, PLOT_TOP, 0f, PLOT_BOTTOM,
                    dspEnabled ? fillTopColor : dimFillTopColor,
                    fillBottomColor,
                    Shader.TileMode.CLAMP));
        }

        private static float dbToY(float db) {
            float norm = Ui.clamp((db - DspEqController.MIN_DB)
                    / (float) (DspEqController.MAX_DB - DspEqController.MIN_DB), 0f, 1f);
            return PLOT_BOTTOM - norm * (PLOT_BOTTOM - PLOT_TOP);
        }

        private static int yToDb(float y) {
            float norm = Ui.clamp((PLOT_BOTTOM - y) / (PLOT_BOTTOM - PLOT_TOP), 0f, 1f);
            int db = Math.round(DspEqController.MIN_DB
                    + norm * (DspEqController.MAX_DB - DspEqController.MIN_DB));
            return DspEqController.clampDb(db);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth();
            float railRight = w - 10f;
            c.drawRoundRect(cardRect, RADIUS, RADIUS, bgPaint);

            c.save();
            c.clipRect(0f, 0f, w, getHeight());

            // Left +10 / 0 / -10 dB scale labels
            c.drawText("+10", SCALE_X, PLOT_TOP + scaleCenterOffset, scaleText);
            c.drawText("0", SCALE_X, PLOT_MID + scaleCenterOffset, scaleText);
            c.drawText("-10", SCALE_X, PLOT_BOTTOM + scaleCenterOffset, scaleText);

            // Top/bottom +/-10 dB rails, 0 dB dashed centerline, and 2 px rounded vertical track grooves
            c.drawLine(RAIL_LEFT, PLOT_TOP, railRight, PLOT_TOP, guidePaint);
            c.drawLine(RAIL_LEFT, PLOT_BOTTOM, railRight, PLOT_BOTTOM, guidePaint);
            c.drawPath(zeroPath, zeroPaint);
            for (int i = 0; i < N; i++) {
                c.drawLine(xs[i], PLOT_TOP, xs[i], PLOT_BOTTOM,
                        activeBand == i ? activeTrackPaint : trackPaint);
                ys[i] = dbToY(displayBands[i]);
            }

            // Top-right status pill/badge
            float pillW = badgeTextW + 16f;
            float pillL = w - 10f - pillW;
            badgeRect.set(pillL, BADGE_TOP, w - 10f, BADGE_BOTTOM);
            boolean activeDrag = touchGate.dragging && activeBand >= 0;
            badgeBgPaint.setColor(activeDrag ? accentSoftColor : fillBgColor);
            c.drawRoundRect(badgeRect, 10f, 10f, badgeBgPaint);
            statusText.setColor(activeDrag ? accentColor : (dspEnabled ? ink2Color : ink3Color));
            c.drawText(badgeLabel, pillL + pillW * 0.5f, badgeBaseY, statusText);

            // Smooth Catmull-Rom cubic Bezier through all 10 bands
            float step = xs[1] - xs[0];
            curvePath.reset();
            curvePath.moveTo(RAIL_LEFT, ys[0]);
            curvePath.lineTo(xs[0], ys[0]);
            for (int i = 0; i < N - 1; i++) {
                float p0x = i > 0 ? xs[i - 1] : xs[0] - step;
                float p0y = i > 0 ? ys[i - 1] : ys[0];
                float p1x = xs[i], p1y = ys[i];
                float p2x = xs[i + 1], p2y = ys[i + 1];
                float p3x = i + 2 < N ? xs[i + 2] : xs[N - 1] + step;
                float p3y = i + 2 < N ? ys[i + 2] : ys[N - 1];
                float cp1x = p1x + (p2x - p0x) / 6f;
                float cp1y = Ui.clamp(p1y + (p2y - p0y) / 6f, PLOT_TOP, PLOT_BOTTOM);
                float cp2x = p2x - (p3x - p1x) / 6f;
                float cp2y = Ui.clamp(p2y - (p3y - p1y) / 6f, PLOT_TOP, PLOT_BOTTOM);
                curvePath.cubicTo(cp1x, cp1y, cp2x, cp2y, p2x, p2y);
            }
            curvePath.lineTo(railRight, ys[N - 1]);

            fillPath.set(curvePath);
            fillPath.lineTo(railRight, PLOT_BOTTOM);
            fillPath.lineTo(RAIL_LEFT, PLOT_BOTTOM);
            fillPath.close();

            c.drawPath(fillPath, fillPaint);
            curvePaint.setColor(dspEnabled || touchGate.dragging ? accentColor : dimAccentColor);
            c.drawPath(curvePath, curvePaint);

            knobPaint.setColor(dspEnabled || touchGate.dragging ? accentColor : dimAccentColor);
            for (int i = 0; i < N; i++) {
                float cx = xs[i];
                float cy = ys[i];
                boolean active = activeBand == i;
                if (active) {
                    c.drawCircle(cx, cy, HALO_R, haloPaint);
                }
                float r = active ? ACTIVE_KNOB_R : KNOB_R;
                c.drawCircle(cx, cy, r, knobPaint);
                c.drawCircle(cx, cy, r, knobRingPaint);

                bandText.setColor(active ? inkColor : ink3Color);
                c.drawText(DspEqController.BAND_LABELS[i], cx, LABEL_BASE_Y, bandText);
            }

            c.restore();
            c.drawRoundRect(borderRect, RADIUS - 0.5f, RADIUS - 0.5f, borderPaint);
        }
    }
}
