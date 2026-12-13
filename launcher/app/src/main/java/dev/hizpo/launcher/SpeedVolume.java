package dev.hizpo.launcher;

import android.content.Context;

/**
 * Speed-compensated volume (GALA): the faster the car goes, the more road and wind noise there is, so the
 * media volume is raised a few steps and given back as the car slows. The boost is made in whole volume steps,
 * silently (no dial), and never fights the driver: any manual change becomes the new base level.
 *
 * <p>The engine ({@link #step}) is pure and clocked by the caller, so it can be tested without Android.
 * The static facade ({@link #onSpeed}, {@link #setMode}) holds one engine for the app.
 */
final class SpeedVolume {
    static final int OFF = 0, LOW = 1, MEDIUM = 2, HIGH = 3;
    static final String[] LABELS = {"Off", "Low", "Med", "High"};
    /** The most steps added, reached at {@link #FULL_KMH}. */
    private static final int[] MAX_BOOST = {0, 3, 6, 9};

    static final String PREF = "speedVolMode";
    static final float QUIET_KMH = 30f, FULL_KMH = 120f;
    static final float TAU_MS = 3500f;
    static final float DEADBAND = 0.38f;
    static final long MIN_STEP_MS = 1400;

    private static final SpeedVolume SHARED = new SpeedVolume();
    private static volatile boolean loaded;

    private int mode = MEDIUM;
    private float smoothed = Float.NaN; // km/h, low-passed
    private long lastMs = -1;
    private long lastStepMs = Long.MIN_VALUE / 2;
    private int baseLevel = -1; // what the driver wants at standstill; -1 until known
    private int appliedBoost; // steps we have added on top of baseLevel
    private int lastSetLevel = -1; // the level the volume should be at since our last step
    private boolean settling; // the last step() wanted a different boost than the one applied
    private boolean held; // the driver set the volume at speed in a way a boost cannot follow: wait until the car slows

    // ---- the curve --------------------------------------------------------------------------------

    /** The ideal boost in steps (fractional) at a steady speed: 0 below 30 km/h, then rising to the mode's maximum at 120. */
    static float targetBoost(float speedKmh, int mode) {
        if (mode <= OFF || mode >= MAX_BOOST.length) return 0f;
        if (!(speedKmh > QUIET_KMH)) return 0f; // also NaN
        float x = Math.min(1f, (speedKmh - QUIET_KMH) / (FULL_KMH - QUIET_KMH));
        return (float) Math.pow(x, 1.35) * MAX_BOOST[mode];
    }

    static int maxBoost(int mode) {
        return mode <= OFF || mode >= MAX_BOOST.length ? 0 : MAX_BOOST[mode];
    }

    // ---- the engine -------------------------------------------------------------------------------

    synchronized void setEngineMode(int mode) {
        this.mode = mode < OFF || mode > HIGH ? MEDIUM : mode;
    }

    synchronized int engineMode() {
        return mode;
    }

    synchronized int baseLevel() {
        return baseLevel;
    }

    synchronized int appliedBoost() {
        return appliedBoost;
    }

    /** True while the boost is still on its way to where the speed wants it (a caller may tick again soon). */
    synchronized boolean isSettling() {
        return settling;
    }

    /** The speed the engine currently believes in, after smoothing. NaN before the first sample. */
    synchronized float smoothedSpeed() {
        return smoothed;
    }

    /**
     * The driver (or anything but us) set the volume: that is the new truth, and it is never fought. The base
     * level is what is left once our own boost is taken off, so that the volume stays exactly where it was put.
     */
    synchronized void userSet(int newLevel) {
        boolean atSpeed = smoothed >= QUIET_KMH;
        if (newLevel <= 0) { // muted: nothing to boost, nothing to give back
            baseLevel = 0;
            appliedBoost = 0;
        } else if (baseLevel == 0 && atSpeed) { // un-muted on the road: this level is what they want here
            baseLevel = newLevel;
            appliedBoost = 0;
            held = true;
        } else {
            int base = newLevel - appliedBoost;
            if (base < 1) { // turned down below our own boost: they want it quieter than we would, so we keep out until the car slows
                base = newLevel;
                appliedBoost = 0;
                held = true;
            }
            baseLevel = base;
        }
        lastSetLevel = newLevel;
    }

    /**
     * One look at the car. Returns the level to set (already counted as set), or -1 for no change.
     *
     * @param nowMs        a monotonic clock
     * @param speedKmh     the raw speed
     * @param currentLevel the media volume now (0 = muted)
     * @param maxLevel     the highest level the unit has
     * @param suppressed   in a call or in reverse: the boost is held where it is
     */
    synchronized int step(long nowMs, float speedKmh, int currentLevel, int maxLevel, boolean suppressed) {
        // Smooth the speed: GPS jitter must never be heard
        if (Float.isNaN(smoothed) || lastMs < 0) {
            smoothed = Math.max(0f, speedKmh);
        } else {
            float dt = Math.max(0, nowMs - lastMs);
            float alpha = 1f - (float) Math.exp(-dt / TAU_MS);
            smoothed += alpha * (Math.max(0f, speedKmh) - smoothed);
        }
        lastMs = nowMs;
        settling = false;

        // Anything else that moved the volume since our last step is the driver: they win
        if (baseLevel < 0 || lastSetLevel < 0 || currentLevel != lastSetLevel) userSet(currentLevel);
        if (currentLevel <= 0 || baseLevel <= 0) return -1; // never un-mute
        if (suppressed) return -1;
        if (held) { // resumes from wherever they left it, once the car is down to town speed
            if (targetBoost(smoothed, MEDIUM) > 0f) return -1;
            held = false;
        }

        // One step at a time, and only once the ideal boost is clear of the rounding boundary (the deadband)
        int wanted = appliedBoost;
        float target = targetBoost(smoothed, mode);
        if (mode == OFF) {
            if (appliedBoost > 0) wanted = appliedBoost - 1; // given back smoothly, step by step
        } else if (target >= appliedBoost + 0.5f + DEADBAND / 2f) {
            wanted = appliedBoost + 1;
        } else if (target <= appliedBoost - 0.5f - DEADBAND / 2f) {
            wanted = appliedBoost - 1;
        }
        if (wanted == appliedBoost) return -1;
        settling = true;
        if (nowMs - lastStepMs < MIN_STEP_MS) return -1;

        int max = Math.max(1, maxLevel);
        int level = Math.max(1, Math.min(max, baseLevel + Math.max(0, wanted)));
        if (level == currentLevel) { // up against the unit's top (or bottom): nothing to do, and the boost is not counted
            settling = false;
            return -1;
        }
        appliedBoost = level - baseLevel;
        lastSetLevel = level;
        lastStepMs = nowMs;
        return level;
    }

    // ---- the app's one engine ---------------------------------------------------------------------

    /** The saved strength; MEDIUM until the driver changes it. */
    static int mode(Context c) {
        if (!loaded) {
            synchronized (SHARED) {
                SHARED.setEngineMode(c.getApplicationContext().getSharedPreferences("home", Context.MODE_PRIVATE).getInt(PREF, MEDIUM));
                loaded = true;
            }
        }
        return SHARED.engineMode();
    }

    static void setMode(Context c, int mode) {
        int m = mode < OFF || mode > HIGH ? MEDIUM : mode;
        c.getApplicationContext().getSharedPreferences("home", Context.MODE_PRIVATE).edit().putInt(PREF, m).apply();
        SHARED.setEngineMode(m);
        loaded = true;
    }

    /** Tells the app's engine that the volume was changed by someone else. Any thread. */
    static void onUserVolumeChanged(int level) {
        SHARED.userSet(level);
    }

    /** True while the boost is still on its way: ask again soon. */
    static boolean settling() {
        return SHARED.isSettling();
    }

    /**
     * A speed (km/h) arrived. Returns the media level to set silently, or -1. Main thread.
     *
     * @param suppressed in a call, or in reverse
     */
    static int onSpeed(Context c, float kmh, boolean suppressed) {
        mode(c); // make sure the saved strength is loaded
        int current = VolumeOverlay.currentMediaLevel();
        if (current < 0) return -1; // the vendor has not told the level yet
        return SHARED.step(android.os.SystemClock.elapsedRealtime(), kmh, current, VolumeOverlay.maxMediaLevel(c), suppressed);
    }
}
