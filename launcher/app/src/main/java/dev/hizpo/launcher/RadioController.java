package dev.hizpo.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Controls the head unit's stock FM/AM radio service via {@code RadioFeature} / {@code RadioCallback}
 * Binder transactions and emits immutable state snapshots on changes.
 */
public class RadioController {
    private static final String RADIO_ACTION = "com.nwd.radio.service.ACTION_RADIO_SERVICE";
    private static final String RADIO_PKG = "com.nwd.radio.service";
    private static final String RADIO_FEATURE_DESC = "com.nwd.radio.service.RadioFeature";
    private static final String RADIO_CALLBACK_DESC = "com.nwd.radio.service.RadioCallback";

    private static final String ACTION_MEDIA_PLAY = "com.nwd.ACTION_MEDIA_PLAY";
    private static final String EXTRA_APP_ID = "extra_app_id";
    private static final String EXTRA_APPID_LEGACY = "extra_appid";
    private static final int APPID_RADIO = 8;
    private static final String ACTION_CHANGE_SOURCE = "com.nwd.action.ACTION_CHANGE_SOURCE";
    private static final String EXTRA_SOURCE_ID = "extra_source_id";
    private static final byte SOURCE_ID_RADIO = 4;

    private static final int TX_SET_FREQ = 1;
    private static final int TX_GET_FREQ = 2;
    private static final int TX_SEEK = 3;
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
        static final State EMPTY = new State(0, 0, "FM1", "", "", false, false, true, true, Collections.emptyList(), false, "");

        final int freq, band;
        final String bandName, ps, rt, rawRt;
        final boolean scanning, loc, stereo, rds, livePs;
        final List<Preset> presets;

        State(int freq, int band, String bandName, String ps, String rt, boolean scanning, boolean loc,
              boolean stereo, boolean rds, List<Preset> presets) {
            this(freq, band, bandName, ps, rt, scanning, loc, stereo, rds, presets, ps != null && !ps.isEmpty(), rt);
        }

        State(int freq, int band, String bandName, String ps, String rt, boolean scanning, boolean loc,
              boolean stereo, boolean rds, List<Preset> presets, boolean livePs) {
            this(freq, band, bandName, ps, rt, scanning, loc, stereo, rds, presets, livePs, rt);
        }

        State(int freq, int band, String bandName, String ps, String rt, boolean scanning, boolean loc,
              boolean stereo, boolean rds, List<Preset> presets, boolean livePs, String rawRt) {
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
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof State)) return false;
            State s = (State) o;
            return freq == s.freq && band == s.band && scanning == s.scanning && loc == s.loc
                    && stereo == s.stereo && rds == s.rds && livePs == s.livePs
                    && bandName.equals(s.bandName) && ps.equals(s.ps)
                    && rt.equals(s.rt) && rawRt.equals(s.rawRt) && presets.equals(s.presets);
        }

        @Override public int hashCode() {
            return Objects.hash(freq, band, ps, rt, rawRt, scanning, loc, stereo, rds, livePs);
        }
    }

    /**
     * Pure-Java RDS PS settle and confirmation tracker.
     * Clears any pre-tune stale PS on band/frequency change and records {@code tuneAtMs}; then
     * accepts and persists a valid PS name once settled ({@link #SETTLE_MS} post-tune) or earlier
     * if two identical valid reads arrive.
     */
    static final class PsLearner {
        static final long SETTLE_MS = 550L;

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
        private String pendingPs = "";
        private int pendingCount;
        private boolean dynamicPsLocked;
        private long tuneAtMs;
        private String lastLearnedPs = "";
        private int lastLearnedBand;
        private int lastLearnedFreq;

        void init(int newBand, int newFreq, String rawPs, long nowMs) {
            band = newBand;
            freq = newFreq;
            String valid = RadioStationStore.cleanRdsName(cleanText(rawPs), newFreq);
            ps = valid;
            pendingPs = "";
            pendingCount = 0;
            dynamicPsLocked = false;
            tuneAtMs = nowMs - SETTLE_MS;
            if (!valid.isEmpty()) {
                lastLearnedPs = valid;
                lastLearnedBand = newBand;
                lastLearnedFreq = newFreq;
            } else {
                lastLearnedPs = "";
                lastLearnedBand = newBand;
                lastLearnedFreq = newFreq;
            }
        }

        Result onFreqAndPs(int newBand, int newFreq, String rawPs, long nowMs) {
            boolean tuned = newBand != band || newFreq != freq;
            if (tuned) {
                band = newBand;
                freq = newFreq;
                ps = "";
                pendingPs = "";
                pendingCount = 0;
                dynamicPsLocked = false;
                tuneAtMs = nowMs;
                lastLearnedPs = "";
                lastLearnedBand = newBand;
                lastLearnedFreq = newFreq;
                return new Result(true, true, "");
            }
            if (dynamicPsLocked) {
                return new Result(false, false, "");
            }
            String clean = cleanText(rawPs);
            if (clean.isEmpty()) {
                pendingPs = "";
                pendingCount = 0;
                return new Result(false, false, "");
            }
            String valid = RadioStationStore.cleanRdsName(clean, newFreq);
            if (valid.isEmpty()) {
                pendingPs = "";
                pendingCount = 0;
                return new Result(false, false, "");
            }
            if (valid.equals(ps)) {
                pendingPs = "";
                pendingCount = 0;
                return new Result(false, false, "");
            }
            if (valid.equals(pendingPs)) pendingCount++;
            else {
                pendingPs = valid;
                pendingCount = 1;
            }
            boolean settled = (nowMs - tuneAtMs) >= SETTLE_MS;
            boolean hadStableName = !ps.isEmpty();
            boolean confirmed = hadStableName
                    ? pendingCount >= 3
                    : (settled || pendingCount >= 2);
            if (confirmed) {
                if (hadStableName) {
                    // Station changed its PS after already locking a name (Dynamic PS): lock the original name.
                    dynamicPsLocked = true;
                    pendingPs = "";
                    pendingCount = 0;
                    return new Result(false, false, "");
                }
                ps = valid;
                pendingPs = "";
                pendingCount = 0;
                String toLearn = shouldLearn(newBand, newFreq, valid) ? valid : "";
                return new Result(false, true, toLearn);
            }
            return new Result(false, false, "");
        }

        Result tick(long nowMs) {
            if (dynamicPsLocked || pendingPs.isEmpty() || (nowMs - tuneAtMs) < SETTLE_MS) {
                return new Result(false, false, "");
            }
            String valid = pendingPs;
            pendingPs = "";
            pendingCount = 0;
            if (!ps.isEmpty()) {
                dynamicPsLocked = true;
                return new Result(false, false, "");
            }
            ps = valid;
            String toLearn = shouldLearn(band, freq, valid) ? valid : "";
            return new Result(false, true, toLearn);
        }

        long pendingDelayMs(long nowMs) {
            if (pendingPs.isEmpty()) return 0L;
            return Math.max(1L, (tuneAtMs + SETTLE_MS) - nowMs);
        }

        int band() { return band; }
        int freq() { return freq; }
        String ps() { return ps; }
        String pendingPs() { return pendingPs; }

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

    private interface ParcelWriter {
        void write(Parcel in);
    }

    private interface ParcelReader {
        void read(Parcel out);
    }

    private final Context context;
    private final Consumer<State> onState;
    private final Object lock = new Object();
    private volatile Runnable onTuned; // what is playing changed: for the home screen's media card
    private volatile Runnable onActivate; // pause local media when switching audio back to radio
    private android.media.AudioFocusRequest radioFocusReq;
    private boolean hasRadioFocus;
    private final android.media.AudioManager.OnAudioFocusChangeListener radioFocusListener = focusChange -> {
        if (focusChange == android.media.AudioManager.AUDIOFOCUS_LOSS) {
            hasRadioFocus = false;
            pauseAudio();
        }
    };
    private volatile boolean streaming; // the radio page is open and wants every change
    private volatile boolean paused;
    private State lastEmitted;

    private volatile IBinder service;
    private boolean bound;

    private int freq;
    private int band;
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
    private final RadioStationStore store;

    public RadioController(Context context, Consumer<State> onState) {
        this.context = context.getApplicationContext();
        this.onState = onState;
        this.store = RadioStationStore.shared(this.context);
        Looper looper = Looper.getMainLooper();
        this.settleHandler = looper != null ? new Handler(looper) : null;
    }

    /** Every station ever heard, with the names the tuner announced: more than the six presets of a bank. */
    RadioStationStore stations() {
        return store;
    }

    public void start() {
        if (bound) return;
        Intent intent = new Intent(RADIO_ACTION).setPackage(RADIO_PKG);
        try {
            bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE);
        } catch (SecurityException ignored) {
        }
    }

    public void stop() {
        cancelSettle();
        IBinder svc = service;
        if (svc != null) {
            transact(svc, TX_UNREG_CB, in -> in.writeStrongBinder(callback), null);
            service = null;
        }
        if (bound) {
            bound = false;
            try {
                context.unbindService(conn);
            } catch (IllegalArgumentException ignored) {
            }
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
    }

    int currentBand() { synchronized (lock) { return band; } }
    int currentFreq() { synchronized (lock) { return freq; } }
    /** The live RDS name, or the one remembered for this frequency while the tuner has not decoded one yet. */
    String currentPs() { synchronized (lock) { return displayPs(); } }
    String currentRt() { synchronized (lock) { return rt; } }

    /** Caller holds the lock. A frequency echo such as "98.5" is no name: the remembered one is better. */
    private String displayPs() {
        if (!RadioStationStore.cleanRdsName(ps, freq).isEmpty()) return ps;
        return store.nameFor(RadioStationStore.isAm(band, freq), freq);
    }

    private void setPresets(List<Preset> list) {
        synchronized (lock) {
            presets.clear();
            presets.addAll(list);
        }
        store.mergePresets(list); // outside the lock: the store has its own and listeners run on this thread
    }

    private void tuned() {
        Runnable r = onTuned;
        if (r != null) r.run();
    }

    State state() {
        synchronized (lock) {
            boolean hasLivePs = !RadioStationStore.cleanRdsName(ps, freq).isEmpty();
            return new State(freq, band, bandName(band), displayPs(), rt, scanning, loc, stereo, rds,
                    Collections.unmodifiableList(new ArrayList<>(presets)), hasLivePs, rawRt);
        }
    }

    private void ensureActiveAudio() {
        if (paused || android.provider.Settings.System.getInt(context.getContentResolver(), "mcu_current_source", 0) != 4) {
            activateAudio();
        }
    }

    public void tune(int freq, int band, int presetIndex) {
        ensureActiveAudio();
        transact(service, TX_SET_FREQ, in -> {
            in.writeInt(freq);
            in.writeByte((byte) band);
            in.writeInt(presetIndex);
        }, null);
    }

    public void seek(boolean up) {
        ensureActiveAudio();
        transact(service, TX_SEEK, in -> in.writeInt(up ? 1 : 0), null);
    }

    public void search(boolean up) {
        ensureActiveAudio();
        transact(service, TX_SEARCH, in -> in.writeInt(up ? 1 : 0), null);
    }

    public void changeBand() {
        ensureActiveAudio();
        transact(service, TX_CHANGE_BAND, null, null);
    }

    public void ams() {
        transact(service, TX_AMS, null, null);
    }

    public void setLoc(boolean on) {
        transact(service, TX_SET_NEAR, in -> in.writeInt(on ? 1 : 0), null);
    }

    public void setStereo(boolean on) {
        transact(service, TX_SET_STEREO, in -> in.writeInt(on ? 1 : 0), null);
    }

    public void setRds(boolean on) {
        transact(service, TX_SET_RDS, in -> {
            in.writeByte(RDS_TYPE_RDS);
            in.writeInt(on ? 1 : 0);
        }, null);
    }

    public void savePreset(int index) {
        transact(service, TX_SAVE_PREFAB, in -> in.writeByte((byte) index), null);
    }

    /**
     * Next/previous preset. The tuner's own preset step only works once it knows which preset it is on, and after it
     * came up on the last station by itself it does not, so the neighbour is worked out here from the preset list
     * and tuned to directly (which also tells the tuner the index again). Without presets: the built-in step.
     */
    public void prefeb(boolean next) {
        IBinder svc = service;
        boolean none;
        synchronized (lock) { none = presets.isEmpty(); }
        if (svc != null && none) { // asked outside the lock: the tuner calls back into us
            transact(svc, TX_GET_PREFAB, null, out -> {
                setPresets(readPresetArray(out));
            });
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
            tune(target.freq, target.band, targetIndex);
            return;
        }
        if (svc != null) {
            ensureActiveAudio();
            transact(svc, TX_PREFAB, in -> in.writeInt(next ? 1 : 0), null);
        }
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
        abandonRadioFocus();
        context.sendBroadcast(new Intent("com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE")
                .putExtra(EXTRA_SOURCE_ID, (byte) 0));
        tuned();
    }

    private void abandonRadioFocus() {
        if (!hasRadioFocus || radioFocusReq == null) return;
        hasRadioFocus = false;
        android.media.AudioManager am = context.getSystemService(android.media.AudioManager.class);
        if (am != null) am.abandonAudioFocusRequest(radioFocusReq);
    }

    public void activateAudio() {
        paused = false;
        android.media.AudioManager am = context.getSystemService(android.media.AudioManager.class);
        if (am != null) {
            if (radioFocusReq == null) {
                radioFocusReq = new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(radioFocusListener, new android.os.Handler(android.os.Looper.getMainLooper()))
                        .build();
            }
            int res = am.requestAudioFocus(radioFocusReq);
            hasRadioFocus = res == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        if (onActivate != null) onActivate.run();
        context.getSharedPreferences("home", Context.MODE_PRIVATE).edit()
                .putString("last_source", "radio").apply();
        Intent mediaPlay = new Intent(ACTION_MEDIA_PLAY)
                .putExtra(EXTRA_APP_ID, APPID_RADIO)
                .putExtra(EXTRA_APPID_LEGACY, APPID_RADIO);
        context.sendBroadcast(mediaPlay);

        Intent reqSource = new Intent("com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE")
                .putExtra(EXTRA_SOURCE_ID, SOURCE_ID_RADIO);
        context.sendBroadcast(reqSource);

        Intent changeSource = new Intent(ACTION_CHANGE_SOURCE)
                .putExtra(EXTRA_SOURCE_ID, SOURCE_ID_RADIO);
        context.sendBroadcast(changeSource);
        tuned();
    }

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = binder;
            transact(binder, TX_REG_CB, in -> in.writeStrongBinder(callback), null);
            readInitialState(binder);
            emitState();
            tuned();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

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
                    readRdsState(service);
                    emitState();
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
                    if (confirmed) tuned();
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

    private void readInitialState(IBinder svc) {
        transact(svc, TX_GET_FREQ, null, out -> {
            if (out.readInt() != 0) {
                int b = out.readByte();
                String rawPs = out.readString();
                int f = out.readInt();
                long now = nowMs();
                String initialLearn;
                synchronized (lock) {
                    psLearner.init(b, f, rawPs, now);
                    band = psLearner.band();
                    freq = psLearner.freq();
                    ps = psLearner.ps();
                    pendingPs = "";
                    initialLearn = ps;
                }
                if (!initialLearn.isEmpty()) {
                    store.learn(RadioStationStore.isAm(b, f), f, b, initialLearn);
                }
            }
        });
        transact(svc, TX_GET_PREFAB, null, out -> setPresets(readPresetArray(out)));
        transact(svc, TX_IS_NEAR_ON, null, out -> {
            boolean on = out.readInt() != 0;
            synchronized (lock) {
                loc = on;
            }
        });
        transact(svc, TX_IS_STEREO_ON, null, out -> {
            boolean on = out.readInt() != 0;
            synchronized (lock) {
                stereo = on;
            }
        });
        readRdsState(svc);
        transact(svc, TX_GET_SCAN_STATE, null, out -> {
            int scanState = out.readInt();
            synchronized (lock) {
                scanning = scanState != 0;
            }
        });
        transact(svc, TX_GET_RT, null, out -> {
            String msg = cleanText(out.readString());
            synchronized (lock) {
                rt = msg;
                rawRt = msg;
            }
        });
    }

    private void readRdsState(IBinder svc) {
        transact(svc, TX_GET_RDS, in -> in.writeInt(RDS_FLAG_RDS), out -> {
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
        if (!res.learnedName.isEmpty()) store.learn(am, newFreq, newBand, res.learnedName);
        if (res.tuned) store.touch(am, newFreq);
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
            store.learn(RadioStationStore.isAm(curBand, curFreq), curFreq, curBand, res.learnedName);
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

    private static void transact(IBinder svc, int code, ParcelWriter writer, ParcelReader reader) {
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
        } catch (RemoteException ignored) {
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
