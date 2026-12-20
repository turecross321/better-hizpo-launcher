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
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import java.util.Locale;

/**
 * Native head-unit hardware controls card for {@link SettingsSheetView}: day/night display
 * brightness, screen off, key beep, reverse camera mirror/mute, EQ preset cycler, and button
 * LED colour swatches. Width is fixed to 332 px to match every other card in Settings.
 */
final class HardwareSettingsCard extends FrameLayout implements Theme.Themed {
    private static final int CARD_W = 332;
    private static final int ROW_H = 54;
    private static final int EQ_CURVE_W = 308;
    private static final int EQ_CURVE_H = 118;
    private static final int LED_ROW_H = 86;
    private static final int CYCLE_EXTRA_H = 148;
    private static final int DAY_SLIDER_Y = 66;
    private static final int NIGHT_SLIDER_Y = 144;
    private static final int BEEP_Y = 200;
    private static final int MIRROR_Y = BEEP_Y + ROW_H;
    private static final int MUTE_REV_Y = MIRROR_Y + ROW_H;
    private static final int ANTENNA_Y = MUTE_REV_Y + ROW_H;
    private static final int ANTENNA_ROW_H = 66;
    private static final int EQ_Y = ANTENNA_Y + ANTENNA_ROW_H;
    private static final int EQ_CURVE_Y = EQ_Y + ROW_H;
    private static final int LED_Y = EQ_CURVE_Y + EQ_CURVE_H + 12;
    private static final int CYCLE_Y = LED_Y + LED_ROW_H;
    private static final int BASE_SCREEN_OFF_Y = CYCLE_Y + 6;
    private static final int BASE_CARD_H = BASE_SCREEN_OFF_Y + 44 + 16;

    private final CardDrawable card = new CardDrawable(22);
    private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f);
    private final TextPaint sliderLabel = Ui.text(Ui.MEDIUM, 17);
    private final TextPaint sliderValue = Ui.text(Ui.MEDIUM, 17);

    private final SliderView daySlider;
    private final SliderView nightSlider;
    private final ToggleRow keyBeepRow;
    private final ToggleRow reverseMirrorRow;
    private final ToggleRow reverseMuteRow;
    private final ToggleRow antennaPowerRow;
    private final EqRow eqRow;
    private final EqCurveView eqCurve;
    private final LedSwatchesRow ledRow;
    private final LedCyclePanel cyclePanel;
    private final Btn screenOffBtn;

    private int dayRaw = HeadUnitSettings.DAY_BRIGHTNESS_MAX;
    private int nightPct = HeadUnitSettings.DEFAULT_NIGHT_PERCENT;
    private String dayPctText = "100%", nightPctText = HeadUnitSettings.DEFAULT_NIGHT_PERCENT + "%";
    private boolean binding;
    private boolean cycleExpanded;
    private long lastEqInteractionMs;
    private Runnable heightListener;
    private ContentObserver settingsObserver;
    private final Runnable observerRefresh = () -> {
        if (isAttachedToWindow() && isShown()) refresh();
    };

    HardwareSettingsCard(Context c) {
        super(c);
        setWillNotDraw(false);
        setClipChildren(false);
        sliderValue.setTextAlign(Paint.Align.RIGHT);

        daySlider = Ui.place(this,
                new SliderView(c, 8, 14).range(HeadUnitSettings.DAY_BRIGHTNESS_MIN, HeadUnitSettings.DAY_BRIGHTNESS_MAX, 1),
                19, DAY_SLIDER_Y, 294, 48);
        daySlider.setContentDescription("Day brightness");
        daySlider.listener(new SliderView.Listener() {
            @Override public void onStart() {}

            @Override public void onChange(float v) {
                if (binding) return;
                setDayRaw(HeadUnitSettings.clampDayBrightness(Math.round(v)));
                invalidate(19, 38, 313, 64);
                HeadUnitSettings.setDayBrightness(getContext(), dayRaw);
            }

            @Override public void onStop(float v) {
                if (binding) return;
                setDayRaw(HeadUnitSettings.clampDayBrightness(Math.round(v)));
                invalidate(19, 38, 313, 64);
                HeadUnitSettings.setDayBrightness(getContext(), dayRaw);
            }
        });

        nightSlider = Ui.place(this,
                new SliderView(c, 8, 14).range(HeadUnitSettings.NIGHT_PERCENT_MIN, HeadUnitSettings.NIGHT_PERCENT_MAX, 1),
                19, NIGHT_SLIDER_Y, 294, 48);
        nightSlider.setContentDescription("Night brightness");
        nightSlider.listener(new SliderView.Listener() {
            @Override public void onStart() {}

            @Override public void onChange(float v) {
                if (binding) return;
                setNightPct(HeadUnitSettings.clampNightPercent(Math.round(v)));
                invalidate(19, 116, 313, 142);
                HeadUnitSettings.setNightBrightnessPercent(getContext(), nightPct);
            }

            @Override public void onStop(float v) {
                if (binding) return;
                setNightPct(HeadUnitSettings.clampNightPercent(Math.round(v)));
                invalidate(19, 116, 313, 142);
                HeadUnitSettings.setNightBrightnessPercent(getContext(), nightPct);
            }
        });

        keyBeepRow = Ui.place(this, new ToggleRow(c, "Key beep",
                on -> HeadUnitSettings.setKeyBeep(getContext(), on)), 0, BEEP_Y, CARD_W, ROW_H);
        reverseMirrorRow = Ui.place(this, new ToggleRow(c, "Reverse mirror",
                on -> HeadUnitSettings.setReverseMirror(getContext(), on)), 0, MIRROR_Y, CARD_W, ROW_H);
        reverseMuteRow = Ui.place(this, new ToggleRow(c, "Mute in reverse",
                on -> HeadUnitSettings.setReverseMute(getContext(), on)), 0, MUTE_REV_Y, CARD_W, ROW_H);
        antennaPowerRow = Ui.place(this, new ToggleRow(c, "Antenna power", "Turning off may require reboot",
                on -> HeadUnitSettings.setAntennaPower(getContext(), on)), 0, ANTENNA_Y, CARD_W, ANTENNA_ROW_H);

        eqRow = Ui.place(this, new EqRow(c, preset -> {
            lastEqInteractionMs = SystemClock.uptimeMillis();
            Context ctx = getContext();
            HeadUnitSettings.setEqPreset(ctx, preset);
            int[] bands = HeadUnitSettings.presetBands(ctx, preset);
            if (preset == HeadUnitSettings.EQ_USER) {
                HeadUnitSettings.setBass(ctx, bands[HeadUnitSettings.BAND_BASS]);
                HeadUnitSettings.setMid(ctx, bands[HeadUnitSettings.BAND_MID]);
                HeadUnitSettings.setTreble(ctx, bands[HeadUnitSettings.BAND_TREBLE]);
            }
            updateEqCurve(bands[0], bands[1], bands[2], true);
        }), 0, EQ_Y, CARD_W, ROW_H);

        eqCurve = Ui.place(this, new EqCurveView(c, (bandIndex, value, allBands) -> {
            if (binding) return;
            lastEqInteractionMs = SystemClock.uptimeMillis();
            Context ctx = getContext();
            if (eqRow.preset() != HeadUnitSettings.EQ_USER) {
                eqRow.setPreset(HeadUnitSettings.EQ_USER);
                HeadUnitSettings.setUserBands(ctx, allBands[0], allBands[1], allBands[2]);
            } else {
                HeadUnitSettings.setUserBand(ctx, bandIndex, value);
            }
        }), (CARD_W - EQ_CURVE_W) / 2, EQ_CURVE_Y, EQ_CURVE_W, EQ_CURVE_H);

        ledRow = Ui.place(this, new LedSwatchesRow(c, color -> {
            HeadUnitSettings.setLedColor(getContext(), color);
            syncCycleExpanded(color == HeadUnitSettings.LED_CYCLE, true);
        }), 0, LED_Y, CARD_W, LED_ROW_H);

        cyclePanel = Ui.place(this, new LedCyclePanel(c), 0, CYCLE_Y, CARD_W, CYCLE_EXTRA_H);
        cyclePanel.setVisibility(GONE);

        screenOffBtn = Ui.place(this, new Btn(c).label("Screen off", Ui.text(Ui.BOLD, 15.5f)).radius(14),
                19, BASE_SCREEN_OFF_Y, 294, 44);
        screenOffBtn.setContentDescription("Turn display backlight off");
        screenOffBtn.skin((b, th) -> b.colors(th.fill, th.fillActive, th.ink));
        screenOffBtn.setOnClickListener(v -> HeadUnitSettings.setScreenOff(getContext()));

        applyTheme(Theme.DAY);
    }

    private void setDayRaw(int raw) {
        dayRaw = raw;
        dayPctText = HeadUnitSettings.brightnessToPercent(raw) + "%";
    }

    private void setNightPct(int pct) {
        nightPct = pct;
        nightPctText = pct + "%";
    }

    private void updateEqCurve(int bass, int mid, int treble, boolean animate) {
        if (eqCurve != null) eqCurve.setBands(bass, mid, treble, animate);
    }

    void onHeightChanged(Runnable listener) {
        heightListener = listener;
    }

    /** Total height of this card in pixels, matching {@link SettingsSheetView}'s 332 px card grid. */
    int cardHeight() {
        return BASE_CARD_H + (cycleExpanded ? CYCLE_EXTRA_H : 0);
    }

    private void syncCycleExpanded(boolean expanded, boolean animate) {
        if (cycleExpanded == expanded) return;
        cycleExpanded = expanded;
        boolean doAnim = animate && isAttachedToWindow() && isShown();
        if (expanded) {
            cyclePanel.refresh();
            if (doAnim) {
                Ui.slideIn(cyclePanel, 0f, -10f, 220L);
            } else {
                Ui.cancelAnim(cyclePanel);
                cyclePanel.setAlpha(1f);
                cyclePanel.setTranslationY(0f);
                cyclePanel.setVisibility(VISIBLE);
            }
        } else {
            if (doAnim) {
                Ui.slideOut(cyclePanel, 0f, -8f, Ui.DUR_FAST);
            } else {
                Ui.hideNow(cyclePanel);
            }
        }
        int nextBtnY = BASE_SCREEN_OFF_Y + (expanded ? CYCLE_EXTRA_H : 0);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) screenOffBtn.getLayoutParams();
        int oldBtnY = lp != null ? lp.topMargin : nextBtnY;
        Ui.move(screenOffBtn, 19, nextBtnY, 294, 44);
        if (doAnim && oldBtnY != nextBtnY) {
            float startDy = (oldBtnY - nextBtnY) + screenOffBtn.getTranslationY();
            screenOffBtn.animate().cancel();
            screenOffBtn.setTranslationY(startDy);
            screenOffBtn.animate().translationY(0f).setDuration(220L).setInterpolator(Ui.OUT)
                    .withEndAction(null).start();
        } else if (!doAnim) {
            screenOffBtn.animate().cancel();
            screenOffBtn.setTranslationY(0f);
        }
        if (heightListener != null) heightListener.run();
    }

    /** Re-reads all hardware settings off the main thread and updates the card controls when ready. */
    void refresh() {
        HeadUnitSettings.readSnapshotAsync(getContext(), this::applySnapshot);
    }

    private boolean snapshotApplied;

    private void applySnapshot(HeadUnitSettings.Snapshot snap) {
        if (snap == null) return;
        boolean animateEq = snapshotApplied && isAttachedToWindow() && isShown();
        snapshotApplied = true;
        binding = true;
        try {
            if (!daySlider.isSettling()) {
                setDayRaw(snap.dayRaw);
                daySlider.setValue(snap.dayRaw);
            }
            if (!nightSlider.isSettling()) {
                setNightPct(snap.nightPct);
                nightSlider.setValue(snap.nightPct);
            }
            keyBeepRow.set(snap.keyBeep);
            reverseMirrorRow.set(snap.reverseMirror);
            reverseMuteRow.set(snap.reverseMute);
            antennaPowerRow.set(snap.antennaPower);
            boolean eqBusy = eqCurve.dragging()
                    || (lastEqInteractionMs != 0 && SystemClock.uptimeMillis() - lastEqInteractionMs < 600L);
            if (!eqBusy) {
                eqRow.setPreset(snap.eqPreset);
                eqCurve.setBands(snap.eqBands[0], snap.eqBands[1], snap.eqBands[2], animateEq);
            }
            ledRow.setSelectedColor(snap.ledColor);
            cyclePanel.applySnapshot(snap.ledCycleMs, snap.ledCycleRandom, snap.ledCycleMask);
            syncCycleExpanded(snap.ledColor == HeadUnitSettings.LED_CYCLE, false);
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
        Ui.cancelAnim(cyclePanel);
        screenOffBtn.animate().cancel();
        eqCurve.cancelAnimation();
        super.onDetachedFromWindow();
    }

    @Override public void applyTheme(Theme t) {
        card.theme(t);
        eyebrow.setColor(t.ink3);
        sliderLabel.setColor(t.ink);
        sliderValue.setColor(t.ink2);
        daySlider.applyTheme(t);
        nightSlider.applyTheme(t);
        keyBeepRow.applyTheme(t);
        reverseMirrorRow.applyTheme(t);
        reverseMuteRow.applyTheme(t);
        antennaPowerRow.applyTheme(t);
        eqRow.applyTheme(t);
        eqCurve.applyTheme(t);
        ledRow.applyTheme(t);
        cyclePanel.applyTheme(t);
        screenOffBtn.applyTheme(t);
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        card.setBounds(0, 0, w, h);
    }

    @Override protected void onDraw(Canvas c) {
        card.draw(c);
        c.drawText("HEAD UNIT HARDWARE", 19, 27, eyebrow);
        c.drawText("Day brightness", 19, 58, sliderLabel);
        c.drawText(dayPctText, 313, 58, sliderValue);
        c.drawText("Night brightness", 19, 136, sliderLabel);
        c.drawText(nightPctText, 313, 136, sliderValue);
    }

    // -------------------------------------------------------------------------
    // Card row views (self-contained, zero allocations in onDraw)
    // -------------------------------------------------------------------------

    private static final class ToggleRow extends View implements Theme.Themed {
        interface Listener { void onToggle(boolean on); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 18);
        private final TextPaint sub = Ui.text(Ui.REGULAR, 12.5f);
        private final TextPaint value = Ui.text(Ui.MEDIUM, 17);
        private final String title;
        private final String subtitle;
        private boolean on;
        private float animT = 1f;
        private ValueAnimator anim;
        private int hairline, onColor, offColor;

        ToggleRow(Context c, String title, Listener listener) {
            this(c, title, null, listener);
        }

        ToggleRow(Context c, String title, String subtitle, Listener listener) {
            super(c);
            this.title = title;
            this.subtitle = subtitle;
            value.setTextAlign(Paint.Align.RIGHT);
            Ui.press(this);
            setClickable(true);
            setContentDescription(title);
            setOnClickListener(v -> {
                set(!on);
                listener.onToggle(on);
            });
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
            sub.setColor(t.ink3);
            onColor = t.accent;
            offColor = t.ink2;
            hairline = t.hairline;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setColor(hairline);
            c.drawRect(19, 0, 313, 1, paint);
            float base = subtitle == null ? ROW_H / 2f + 6.5f : 30f;
            c.drawText(title, 19, base, label);
            if (subtitle != null) {
                c.drawText(subtitle, 19, 49f, sub);
            }
            if (animT >= 1f) {
                value.setColor(on ? onColor : offColor);
                c.drawText(on ? "On" : "Off", 313, base, value);
            } else {
                float dir = on ? 1f : -1f;
                float outA = Ui.clamp(1f - animT * 2.2f, 0f, 1f);
                float inA = Ui.clamp((animT - 0.15f) / 0.85f, 0f, 1f);
                if (outA > 0.01f) {
                    value.setColor(Theme.alpha(on ? offColor : onColor, outA));
                    c.drawText(on ? "Off" : "On", 313, base - dir * 8f * animT, value);
                }
                if (inA > 0.01f) {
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
        private int preset = 1;
        private int hairline, pillFill, pillStroke, pillInk;

        EqRow(Context c, Listener listener) {
            super(c);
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
            hairline = t.hairline;
            label.setColor(t.ink);
            pillFill = t.accentSoft;
            pillStroke = Theme.alpha(t.accent, t.night ? 0.55f : 0.40f);
            pillInk = t.accent;
            pillText.setColor(pillInk);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(hairline);
            c.drawRect(19, 0, 313, 1, paint);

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
        private final int[] bands = {7, 7, 7};
        private final float[] displayBands = {7f, 7f, 7f};
        private final float[] animStart = {7f, 7f, 7f};
        private final float[] animTarget = {7f, 7f, 7f};

        private boolean dragging;
        private int activeBand = -1;
        private boolean animating;
        private long animStartMs;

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
            return dragging;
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
            cancelAnimation();
            super.onDetachedFromWindow();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            int w = getWidth();
            if (w <= 0) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float x = e.getX();
                    activeBand = x < w / 3f ? 0 : (x < (2f * w) / 3f ? 1 : 2);
                    dragging = true;
                    cancelAnimation();
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    follow(e);
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    if (dragging) follow(e);
                    return true;
                case MotionEvent.ACTION_UP:
                    if (dragging) {
                        follow(e);
                        dragging = false;
                        activeBand = -1;
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                        invalidate();
                        performClick();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        activeBand = -1;
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                        invalidate();
                    }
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

            // Plot lies strictly within y=[PLOT_TOP..PLOT_BOTTOM] (inside straight vertical sides),
            // so clipRect gives identical visual clipping without triggering a GPU stencil buffer.
            c.save();
            c.clipRect(0f, 0f, w, getHeight());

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

    private static final class LedSwatchesRow extends View implements Theme.Themed {
        interface Listener { void onSelect(int colorIndex); }

        // Red, Green, Blue, Yellow, Purple, Cyan, White, Cycle
        private static final int[] SWATCH_IDS = {
                HeadUnitSettings.LED_RED,
                HeadUnitSettings.LED_GREEN,
                HeadUnitSettings.LED_BLUE,
                HeadUnitSettings.LED_YELLOW,
                HeadUnitSettings.LED_PURPLE,
                HeadUnitSettings.LED_CYAN,
                HeadUnitSettings.LED_WHITE,
                HeadUnitSettings.LED_CYCLE
        };
        private static final int[] SWATCH_COLORS = {
                0xFFFF3B30, // Red
                0xFF34C759, // Green
                0xFF0A84FF, // Blue
                0xFFFFCC00, // Yellow
                0xFFAF52DE, // Purple
                0xFF32ADE6, // Cyan
                0xFFF5F5F7, // White
                0xFFFFFFFF  // Cycle (painted via SweepGradient)
        };
        private static final int[] RAINBOW = {
                0xFFFF3B30, 0xFFFFCC00, 0xFF34C759, 0xFF32ADE6, 0xFF0A84FF, 0xFFAF52DE, 0xFFFF3B30
        };

        private static final float SWATCH_R = 13f;
        private static final float RING_R = 16.5f;
        private static final float FIRST_CX = 36f;
        private static final float STRIDE = (313f - 19f - 34f) / (SWATCH_IDS.length - 1);
        private static final float SWATCH_CY = 60f;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cyclePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 18);
        private final TextPaint value = Ui.text(Ui.MEDIUM, 16);
        private final Listener listener;
        private int selected = HeadUnitSettings.LED_WHITE;
        private int hairline, ringColor, valueColor, accentColor;

        LedSwatchesRow(Context c, Listener listener) {
            super(c);
            this.listener = listener;
            value.setTextAlign(Paint.Align.RIGHT);
            cyclePaint.setStyle(Paint.Style.FILL);
            cyclePaint.setShader(new SweepGradient(0f, 0f, RAINBOW, null));
            setClickable(true);
            setSoundEffectsEnabled(false);
            setContentDescription("Button LED colour");
        }

        void setSelectedColor(int color) {
            int clamped = HeadUnitSettings.clampLedColor(color);
            if (selected == clamped) return;
            selected = clamped;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            hairline = t.hairline;
            label.setColor(t.ink);
            valueColor = t.ink2;
            accentColor = t.accent;
            ringColor = t.ink;
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                return e.getY() >= 34f;
            }
            if (action == MotionEvent.ACTION_UP) {
                if (e.getY() >= 30f && e.getY() <= getHeight() + 8f) {
                    int idx = nearestSwatch(e.getX());
                    int colorId = SWATCH_IDS[idx];
                    selected = colorId;
                    invalidate();
                    if (listener != null) listener.onSelect(colorId);
                    performClick();
                }
                return true;
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        private static int nearestSwatch(float x) {
            int best = 0;
            float bestDist = Float.MAX_VALUE;
            for (int i = 0; i < SWATCH_IDS.length; i++) {
                float dist = Math.abs(x - (FIRST_CX + i * STRIDE));
                if (dist < bestDist) {
                    bestDist = dist;
                    best = i;
                }
            }
            return best;
        }

        @Override protected void onDraw(Canvas c) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(hairline);
            c.drawRect(19, 0, 313, 1, paint);

            c.drawText("Button LED", 19, 30, label);
            value.setColor(selected == HeadUnitSettings.LED_CYCLE ? accentColor : valueColor);
            c.drawText(HeadUnitSettings.ledColorLabel(selected), 313, 30, value);

            for (int i = 0; i < SWATCH_IDS.length; i++) {
                float cx = FIRST_CX + i * STRIDE;
                int id = SWATCH_IDS[i];
                if (id == HeadUnitSettings.LED_CYCLE) {
                    c.save();
                    c.translate(cx, SWATCH_CY);
                    c.drawCircle(0f, 0f, SWATCH_R, cyclePaint);
                    c.restore();
                } else {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(SWATCH_COLORS[i]);
                    c.drawCircle(cx, SWATCH_CY, SWATCH_R, paint);
                }
                if (id == HeadUnitSettings.LED_WHITE || id == HeadUnitSettings.LED_CYCLE) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(1f);
                    paint.setColor(hairline);
                    c.drawCircle(cx, SWATCH_CY, SWATCH_R - 0.5f, paint);
                }
                if (id == selected) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f);
                    paint.setColor(ringColor);
                    c.drawCircle(cx, SWATCH_CY, RING_R, paint);
                }
            }
        }
    }

    /** Expandable LED Cycle settings: cycle interval slider, Sequential/Random pill, and 7-color mask chips. */
    private static final class LedCyclePanel extends FrameLayout implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 17);
        private final TextPaint value = Ui.text(Ui.MEDIUM, 17);
        private final SliderView speedSlider;
        private final Btn orderBtn;
        private final LedPaletteChips paletteChips;

        private int cycleMs = HeadUnitSettings.LED_CYCLE_DEFAULT_MS;
        private String cycleSpeedText = HeadUnitSettings.formatLedCycleSpeed(HeadUnitSettings.LED_CYCLE_DEFAULT_MS);
        private boolean randomOrder;
        private boolean binding;
        private int hairline;

        LedCyclePanel(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            value.setTextAlign(Paint.Align.RIGHT);

            speedSlider = Ui.place(this,
                    new SliderView(c, 8, 14).range(
                            HeadUnitSettings.LED_CYCLE_MIN_MS,
                            HeadUnitSettings.LED_CYCLE_MAX_MS,
                            HeadUnitSettings.LED_CYCLE_STEP_MS),
                    19, 30, 294, 40);
            speedSlider.setContentDescription("LED cycle speed");
            speedSlider.listener(new SliderView.Listener() {
                @Override public void onStart() {}

                @Override public void onChange(float v) {
                    if (binding) return;
                    cycleMs = HeadUnitSettings.clampLedCycleMs(Math.round(v));
                    cycleSpeedText = HeadUnitSettings.formatLedCycleSpeed(cycleMs);
                    invalidate(19, 4, 313, 32);
                    HeadUnitSettings.setLedCycleMs(getContext(), cycleMs);
                }

                @Override public void onStop(float v) {
                    if (binding) return;
                    cycleMs = HeadUnitSettings.clampLedCycleMs(Math.round(v));
                    cycleSpeedText = HeadUnitSettings.formatLedCycleSpeed(cycleMs);
                    invalidate(19, 4, 313, 32);
                    HeadUnitSettings.setLedCycleMs(getContext(), cycleMs);
                }
            });

            orderBtn = Ui.place(this, new Btn(c).label("Sequential", Ui.text(Ui.BOLD, 13.5f)).radius(14),
                    217, 77, 96, 28);
            orderBtn.setContentDescription("LED cycle order");
            orderBtn.skin((b, th) -> b.colors(th.accentSoft, Theme.alpha(th.accent, th.night ? 0.38f : 0.28f), th.accent)
                    .stroke(Theme.alpha(th.accent, th.night ? 0.55f : 0.40f), 1f));
            orderBtn.setOnClickListener(v -> {
                randomOrder = !randomOrder;
                orderBtn.label(randomOrder ? "Random" : "Sequential");
                HeadUnitSettings.setLedCycleRandom(getContext(), randomOrder);
            });

            paletteChips = Ui.place(this, new LedPaletteChips(c,
                    mask -> HeadUnitSettings.setLedCycleMask(getContext(), mask)), 0, 106, CARD_W, 40);
        }

        void refresh() {
            Context c = getContext();
            applySnapshot(HeadUnitSettings.ledCycleMs(c), HeadUnitSettings.ledCycleRandom(c), HeadUnitSettings.ledCycleMask(c));
        }

        void applySnapshot(int ms, boolean random, int mask) {
            binding = true;
            try {
                if (!speedSlider.isSettling()) {
                    cycleMs = ms;
                    cycleSpeedText = HeadUnitSettings.formatLedCycleSpeed(ms);
                    speedSlider.setValue(ms);
                }
                randomOrder = random;
                orderBtn.label(randomOrder ? "Random" : "Sequential");
                paletteChips.setMask(mask);
            } finally {
                binding = false;
            }
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            hairline = t.hairline;
            label.setColor(t.ink);
            value.setColor(t.ink2);
            speedSlider.applyTheme(t);
            orderBtn.applyTheme(t);
            paletteChips.applyTheme(t);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(hairline);
            c.drawRect(19, 0, 313, 1, paint);

            c.drawText("Cycle speed", 19, 25, label);
            c.drawText(cycleSpeedText, 313, 25, value);
            c.drawText("Cycle colors", 19, 96, label);
        }
    }

    private static final class LedPaletteChips extends View implements Theme.Themed {
        interface Listener { void onMaskChanged(int mask); }

        private static final int[] COLOR_IDS = {
                HeadUnitSettings.LED_RED,
                HeadUnitSettings.LED_GREEN,
                HeadUnitSettings.LED_BLUE,
                HeadUnitSettings.LED_YELLOW,
                HeadUnitSettings.LED_PURPLE,
                HeadUnitSettings.LED_CYAN,
                HeadUnitSettings.LED_WHITE
        };
        private static final int[] CHIP_COLORS = {
                0xFFFF3B30, // Red
                0xFF34C759, // Green
                0xFF0A84FF, // Blue
                0xFFFFCC00, // Yellow
                0xFFAF52DE, // Purple
                0xFF32ADE6, // Cyan
                0xFFF5F5F7  // White
        };
        private static final boolean[] LIGHT_CHIP = {
                false, false, false, true, false, true, true
        };

        private static final float CHIP_R = 11.5f;
        private static final float RING_R = 15f;
        private static final float FIRST_CX = 35f;
        private static final float STRIDE = (313f - 19f - 32f) / (COLOR_IDS.length - 1);
        private static final float CY = 20f;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint checkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path checkPath = new Path();
        private final Listener listener;
        private int mask = HeadUnitSettings.LED_CYCLE_DEFAULT_MASK;
        private int hairline, ringColor;

        LedPaletteChips(Context c, Listener listener) {
            super(c);
            this.listener = listener;
            checkPaint.setStyle(Paint.Style.STROKE);
            checkPaint.setStrokeWidth(2.2f);
            checkPaint.setStrokeCap(Paint.Cap.ROUND);
            checkPaint.setStrokeJoin(Paint.Join.ROUND);
            setClickable(true);
            setSoundEffectsEnabled(false);
            setContentDescription("LED cycle color palette");
        }

        void setMask(int mask) {
            int sanitized = HeadUnitSettings.sanitizeLedCycleMask(mask);
            if (this.mask == sanitized) return;
            this.mask = sanitized;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            hairline = t.hairline;
            ringColor = t.accent;
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) return true;
            if (action == MotionEvent.ACTION_UP) {
                float y = e.getY();
                if (y >= -6f && y <= getHeight() + 6f) {
                    int idx = nearestChip(e.getX());
                    int nextMask = HeadUnitSettings.toggleColorInCycleMask(mask, COLOR_IDS[idx]);
                    if (nextMask != mask) {
                        mask = nextMask;
                        invalidate();
                        if (listener != null) listener.onMaskChanged(nextMask);
                    }
                    performClick();
                }
                return true;
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        private static int nearestChip(float x) {
            int best = 0;
            float bestDist = Float.MAX_VALUE;
            for (int i = 0; i < COLOR_IDS.length; i++) {
                float dist = Math.abs(x - (FIRST_CX + i * STRIDE));
                if (dist < bestDist) {
                    bestDist = dist;
                    best = i;
                }
            }
            return best;
        }

        @Override protected void onDraw(Canvas c) {
            for (int i = 0; i < COLOR_IDS.length; i++) {
                float cx = FIRST_CX + i * STRIDE;
                int id = COLOR_IDS[i];
                boolean active = HeadUnitSettings.isColorInCycleMask(mask, id);

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(CHIP_COLORS[i]);
                paint.setAlpha(active ? 255 : 64);
                c.drawCircle(cx, CY, CHIP_R, paint);
                paint.setAlpha(255);

                if (id == HeadUnitSettings.LED_WHITE || !active) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(1f);
                    paint.setColor(hairline);
                    c.drawCircle(cx, CY, CHIP_R - 0.5f, paint);
                }
                if (active) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f);
                    paint.setColor(ringColor);
                    c.drawCircle(cx, CY, RING_R, paint);

                    checkPaint.setColor(LIGHT_CHIP[i] ? 0xFF1C1C1E : 0xFFFFFFFF);
                    checkPath.reset();
                    checkPath.moveTo(cx - 4.2f, CY + 0.3f);
                    checkPath.lineTo(cx - 1.2f, CY + 3.4f);
                    checkPath.lineTo(cx + 4.5f, CY - 3.0f);
                    c.drawPath(checkPath, checkPaint);
                }
            }
        }
    }
}
