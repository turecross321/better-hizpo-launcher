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
 * to concentrically cradle the circular EU speed-limit sign (R=32 px, 6 px uniform bezel).
 * Driven by a zero-allocation {@link Choreographer} step loop that sleeps at 0% CPU when
 * settled (docs/speed-hud-redesign.md).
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
    static final float FINE_MAX_W = 248f;

    static final float POD_BORDER_NORMAL = 1.0f;
    static final float POD_BORDER_WARN = 2.0f;

    static final int TIER_NORMAL = 0, TIER_AMBER = 1, TIER_RED = 2;

    private static final float SPEED_ROLL_DUR = 0.150f;
    private static final float SPEED_CROSS_DUR = 0.160f;
    private static final float UNIT_FADE_DUR = 0.180f;
    private static final float SIGN_SHOW_DUR = 0.240f;
    private static final float SIGN_HIDE_DUR = 0.170f;
    private static final float LIMIT_SWAP_DUR = 0.220f;
    private static final float SIGN_PULSE_DUR = 0.240f;
    private static final float PRIORITY_SHOW_DUR = 0.220f;
    private static final float PRIORITY_HIDE_DUR = 0.160f;
    private static final float TIER_BLEND_DUR = 0.220f;
    private static final float POD_SPRING_STIFFNESS = 340f;
    private static final float POD_SPRING_DAMPING = 28f;
    private static final float RED_PULSE_PERIOD_S = 1.4f;

    private static final int DAY_SIGN_RED = 0xFFD92B2B, NIGHT_SIGN_RED = 0xFFE03A3A;
    private static final int DAY_SIGN_DISC = 0xFFFFFFFF, NIGHT_SIGN_DISC = 0xFFECEDF2;
    private static final int SIGN_INK = 0xFF0E1013;
    private static final int DAY_SIGN_RIM = 0x18000000, NIGHT_SIGN_RIM = 0x30000000;
    private static final int DAY_PRIORITY_YELLOW = 0xFFF6C828, NIGHT_PRIORITY_YELLOW = 0xFFE0B422;
    private static final float PRIORITY_OUTER_HALF_DIAG = 20f;
    private static final float PRIORITY_INNER_HALF_DIAG = 13.5f;
    private static final float PRIORITY_OUTER_HALF_SIDE = PRIORITY_OUTER_HALF_DIAG / 1.41421356f;
    private static final float PRIORITY_INNER_HALF_SIDE = PRIORITY_INNER_HALF_DIAG / 1.41421356f;

    private static final int DAY_SPEED_AMBER = 0xFFC86D00;
    private static final int DAY_SPEED_RED = 0xFFD92B2B;

    private static final Typeface LIMIT_FACE = Ui.BOLD;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF podRect = new RectF();
    private final RectF tmpRect = new RectF();

    private final TextPaint speedPaint = crispText(Ui.BOLD, 36, -0.02f, true);
    private final TextPaint unitPaint = crispText(Ui.MEDIUM, 11, 0.05f, false);
    private final TextPaint limitPaint2 = crispText(LIMIT_FACE, 30, 0f, true);
    private final TextPaint limitPaint3 = crispText(LIMIT_FACE, 24, -0.02f, true);

    private final int speedBaselineY, unitBaselineY, limitBaseline2Y, limitBaseline3Y;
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

    // International Vienna Convention priority road (B3/B4) & ended (B5) diamond state
    private PriorityRoadTracker.State targetPriority = PriorityRoadTracker.State.NONE;
    private PriorityRoadTracker.State drawnPriority = PriorityRoadTracker.State.NONE;
    private float priorityAppear;

    // Overspeed tier & color crossfade + red breathing pulse state
    private int tier = TIER_NORMAL;
    private float tierBlend = 1f;
    private int fromPodFill, toPodFill, curPodFill;
    private int fromPodBorder, toPodBorder, curPodBorder;
    private int fromSpeedColor, toSpeedColor, curSpeedColor;
    private float fromBorderW = POD_BORDER_NORMAL, toBorderW = POD_BORDER_NORMAL, curBorderW = POD_BORDER_NORMAL;
    private float redPulseIntensity;
    private float pulsePhase;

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

    SpeedHudView(Context context) {
        super(context);
        setClickable(false);
        setFocusable(false);

        speedPaint.setTextAlign(Paint.Align.CENTER);
        unitPaint.setTextAlign(Paint.Align.CENTER);
        limitPaint2.setTextAlign(Paint.Align.CENTER);
        limitPaint3.setTextAlign(Paint.Align.CENTER);

        digitAdvance = speedPaint.measureText("0");

        Rect bounds = new Rect();
        speedBaselineY = opticalBaseline(speedPaint, "80", SPEED_OPTICAL_CY, bounds);
        unitBaselineY = opticalBaseline(unitPaint, "km/h", UNIT_OPTICAL_CY, bounds);
        limitBaseline2Y = opticalBaseline(limitPaint2, "80", SIGN_CY, bounds);
        limitBaseline3Y = opticalBaseline(limitPaint3, "100", SIGN_CY, bounds);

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

    static boolean isPriorityVisible(PriorityRoadTracker.State s) {
        return s == PriorityRoadTracker.State.PRIORITY || s == PriorityRoadTracker.State.ENDED;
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
        int dstFill = targetPodFill(t, tier);
        int dstBorder = targetPodBorder(t, tier);
        int dstSpeed = targetSpeedColor(t, tier);
        float dstW = targetBorderWidth(tier);
        if (tierBlend >= 1f) {
            fromPodFill = toPodFill = curPodFill = dstFill;
            fromPodBorder = toPodBorder = curPodBorder = dstBorder;
            fromSpeedColor = toSpeedColor = curSpeedColor = dstSpeed;
            fromBorderW = toBorderW = curBorderW = dstW;
        } else {
            toPodFill = dstFill;
            toPodBorder = dstBorder;
            toSpeedColor = dstSpeed;
            toBorderW = dstW;
            float te = easeOutCubic(tierBlend);
            curPodFill = Theme.lerpColor(fromPodFill, toPodFill, te);
            curPodBorder = Theme.lerpColor(fromPodBorder, toPodBorder, te);
            curSpeedColor = Theme.lerpColor(fromSpeedColor, toSpeedColor, te);
            curBorderW = fromBorderW + (toBorderW - fromBorderW) * te;
        }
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

    void setPriorityRoad(PriorityRoadTracker.State state) {
        PriorityRoadTracker.State next = state != null ? state : PriorityRoadTracker.State.NONE;
        if (next == targetPriority) return;
        targetPriority = next;
        boolean visible = getVisibility() == VISIBLE;
        if (isPriorityVisible(next)) {
            drawnPriority = next;
            if (!visible) priorityAppear = 1f;
        } else if (!visible) {
            priorityAppear = 0f;
            drawnPriority = PriorityRoadTracker.State.NONE;
        }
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
        if (tier == TIER_AMBER) return Theme.over(Theme.alpha(t.amber, Theme.lerp(0.10f, 0.14f, t.nightAmount)), t.surface);
        if (tier == TIER_RED) return Theme.over(Theme.alpha(t.red, Theme.lerp(0.14f, 0.22f, t.nightAmount)), t.surface);
        return t.surface;
    }

    private static int targetPodBorder(Theme t, int tier) {
        if (tier == TIER_AMBER) return Theme.alpha(t.amber, 0.85f);
        if (tier == TIER_RED) return t.red;
        return t.hairline;
    }

    private static int targetSpeedColor(Theme t, int tier) {
        if (tier == TIER_AMBER) return t.amberInk;
        if (tier == TIER_RED) return t.redInk;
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

    private boolean isRedPulseActive() {
        return tier == TIER_RED;
    }

    private boolean hasNonPulseAnimation() {
        return speedRoll < 1f
                || unitFade < 1f
                || !podSpring.isSettled(podExpandTarget)
                || Math.abs(signAppear - (targetLimitKph > 0 ? 1f : 0f)) > 0.001f
                || Math.abs(priorityAppear - (isPriorityVisible(targetPriority) ? 1f : 0f)) > 0.001f
                || limitSwap < 1f
                || signPulse > 0f
                || tierBlend < 1f;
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

        if (isPriorityVisible(targetPriority)) {
            if (priorityAppear < 1f) priorityAppear = Math.min(1f, priorityAppear + dt / PRIORITY_SHOW_DUR);
        } else {
            if (priorityAppear > 0f) priorityAppear = Math.max(0f, priorityAppear - dt / PRIORITY_HIDE_DUR);
            if (priorityAppear <= 0.005f && drawnPriority != PriorityRoadTracker.State.NONE) {
                priorityAppear = 0f;
                drawnPriority = PriorityRoadTracker.State.NONE;
            }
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

        // Main unified Speed + Limit stadium capsule
        podRect.set(POD_LEFT, POD_TOP, POD_LEFT + podDrawW, POD_BOTTOM);

        if (theme.shadowAlpha > 0) {
            paint.setStyle(Paint.Style.FILL);
            float n = theme.nightAmount;
            float outerOff = 2f + 3f * n;
            float innerOff = 1f + n;
            float sdy = 1f + n;
            int outerA = Math.min(255, Math.round(5f + 27f * n));
            int innerA = Math.min(255, Math.round(5f + 47f * n));
            paint.setColor(outerA << 24);
            tmpRect.set(podRect.left - outerOff + 0.5f, podRect.top - outerOff + sdy + 0.5f,
                    podRect.right + outerOff - 0.5f, podRect.bottom + outerOff + sdy - 0.5f);
            c.drawRoundRect(tmpRect, POD_R + outerOff, POD_R + outerOff, paint);
            paint.setColor(innerA << 24);
            tmpRect.set(podRect.left - innerOff + 0.5f, podRect.top - innerOff + sdy + 0.5f,
                    podRect.right + innerOff - 0.5f, podRect.bottom + innerOff + sdy - 0.5f);
            c.drawRoundRect(tmpRect, POD_R + innerOff, POD_R + innerOff, paint);
        }

        if (tier == TIER_RED && redPulseIntensity > 0.005f) {
            float haloBase = Theme.lerp(0.04f, 0.08f, theme.nightAmount);
            float haloAmp = Theme.lerp(0.10f, 0.14f, theme.nightAmount);
            float haloAlpha = (haloBase + haloAmp * wave) * redPulseIntensity;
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
                paint.setColor(Theme.lerpColor(DAY_SIGN_RED, NIGHT_SIGN_RED, theme.nightAmount));
                paint.setAlpha(signAlpha255);
                c.drawCircle(signDrawCx, SIGN_CY, SIGN_OUTER_R, paint);

                int rimColor = Theme.lerpColor(DAY_SIGN_RIM, NIGHT_SIGN_RIM, theme.nightAmount);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.0f);
                paint.setColor(rimColor);
                paint.setAlpha(Math.round(((rimColor >>> 24) & 0xFF) * se));
                c.drawCircle(signDrawCx, SIGN_CY, SIGN_OUTER_R - 0.5f, paint);

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Theme.lerpColor(DAY_SIGN_DISC, NIGHT_SIGN_DISC, theme.nightAmount));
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

        // Layer 5: International Vienna Convention Priority Road diamond (B3/B4) & End (B5)
        if (priorityAppear > 0.005f && isPriorityVisible(drawnPriority)) {
            float pe = isPriorityVisible(targetPriority) ? easeOutCubic(priorityAppear) : easeInCubic(priorityAppear);
            int pAlpha = Math.round(255f * pe);
            if (pAlpha > 0) {
                float pScale = 0.76f + 0.24f * pe;
                float cx = podDrawW + 28f - 8f * (1f - pe);
                float cy = POD_CY;
                c.save();
                c.translate(cx, cy);
                if (Math.abs(pScale - 1f) > 0.001f) {
                    c.scale(pScale, pScale);
                }
                c.rotate(45f);

                if (theme.shadowAlpha > 0) {
                    float n = theme.nightAmount;
                    float outerOff = 2f + 2.5f * n;
                    int outerA = Math.min(255, Math.round((5f + 25f * n) * pe));
                    if (outerA > 0) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(outerA << 24);
                        float os = PRIORITY_OUTER_HALF_SIDE + outerOff;
                        tmpRect.set(-os, -os, os, os);
                        c.drawRoundRect(tmpRect, 3.5f + outerOff * 0.5f, 3.5f + outerOff * 0.5f, paint);
                    }
                }

                // White diamond rim
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Theme.lerpColor(DAY_SIGN_DISC, NIGHT_SIGN_DISC, theme.nightAmount));
                paint.setAlpha(pAlpha);
                tmpRect.set(-PRIORITY_OUTER_HALF_SIDE, -PRIORITY_OUTER_HALF_SIDE,
                        PRIORITY_OUTER_HALF_SIDE, PRIORITY_OUTER_HALF_SIDE);
                c.drawRoundRect(tmpRect, 3.0f, 3.0f, paint);

                // Dark hairline border around white rim
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.0f);
                paint.setColor(SIGN_INK);
                paint.setAlpha(Math.round(0x88 * pe));
                tmpRect.set(-PRIORITY_OUTER_HALF_SIDE + 0.5f, -PRIORITY_OUTER_HALF_SIDE + 0.5f,
                        PRIORITY_OUTER_HALF_SIDE - 0.5f, PRIORITY_OUTER_HALF_SIDE - 0.5f);
                c.drawRoundRect(tmpRect, 2.6f, 2.6f, paint);

                // Golden yellow inner diamond
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Theme.lerpColor(DAY_PRIORITY_YELLOW, NIGHT_PRIORITY_YELLOW, theme.nightAmount));
                paint.setAlpha(pAlpha);
                tmpRect.set(-PRIORITY_INNER_HALF_SIDE, -PRIORITY_INNER_HALF_SIDE,
                        PRIORITY_INNER_HALF_SIDE, PRIORITY_INNER_HALF_SIDE);
                c.drawRoundRect(tmpRect, 1.5f, 1.5f, paint);

                // End of priority road (B5): 3 crisp dark diagonal bars from bottom-left to top-right
                if (drawnPriority == PriorityRoadTracker.State.ENDED) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2.0f);
                    paint.setStrokeCap(Paint.Cap.BUTT);
                    paint.setColor(SIGN_INK);
                    paint.setAlpha(pAlpha);
                    float barHalfLen = PRIORITY_OUTER_HALF_SIDE - 1.2f;
                    c.drawLine(-3.6f, -barHalfLen, -3.6f, barHalfLen, paint);
                    c.drawLine(0f, -barHalfLen, 0f, barHalfLen, paint);
                    c.drawLine(3.6f, -barHalfLen, 3.6f, barHalfLen, paint);
                }

                c.restore();
            }
        }
    }
}
