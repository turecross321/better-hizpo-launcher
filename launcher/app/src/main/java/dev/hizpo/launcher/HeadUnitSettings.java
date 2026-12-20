package dev.hizpo.launcher;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Hardware controller for the head unit's vendor settings service ({@code SettingFeature}),
 * {@link Settings.System} mirrors, vendor broadcasts, and reflective {@code android.os.Hardware}
 * LED control. Every IPC/reflection call runs defensively and fails safe without crashing if the
 * vendor service or JNI class is absent.
 */
final class HeadUnitSettings {
    private static final String TAG = "206Home";

    static final int DAY_BRIGHTNESS_MIN = 60;
    static final int DAY_BRIGHTNESS_MAX = 255;
    static final int NIGHT_PERCENT_MIN = 10;
    static final int NIGHT_PERCENT_MAX = 100;
    static final int DEFAULT_NIGHT_PERCENT = 25;

    static final int EQ_MIN = 0;
    static final int EQ_MAX = 5;
    static final int EQ_USER = 0;
    static final int EQ_FLAT = 1;
    static final int BAND_BASS = 0;
    static final int BAND_MID = 1;
    static final int BAND_TREBLE = 2;
    static final int TONE_MIN = 0;
    static final int TONE_MAX = 14;
    static final int TONE_CENTER = 7;
    static final int BALANCE_MIN = 0;
    static final int BALANCE_MAX = 14;
    static final int BALANCE_CENTER = 7;
    static final int FADER_MIN = 0;
    static final int FADER_MAX = 14;
    static final int FADER_CENTER = 7;
    static final int VOLUME_CAP_MIN = 0;
    static final int VOLUME_CAP_MAX = 40;

    static final int LED_MIN = 0;
    static final int LED_MAX = 8;
    static final int LED_OFF = 0;
    static final int LED_RED = 1;
    static final int LED_GREEN = 2;
    static final int LED_BLUE = 3;
    static final int LED_YELLOW = 4;
    static final int LED_PURPLE = 5;
    static final int LED_CYAN = 6;
    static final int LED_WHITE = 7;
    static final int LED_CYCLE = 8;
    static final int LED_CYCLE_MIN_MS = 500;
    static final int LED_CYCLE_MAX_MS = 10000;
    static final int LED_CYCLE_STEP_MS = 500;
    static final int LED_CYCLE_DEFAULT_MS = 3000;
    static final int LED_CYCLE_DEFAULT_MASK = 0x7F;

    static final String[] EQ_LABELS = {"User", "Flat", "Pop", "Rock", "Classic", "Jazz"};
    static final int[] EQ_CYCLE_ORDER = {1, 2, 3, 5, 4, 0};
    // Hardware ASP_EQ bands in {bass, mid, treble} order (0..14, 7 = 0 dB), indexed by preset 0..5.
    private static final int[][] EQ_PRESET_BANDS = {
            {7, 7, 7},   // 0: User (pure-Java fallback; Context overload reads saved custom bands)
            {7, 7, 7},   // 1: Flat
            {5, 11, 5},  // 2: Pop
            {11, 6, 11}, // 3: Rock
            {5, 6, 10},  // 4: Classic
            {8, 5, 9}    // 5: Jazz
    };
    private static final String[] BAND_DB_LABELS = {
            "-7", "-6", "-5", "-4", "-3", "-2", "-1", "0", "+1", "+2", "+3", "+4", "+5", "+6", "+7"
    };
    static final String[] LED_LABELS = {"Off", "Red", "Green", "Blue", "Yellow", "Purple", "Cyan", "White", "Cycle"};

    // SettingFeature Binder constants (com.nwd.setting.service.SettingFeature)
    private static final String SERVICE_ACTION = "com.nwd.setting.service.ACTION_SETTING_SERVICE";
    private static final String SERVICE_PKG = "com.nwd.setting.service";
    private static final String SERVICE_DESCRIPTOR = "com.nwd.setting.service.SettingFeature";
    private static final int TX_SET_AUDIO_PARAM = 6;
    private static final int TX_GET_AUDIO_PARAM = 7;
    private static final int TX_SET_SYSTEM_FEATURE = 11;
    private static final int TX_SET_DEFAULT_VOLUME = 13;
    private static final int TX_SET_BACKLIGHT_SWITCH = 19;

    // Audio parameter types
    private static final int AUDIO_TREBLE = 0;
    private static final int AUDIO_MID = 1;
    private static final int AUDIO_BASS = 2;
    private static final int AUDIO_EQ = 5;
    private static final int AUDIO_FADER = 12;
    private static final int AUDIO_BALANCE = 13;
    private static final int AUDIO_SYSTEM_VOLUME = 14;
    private static final int AUDIO_LOUDNESS = 17;

    // System feature IDs and mcu_System_setting_state bit masks
    private static final int FEATURE_LIGHT_DETECTION = 19;
    private static final int FEATURE_KEY_BEEP = 42;
    private static final int FEATURE_REVERSE_LOWER_VOL = 45;
    private static final int FEATURE_REVERSE_MIRROR = 50;
    static final int BIT_LIGHT_DETECTION = 0x8000;
    static final int BIT_KEY_BEEP = 0x2000;
    static final int BIT_REVERSE_LOWER_VOL = 0x0800;
    static final int BIT_REVERSE_MIRROR = 0x0200;

    // Vendor broadcasts & extras
    private static final String ACTION_SET_BACKLIGHT_SWITCH = "com.nwd.action.ACTION_SET_BACKLIGHT_SWITCH";
    private static final String EXTRA_BACKLIGHT_SWITCH = "extra_backlight_switch";
    private static final String ACTION_BEEP_SWITCH_CHANGE = "com.nwd.action.ACTION_BEEP_SWITCH_CHANGE";
    private static final String ACTION_BEEP = "com.nwd.action.ACTION_BEEP";
    private static final String ACTION_LOOP_THREE_LAMP = "com.nwd.car.setting.ACTION_NOTITY_LOOP_THREE_LAMP";
    private static final String EXTRA_THREE_LAMP_COLOR = "extra_three_lamp_color";
    private static final String ACTION_MCU_ACC_OFF = "com.nwd.action.ACTION_MCU_ACC_OFF";
    private static final String ACTION_AUTO_SLEEP_WAKE_STATE = "com.nwd.ACTION_AUTO_SLEEP_WAKE_STATE";
    private static final String EXTRA_SLEEP_WAKE_STATE = "extra_sleep_wake_state";
    private static final String ACTION_EMU_SEND_DATA_TO_MCU = "com.nwd.action.EMU_SEND_DATA_TO_MCU";
    private static final String EXTRA_PROTOCAL = "protocal";
    private static final String KEY_RADIO_DEFAULT_ANTENNA = "radio_default_antenna";

    // Settings.System mirror keys
    private static final String KEY_SCREEN_BRIGHTNESS = "screen_brightness";
    private static final String KEY_BACKLIGHT_DAY = "mcu_back_light_day";
    private static final String KEY_BACKLIGHT_NIGHT = "mcu_back_light_night";
    private static final String KEY_BACKLIGHT_STATE = "mcu_back_light_state";
    private static final String KEY_HIGH_BEAM = "high_beam_state";
    private static final String KEY_SYSTEM_STATE = "mcu_System_setting_state";
    private static final String KEY_ARM_BEEP_SWITCH = "arm_bee_switch";
    private static final String KEY_TREBLE = "mcu_treble";
    private static final String KEY_MID = "mcu_tenor";
    private static final String KEY_BASS = "mcu_bass";
    private static final String KEY_EQ = "mcu_eq";
    private static final String KEY_FADER = "mcu_fader";
    private static final String KEY_BALANCE = "mcu_balance";
    private static final String KEY_LOUDNESS = "mcu_state_equal";
    private static final String KEY_DEFAULT_VOLUME = "mcu_other_setting_default_volume";
    private static final String KEY_SYSTEM_VOLUME = "mcu_system_volume";

    private static final String PREFS = "home";
    private static final String PREF_LED_COLOR = "headunit_led_color";
    private static final String PREF_LED_CYCLE_MS = "led_cycle_ms";
    private static final String PREF_LED_CYCLE_MASK = "led_cycle_mask";
    private static final String PREF_LED_CYCLE_RANDOM = "led_cycle_random";
    private static final String PREF_ANTENNA_POWER = "antenna_power";
    private static final String PREF_EQ_USER_BASS = "eq_user_bass";
    private static final String PREF_EQ_USER_MID = "eq_user_mid";
    private static final String PREF_EQ_USER_TREBLE = "eq_user_treble";
    private static final String PREF_KNOB_STABILIZER = "volume_knob_stabilizer";
    private static final int MAX_PENDING_OPS = 16;

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "headunit-settings");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicInteger SNAPSHOT_GEN = new AtomicInteger(0);
    private static final AtomicInteger SOUND_SNAPSHOT_GEN = new AtomicInteger(0);
    private static final AtomicInteger PENDING_DAY_RAW = new AtomicInteger(Integer.MIN_VALUE);
    private static final AtomicInteger PENDING_NIGHT_PCT = new AtomicInteger(Integer.MIN_VALUE);

    static final class Snapshot {
        final int dayRaw, nightPct, eqPreset, ledColor, ledCycleMs, ledCycleMask;
        final int[] eqBands;
        final boolean keyBeep, reverseMirror, reverseMute, antennaPower, ledCycleRandom;

        Snapshot(int dayRaw, int nightPct, boolean keyBeep, boolean reverseMirror, boolean reverseMute,
                 boolean antennaPower, int eqPreset, int[] eqBands, int ledColor, int ledCycleMs,
                 int ledCycleMask, boolean ledCycleRandom) {
            this.dayRaw = dayRaw;
            this.nightPct = nightPct;
            this.keyBeep = keyBeep;
            this.reverseMirror = reverseMirror;
            this.reverseMute = reverseMute;
            this.antennaPower = antennaPower;
            this.eqPreset = eqPreset;
            this.eqBands = eqBands;
            this.ledColor = ledColor;
            this.ledCycleMs = ledCycleMs;
            this.ledCycleMask = ledCycleMask;
            this.ledCycleRandom = ledCycleRandom;
        }
    }

    /** Reads all hardware card settings once off the main thread and posts the snapshot to UI. */
    static void readSnapshotAsync(Context c, Consumer<Snapshot> onResult) {
        if (c == null || onResult == null) return;
        final Context app = c.getApplicationContext();
        final int gen = SNAPSHOT_GEN.incrementAndGet();
        IO.execute(() -> {
            if (gen != SNAPSHOT_GEN.get()) return;
            int sysState = systemSettingState(app);
            boolean night = "1".equals(readString(app, KEY_HIGH_BEAM)) && (sysState & BIT_LIGHT_DETECTION) != 0;
            int dayRaw = night
                    ? percentToBrightness(readInt(app, KEY_BACKLIGHT_DAY, 100))
                    : clampDayBrightness(readInt(app, KEY_SCREEN_BRIGHTNESS, DAY_BRIGHTNESS_MAX));
            int nightPct = clampNightPercent(readInt(app, KEY_BACKLIGHT_NIGHT, DEFAULT_NIGHT_PERCENT));
            int beepFallback = (sysState & BIT_KEY_BEEP) != 0 ? 1 : 0;
            boolean beep = readInt(app, KEY_ARM_BEEP_SWITCH, beepFallback) != 0;
            boolean revMirror = (sysState & BIT_REVERSE_MIRROR) != 0;
            boolean revMute = isReverseMuteFromState(sysState);
            boolean antenna = antennaPower(app);
            int eqPreset = clampEqPreset(readInt(app, KEY_EQ, 1));
            int[] bands = presetBands(app, eqPreset);
            int led = ledColor(app);
            int cycleMs = ledCycleMs(app);
            int cycleMask = ledCycleMask(app);
            boolean cycleRandom = ledCycleRandom(app);
            if (gen != SNAPSHOT_GEN.get()) return;
            Snapshot snap = new Snapshot(dayRaw, nightPct, beep, revMirror, revMute, antenna,
                    eqPreset, bands, led, cycleMs, cycleMask, cycleRandom);
            MAIN.post(() -> {
                if (gen == SNAPSHOT_GEN.get()) onResult.accept(snap);
            });
        });
    }

    static final class SoundSnapshot {
        final int eqPreset, balance, fader;
        final int[] eqBands;
        final boolean loudness, knobStabilizer;

        SoundSnapshot(int eqPreset, int[] eqBands, boolean loudness, boolean knobStabilizer,
                      int balance, int fader) {
            this.eqPreset = eqPreset;
            this.eqBands = eqBands;
            this.loudness = loudness;
            this.knobStabilizer = knobStabilizer;
            this.balance = balance;
            this.fader = fader;
        }
    }

    /** Reads all sound & mixer card settings once off the main thread and posts the snapshot to UI. */
    static void readSoundSnapshotAsync(Context c, Consumer<SoundSnapshot> onResult) {
        if (c == null || onResult == null) return;
        final Context app = c.getApplicationContext();
        final int gen = SOUND_SNAPSHOT_GEN.incrementAndGet();
        IO.execute(() -> {
            if (gen != SOUND_SNAPSHOT_GEN.get()) return;
            int preset = eqPreset(app);
            int[] bands = presetBands(app, preset);
            boolean loud = loudness(app);
            boolean stab = knobStabilizer(app);
            int bal = balance(app);
            int fad = fader(app);
            if (gen != SOUND_SNAPSHOT_GEN.get()) return;
            SoundSnapshot snap = new SoundSnapshot(preset, bands, loud, stab, bal, fad);
            MAIN.post(() -> {
                if (gen == SOUND_SNAPSHOT_GEN.get()) onResult.accept(snap);
            });
        });
    }

    private static final Object LOCK = new Object();
    private static final List<Consumer<IBinder>> PENDING = new ArrayList<>();
    private static IBinder service;
    private static boolean bindingStarted;

    private static final Object CYCLE_LOCK = new Object();
    private static final Random CYCLE_RANDOM = new Random();
    private static ScheduledExecutorService cycleScheduler;
    private static ScheduledFuture<?> cycleTask;
    private static long cycleGen;
    private static volatile int activeCycleColor = LED_OFF;
    private static boolean sleepReceiverRegistered;
    private static volatile Method setThreeLedMethod;
    private static volatile boolean setThreeLedResolved;
    private static volatile Method setRadioAntennaMethod;
    private static volatile boolean setRadioAntennaResolved;

    private HeadUnitSettings() {}

    // -------------------------------------------------------------------------
    // Pure-Java clamp and mapping helpers (unit-tested on JVM)
    // -------------------------------------------------------------------------

    static int clampDayBrightness(int raw) {
        return Math.max(DAY_BRIGHTNESS_MIN, Math.min(DAY_BRIGHTNESS_MAX, raw));
    }

    static int clampNightPercent(int pct) {
        return Math.max(NIGHT_PERCENT_MIN, Math.min(NIGHT_PERCENT_MAX, pct));
    }

    static int clampEqPreset(int preset) {
        return Math.max(EQ_MIN, Math.min(EQ_MAX, preset));
    }

    static int clampTone(int value) {
        return Math.max(TONE_MIN, Math.min(TONE_MAX, value));
    }

    static int clampBalance(int value) {
        return Math.max(BALANCE_MIN, Math.min(BALANCE_MAX, value));
    }

    static int clampFader(int value) {
        return Math.max(FADER_MIN, Math.min(FADER_MAX, value));
    }

    static String formatBalance(int value) {
        int v = clampBalance(value);
        if (v == BALANCE_CENTER) return "Center";
        return v < BALANCE_CENTER ? "Left " + (BALANCE_CENTER - v) : "Right " + (v - BALANCE_CENTER);
    }

    static String formatFader(int value) {
        int v = clampFader(value);
        if (v == FADER_CENTER) return "Center";
        return v < FADER_CENTER ? "Front " + (FADER_CENTER - v) : "Rear " + (v - FADER_CENTER);
    }

    static String formatStageSummary(int balance, int fader) {
        int b = clampBalance(balance);
        int f = clampFader(fader);
        if (b == BALANCE_CENTER && f == FADER_CENTER) return "Center";
        if (f != FADER_CENTER && b != BALANCE_CENTER) {
            return formatFader(f) + " \u00b7 " + formatBalance(b);
        }
        return f != FADER_CENTER ? formatFader(f) : formatBalance(b);
    }

    static int clampLedColor(int color) {
        return Math.max(LED_MIN, Math.min(LED_MAX, color));
    }

    static int clampVolumeCap(int volume) {
        return Math.max(VOLUME_CAP_MIN, Math.min(VOLUME_CAP_MAX, volume));
    }

    static int brightnessToPercent(int raw) {
        int clamped = clampDayBrightness(raw);
        return Math.round(100f * (clamped - DAY_BRIGHTNESS_MIN) / (float) (DAY_BRIGHTNESS_MAX - DAY_BRIGHTNESS_MIN));
    }

    static int percentToBrightness(int pct) {
        int clampedPct = Math.max(0, Math.min(100, pct));
        return clampDayBrightness(DAY_BRIGHTNESS_MIN
                + Math.round((DAY_BRIGHTNESS_MAX - DAY_BRIGHTNESS_MIN) * (clampedPct / 100f)));
    }

    static String eqPresetLabel(int preset) {
        return EQ_LABELS[clampEqPreset(preset)];
    }

    static int nextEqPreset(int current) {
        int clamped = clampEqPreset(current);
        for (int i = 0; i < EQ_CYCLE_ORDER.length; i++) {
            if (EQ_CYCLE_ORDER[i] == clamped) {
                return EQ_CYCLE_ORDER[(i + 1) % EQ_CYCLE_ORDER.length];
            }
        }
        return EQ_CYCLE_ORDER[0];
    }

    /** Returns {bass, mid, treble} in 0..14 (7 = 0 dB) for EQ preset 0..5. */
    static int[] presetBands(int preset) {
        int[] src = EQ_PRESET_BANDS[clampEqPreset(preset)];
        return new int[]{src[0], src[1], src[2]};
    }

    /** Formats a 0..14 EQ band level as a signed dB-step label centered at 7 (e.g. "+4", "0", "-3"). */
    static String formatBandDb(int val0to14) {
        return BAND_DB_LABELS[clampTone(val0to14)];
    }

    static String ledColorLabel(int color) {
        return LED_LABELS[clampLedColor(color)];
    }

    static int clampLedCycleMs(int ms) {
        int clamped = Math.max(LED_CYCLE_MIN_MS, Math.min(LED_CYCLE_MAX_MS, ms));
        int stepped = Math.round(clamped / (float) LED_CYCLE_STEP_MS) * LED_CYCLE_STEP_MS;
        return Math.max(LED_CYCLE_MIN_MS, Math.min(LED_CYCLE_MAX_MS, stepped));
    }

    static String formatLedCycleSpeed(int ms) {
        return String.format(Locale.US, "%.1f s", clampLedCycleMs(ms) / 1000f);
    }

    static int sanitizeLedCycleMask(int mask) {
        int m = mask & LED_CYCLE_DEFAULT_MASK;
        return m == 0 ? LED_CYCLE_DEFAULT_MASK : m;
    }

    static boolean isColorInCycleMask(int mask, int color) {
        if (color < LED_RED || color > LED_WHITE) return false;
        return (sanitizeLedCycleMask(mask) & (1 << (color - LED_RED))) != 0;
    }

    static int toggleColorInCycleMask(int mask, int color) {
        int m = sanitizeLedCycleMask(mask);
        if (color < LED_RED || color > LED_WHITE) return m;
        int bit = 1 << (color - LED_RED);
        if ((m & bit) != 0) {
            return Integer.bitCount(m) <= 1 ? m : (m & ~bit);
        }
        return m | bit;
    }

    static int firstCycleColor(int mask) {
        int m = sanitizeLedCycleMask(mask);
        for (int c = LED_RED; c <= LED_WHITE; c++) {
            if ((m & (1 << (c - LED_RED))) != 0) return c;
        }
        return LED_RED;
    }

    /**
     * Picks the next LED color (1..7) from {@code mask}. In sequential mode, advances circularly
     * past {@code currentColor}. In random mode, selects deterministically via {@code randomIndex}
     * while never repeating {@code currentColor} when at least two colors are enabled.
     */
    static int nextCycleColor(int currentColor, int mask, boolean random, int randomIndex) {
        int m = sanitizeLedCycleMask(mask);
        int count = Integer.bitCount(m);
        if (count <= 1) return firstCycleColor(m);
        if (!random) {
            if (currentColor < LED_RED || currentColor > LED_WHITE) {
                return firstCycleColor(m);
            }
            for (int offset = 1; offset <= 7; offset++) {
                int candidate = ((currentColor - LED_RED + offset) % 7) + LED_RED;
                if ((m & (1 << (candidate - LED_RED))) != 0) {
                    return candidate;
                }
            }
            return firstCycleColor(m);
        }
        boolean excludeCurrent = isColorInCycleMask(m, currentColor);
        int eligible = excludeCurrent ? count - 1 : count;
        int pick = Math.floorMod(randomIndex, eligible);
        int seen = 0;
        for (int c = LED_RED; c <= LED_WHITE; c++) {
            if ((m & (1 << (c - LED_RED))) == 0) continue;
            if (excludeCurrent && c == currentColor) continue;
            if (seen == pick) return c;
            seen++;
        }
        return firstCycleColor(m);
    }

    /** Feature 45 is inverted: 0 = mute audio on reverse, 1 = lower volume on reverse. */
    static int reverseMuteFeatureValue(boolean mute) {
        return mute ? 0 : 1;
    }

    static boolean isReverseMuteFromState(int state) {
        return (state & BIT_REVERSE_LOWER_VOL) == 0;
    }

    // -------------------------------------------------------------------------
    // Settings.System reads (safe on any thread, never throws)
    // -------------------------------------------------------------------------

    static boolean lightDetection(Context c) {
        return (systemSettingState(c) & BIT_LIGHT_DETECTION) != 0;
    }

    static boolean isNight(Context c) {
        return "1".equals(readString(c, KEY_HIGH_BEAM)) && lightDetection(c);
    }

    static int dayBrightness(Context c) {
        if (isNight(c)) {
            int dayPct = readInt(c, KEY_BACKLIGHT_DAY, 100);
            return percentToBrightness(dayPct);
        }
        return clampDayBrightness(readInt(c, KEY_SCREEN_BRIGHTNESS, DAY_BRIGHTNESS_MAX));
    }

    static int nightBrightnessPercent(Context c) {
        return clampNightPercent(readInt(c, KEY_BACKLIGHT_NIGHT, DEFAULT_NIGHT_PERCENT));
    }

    static boolean isScreenOn(Context c) {
        return readInt(c, KEY_BACKLIGHT_STATE, 1) != 0;
    }

    static boolean keyBeep(Context c) {
        int bitFallback = (systemSettingState(c) & BIT_KEY_BEEP) != 0 ? 1 : 0;
        return readInt(c, KEY_ARM_BEEP_SWITCH, bitFallback) != 0;
    }

    static boolean reverseMirror(Context c) {
        return (systemSettingState(c) & BIT_REVERSE_MIRROR) != 0;
    }

    static boolean reverseMute(Context c) {
        return isReverseMuteFromState(systemSettingState(c));
    }

    static int eqPreset(Context c) {
        return clampEqPreset(readInt(c, KEY_EQ, 1));
    }

    static int treble(Context c) {
        return clampTone(readInt(c, KEY_TREBLE, TONE_CENTER));
    }

    static int mid(Context c) {
        return clampTone(readInt(c, KEY_MID, TONE_CENTER));
    }

    static int bass(Context c) {
        return clampTone(readInt(c, KEY_BASS, TONE_CENTER));
    }

    static int balance(Context c) {
        return clampBalance(readInt(c, KEY_BALANCE, BALANCE_CENTER));
    }

    static int fader(Context c) {
        return clampFader(readInt(c, KEY_FADER, FADER_CENTER));
    }

    static boolean loudness(Context c) {
        return readInt(c, KEY_LOUDNESS, 0) != 0;
    }

    /** Returns {bass, mid, treble} for the preset, reading live hardware or persisted custom bands for {@link #EQ_USER}. */
    static int[] presetBands(Context c, int preset) {
        int clamped = clampEqPreset(preset);
        if (clamped == EQ_USER) {
            if (c != null && eqPreset(c) == EQ_USER) {
                return new int[]{bass(c), mid(c), treble(c)};
            }
            return getUserBands(c);
        }
        return presetBands(clamped);
    }

    /** Reads persisted custom {bass, mid, treble} bands in 0..14, falling back per-band to live hardware. */
    static int[] getUserBands(Context c) {
        if (c == null) return new int[]{TONE_CENTER, TONE_CENTER, TONE_CENTER};
        try {
            SharedPreferences prefs = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int b = prefs.contains(PREF_EQ_USER_BASS) ? clampTone(prefs.getInt(PREF_EQ_USER_BASS, TONE_CENTER)) : bass(c);
            int m = prefs.contains(PREF_EQ_USER_MID) ? clampTone(prefs.getInt(PREF_EQ_USER_MID, TONE_CENTER)) : mid(c);
            int t = prefs.contains(PREF_EQ_USER_TREBLE) ? clampTone(prefs.getInt(PREF_EQ_USER_TREBLE, TONE_CENTER)) : treble(c);
            return new int[]{b, m, t};
        } catch (Throwable err) {
            return new int[]{bass(c), mid(c), treble(c)};
        }
    }

    static int startupVolumeCap(Context c) {
        return clampVolumeCap(readInt(c, KEY_DEFAULT_VOLUME, 10));
    }

    static int ledColor(Context c) {
        if (c == null) return LED_WHITE;
        try {
            SharedPreferences prefs = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return clampLedColor(prefs.getInt(PREF_LED_COLOR, LED_WHITE));
        } catch (Throwable t) {
            return LED_WHITE;
        }
    }

    static boolean hasSavedLedColor(Context c) {
        if (c == null) return false;
        try {
            return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(PREF_LED_COLOR);
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean antennaPower(Context c) {
        if (c == null) return false;
        try {
            return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(PREF_ANTENNA_POWER, false);
        } catch (Throwable t) {
            return false;
        }
    }

    static void setAntennaPower(Context c, boolean on) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREF_ANTENNA_POWER, on)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist antenna power", t);
        }
        IO.execute(() -> applyAntennaPower(app, on));
    }

    static void reapplyAntennaPower(Context c) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        try {
            if (!app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(PREF_ANTENNA_POWER)) {
                return;
            }
        } catch (Throwable t) {
            return;
        }
        boolean on = antennaPower(app);
        IO.execute(() -> applyAntennaPower(app, on));
    }

    private static void applyAntennaPower(Context app, boolean on) {
        invokeSetRadioAntennaArm(on ? 1 : 0);
        try {
            Intent i = new Intent(ACTION_EMU_SEND_DATA_TO_MCU);
            i.putExtra(EXTRA_PROTOCAL, buildMcuRadioAntennaFrame(on));
            app.sendBroadcast(i);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to send MCU antenna frame", t);
        }
        try {
            Settings.System.putString(app.getContentResolver(), KEY_RADIO_DEFAULT_ANTENNA, on ? "on" : "off");
        } catch (Throwable ignored) {
            // Non-system UIDs cannot write all vendor Settings.System keys on every ROM.
        }
    }

    /** Builds the NWD KernelProtocal frame (0x7B, 0x1A) for MCU radio antenna power. */
    static byte[] buildMcuRadioAntennaFrame(boolean on) {
        byte[] frame = new byte[] {
                (byte) 0xF0,
                0x04,
                0x7B,
                0x1A,
                0x00,
                (byte) (on ? 1 : 0),
                0x00
        };
        int sum = 0;
        for (int i = 1; i < frame.length - 1; i++) {
            sum += frame[i] & 0xFF;
        }
        frame[frame.length - 1] = (byte) sum;
        return frame;
    }

    static boolean knobStabilizer(Context c) {
        if (c == null) return true;
        try {
            return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(PREF_KNOB_STABILIZER, true);
        } catch (Throwable t) {
            return true;
        }
    }

    static void setKnobStabilizer(Context c, boolean on) {
        if (c == null) return;
        try {
            c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREF_KNOB_STABILIZER, on)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist volume knob stabilizer", t);
        }
    }

    static int ledCycleMs(Context c) {
        if (c == null) return LED_CYCLE_DEFAULT_MS;
        try {
            SharedPreferences prefs = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return clampLedCycleMs(prefs.getInt(PREF_LED_CYCLE_MS, LED_CYCLE_DEFAULT_MS));
        } catch (Throwable t) {
            return LED_CYCLE_DEFAULT_MS;
        }
    }

    static int ledCycleMask(Context c) {
        if (c == null) return LED_CYCLE_DEFAULT_MASK;
        try {
            SharedPreferences prefs = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return sanitizeLedCycleMask(prefs.getInt(PREF_LED_CYCLE_MASK, LED_CYCLE_DEFAULT_MASK));
        } catch (Throwable t) {
            return LED_CYCLE_DEFAULT_MASK;
        }
    }

    static boolean ledCycleRandom(Context c) {
        if (c == null) return false;
        try {
            SharedPreferences prefs = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return prefs.getBoolean(PREF_LED_CYCLE_RANDOM, false);
        } catch (Throwable t) {
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Hardware writes (defensive, Binder IPC off main thread)
    // -------------------------------------------------------------------------

    static void setDayBrightness(Context c, int raw) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        int clamped = clampDayBrightness(raw);
        if (PENDING_DAY_RAW.getAndSet(clamped) != Integer.MIN_VALUE) return;
        IO.execute(() -> {
            int val = PENDING_DAY_RAW.getAndSet(Integer.MIN_VALUE);
            if (val == Integer.MIN_VALUE) return;
            int pct = brightnessToPercent(val);
            writeInt(app, KEY_BACKLIGHT_DAY, pct);
            if (!isNight(app)) {
                writeInt(app, KEY_SCREEN_BRIGHTNESS, val);
            }
        });
    }

    static void setNightBrightnessPercent(Context c, int pct) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        int clamped = clampNightPercent(pct);
        if (PENDING_NIGHT_PCT.getAndSet(clamped) != Integer.MIN_VALUE) return;
        IO.execute(() -> {
            int val = PENDING_NIGHT_PCT.getAndSet(Integer.MIN_VALUE);
            if (val == Integer.MIN_VALUE) return;
            writeInt(app, KEY_BACKLIGHT_NIGHT, val);
            if (isNight(app)) {
                writeInt(app, KEY_SCREEN_BRIGHTNESS, percentToBrightness(val));
            }
        });
    }

    static void setScreenOff(Context c) {
        setScreenOn(c, false);
    }

    static void setScreenOn(Context c, boolean on) {
        if (c == null) return;
        if (!on) {
            stopLedCycle();
        }
        Context app = c.getApplicationContext();
        // Vendor AbsBackLightManager checks boolean extra_backlight_switch; send both broadcast and Binder.
        sendBroadcastSafe(app, new Intent(ACTION_SET_BACKLIGHT_SWITCH)
                .putExtra(EXTRA_BACKLIGHT_SWITCH, on));
        runWithService(app, binder -> transact(binder, TX_SET_BACKLIGHT_SWITCH, data -> data.writeInt(on ? 1 : 0)));
    }

    static void setKeyBeep(Context c, boolean on) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        final int value = on ? 1 : 0;
        IO.execute(() -> {
            writeInt(app, KEY_ARM_BEEP_SWITCH, value);
            sendBroadcastSafe(app, new Intent(ACTION_BEEP_SWITCH_CHANGE));
        });
        runWithService(app, binder -> transact(binder, TX_SET_SYSTEM_FEATURE, data -> {
            data.writeInt(FEATURE_KEY_BEEP);
            data.writeInt(value);
        }));
    }

    static void playBeep(Context c) {
        if (c == null) return;
        sendBroadcastSafe(c.getApplicationContext(), new Intent(ACTION_BEEP));
    }

    static void setReverseMirror(Context c, boolean mirror) {
        if (c == null) return;
        int value = mirror ? 1 : 0;
        runWithService(c.getApplicationContext(), binder -> transact(binder, TX_SET_SYSTEM_FEATURE, data -> {
            data.writeInt(FEATURE_REVERSE_MIRROR);
            data.writeInt(value);
        }));
    }

    static void setReverseMute(Context c, boolean mute) {
        if (c == null) return;
        int value = reverseMuteFeatureValue(mute);
        runWithService(c.getApplicationContext(), binder -> transact(binder, TX_SET_SYSTEM_FEATURE, data -> {
            data.writeInt(FEATURE_REVERSE_LOWER_VOL);
            data.writeInt(value);
        }));
    }

    static void setLightDetection(Context c, boolean on) {
        if (c == null) return;
        int value = on ? 1 : 0;
        runWithService(c.getApplicationContext(), binder -> transact(binder, TX_SET_SYSTEM_FEATURE, data -> {
            data.writeInt(FEATURE_LIGHT_DETECTION);
            data.writeInt(value);
        }));
    }

    static void setEqPreset(Context c, int preset) {
        setAudioParam(c, AUDIO_EQ, clampEqPreset(preset));
    }

    static void setTreble(Context c, int value) {
        setTone(c, AUDIO_TREBLE, value);
    }

    static void setMid(Context c, int value) {
        setTone(c, AUDIO_MID, value);
    }

    static void setBass(Context c, int value) {
        setTone(c, AUDIO_BASS, value);
    }

    static void setBalance(Context c, int value) {
        setAudioParam(c, AUDIO_BALANCE, clampBalance(value));
    }

    static void setFader(Context c, int value) {
        setAudioParam(c, AUDIO_FADER, clampFader(value));
    }

    static void setBalanceFader(Context c, int balance, int fader) {
        if (c == null) return;
        int b = clampBalance(balance);
        int f = clampFader(fader);
        runWithService(c.getApplicationContext(), binder -> {
            transact(binder, TX_SET_AUDIO_PARAM, data -> {
                data.writeInt(AUDIO_BALANCE);
                data.writeInt(b);
            });
            transact(binder, TX_SET_AUDIO_PARAM, data -> {
                data.writeInt(AUDIO_FADER);
                data.writeInt(f);
            });
        });
    }

    static void setLoudness(Context c, boolean on) {
        setAudioParam(c, AUDIO_LOUDNESS, on ? 1 : 0);
    }

    /** Persists one custom EQ band (0=Bass, 1=Mid, 2=Treble), switches to User preset, and updates the DSP. */
    static void setUserBand(Context c, int bandIndex, int value) {
        if (c == null || bandIndex < BAND_BASS || bandIndex > BAND_TREBLE) return;
        Context app = c.getApplicationContext();
        int clamped = clampTone(value);
        try {
            SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = prefs.edit();
            if (bandIndex == BAND_BASS) {
                ed.putInt(PREF_EQ_USER_BASS, clamped);
            } else if (!prefs.contains(PREF_EQ_USER_BASS)) {
                ed.putInt(PREF_EQ_USER_BASS, bass(app));
            }
            if (bandIndex == BAND_MID) {
                ed.putInt(PREF_EQ_USER_MID, clamped);
            } else if (!prefs.contains(PREF_EQ_USER_MID)) {
                ed.putInt(PREF_EQ_USER_MID, mid(app));
            }
            if (bandIndex == BAND_TREBLE) {
                ed.putInt(PREF_EQ_USER_TREBLE, clamped);
            } else if (!prefs.contains(PREF_EQ_USER_TREBLE)) {
                ed.putInt(PREF_EQ_USER_TREBLE, treble(app));
            }
            ed.apply();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist custom EQ band", t);
        }
        if (eqPreset(app) != EQ_USER) {
            setEqPreset(app, EQ_USER);
            int[] bands = getUserBands(app);
            setBass(app, bands[BAND_BASS]);
            setMid(app, bands[BAND_MID]);
            setTreble(app, bands[BAND_TREBLE]);
        } else {
            int audioType = bandIndex == BAND_BASS ? AUDIO_BASS
                    : (bandIndex == BAND_MID ? AUDIO_MID : AUDIO_TREBLE);
            setTone(app, audioType, clamped);
        }
    }

    /** Persists all three custom EQ bands, switches to User preset, and pushes all three bands to the DSP. */
    static void setUserBands(Context c, int bass, int mid, int treble) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        int b = clampTone(bass);
        int m = clampTone(mid);
        int t = clampTone(treble);
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(PREF_EQ_USER_BASS, b)
                    .putInt(PREF_EQ_USER_MID, m)
                    .putInt(PREF_EQ_USER_TREBLE, t)
                    .apply();
        } catch (Throwable err) {
            Log.w(TAG, "Failed to persist custom EQ bands", err);
        }
        setEqPreset(app, EQ_USER);
        setBass(app, b);
        setMid(app, m);
        setTreble(app, t);
    }

    private static void setTone(Context c, int audioType, int value) {
        setAudioParam(c, audioType, clampTone(value));
    }

    private static void setAudioParam(Context c, int audioType, int value) {
        if (c == null) return;
        runWithService(c.getApplicationContext(), binder -> transact(binder, TX_SET_AUDIO_PARAM, data -> {
            data.writeInt(audioType);
            data.writeInt(value);
        }));
    }

    static void setStartupVolumeCap(Context c, int volume) {
        if (c == null) return;
        int clamped = clampVolumeCap(volume);
        runWithService(c.getApplicationContext(), binder -> transact(binder, TX_SET_DEFAULT_VOLUME,
                data -> data.writeInt(clamped)));
    }

    /**
     * Applies and persists the button LED color (0 = off, 1..7 = solid colors, 8 = custom cycle).
     * Colors 0..7 stop the launcher cycle, invoke {@code android.os.Hardware.setthreeLedenable(color)},
     * and stop any vendor loop; color 8 runs the launcher-owned {@link ScheduledExecutorService}
     * cycle using the persisted speed, palette mask, and sequential/random order.
     */
    static void setLedColor(Context c, int color) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        int clamped = clampLedColor(color);
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(PREF_LED_COLOR, clamped)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist LED color", t);
        }
        applyLedColorInternal(app, clamped);
    }

    static void setLedCycleMs(Context c, int ms) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        int clamped = clampLedCycleMs(ms);
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(PREF_LED_CYCLE_MS, clamped)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist LED cycle speed", t);
        }
        if (ledColor(app) == LED_CYCLE) {
            startOrUpdateLedCycle(app, false);
        }
    }

    static void setLedCycleMask(Context c, int mask) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        int sanitized = sanitizeLedCycleMask(mask);
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(PREF_LED_CYCLE_MASK, sanitized)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist LED cycle mask", t);
        }
        if (ledColor(app) == LED_CYCLE) {
            startOrUpdateLedCycle(app, false);
        }
    }

    static void setLedCycleRandom(Context c, boolean random) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREF_LED_CYCLE_RANDOM, random)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist LED cycle order", t);
        }
        if (ledColor(app) == LED_CYCLE) {
            startOrUpdateLedCycle(app, false);
        }
    }

    /** Stops the software-driven LED cycle timer cleanly (safe on ACC-off, screen-off, or destroy). */
    static void stopLedCycle() {
        synchronized (CYCLE_LOCK) {
            cycleGen++;
            activeCycleColor = LED_OFF;
            if (cycleTask != null) {
                cycleTask.cancel(false);
                cycleTask = null;
            }
            if (cycleScheduler != null) {
                cycleScheduler.shutdown();
                cycleScheduler = null;
            }
        }
    }

    /** Re-applies the persisted LED color (useful after ACC-on / wake resets by vendor service). */
    static void reapplyLedColor(Context c) {
        if (c == null || !hasSavedLedColor(c)) return;
        applyLedColorInternal(c.getApplicationContext(), ledColor(c));
    }

    private static void applyLedColorInternal(Context app, int color) {
        if (color == LED_CYCLE) {
            startOrUpdateLedCycle(app, true);
            return;
        }
        stopLedCycle();
        IO.execute(() -> {
            invokeSetThreeLed(color);
            sendBroadcastSafe(app, new Intent(ACTION_LOOP_THREE_LAMP)
                    .putExtra(EXTRA_THREE_LAMP_COLOR, color));
        });
    }

    private static void startOrUpdateLedCycle(Context app, boolean applyImmediately) {
        if (app == null) return;
        ensureSleepReceiver(app);
        int mask = ledCycleMask(app);
        int periodMs = ledCycleMs(app);
        boolean random = ledCycleRandom(app);
        boolean singleColor = Integer.bitCount(mask) <= 1;

        final int immediateColor;
        final long gen;
        synchronized (CYCLE_LOCK) {
            gen = ++cycleGen;
            if (cycleTask != null) {
                cycleTask.cancel(false);
                cycleTask = null;
            }
            boolean currentValid = isColorInCycleMask(mask, activeCycleColor);
            if (applyImmediately || !currentValid) {
                int next = singleColor ? firstCycleColor(mask)
                        : nextCycleColor(activeCycleColor, mask, random, random ? CYCLE_RANDOM.nextInt(7) : 0);
                activeCycleColor = next;
                immediateColor = next;
            } else {
                immediateColor = LED_OFF;
            }
            if (singleColor && immediateColor == LED_OFF) {
                if (cycleScheduler != null) {
                    cycleScheduler.shutdown();
                    cycleScheduler = null;
                }
                return;
            }
            if (cycleScheduler == null || cycleScheduler.isShutdown()) {
                cycleScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "headunit-led-cycle");
                    t.setDaemon(true);
                    return t;
                });
            }
            if (immediateColor != LED_OFF) {
                cycleScheduler.execute(() -> {
                    if (!isCycleGenerationActive(gen)) return;
                    // Broadcast color < 8 so MemorySettingService stops its built-in hardcoded loop.
                    sendBroadcastSafe(app, new Intent(ACTION_LOOP_THREE_LAMP)
                            .putExtra(EXTRA_THREE_LAMP_COLOR, immediateColor));
                    invokeSetThreeLed(immediateColor);
                });
            }
            if (singleColor) {
                cycleScheduler.shutdown();
                cycleScheduler = null;
            } else {
                cycleTask = cycleScheduler.scheduleWithFixedDelay(() -> {
                    if (!isCycleGenerationActive(gen)) return;
                    if (ledColor(app) != LED_CYCLE || !isScreenOn(app)) {
                        stopLedCycle();
                        return;
                    }
                    int curMask = ledCycleMask(app);
                    boolean curRandom = ledCycleRandom(app);
                    if (Integer.bitCount(curMask) <= 1) {
                        int sole = firstCycleColor(curMask);
                        activeCycleColor = sole;
                        invokeSetThreeLed(sole);
                        stopCycleTaskOnly(gen);
                        return;
                    }
                    int next = nextCycleColor(activeCycleColor, curMask, curRandom,
                            curRandom ? CYCLE_RANDOM.nextInt(7) : 0);
                    activeCycleColor = next;
                    invokeSetThreeLed(next);
                }, periodMs, periodMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    private static boolean isCycleGenerationActive(long gen) {
        synchronized (CYCLE_LOCK) {
            return cycleGen == gen;
        }
    }

    private static void stopCycleTaskOnly(long expectedGen) {
        synchronized (CYCLE_LOCK) {
            if (cycleGen != expectedGen) return;
            if (cycleTask != null) {
                cycleTask.cancel(false);
                cycleTask = null;
            }
            if (cycleScheduler != null) {
                cycleScheduler.shutdown();
                cycleScheduler = null;
            }
        }
    }

    private static void ensureSleepReceiver(Context app) {
        synchronized (CYCLE_LOCK) {
            if (sleepReceiverRegistered || app == null) return;
            sleepReceiverRegistered = true;
        }
        try {
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            filter.addAction(ACTION_MCU_ACC_OFF);
            filter.addAction(ACTION_AUTO_SLEEP_WAKE_STATE);
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    if (ACTION_AUTO_SLEEP_WAKE_STATE.equals(intent.getAction())) {
                        int state = intent.getIntExtra(EXTRA_SLEEP_WAKE_STATE, -1);
                        if (state != 0) return;
                    }
                    stopLedCycle();
                }
            }, filter);
        } catch (Throwable t) {
            synchronized (CYCLE_LOCK) {
                sleepReceiverRegistered = false;
            }
            Log.w(TAG, "Failed to register LED cycle sleep receiver", t);
        }
    }

    private static void invokeSetThreeLed(int color) {
        Method method = setThreeLedMethod;
        if (!setThreeLedResolved) {
            try {
                Class<?> hw = Class.forName("android.os.Hardware");
                method = hw.getMethod("setthreeLedenable", int.class);
                setThreeLedMethod = method;
            } catch (Throwable t) {
                Log.w(TAG, "Hardware.setthreeLedenable unavailable", t);
            } finally {
                setThreeLedResolved = true;
            }
        }
        if (method == null) return;
        try {
            method.invoke(null, color);
        } catch (Throwable t) {
            Log.w(TAG, "Hardware.setthreeLedenable invocation failed", t);
        }
    }

    private static void invokeSetRadioAntennaArm(int value) {
        Method method = setRadioAntennaMethod;
        if (!setRadioAntennaResolved) {
            try {
                Class<?> hw = Class.forName("android.os.Hardware");
                method = hw.getMethod("setRadioAntennaArm", int.class);
                setRadioAntennaMethod = method;
            } catch (Throwable t) {
                Log.w(TAG, "Hardware.setRadioAntennaArm unavailable", t);
            } finally {
                setRadioAntennaResolved = true;
            }
        }
        if (method == null) return;
        try {
            method.invoke(null, value);
        } catch (Throwable t) {
            Log.w(TAG, "Hardware.setRadioAntennaArm invocation failed", t);
        }
    }

    /**
     * Startup sanity probe against {@code SettingFeature}: checks that {@code getAudioParam(14)}
     * matches {@code mcu_system_volume}. Reports result on the main thread.
     */
    static void probeService(Context c, Consumer<Boolean> callback) {
        if (c == null || callback == null) return;
        Context app = c.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        runWithService(app, binder -> {
            int remoteVol = queryInt(binder, TX_GET_AUDIO_PARAM, AUDIO_SYSTEM_VOLUME);
            int mirrorVol = readInt(app, KEY_SYSTEM_VOLUME, -1);
            boolean ok = remoteVol >= 0 && (mirrorVol < 0 || remoteVol == mirrorVol);
            main.post(() -> callback.accept(ok));
        });
    }

    static ContentObserver observe(Context c, Runnable onChanged) {
        if (c == null || onChanged == null) return null;
        try {
            ContentObserver obs = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) {
                    onChanged.run();
                }

                @Override public void onChange(boolean selfChange, Uri uri) {
                    onChanged.run();
                }
            };
            c.getApplicationContext().getContentResolver().registerContentObserver(
                    Settings.System.CONTENT_URI, true, obs);
            return obs;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register Settings.System observer", t);
            return null;
        }
    }

    static void unobserve(Context c, ContentObserver obs) {
        if (c == null || obs == null) return;
        try {
            c.getApplicationContext().getContentResolver().unregisterContentObserver(obs);
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Internal Binder & Settings.System plumbing
    // -------------------------------------------------------------------------

    private static int systemSettingState(Context c) {
        return readInt(c, KEY_SYSTEM_STATE, 0);
    }

    interface SystemIntOverride {
        int getSystemInt(String key, int fallback);
    }

    private static int readInt(Context c, String key, int fallback) {
        if (c == null) return fallback;
        if (c instanceof SystemIntOverride) {
            return ((SystemIntOverride) c).getSystemInt(key, fallback);
        }
        try {
            ContentResolver cr = c.getApplicationContext().getContentResolver();
            return Settings.System.getInt(cr, key, fallback);
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static String readString(Context c, String key) {
        if (c == null) return null;
        try {
            ContentResolver cr = c.getApplicationContext().getContentResolver();
            return Settings.System.getString(cr, key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeInt(Context c, String key, int value) {
        if (c == null) return;
        try {
            ContentResolver cr = c.getApplicationContext().getContentResolver();
            Settings.System.putInt(cr, key, value);
        } catch (Throwable t) {
            Log.w(TAG, "Settings.System write failed for " + key, t);
        }
    }

    private static void sendBroadcastSafe(Context app, Intent intent) {
        try {
            app.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Broadcast failed: " + intent.getAction(), t);
        }
    }

    private static void runWithService(Context app, Consumer<IBinder> op) {
        IO.execute(() -> {
            IBinder current;
            synchronized (LOCK) {
                current = service;
                if (current == null || !current.isBinderAlive()) {
                    service = null;
                    if (PENDING.size() >= MAX_PENDING_OPS) {
                        PENDING.remove(0);
                    }
                    PENDING.add(op);
                    if (!bindingStarted) {
                        bindingStarted = true;
                        bindLocked(app);
                    }
                    return;
                }
            }
            op.accept(current);
        });
    }

    private static void bindLocked(Context app) {
        try {
            Intent intent = new Intent(SERVICE_ACTION).setPackage(SERVICE_PKG);
            boolean bound = app.bindService(intent, CONNECTION, Context.BIND_AUTO_CREATE);
            if (!bound) {
                bindingStarted = false;
                PENDING.clear();
            }
        } catch (Throwable t) {
            Log.w(TAG, "bindService failed for SettingFeature", t);
            bindingStarted = false;
            PENDING.clear();
        }
    }

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            final List<Consumer<IBinder>> toRun;
            synchronized (LOCK) {
                service = binder;
                bindingStarted = true;
                toRun = new ArrayList<>(PENDING);
                PENDING.clear();
            }
            if (!toRun.isEmpty()) {
                IO.execute(() -> {
                    for (Consumer<IBinder> op : toRun) {
                        op.accept(binder);
                    }
                });
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            synchronized (LOCK) {
                service = null;
                bindingStarted = false;
            }
        }

        @Override public void onBindingDied(ComponentName name) {
            synchronized (LOCK) {
                service = null;
                bindingStarted = false;
            }
        }

        @Override public void onNullBinding(ComponentName name) {
            synchronized (LOCK) {
                service = null;
                bindingStarted = false;
                PENDING.clear();
            }
        }
    };

    private static void transact(IBinder binder, int code, Consumer<Parcel> writer) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR);
            writer.accept(data);
            binder.transact(code, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "SettingFeature transact " + code + " failed", t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static int queryInt(IBinder binder, int code, int arg) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR);
            data.writeInt(arg);
            binder.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Throwable t) {
            Log.w(TAG, "SettingFeature query " + code + " failed", t);
            return -1;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
