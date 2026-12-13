package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Looper;
import android.text.TextPaint;
import android.view.Choreographer;
import android.view.View;

/**
 * Driving Mode HUD (x=104, y=468, 256x116 px): unified stadium capsule (76 px tall, R=38 px)
 * anchoring live GPS speed on the left (104 px solo), expanding smoothly rightward (to 174 px)
 * to concentrically cradle the circular EU speed-limit sign (R=32 px, 6 px uniform bezel), and
 * an overhead solid automotive speeding fine capsule (32 px tall, R=16 px) rising 8 px above
 * the speedometer. Driven by a zero-allocation {@link Choreographer} step loop that sleeps at
 * 0% CPU when settled (docs/speed-hud-redesign.md).
 */
final class SpeedHudView extends View implements Theme.Themed {
    static final int X = 104, Y = 468, WIDTH = 256, HEIGHT = 116;

    static final int POD_LEFT = 0;
    static final int POD_TOP = 40;
    static final int POD_H = 76;
    static final int POD_BOTTOM = POD_TOP + POD_H;
    static final float POD_R = 38f;
    static final int POD_CY = 78;
    static final int POD_W_SOLO = 76;
    static final int POD_W_LIMIT = 146;
    static final int SPEED_CX = 38;
    static final int SPEED_OPTICAL_CY = 70;
    static final int UNIT_OPTICAL_CY = 95;

    static final int SIGN_INSET = 6;
    static final float SIGN_OUTER_R = 32f;
    static final float SIGN_INNER_R = 26f;
    static final int SIGN_CX = 108;
    static final int SIGN_CY = 78;

    static final int FINE_TOP = 0;
    static final int FINE_H = 32;
    static final int FINE_BOTTOM = FINE_TOP + FINE_H;
    static final float FINE_R = 16f;
    static final int FINE_CY = 16;
    static final float FINE_MIN_W = 92f;
    static final float FINE_MAX_W = 248f;
    static final float FINE_ICON_CX_OFFSET = 19f;
    static final float FINE_TEXT_X_OFFSET = 32f;
    static final float FINE_RIGHT_PAD = 14f;
    static final float FINE_MAX_TEXT_W = FINE_MAX_W - FINE_TEXT_X_OFFSET - FINE_RIGHT_PAD;

    static final float POD_BORDER_NORMAL = 1.0f;
    static final float POD_BORDER_WARN = 2.0f;

    static final int TIER_NORMAL = 0, TIER_AMBER = 1, TIER_RED = 2;

    private static final long FINE_SHOW_DEBOUNCE_MS = 1500L;
    private static final long FINE_HIDE_DEBOUNCE_MS = 500L;

    private static final float SPEED_ROLL_DUR = 0.150f;
    private static final float SPEED_CROSS_DUR = 0.160f;
    private static final float UNIT_FADE_DUR = 0.180f;
    private static final float SIGN_SHOW_DUR = 0.240f;
    private static final float SIGN_HIDE_DUR = 0.170f;
    private static final float LIMIT_SWAP_DUR = 0.220f;
    private static final float SIGN_PULSE_DUR = 0.240f;
    private static final float TIER_BLEND_DUR = 0.220f;
    private static final float FINE_SHOW_DUR = 0.260f;
    private static final float FINE_HIDE_DUR = 0.200f;
    private static final float FINE_SWAP_DUR = 0.220f;
    private static final float FINE_BUMP_DUR = 0.260f;
    private static final float POD_SPRING_STIFFNESS = 340f;
    private static final float POD_SPRING_DAMPING = 28f;
    private static final float RED_PULSE_PERIOD_S = 1.4f;

    private static final int DAY_SIGN_RED = 0xFFD92B2B, NIGHT_SIGN_RED = 0xFFE03A3A;
    private static final int DAY_SIGN_DISC = 0xFFFFFFFF, NIGHT_SIGN_DISC = 0xFFECEDF2;
    private static final int SIGN_INK = 0xFF0E1013;
    private static final int DAY_SIGN_RIM = 0x18000000, NIGHT_SIGN_RIM = 0x30000000;

    private static final int DAY_SPEED_AMBER = 0xFFC86D00;
    private static final int DAY_SPEED_RED = 0xFFD92B2B;

    private static final int DAY_FINE_CAUTION_FILL = 0xFFF59E0B, NIGHT_FINE_CAUTION_FILL = 0xFFE59008;
    private static final int FINE_CAUTION_INK = 0xFF111214;
    private static final int DAY_FINE_CAUTION_BORDER = 0x1F000000, NIGHT_FINE_CAUTION_BORDER = 0x24000000;
    private static final int NIGHT_FINE_CAUTION_SPEC = 0x24FFFFFF;

    private static final int DAY_FINE_SEVERE_FILL = 0xFFDC2626, NIGHT_FINE_SEVERE_FILL = 0xFFE03131;
    private static final int FINE_SEVERE_INK = 0xFFFFFFFF;
    private static final int FINE_SEVERE_BORDER = 0x24000000;
    private static final int NIGHT_FINE_SEVERE_SPEC = 0x2EFFFFFF;
    private static final int DAY_FINE_HALO = 0xFFDC2626, NIGHT_FINE_HALO = 0xFFFF453A;

    private static final Typeface LIMIT_FACE = Ui.BOLD;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF podRect = new RectF();
    private final RectF fineRect = new RectF();
    private final RectF tmpRect = new RectF();
    private final Path warnTriPath = new Path();

    private final TextPaint speedPaint = crispText(Ui.BOLD, 36, -0.02f, true);
    private final TextPaint unitPaint = crispText(Ui.MEDIUM, 11, 0.05f, false);
    private final TextPaint limitPaint2 = crispText(LIMIT_FACE, 30, 0f, true);
    private final TextPaint limitPaint3 = crispText(LIMIT_FACE, 24, -0.02f, true);
    private final TextPaint finePaint = crispText(Ui.BOLD, 13, 0.01f, true);

    private final int speedBaselineY, unitBaselineY, limitBaseline2Y, limitBaseline3Y, fineBaselineY;
    private final float digitAdvance;

    private final Choreographer choreographer = Choreographer.getInstance();
    private boolean tickerRunning;
    private long lastFrameNanos;

    private final SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (sp, key) -> {
        if (key == null || Units.KEY_IMPERIAL.equals(key)) {
            if (Looper.myLooper() == Looper.getMainLooper()) syncUnits();
            else post(this::syncUnits);
        }
    };

    private Theme theme = Theme.DAY;
    private boolean imperial;
    private boolean shown;

    // Speed & unit state
    private int displayKmh = -2; // sentinel so initial setSpeed(-1) initializes "—"
    private int drawnDisplaySpeed = -2;
    private String speedText = "\u2014", prevSpeedText = "\u2014";
    private final char[] prevSpeedChars = new char[4], currSpeedChars = new char[4];
    private int prevSpeedLen, currSpeedLen;
    private float speedRoll = 1f;
    private float speedRollDur = SPEED_ROLL_DUR;
    private int speedRollDir = 1;
    private boolean speedCrossSlide;

    private String speedUnitText = "km/h", prevUnitText = "km/h";
    private float unitFade = 1f;

    // Pod expansion & speed limit sign state
    private int targetLimitKph;
    private int drawnLimitKph;
    private int drawnLimitDisplay;
    private String limitText = "", prevLimitText = "";
    private boolean prevLimitThreeDigits;
    private float podExpandTarget;
    private final PodSpring podSpring = new PodSpring();
    private float signAppear;
    private float limitSwap = 1f;
    private int limitSwapDir = 1;
    private float signPulse;

    // Overspeed tier & color crossfade + red breathing pulse state
    private int tier = TIER_NORMAL;
    private float tierBlend = 1f;
    private int fromPodFill, toPodFill, curPodFill;
    private int fromPodBorder, toPodBorder, curPodBorder;
    private int fromSpeedColor, toSpeedColor, curSpeedColor;
    private float fromBorderW = POD_BORDER_NORMAL, toBorderW = POD_BORDER_NORMAL, curBorderW = POD_BORDER_NORMAL;
    private float redPulseIntensity;
    private float pulsePhase;

    // Overhead speeding fine state
    private SpeedingFines.FineResult pendingFine;
    private boolean showPending, hidePending;
    private boolean fineShown;
    private boolean fineTargetVisible;
    private String drawnFineLabel = "";
    private String drawnFineText = "";
    private String prevFineText = "";
    private int drawnFineOverKmh;
    private boolean drawnFineSevere;
    private float fineAppear;
    private float fineDrawW = FINE_MIN_W, fineTargetW = FINE_MIN_W;
    private float fineTextSwap = 1f;
    private int fineSwapDir = 1;
    private float fineBump;
    private float fineSevereBlend;

    private final Runnable pulseStep = () -> {
        pulseTickQueued = false;
        if (getVisibility() == VISIBLE && isAttachedToWindow() && !tickerRunning && hasActiveAnimation()) {
            ensureTicker();
        }
    };
    private boolean pulseTickQueued;

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            tickerRunning = false;
            if (getVisibility() != VISIBLE || !isAttachedToWindow()) {
                lastFrameNanos = 0L;
                return;
            }
            float dt = lastFrameNanos == 0L ? (1f / 60f)
                    : Ui.clamp((frameTimeNanos - lastFrameNanos) * 1e-9f, 0.001f, 0.080f);
            lastFrameNanos = frameTimeNanos;
            boolean more = stepAnimations(dt);
            invalidate();
            if (more) {
                if (hasNonPulseAnimation()) {
                    tickerRunning = true;
                    if (choreographer != null) choreographer.postFrameCallback(this);
                } else if (!pulseTickQueued) {
                    pulseTickQueued = true;
                    postDelayed(pulseStep, 80L);
                }
            } else {
                lastFrameNanos = 0L;
            }
        }
    };

    private final Runnable showFineRunnable = new Runnable() {
        @Override public void run() {
            showPending = false;
            if (pendingFine == null || targetLimitKph <= 0) return;
            fineShown = true;
            fineTargetVisible = true;
            applyFine(pendingFine);
            ensureTicker();
            invalidate();
        }
    };

    private final Runnable hideFineRunnable = new Runnable() {
        @Override public void run() {
            hidePending = false;
            if (pendingFine != null) return;
            fineShown = false;
            fineTargetVisible = false;
            if (getVisibility() != VISIBLE) {
                fineAppear = 0f;
                clearDrawnFine();
            }
            ensureTicker();
            invalidate();
        }
    };

    SpeedHudView(Context context) {
        super(context);
        setClickable(false);
        setFocusable(false);

        speedPaint.setTextAlign(Paint.Align.CENTER);
        unitPaint.setTextAlign(Paint.Align.CENTER);
        limitPaint2.setTextAlign(Paint.Align.CENTER);
        limitPaint3.setTextAlign(Paint.Align.CENTER);
        finePaint.setTextAlign(Paint.Align.LEFT);

        digitAdvance = speedPaint.measureText("0");

        Rect bounds = new Rect();
        speedBaselineY = opticalBaseline(speedPaint, "80", SPEED_OPTICAL_CY, bounds);
        unitBaselineY = opticalBaseline(unitPaint, "km/h", UNIT_OPTICAL_CY, bounds);
        limitBaseline2Y = opticalBaseline(limitPaint2, "80", SIGN_CY, bounds);
        limitBaseline3Y = opticalBaseline(limitPaint3, "100", SIGN_CY, bounds);
        fineBaselineY = opticalBaseline(finePaint, "\u20ac100", FINE_CY, bounds);

        // ISO rounded warning triangle centered at (0, 0), ~13.5x12 px
        warnTriPath.moveTo(-1.15f, -4.75f);
        warnTriPath.quadTo(0f, -6.70f, 1.15f, -4.75f);
        warnTriPath.lineTo(6.10f, 3.85f);
        warnTriPath.quadTo(7.20f, 5.70f, 5.05f, 5.70f);
        warnTriPath.lineTo(-5.05f, 5.70f);
        warnTriPath.quadTo(-7.20f, 5.70f, -6.10f, 3.85f);
        warnTriPath.close();

        Context app = context.getApplicationContext();
        prefs = (app != null ? app : context).getSharedPreferences(Units.PREFS_NAME, Context.MODE_PRIVATE);
        imperial = Units.isImperial(context);
        speedUnitText = Units.speedUnit(imperial);
        prevUnitText = speedUnitText;
        setSpeed(-1);

        setAlpha(0f);
        setTranslationY(14f);
        setScaleX(0.95f);
        setScaleY(0.95f);
        setVisibility(GONE);
        applyTheme(Theme.DAY);
    }

    private static TextPaint crispText(Typeface face, int sizePx, float letterSpacing, boolean tnum) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setHinting(Paint.HINTING_ON);
        p.setLinearText(false);
        p.setSubpixelText(false);
        p.setTypeface(face);
        p.setTextSize(sizePx);
        if (letterSpacing != 0f) p.setLetterSpacing(letterSpacing);
        if (tnum) p.setFontFeatureSettings("tnum");
        return p;
    }

    private static int opticalBaseline(TextPaint p, String sample, int centerY, Rect bounds) {
        p.getTextBounds(sample, 0, sample.length(), bounds);
        return Math.round(centerY - (bounds.top + bounds.bottom) * 0.5f);
    }

    static float easeOutCubic(float t) {
        float u = 1f - clamp01(t);
        return 1f - u * u * u;
    }

    static float easeInCubic(float t) {
        float c = clamp01(t);
        return c * c * c;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /** Frame-rate independent exponential smoothing toward target (tau in seconds). */
    static float approach(float cur, float target, float dt, float tau) {
        if (Math.abs(target - cur) < 0.001f) return target;
        float alpha = 1f - (float) Math.exp(-dt / tau);
        float next = cur + (target - cur) * alpha;
        return Math.abs(target - next) < 0.001f ? target : next;
    }

    static float fineLeft(float podDrawW, float fineDrawW) {
        return Math.max(0f, (podDrawW - fineDrawW) * 0.5f);
    }

    static int nextTier(int curTier, int limitKph, int kmh) {
        if (limitKph <= 0 || kmh < 0) return TIER_NORMAL;
        int delta = kmh - limitKph;
        if (curTier == TIER_NORMAL) {
            if (delta >= 10) return TIER_RED;
            if (delta >= 5) return TIER_AMBER;
            return TIER_NORMAL;
        }
        if (curTier == TIER_AMBER) {
            if (delta >= 10) return TIER_RED;
            if (delta <= 3) return TIER_NORMAL;
            return TIER_AMBER;
        }
        // TIER_RED
        if (delta <= 3) return TIER_NORMAL;
        if (delta <= 8) return TIER_AMBER;
        return TIER_RED;
    }

    /** Pure-Java spring state for testing and pod width smoothing. */
    static final class PodSpring {
        float value;
        float velocity;

        void step(float target, float dt) {
            if (Math.abs(value - target) <= 0.001f && Math.abs(velocity) <= 0.01f) {
                value = target;
                velocity = 0f;
                return;
            }
            float accel = POD_SPRING_STIFFNESS * (target - value) - POD_SPRING_DAMPING * velocity;
            velocity += accel * dt;
            value += velocity * dt;
            if (value < 0f) {
                value = 0f;
                if (velocity < 0f) velocity = 0f;
            }
            if (Math.abs(value - target) <= 0.001f && Math.abs(velocity) <= 0.01f) {
                value = target;
                velocity = 0f;
            }
        }

        boolean isSettled(float target) {
            return Math.abs(value - target) <= 0.001f && Math.abs(velocity) <= 0.01f;
        }
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        unitPaint.setColor(t.ink2);
        startTierTransition();
        ensureTicker();
        invalidate();
    }

    void setSpeed(int kmh) {
        if (kmh == displayKmh) return;
        displayKmh = kmh;
        updateSpeedDisplay(getVisibility() == VISIBLE);
        updateTier();
        ensureTicker();
        invalidate();
    }

    void setLimit(int limitKph) {
        int norm = limitKph > 0 ? limitKph : 0;
        if (norm == targetLimitKph) return;
        targetLimitKph = norm;
        boolean visible = getVisibility() == VISIBLE;
        podExpandTarget = norm > 0 ? 1f : 0f;

        if (norm > 0) {
            int prevDrawnKph = drawnLimitKph;
            drawnLimitKph = norm;
            int newDisp = Units.speed(norm, imperial);
            String newText = Integer.toString(newDisp);
            if (visible && prevDrawnKph > 0 && norm != prevDrawnKph && !limitText.isEmpty()) {
                prevLimitText = limitText;
                prevLimitThreeDigits = drawnLimitDisplay >= 100;
                limitSwapDir = (norm > prevDrawnKph) ? +1 : -1;
                limitSwap = 0f;
                signPulse = 1f;
            } else {
                prevLimitText = newText;
                prevLimitThreeDigits = newDisp >= 100;
                limitSwap = 1f;
                signPulse = 0f;
            }
            drawnLimitDisplay = newDisp;
            limitText = newText;
            if (!visible) {
                podSpring.value = 1f;
                podSpring.velocity = 0f;
                signAppear = 1f;
            }
        } else {
            cancelFineTimers();
            pendingFine = null;
            if (fineShown || fineTargetVisible) {
                fineShown = false;
                fineTargetVisible = false;
                if (!visible) {
                    fineAppear = 0f;
                    clearDrawnFine();
                }
            }
            if (!visible) {
                podSpring.value = 0f;
                podSpring.velocity = 0f;
                signAppear = 0f;
                drawnLimitKph = 0;
                drawnLimitDisplay = 0;
                limitText = "";
                prevLimitText = "";
                limitSwap = 1f;
                signPulse = 0f;
            }
        }

        updateTier();
        ensureTicker();
        invalidate();
    }

    private void updateSpeedDisplay(boolean animate) {
        int newVal = displayKmh < 0 ? -1 : Units.speed(displayKmh, imperial);
        if (newVal == drawnDisplaySpeed && currSpeedLen > 0) return;

        String newText = newVal < 0 ? "\u2014" : Integer.toString(newVal);
        int newLen = Math.min(newText.length(), 4);

        if (!animate || currSpeedLen == 0) {
            drawnDisplaySpeed = newVal;
            speedText = newText;
            prevSpeedText = newText;
            currSpeedLen = newLen;
            prevSpeedLen = newLen;
            newText.getChars(0, newLen, currSpeedChars, 0);
            System.arraycopy(currSpeedChars, 0, prevSpeedChars, 0, newLen);
            speedRoll = 1f;
            speedCrossSlide = false;
            return;
        }

        prevSpeedText = speedText;
        prevSpeedLen = currSpeedLen;
        System.arraycopy(currSpeedChars, 0, prevSpeedChars, 0, prevSpeedLen);

        speedText = newText;
        currSpeedLen = newLen;
        newText.getChars(0, newLen, currSpeedChars, 0);

        boolean wasDash = drawnDisplaySpeed < 0;
        boolean isDash = newVal < 0;
        speedRollDir = (newVal > drawnDisplaySpeed) ? +1 : -1;
        speedCrossSlide = (prevSpeedLen != currSpeedLen) || wasDash || isDash;
        speedRollDur = speedCrossSlide ? SPEED_CROSS_DUR : SPEED_ROLL_DUR;
        drawnDisplaySpeed = newVal;
        speedRoll = 0f;
    }

    private void syncLimitDisplay(boolean animate) {
        if (drawnLimitKph <= 0) {
            drawnLimitDisplay = 0;
            limitText = "";
            prevLimitText = "";
            limitSwap = 1f;
            return;
        }
        int newDisp = Units.speed(drawnLimitKph, imperial);
        String newText = Integer.toString(newDisp);
        if (animate && drawnLimitDisplay > 0 && newDisp != drawnLimitDisplay && !limitText.isEmpty()) {
            prevLimitText = limitText;
            prevLimitThreeDigits = drawnLimitDisplay >= 100;
            limitSwapDir = (newDisp > drawnLimitDisplay) ? +1 : -1;
            limitSwap = 0f;
        } else {
            prevLimitText = newText;
            prevLimitThreeDigits = newDisp >= 100;
            limitSwap = 1f;
        }
        drawnLimitDisplay = newDisp;
        limitText = newText;
    }

    private void syncUnits() {
        Units.load(getContext());
        boolean imp = Units.isImperial();
        if (imp == imperial) return;
        imperial = imp;
        boolean animate = getVisibility() == VISIBLE;
        String newUnit = Units.speedUnit(imp);
        if (!newUnit.equals(speedUnitText)) {
            if (animate) {
                prevUnitText = speedUnitText;
                speedUnitText = newUnit;
                unitFade = 0f;
            } else {
                prevUnitText = newUnit;
                speedUnitText = newUnit;
                unitFade = 1f;
            }
        }
        updateSpeedDisplay(animate);
        syncLimitDisplay(animate);
        ensureTicker();
        invalidate();
    }

    /**
     * Updates the overhead speeding fine capsule. Debounces onset by 1.5 s and exit by 0.5 s,
     * while bracket upgrades/downgrades once shown animate immediately.
     */
    void setFine(SpeedingFines.FineResult fine) {
        SpeedingFines.FineResult next = (fine != null && !fine.label.isEmpty() && targetLimitKph > 0)
                ? fine : null;
        if (next != null) {
            if (hidePending) {
                removeCallbacks(hideFineRunnable);
                hidePending = false;
            }
            pendingFine = next;
            boolean midHideReversal = !fineShown && !fineTargetVisible && fineAppear > 0.005f;
            if (fineShown || midHideReversal) {
                fineShown = true;
                boolean changed = !next.label.equals(drawnFineLabel) || next.severe != drawnFineSevere;
                if (!fineTargetVisible) {
                    fineTargetVisible = true;
                    applyFine(next);
                    ensureTicker();
                    invalidate();
                } else if (changed) {
                    applyFine(next);
                    ensureTicker();
                    invalidate();
                } else {
                    drawnFineOverKmh = next.overKmh;
                }
            } else if (!showPending) {
                showPending = true;
                postDelayed(showFineRunnable, FINE_SHOW_DEBOUNCE_MS);
            }
        } else {
            if (showPending) {
                removeCallbacks(showFineRunnable);
                showPending = false;
            }
            pendingFine = null;
            if (fineShown && !hidePending) {
                hidePending = true;
                postDelayed(hideFineRunnable, FINE_HIDE_DEBOUNCE_MS);
            }
        }
    }

    void show(boolean on, boolean immediate) {
        if (shown == on && (!immediate || getVisibility() == (on ? VISIBLE : GONE))) return;
        shown = on;
        animate().cancel();
        if (immediate) {
            if (on) {
                setAlpha(1f);
                setTranslationY(0f);
                setScaleX(1f);
                setScaleY(1f);
                setVisibility(VISIBLE);
                ensureTicker();
            } else {
                setAlpha(0f);
                setTranslationY(14f);
                setScaleX(0.95f);
                setScaleY(0.95f);
                setVisibility(GONE);
                stopTicker();
            }
            return;
        }
        if (on) {
            if (getVisibility() != VISIBLE) {
                setAlpha(0f);
                setTranslationY(14f);
                setScaleX(0.95f);
                setScaleY(0.95f);
                setVisibility(VISIBLE);
            }
            ensureTicker();
            animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(280)
                    .setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
        } else if (getVisibility() == VISIBLE) {
            animate().alpha(0f).translationY(10f).scaleX(0.96f).scaleY(0.96f).setDuration(180)
                    .setInterpolator(Ui.IN).withLayer().withEndAction(() -> {
                        setVisibility(GONE);
                        stopTicker();
                    }).start();
        }
    }

    private void updateTier() {
        int next = nextTier(tier, targetLimitKph, displayKmh);
        if (next != tier) {
            tier = next;
            startTierTransition();
        }
    }

    private static int targetPodFill(Theme t, int tier) {
        if (tier == TIER_AMBER) return Theme.over(Theme.alpha(t.amber, t.night ? 0.14f : 0.10f), t.surface);
        if (tier == TIER_RED) return Theme.over(Theme.alpha(t.red, t.night ? 0.22f : 0.14f), t.surface);
        return t.surface;
    }

    private static int targetPodBorder(Theme t, int tier) {
        if (tier == TIER_AMBER) return Theme.alpha(t.amber, 0.85f);
        if (tier == TIER_RED) return t.red;
        return t.hairline;
    }

    private static int targetSpeedColor(Theme t, int tier) {
        if (tier == TIER_AMBER) return t.night ? t.amber : DAY_SPEED_AMBER;
        if (tier == TIER_RED) return t.night ? t.red : DAY_SPEED_RED;
        return t.ink;
    }

    private static float targetBorderWidth(int tier) {
        return tier == TIER_NORMAL ? POD_BORDER_NORMAL : POD_BORDER_WARN;
    }

    private void startTierTransition() {
        int dstFill = targetPodFill(theme, tier);
        int dstBorder = targetPodBorder(theme, tier);
        int dstSpeed = targetSpeedColor(theme, tier);
        float dstW = targetBorderWidth(tier);

        if (getVisibility() != VISIBLE) {
            fromPodFill = toPodFill = curPodFill = dstFill;
            fromPodBorder = toPodBorder = curPodBorder = dstBorder;
            fromSpeedColor = toSpeedColor = curSpeedColor = dstSpeed;
            fromBorderW = toBorderW = curBorderW = dstW;
            tierBlend = 1f;
            return;
        }
        fromPodFill = curPodFill;
        fromPodBorder = curPodBorder;
        fromSpeedColor = curSpeedColor;
        fromBorderW = curBorderW;
        toPodFill = dstFill;
        toPodBorder = dstBorder;
        toSpeedColor = dstSpeed;
        toBorderW = dstW;
        tierBlend = 0f;
    }

    private void applyFine(SpeedingFines.FineResult next) {
        boolean visible = getVisibility() == VISIBLE;
        boolean firstAppear = !visible || fineAppear <= 0.005f || drawnFineText.isEmpty();
        String newText = Ui.fit(next.label, finePaint, FINE_MAX_TEXT_W);
        float newTargetW = Ui.clamp(FINE_TEXT_X_OFFSET + finePaint.measureText(newText) + FINE_RIGHT_PAD,
                FINE_MIN_W, FINE_MAX_W);

        if (!next.label.equals(drawnFineLabel)) {
            if (!firstAppear && fineAppear > 0.05f) {
                prevFineText = drawnFineText;
                boolean escalating = (next.severe && !drawnFineSevere) || next.overKmh > drawnFineOverKmh;
                fineSwapDir = escalating ? +1 : -1;
                fineTextSwap = 0f;
                if (escalating) fineBump = 1f;
            } else {
                prevFineText = newText;
                fineTextSwap = 1f;
                fineBump = 0f;
            }
            drawnFineLabel = next.label;
            drawnFineText = newText;
            fineTargetW = newTargetW;
            if (firstAppear) fineDrawW = fineTargetW;
        } else if (next.severe != drawnFineSevere && !firstAppear && next.severe) {
            fineBump = 1f;
        }

        drawnFineOverKmh = next.overKmh;
        drawnFineSevere = next.severe;

        if (!visible) {
            fineAppear = fineTargetVisible ? 1f : 0f;
            fineDrawW = fineTargetW;
            fineSevereBlend = drawnFineSevere ? 1f : 0f;
            fineTextSwap = 1f;
            fineBump = 0f;
        } else if (firstAppear) {
            fineSevereBlend = drawnFineSevere ? 1f : 0f;
        }
    }

    private void clearDrawnFine() {
        drawnFineLabel = "";
        drawnFineText = "";
        prevFineText = "";
        drawnFineOverKmh = 0;
        drawnFineSevere = false;
        fineTextSwap = 1f;
        fineBump = 0f;
        fineSevereBlend = 0f;
    }

    private void cancelFineTimers() {
        if (showPending) {
            removeCallbacks(showFineRunnable);
            showPending = false;
        }
        if (hidePending) {
            removeCallbacks(hideFineRunnable);
            hidePending = false;
        }
    }

    private boolean isRedPulseActive() {
        return tier == TIER_RED || (fineTargetVisible && drawnFineSevere);
    }

    private boolean hasNonPulseAnimation() {
        return speedRoll < 1f
                || unitFade < 1f
                || !podSpring.isSettled(podExpandTarget)
                || Math.abs(signAppear - (targetLimitKph > 0 ? 1f : 0f)) > 0.001f
                || limitSwap < 1f
                || signPulse > 0f
                || tierBlend < 1f
                || Math.abs(fineAppear - (fineTargetVisible ? 1f : 0f)) > 0.001f
                || (fineAppear > 0.005f && Math.abs(fineDrawW - fineTargetW) > 0.25f)
                || fineTextSwap < 1f
                || fineBump > 0f
                || Math.abs(fineSevereBlend - (drawnFineSevere ? 1f : 0f)) > 0.001f;
    }

    private boolean hasActiveAnimation() {
        boolean redPulseActive = isRedPulseActive();
        return hasNonPulseAnimation() || redPulseActive || redPulseIntensity > 0.005f;
    }

    private boolean stepAnimations(float dt) {
        if (speedRoll < 1f) {
            speedRoll = Math.min(1f, speedRoll + dt / speedRollDur);
        }
        if (unitFade < 1f) {
            unitFade = Math.min(1f, unitFade + dt / UNIT_FADE_DUR);
        }

        podSpring.step(podExpandTarget, dt);

        if (targetLimitKph > 0) {
            if (signAppear < 1f) signAppear = Math.min(1f, signAppear + dt / SIGN_SHOW_DUR);
        } else {
            if (signAppear > 0f) signAppear = Math.max(0f, signAppear - dt / SIGN_HIDE_DUR);
            if (signAppear <= 0.005f && podSpring.value <= 0.005f && drawnLimitKph != 0) {
                signAppear = 0f;
                drawnLimitKph = 0;
                drawnLimitDisplay = 0;
                limitText = "";
                prevLimitText = "";
                limitSwap = 1f;
                signPulse = 0f;
            }
        }

        if (limitSwap < 1f) {
            limitSwap = Math.min(1f, limitSwap + dt / LIMIT_SWAP_DUR);
        }
        if (signPulse > 0f) {
            signPulse = Math.max(0f, signPulse - dt / SIGN_PULSE_DUR);
        }

        if (tierBlend < 1f) {
            tierBlend = Math.min(1f, tierBlend + dt / TIER_BLEND_DUR);
            float te = easeOutCubic(tierBlend);
            curPodFill = Ui.lerpColor(fromPodFill, toPodFill, te);
            curPodBorder = Ui.lerpColor(fromPodBorder, toPodBorder, te);
            curSpeedColor = Ui.lerpColor(fromSpeedColor, toSpeedColor, te);
            curBorderW = fromBorderW + (toBorderW - fromBorderW) * te;
        }

        boolean redPulseActive = isRedPulseActive();
        redPulseIntensity = approach(redPulseIntensity, redPulseActive ? 1f : 0f, dt, 0.10f);
        if (redPulseIntensity > 0.005f) {
            float twoPi = 2f * (float) Math.PI;
            pulsePhase = (pulsePhase + dt * (twoPi / RED_PULSE_PERIOD_S)) % twoPi;
        } else if (!redPulseActive) {
            redPulseIntensity = 0f;
            pulsePhase = 0f;
        }

        if (fineTargetVisible) {
            if (fineAppear < 1f) fineAppear = Math.min(1f, fineAppear + dt / FINE_SHOW_DUR);
        } else if (fineAppear > 0f) {
            fineAppear = Math.max(0f, fineAppear - dt / FINE_HIDE_DUR);
            if (fineAppear <= 0.005f) {
                fineAppear = 0f;
                clearDrawnFine();
            }
        }

        if (fineAppear > 0.005f && Math.abs(fineDrawW - fineTargetW) > 0.25f) {
            fineDrawW = approach(fineDrawW, fineTargetW, dt, 0.075f);
            if (Math.abs(fineDrawW - fineTargetW) <= 0.25f) fineDrawW = fineTargetW;
        }

        if (fineTextSwap < 1f) {
            fineTextSwap = Math.min(1f, fineTextSwap + dt / FINE_SWAP_DUR);
        }
        if (fineBump > 0f) {
            fineBump = Math.max(0f, fineBump - dt / FINE_BUMP_DUR);
        }

        float severeTarget = drawnFineSevere ? 1f : 0f;
        if (Math.abs(fineSevereBlend - severeTarget) > 0.001f) {
            fineSevereBlend = approach(fineSevereBlend, severeTarget, dt, 0.070f);
        } else {
            fineSevereBlend = severeTarget;
        }

        return hasActiveAnimation();
    }

    private void ensureTicker() {
        if (getVisibility() == VISIBLE && isAttachedToWindow() && !tickerRunning && hasActiveAnimation()) {
            tickerRunning = true;
            lastFrameNanos = 0L;
            if (choreographer != null) choreographer.postFrameCallback(frameCallback);
        }
    }

    private void stopTicker() {
        if (tickerRunning) {
            if (choreographer != null) choreographer.removeFrameCallback(frameCallback);
            tickerRunning = false;
            lastFrameNanos = 0L;
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        syncUnits();
        ensureTicker();
    }

    @Override protected void onDetachedFromWindow() {
        stopTicker();
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        cancelFineTimers();
        animate().cancel();
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE || getVisibility() != VISIBLE) stopTicker();
        else ensureTicker();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) stopTicker();
        else ensureTicker();
    }

    @Override protected void onDraw(Canvas c) {
        float podDrawW = POD_W_SOLO + (POD_W_LIMIT - POD_W_SOLO) * podSpring.value;
        float wave = redPulseIntensity > 0.005f ? (0.5f + 0.5f * (float) Math.sin(pulsePhase)) : 0f;

        // Layer 1: Overhead speeding fine capsule (drawn before pod so it rises from behind it)
        if (fineAppear > 0.005f && (!drawnFineText.isEmpty() || !prevFineText.isEmpty())) {
            float fe = fineTargetVisible ? easeOutCubic(fineAppear) : easeInCubic(fineAppear);
            int fineAlpha255 = Math.round(255f * fe);
            if (fineAlpha255 > 0) {
                float fineTranslateY = 18f * (1f - fe);
                float fineBumpBoost = fineBump > 0f ? 0.065f * (float) Math.sin(Math.PI * (1f - fineBump)) : 0f;
                float fineScale = (0.86f + 0.14f * fe) * (1f + fineBumpBoost);
                float fineLeft = fineLeft(podDrawW, fineDrawW);
                fineRect.set(fineLeft, FINE_TOP, fineLeft + fineDrawW, FINE_BOTTOM);

                boolean fineTransformed = fineTranslateY > 0.05f || Math.abs(fineScale - 1f) > 0.001f;
                if (fineTransformed) {
                    c.save();
                    if (fineTranslateY > 0.05f) c.translate(0f, fineTranslateY);
                    if (Math.abs(fineScale - 1f) > 0.001f) {
                        c.scale(fineScale, fineScale, fineRect.centerX(), FINE_BOTTOM);
                    }
                }

                if (theme.shadowAlpha > 0) {
                    int shA = Math.round(theme.shadowAlpha * fe);
                    if (shA > 0) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(shA << 24);
                        for (int i = theme.shadowReach; i >= 1; i--) {
                            tmpRect.set(
                                    fineRect.left - i + 0.5f,
                                    fineRect.top - i + theme.shadowDy + 0.5f,
                                    fineRect.right + i - 0.5f,
                                    fineRect.bottom + i + theme.shadowDy - 0.5f);
                            c.drawRoundRect(tmpRect, FINE_R + i, FINE_R + i, paint);
                        }
                    }
                }

                if (fineSevereBlend > 0.01f && redPulseIntensity > 0.005f) {
                    float haloAlpha = (theme.night ? (0.10f + 0.14f * wave) : (0.06f + 0.10f * wave))
                            * fineSevereBlend * fe * redPulseIntensity;
                    int ha = Math.round(255f * haloAlpha);
                    if (ha > 0) {
                        paint.setStyle(Paint.Style.STROKE);
                        paint.setStrokeWidth(2.0f);
                        paint.setColor(theme.night ? NIGHT_FINE_HALO : DAY_FINE_HALO);
                        paint.setAlpha(ha);
                        tmpRect.set(fineRect.left - 1.5f, fineRect.top - 1.5f,
                                fineRect.right + 1.5f, fineRect.bottom + 1.5f);
                        c.drawRoundRect(tmpRect, FINE_R + 1.5f, FINE_R + 1.5f, paint);
                    }
                }

                int cautionFill = theme.night ? NIGHT_FINE_CAUTION_FILL : DAY_FINE_CAUTION_FILL;
                int severeFill = theme.night ? NIGHT_FINE_SEVERE_FILL : DAY_FINE_SEVERE_FILL;
                int cautionBorder = theme.night ? NIGHT_FINE_CAUTION_BORDER : DAY_FINE_CAUTION_BORDER;
                int curFineFill = Ui.lerpColor(cautionFill, severeFill, fineSevereBlend);
                int curFineInk = Ui.lerpColor(FINE_CAUTION_INK, FINE_SEVERE_INK, fineSevereBlend);
                int curFineBorder = Ui.lerpColor(cautionBorder, FINE_SEVERE_BORDER, fineSevereBlend);

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(curFineFill);
                paint.setAlpha(fineAlpha255);
                c.drawRoundRect(fineRect, FINE_R, FINE_R, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.0f);
                paint.setColor(curFineBorder);
                paint.setAlpha(Math.round(((curFineBorder >>> 24) & 0xFF) * fe));
                tmpRect.set(fineRect.left + 0.5f, fineRect.top + 0.5f,
                        fineRect.right - 0.5f, fineRect.bottom - 0.5f);
                c.drawRoundRect(tmpRect, FINE_R - 0.5f, FINE_R - 0.5f, paint);

                if (theme.night) {
                    int specColor = Ui.lerpColor(NIGHT_FINE_CAUTION_SPEC, NIGHT_FINE_SEVERE_SPEC, fineSevereBlend);
                    int specA = Math.round(((specColor >>> 24) & 0xFF) * fe);
                    if (specA > 0) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(specColor);
                        paint.setAlpha(specA);
                        c.drawRect(fineRect.left + FINE_R, FINE_TOP + 1f,
                                fineRect.right - FINE_R, FINE_TOP + 2f, paint);
                    }
                }

                // Vector ISO warning triangle + "!" cutout
                c.save();
                c.translate(Math.round(fineLeft + FINE_ICON_CX_OFFSET), FINE_CY);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(curFineInk);
                paint.setAlpha(fineAlpha255);
                c.drawPath(warnTriPath, paint);
                paint.setColor(curFineFill);
                paint.setAlpha(fineAlpha255);
                tmpRect.set(-1.0f, -2.5f, 1.0f, 1.3f);
                c.drawRoundRect(tmpRect, 1.0f, 1.0f, paint);
                c.drawCircle(0f, 3.3f, 1.05f, paint);
                c.restore();

                float fineTextX = fineLeft + FINE_TEXT_X_OFFSET;
                if (fineTextSwap >= 1f) {
                    finePaint.setColor(curFineInk);
                    finePaint.setAlpha(fineAlpha255);
                    c.drawText(drawnFineText, Math.round(fineTextX), fineBaselineY, finePaint);
                } else {
                    float sw = easeOutCubic(fineTextSwap);
                    c.save();
                    c.clipRect(fineLeft + FINE_TEXT_X_OFFSET - 2f, FINE_TOP + 3f,
                            fineLeft + fineDrawW - 10f, FINE_BOTTOM - 3f);
                    if (!prevFineText.isEmpty()) {
                        int pa = Math.round(255f * (1f - sw) * fe);
                        if (pa > 0) {
                            finePaint.setColor(curFineInk);
                            finePaint.setAlpha(pa);
                            c.drawText(prevFineText, fineTextX,
                                    fineBaselineY - fineSwapDir * 10f * sw, finePaint);
                        }
                    }
                    if (!drawnFineText.isEmpty()) {
                        int ca = Math.round(255f * sw * fe);
                        if (ca > 0) {
                            finePaint.setColor(curFineInk);
                            finePaint.setAlpha(ca);
                            c.drawText(drawnFineText, fineTextX,
                                    fineBaselineY + fineSwapDir * 10f * (1f - sw), finePaint);
                        }
                    }
                    c.restore();
                }

                if (fineTransformed) c.restore();
            }
        }

        // Layer 2: Main unified Speed + Limit stadium capsule
        podRect.set(POD_LEFT, POD_TOP, POD_LEFT + podDrawW, POD_BOTTOM);

        if (theme.shadowAlpha > 0) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.shadowAlpha << 24);
            for (int i = theme.shadowReach; i >= 1; i--) {
                tmpRect.set(
                        podRect.left - i + 0.5f,
                        podRect.top - i + theme.shadowDy + 0.5f,
                        podRect.right + i - 0.5f,
                        podRect.bottom + i + theme.shadowDy - 0.5f);
                c.drawRoundRect(tmpRect, POD_R + i, POD_R + i, paint);
            }
        }

        if (tier == TIER_RED && redPulseIntensity > 0.005f) {
            float haloAlpha = (theme.night ? (0.08f + 0.14f * wave) : (0.04f + 0.10f * wave)) * redPulseIntensity;
            int ha = Math.round(255f * haloAlpha);
            if (ha > 0) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2.0f);
                paint.setColor(theme.red);
                paint.setAlpha(ha);
                tmpRect.set(podRect.left - 1.5f, podRect.top - 1.5f,
                        podRect.right + 1.5f, podRect.bottom + 1.5f);
                c.drawRoundRect(tmpRect, POD_R + 1.5f, POD_R + 1.5f, paint);
            }
        }

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(curPodFill);
        c.drawRoundRect(podRect, POD_R, POD_R, paint);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(curBorderW);
        paint.setColor(curPodBorder);
        if (tier == TIER_RED && redPulseIntensity > 0.005f) {
            float rimMul = 1f - redPulseIntensity * (1f - (0.68f + 0.32f * wave));
            paint.setAlpha(Math.round(((curPodBorder >>> 24) & 0xFF) * rimMul));
        }
        float borderInset = curBorderW * 0.5f;
        tmpRect.set(podRect.left + borderInset, podRect.top + borderInset,
                podRect.right - borderInset, podRect.bottom - borderInset);
        c.drawRoundRect(tmpRect, POD_R - borderInset, POD_R - borderInset, paint);

        if ((theme.specular >>> 24) != 0 && tier == TIER_NORMAL && tierBlend >= 1f) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.specular);
            c.drawRect(POD_LEFT + POD_R, POD_TOP + 1f, podRect.right - POD_R, POD_TOP + 2f, paint);
        }

        // Layer 3: Speed numeral (per-digit odometer roll / cross-slide) & unit
        int speedBaseAlpha = (curSpeedColor >>> 24) & 0xFF;
        if (speedRoll >= 1f) {
            speedPaint.setColor(curSpeedColor);
            c.drawText(speedText, SPEED_CX, speedBaselineY, speedPaint);
        } else {
            float e = easeOutCubic(speedRoll);
            c.save();
            c.clipRect(12f, 48f, 92f, 92f);
            if (!speedCrossSlide) {
                float startX = SPEED_CX - (currSpeedLen - 1) * 0.5f * digitAdvance;
                for (int i = 0; i < currSpeedLen; i++) {
                    float colX = startX + i * digitAdvance;
                    if (prevSpeedChars[i] == currSpeedChars[i]) {
                        speedPaint.setColor(curSpeedColor);
                        c.drawText(currSpeedChars, i, 1, Math.round(colX), speedBaselineY, speedPaint);
                    } else {
                        int pa = Math.round(speedBaseAlpha * (1f - e));
                        if (pa > 0) {
                            speedPaint.setColor(curSpeedColor);
                            speedPaint.setAlpha(pa);
                            c.drawText(prevSpeedChars, i, 1, colX,
                                    speedBaselineY - speedRollDir * 11f * e, speedPaint);
                        }
                        int ca = Math.round(speedBaseAlpha * e);
                        if (ca > 0) {
                            speedPaint.setColor(curSpeedColor);
                            speedPaint.setAlpha(ca);
                            c.drawText(currSpeedChars, i, 1, colX,
                                    speedBaselineY + speedRollDir * 11f * (1f - e), speedPaint);
                        }
                    }
                }
            } else {
                int pa = Math.round(speedBaseAlpha * (1f - e));
                if (pa > 0) {
                    speedPaint.setColor(curSpeedColor);
                    speedPaint.setAlpha(pa);
                    c.drawText(prevSpeedText, SPEED_CX,
                            speedBaselineY - speedRollDir * 9f * e, speedPaint);
                }
                int ca = Math.round(speedBaseAlpha * e);
                if (ca > 0) {
                    speedPaint.setColor(curSpeedColor);
                    speedPaint.setAlpha(ca);
                    c.drawText(speedText, SPEED_CX,
                            speedBaselineY + speedRollDir * 9f * (1f - e), speedPaint);
                }
            }
            c.restore();
        }

        if (unitFade >= 1f) {
            unitPaint.setColor(theme.ink2);
            c.drawText(speedUnitText, SPEED_CX, unitBaselineY, unitPaint);
        } else {
            float ue = easeOutCubic(unitFade);
            int unitBaseAlpha = (theme.ink2 >>> 24) & 0xFF;
            int pa = Math.round(unitBaseAlpha * (1f - ue));
            if (pa > 0) {
                unitPaint.setColor(theme.ink2);
                unitPaint.setAlpha(pa);
                c.drawText(prevUnitText, SPEED_CX, unitBaselineY, unitPaint);
            }
            int ca = Math.round(unitBaseAlpha * ue);
            if (ca > 0) {
                unitPaint.setColor(theme.ink2);
                unitPaint.setAlpha(ca);
                c.drawText(speedUnitText, SPEED_CX, unitBaselineY, unitPaint);
            }
        }

        // Layer 4: Concentric EU speed limit sign
        if (signAppear > 0.005f && drawnLimitKph > 0) {
            float se = (targetLimitKph > 0) ? easeOutCubic(signAppear) : easeInCubic(signAppear);
            int signAlpha255 = Math.round(255f * se);
            if (signAlpha255 > 0) {
                float signPulseBoost = signPulse > 0f ? 0.06f * (float) Math.sin(Math.PI * (1f - signPulse)) : 0f;
                float signScale = 0.72f + 0.28f * se + signPulseBoost;
                float signDrawCx = (signAppear >= 0.999f && targetLimitKph > 0)
                        ? SIGN_CX : (SIGN_CX - 10f * (1f - se));

                boolean signScaled = Math.abs(signScale - 1f) > 0.001f;
                if (signScaled) {
                    c.save();
                    c.scale(signScale, signScale, signDrawCx, SIGN_CY);
                }

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.night ? NIGHT_SIGN_RED : DAY_SIGN_RED);
                paint.setAlpha(signAlpha255);
                c.drawCircle(signDrawCx, SIGN_CY, SIGN_OUTER_R, paint);

                int rimColor = theme.night ? NIGHT_SIGN_RIM : DAY_SIGN_RIM;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.0f);
                paint.setColor(rimColor);
                paint.setAlpha(Math.round(((rimColor >>> 24) & 0xFF) * se));
                c.drawCircle(signDrawCx, SIGN_CY, SIGN_OUTER_R - 0.5f, paint);

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.night ? NIGHT_SIGN_DISC : DAY_SIGN_DISC);
                paint.setAlpha(signAlpha255);
                c.drawCircle(signDrawCx, SIGN_CY, SIGN_INNER_R, paint);

                boolean threeDigits = drawnLimitDisplay >= 100;
                if (limitSwap >= 1f) {
                    TextPaint lp = threeDigits ? limitPaint3 : limitPaint2;
                    lp.setColor(SIGN_INK);
                    lp.setAlpha(signAlpha255);
                    c.drawText(limitText, Math.round(signDrawCx),
                            threeDigits ? limitBaseline3Y : limitBaseline2Y, lp);
                } else {
                    float sw = easeOutCubic(limitSwap);
                    c.save();
                    c.clipRect(signDrawCx - 23f, SIGN_CY - 16f, signDrawCx + 23f, SIGN_CY + 16f);
                    if (!prevLimitText.isEmpty()) {
                        int pa = Math.round(255f * (1f - sw) * se);
                        if (pa > 0) {
                            TextPaint plp = prevLimitThreeDigits ? limitPaint3 : limitPaint2;
                            plp.setColor(SIGN_INK);
                            plp.setAlpha(pa);
                            float py = (prevLimitThreeDigits ? limitBaseline3Y : limitBaseline2Y)
                                    - limitSwapDir * 12f * sw;
                            c.drawText(prevLimitText, signDrawCx, py, plp);
                        }
                    }
                    if (!limitText.isEmpty()) {
                        int ca = Math.round(255f * sw * se);
                        if (ca > 0) {
                            TextPaint lp = threeDigits ? limitPaint3 : limitPaint2;
                            lp.setColor(SIGN_INK);
                            lp.setAlpha(ca);
                            float cy = (threeDigits ? limitBaseline3Y : limitBaseline2Y)
                                    + limitSwapDir * 12f * (1f - sw);
                            c.drawText(limitText, signDrawCx, cy, lp);
                        }
                    }
                    c.restore();
                }

                if (signScaled) c.restore();
            }
        }
    }
}
