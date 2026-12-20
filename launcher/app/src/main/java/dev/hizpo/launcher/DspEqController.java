package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 10-band octave room correction / user graphic equalizer ({@code preEq}) and anti-clipping
 * limiter attached to Android audio session 0 ({@link DynamicsProcessing}, {@code libdynproc.so}),
 * paired with instant A/B hardware+DSP profile switching
 * ({@code Flat} | {@code Car} | {@code Bass} | {@code Custom}).
 */
final class DspEqController {
    private static final String TAG = "206Home";
    private static final String PREFS = "home";
    private static final String PREF_PROFILE = "dsp_eq_profile";
    private static final String PREF_CUSTOM_BANDS = "dsp_eq_custom_bands";

    static final int BAND_COUNT = 10;
    static final int MIN_DB = -10;
    static final int MAX_DB = 10;

    static final String[] BAND_LABELS = {
            "32", "64", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"
    };
    static final float[] BAND_CUTOFF_HZ = {
            45f, 90f, 180f, 355f, 710f, 1400f, 2800f, 5600f, 11200f, 20000f
    };

    static final int PROFILE_FLAT = 0;
    static final int PROFILE_CALIBRATED = 1;
    static final int PROFILE_BASS = 2;
    static final int PROFILE_CUSTOM = 3;

    static final String[] PROFILE_LABELS = {"Flat", "Car", "Bass", "Custom"};
    static final String[] PROFILE_NAMES = {"Flat", "Car", "Bass", "Custom"};

    /** Calibrated 10-band octave room correction (dB) from 4-speaker headrest measurement. */
    static final int[] CALIBRATED_GAINS = {2, 5, 0, 1, -5, -3, -2, 3, 2, -3};
    /** Universal warm bass 10-band preset (dB). */
    static final int[] BASS_GAINS = {4, 5, 3, 1, 0, 0, 1, 2, 1, 0};
    private static final int[] ZERO_GAINS = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0};

    private static final float LIMITER_ATTACK_MS = 1.0f;
    private static final float LIMITER_RELEASE_MS = 60.0f;
    private static final float LIMITER_RATIO = 10.0f;
    private static final float LIMITER_THRESHOLD_DB = -0.5f;
    private static final float LIMITER_POST_GAIN_DB = 0.0f;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dsp-eq");
        t.setDaemon(true);
        return t;
    });
    private static final Object STATE_LOCK = new Object();

    private static boolean loaded;
    private static int cachedProfile = PROFILE_CALIBRATED;
    private static final int[] cachedCustomBands = CALIBRATED_GAINS.clone();

    // Only accessed on EXEC.
    private static DynamicsProcessing dp;
    private static int appliedProfile = -1;

    private DspEqController() {}

    static int clampDb(int db) {
        return Math.max(MIN_DB, Math.min(MAX_DB, db));
    }

    static int clampProfile(int p) {
        return Math.max(PROFILE_FLAT, Math.min(PROFILE_CUSTOM, p));
    }

    static String profileName(int profile) {
        return PROFILE_NAMES[clampProfile(profile)];
    }

    static boolean isDspEnabledForProfile(int profile) {
        return clampProfile(profile) != PROFILE_FLAT;
    }

    /** Returns a 10-element gain array (dB) for {@code profile}. */
    static int[] profileBands(int profile, int[] customBands) {
        int p = clampProfile(profile);
        if (p == PROFILE_CALIBRATED) {
            return CALIBRATED_GAINS.clone();
        }
        if (p == PROFILE_BASS) {
            return BASS_GAINS.clone();
        }
        if (p == PROFILE_CUSTOM) {
            return copyClampedOrDefault(customBands, CALIBRATED_GAINS);
        }
        return ZERO_GAINS.clone();
    }

    static String formatDb(int db) {
        int clamped = clampDb(db);
        return clamped > 0 ? "+" + clamped : Integer.toString(clamped);
    }

    static String encodeBands(int[] bands) {
        int[] src = (bands != null && bands.length == BAND_COUNT) ? bands : CALIBRATED_GAINS;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < BAND_COUNT; i++) {
            if (i > 0) sb.append(',');
            sb.append(clampDb(src[i]));
        }
        return sb.toString();
    }

    static int[] decodeBands(String s, int[] fallback) {
        int[] safeFallback = copyClampedOrDefault(fallback, CALIBRATED_GAINS);
        if (s == null) return safeFallback;
        String trimmed = s.trim();
        if (trimmed.isEmpty()) return safeFallback;
        String[] parts = trimmed.split(",", -1);
        if (parts.length != BAND_COUNT) return safeFallback;
        int[] out = new int[BAND_COUNT];
        for (int i = 0; i < BAND_COUNT; i++) {
            try {
                out[i] = clampDb(Integer.parseInt(parts[i].trim()));
            } catch (NumberFormatException e) {
                return safeFallback;
            }
        }
        return out;
    }

    private static int[] copyClampedOrDefault(int[] src, int[] def) {
        int[] chosen = (src != null && src.length == BAND_COUNT) ? src : def;
        int[] out = new int[BAND_COUNT];
        for (int i = 0; i < BAND_COUNT; i++) {
            out[i] = clampDb(chosen[i]);
        }
        return out;
    }

    /** Attaches {@link DynamicsProcessing} to session 0 off the main thread using persisted settings. */
    static void init(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        EXEC.execute(() -> {
            int p;
            int[] bands;
            synchronized (STATE_LOCK) {
                ensureLoadedLocked(app);
                p = cachedProfile;
                bands = profileBands(p, cachedCustomBands);
            }
            applyDspOnExec(p, bands, false);
        });
    }

    /**
     * Switches the active A/B profile, updates {@link DynamicsProcessing} off the main thread, and
     * sets the hardware 3-band EQ to {@link HeadUnitSettings#EQ_FLAT} for preset profiles (leaving
     * Loudness and {@link #PROFILE_CUSTOM} hardware 3-band untouched).
     */
    static void selectProfile(Context c, int profile) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        final int p = clampProfile(profile);
        final int[] bands;
        synchronized (STATE_LOCK) {
            ensureLoadedLocked(app);
            cachedProfile = p;
            bands = profileBands(p, cachedCustomBands);
            persistProfileLocked(app, p);
        }

        if (p != PROFILE_CUSTOM) {
            HeadUnitSettings.setEqPreset(app, HeadUnitSettings.EQ_FLAT);
        }

        EXEC.execute(() -> {
            int curProfile;
            int[] curBands;
            synchronized (STATE_LOCK) {
                curProfile = cachedProfile;
                curBands = profileBands(curProfile, cachedCustomBands);
            }
            applyDspOnExec(curProfile, curBands, true);
        });
    }

    /**
     * Updates one custom band (-10..+10 dB), switches profile to {@link #PROFILE_CUSTOM} if needed,
     * persists both, and updates {@link DynamicsProcessing} live off the main thread.
     */
    static void setCustomBand(Context c, int bandIndex, int db) {
        if (c == null || bandIndex < 0 || bandIndex >= BAND_COUNT) return;
        final Context app = c.getApplicationContext();
        final int clamped = clampDb(db);
        final boolean switchedProfile;
        synchronized (STATE_LOCK) {
            ensureLoadedLocked(app);
            switchedProfile = cachedProfile != PROFILE_CUSTOM;
            cachedCustomBands[bandIndex] = clamped;
            cachedProfile = PROFILE_CUSTOM;
            persistCustomStateLocked(app, cachedProfile, cachedCustomBands);
        }

        EXEC.execute(() -> {
            int curProfile;
            int[] curBands;
            synchronized (STATE_LOCK) {
                curProfile = cachedProfile;
                curBands = profileBands(curProfile, cachedCustomBands);
            }
            applyDspOnExec(curProfile, curBands, switchedProfile);
        });
    }

    static int profile(Context c) {
        synchronized (STATE_LOCK) {
            if (c != null) ensureLoadedLocked(c.getApplicationContext());
            return cachedProfile;
        }
    }

    static int[] customBands(Context c) {
        synchronized (STATE_LOCK) {
            if (c != null) ensureLoadedLocked(c.getApplicationContext());
            return cachedCustomBands.clone();
        }
    }

    static int[] activeBands(Context c) {
        synchronized (STATE_LOCK) {
            if (c != null) ensureLoadedLocked(c.getApplicationContext());
            return profileBands(cachedProfile, cachedCustomBands);
        }
    }

    static void release() {
        EXEC.execute(() -> {
            if (dp != null) {
                try {
                    dp.release();
                } catch (Throwable ignored) {
                }
                dp = null;
                appliedProfile = -1;
            }
        });
    }

    private static void ensureLoadedLocked(Context app) {
        if (loaded || app == null) return;
        try {
            SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            cachedProfile = clampProfile(prefs.getInt(PREF_PROFILE, PROFILE_CALIBRATED));
            int[] decoded = decodeBands(prefs.getString(PREF_CUSTOM_BANDS, null), CALIBRATED_GAINS);
            System.arraycopy(decoded, 0, cachedCustomBands, 0, BAND_COUNT);
        } catch (Throwable t) {
            Log.w(TAG, "DspEqController failed to load prefs", t);
            cachedProfile = PROFILE_CALIBRATED;
            System.arraycopy(CALIBRATED_GAINS, 0, cachedCustomBands, 0, BAND_COUNT);
        }
        loaded = true;
    }

    private static void persistProfileLocked(Context app, int profile) {
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(PREF_PROFILE, profile)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "DspEqController failed to persist profile", t);
        }
    }

    private static void persistCustomStateLocked(Context app, int profile, int[] custom) {
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(PREF_PROFILE, profile)
                    .putString(PREF_CUSTOM_BANDS, encodeBands(custom))
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "DspEqController failed to persist custom bands", t);
        }
    }

    private static DynamicsProcessing.Eq buildPreEq(int[] bands) {
        DynamicsProcessing.Eq preEq = new DynamicsProcessing.Eq(true, true, BAND_COUNT);
        for (int i = 0; i < BAND_COUNT; i++) {
            preEq.setBand(i, new DynamicsProcessing.EqBand(true, BAND_CUTOFF_HZ[i], bands[i]));
        }
        return preEq;
    }

    private static void applyDspOnExec(int profile, int[] bands, boolean logProfileChange) {
        boolean enabled = isDspEnabledForProfile(profile);
        try {
            DynamicsProcessing.Eq preEq = buildPreEq(bands);
            if (dp == null) {
                DynamicsProcessing.Config.Builder builder = new DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        2,
                        true, BAND_COUNT,
                        false, 0,
                        false, 0,
                        true
                );
                DynamicsProcessing.Limiter limiter = new DynamicsProcessing.Limiter(
                        true,
                        true,
                        0,
                        LIMITER_ATTACK_MS,
                        LIMITER_RELEASE_MS,
                        LIMITER_RATIO,
                        LIMITER_THRESHOLD_DB,
                        LIMITER_POST_GAIN_DB
                );
                builder.setPreEqAllChannelsTo(preEq);
                builder.setLimiterAllChannelsTo(limiter);
                DynamicsProcessing created = new DynamicsProcessing(0, 0, builder.build());
                created.setPreEqAllChannelsTo(preEq);
                created.setLimiterAllChannelsTo(limiter);
                int status = created.setEnabled(enabled);
                dp = created;
                appliedProfile = profile;
                if (status != AudioEffect.SUCCESS) {
                    Log.w(TAG, "DspEqController setEnabled(" + enabled + ") status=" + status);
                }
                Log.i(TAG, "DspEqController attached: enabled=" + enabled + ", profile=" + profileName(profile));
            } else {
                dp.setPreEqAllChannelsTo(preEq);
                int status = dp.setEnabled(enabled);
                if (status != AudioEffect.SUCCESS) {
                    Log.w(TAG, "DspEqController setEnabled(" + enabled + ") status=" + status);
                }
                if (logProfileChange || appliedProfile != profile) {
                    appliedProfile = profile;
                    Log.i(TAG, "DspEqController updated: enabled=" + enabled + ", profile=" + profileName(profile));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "DspEqController DynamicsProcessing unavailable on session 0", t);
            if (dp != null) {
                try {
                    dp.release();
                } catch (Throwable ignored) {
                }
                dp = null;
                appliedProfile = -1;
            }
        }
    }
}
