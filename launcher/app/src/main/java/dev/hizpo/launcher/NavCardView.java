package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.format.DateFormat;
import android.view.View;

import java.util.Arrays;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * The next-maneuver page of the bottom right card of the home screen (swipe from the trip page): a big picture of the maneuver in a coloured tile
 * (it adapts to the situation: turns, slight and sharp turns, forks, ramps, merges, u-turns, roundabouts drawn with
 * the exit to take and the way traffic goes round, see {@link Maneuver}), the distance in large type, the road, a
 * short sentence, a bar that fills as the maneuver comes closer, and an optional bottom strip with ETA, remaining distance,
 * live CAN fuel reach badge, and nearest gas station hint. Draws without allocating; invalidates only
 * when {@link NavFeed.NavInfo}, trip context, or {@link Theme} changes.
 */
final class NavCardView extends View implements Theme.Themed {
    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        card.setBounds(0, 0, w, h);
        super.onSizeChanged(w, h, ow, oh);
        if (w != lastWidth || h != lastHeight) {
            lastWidth = w;
            lastHeight = h;
            refitText();
        }
    }

    static final int WIDTH = 332;
    private static final int COMPACT_MAX_H = 310;
    private static final float TILE_L = 19f, TEXT_PAD_R = 19f;
    private static final float ICON_SCALE = 0.68f;        // the icon is drawn in a 100 x 100 grid
    private static final float BAR_FULL_M = 300f, BAR_BOTTOM = 40f;
    private static final long TICK_MS = 200L;
    private static final long TURN_ANIM_MS = 280L;

    /** Where the car's speed comes from for the countdown (m/s); set by the activity. */
    interface Speed { float mps(); }

    private final CardDrawable card = new CardDrawable(22f);
    private final Paint tilePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint headPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint surfacePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint thenIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final TextPaint distPaint = Ui.text(Ui.BOLD, 54f, -0.03f);
    private final TextPaint unitPaint = Ui.text(Ui.MEDIUM, 22f);
    private final TextPaint roadPaint = Ui.text(Ui.MEDIUM, 21f);
    private final TextPaint capPaint = Ui.text(Ui.MEDIUM, 15.5f);
    private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f);
    private final TextPaint eyebrowDest = Ui.text(Ui.MEDIUM, 13f);
    private final TextPaint pillPaint = Ui.text(Ui.BOLD, 12f);
    private final TextPaint thenStep2Paint = Ui.text(Ui.MEDIUM, 11.5f);
    private final TextPaint trayPrimaryPaint = Ui.text(Ui.MEDIUM, 14.5f);
    private final TextPaint traySubPaint = Ui.text(Ui.REGULAR, 12.5f);
    private final TextPaint colValPaint = Ui.text(Ui.BOLD, 20f, -0.02f);
    private final TextPaint colLblPaint = Ui.text(Ui.REGULAR, 12f);
    private final TextPaint gasRowPaint = Ui.text(Ui.MEDIUM, 14f);

    private final RectF tileRect = new RectF();
    private final RectF barRect = new RectF();
    private final RectF pillRect = new RectF();
    private final RectF trayRect = new RectF();
    private final RectF gasRect = new RectF();
    private final RectF oval = new RectF();
    private final RectF iconBounds = new RectF();
    private final RectF tmpBounds = new RectF();
    private final Rect dstRect = new Rect();
    private final Path active = new Path(), dim = new Path(), head = new Path(), thenIconPath = new Path();
    private float iconOffsetX, iconOffsetY;
    private final Drawable fuelIcon;
    private int lastFuelTint;
    private boolean fuelTintSet;
    private final Calendar arrivalCal = Calendar.getInstance();
    private final StringBuilder fmtSb = new StringBuilder(32);
    private boolean is24Hour;
    private int lastArrivalMinute = -1;
    private long lastArrivalCheckMs;

    private NavFeed.NavInfo info = NavFeed.NavInfo.INACTIVE;
    private byte[] lastPng;
    private Bitmap iconBmp;
    private String rawCaption = "";
    private String currentRoad = "", nearestFuelLabel = "";
    private int rangeKm = HomeState.NONE;

    private String eyebrowLeftText = "NEXT TURN", eyebrowRightText = "";
    private float eyebrowRightW;
    private String distNum = "", distUnit = "", roadText = "", capText = "";
    private String thenPillText = "", thenStep2Text = "";
    private float thenPillW;
    private boolean hasThenIcon;
    private String trayPrimaryText = "", traySubText = "", reachBadgeText = "";
    private float reachBadgeW;
    private String col1Val = "--", col1Lbl = "ETA", col2Val = "--", col2Lbl = "Remaining", col3Val = "--", col3Lbl = "Fuel";
    private String gasRowText = "";

    private FuelFinder.FuelReach reachStatus = FuelFinder.FuelReach.UNKNOWN;
    private int reachMarginKm;
    private boolean showFuelBadge, lowFuelFallback, badgeIsFuelReach, hasCompactTray, hasExpandedCols, hasGasRow;

    private float distNumW;
    private int lastWidth, lastHeight;
    private int ink, ink2, ink3, accent, green, greenSoft, amber, red, track, surface2, hairline, fill;
    private boolean destination;
    private float progress;
    private Speed speed = () -> 0f;
    private final DistanceCountdown countdown = new DistanceCountdown();
    private final SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (sp, key) -> {
        if (key == null || Units.KEY_IMPERIAL.equals(key)) {
            if (Looper.myLooper() == Looper.getMainLooper()) refreshUnits();
            else post(this::refreshUnits);
        }
    };
    private boolean imperial;
    private int lastImpMeters = -1;
    private int lastMetricBucket = Integer.MIN_VALUE;
    private boolean smooth = true, ticking, wantTicks;
    private String shownNum = "", shownUnit = "";
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            ticking = false;
            step();
            schedule();
        }
    };
    private long turnAnimStartMs;
    private float turnEase = 1f;
    private boolean turnAnimActive, turnAnimPosted;
    private final Runnable turnAnimTick = new Runnable() {
        @Override public void run() {
            turnAnimPosted = false;
            if (!turnAnimActive || !info.active) {
                turnEase = 1f;
                turnAnimActive = false;
                return;
            }
            long elapsed = SystemClock.uptimeMillis() - turnAnimStartMs;
            if (elapsed >= TURN_ANIM_MS) {
                turnEase = 1f;
                turnAnimActive = false;
                invalidate();
            } else {
                float t = Math.max(0f, elapsed / (float) TURN_ANIM_MS);
                float inv = 1f - t;
                turnEase = 1f - inv * inv * inv;
                invalidate();
                if (isAttachedToWindow()) {
                    turnAnimPosted = true;
                    postOnAnimation(this);
                }
            }
        }
    };

    NavCardView(Context c) {
        super(c);
        Context app = c.getApplicationContext();
        prefs = (app != null ? app : c).getSharedPreferences(Units.PREFS_NAME, Context.MODE_PRIVATE);
        imperial = Units.isImperial(c);
        is24Hour = DateFormat.is24HourFormat(c);
        Drawable d = c.getDrawable(R.drawable.ic_fuel);
        fuelIcon = d != null ? d.mutate() : null;
        bmpPaint.setColorFilter(new PorterDuffColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN));

        distPaint.setFontFeatureSettings("tnum"); // equal width digits: nothing shifts while it counts
        unitPaint.setFontFeatureSettings("tnum");
        capPaint.setFontFeatureSettings("tnum");
        trayPrimaryPaint.setFontFeatureSettings("tnum");
        colValPaint.setFontFeatureSettings("tnum");
        eyebrowDest.setTextAlign(Paint.Align.RIGHT);
        colValPaint.setTextAlign(Paint.Align.CENTER);
        colLblPaint.setTextAlign(Paint.Align.CENTER);

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setColor(0xFFFFFFFF);
        dimPaint.setStyle(Paint.Style.STROKE);
        dimPaint.setStrokeCap(Paint.Cap.ROUND);
        dimPaint.setStrokeJoin(Paint.Join.ROUND);
        dimPaint.setColor(0x66FFFFFF);
        headPaint.setStyle(Paint.Style.FILL_AND_STROKE);
        headPaint.setStrokeJoin(Paint.Join.ROUND);
        headPaint.setColor(0xFFFFFFFF);
        barPaint.setStyle(Paint.Style.FILL);
        tilePaint.setStyle(Paint.Style.FILL);
        surfacePaint.setStyle(Paint.Style.FILL);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(1f);
        strokePaint.setStrokeWidth(10f);
        dimPaint.setStrokeWidth(10f);
        thenIconPaint.setStyle(Paint.Style.STROKE);
        thenIconPaint.setStrokeCap(Paint.Cap.ROUND);
        thenIconPaint.setStrokeJoin(Paint.Join.ROUND);
        thenIconPaint.setStrokeWidth(1.8f);
        setWillNotDraw(false);
        headPaint.setStrokeWidth(3f);
        applyTheme(Theme.DAY);
    }

    @Override public void applyTheme(Theme t) {
        card.theme(t);
        ink = t.ink;
        ink2 = t.ink2;
        ink3 = t.ink3;
        accent = t.accent;
        green = t.green;
        greenSoft = t.greenSoft;
        amber = t.amber;
        red = t.red;
        track = t.fill;
        surface2 = t.surface2;
        hairline = t.hairline;
        fill = t.fill;
        distPaint.setColor(t.ink);
        unitPaint.setColor(t.ink2);
        roadPaint.setColor(t.ink);
        capPaint.setColor(t.ink2);
        eyebrow.setColor(t.ink3);
        eyebrowDest.setColor(t.ink2);
        trayPrimaryPaint.setColor(t.ink);
        traySubPaint.setColor(t.ink2);
        colValPaint.setColor(t.ink);
        colLblPaint.setColor(t.ink2);
        gasRowPaint.setColor(t.ink);
        thenStep2Paint.setColor(t.ink3);
        invalidate();
    }

    void setSpeed(Speed s) {
        speed = s != null ? s : () -> 0f;
    }

    /** The countdown only runs while the page is on screen and navigation is active. */
    void setTicking(boolean on) {
        wantTicks = on;
        schedule();
    }

    /** Optional trip context: current driven street, live CAN range in km ({@link HomeState#NONE} if unknown), and nearest gas hint. */
    void setTripContext(String currentRoad, int rangeKm, String nearestFuelLabel) {
        String roadClean = currentRoad != null ? currentRoad.trim() : "";
        String fuelClean = nearestFuelLabel != null ? nearestFuelLabel.trim() : "";
        if (roadClean.equals(this.currentRoad) && rangeKm == this.rangeKm && fuelClean.equals(this.nearestFuelLabel)) {
            return;
        }
        this.currentRoad = roadClean;
        this.rangeKm = rangeKm;
        this.nearestFuelLabel = fuelClean;
        refitText();
        invalidate();
    }

    private void schedule() {
        if (wantTicks && info.active && !ticking && isAttachedToWindow()) {
            ticking = true;
            postDelayed(tick, TICK_MS);
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        arrivalCal.setTimeZone(TimeZone.getDefault());
        boolean h24 = DateFormat.is24HourFormat(getContext());
        if (h24 != is24Hour) {
            is24Hour = h24;
            refitText();
            invalidate();
        }
        refreshUnits();
        schedule();
        if (turnAnimActive && !turnAnimPosted) {
            turnAnimPosted = true;
            postOnAnimation(turnAnimTick);
        }
    }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus) {
            boolean h24 = DateFormat.is24HourFormat(getContext());
            if (h24 != is24Hour) {
                is24Hour = h24;
                refitText();
                invalidate();
            }
        }
    }

    private void refreshUnits() {
        Units.load(getContext());
        boolean imp = Units.isImperial();
        if (imp == imperial) return;
        imperial = imp;
        shownNum = shownUnit = "";
        lastImpMeters = -1;
        lastMetricBucket = Integer.MIN_VALUE;
        refitText();
        if (smooth && countdown.known()) applyDistance(countdown.metres());
        invalidate();
    }

    private void step() {
        if (!info.active) return;
        float m = smooth ? countdown.step(SystemClock.elapsedRealtime(), speed.mps()) : info.distanceMeters;
        applyDistance(m);
        if (info.tripProgress != null && info.tripProgress.etaSeconds > 0) {
            long nowMs = System.currentTimeMillis();
            if (nowMs < lastArrivalCheckMs || nowMs - lastArrivalCheckMs >= 2000L) {
                lastArrivalCheckMs = nowMs;
                int mod = arrivalMinuteOfDay(arrivalCal, info.tripProgress.etaSeconds, nowMs);
                if (mod != lastArrivalMinute) {
                    refitText();
                    invalidate();
                }
            }
        }
    }

    private static int metricBucket(float m) {
        if (m < 0f) return -1;
        if (m < 12f) return 0;
        if (m < 100f) return 1_000 + Math.round(m / 5f);
        if (m < 1000f) return 2_000 + Math.min(100, Math.round(m / 10f));
        if (m < 10_000f) return 3_000 + (int) Math.floor(m / 100f);
        return 100_000 + Math.round(m / 1000f);
    }

    private void applyDistance(float m) {
        if (smooth && m >= 0f) {
            String f0, f1;
            if (imperial) {
                if (m < 12f) {
                    f0 = "Now";
                    f1 = "";
                } else {
                    int roundedM = Math.round(m);
                    if (roundedM == lastImpMeters && !shownNum.isEmpty()) {
                        f0 = shownNum;
                        f1 = shownUnit;
                    } else {
                        lastImpMeters = roundedM;
                        String formatted = Units.formatNavDistance(roundedM, true);
                        int sp = formatted.indexOf(' ');
                        f0 = sp > 0 ? formatted.substring(0, sp) : formatted;
                        f1 = sp > 0 ? formatted.substring(sp + 1) : "";
                    }
                }
            } else {
                int bucket = metricBucket(m);
                if (bucket == lastMetricBucket && !shownNum.isEmpty()) {
                    f0 = shownNum;
                    f1 = shownUnit;
                } else {
                    lastMetricBucket = bucket;
                    String[] f = DistanceCountdown.format(m);
                    f0 = f[0];
                    f1 = f[1];
                }
            }
            if (!f0.equals(shownNum) || !f1.equals(shownUnit)) {
                shownNum = f0;
                shownUnit = f1;
                distNum = shownNum;
                distUnit = shownUnit;
                distNumW = distPaint.measureText(distNum);
                invalidate();
            }
        }
        float p = m < 0f ? 0f : 1f - Math.max(0f, Math.min(m / BAR_FULL_M, 1f));
        if (Math.abs(p - progress) > 0.008f) {
            progress = p;
            invalidate();
        }
    }

    void setNav(NavFeed.NavInfo next) {
        if (next == null) next = NavFeed.NavInfo.INACTIVE;
        if (next.equals(info)) return;
        NavFeed.NavInfo prev = info;
        info = next;
        smooth = DistanceCountdown.metric(next.distance) || next.distance.isEmpty();
        boolean sameManeuver = prev.active
                && prev.turnEvent == next.turnEvent
                && prev.turnSide == next.turnSide
                && prev.turnNumber == next.turnNumber
                && prev.road.equals(next.road);
        boolean newInstruction = next.active && !sameManeuver;
        int key = next.turnEvent * 1000003 + next.turnSide * 10007 + next.turnNumber * 101 + next.road.hashCode();
        if (!sameManeuver || prev.distanceMeters != next.distanceMeters) {
            countdown.update(next.active ? key : 0, next.active ? next.distanceMeters : -1, speed.mps(), SystemClock.elapsedRealtime());
        }

        if (!next.active) {
            removeCallbacks(turnAnimTick);
            turnAnimPosted = false;
            turnAnimActive = false;
            turnEase = 1f;
        } else if (newInstruction) {
            turnAnimStartMs = SystemClock.uptimeMillis();
            turnEase = 0f;
            turnAnimActive = true;
            if (isAttachedToWindow() && !turnAnimPosted) {
                turnAnimPosted = true;
                postOnAnimation(turnAnimTick);
            }
        }

        if (!Arrays.equals(lastPng, next.iconPng)) {
            lastPng = next.iconPng;
            if (iconBmp != null) {
                iconBmp.recycle();
                iconBmp = null;
            }
            if (lastPng != null && lastPng.length > 0) {
                iconBmp = BitmapFactory.decodeByteArray(lastPng, 0, lastPng.length);
            }
        }
        Maneuver m = Maneuver.of(next);
        destination = m.kind == Maneuver.Kind.DESTINATION;
        if (iconBmp == null) buildIcon(m);
        rawCaption = m.caption;
        progress = next.distanceMeters < 0 ? 0f : 1f - Math.max(0f, Math.min(next.distanceMeters / BAR_FULL_M, 1f));
        shownNum = shownUnit = "";
        lastImpMeters = -1;
        lastMetricBucket = Integer.MIN_VALUE;
        refitText();
        if (smooth && countdown.known()) applyDistance(countdown.metres());
        schedule();
        invalidate();
    }

    private boolean isCompact() {
        return lastHeight > 0 && lastHeight < COMPACT_MAX_H;
    }

    private void refitText() {
        boolean compact = isCompact();
        float w = lastWidth > 0 ? lastWidth : WIDTH;
        float tileT = compact ? 34f : 38f;
        float tileS = compact ? 88f : 104f;
        float textX = TILE_L + tileS + 15f;
        float avail = Math.max(40f, w - textX - TEXT_PAD_R);

        tileRect.set(TILE_L, tileT, TILE_L + tileS, tileT + tileS);
        dstRect.set(Math.round(TILE_L + 10f), Math.round(tileT + 10f),
                Math.round(TILE_L + tileS - 10f), Math.round(tileT + tileS - 10f));

        distPaint.setTextSize(compact ? 46f : 54f);
        unitPaint.setTextSize(compact ? 20f : 22f);
        capPaint.setTextSize(compact ? 15f : 15.5f);
        roadPaint.setTextSize(compact ? 19f : 21f);
        eyebrowDest.setTextSize(compact ? 12.5f : 13.5f);

        String activeRoad = !currentRoad.isEmpty() ? currentRoad : info.currentRoad;
        String leftLabel = activeRoad.isEmpty() ? "NEXT TURN" : "ON " + activeRoad.toUpperCase(Locale.US);
        String destName = (info.tripProgress != null && !info.tripProgress.destination.isEmpty())
                ? info.tripProgress.destination.trim() : "";
        if (destName.isEmpty() && info.upcomingSteps != null && !info.upcomingSteps.isEmpty()) {
            String lastRoad = info.upcomingSteps.get(info.upcomingSteps.size() - 1).road.trim();
            if (!lastRoad.isEmpty()) destName = lastRoad;
        }
        String rawDest = !destName.isEmpty() ? "\u2192 " + destName : "";
        float totalEyebrowW = Math.max(40f, w - 2f * TILE_L);
        if (rawDest.isEmpty()) {
            eyebrowRightText = "";
            eyebrowRightW = 0f;
            eyebrowLeftText = Ui.fit(leftLabel, eyebrow, totalEyebrowW);
        } else {
            float leftW = eyebrow.measureText(leftLabel);
            float minLeftW = Math.min(48f, totalEyebrowW * 0.30f);
            float maxDestW = Math.min(totalEyebrowW * 0.72f,
                    Math.max(totalEyebrowW * 0.58f, totalEyebrowW - leftW - 10f));
            maxDestW = Math.max(0f, Math.min(maxDestW, totalEyebrowW - minLeftW - 10f));
            eyebrowRightText = maxDestW > 0f ? Ui.fit(rawDest, eyebrowDest, maxDestW) : "";
            eyebrowRightW = eyebrowRightText.isEmpty() ? 0f : eyebrowDest.measureText(eyebrowRightText);
            float leftAvail = eyebrowRightW > 0f ? Math.max(0f, totalEyebrowW - eyebrowRightW - 10f) : totalEyebrowW;
            eyebrowLeftText = Ui.fit(leftLabel, eyebrow, leftAvail);
        }

        if (imperial && info.distanceMeters > 0) {
            String formatted = Units.formatNavDistance(info.distanceMeters, true);
            int sp = formatted.indexOf(' ');
            if (!(smooth && !shownNum.isEmpty())) {
                distNum = sp > 0 ? formatted.substring(0, sp) : formatted;
                distUnit = sp > 0 ? formatted.substring(sp + 1) : "";
            }
        } else {
            String[] parts = Maneuver.splitDistance(info.distance);
            if (parts[0].isEmpty() && info.distanceMeters >= 0) parts = new String[]{String.valueOf(info.distanceMeters), "m"};
            if (!(smooth && !shownNum.isEmpty())) {
                distNum = parts[0];
                distUnit = parts[1];
            }
        }
        distNumW = distPaint.measureText(distNum);
        if (distNum.isEmpty()) distNum = Ui.fit(info.distance, distPaint, avail);

        String secSuffix = (info.secondsToTurn > 0 && info.secondsToTurn < 3600)
                ? " \u00b7 " + formatSeconds(info.secondsToTurn) : "";
        String combinedCap = rawCaption.isEmpty() ? "" : rawCaption + secSuffix;
        capText = Ui.fit(combinedCap, capPaint, avail);

        NavFeed.Step step0 = (info.upcomingSteps != null && !info.upcomingSteps.isEmpty())
                ? info.upcomingSteps.get(0) : null;
        String rawThen;
        if (step0 != null) {
            rawThen = "Then " + stepLabelOrVerb(step0);
            hasThenIcon = buildMiniManeuverPath(thenIconPath, step0);
        } else {
            rawThen = (info.tripProgress != null && !info.tripProgress.thenText.isEmpty())
                    ? "Then " + info.tripProgress.thenText : "";
            thenIconPath.reset();
            hasThenIcon = false;
        }
        String rawStep2 = (!compact && info.upcomingSteps != null && info.upcomingSteps.size() >= 2)
                ? stepLabelOrVerb(info.upcomingSteps.get(1)) : "";
        if (!rawThen.isEmpty()) {
            float iconPad = hasThenIcon ? 30f : 16f;
            float maxPillW;
            if (compact) {
                maxPillW = Math.min(150f, totalEyebrowW * 0.48f);
            } else if (!rawStep2.isEmpty()) {
                maxPillW = Math.max(60f, avail * 0.62f);
            } else {
                maxPillW = avail;
            }
            thenPillText = Ui.fit(rawThen, pillPaint, Math.max(24f, maxPillW - iconPad));
            thenPillW = pillPaint.measureText(thenPillText) + iconPad;
            float remAfterPill = avail - thenPillW - 6f;
            if (!compact && !rawStep2.isEmpty() && remAfterPill >= 44f) {
                thenStep2Text = Ui.fit("\u2192 " + rawStep2, thenStep2Paint, remAfterPill);
            } else {
                thenStep2Text = "";
            }
        } else {
            thenPillText = "";
            thenPillW = 0f;
            thenStep2Text = "";
        }

        float roadAvailW = Math.max(40f, totalEyebrowW - (compact && !thenPillText.isEmpty() ? thenPillW + 8f : 0f));
        roadText = Ui.fit(info.road, roadPaint, roadAvailW);

        int remainM = info.tripProgress != null ? info.tripProgress.remainingMeters : -1;
        int etaS = info.tripProgress != null ? info.tripProgress.etaSeconds : -1;
        FuelFinder.Reach reach = FuelFinder.evaluateReach(rangeKm, remainM);
        reachStatus = reach.status;
        reachMarginKm = reach.marginKm;
        lowFuelFallback = reachStatus == FuelFinder.FuelReach.UNKNOWN && rangeKm != HomeState.NONE && rangeKm > 0 && rangeKm <= 80;
        showFuelBadge = reachStatus != FuelFinder.FuelReach.UNKNOWN || lowFuelFallback;
        boolean tightOrShort = reachStatus == FuelFinder.FuelReach.TIGHT || reachStatus == FuelFinder.FuelReach.SHORT || lowFuelFallback;

        long nowMs = System.currentTimeMillis();
        lastArrivalCheckMs = nowMs;
        lastArrivalMinute = arrivalMinuteOfDay(arrivalCal, etaS, nowMs);
        String clockStr = lastArrivalMinute >= 0 ? formatMinuteOfDay(lastArrivalMinute, is24Hour, fmtSb) : "";
        String etaStr = formatEta(etaS);
        String remStr = remainM >= 0 ? (imperial ? Units.formatNavDistance(remainM, true) : FuelFinder.formatMeters(remainM)) : "";
        fmtSb.setLength(0);
        if (!clockStr.isEmpty()) fmtSb.append(clockStr);
        if (!etaStr.isEmpty()) {
            if (fmtSb.length() > 0) fmtSb.append(" \u00b7 ");
            fmtSb.append(etaStr);
        }
        if (!remStr.isEmpty()) {
            if (fmtSb.length() > 0) fmtSb.append(" \u00b7 ");
            fmtSb.append(remStr);
        }
        String tripStr = fmtSb.toString();

        String rawBadge;
        if (reachStatus != FuelFinder.FuelReach.UNKNOWN) {
            if (imperial && reachStatus == FuelFinder.FuelReach.SHORT) {
                rawBadge = "Refuel \u00b7 " + Units.distanceKm(reachMarginKm, true) + " mi";
            } else {
                rawBadge = reach.label;
            }
        } else if (lowFuelFallback) {
            rawBadge = "Low \u00b7 " + Units.distanceKm(rangeKm, imperial) + " " + Units.distanceKmUnit(imperial);
        } else {
            rawBadge = "";
        }
        if (showFuelBadge) {
            badgeIsFuelReach = true;
            reachBadgeText = Ui.fit(rawBadge, pillPaint, 134f);
            reachBadgeW = pillPaint.measureText(reachBadgeText) + 18f;
        } else if (!nearestFuelLabel.isEmpty() && !tripStr.isEmpty()) {
            badgeIsFuelReach = false;
            reachBadgeText = Ui.fit(nearestFuelLabel, pillPaint, 134f);
            reachBadgeW = pillPaint.measureText(reachBadgeText) + 18f;
        } else {
            badgeIsFuelReach = false;
            reachBadgeText = "";
            reachBadgeW = 0f;
        }

        float trayAvailW = Math.max(40f, totalEyebrowW - 24f - (reachBadgeW > 0f ? reachBadgeW + 10f : 0f));
        String rawPrimary = !tripStr.isEmpty() ? tripStr
                : (rangeKm != HomeState.NONE && rangeKm > 0
                        ? Units.distanceKm(rangeKm, imperial) + " " + Units.distanceKmUnit(imperial) + " range" : "");
        trayPrimaryText = Ui.fit(rawPrimary, trayPrimaryPaint, trayAvailW);
        String rawSub = (!nearestFuelLabel.isEmpty() && (badgeIsFuelReach || tripStr.isEmpty())) ? nearestFuelLabel : "";
        traySubText = Ui.fit(rawSub, traySubPaint, Math.max(20f, trayAvailW - (fuelIcon != null ? 19f : 0f)));
        hasCompactTray = !trayPrimaryText.isEmpty() || !traySubText.isEmpty() || !reachBadgeText.isEmpty();

        float colMaxW = Math.max(40f, totalEyebrowW / 3f - 8f);
        if (!clockStr.isEmpty()) {
            col1Val = Ui.fit(clockStr, colValPaint, colMaxW);
            col1Lbl = Ui.fit(!etaStr.isEmpty() ? "Arrive \u00b7 " + etaStr : "Arrive", colLblPaint, colMaxW);
        } else {
            col1Val = !etaStr.isEmpty() ? Ui.fit(etaStr, colValPaint, colMaxW) : "--";
            col1Lbl = Ui.fit("Arrive", colLblPaint, colMaxW);
        }
        col2Val = !remStr.isEmpty() ? Ui.fit(remStr, colValPaint, colMaxW) : "--";
        col2Lbl = Ui.fit("Remaining", colLblPaint, colMaxW);
        if (reachStatus != FuelFinder.FuelReach.UNKNOWN) {
            int dispMargin = Units.distanceKm(reachMarginKm, imperial);
            col3Val = Ui.fit((dispMargin >= 0 ? "+" : "") + dispMargin + " " + Units.distanceKmUnit(imperial), colValPaint, colMaxW);
            String rawCol3Lbl = reachStatus == FuelFinder.FuelReach.OK ? "Fuel OK"
                    : reachStatus == FuelFinder.FuelReach.TIGHT ? "Tight fuel" : "Refuel";
            col3Lbl = Ui.fit(rawCol3Lbl, colLblPaint, colMaxW);
        } else if (rangeKm != HomeState.NONE && rangeKm > 0) {
            col3Val = Ui.fit(Units.distanceKm(rangeKm, imperial) + " " + Units.distanceKmUnit(imperial), colValPaint, colMaxW);
            col3Lbl = Ui.fit(lowFuelFallback ? "Low fuel" : "Range", colLblPaint, colMaxW);
        } else {
            col3Val = "--";
            col3Lbl = Ui.fit("Fuel", colLblPaint, colMaxW);
        }
        hasExpandedCols = !etaStr.isEmpty() || !remStr.isEmpty() || (rangeKm != HomeState.NONE && rangeKm > 0);

        String rawGasRow = !nearestFuelLabel.isEmpty() ? nearestFuelLabel
                : (tightOrShort ? "Find gas on route" : "");
        gasRowText = Ui.fit(rawGasRow, gasRowPaint, Math.max(40f, totalEyebrowW - 44f));
        hasGasRow = !gasRowText.isEmpty();
    }

    private static String formatSeconds(int sec) {
        if (sec < 60) return sec + " s";
        return Math.round(sec / 60f) + " min";
    }

    private static String formatEta(int etaSeconds) {
        if (etaSeconds <= 0) return "";
        if (etaSeconds < 60) return "<1 min";
        int totalMin = Math.round(etaSeconds / 60f);
        if (totalMin < 60) return totalMin + " min";
        int h = totalMin / 60;
        int m = totalMin % 60;
        return m == 0 ? h + " h" : h + "h " + m + "m";
    }

    static String formatArrivalTime(int etaSeconds, long nowWallMs, boolean is24Hour) {
        if (etaSeconds <= 0) return "";
        int mod = arrivalMinuteOfDay(Calendar.getInstance(), etaSeconds, nowWallMs);
        return formatMinuteOfDay(mod, is24Hour, new StringBuilder(8));
    }

    private static int arrivalMinuteOfDay(Calendar cal, int etaSeconds, long nowWallMs) {
        if (etaSeconds <= 0) return -1;
        cal.setTimeInMillis(nowWallMs + etaSeconds * 1000L + 30_000L);
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
    }

    private static String formatMinuteOfDay(int minuteOfDay, boolean is24Hour, StringBuilder sb) {
        int h24 = minuteOfDay / 60;
        int min = minuteOfDay % 60;
        sb.setLength(0);
        if (is24Hour) {
            if (h24 < 10) sb.append('0');
            sb.append(h24).append(':');
            if (min < 10) sb.append('0');
            sb.append(min);
        } else {
            int h12 = h24 % 12;
            if (h12 == 0) h12 = 12;
            sb.append(h12).append(':');
            if (min < 10) sb.append('0');
            sb.append(min).append(h24 < 12 ? " AM" : " PM");
        }
        return sb.toString();
    }

    private static int stepDir(NavFeed.Step step) {
        int a = step.turnAngle;
        if (a < 0) return -1;
        if (a > 180 && a < 360) return -1;
        if (a > 0 && a <= 180) return 1;
        return 0;
    }

    private static String stepLabelOrVerb(NavFeed.Step step) {
        String r = step.road != null ? step.road.trim() : "";
        return !r.isEmpty() ? r : stepManeuverVerb(step);
    }

    private static String stepManeuverVerb(NavFeed.Step step) {
        int dir = stepDir(step);
        String side = dir < 0 ? "left" : dir > 0 ? "right" : "";
        switch (step.turnEvent) {
            case NavFeed.TURN_SLIGHT_TURN: return side.isEmpty() ? "bear off" : "slight " + side;
            case NavFeed.TURN_SHARP_TURN: return side.isEmpty() ? "sharp turn" : "sharp " + side;
            case NavFeed.TURN_U_TURN: return "U-turn";
            case NavFeed.TURN_ROUNDABOUT_ENTER:
            case NavFeed.TURN_ROUNDABOUT_EXIT:
            case NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT:
                return step.turnNumber > 0 ? "roundabout " + Maneuver.ordinal(step.turnNumber) + " exit" : "roundabout";
            case NavFeed.TURN_FORK: return side.isEmpty() ? "fork" : "keep " + side;
            case NavFeed.TURN_OFF_RAMP: return side.isEmpty() ? "exit" : "exit " + side;
            case NavFeed.TURN_ON_RAMP: return side.isEmpty() ? "ramp" : "ramp " + side;
            case NavFeed.TURN_MERGE: return side.isEmpty() ? "merge" : "merge " + side;
            case NavFeed.TURN_DESTINATION: return "arrive";
            case NavFeed.TURN_STRAIGHT: return "straight";
            default: return side.isEmpty() ? "continue" : "turn " + side;
        }
    }

    /** Builds a 12x12 mini maneuver vector icon for the "Then" pill; returns true if non-empty. */
    private static boolean buildMiniManeuverPath(Path out, NavFeed.Step step) {
        out.reset();
        int dir = stepDir(step);
        switch (step.turnEvent) {
            case NavFeed.TURN_ROUNDABOUT_ENTER:
            case NavFeed.TURN_ROUNDABOUT_EXIT:
            case NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT:
                out.addCircle(6f, 5.5f, 2.8f, Path.Direction.CW);
                out.moveTo(6f, 10.8f);
                out.lineTo(6f, 8.3f);
                if (dir < 0) {
                    out.moveTo(3.2f, 5.5f);
                    out.lineTo(1.5f, 3.8f);
                } else {
                    out.moveTo(8.8f, 5.5f);
                    out.lineTo(10.5f, 3.8f);
                }
                return true;
            case NavFeed.TURN_U_TURN:
                if (dir <= 0) {
                    out.moveTo(8.5f, 10f);
                    out.lineTo(8.5f, 4.5f);
                    out.quadTo(8.5f, 2f, 6f, 2f);
                    out.quadTo(3.5f, 2f, 3.5f, 4.5f);
                    out.lineTo(3.5f, 9f);
                    out.moveTo(1.7f, 7f);
                    out.lineTo(3.5f, 9.2f);
                    out.lineTo(5.3f, 7f);
                } else {
                    out.moveTo(3.5f, 10f);
                    out.lineTo(3.5f, 4.5f);
                    out.quadTo(3.5f, 2f, 6f, 2f);
                    out.quadTo(8.5f, 2f, 8.5f, 4.5f);
                    out.lineTo(8.5f, 9f);
                    out.moveTo(6.7f, 7f);
                    out.lineTo(8.5f, 9.2f);
                    out.lineTo(10.3f, 7f);
                }
                return true;
            case NavFeed.TURN_SLIGHT_TURN:
                if (dir < 0) {
                    out.moveTo(7.5f, 10.5f);
                    out.lineTo(7.5f, 6.5f);
                    out.lineTo(3.5f, 2.5f);
                    out.moveTo(3.5f, 5.5f);
                    out.lineTo(3.5f, 2.5f);
                    out.lineTo(6.5f, 2.5f);
                } else if (dir > 0) {
                    out.moveTo(4.5f, 10.5f);
                    out.lineTo(4.5f, 6.5f);
                    out.lineTo(8.5f, 2.5f);
                    out.moveTo(5.5f, 2.5f);
                    out.lineTo(8.5f, 2.5f);
                    out.lineTo(8.5f, 5.5f);
                } else {
                    out.moveTo(6f, 10.5f);
                    out.lineTo(6f, 2f);
                    out.moveTo(3.5f, 4.5f);
                    out.lineTo(6f, 2f);
                    out.lineTo(8.5f, 4.5f);
                }
                return true;
            case NavFeed.TURN_SHARP_TURN:
                if (dir < 0) {
                    out.moveTo(8f, 10.5f);
                    out.lineTo(8f, 3.5f);
                    out.lineTo(3.5f, 7.5f);
                    out.moveTo(3.5f, 4.5f);
                    out.lineTo(3.5f, 7.5f);
                    out.lineTo(6.5f, 7.5f);
                } else if (dir > 0) {
                    out.moveTo(4f, 10.5f);
                    out.lineTo(4f, 3.5f);
                    out.lineTo(8.5f, 7.5f);
                    out.moveTo(5.5f, 7.5f);
                    out.lineTo(8.5f, 7.5f);
                    out.lineTo(8.5f, 4.5f);
                } else {
                    out.moveTo(6f, 10.5f);
                    out.lineTo(6f, 2f);
                    out.moveTo(3.5f, 4.5f);
                    out.lineTo(6f, 2f);
                    out.lineTo(8.5f, 4.5f);
                }
                return true;
            case NavFeed.TURN_DESTINATION:
                out.addCircle(6f, 4.5f, 2.2f, Path.Direction.CW);
                out.moveTo(4.2f, 6f);
                out.lineTo(6f, 10f);
                out.lineTo(7.8f, 6f);
                return true;
            case NavFeed.TURN_STRAIGHT:
            case NavFeed.TURN_DEPART:
            case NavFeed.TURN_NAME_CHANGE:
                out.moveTo(6f, 10.5f);
                out.lineTo(6f, 2f);
                out.moveTo(3.5f, 4.5f);
                out.lineTo(6f, 2f);
                out.lineTo(8.5f, 4.5f);
                return true;
            default:
                if (dir < 0) {
                    out.moveTo(8f, 10.5f);
                    out.lineTo(8f, 5f);
                    out.lineTo(2.8f, 5f);
                    out.moveTo(5.2f, 2.6f);
                    out.lineTo(2.5f, 5f);
                    out.lineTo(5.2f, 7.4f);
                } else if (dir > 0) {
                    out.moveTo(4f, 10.5f);
                    out.lineTo(4f, 5f);
                    out.lineTo(9.2f, 5f);
                    out.moveTo(6.8f, 2.6f);
                    out.lineTo(9.5f, 5f);
                    out.lineTo(6.8f, 7.4f);
                } else {
                    out.moveTo(6f, 10.5f);
                    out.lineTo(6f, 2f);
                    out.moveTo(3.5f, 4.5f);
                    out.lineTo(6f, 2f);
                    out.lineTo(8.5f, 4.5f);
                }
                return true;
        }
    }

    private int reachColor() {
        if (reachStatus == FuelFinder.FuelReach.SHORT) return red;
        if (reachStatus == FuelFinder.FuelReach.TIGHT || lowFuelFallback) return amber;
        if (reachStatus == FuelFinder.FuelReach.OK) return green;
        return ink2;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // The picture, in a 100 x 100 grid

    private static float x(float v, int dir) {
        return dir < 0 ? 100f - v : v;
    }

    /** An arrow head with its tip at (tx, ty) pointing along (dx, dy). */
    private void addHead(float tx, float ty, float dx, float dy) {
        float l = (float) Math.hypot(dx, dy);
        dx /= l;
        dy /= l;
        float len = 17f, half = 12.5f;
        float bx = tx - dx * len, by = ty - dy * len;
        head.moveTo(tx, ty);
        head.lineTo(bx - dy * half, by + dx * half);
        head.lineTo(bx + dy * half, by - dx * half);
        head.close();
    }

    private void buildIcon(Maneuver m) {
        active.reset();
        dim.reset();
        head.reset();
        int d = m.dir == 0 ? 1 : m.dir;
        switch (m.kind) {
            case TURN:
                active.moveTo(50, 94);
                active.lineTo(50, 54);
                active.quadTo(50, 36, x(68, d), 36);
                active.lineTo(x(72, d), 36);
                addHead(x(92, d), 36, d, 0);
                dim.moveTo(50, 54);
                dim.lineTo(50, 12);
                break;
            case SLIGHT:
                active.moveTo(50, 94);
                active.lineTo(50, 66);
                active.lineTo(x(70, d), 36);
                addHead(x(84, d), 14, d * 0.566f, -0.824f);
                dim.moveTo(50, 66);
                dim.lineTo(50, 14);
                break;
            case SHARP:
                active.moveTo(x(32, d), 92);
                active.lineTo(x(32, d), 34);
                active.lineTo(x(58, d), 56);
                addHead(x(76, d), 71, d * 0.79f, 0.61f);
                break;
            case UTURN:
                active.moveTo(x(34, d), 94);
                active.lineTo(x(34, d), 44);
                active.quadTo(x(34, d), 16, x(57, d), 16);
                active.quadTo(x(80, d), 16, x(80, d), 44);
                active.lineTo(x(80, d), 62);
                addHead(x(80, d), 84, 0, 1);
                break;
            case FORK:
                active.moveTo(50, 94);
                active.lineTo(50, 58);
                active.lineTo(x(70, d), 34);
                addHead(x(83, d), 17, d * 0.65f, -0.76f);
                dim.moveTo(50, 58);
                dim.lineTo(x(28, d), 30);
                break;
            case OFF_RAMP:
                dim.moveTo(x(36, d), 94);
                dim.lineTo(x(36, d), 10);
                active.moveTo(x(36, d), 94);
                active.lineTo(x(36, d), 66);
                active.lineTo(x(60, d), 38);
                addHead(x(72, d), 20, d * 0.64f, -0.77f);
                break;
            case ON_RAMP:
                dim.moveTo(x(34, d), 94);
                dim.lineTo(x(34, d), 10);
                active.moveTo(x(68, d), 94);
                active.lineTo(x(68, d), 72);
                active.lineTo(x(46, d), 46);
                active.lineTo(x(46, d), 30);
                addHead(x(46, d), 12, 0, -1);
                break;
            case MERGE:
                active.moveTo(50, 94);
                active.lineTo(50, 26);
                addHead(50, 10, 0, -1);
                dim.moveTo(x(80, d), 94);
                dim.lineTo(x(80, d), 70);
                dim.lineTo(50, 42);
                break;
            case ROUNDABOUT:
                buildRoundabout(m);
                break;
            case DESTINATION:
                active.addCircle(50, 36, 17f, Path.Direction.CW);
                active.moveTo(35, 49);
                active.lineTo(50, 86);
                active.lineTo(65, 49);
                break;
            case FERRY:
                active.moveTo(14, 56);
                active.cubicTo(28, 40, 38, 72, 50, 56);
                active.cubicTo(62, 40, 72, 72, 86, 56);
                dim.moveTo(14, 78);
                dim.cubicTo(28, 62, 38, 94, 50, 78);
                dim.cubicTo(62, 62, 72, 94, 86, 78);
                break;
            default: // STRAIGHT
                active.moveTo(50, 94);
                active.lineTo(50, 26);
                addHead(50, 10, 0, -1);
                break;
        }
        centerIconBounds();
    }

    /** Computes the visual bounds (paths + stroke widths) and stores the offset to center the icon in the 100x100 grid. */
    private void centerIconBounds() {
        iconBounds.setEmpty();
        unionPathBounds(dim, dimPaint.getStrokeWidth() * 0.5f);
        unionPathBounds(active, strokePaint.getStrokeWidth() * 0.5f);
        unionPathBounds(head, headPaint.getStrokeWidth() * 0.5f);
        if (!iconBounds.isEmpty()) {
            iconOffsetX = 50f - iconBounds.centerX();
            iconOffsetY = 50f - iconBounds.centerY();
        } else {
            iconOffsetX = 0f;
            iconOffsetY = 0f;
        }
    }

    private void unionPathBounds(Path p, float pad) {
        if (p.isEmpty()) return;
        p.computeBounds(tmpBounds, true);
        tmpBounds.inset(-pad, -pad);
        if (iconBounds.isEmpty()) {
            iconBounds.set(tmpBounds);
        } else {
            iconBounds.union(tmpBounds);
        }
    }

    private void buildRoundabout(Maneuver m) {
        final float cx = 50f, cy = 50f, r = 20f, stem = 9f;
        dim.addCircle(cx, cy, r, Path.Direction.CW);
        // the other arms of a plain four-armed roundabout, for context (only where the chosen exit is one of the four)
        boolean four = m.exitNumber > 0 && m.exitNumber <= 4;
        float chosen = m.exitAngleDeg;
        for (int k = 0; k < 4 && four; k++) {
            float phi = 180f - 90f * k;
            if (k == 0 || Math.abs(RoadGraph.angleDiff(phi, chosen)) < 30f) continue; // the way in; the way out
            float s = (float) Math.sin(Math.toRadians(phi)), c = (float) -Math.cos(Math.toRadians(phi));
            dim.moveTo(cx + s * r, cy + c * r);
            dim.lineTo(cx + s * (r + stem + 8f), cy + c * (r + stem + 8f));
        }
        active.moveTo(cx, 94);
        active.lineTo(cx, cy + r);                       // the way in, up to the bottom of the ring
        if (m.exitNumber > 0 || m.kind == Maneuver.Kind.ROUNDABOUT && m.exitAngleDeg != 0f) {
            float sweep = chosen - 180f;                 // screen degrees, negative = anticlockwise
            if (m.anticlockwise && sweep > 0f) sweep -= 360f;
            if (!m.anticlockwise && sweep < 0f) sweep += 360f;
            sweep = Math.max(-330f, Math.min(sweep, 330f));
            oval.set(cx - r, cy - r, cx + r, cy + r);
            active.addArc(oval, 90f, sweep);
            float s = (float) Math.sin(Math.toRadians(chosen)), c = (float) -Math.cos(Math.toRadians(chosen));
            float sx = cx + s * r, sy = cy + c * r;
            active.moveTo(sx, sy);
            active.lineTo(cx + s * (r + stem), cy + c * (r + stem));
            addHead(cx + s * (r + stem + 16f), cy + c * (r + stem + 16f), s, c);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------

    @Override protected void onDraw(Canvas c) {
        card.draw(c);
        boolean compact = isCompact();
        float w = lastWidth > 0 ? lastWidth : WIDTH;
        float h = getHeight() > 0 ? getHeight() : (compact ? 254f : 352f);
        float left = TILE_L;
        float right = w - TILE_L;

        float tileT = tileRect.top;
        float tileS = tileRect.height();
        float tileR = compact ? 22f : 24f;
        float textX = TILE_L + tileS + 15f;

        float eyebrowY = compact ? 24f : 26f;
        c.drawText(eyebrowLeftText, left, eyebrowY, eyebrow);
        if (!eyebrowRightText.isEmpty()) {
            c.drawText(eyebrowRightText, right, eyebrowY, eyebrowDest);
        }

        float e = turnEase;
        boolean anim = e < 0.999f;
        int iconSave = -1;
        if (anim) {
            float iconScale = 0.82f + 0.18f * e;
            iconSave = c.save();
            c.scale(iconScale, iconScale, tileRect.centerX(), tileRect.centerY());
            int a255 = Math.round(255f * e);
            tilePaint.setColor(destination ? green : accent);
            tilePaint.setAlpha(a255);
            bmpPaint.setAlpha(a255);
            dimPaint.setAlpha(Math.round(0x66 * e));
            strokePaint.setAlpha(a255);
            headPaint.setAlpha(a255);
        } else {
            tilePaint.setColor(destination ? green : accent);
        }
        c.drawRoundRect(tileRect, tileR, tileR, tilePaint);
        if (iconBmp != null && !iconBmp.isRecycled()) {
            c.drawBitmap(iconBmp, null, dstRect, bmpPaint);
        } else {
            int save = c.save();
            float s = tileS * ICON_SCALE / 100f;
            c.translate(TILE_L + (tileS - 100f * s) / 2f, tileT + (tileS - 100f * s) / 2f);
            c.scale(s, s);
            c.translate(iconOffsetX, iconOffsetY);
            c.drawPath(dim, dimPaint);
            c.drawPath(active, strokePaint);
            c.drawPath(head, headPaint);
            c.restoreToCount(save);
        }
        if (iconSave != -1) {
            c.restoreToCount(iconSave);
            tilePaint.setAlpha(255);
            bmpPaint.setAlpha(255);
            dimPaint.setAlpha(0x66);
            strokePaint.setAlpha(255);
            headPaint.setAlpha(255);
        }

        float textDy = anim ? 14f * (1f - e) : 0f;
        if (anim) {
            int a255 = Math.round(255f * e);
            distPaint.setAlpha(a255);
            unitPaint.setAlpha(a255);
            capPaint.setAlpha(a255);
            roadPaint.setAlpha(a255);
        }
        if (!distNum.isEmpty()) {
            float distY = tileT + (compact ? 46f : 50f) + textDy;
            c.drawText(distNum, textX, distY, distPaint);
            if (!distUnit.isEmpty()) c.drawText(distUnit, textX + distNumW + 6f, distY, unitPaint);
        }
        if (!capText.isEmpty()) {
            c.drawText(capText, textX, tileT + (compact ? 72f : 76f) + textDy, capPaint);
        }

        if (compact) {
            if (!roadText.isEmpty()) c.drawText(roadText, left, 146f + textDy, roadPaint);
            if (!thenPillText.isEmpty()) {
                drawThenPill(c, right - thenPillW, 129f + textDy, right, 151f + textDy, e);
            }
            if (anim) {
                distPaint.setAlpha(255);
                unitPaint.setAlpha(255);
                capPaint.setAlpha(255);
                roadPaint.setAlpha(255);
            }
            float barH = 5f;
            float barT = hasCompactTray ? 158f : Math.max(158f, h - BAR_BOTTOM - barH);
            drawProgressBar(c, left, barT, right, barH);
            if (hasCompactTray) {
                drawCompactTray(c, left, 171f, right, Math.min(229f, h - 24f));
            }
        } else {
            if (!thenPillText.isEmpty()) {
                drawThenPill(c, textX, 121f + textDy, textX + thenPillW, 143f + textDy, e);
                if (!thenStep2Text.isEmpty()) {
                    thenStep2Paint.setColor(e < 0.999f ? Theme.alpha(ink3, e) : ink3);
                    c.drawText(thenStep2Text, textX + thenPillW + 6f, 136f + textDy, thenStep2Paint);
                }
            }
            if (!roadText.isEmpty()) c.drawText(roadText, left, 172f + textDy, roadPaint);
            if (anim) {
                distPaint.setAlpha(255);
                unitPaint.setAlpha(255);
                capPaint.setAlpha(255);
                roadPaint.setAlpha(255);
            }
            float barH = 6f;
            boolean hasLanes = info.lanes != null && !info.lanes.isEmpty();
            boolean hasAnyBottom = hasExpandedCols || hasGasRow || hasLanes;
            float barT = hasAnyBottom ? 186f : Math.max(186f, h - BAR_BOTTOM - barH);
            drawProgressBar(c, left, barT, right, barH);
            float nextY = 202f;
            if (hasLanes) {
                drawLaneStrip(c, left, nextY, right, nextY + 34f);
                nextY += 42f;
            }
            if (hasExpandedCols && nextY + 64f <= h - 18f) {
                float colBottom = Math.min(nextY + 72f, h - 18f);
                drawExpandedCols(c, left, nextY, right, colBottom);
                nextY = colBottom + 8f;
            }
            if (hasGasRow && nextY + 36f <= h - 16f) {
                drawGasRow(c, left, nextY, right, Math.min(nextY + 46f, h - 24f));
            }
        }
    }

    private void drawLaneStrip(Canvas c, float l, float t, float r, float b) {
        int count = Math.min(info.lanes.size(), 8);
        if (count <= 0) return;
        trayRect.set(l, t, r, b);
        surfacePaint.setColor(surface2);
        c.drawRoundRect(trayRect, 12f, 12f, surfacePaint);
        float laneW = Math.min(34f, (r - l - 16f) / count);
        float startX = (l + r) / 2f - (laneW * count) / 2f + laneW / 2f;
        float cy = (t + b) / 2f;
        float prevStroke = strokePaint.getStrokeWidth();
        int prevColor = strokePaint.getColor();
        strokePaint.setStrokeWidth(2.6f);
        for (int i = 0; i < count; i++) {
            NavFeed.Lane lane = info.lanes.get(i);
            float cx = startX + i * laneW;
            strokePaint.setColor(lane.highlighted ? accent : Theme.alpha(ink3, 0.45f));
            float deg = laneAngleDeg(lane.shape);
            int save = c.save();
            c.translate(cx, cy);
            c.drawLine(0f, 8f, 0f, 1f, strokePaint);
            c.rotate(deg, 0f, 1f);
            c.drawLine(0f, 1f, 0f, -8f, strokePaint);
            c.drawLine(-4f, -4f, 0f, -8.5f, strokePaint);
            c.drawLine(4f, -4f, 0f, -8.5f, strokePaint);
            c.restoreToCount(save);
        }
        strokePaint.setStrokeWidth(prevStroke);
        strokePaint.setColor(prevColor);
    }

    private static float laneAngleDeg(int shape) {
        switch (shape) {
            case 2: return -28f;
            case 3: return 28f;
            case 4: return -52f;
            case 5: return 52f;
            case 6: return -76f;
            case 7: return 76f;
            case 8: return -145f;
            case 9: return 145f;
            default: return 0f;
        }
    }

    private void drawThenPill(Canvas c, float l, float t, float r, float b, float alpha) {
        pillRect.set(l, t, r, b);
        surfacePaint.setColor(alpha < 0.999f ? Theme.alpha(fill, alpha) : fill);
        c.drawRoundRect(pillRect, 11f, 11f, surfacePaint);
        int txtColor = alpha < 0.999f ? Theme.alpha(ink2, alpha) : ink2;
        pillPaint.setColor(txtColor);
        if (hasThenIcon) {
            thenIconPaint.setColor(txtColor);
            int save = c.save();
            c.translate(l + 7f, t + 5f);
            c.drawPath(thenIconPath, thenIconPaint);
            c.restoreToCount(save);
            c.drawText(thenPillText, l + 22f, t + 15f, pillPaint);
        } else {
            c.drawText(thenPillText, l + 8f, t + 15f, pillPaint);
        }
    }

    private void drawProgressBar(Canvas c, float left, float barT, float right, float barH) {
        barPaint.setColor(track);
        barRect.set(left, barT, right, barT + barH);
        c.drawRoundRect(barRect, barH / 2f, barH / 2f, barPaint);
        if (progress > 0.005f) {
            barPaint.setColor(destination ? green : accent);
            barRect.set(left, barT, left + (right - left) * progress, barT + barH);
            c.drawRoundRect(barRect, barH / 2f, barH / 2f, barPaint);
        }
    }

    private void drawCompactTray(Canvas c, float left, float top, float right, float bottom) {
        if (bottom - top < 34f) return;
        trayRect.set(left, top, right, bottom);
        surfacePaint.setColor(surface2);
        c.drawRoundRect(trayRect, 14f, 14f, surfacePaint);
        borderPaint.setColor(hairline);
        c.drawRoundRect(trayRect, 14f, 14f, borderPaint);

        float cy = (top + bottom) / 2f;
        if (!reachBadgeText.isEmpty()) {
            float pL = right - 10f - reachBadgeW;
            float pT = cy - 14f;
            float pB = cy + 14f;
            pillRect.set(pL, pT, right - 10f, pB);
            if (badgeIsFuelReach) {
                if (reachStatus == FuelFinder.FuelReach.OK) {
                    surfacePaint.setColor(greenSoft);
                    pillPaint.setColor(green);
                } else {
                    surfacePaint.setColor(reachColor());
                    pillPaint.setColor(0xFFFFFFFF);
                }
            } else {
                surfacePaint.setColor(fill);
                pillPaint.setColor(ink);
            }
            c.drawRoundRect(pillRect, 14f, 14f, surfacePaint);
            c.drawText(reachBadgeText, pL + 9f, cy + 4.5f, pillPaint);
        }

        float textLeft = left + 12f;
        float trayH = bottom - top;
        if (!trayPrimaryText.isEmpty() && !traySubText.isEmpty() && trayH >= 48f) {
            c.drawText(trayPrimaryText, textLeft, top + 24f, trayPrimaryPaint);
            drawGasText(c, textLeft, top + 44f, traySubText, traySubPaint);
        } else if (!trayPrimaryText.isEmpty()) {
            c.drawText(trayPrimaryText, textLeft, cy + 5f, trayPrimaryPaint);
        } else if (!traySubText.isEmpty()) {
            drawGasText(c, textLeft, cy + 4.5f, traySubText, traySubPaint);
        }
    }

    private void drawExpandedCols(Canvas c, float left, float top, float right, float bottom) {
        trayRect.set(left, top, right, bottom);
        surfacePaint.setColor(surface2);
        c.drawRoundRect(trayRect, 14f, 14f, surfacePaint);
        borderPaint.setColor(hairline);
        c.drawRoundRect(trayRect, 14f, 14f, borderPaint);

        float colW = (right - left) / 3f;
        surfacePaint.setColor(hairline);
        c.drawRect(left + colW, top + 16f, left + colW + 1f, bottom - 16f, surfacePaint);
        c.drawRect(left + 2f * colW, top + 16f, left + 2f * colW + 1f, bottom - 16f, surfacePaint);

        float colH = bottom - top;
        float valY = top + colH * 0.47f;
        float lblY = top + colH * 0.75f;
        colValPaint.setColor(ink);
        colLblPaint.setColor(ink2);
        c.drawText(col1Val, left + colW * 0.5f, valY, colValPaint);
        c.drawText(col1Lbl, left + colW * 0.5f, lblY, colLblPaint);
        c.drawText(col2Val, left + colW * 1.5f, valY, colValPaint);
        c.drawText(col2Lbl, left + colW * 1.5f, lblY, colLblPaint);

        int fuelColColor = (reachStatus != FuelFinder.FuelReach.UNKNOWN || lowFuelFallback) ? reachColor() : ink;
        colValPaint.setColor(fuelColColor);
        colLblPaint.setColor(reachStatus == FuelFinder.FuelReach.SHORT ? red : ink2);
        c.drawText(col3Val, left + colW * 2.5f, valY, colValPaint);
        c.drawText(col3Lbl, left + colW * 2.5f, lblY, colLblPaint);
        colValPaint.setColor(ink);
        colLblPaint.setColor(ink2);
    }

    private void drawGasRow(Canvas c, float left, float top, float right, float bottom) {
        if (bottom - top < 30f) return;
        gasRect.set(left, top, right, bottom);
        surfacePaint.setColor(surface2);
        c.drawRoundRect(gasRect, 14f, 14f, surfacePaint);
        boolean warn = reachStatus == FuelFinder.FuelReach.TIGHT || reachStatus == FuelFinder.FuelReach.SHORT || lowFuelFallback;
        borderPaint.setColor(warn ? reachColor() : hairline);
        c.drawRoundRect(gasRect, 14f, 14f, borderPaint);
        float cy = (top + bottom) / 2f;
        drawGasText(c, left + 14f, cy + 5f, gasRowText, gasRowPaint);
    }

    private void drawGasText(Canvas c, float x, float baselineY, String text, TextPaint paint) {
        boolean warn = reachStatus == FuelFinder.FuelReach.TIGHT || reachStatus == FuelFinder.FuelReach.SHORT || lowFuelFallback;
        int tint = warn ? reachColor() : ink3;
        float textX = x;
        if (fuelIcon != null) {
            int iconTop = Math.round(baselineY - 12f);
            if (!fuelTintSet || tint != lastFuelTint) {
                fuelIcon.setTint(tint);
                lastFuelTint = tint;
                fuelTintSet = true;
            }
            fuelIcon.setBounds(Math.round(x), iconTop, Math.round(x + 14f), iconTop + 14);
            fuelIcon.draw(c);
            textX += 19f;
        }
        paint.setColor(warn ? reachColor() : (paint == traySubPaint ? ink2 : ink));
        c.drawText(text, textX, baselineY, paint);
        paint.setColor(paint == traySubPaint ? ink2 : ink);
    }

    @Override protected void onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        removeCallbacks(tick);
        removeCallbacks(turnAnimTick);
        ticking = false;
        turnAnimPosted = false;
        if (iconBmp != null) {
            iconBmp.recycle();
            iconBmp = null;
            lastPng = null;
        }
        super.onDetachedFromWindow();
    }
}
