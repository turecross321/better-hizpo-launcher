package dev.hizpo.launcher;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Controls the head unit's stock FM/AM radio service via {@code RadioFeature} / {@code RadioCallback}
 * Binder transactions and emits immutable state snapshots on changes.
 */
public class RadioController {
    private static final String TAG = "RadioController";
    private static final String RADIO_ACTION = "com.nwd.radio.service.ACTION_RADIO_SERVICE";
    private static final String RADIO_PKG = "com.nwd.radio.service";
    private static final String RADIO_CLS = "com.nwd.radio.service.RadioService";
    private static final String RADIO_FEATURE_DESC = "com.nwd.radio.service.RadioFeature";
    private static final String RADIO_CALLBACK_DESC = "com.nwd.radio.service.RadioCallback";

    private static final String ACTION_MEDIA_PLAY = "com.nwd.ACTION_MEDIA_PLAY";
    private static final String ACTION_APP_IN_OUT = "com.nwd.action.ACTION_APP_IN_OUT";
    private static final String ACTION_RADIO_STATE = "com.nwd.radio.service.ACTION_RADIO_STATE";
    private static final String EXTRA_APP_ID = "extra_app_id";
    private static final String EXTRA_APPID_LEGACY = "extra_appid";
    private static final String EXTRA_OPERATION = "extra_app_operation";
    private static final String EXTRA_APP_EVENT = "extra_app_event";
    private static final int APPID_RADIO = 8;
    private static final int APP_OP_IN = 1;
    private static final String ACTION_REQUEST_CHANGE_SOURCE = "com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE";
    private static final String ACTION_CHANGE_SOURCE = "com.nwd.action.ACTION_CHANGE_SOURCE";
    private static final String ACTION_MCU_STATE_CHANGE = "com.nwd.action.ACTION_MCU_STATE_CHANGE";
    private static final String EXTRA_SOURCE_ID = "extra_source_id";
    private static final String EXTRA_MCU_STATE = "extra_mcu_state";
    private static final byte SOURCE_ID_RADIO = 4;

    static final long BIND_TIMEOUT_MS = 4000L;
    static final long DISCONNECT_REBIND_DELAY_MS = 1200L;
    static final long PENDING_ACTION_TTL_MS = 10_000L;
    static final long ACTIVATE_VERIFY_EARLY_MS = 450L;
    static final long ACTIVATE_VERIFY_LATE_MS = 1100L;
    static final long FOCUS_LOSS_GRACE_MS = 350L;
    static final long POST_ACTIVATE_CMD_DELAY_MS = 450L;
    static final long POST_ACTIVATE_TUNE_VERIFY_MS = 700L;
    static final long POST_ACTIVATE_REFRESH_EARLY_MS = 550L;
    static final long POST_ACTIVATE_REFRESH_LATE_MS = 1500L;

    private static final int TX_SET_FREQ = 1;
    private static final int TX_GET_FREQ = 2;
    /** Fine frequency step (+/-0.05 MHz FM via AWRadioManager.seek -> computeIncrease/DecreaseStation). */
    private static final int TX_SEEK = 3;
    /** Hardware station auto-seek (AWRadioManager.search -> stops on next strong signal). */
    private static final int TX_SEARCH = 4;
    private static final int TX_CHANGE_BAND = 5;
    private static final int TX_AMS = 6;
    private static final int TX_SET_NEAR = 8;
    private static final int TX_IS_NEAR_ON = 9;
    private static final int TX_SET_STEREO = 11;
    private static final int TX_IS_STEREO_ON = 12;
    private static final int TX_SET_RDS = 15;
    private static final int TX_GET_RDS = 16;
    private static final int TX_SAVE_PREFAB = 20;
    private static final int TX_GET_PREFAB = 21;
    private static final int TX_GET_RADIO_STATE = 23;
    private static final int TX_REG_CB = 24;
    private static final int TX_UNREG_CB = 25;
    private static final int TX_PREFAB = 26;
    private static final int TX_GET_RT = 28;
    private static final int TX_GET_SCAN_STATE = 30;

    private static final int CB_NOTIFY_STATE = 1;
    private static final int CB_NOTIFY_FREQ = 2;
    private static final int CB_NOTIFY_NEAR = 3;
    private static final int CB_NOTIFY_STEREO_ON = 5;
    private static final int CB_NOTIFY_RDS = 6;
    private static final int CB_NOTIFY_PREFAB = 8;
    private static final int CB_NOTIFY_RT = 13;
    private static final int CB_NOTIFY_SCAN_STATE = 14;

    private static final byte RDS_TYPE_RDS = (byte) 128;
    private static final int RDS_FLAG_RDS = 128;

    private static final byte STATE_SEARCH = 2;
    private static final byte STATE_SCAN = 3;

    private static final String[] BAND_NAMES = {
            "FM1", "FM2", "FM3", "AM1", "AM2", "AM3", "FML1", "FML2", "FML3"
    };

    static final class Preset {
        final int freq;
        final int band;
        final String ps;

        Preset(int freq, int band, String ps) {
            this.freq = freq;
            this.band = band;
            this.ps = ps;
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof Preset)) return false;
            Preset p = (Preset) o;
            return freq == p.freq && band == p.band && ps.equals(p.ps);
        }

        @Override public int hashCode() {
            return Objects.hash(freq, band, ps);
        }
    }

    /** Where the tuner stands, immutable so that equal states can be told apart without text. */
    static final class State {
        static final State EMPTY = new State(0, 0, "FM1", "", "", false, false, true, true,
                Collections.emptyList(), false, "", false);

        final int freq, band;
        final String bandName, ps, rt, rawRt;
        final boolean scanning, loc, stereo, rds, livePs, connected;
        final List<Preset> presets;

        State(int freq, int band, String bandName, String ps, String rt, boolean scanning, boolean loc,
              boolean stereo, boolean rds, List<Preset> presets) {
            this(freq, band, bandName, ps, rt, scanning, loc, stereo, rds, presets, ps != null && !ps.isEmpty(), rt, true);
        }

        State(int freq, int band, String bandName, String ps, String rt, boolean scanning, boolean loc,
              boolean stereo, boolean rds, List<Preset> presets, boolean livePs) {
            this(freq, band, bandName, ps, rt, scanning, loc, stereo, rds, presets, livePs, rt, true);
        }

        State(int freq, int band, String bandName, String ps, String rt, boolean scanning, boolean loc,
              boolean stereo, boolean rds, List<Preset> presets, boolean livePs, String rawRt) {
            this(freq, band, bandName, ps, rt, scanning, loc, stereo, rds, presets, livePs, rawRt, true);
        }

        State(int freq, int band, String bandName, String ps, String rt, boolean scanning, boolean loc,
              boolean stereo, boolean rds, List<Preset> presets, boolean livePs, String rawRt, boolean connected) {
            this.freq = freq;
            this.band = band;
            this.bandName = bandName;
            this.ps = ps;
            this.rt = rt;
            this.rawRt = rawRt == null ? "" : rawRt;
            this.scanning = scanning;
            this.loc = loc;
            this.stereo = stereo;
            this.rds = rds;
            this.presets = presets;
            this.livePs = livePs;
            this.connected = connected;
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof State)) return false;
            State s = (State) o;
            return freq == s.freq && band == s.band && scanning == s.scanning && loc == s.loc
                    && stereo == s.stereo && rds == s.rds && livePs == s.livePs && connected == s.connected
                    && bandName.equals(s.bandName) && ps.equals(s.ps)
                    && rt.equals(s.rt) && rawRt.equals(s.rawRt) && presets.equals(s.presets);
        }

        @Override public int hashCode() {
            return Objects.hash(freq, band, ps, rt, rawRt, scanning, loc, stereo, rds, livePs, connected);
        }
    }

    /**
     * Pure-Java RDS PS settle and confirmation tracker.
     * Clears any pre-tune stale PS on band/frequency change and requires per-candidate dwell
     * ({@link #BRAND_HOLD_MS} for known clean brands, {@link #CANDIDATE_HOLD_MS} for unknown names)
     * or repeated identical reads, while letting known clean brands rescue and lock scrolling Dynamic PS.
     */
    static final class PsLearner {
        static final long BRAND_HOLD_MS = 850L;
        static final long CANDIDATE_HOLD_MS = 1800L;
        static final long SETTLE_MS = BRAND_HOLD_MS;
        private static final int MAX_CYCLE_KEYS = 24;
        private static final int DYNAMIC_ANCHOR_MIN_CYCLES = 3;
        private static final int DYNAMIC_ANCHOR_LEAD = 2;

        static final class Result {
            final boolean tuned;
            final boolean psChanged;
            final String learnedName;

            Result(boolean tuned, boolean psChanged, String learnedName) {
                this.tuned = tuned;
                this.psChanged = psChanged;
                this.learnedName = learnedName;
            }
        }

        private int band;
        private int freq;
        private String ps = "";
        private boolean psIsKnownBrand;
        private String pendingPs = "";
        private int pendingCount;
        private int churnCount;
        private boolean dynamicPsLocked;
        private long tuneAtMs;
        private long pendingSinceMs;
        private String lastLearnedPs = "";
        private int lastLearnedBand;
        private int lastLearnedFreq;
        private String lastSeenKey = "";
        private final Map<String, Integer> cycleCounts = new HashMap<>();

        void init(int newBand, int newFreq, String rawPs, long nowMs) {
            band = newBand;
            freq = newFreq;
            ps = "";
            psIsKnownBrand = false;
            pendingPs = "";
            pendingCount = 0;
            churnCount = 0;
            dynamicPsLocked = false;
            tuneAtMs = nowMs;
            pendingSinceMs = nowMs;
            lastLearnedPs = "";
            lastLearnedBand = newBand;
            lastLearnedFreq = newFreq;
            lastSeenKey = "";
            cycleCounts.clear();
            String valid = RadioStationStore.cleanRdsName(cleanText(rawPs), newFreq);
            if (!valid.isEmpty()) {
                String key = RadioStationStore.channelKey(valid);
                if (!key.isEmpty()) {
                    lastSeenKey = key;
                    cycleCounts.put(key, 1);
                }
                if (RadioLogoCatalog.isKnownCleanBrand(valid)) {
                    ps = valid;
                    psIsKnownBrand = true;
                    lastLearnedPs = valid;
                } else {
                    pendingPs = valid;
                    pendingCount = 1;
                }
            }
        }

        Result onFreqAndPs(int newBand, int newFreq, String rawPs, long nowMs) {
            boolean tuned = newBand != band || newFreq != freq;
            if (tuned) {
                band = newBand;
                freq = newFreq;
                ps = "";
                psIsKnownBrand = false;
                pendingPs = "";
                pendingCount = 0;
                churnCount = 0;
                dynamicPsLocked = false;
                tuneAtMs = nowMs;
                pendingSinceMs = nowMs;
                lastLearnedPs = "";
                lastLearnedBand = newBand;
                lastLearnedFreq = newFreq;
                lastSeenKey = "";
                cycleCounts.clear();
                return new Result(true, true, "");
            }
            String valid = RadioStationStore.cleanRdsName(cleanText(rawPs), newFreq);
            if (valid.isEmpty()) {
                if (!(dynamicPsLocked && RadioLogoCatalog.isKnownCleanBrand(pendingPs))) {
                    pendingPs = "";
                    pendingCount = 0;
                    pendingSinceMs = nowMs;
                }
                return new Result(false, false, "");
            }
            String key = RadioStationStore.channelKey(valid);
            if (!key.isEmpty() && !key.equals(lastSeenKey)) {
                lastSeenKey = key;
                if (cycleCounts.containsKey(key) || cycleCounts.size() < MAX_CYCLE_KEYS) {
                    cycleCounts.put(key, cycleCounts.getOrDefault(key, 0) + 1);
                }
            }
            boolean candidateIsBrand = RadioLogoCatalog.isKnownCleanBrand(valid);
            if (psIsKnownBrand) {
                if (valid.equals(ps)) {
                    pendingPs = "";
                    pendingCount = 0;
                    return new Result(false, false, "");
                }
                boolean brandRefinement = candidateIsBrand
                        && RadioStationStore.channelKey(valid).contains(RadioStationStore.channelKey(ps))
                        && valid.length() > ps.length();
                if (!brandRefinement) {
                    pendingPs = "";
                    pendingCount = 0;
                    dynamicPsLocked = true;
                    return new Result(false, false, "");
                }
            }
            if (dynamicPsLocked && !candidateIsBrand) {
                if (ps.isEmpty() && isDynamicAnchorWinner(key)) {
                    ps = valid;
                    psIsKnownBrand = false;
                    pendingPs = "";
                    pendingCount = 0;
                    return new Result(false, true, shouldLearn(newBand, newFreq, valid) ? valid : "");
                }
                return new Result(false, false, "");
            }
            if (valid.equals(ps)) {
                pendingPs = "";
                pendingCount = 0;
                return new Result(false, false, "");
            }
            boolean hadStableName = !ps.isEmpty();
            if (valid.equals(pendingPs)) {
                pendingCount++;
            } else {
                if (hadStableName || !pendingPs.isEmpty()) {
                    if (!candidateIsBrand) {
                        churnCount++;
                        if ((hadStableName && churnCount >= 2) || (!hadStableName && churnCount >= 3)) {
                            // Station is scrolling non-brand dynamic PS fragments: lock out unknown fragments,
                            // while still allowing a known clean brand to rescue and lock later.
                            dynamicPsLocked = true;
                            pendingPs = "";
                            pendingCount = 0;
                            return new Result(false, false, "");
                        }
                    }
                }
                pendingPs = valid;
                pendingCount = 1;
                pendingSinceMs = nowMs;
            }
            boolean confirmed = false;
            if (candidateIsBrand) {
                confirmed = pendingCount >= 2;
            } else if (!hadStableName) {
                confirmed = pendingCount >= 3;
            } else {
                boolean isRefinement = RadioStationStore.channelKey(valid).contains(RadioStationStore.channelKey(ps))
                        && valid.length() > ps.length();
                if (isRefinement) {
                    confirmed = pendingCount >= 2;
                } else if (pendingCount >= 2) {
                    // Station changed its PS after already locking a non-brand name (Dynamic PS): lock the original name.
                    dynamicPsLocked = true;
                    pendingPs = "";
                    pendingCount = 0;
                    return new Result(false, false, "");
                }
            }
            if (confirmed) {
                ps = valid;
                psIsKnownBrand = candidateIsBrand;
                if (candidateIsBrand) dynamicPsLocked = true;
                pendingPs = "";
                pendingCount = 0;
                String toLearn = shouldLearn(newBand, newFreq, valid) ? valid : "";
                return new Result(false, true, toLearn);
            }
            return new Result(false, false, "");
        }

        private long requiredHoldMs(boolean candidateIsBrand) {
            if (candidateIsBrand) return BRAND_HOLD_MS;
            return churnCount == 0 ? CANDIDATE_HOLD_MS : CANDIDATE_HOLD_MS + 700L;
        }

        Result tick(long nowMs) {
            if (pendingPs.isEmpty()) {
                return new Result(false, false, "");
            }
            boolean candidateIsBrand = RadioLogoCatalog.isKnownCleanBrand(pendingPs);
            if (dynamicPsLocked && !candidateIsBrand) {
                return new Result(false, false, "");
            }
            long readyAt = pendingSinceMs + requiredHoldMs(candidateIsBrand);
            if (nowMs < readyAt) {
                return new Result(false, false, "");
            }
            String valid = pendingPs;
            pendingPs = "";
            pendingCount = 0;
            if (psIsKnownBrand && !(candidateIsBrand
                    && RadioStationStore.channelKey(valid).contains(RadioStationStore.channelKey(ps))
                    && valid.length() > ps.length())) {
                return new Result(false, false, "");
            }
            if (!ps.isEmpty() && !candidateIsBrand
                    && !(RadioStationStore.channelKey(valid).contains(RadioStationStore.channelKey(ps))
                    && valid.length() > ps.length())) {
                dynamicPsLocked = true;
                return new Result(false, false, "");
            }
            ps = valid;
            psIsKnownBrand = candidateIsBrand;
            if (candidateIsBrand) dynamicPsLocked = true;
            String toLearn = shouldLearn(band, freq, valid) ? valid : "";
            return new Result(false, true, toLearn);
        }

        long pendingDelayMs(long nowMs) {
            if (pendingPs.isEmpty()) return 0L;
            boolean candidateIsBrand = RadioLogoCatalog.isKnownCleanBrand(pendingPs);
            if (dynamicPsLocked && !candidateIsBrand) return 0L;
            long readyAt = pendingSinceMs + requiredHoldMs(candidateIsBrand);
            return Math.max(1L, readyAt - nowMs);
        }

        int band() { return band; }
        int freq() { return freq; }
        String ps() { return ps; }
        String pendingPs() { return pendingPs; }
        boolean isDynamicPsLocked() { return dynamicPsLocked; }

        /**
         * True when a recurring anchor word in a scrolling Dynamic PS sequence clearly outpaces all
         * transient fragments across distinct appearance cycles.
         */
        private boolean isDynamicAnchorWinner(String key) {
            if (key == null || key.isEmpty()) return false;
            int count = cycleCounts.getOrDefault(key, 0);
            if (count < DYNAMIC_ANCHOR_MIN_CYCLES) return false;
            int secondBest = 0;
            for (Map.Entry<String, Integer> entry : cycleCounts.entrySet()) {
                if (!key.equals(entry.getKey())) {
                    int c = entry.getValue();
                    if (c > secondBest) secondBest = c;
                }
            }
            return count >= secondBest + DYNAMIC_ANCHOR_LEAD;
        }

        private boolean shouldLearn(int b, int f, String valid) {
            if (f <= 0 || valid.isEmpty()) return false;
            if (valid.equals(lastLearnedPs) && f == lastLearnedFreq && b == lastLearnedBand) {
                return false;
            }
            lastLearnedPs = valid;
            lastLearnedBand = b;
            lastLearnedFreq = f;
            return true;
        }
    }

    /**
     * Pure-Java asymmetric-hysteresis estimator for radio signal quality (0..4 bars).
     * Rises smoothly within ~0.75 s, holds steady across brief 1.5-2.5 s multipath dips while driving,
     * and resets immediately whenever the tuned frequency or band changes so a fresh station never
     * inherits the previous station's bars.
     */
    static final class SignalMeter {
        static final long RISE_STEP_MS = 250L;
        static final long HOLD_DOWN_MS = 2200L;
        static final long FALL_STEP_MS = 600L;

        private int lastFreq;
        private boolean lastAm;
        private boolean scanning;
        private int raw;
        private int level;
        private boolean falling;
        private long nextStepMs = -1L;

        static int computeRaw(int freq, boolean am, boolean scanning, boolean stereo,
                              boolean livePs, boolean liveRt) {
            return computeRaw(freq, am, scanning, stereo, livePs, liveRt, -1);
        }

        /**
         * Computes raw quality 0..4 from live reception indicators, optionally fused with a
         * normalized hardware RSSI level (0..4, or &lt; 0 when unavailable).
         */
        static int computeRaw(int freq, boolean am, boolean scanning, boolean stereo,
                              boolean livePs, boolean liveRt, int rssiLevel) {
            if (freq <= 0 || scanning) return 0;
            int q;
            if (am) {
                q = stereo ? 3 : 2;
            } else {
                boolean hasRds = livePs || liveRt;
                if (stereo && hasRds) q = 4;
                else if (stereo) q = 3;
                else if (hasRds) q = 2;
                else q = 1;
            }
            if (rssiLevel >= 0) {
                int clamped = Math.max(0, Math.min(4, rssiLevel));
                q = Math.round((q + clamped) / 2f);
            }
            return q;
        }

        boolean update(State s, long nowMs) {
            boolean am = RadioStationStore.isAm(s.band, s.freq);
            return update(s.freq, am, s.scanning, s.stereo, s.livePs, s.rt != null && !s.rt.isEmpty(), nowMs);
        }

        boolean update(int freq, boolean am, boolean scanning, boolean stereo,
                       boolean livePs, boolean liveRt, long nowMs) {
            return update(freq, am, scanning, stereo, livePs, liveRt, -1, nowMs);
        }

        boolean update(int freq, boolean am, boolean scanning, boolean stereo,
                       boolean livePs, boolean liveRt, int rssiLevel, long nowMs) {
            int prevLevel = level;
            boolean prevScanning = this.scanning;
            boolean freqChanged = freq != lastFreq || am != lastAm;
            lastFreq = freq;
            lastAm = am;
            this.scanning = scanning;
            raw = computeRaw(freq, am, scanning, stereo, livePs, liveRt, rssiLevel);

            if (freq <= 0 || scanning) {
                level = 0;
                falling = false;
                nextStepMs = -1L;
            } else if (freqChanged || prevScanning) {
                level = Math.min(raw, 1);
                falling = false;
                nextStepMs = raw > level ? nowMs + RISE_STEP_MS : -1L;
            } else {
                advance(nowMs);
            }
            return level != prevLevel || this.scanning != prevScanning;
        }

        boolean tick(long nowMs) {
            if (nextStepMs < 0 || nowMs < nextStepMs) return false;
            int prev = level;
            advance(nowMs);
            return level != prev;
        }

        long nextStepDelayMs(long nowMs) {
            if (nextStepMs < 0) return 0L;
            return Math.max(1L, nextStepMs - nowMs);
        }

        int level() {
            return level;
        }

        int raw() {
            return raw;
        }

        boolean isScanning() {
            return scanning;
        }

        private void advance(long nowMs) {
            if (raw > level) {
                if (falling || nextStepMs < 0) {
                    falling = false;
                    nextStepMs = nowMs + RISE_STEP_MS;
                }
                while (raw > level && nowMs >= nextStepMs) {
                    level++;
                    nextStepMs = raw > level ? nextStepMs + RISE_STEP_MS : -1L;
                }
            } else if (raw < level) {
                if (!falling || nextStepMs < 0) {
                    falling = true;
                    nextStepMs = nowMs + HOLD_DOWN_MS;
                }
                while (raw < level && nowMs >= nextStepMs) {
                    level--;
                    if (raw < level) {
                        nextStepMs += FALL_STEP_MS;
                    } else {
                        nextStepMs = -1L;
                        falling = false;
                    }
                }
            } else {
                falling = false;
                nextStepMs = -1L;
            }
        }
    }

    /**
     * Pure-Java connection lifecycle, exponential backoff, watchdog timeout, and bounded pending-action
     * queue for {@code com.nwd.radio.service}. Kept free of Android runtime calls so it is unit-testable.
     */
    static final class ConnectionTracker {
        enum Phase { DISCONNECTED, BINDING, CONNECTED }

        enum ActionKind {
            TUNE, SEEK, SEARCH, CHANGE_BAND, AMS, PREFEB, SET_LOC, SET_STEREO, SET_RDS, SAVE_PRESET
        }

        static final long[] BACKOFF_MS = { 500L, 1000L, 2000L, 4000L, 5000L };
        static final int MAX_PENDING = 8;

        static final class PendingAction {
            final ActionKind kind;
            final int arg1;
            final int arg2;
            final int arg3;
            final boolean flag;
            final long queuedAtMs;

            PendingAction(ActionKind kind, int arg1, int arg2, int arg3, boolean flag, long queuedAtMs) {
                this.kind = kind;
                this.arg1 = arg1;
                this.arg2 = arg2;
                this.arg3 = arg3;
                this.flag = flag;
                this.queuedAtMs = queuedAtMs;
            }

            boolean isNavigation() {
                switch (kind) {
                    case TUNE:
                    case SEEK:
                    case SEARCH:
                    case CHANGE_BAND:
                    case AMS:
                    case PREFEB:
                        return true;
                    default:
                        return false;
                }
            }

            static PendingAction tune(int freq, int band, int presetIndex, long nowMs) {
                return new PendingAction(ActionKind.TUNE, freq, band, presetIndex, false, nowMs);
            }

            static PendingAction flagAction(ActionKind kind, boolean flag, long nowMs) {
                return new PendingAction(kind, 0, 0, 0, flag, nowMs);
            }

            static PendingAction simple(ActionKind kind, long nowMs) {
                return new PendingAction(kind, 0, 0, 0, false, nowMs);
            }

            static PendingAction savePreset(int index, long nowMs) {
                return new PendingAction(ActionKind.SAVE_PRESET, index, 0, 0, false, nowMs);
            }
        }

        private boolean started;
        private Phase phase = Phase.DISCONNECTED;
        private boolean boundHandle;
        private int backoffIndex;
        private long bindStartedAtMs;
        private long tuneGeneration;
        private final List<PendingAction> pending = new ArrayList<>();

        void start() {
            started = true;
            backoffIndex = 0;
        }

        void stop() {
            started = false;
            phase = Phase.DISCONNECTED;
            backoffIndex = 0;
            pending.clear();
            tuneGeneration++;
        }

        boolean isStarted() { return started; }
        Phase phase() { return phase; }
        boolean isConnected() { return phase == Phase.CONNECTED; }
        boolean hasBoundHandle() { return boundHandle; }
        long tuneGeneration() { return tuneGeneration; }
        long nextTuneGeneration() { return ++tuneGeneration; }

        boolean shouldBindNow() {
            return started && phase == Phase.DISCONNECTED;
        }

        void onBindAttemptResult(boolean ok, long nowMs) {
            if (!started) {
                phase = Phase.DISCONNECTED;
                boundHandle = ok;
                return;
            }
            if (ok) {
                phase = Phase.BINDING;
                boundHandle = true;
                bindStartedAtMs = nowMs;
            } else {
                phase = Phase.DISCONNECTED;
                boundHandle = false;
            }
        }

        void onUnbound() {
            boundHandle = false;
        }

        long nextRetryDelayMs() {
            int idx = Math.min(backoffIndex, BACKOFF_MS.length - 1);
            if (backoffIndex < BACKOFF_MS.length - 1) backoffIndex++;
            return BACKOFF_MS[idx];
        }

        void resetBackoff() {
            backoffIndex = 0;
        }

        boolean onConnected() {
            if (!started) return false;
            phase = Phase.CONNECTED;
            backoffIndex = 0;
            return true;
        }

        boolean onDisconnected() {
            phase = Phase.DISCONNECTED;
            return started;
        }

        boolean isBindTimedOut(long nowMs) {
            return started && phase == Phase.BINDING && (nowMs - bindStartedAtMs) >= BIND_TIMEOUT_MS;
        }

        boolean onBindTimeout(long nowMs) {
            if (!isBindTimedOut(nowMs)) return false;
            phase = Phase.DISCONNECTED;
            return true;
        }

        void enqueue(PendingAction action) {
            if (!started || action == null) return;
            if (action.isNavigation()) {
                for (int i = pending.size() - 1; i >= 0; i--) {
                    if (pending.get(i).isNavigation()) pending.remove(i);
                }
            } else {
                for (int i = pending.size() - 1; i >= 0; i--) {
                    if (pending.get(i).kind == action.kind) pending.remove(i);
                }
            }
            while (pending.size() >= MAX_PENDING) pending.remove(0);
            pending.add(action);
        }

        List<PendingAction> drainValidPending(long nowMs) {
            if (pending.isEmpty()) return Collections.emptyList();
            List<PendingAction> out = new ArrayList<>(pending.size());
            for (int i = 0; i < pending.size(); i++) {
                PendingAction a = pending.get(i);
                if (nowMs - a.queuedAtMs <= PENDING_ACTION_TTL_MS) {
                    out.add(a);
                }
            }
            pending.clear();
            return out;
        }

        int pendingSize() {
            return pending.size();
        }

        boolean shouldReplayPostActivateTune(long expectedGen, int targetFreq, int targetBand,
                                             int actualFreq, int actualBand, boolean paused) {
            return started && !paused && tuneGeneration == expectedGen
                    && (actualFreq != targetFreq || actualBand != targetBand);
        }
    }

    private interface ParcelWriter {
        void write(Parcel in);
    }

    private interface ParcelReader {
        void read(Parcel out);
    }

    private final Context context;
    private final Consumer<State> onState;
    private final Object lock = new Object();
    private final ConnectionTracker connTracker = new ConnectionTracker();
    private volatile Runnable onTuned; // what is playing changed: for the home screen's media card
    private volatile Runnable onActivate; // pause local media when switching audio back to radio
    private volatile boolean streaming; // the radio page is open and wants every change
    private volatile boolean paused;
    private android.media.AudioFocusRequest radioFocusReq;
    private boolean hasRadioFocus;
    private boolean everActivated;
    private long activationGeneration;
    private long lastActivateMs;
    private final android.media.AudioManager.OnAudioFocusChangeListener radioFocusListener = focusChange -> {
        boolean shouldPause;
        synchronized (lock) {
            shouldPause = shouldPauseOnFocusLoss(focusChange, hasRadioFocus, paused, lastActivateMs, nowMs());
            if (shouldPause) {
                hasRadioFocus = false;
            }
        }
        if (shouldPause) pauseAudio();
    };
    private State lastEmitted;

    private volatile IBinder service;
    private IBinder.DeathRecipient activeDeathRecipient;
    private boolean receiverRegistered;

    private final ScheduledExecutorService ipc = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "RadioIpc");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> retryFuture;
    private ScheduledFuture<?> watchdogFuture;
    private ScheduledFuture<?> activateVerifyEarlyFuture;
    private ScheduledFuture<?> activateVerifyLateFuture;
    private ScheduledFuture<?> earlyRefreshFuture;
    private ScheduledFuture<?> lateRefreshFuture;
    private ScheduledFuture<?> tuneVerifyFuture;
    private ScheduledFuture<?> delayedCmdFuture;

    private static final long SKIP_CHAIN_WINDOW_MS = 1200L;

    private int freq;
    private int band;
    private int pendingSkipFreq;
    private boolean pendingSkipAm;
    private long pendingSkipUntilMs;
    private String ps = "";
    private String pendingPs = "";
    private String rt = "";
    private String pendingRt = "";
    private String rawRt = "";
    private boolean scanning;
    private boolean loc;
    private boolean stereo;
    private boolean rds;
    private final List<Preset> presets = new ArrayList<>();
    private final PsLearner psLearner = new PsLearner();
    private final Handler settleHandler;
    private final Runnable settleTick = this::onSettleTick;
    private volatile RadioStationStore store;

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            Bundle extras = intent.getExtras();
            if (ACTION_CHANGE_SOURCE.equals(action)) {
                int src = extras != null ? readNumericExtra(extras.get(EXTRA_SOURCE_ID), -1) : -1;
                if (src == SOURCE_ID_RADIO) {
                    ensureConnected(true);
                    schedulePostActivateRefresh();
                }
                tuned();
            } else if (ACTION_MCU_STATE_CHANGE.equals(action)) {
                // SourceMgr broadcasts extra_mcu_state as a byte (not int); handle any numeric extra safely.
                int mcuState = extras != null ? readNumericExtra(extras.get(EXTRA_MCU_STATE), -1) : -1;
                if (mcuState == 1) {
                    ensureConnected(true);
                    schedulePostActivateRefresh();
                }
            } else if (ACTION_RADIO_STATE.equals(action)) {
                tuned();
            }
        }
    };

    public RadioController(Context context, Consumer<State> onState) {
        this.context = context.getApplicationContext();
        this.onState = onState;
        Looper looper = Looper.getMainLooper();
        this.settleHandler = looper != null ? new Handler(looper) : null;
    }

    /** Resolves the shared station store lazily (pre-warmed off the main thread in {@link #start()}). */
    private RadioStationStore getOrLoadStore() {
        RadioStationStore s = store;
        if (s == null) {
            s = RadioStationStore.shared(context);
            store = s;
        }
        return s;
    }

    /** Every station ever heard, with the names the tuner announced: more than the six presets of a bank. */
    RadioStationStore stations() {
        return getOrLoadStore();
    }

    public void start() {
        synchronized (lock) {
            if (connTracker.isStarted()) return;
            connTracker.start();
        }
        registerSystemReceiver();
        submitIpc(() -> {
            getOrLoadStore();
            SavedSongsStore.shared(context);
            RadioLogoStore.shared(context);
            attemptBindLocked(false);
        });
    }

    public void stop() {
        cancelSettle();
        IBinder svc;
        IBinder.DeathRecipient dr;
        boolean needUnbind;
        synchronized (lock) {
            connTracker.stop();
            activationGeneration++;
            cancelFuture(retryFuture); retryFuture = null;
            cancelFuture(watchdogFuture); watchdogFuture = null;
            cancelFuture(activateVerifyEarlyFuture); activateVerifyEarlyFuture = null;
            cancelFuture(activateVerifyLateFuture); activateVerifyLateFuture = null;
            cancelFuture(earlyRefreshFuture); earlyRefreshFuture = null;
            cancelFuture(lateRefreshFuture); lateRefreshFuture = null;
            cancelFuture(tuneVerifyFuture); tuneVerifyFuture = null;
            cancelFuture(delayedCmdFuture); delayedCmdFuture = null;
            svc = service;
            dr = activeDeathRecipient;
            service = null;
            activeDeathRecipient = null;
            needUnbind = connTracker.hasBoundHandle();
            connTracker.onUnbound();
        }
        unregisterSystemReceiver();
        abandonRadioFocus();
        if (svc != null && dr != null) {
            try { svc.unlinkToDeath(dr, 0); } catch (RuntimeException ignored) {}
        }
        if (svc != null) {
            final IBinder toUnreg = svc;
            submitIpc(() -> transactRaw(toUnreg, TX_UNREG_CB, in -> in.writeStrongBinder(callback), null));
        }
        if (needUnbind) {
            try {
                context.unbindService(conn);
            } catch (IllegalArgumentException | IllegalStateException ignored) {
            }
        }
        ipc.shutdown();
    }

    private void registerSystemReceiver() {
        synchronized (lock) {
            if (receiverRegistered) return;
            receiverRegistered = true;
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_CHANGE_SOURCE);
        filter.addAction(ACTION_MCU_STATE_CHANGE);
        filter.addAction(ACTION_RADIO_STATE);
        try {
            context.registerReceiver(systemReceiver, filter);
        } catch (RuntimeException ignored) {
            synchronized (lock) { receiverRegistered = false; }
        }
    }

    private void unregisterSystemReceiver() {
        synchronized (lock) {
            if (!receiverRegistered) return;
            receiverRegistered = false;
        }
        try {
            context.unregisterReceiver(systemReceiver);
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void submitIpc(Runnable task) {
        if (ipc.isShutdown()) return;
        try {
            ipc.execute(task);
        } catch (RuntimeException ignored) {
        }
    }

    private ScheduledFuture<?> scheduleIpc(Runnable task, long delayMs) {
        if (ipc.isShutdown()) return null;
        try {
            return ipc.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static void cancelFuture(ScheduledFuture<?> f) {
        if (f != null) f.cancel(false);
    }

    /** Ensures the radio service is bound and alive; if disconnected or dead, triggers immediate rebind. */
    void ensureConnected(boolean immediate) {
        IBinder svc = service;
        boolean alive = false;
        if (svc != null) {
            try {
                alive = svc.isBinderAlive();
            } catch (RuntimeException ignored) {
                alive = false;
            }
        }
        if (svc != null && !alive) {
            onBinderLost(svc, "dead_binder_check");
            return;
        }
        synchronized (lock) {
            if (!connTracker.isStarted()) return;
            if (connTracker.isConnected() && svc != null) return;
            if (immediate) {
                connTracker.resetBackoff();
                cancelFuture(retryFuture);
                retryFuture = null;
            }
            if (connTracker.phase() == ConnectionTracker.Phase.BINDING) {
                if (!connTracker.onBindTimeout(nowMs())) return;
            }
        }
        submitIpc(() -> attemptBindLocked(true));
    }

    /** Runs on the {@code RadioIpc} thread. Safely unbinds any stale handle and binds to {@code RadioService}. */
    private void attemptBindLocked(boolean forceUnbindStale) {
        boolean needUnbind;
        synchronized (lock) {
            if (!connTracker.isStarted()) return;
            if (connTracker.isConnected() && service != null) return;
            if (connTracker.phase() == ConnectionTracker.Phase.BINDING) {
                if (!connTracker.onBindTimeout(nowMs())) return;
                forceUnbindStale = true;
            }
            needUnbind = forceUnbindStale && connTracker.hasBoundHandle();
            if (needUnbind) connTracker.onUnbound();
        }
        if (needUnbind) {
            try {
                context.unbindService(conn);
            } catch (IllegalArgumentException | IllegalStateException ignored) {
            }
        }
        boolean ok = bindRadioService();
        long retryDelay = -1L;
        synchronized (lock) {
            connTracker.onBindAttemptResult(ok, nowMs());
            cancelFuture(watchdogFuture);
            watchdogFuture = null;
            if (ok && connTracker.isStarted()) {
                watchdogFuture = scheduleIpc(this::onBindWatchdog, BIND_TIMEOUT_MS);
            } else if (connTracker.isStarted()) {
                retryDelay = connTracker.nextRetryDelayMs();
            }
        }
        if (retryDelay >= 0L) {
            scheduleReconnect(retryDelay);
        }
    }

    private boolean bindRadioService() {
        Intent explicit = new Intent(RADIO_ACTION)
                .setComponent(new ComponentName(RADIO_PKG, RADIO_CLS));
        try {
            context.startService(explicit);
        } catch (SecurityException | IllegalStateException ignored) {
            // bindService with BIND_AUTO_CREATE still starts the service if startService is restricted.
        }
        try {
            if (context.bindService(explicit, conn, Context.BIND_AUTO_CREATE)) return true;
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "explicit RadioService bind failed", e);
        }
        Intent fallback = new Intent(RADIO_ACTION).setPackage(RADIO_PKG);
        try {
            return context.bindService(fallback, conn, Context.BIND_AUTO_CREATE);
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "fallback RadioService bind failed", e);
            return false;
        }
    }

    private void onBindWatchdog() {
        boolean timedOut;
        long retryDelay = -1L;
        synchronized (lock) {
            watchdogFuture = null;
            timedOut = connTracker.onBindTimeout(nowMs());
            if (timedOut) {
                retryDelay = connTracker.nextRetryDelayMs();
            }
        }
        if (timedOut) {
            Log.w(TAG, "RadioService bind timed out; retrying in " + retryDelay + "ms");
            emitState();
            scheduleReconnect(retryDelay);
        }
    }

    private void scheduleReconnect(long delayMs) {
        synchronized (lock) {
            if (!connTracker.isStarted() || connTracker.isConnected()) return;
            cancelFuture(retryFuture);
            retryFuture = scheduleIpc(() -> attemptBindLocked(true), delayMs);
        }
    }

    private void onBinderLost(IBinder lostBinder, String reason) {
        boolean shouldRetry;
        long delayMs = -1L;
        IBinder.DeathRecipient dr = null;
        synchronized (lock) {
            if (lostBinder != null && service != null && service != lostBinder) {
                return; // stale disconnect/death notification for an older binder
            }
            dr = activeDeathRecipient;
            activeDeathRecipient = null;
            service = null;
            cancelFuture(watchdogFuture);
            watchdogFuture = null;
            shouldRetry = connTracker.onDisconnected();
            if (shouldRetry) {
                delayMs = connTracker.nextRetryDelayMs();
            }
        }
        if (lostBinder != null && dr != null) {
            try { lostBinder.unlinkToDeath(dr, 0); } catch (RuntimeException ignored) {}
        }
        Log.w(TAG, "RadioService binder lost (" + reason + "), retry=" + shouldRetry + " delayMs=" + delayMs);
        emitState();
        if (shouldRetry) {
            scheduleReconnect(delayMs);
        }
    }

    /** Called when the station, its name or the radio's own state changes, whoever is looking. */
    void setOnTuned(Runnable onTuned) {
        this.onTuned = onTuned;
    }

    /** Only while the radio page is open are its details (RDS text, stereo, presets) sent on. */
    void setStreaming(boolean on) {
        streaming = on;
        synchronized (lock) { lastEmitted = null; }
        if (!on) return;
        // All Binder/Settings/AudioManager checks run on the RadioIpc thread so tab switch stays 60 fps.
        // Never auto-activate playback on page open: radio only plays when the user presses Play.
        submitIpc(() -> {
            ensureConnected(true);
            IBinder svc = service;
            if (svc == null) {
                emitState();
                return;
            }
            boolean needsRead;
            synchronized (lock) {
                needsRead = freq <= 0 || presets.isEmpty();
            }
            if (needsRead) {
                readInitialState(svc);
            }
            emitState();
            tuned();
        });
    }

    int currentBand() { synchronized (lock) { return band; } }
    int currentFreq() { synchronized (lock) { return freq; } }
    /** The live RDS name, or the one remembered for this frequency while the tuner has not decoded one yet. */
    String currentPs() { synchronized (lock) { return displayPs(); } }
    String currentRt() { synchronized (lock) { return rt; } }
    boolean isConnected() { synchronized (lock) { return connTracker.isConnected() && service != null; } }

    /** Caller holds the lock. Prefers clean stored brand/longer names over partial/dynamic PS reads. */
    private String displayPs() {
        boolean am = RadioStationStore.isAm(band, freq);
        RadioStationStore s = store;
        String stored = s != null ? s.nameFor(am, freq) : "";
        String liveValid = RadioStationStore.cleanRdsName(ps, freq);
        if (liveValid.isEmpty()) return stored;
        if (!stored.isEmpty() && !liveValid.equals(stored)) {
            boolean storedBrand = RadioLogoCatalog.isKnownCleanBrand(stored);
            boolean liveBrand = RadioLogoCatalog.isKnownCleanBrand(liveValid);
            if (storedBrand && !liveBrand) return stored;
            if (liveBrand && !storedBrand) return liveValid;
            if (psLearner.isDynamicPsLocked()) return stored;
            String storedKey = RadioStationStore.channelKey(stored);
            String liveKey = RadioStationStore.channelKey(liveValid);
            if (!liveKey.isEmpty() && storedKey.contains(liveKey) && liveValid.length() < stored.length()) {
                return stored;
            }
        }
        return liveValid;
    }

    private void setPresets(List<Preset> list) {
        synchronized (lock) {
            if (list.isEmpty() && !presets.isEmpty()) return;
            presets.clear();
            presets.addAll(list);
        }
        getOrLoadStore().mergePresets(list); // outside the lock: the store has its own and listeners run on this thread
    }

    private void tuned() {
        Runnable r = onTuned;
        if (r != null) r.run();
    }

    State state() {
        synchronized (lock) {
            boolean hasLivePs = !RadioStationStore.cleanRdsName(ps, freq).isEmpty();
            boolean connUp = connTracker.isConnected() && service != null;
            return new State(freq, band, bandName(band), displayPs(), rt, scanning, loc, stereo, rds,
                    Collections.unmodifiableList(new ArrayList<>(presets)), hasLivePs, rawRt, connUp);
        }
    }

    private boolean isMcuSourceRadio() {
        try {
            return android.provider.Settings.System.getInt(context.getContentResolver(), "mcu_current_source", 0)
                    == SOURCE_ID_RADIO;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean isExternalAudioPlaying() {
        try {
            android.media.AudioManager am = context.getSystemService(android.media.AudioManager.class);
            return am != null && am.isMusicActive();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** True when the head unit's MCU source is Radio and the user has not paused it. */
    public boolean isSourceActive() {
        return isMcuSourceRadio() && !paused;
    }

    /**
     * Converts caller preset index ({@code -1} = not a preset, {@code 0..5} = 0-based preset) into the
     * 1-based convention expected by {@code AWFMFeature.tuneStationAsync} ({@code 0} = not a preset,
     * {@code 1..6} = preset). Passing {@code -1} directly corrupts {@code mCurBandindex} and crashes
     * {@code GetisPrefabFrequency} with {@code ArrayIndexOutOfBoundsException}. When switching bands
     * without a preset, returns {@code 1} so {@code AWFMFeature} updates {@code mCurBand} safely.
     */
    static int normalizePresetIndex(int presetIndex, int targetBand, int currentBand) {
        if (presetIndex >= 0) {
            return Math.min(6, presetIndex + 1);
        }
        return targetBand != currentBand ? 1 : 0;
    }

    /**
     * Opening the Radio page never auto-activates radio audio; playback starts only when the user
     * explicitly presses Play.
     */
    static boolean shouldAutoActivateOnPageOpen(boolean mcuSourceIsRadio, boolean externalAudioPlaying,
                                                int currentFreq, boolean paused) {
        return false;
    }

    /**
     * Guards against stale {@code AUDIOFOCUS_LOSS} callbacks racing right after {@link #activateAudio()}.
     */
    static boolean shouldPauseOnFocusLoss(int focusChange, boolean hasFocus, boolean paused,
                                          long activatedAtMs, long nowMs) {
        if (focusChange != android.media.AudioManager.AUDIOFOCUS_LOSS) return false;
        if (!hasFocus || paused) return false;
        return (nowMs - activatedAtMs) >= FOCUS_LOSS_GRACE_MS;
    }

    /**
     * Decides whether a post-activate verification check should re-send source switch / InitFM broadcasts.
     */
    static boolean needsActivationRetry(boolean paused, long activeGen, long expectedGen,
                                        boolean mcuSourceIsRadio, int currentFreq, boolean checkFreq) {
        if (paused || activeGen != expectedGen) return false;
        if (!mcuSourceIsRadio) return true;
        return checkFreq && currentFreq <= 0;
    }

    /** Safely reads numeric intent extras regardless of whether vendor firmware sent a {@code byte} or {@code int}. */
    static int readNumericExtra(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    /** Ensures radio is the active audio source; returns {@code true} if audio was just switched/resumed. */
    private boolean ensureActiveAudio() {
        if (paused || !isMcuSourceRadio()) {
            activateAudio();
            return true;
        }
        ensureConnected(true);
        return false;
    }

    public void tune(int freq, int band, int presetIndex) {
        tuneInternal(freq, band, presetIndex, true);
    }

    private void tuneInternal(int freq, int band, int presetIndex, boolean clearSkipChain) {
        boolean activatedNow = ensureActiveAudio();
        long gen;
        synchronized (lock) {
            if (clearSkipChain) {
                pendingSkipUntilMs = 0L;
            }
            gen = connTracker.nextTuneGeneration();
            cancelFuture(tuneVerifyFuture);
            tuneVerifyFuture = null;
            cancelFuture(delayedCmdFuture);
            delayedCmdFuture = null;
        }
        ConnectionTracker.PendingAction action = ConnectionTracker.PendingAction.tune(freq, band, presetIndex, nowMs());
        dispatchOrQueue(action);
        if (activatedNow) {
            // AWFMFeature.InitFM() powers up asynchronously and restores GoToLastBand(), which can overwrite
            // a tune sent immediately after switching from Android Auto/Android. Re-verify once InitFM settles.
            synchronized (lock) {
                tuneVerifyFuture = scheduleIpc(() -> {
                    boolean replay;
                    synchronized (lock) {
                        tuneVerifyFuture = null;
                        replay = connTracker.shouldReplayPostActivateTune(gen, freq, band,
                                RadioController.this.freq, RadioController.this.band, paused);
                    }
                    if (replay) {
                        dispatchOrQueue(ConnectionTracker.PendingAction.tune(freq, band, presetIndex, nowMs()));
                    }
                }, POST_ACTIVATE_TUNE_VERIFY_MS);
            }
        }
    }

    /** Jumps to the next distinct channel at its best quality, or falls back to hardware auto-seek. */
    public void skipChannel(boolean up) {
        skipChannel(up, false);
    }

    /** Jumps to the next distinct channel at its best quality, optionally restricted to favorites. */
    public void skipChannel(boolean up, boolean favoritesOnly) {
        int curBand;
        int baseFreq;
        int curFreq;
        String curPs;
        boolean am;
        boolean usePending = false;
        int pendFreq = 0;
        synchronized (lock) {
            curBand = band;
            baseFreq = freq;
            curFreq = freq;
            curPs = displayPs();
            am = RadioStationStore.isAm(curBand, curFreq);
            long now = nowMs();
            if (now < pendingSkipUntilMs && pendingSkipFreq > 0 && pendingSkipAm == am) {
                usePending = true;
                pendFreq = pendingSkipFreq;
            }
        }
        RadioStationStore stationStore = getOrLoadStore();
        if (usePending) {
            curFreq = pendFreq;
            curPs = stationStore.nameFor(am, curFreq);
        }
        RadioStationStore.Station target = stationStore.nextDistinctStation(am, curFreq, curPs, up, favoritesOnly);
        if (target != null) {
            int targetBand = (baseFreq > 0 && RadioStationStore.isAm(curBand, baseFreq) == target.am())
                    ? curBand : target.band;
            synchronized (lock) {
                pendingSkipFreq = target.freq;
                pendingSkipAm = target.am();
                pendingSkipUntilMs = nowMs() + SKIP_CHAIN_WINDOW_MS;
            }
            tuneInternal(target.freq, targetBand, -1, false);
        } else {
            synchronized (lock) {
                pendingSkipUntilMs = 0L;
            }
            search(up);
        }
    }

    /** Fine frequency step (+/-0.05 MHz FM) via {@link #TX_SEEK}. */
    public void seek(boolean up) {
        dispatchNavigationAfterActivate(ConnectionTracker.PendingAction.flagAction(
                ConnectionTracker.ActionKind.SEEK, up, nowMs()));
    }

    /** Hardware station auto-seek via {@link #TX_SEARCH}. */
    public void search(boolean up) {
        dispatchNavigationAfterActivate(ConnectionTracker.PendingAction.flagAction(
                ConnectionTracker.ActionKind.SEARCH, up, nowMs()));
    }

    public void changeBand() {
        dispatchNavigationAfterActivate(ConnectionTracker.PendingAction.simple(
                ConnectionTracker.ActionKind.CHANGE_BAND, nowMs()));
    }

    public void ams() {
        dispatchNavigationAfterActivate(ConnectionTracker.PendingAction.simple(
                ConnectionTracker.ActionKind.AMS, nowMs()));
    }

    public void setLoc(boolean on) {
        dispatchOrQueue(ConnectionTracker.PendingAction.flagAction(
                ConnectionTracker.ActionKind.SET_LOC, on, nowMs()));
    }

    public void setStereo(boolean on) {
        dispatchOrQueue(ConnectionTracker.PendingAction.flagAction(
                ConnectionTracker.ActionKind.SET_STEREO, on, nowMs()));
    }

    public void setRds(boolean on) {
        dispatchOrQueue(ConnectionTracker.PendingAction.flagAction(
                ConnectionTracker.ActionKind.SET_RDS, on, nowMs()));
    }

    public void savePreset(int index) {
        dispatchOrQueue(ConnectionTracker.PendingAction.savePreset(index, nowMs()));
    }

    /**
     * Next/previous preset. The tuner's own preset step only works once it knows which preset it is on, and after it
     * came up on the last station by itself it does not, so the neighbour is worked out here from the preset list
     * and tuned to directly (which also tells the tuner the index again). Without presets: the built-in step.
     */
    public void prefeb(boolean next) {
        dispatchNavigationAfterActivate(ConnectionTracker.PendingAction.flagAction(
                ConnectionTracker.ActionKind.PREFEB, next, nowMs()));
    }

    private void dispatchNavigationAfterActivate(ConnectionTracker.PendingAction action) {
        boolean activatedNow = ensureActiveAudio();
        long gen;
        synchronized (lock) {
            pendingSkipUntilMs = 0L;
            gen = connTracker.nextTuneGeneration();
            cancelFuture(tuneVerifyFuture);
            tuneVerifyFuture = null;
            cancelFuture(delayedCmdFuture);
            delayedCmdFuture = null;
        }
        if (activatedNow) {
            synchronized (lock) {
                delayedCmdFuture = scheduleIpc(() -> {
                    synchronized (lock) {
                        delayedCmdFuture = null;
                        if (paused || connTracker.tuneGeneration() != gen) return;
                    }
                    executeOrQueueOnIpc(action);
                }, POST_ACTIVATE_CMD_DELAY_MS);
            }
        } else {
            dispatchOrQueue(action);
        }
    }

    private void dispatchOrQueue(ConnectionTracker.PendingAction action) {
        submitIpc(() -> executeOrQueueOnIpc(action));
    }

    private void executeOrQueueOnIpc(ConnectionTracker.PendingAction action) {
        IBinder svc = service;
        if (svc == null) {
            synchronized (lock) {
                connTracker.enqueue(action);
            }
            ensureConnected(true);
            return;
        }
        if (!executeActionOnIpc(svc, action)) {
            synchronized (lock) {
                connTracker.enqueue(action);
            }
        }
    }

    private boolean executeActionOnIpc(IBinder svc, ConnectionTracker.PendingAction action) {
        switch (action.kind) {
            case TUNE: {
                int curBand;
                synchronized (lock) { curBand = band; }
                int normalizedPreset = normalizePresetIndex(action.arg3, action.arg2, curBand);
                return transact(svc, TX_SET_FREQ, in -> {
                    in.writeInt(action.arg1);
                    in.writeByte((byte) action.arg2);
                    in.writeInt(normalizedPreset);
                }, null);
            }
            case SEEK:
                return transact(svc, TX_SEEK, in -> in.writeInt(action.flag ? 1 : 0), null);
            case SEARCH:
                return transact(svc, TX_SEARCH, in -> in.writeInt(action.flag ? 1 : 0), null);
            case CHANGE_BAND:
                return transact(svc, TX_CHANGE_BAND, null, null);
            case AMS:
                return transact(svc, TX_AMS, null, null);
            case SET_LOC:
                return transact(svc, TX_SET_NEAR, in -> in.writeInt(action.flag ? 1 : 0), null);
            case SET_STEREO:
                return transact(svc, TX_SET_STEREO, in -> in.writeInt(action.flag ? 1 : 0), null);
            case SET_RDS:
                return transact(svc, TX_SET_RDS, in -> {
                    in.writeByte(RDS_TYPE_RDS);
                    in.writeInt(action.flag ? 1 : 0);
                }, null);
            case SAVE_PRESET:
                return transact(svc, TX_SAVE_PREFAB, in -> in.writeByte((byte) action.arg1), null);
            case PREFEB:
                return executePrefebOnIpc(svc, action.flag);
            default:
                return true;
        }
    }

    private boolean executePrefebOnIpc(IBinder svc, boolean next) {
        boolean none;
        synchronized (lock) { none = presets.isEmpty(); }
        if (none) {
            if (!transact(svc, TX_GET_PREFAB, null, out -> setPresets(readPresetArray(out)))) {
                return false;
            }
        }
        Preset target = null;
        int targetIndex = -1;
        synchronized (lock) {
            int n = presets.size();
            if (n > 0) {
                int at = -1;
                for (int i = 0; i < n; i++) {
                    Preset p = presets.get(i);
                    if (p.freq == freq && p.band == band) { at = i; break; }
                }
                if (at >= 0) targetIndex = next ? (at + 1) % n : (at - 1 + n) % n;
                else { // not on a preset: the nearest one above (below) the station
                    int best = -1;
                    for (int i = 0; i < n; i++) {
                        Preset p = presets.get(i);
                        if (p.band != band) continue;
                        boolean ok = next ? p.freq > freq : p.freq < freq;
                        if (ok && (best < 0 || (next ? p.freq < presets.get(best).freq : p.freq > presets.get(best).freq))) best = i;
                    }
                    targetIndex = best >= 0 ? best : (next ? 0 : n - 1);
                }
                target = presets.get(targetIndex);
            }
        }
        if (target != null) {
            final int tFreq = target.freq;
            final int tBand = target.band;
            int curBand;
            synchronized (lock) { curBand = band; }
            final int tIdx = normalizePresetIndex(targetIndex, tBand, curBand);
            return transact(svc, TX_SET_FREQ, in -> {
                in.writeInt(tFreq);
                in.writeByte((byte) tBand);
                in.writeInt(tIdx);
            }, null);
        }
        return transact(svc, TX_PREFAB, in -> in.writeInt(next ? 1 : 0), null);
    }

    public void setOnActivate(Runnable onActivate) {
        this.onActivate = onActivate;
    }

    public boolean isPaused() {
        return paused;
    }

    public void clearPaused() {
        paused = false;
    }

    public void pauseAudio() {
        paused = true;
        synchronized (lock) {
            pendingSkipUntilMs = 0L;
            activationGeneration++;
            connTracker.nextTuneGeneration();
            cancelFuture(activateVerifyEarlyFuture); activateVerifyEarlyFuture = null;
            cancelFuture(activateVerifyLateFuture); activateVerifyLateFuture = null;
            cancelFuture(tuneVerifyFuture); tuneVerifyFuture = null;
            cancelFuture(delayedCmdFuture); delayedCmdFuture = null;
            cancelFuture(earlyRefreshFuture); earlyRefreshFuture = null;
            cancelFuture(lateRefreshFuture); lateRefreshFuture = null;
        }
        abandonRadioFocus();
        // Never send ACTION_APP_IN_OUT(appid=8) on pause: AWRadioManager ignores extra_app_operation and calls InitFM().
        context.sendBroadcast(new Intent(ACTION_REQUEST_CHANGE_SOURCE)
                .putExtra(EXTRA_SOURCE_ID, (byte) 0)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND));
        tuned();
    }

    private void abandonRadioFocus() {
        android.media.AudioFocusRequest req;
        synchronized (lock) {
            if (!hasRadioFocus || radioFocusReq == null) return;
            hasRadioFocus = false;
            req = radioFocusReq;
        }
        android.media.AudioManager am = context.getSystemService(android.media.AudioManager.class);
        if (am != null) am.abandonAudioFocusRequest(req);
    }

    public void activateAudio() {
        final long actGen;
        synchronized (lock) {
            if (everActivated && !paused && (nowMs() - lastActivateMs) < 100L) {
                return;
            }
            everActivated = true;
            paused = false;
            actGen = ++activationGeneration;
            lastActivateMs = nowMs();
            cancelFuture(activateVerifyEarlyFuture); activateVerifyEarlyFuture = null;
            cancelFuture(activateVerifyLateFuture); activateVerifyLateFuture = null;
        }
        if (onActivate != null) onActivate.run();
        context.getSharedPreferences("home", Context.MODE_PRIVATE).edit()
                .putString("last_source", "radio").apply();

        submitIpc(() -> {
            ensureConnected(true);
            synchronized (lock) {
                if (paused || activationGeneration != actGen) return;
            }
            android.media.AudioManager am = context.getSystemService(android.media.AudioManager.class);
            if (am != null) {
                android.media.AudioFocusRequest req;
                synchronized (lock) {
                    if (radioFocusReq == null) {
                        Handler focusHandler = settleHandler != null ? settleHandler : new Handler(Looper.getMainLooper());
                        radioFocusReq = new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                                .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                        .build())
                                .setOnAudioFocusChangeListener(radioFocusListener, focusHandler)
                                .build();
                    }
                    req = radioFocusReq;
                }
                int res = am.requestAudioFocus(req);
                synchronized (lock) {
                    if (!paused && activationGeneration == actGen) {
                        hasRadioFocus = res == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
                        lastActivateMs = nowMs();
                    }
                }
            }
            synchronized (lock) {
                if (paused || activationGeneration != actGen) return;
            }
            sendRadioActivationBroadcasts(false);
        });
        scheduleActivationVerify(actGen);
        schedulePostActivateRefresh();
        tuned();
    }

    /**
     * Uses {@code ACTION_APP_IN_OUT(appid=8, op=1)} (matching stock Radio) rather than faking
     * {@code ACTION_CHANGE_SOURCE}: {@code SourceMgr}'s {@code InitiativeChangeSourceRule} pushes Radio
     * unconditionally without launching the stock Radio UI and lets {@code MCUDeviceManager} broadcast the
     * real {@code ACTION_CHANGE_SOURCE(4)}, while {@code AWRadioManager} also receives {@code ACTION_APP_IN_OUT}
     * directly to call {@code AWFMFeature.InitFM()}.
     */
    private void sendRadioActivationBroadcasts(boolean includeDirectFallback) {
        Intent mediaPlay = new Intent(ACTION_MEDIA_PLAY)
                .putExtra(EXTRA_APP_ID, APPID_RADIO)
                .putExtra(EXTRA_APPID_LEGACY, APPID_RADIO)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        context.sendBroadcast(mediaPlay);

        Intent appIn = new Intent(ACTION_APP_IN_OUT)
                .putExtra(EXTRA_APP_ID, APPID_RADIO)
                .putExtra(EXTRA_OPERATION, APP_OP_IN)
                .putExtra(EXTRA_APP_EVENT, 0)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        context.sendBroadcast(appIn);

        if (includeDirectFallback) {
            Intent reqSource = new Intent(ACTION_REQUEST_CHANGE_SOURCE)
                    .putExtra(EXTRA_SOURCE_ID, SOURCE_ID_RADIO)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            context.sendBroadcast(reqSource);
        }
    }

    /**
     * Verifies that {@code SourceMgr} switched {@code mcu_current_source} to Radio and {@code AWFMFeature}
     * powered up. Stage 2 runs past {@code AWFMFeature.InitFM()}'s 800ms debounce and {@code ExitFm()}'s
     * 300ms delayed {@code powerDown()}, recovering cleanly from rapid AA/media -> Radio transitions.
     */
    private void scheduleActivationVerify(long actGen) {
        synchronized (lock) {
            if (!connTracker.isStarted()) return;
            activateVerifyEarlyFuture = scheduleIpc(() -> verifyActivationOnIpc(actGen, false), ACTIVATE_VERIFY_EARLY_MS);
            activateVerifyLateFuture = scheduleIpc(() -> verifyActivationOnIpc(actGen, true), ACTIVATE_VERIFY_LATE_MS);
        }
    }

    private void verifyActivationOnIpc(long expectedGen, boolean isLate) {
        boolean mcuRadio = isMcuSourceRadio();
        int curFreq;
        boolean shouldRetry;
        synchronized (lock) {
            if (isLate) activateVerifyLateFuture = null;
            else activateVerifyEarlyFuture = null;
            curFreq = freq;
            shouldRetry = needsActivationRetry(paused, activationGeneration, expectedGen, mcuRadio, curFreq, isLate);
        }
        if (!shouldRetry) return;
        ensureConnected(true);
        if (!isLate) {
            Log.w(TAG, "Radio activation early check: mcu_current_source!=4, sending direct fallback");
            Intent reqSource = new Intent(ACTION_REQUEST_CHANGE_SOURCE)
                    .putExtra(EXTRA_SOURCE_ID, SOURCE_ID_RADIO)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            context.sendBroadcast(reqSource);
        } else {
            Log.w(TAG, "Radio activation late retry: mcuRadio=" + mcuRadio + " freq=" + curFreq);
            sendRadioActivationBroadcasts(!mcuRadio);
            schedulePostActivateRefresh();
        }
    }

    /**
     * Re-reads tuner state shortly after source activation / wake because {@code AWFMFeature.InitFM()}
     * powers up the FM chip and loads saved frequency/presets asynchronously (~300-1500ms).
     */
    private void schedulePostActivateRefresh() {
        synchronized (lock) {
            if (!connTracker.isStarted()) return;
            cancelFuture(earlyRefreshFuture);
            cancelFuture(lateRefreshFuture);
            earlyRefreshFuture = scheduleIpc(() -> refreshStateOnIpc(true), POST_ACTIVATE_REFRESH_EARLY_MS);
            lateRefreshFuture = scheduleIpc(() -> refreshStateOnIpc(false), POST_ACTIVATE_REFRESH_LATE_MS);
        }
    }

    private void refreshStateOnIpc(boolean isEarly) {
        IBinder svc = service;
        if (svc == null) {
            ensureConnected(true);
            return;
        }
        if (!isEarly) {
            boolean alreadyLoaded;
            synchronized (lock) {
                alreadyLoaded = freq > 0 && !presets.isEmpty();
            }
            if (alreadyLoaded) return;
        }
        if (readInitialState(svc)) {
            emitState();
            tuned();
        }
    }

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (binder == null) {
                onBinderLost(null, "null_binder");
                return;
            }
            final IBinder.DeathRecipient dr = () -> onBinderLost(binder, "binder_died");
            try {
                binder.linkToDeath(dr, 0);
            } catch (RemoteException e) {
                onBinderLost(binder, "linkToDeath_failed");
                return;
            }
            boolean accepted;
            IBinder prevBinder;
            IBinder.DeathRecipient prevDr;
            synchronized (lock) {
                cancelFuture(retryFuture); retryFuture = null;
                cancelFuture(watchdogFuture); watchdogFuture = null;
                prevBinder = service;
                prevDr = activeDeathRecipient;
                accepted = connTracker.onConnected();
                if (accepted) {
                    service = binder;
                    activeDeathRecipient = dr;
                }
            }
            if (prevBinder != null && prevDr != null && prevBinder != binder) {
                try { prevBinder.unlinkToDeath(prevDr, 0); } catch (RuntimeException ignored) {}
            }
            if (!accepted) {
                try { binder.unlinkToDeath(dr, 0); } catch (RuntimeException ignored) {}
                return;
            }
            submitIpc(() -> onServiceConnectedIpc(binder));
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            IBinder lost = service;
            IBinder.DeathRecipient dr;
            boolean shouldRetry;
            synchronized (lock) {
                dr = activeDeathRecipient;
                activeDeathRecipient = null;
                service = null;
                shouldRetry = connTracker.onDisconnected();
            }
            if (lost != null && dr != null) {
                try { lost.unlinkToDeath(dr, 0); } catch (RuntimeException ignored) {}
            }
            Log.w(TAG, "RadioService disconnected; scheduling recovery rebind");
            emitState();
            if (shouldRetry) {
                scheduleReconnect(DISCONNECT_REBIND_DELAY_MS);
            }
        }

        @Override
        public void onBindingDied(ComponentName name) {
            onBinderLost(service, "binding_died");
        }

        @Override
        public void onNullBinding(ComponentName name) {
            onBinderLost(service, "null_binding");
        }
    };

    private void onServiceConnectedIpc(IBinder binder) {
        if (service != binder) return;
        transact(binder, TX_REG_CB, in -> in.writeStrongBinder(callback), null);
        if (service != binder) return;
        readInitialState(binder);
        if (service != binder) return;
        List<ConnectionTracker.PendingAction> toReplay;
        synchronized (lock) {
            toReplay = connTracker.drainValidPending(nowMs());
        }
        for (int i = 0; i < toReplay.size(); i++) {
            if (service != binder) return;
            if (!executeActionOnIpc(binder, toReplay.get(i)) && service != binder) {
                synchronized (lock) {
                    for (int j = i; j < toReplay.size(); j++) connTracker.enqueue(toReplay.get(j));
                }
                return;
            }
        }
        emitState();
        tuned();
        boolean needsPostInitRefresh;
        synchronized (lock) {
            needsPostInitRefresh = (freq <= 0 || presets.isEmpty()) && (streaming || isMcuSourceRadio());
        }
        if (needsPostInitRefresh) {
            schedulePostActivateRefresh();
        }
    }

    private final Binder callback = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(RADIO_CALLBACK_DESC);
                return true;
            }
            switch (code) {
                case CB_NOTIFY_STATE: {
                    data.enforceInterface(RADIO_CALLBACK_DESC);
                    byte state = data.readByte();
                    reply.writeNoException();
                    synchronized (lock) {
                        scanning = (state == STATE_SEARCH || state == STATE_SCAN);
                    }
                    emitState();
                    tuned();
                    return true;
                }
                case CB_NOTIFY_FREQ: {
                    data.enforceInterface(RADIO_CALLBACK_DESC);
                    int newBand = data.readByte();
                    int newFreq = data.readInt();
                    String rawPs = data.readString();
                    data.readInt(); // prefab index
                    reply.writeNoException();
                    if (updateFrequencyAndPs(newBand, newFreq, rawPs)) {
                        emitState();
                        tuned();
                    }
                    return true;
                }
                case CB_NOTIFY_NEAR: {
                    data.enforceInterface(RADIO_CALLBACK_DESC);
                    boolean on = data.readInt() != 0;
                    reply.writeNoException();
                    synchronized (lock) {
                        loc = on;
                    }
                    emitState();
                    return true;
                }
                case CB_NOTIFY_STEREO_ON: {
                    data.enforceInterface(RADIO_CALLBACK_DESC);
                    boolean on = data.readInt() != 0;
                    reply.writeNoException();
                    synchronized (lock) {
                        stereo = on;
                    }
                    emitState();
                    return true;
                }
                case CB_NOTIFY_RDS: {
                    data.enforceInterface(RADIO_CALLBACK_DESC);
                    reply.writeNoException();
                    submitIpc(() -> {
                        IBinder svc = service;
                        if (svc != null && readRdsState(svc)) emitState();
                    });
                    return true;
                }
                case CB_NOTIFY_PREFAB: {
                    data.enforceInterface(RADIO_CALLBACK_DESC);
                    List<Preset> list = readPresetArray(data);
                    reply.writeNoException();
                    setPresets(list);
                    emitState();
                    return true;
                }
                case CB_NOTIFY_RT: {
                    data.enforceInterface(RADIO_CALLBACK_DESC);
                    String msg = cleanText(data.readString());
                    reply.writeNoException();
                    if (!validRt(msg)) return true;
                    boolean emitRaw = false;
                    boolean confirmed = false;
                    synchronized (lock) {
                        if (!msg.equals(rawRt)) {
                            rawRt = msg;
                            emitRaw = true;
                        }
                        if (!msg.equals(rt)) {
                            // RDS RadioText is long and prone to FM bit errors; require 2 identical reads
                            if (!msg.equals(pendingRt)) {
                                pendingRt = msg;
                            } else {
                                rt = msg;
                                pendingRt = "";
                                confirmed = true;
                            }
                        }
                    }
                    if (emitRaw || confirmed) emitState();
                    if (confirmed) {
                        tuned();
                        recordSongHistoryAsync(msg);
                    }
                    return true;
                }
                case CB_NOTIFY_SCAN_STATE: {
                    data.enforceInterface(RADIO_CALLBACK_DESC);
                    int scanState = data.readInt();
                    reply.writeNoException();
                    synchronized (lock) {
                        scanning = scanState != 0;
                    }
                    emitState();
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    };

    private boolean readInitialState(IBinder svc) {
        transact(svc, TX_GET_FREQ, null, out -> {
            if (out.readInt() != 0) {
                int b = out.readByte();
                String rawPs = out.readString();
                int f = out.readInt();
                if (f > 0) {
                    long now = nowMs();
                    String initialLearn;
                    long pendingDelay;
                    synchronized (lock) {
                        psLearner.init(b, f, rawPs, now);
                        band = psLearner.band();
                        freq = psLearner.freq();
                        ps = psLearner.ps();
                        pendingPs = psLearner.pendingPs();
                        initialLearn = ps;
                        pendingDelay = psLearner.pendingDelayMs(now);
                    }
                    if (pendingDelay > 0L) scheduleSettle(pendingDelay);
                    else cancelSettle();
                    if (!initialLearn.isEmpty()) {
                        boolean am = RadioStationStore.isAm(b, f);
                        RadioStationStore s = getOrLoadStore();
                        String existing = s.nameFor(am, f);
                        if (existing.isEmpty() || !RadioLogoCatalog.isKnownCleanBrand(existing)
                                || RadioStationStore.channelKey(initialLearn).contains(RadioStationStore.channelKey(existing))) {
                            s.learn(am, f, b, initialLearn);
                        }
                    }
                }
            }
        });
        if (service != svc) return false;
        transact(svc, TX_GET_PREFAB, null, out -> setPresets(readPresetArray(out)));
        if (service != svc) return false;
        transact(svc, TX_IS_NEAR_ON, null, out -> {
            boolean on = out.readInt() != 0;
            synchronized (lock) {
                loc = on;
            }
        });
        if (service != svc) return false;
        transact(svc, TX_IS_STEREO_ON, null, out -> {
            boolean on = out.readInt() != 0;
            synchronized (lock) {
                stereo = on;
            }
        });
        if (service != svc) return false;
        readRdsState(svc);
        if (service != svc) return false;
        transact(svc, TX_GET_RADIO_STATE, null, out -> {
            byte radioState = out.readByte();
            synchronized (lock) {
                scanning = (radioState == STATE_SEARCH || radioState == STATE_SCAN);
            }
        });
        if (service != svc) return false;
        transact(svc, TX_GET_SCAN_STATE, null, out -> {
            int scanState = out.readInt();
            synchronized (lock) {
                if (scanState != 0) scanning = true;
            }
        });
        if (service != svc) return false;
        transact(svc, TX_GET_RT, null, out -> {
            String msg = cleanText(out.readString());
            synchronized (lock) {
                rt = msg;
                rawRt = msg;
            }
            if (!msg.isEmpty()) recordSongHistoryOnIpc(msg);
        });
        return service == svc;
    }

    private void recordSongHistoryAsync(String rtText) {
        if (rtText == null || rtText.isEmpty()) return;
        submitIpc(() -> recordSongHistoryOnIpc(rtText));
    }

    private void recordSongHistoryOnIpc(String rtText) {
        if (rtText == null || rtText.isEmpty()) return;
        int curFreq;
        int curBand;
        boolean curScanning;
        boolean curPaused;
        String stationName;
        synchronized (lock) {
            curFreq = freq;
            curBand = band;
            curScanning = scanning;
            curPaused = paused;
            stationName = displayPs();
        }
        if (curPaused || curFreq <= 0 || curScanning || !isMcuSourceRadio()) return;
        boolean am = RadioStationStore.isAm(curBand, curFreq);
        SongSpotter.Song song = SongSpotter.parse(rtText, stationName, curFreq, am, System.currentTimeMillis());
        if (song != null) {
            SavedSongsStore.shared(context).recordHeard(song);
        }
    }

    private boolean readRdsState(IBinder svc) {
        return transact(svc, TX_GET_RDS, in -> in.writeInt(RDS_FLAG_RDS), out -> {
            boolean on = out.readInt() != 0;
            synchronized (lock) {
                rds = on;
            }
        });
    }

    private boolean updateFrequencyAndPs(int newBand, int newFreq, String rawPs) {
        long now = nowMs();
        PsLearner.Result res;
        long pendingDelay;
        synchronized (lock) {
            if (newFreq == pendingSkipFreq) {
                pendingSkipUntilMs = 0L;
            }
            res = psLearner.onFreqAndPs(newBand, newFreq, rawPs, now);
            band = psLearner.band();
            freq = psLearner.freq();
            ps = psLearner.ps();
            pendingPs = psLearner.pendingPs();
            if (res.tuned) {
                rt = "";
                pendingRt = "";
                rawRt = "";
            }
            pendingDelay = psLearner.pendingDelayMs(now);
        }
        if (pendingDelay > 0L) scheduleSettle(pendingDelay);
        else cancelSettle();

        boolean am = RadioStationStore.isAm(newBand, newFreq);
        RadioStationStore s = getOrLoadStore();
        if (!res.learnedName.isEmpty()) s.learn(am, newFreq, newBand, res.learnedName);
        if (res.tuned) s.touch(am, newFreq);
        if (!res.learnedName.isEmpty()) {
            String curRt;
            synchronized (lock) { curRt = rt; }
            if (!curRt.isEmpty()) recordSongHistoryAsync(curRt);
        }
        return res.tuned || res.psChanged;
    }

    private void onSettleTick() {
        long now = nowMs();
        int curBand, curFreq;
        PsLearner.Result res;
        synchronized (lock) {
            res = psLearner.tick(now);
            curBand = psLearner.band();
            curFreq = psLearner.freq();
            ps = psLearner.ps();
            pendingPs = psLearner.pendingPs();
        }
        if (!res.learnedName.isEmpty()) {
            final boolean am = RadioStationStore.isAm(curBand, curFreq);
            final String learned = res.learnedName;
            final String curRt;
            synchronized (lock) { curRt = rt; }
            submitIpc(() -> {
                getOrLoadStore().learn(am, curFreq, curBand, learned);
                if (!curRt.isEmpty()) recordSongHistoryOnIpc(curRt);
            });
        }
        if (res.psChanged || !res.learnedName.isEmpty()) {
            emitState();
            tuned();
        }
    }

    private void scheduleSettle(long delayMs) {
        if (settleHandler == null) return;
        settleHandler.removeCallbacks(settleTick);
        settleHandler.postDelayed(settleTick, delayMs);
    }

    private void cancelSettle() {
        if (settleHandler != null) settleHandler.removeCallbacks(settleTick);
    }

    private static long nowMs() {
        return SystemClock.uptimeMillis();
    }

    private void emitState() {
        if (onState == null || !streaming) return;
        State next = state();
        synchronized (lock) {
            if (next.equals(lastEmitted)) return; // the radio repeats itself a lot
            lastEmitted = next;
        }
        onState.accept(next);
    }

    private static List<Preset> readPresetArray(Parcel p) {
        int count = p.readInt();
        List<Preset> list = new ArrayList<>();
        if (count <= 0 || count > 64) {
            return list;
        }
        for (int i = 0; i < count; i++) {
            if (p.readInt() != 0) {
                int pBand = p.readByte();
                String pPs = cleanText(p.readString());
                int pFreq = p.readInt();
                list.add(new Preset(pFreq, pBand, pPs));
            } else {
                list.add(new Preset(0, 0, ""));
            }
        }
        return list;
    }

    private boolean transact(IBinder svc, int code, ParcelWriter writer, ParcelReader reader) {
        if (svc == null) return false;
        Parcel in = Parcel.obtain();
        Parcel out = Parcel.obtain();
        try {
            in.writeInterfaceToken(RADIO_FEATURE_DESC);
            if (writer != null) {
                writer.write(in);
            }
            if (svc.transact(code, in, out, 0)) {
                out.readException();
                if (reader != null) {
                    reader.read(out);
                }
                return true;
            }
            return false;
        } catch (DeadObjectException e) {
            onBinderLost(svc, "dead_object_tx_" + code);
            return false;
        } catch (RemoteException e) {
            boolean alive = false;
            try { alive = svc.isBinderAlive(); } catch (RuntimeException ignored) {}
            if (!alive) {
                onBinderLost(svc, "remote_dead_tx_" + code);
            } else {
                Log.w(TAG, "RadioService tx " + code + " failed", e);
            }
            return false;
        } catch (RuntimeException e) {
            // Vendor RadioService can throw NullPointerException before InitFM() populates mCurrentFrequency.
            Log.w(TAG, "RadioService tx " + code + " runtime error", e);
            return false;
        } finally {
            in.recycle();
            out.recycle();
        }
    }

    private static void transactRaw(IBinder svc, int code, ParcelWriter writer, ParcelReader reader) {
        if (svc == null) return;
        Parcel in = Parcel.obtain();
        Parcel out = Parcel.obtain();
        try {
            in.writeInterfaceToken(RADIO_FEATURE_DESC);
            if (writer != null) {
                writer.write(in);
            }
            if (svc.transact(code, in, out, 0)) {
                out.readException();
                if (reader != null) {
                    reader.read(out);
                }
            }
        } catch (RemoteException | RuntimeException ignored) {
        } finally {
            in.recycle();
            out.recycle();
        }
    }

    private static boolean validRt(String s) {
        if (s.length() < 4) return false;
        int alnum = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetterOrDigit(s.charAt(i))) alnum++;
        }
        return alnum * 2 >= s.length();
    }

    /** Keeps printable ASCII (0x20-0x7E) and Latin-1 European letters (\u00C0-\u00FF), stripping control/garbage bytes. */
    static String cleanText(String raw) {
        return raw == null ? "" : raw.replaceAll("[^\\x20-\\x7E\\u00C0-\\u00FF]", "").trim();
    }

    private static String bandName(int band) {
        return (band >= 0 && band < BAND_NAMES.length) ? BAND_NAMES[band] : "FM1";
    }
}
