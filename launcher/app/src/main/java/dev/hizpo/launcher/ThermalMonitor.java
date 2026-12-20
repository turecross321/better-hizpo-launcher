package dev.hizpo.launcher;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Background SoC thermal, CPU/GPU utilisation, RAM, and CPU frequency monitor. Samples
 * {@code /sys/class/thermal/thermal_zone*}, {@code /sys/devices/system/cpu/cpu*\/cpufreq/*},
 * {@code /proc/stat}, {@code /sys/kernel/debug/pvr/status}, and {@code /proc/meminfo}
 * (with {@link ActivityManager#getMemoryInfo} fallback) on a low-priority background
 * {@link HandlerThread} (zero main-thread I/O), keeps a fixed-capacity ring buffer of recent
 * samples, and notifies UI listeners on the main thread.
 */
final class ThermalMonitor {
    static final int HISTORY_CAPACITY = 90; // 3 minutes at 2 s interval
    static final long SAMPLE_INTERVAL_MS = 2000L;
    static final long STARTUP_DELAY_MS = 350L;
    private static final long[] WAKE_REAPPLY_DELAYS_MS = {120L, 350L, 750L, 1400L};

    static final float THRESH_WARM_UP = 65f;
    static final float THRESH_WARM_DOWN = 62f;
    static final float THRESH_THROTTLE_UP = 75f;
    static final float THRESH_THROTTLE_DOWN = 72f;
    static final float THRESH_HOT_UP = 88f;
    static final float THRESH_HOT_DOWN = 85f;
    static final float FAN_ON_TEMP_C = 50f;
    static final float FAN_OFF_TEMP_C = 45f;
    static final int FAN_MODE_AUTO = 0;
    static final int FAN_MODE_ON = 1;
    static final int FAN_MODE_OFF = 2;
    static final String[] FAN_MODE_LABELS = {"Auto", "On", "Off"};
    static final int FAN_OUTPUT_FAN = 0;
    static final int FAN_OUTPUT_AMP = 1;
    static final String[] FAN_OUTPUT_LABELS = {"Fan", "AMP (bodge)"};
    static final int FAN_TEMP_MIN = 35;
    static final int FAN_TEMP_MAX = 75;
    static final int FAN_TEMP_DEFAULT = 50;
    static final int FAN_HYSTERESIS_C = 5;

    private static final String PREFS = "home";
    private static final String PREF_FAN_MODE = "fan_mode";
    private static final String PREF_FAN_ON_TEMP_C = "fan_on_temp_c";
    private static final String PREF_FAN_OUTPUT = "fan_output";
    private static final String PREF_FAN_INVERT = "fan_invert";
    private static final String PREF_FAN_ICON = "fan_status_icon";

    private static final File DEFAULT_THERMAL_ROOT = new File("/sys/class/thermal");
    private static final File DEFAULT_CPU_ROOT = new File("/sys/devices/system/cpu");
    private static final File DEFAULT_PROC_STAT = new File("/proc/stat");
    private static final File DEFAULT_PVR_STATUS = new File("/sys/kernel/debug/pvr/status");
    private static final File DEFAULT_MEMINFO = new File("/proc/meminfo");
    private static final File DEFAULT_FAN_CTRL_FILE = new File("/sys/devices/platform/nwdpower/fan_ctrl");
    private static final File DEFAULT_AMP_CTRL_FILE = new File("/sys/devices/platform/nwdpower/amp_ctrl");

    enum ZoneKind { CPU, GPU, DDR, OTHER }

    enum Level {
        COOL("Cool", ""),
        WARM("Warm", ""),
        THROTTLING("Throttling", "Throttling"),
        HOT("Hot", "Overheating");

        final String badgeLabel;
        final String pillStatus;

        Level(String badgeLabel, String pillStatus) {
            this.badgeLabel = badgeLabel;
            this.pillStatus = pillStatus;
        }

        boolean isWarning() {
            return this == THROTTLING || this == HOT;
        }
    }

    static final class Sample {
        static final Sample EMPTY = new Sample(
                Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                0, 0, 0, 0,
                -1, -1, -1, 0, 0,
                0L);

        final float cpuC;
        final float gpuC;
        final float ddrC;
        final float peakC;
        final int curFreqKhz;
        final int scalingMaxKhz;
        final int cpuinfoMaxKhz;
        final int throttlePct;
        /** CPU usage percentage in {@code [0, 100]}, or {@code -1} when unavailable. */
        final int cpuPct;
        /** GPU usage percentage in {@code [0, 100]}, or {@code -1} when unavailable. */
        final int gpuPct;
        /** RAM usage percentage in {@code [0, 100]}, or {@code -1} when unavailable. */
        final int ramPct;
        /** Used RAM in MiB ({@code 0} when unavailable). */
        final int ramUsedMb;
        /** Total RAM in MiB ({@code 0} when unavailable). */
        final int ramTotalMb;
        final long uptimeMs;

        Sample(float cpuC, float gpuC, float ddrC, float peakC,
               int curFreqKhz, int scalingMaxKhz, int cpuinfoMaxKhz, int throttlePct, long uptimeMs) {
            this(cpuC, gpuC, ddrC, peakC, curFreqKhz, scalingMaxKhz, cpuinfoMaxKhz, throttlePct,
                    -1, -1, -1, 0, 0, uptimeMs);
        }

        Sample(float cpuC, float gpuC, float ddrC, float peakC,
               int curFreqKhz, int scalingMaxKhz, int cpuinfoMaxKhz, int throttlePct,
               int cpuPct, int gpuPct, int ramPct, int ramUsedMb, int ramTotalMb,
               long uptimeMs) {
            this.cpuC = cpuC;
            this.gpuC = gpuC;
            this.ddrC = ddrC;
            this.peakC = peakC;
            this.curFreqKhz = curFreqKhz;
            this.scalingMaxKhz = scalingMaxKhz;
            this.cpuinfoMaxKhz = cpuinfoMaxKhz;
            this.throttlePct = throttlePct;
            this.cpuPct = cpuPct;
            this.gpuPct = gpuPct;
            this.ramPct = ramPct;
            this.ramUsedMb = ramUsedMb;
            this.ramTotalMb = ramTotalMb;
            this.uptimeMs = uptimeMs;
        }

        boolean hasAnyTemp() {
            return !Float.isNaN(peakC);
        }

        boolean hasAnyUsage() {
            return cpuPct >= 0 || gpuPct >= 0 || ramPct >= 0;
        }

        boolean hasRam() {
            return ramTotalMb > 0 && ramPct >= 0;
        }
    }

    /** Fixed-capacity chronological circular buffer of thermal samples. */
    static final class RingBuffer {
        private final Sample[] buf;
        private int head; // index of next write
        private int count;

        RingBuffer(int capacity) {
            if (capacity <= 0) throw new IllegalArgumentException("capacity must be > 0");
            this.buf = new Sample[capacity];
        }

        int capacity() {
            return buf.length;
        }

        int size() {
            return count;
        }

        void push(Sample s) {
            if (s == null) return;
            buf[head] = s;
            head = (head + 1) % buf.length;
            if (count < buf.length) count++;
        }

        /** Chronological index: 0 is oldest retained sample, {@code size() - 1} is newest. */
        Sample get(int chronologicalIndex) {
            if (chronologicalIndex < 0 || chronologicalIndex >= count) {
                throw new IndexOutOfBoundsException("index=" + chronologicalIndex + " size=" + count);
            }
            int oldest = count < buf.length ? 0 : head;
            return buf[(oldest + chronologicalIndex) % buf.length];
        }

        Sample latest() {
            if (count == 0) return Sample.EMPTY;
            return buf[(head - 1 + buf.length) % buf.length];
        }

        void clear() {
            head = 0;
            count = 0;
        }

        /** Copies chronological CPU/GPU/DDR temperatures into pre-allocated arrays (zero allocation). */
        int copyTemps(float[] cpuOut, float[] gpuOut, float[] ddrOut) {
            int n = count;
            if (cpuOut != null) n = Math.min(n, cpuOut.length);
            if (gpuOut != null) n = Math.min(n, gpuOut.length);
            if (ddrOut != null) n = Math.min(n, ddrOut.length);
            if (n <= 0) return 0;
            int oldest = count < buf.length ? 0 : head;
            int start = count - n;
            for (int i = 0; i < n; i++) {
                Sample s = buf[(oldest + start + i) % buf.length];
                if (cpuOut != null) cpuOut[i] = s.cpuC;
                if (gpuOut != null) gpuOut[i] = s.gpuC;
                if (ddrOut != null) ddrOut[i] = s.ddrC;
            }
            return n;
        }

        /** Copies chronological CPU/GPU/RAM usage percentages into pre-allocated arrays (zero allocation). */
        int copyUsage(int[] cpuPctOut, int[] gpuPctOut, int[] ramPctOut) {
            int n = count;
            if (cpuPctOut != null) n = Math.min(n, cpuPctOut.length);
            if (gpuPctOut != null) n = Math.min(n, gpuPctOut.length);
            if (ramPctOut != null) n = Math.min(n, ramPctOut.length);
            if (n <= 0) return 0;
            int oldest = count < buf.length ? 0 : head;
            int start = count - n;
            for (int i = 0; i < n; i++) {
                Sample s = buf[(oldest + start + i) % buf.length];
                if (cpuPctOut != null) cpuPctOut[i] = s.cpuPct;
                if (gpuPctOut != null) gpuPctOut[i] = s.gpuPct;
                if (ramPctOut != null) ramPctOut[i] = s.ramPct;
            }
            return n;
        }
    }

    interface Listener {
        void onThermalUpdate(Sample latest, Level level);
    }

    private static final class CpuFreqFiles {
        final File cur;
        final File scalingMax;
        final File cpuinfoMax;

        CpuFreqFiles(File cpufreqDir) {
            cur = new File(cpufreqDir, "scaling_cur_freq");
            scalingMax = new File(cpufreqDir, "scaling_max_freq");
            cpuinfoMax = new File(cpufreqDir, "cpuinfo_max_freq");
        }
    }

    private final File thermalRoot;
    private final File cpuRoot;
    private final File procStatFile;
    private final File pvrStatusFile;
    private final File memInfoFile;
    private final File fanCtrlFile;
    private final File ampCtrlFile;
    private final ActivityManager activityManager;
    private final ActivityManager.MemoryInfo memInfo;
    private final Handler mainHandler;
    private final Object lock = new Object();
    private final Object wakeLock = new Object();
    private final RingBuffer history = new RingBuffer(HISTORY_CAPACITY);
    private final List<Listener> listeners = new ArrayList<>(4);
    private final byte[] readBuf = new byte[64];
    private final byte[] textBuf = new byte[4096];
    private final long[] cpuTimesScratch = new long[2];
    private final int[] ramScratch = new int[3];

    private HandlerThread workerThread;
    private Handler workerHandler;
    private boolean started;
    private boolean samplingEnabled;
    private boolean destroyed;

    private boolean sysfsDiscovered;
    private File cpuTempFile;
    private File gpuTempFile;
    private File ddrTempFile;
    private CpuFreqFiles[] cpuFreqFiles = new CpuFreqFiles[0];
    private boolean hasPrevCpuTimes;
    private long prevCpuTotal;
    private long prevCpuIdle;

    private volatile float debugTempC = Float.NaN;
    private Level currentLevel = Level.COOL;
    private volatile int fanMode = FAN_MODE_AUTO;
    private volatile int fanOnTempC = FAN_TEMP_DEFAULT;
    private volatile int fanOutput = FAN_OUTPUT_FAN;
    private volatile boolean fanInvert;
    private volatile boolean fanIconEnabled;
    private volatile boolean fanOn;
    private volatile float lastPeakC = Float.NaN;
    private int lastAppliedOutput = -1;
    private boolean lastAppliedInvert;
    private final byte[] fanWriteBuf = new byte[1];
    private int wakeBurstGen;
    private int wakeBurstStep;

    private final Runnable wakeBurstTask = new Runnable() {
        @Override public void run() {
            final int gen;
            final int step;
            synchronized (wakeLock) {
                if (destroyed) return;
                gen = wakeBurstGen;
                step = wakeBurstStep;
            }
            if (step == 0) {
                boolean wasFanOn = fanOn;
                reapplyFanFromLiveTemp();
                if (mainHandler != null && !destroyed && fanOn != wasFanOn) {
                    mainHandler.removeCallbacks(dispatchTask);
                    mainHandler.post(dispatchTask);
                }
            } else {
                reapplyFanIfDrifted();
            }
            synchronized (wakeLock) {
                if (destroyed || gen != wakeBurstGen) return;
                int nextStep = step + 1;
                if (nextStep <= WAKE_REAPPLY_DELAYS_MS.length) {
                    wakeBurstStep = nextStep;
                    long prevDelay = step == 0 ? 0L : WAKE_REAPPLY_DELAYS_MS[step - 1];
                    long delay = Math.max(0L, WAKE_REAPPLY_DELAYS_MS[step] - prevDelay);
                    Handler wh = workerHandler;
                    if (wh != null && !destroyed) {
                        wh.postDelayed(this, delay);
                    }
                }
            }
        }
    };

    private final Runnable sampleTask = new Runnable() {
        @Override public void run() {
            if (destroyed || !samplingEnabled) return;
            Sample sample = pollOnce();
            synchronized (lock) {
                history.push(sample);
                currentLevel = nextLevel(currentLevel, sample.peakC);
            }
            if (!destroyed) {
                mainHandler.removeCallbacks(dispatchTask);
                mainHandler.post(dispatchTask);
                Handler wh = workerHandler;
                if (wh != null && samplingEnabled && !destroyed) {
                    wh.postDelayed(this, SAMPLE_INTERVAL_MS);
                }
            }
        }
    };

    private final Runnable dispatchTask = () -> {
        if (destroyed) return;
        final Sample latest;
        final Level level;
        synchronized (lock) {
            latest = history.latest();
            level = currentLevel;
        }
        for (int i = 0, n = listeners.size(); i < n; i++) {
            listeners.get(i).onThermalUpdate(latest, level);
        }
    };

    ThermalMonitor() {
        this((Context) null);
    }

    ThermalMonitor(Context context) {
        this(DEFAULT_THERMAL_ROOT, DEFAULT_CPU_ROOT,
                DEFAULT_PROC_STAT, DEFAULT_PVR_STATUS, DEFAULT_MEMINFO,
                DEFAULT_FAN_CTRL_FILE, DEFAULT_AMP_CTRL_FILE,
                extractActivityManager(context),
                new Handler(Looper.getMainLooper()));
        this.fanMode = loadFanMode(context);
        this.fanOnTempC = loadFanOnTempC(context);
        this.fanOutput = loadFanOutput(context);
        this.fanInvert = loadFanInvert(context);
        this.fanIconEnabled = loadFanIconEnabled(context);
    }

    ThermalMonitor(File thermalRoot, File cpuRoot, Handler mainHandler) {
        this(thermalRoot, cpuRoot, null, null, null, null, null, null, mainHandler);
    }

    ThermalMonitor(File thermalRoot, File cpuRoot,
                   File procStatFile, File pvrStatusFile, File memInfoFile,
                   Handler mainHandler) {
        this(thermalRoot, cpuRoot, procStatFile, pvrStatusFile, memInfoFile, null, null, null, mainHandler);
    }

    ThermalMonitor(File thermalRoot, File cpuRoot,
                   File procStatFile, File pvrStatusFile, File memInfoFile,
                   File fanCtrlFile, File ampCtrlFile,
                   Handler mainHandler) {
        this(thermalRoot, cpuRoot, procStatFile, pvrStatusFile, memInfoFile, fanCtrlFile, ampCtrlFile, null, mainHandler);
    }

    private ThermalMonitor(File thermalRoot, File cpuRoot,
                           File procStatFile, File pvrStatusFile, File memInfoFile,
                           File fanCtrlFile, File ampCtrlFile,
                           ActivityManager activityManager, Handler mainHandler) {
        this.thermalRoot = thermalRoot;
        this.cpuRoot = cpuRoot;
        this.procStatFile = procStatFile;
        this.pvrStatusFile = pvrStatusFile;
        this.memInfoFile = memInfoFile;
        this.fanCtrlFile = fanCtrlFile;
        this.ampCtrlFile = ampCtrlFile;
        this.activityManager = activityManager;
        this.memInfo = activityManager != null ? new ActivityManager.MemoryInfo() : null;
        this.mainHandler = mainHandler;
    }

    private static ActivityManager extractActivityManager(Context context) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        Context c = app != null ? app : context;
        Object svc = c.getSystemService(Context.ACTIVITY_SERVICE);
        return svc instanceof ActivityManager ? (ActivityManager) svc : null;
    }

    /** Starts the background sampling thread (non-blocking; first sample runs off the main thread). */
    void start() {
        if (started || destroyed) return;
        started = true;
        samplingEnabled = true;
        workerThread = new HandlerThread("ThermalMonitor", Process.THREAD_PRIORITY_BACKGROUND);
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper());
        onWake();
        workerHandler.postDelayed(sampleTask, STARTUP_DELAY_MS);
    }

    /**
     * Immediately re-evaluates live temperature and clamps the fan sysfs node, then schedules
     * short follow-up drift checks to counter vendor wake services re-asserting sysfs state.
     */
    void onWake() {
        synchronized (wakeLock) {
            if (destroyed) return;
            Handler wh = workerHandler;
            if (wh == null) return;
            wakeBurstGen++;
            wakeBurstStep = 0;
            wh.removeCallbacks(wakeBurstTask);
            wh.post(wakeBurstTask);
        }
    }

    /** Cancels any pending wake fan-clamp burst when the head unit enters sleep. */
    void onSleep() {
        synchronized (wakeLock) {
            wakeBurstGen++;
            wakeBurstStep = 0;
            Handler wh = workerHandler;
            if (wh != null) {
                wh.removeCallbacks(wakeBurstTask);
            }
        }
    }

    /** Pauses or resumes periodic sampling without discarding collected history. */
    void setSamplingEnabled(boolean enabled) {
        if (destroyed) return;
        if (!started) {
            if (enabled) start();
            return;
        }
        if (samplingEnabled == enabled) return;
        samplingEnabled = enabled;
        Handler wh = workerHandler;
        if (wh == null) return;
        wh.removeCallbacks(sampleTask);
        if (enabled) {
            wh.post(sampleTask);
        }
    }

    /** Stops sampling and shuts down the background thread permanently. */
    void stop() {
        synchronized (wakeLock) {
            destroyed = true;
            samplingEnabled = false;
            wakeBurstGen++;
            wakeBurstStep = 0;
            Handler wh = workerHandler;
            if (wh != null) wh.removeCallbacksAndMessages(null);
        }
        if (mainHandler != null) mainHandler.removeCallbacks(dispatchTask);
        HandlerThread ht = workerThread;
        workerThread = null;
        workerHandler = null;
        if (ht != null) ht.quitSafely();
        listeners.clear();
    }

    void addListener(Listener l) {
        if (l == null || listeners.contains(l)) return;
        listeners.add(l);
        Sample latest = latest();
        if (latest.hasAnyTemp() || latest.hasAnyUsage()) {
            l.onThermalUpdate(latest, level());
        }
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    Sample latest() {
        synchronized (lock) {
            return history.latest();
        }
    }

    Level level() {
        synchronized (lock) {
            return currentLevel;
        }
    }

    int copyHistory(float[] cpuOut, float[] gpuOut, float[] ddrOut) {
        synchronized (lock) {
            return history.copyTemps(cpuOut, gpuOut, ddrOut);
        }
    }

    int copyUsageHistory(int[] cpuPctOut, int[] gpuPctOut, int[] ramPctOut) {
        synchronized (lock) {
            return history.copyUsage(cpuPctOut, gpuPctOut, ramPctOut);
        }
    }

    int fanMode() {
        return fanMode;
    }

    int fanOnTempC() {
        return fanOnTempC;
    }

    int fanOutput() {
        return fanOutput;
    }

    boolean fanInvert() {
        return fanInvert;
    }

    boolean fanIconEnabled() {
        return fanIconEnabled;
    }

    boolean isFanOn() {
        return fanOn;
    }

    void setFanMode(Context context, int mode) {
        int clamped = clampFanMode(mode);
        fanMode = clamped;
        saveFanPrefs(context, clamped, fanOnTempC, fanOutput, fanInvert, fanIconEnabled);
        postFanApply();
    }

    void setFanOnTempC(Context context, int tempC) {
        int clamped = clampFanTemp(tempC);
        fanOnTempC = clamped;
        saveFanPrefs(context, fanMode, clamped, fanOutput, fanInvert, fanIconEnabled);
        postFanApply();
    }

    void setFanOutput(Context context, int output) {
        int clamped = clampFanOutput(output);
        fanOutput = clamped;
        saveFanPrefs(context, fanMode, fanOnTempC, clamped, fanInvert, fanIconEnabled);
        postFanApply();
    }

    void setFanInvert(Context context, boolean invert) {
        fanInvert = invert;
        saveFanPrefs(context, fanMode, fanOnTempC, fanOutput, invert, fanIconEnabled);
        postFanApply();
    }

    void setFanIconEnabled(Context context, boolean enabled) {
        fanIconEnabled = enabled;
        saveFanPrefs(context, fanMode, fanOnTempC, fanOutput, fanInvert, enabled);
        mainHandler.removeCallbacks(dispatchTask);
        mainHandler.post(dispatchTask);
    }

    private void postFanApply() {
        Handler wh = workerHandler;
        if (wh != null && !destroyed) {
            wh.post(() -> {
                if (destroyed) return;
                updateFanControl(lastPeakC);
                mainHandler.removeCallbacks(dispatchTask);
                mainHandler.post(dispatchTask);
            });
        }
    }

    static int loadFanMode(Context context) {
        if (context == null) return FAN_MODE_AUTO;
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return clampFanMode(p.getInt(PREF_FAN_MODE, FAN_MODE_AUTO));
    }

    static int loadFanOnTempC(Context context) {
        if (context == null) return FAN_TEMP_DEFAULT;
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return clampFanTemp(p.getInt(PREF_FAN_ON_TEMP_C, FAN_TEMP_DEFAULT));
    }

    static int loadFanOutput(Context context) {
        if (context == null) return FAN_OUTPUT_FAN;
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return clampFanOutput(p.getInt(PREF_FAN_OUTPUT, FAN_OUTPUT_FAN));
    }

    static boolean loadFanInvert(Context context) {
        if (context == null) return false;
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_FAN_INVERT, false);
    }

    static boolean loadFanIconEnabled(Context context) {
        if (context == null) return false;
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_FAN_ICON, false);
    }

    static void saveFanPrefs(Context context, int mode, int tempC, int output, boolean invert, boolean iconEnabled) {
        if (context == null) return;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(PREF_FAN_MODE, clampFanMode(mode))
                .putInt(PREF_FAN_ON_TEMP_C, clampFanTemp(tempC))
                .putInt(PREF_FAN_OUTPUT, clampFanOutput(output))
                .putBoolean(PREF_FAN_INVERT, invert)
                .putBoolean(PREF_FAN_ICON, iconEnabled)
                .apply();
    }

    static int clampFanMode(int mode) {
        if (mode < FAN_MODE_AUTO || mode > FAN_MODE_OFF) return FAN_MODE_AUTO;
        return mode;
    }

    static int clampFanOutput(int output) {
        return output == FAN_OUTPUT_AMP ? FAN_OUTPUT_AMP : FAN_OUTPUT_FAN;
    }

    static int clampFanTemp(int tempC) {
        return Math.max(FAN_TEMP_MIN, Math.min(FAN_TEMP_MAX, tempC));
    }

    /** Debug override (NaN restores live sysfs sampling). */
    void setDebugTempC(float tempC) {
        debugTempC = tempC;
        Handler wh = workerHandler;
        if (wh != null && samplingEnabled && !destroyed) {
            wh.removeCallbacks(sampleTask);
            wh.post(sampleTask);
        }
    }

    private Sample pollOnce() {
        long nowMs = SystemClock.uptimeMillis();
        float dbg = debugTempC;
        if (!Float.isNaN(dbg)) {
            float gpu = Math.max(25f, dbg - 2.5f);
            float ddr = Math.max(25f, dbg - 5.0f);
            int maxKhz = 1_464_000;
            int capKhz = dbg >= 88f ? 1_008_000 : (dbg >= 75f ? 1_200_000 : maxKhz);
            int curKhz = capKhz;
            int pct = computeThrottlePercent(capKhz, maxKhz);
            int dbgCpuPct = Math.max(12, Math.min(98, Math.round((dbg - 30f) * 1.15f)));
            int dbgGpuPct = Math.max(8, Math.min(95, Math.round((dbg - 32f) * 0.95f)));
            boolean hasRam = readRamStats(ramScratch);
            int ramUsedMb = hasRam ? ramScratch[0] : 1180;
            int ramTotalMb = hasRam ? ramScratch[1] : 2048;
            int ramPct = hasRam ? ramScratch[2] : 58;
            float peak = peakTempC(dbg, gpu, ddr);
            updateFanControl(peak);
            return new Sample(dbg, gpu, ddr, peak,
                    curKhz, capKhz, maxKhz, pct,
                    dbgCpuPct, dbgGpuPct, ramPct, ramUsedMb, ramTotalMb,
                    nowMs);
        }
        return readOnceNow(nowMs);
    }

    /** Single synchronous read from configured sysfs/proc paths (worker thread or unit tests). */
    Sample readOnceNow(long uptimeMs) {
        if (!sysfsDiscovered) {
            discoverSysfs();
            sysfsDiscovered = true;
        }
        float cpu = readTempFile(cpuTempFile);
        float gpu = readTempFile(gpuTempFile);
        float ddr = readTempFile(ddrTempFile);
        int maxCur = 0, maxScaling = 0, maxInfo = 0;
        for (CpuFreqFiles f : cpuFreqFiles) {
            int cur = readFreqFile(f.cur);
            int smax = readFreqFile(f.scalingMax);
            int imax = readFreqFile(f.cpuinfoMax);
            if (cur > maxCur) maxCur = cur;
            if (smax > maxScaling) maxScaling = smax;
            if (imax > maxInfo) maxInfo = imax;
        }
        float peak = peakTempC(cpu, gpu, ddr);
        updateFanControl(peak);
        int throttlePct = computeThrottlePercent(maxScaling, maxInfo);
        int cpuPct = readCpuUsagePercent();
        int gpuPct = readGpuUsagePercent();
        readRamStats(ramScratch);
        return new Sample(cpu, gpu, ddr, peak,
                maxCur, maxScaling, maxInfo, throttlePct,
                cpuPct, gpuPct, ramScratch[2], ramScratch[0], ramScratch[1],
                uptimeMs);
    }

    private void discoverSysfs() {
        int cpuBest = -1, gpuBest = -1, ddrBest = -1;
        File[] zones = thermalRoot != null ? thermalRoot.listFiles() : null;
        if (zones != null) {
            for (File dir : zones) {
                if (!dir.isDirectory()) continue;
                String name = dir.getName();
                if (!name.startsWith("thermal_zone")) continue;
                File tempFile = new File(dir, "temp");
                if (!tempFile.exists()) continue;
                String type = readSmallFile(new File(dir, "type"));
                ZoneKind kind = classifyZone(type);
                int prio = zonePriority(type, kind);
                if (kind == ZoneKind.CPU && prio > cpuBest) {
                    cpuBest = prio;
                    cpuTempFile = tempFile;
                } else if (kind == ZoneKind.GPU && prio > gpuBest) {
                    gpuBest = prio;
                    gpuTempFile = tempFile;
                } else if (kind == ZoneKind.DDR && prio > ddrBest) {
                    ddrBest = prio;
                    ddrTempFile = tempFile;
                }
            }
        }
        List<CpuFreqFiles> freqList = new ArrayList<>(8);
        File[] cpus = cpuRoot != null ? cpuRoot.listFiles() : null;
        if (cpus != null) {
            for (File dir : cpus) {
                if (!dir.isDirectory()) continue;
                String name = dir.getName();
                if (!isCpuCoreDir(name)) continue;
                File cpufreq = new File(dir, "cpufreq");
                if (cpufreq.isDirectory()) {
                    freqList.add(new CpuFreqFiles(cpufreq));
                }
            }
        }
        cpuFreqFiles = freqList.toArray(new CpuFreqFiles[0]);
    }

    private static boolean isCpuCoreDir(String name) {
        if (name == null || name.length() <= 3 || !name.startsWith("cpu")) return false;
        for (int i = 3; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    private float readTempFile(File f) {
        if (f == null) return Float.NaN;
        return parseTempC(readSmallFile(f));
    }

    private int readFreqFile(File f) {
        if (f == null) return 0;
        return parseFreqKhz(readSmallFile(f));
    }

    private int readCpuUsagePercent() {
        String line = readFirstLine(procStatFile);
        if (!parseProcStat(line, cpuTimesScratch)) {
            return -1;
        }
        long curTotal = cpuTimesScratch[0];
        long curIdle = cpuTimesScratch[1];
        int pct = -1;
        if (hasPrevCpuTimes) {
            pct = computeCpuPercent(prevCpuTotal, prevCpuIdle, curTotal, curIdle);
        }
        prevCpuTotal = curTotal;
        prevCpuIdle = curIdle;
        hasPrevCpuTimes = true;
        return pct;
    }

    private int readGpuUsagePercent() {
        return parsePvrGpuPercent(readTextFile(pvrStatusFile));
    }

    private boolean readRamStats(int[] outUsedTotalPct) {
        if (parseMemInfo(readTextFile(memInfoFile), outUsedTotalPct)) {
            return true;
        }
        if (activityManager != null && memInfo != null) {
            try {
                activityManager.getMemoryInfo(memInfo);
                if (computeRamStats(memInfo.totalMem, memInfo.availMem, outUsedTotalPct)) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // Best-effort fallback
            }
        }
        outUsedTotalPct[0] = 0;
        outUsedTotalPct[1] = 0;
        outUsedTotalPct[2] = -1;
        return false;
    }

    private String readSmallFile(File f) {
        if (f == null || !f.canRead()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            int n = in.read(readBuf);
            if (n <= 0) return null;
            return new String(readBuf, 0, n, StandardCharsets.US_ASCII);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private String readFirstLine(File f) {
        if (f == null || !f.canRead()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            int n = in.read(textBuf, 0, Math.min(256, textBuf.length));
            if (n <= 0) return null;
            int end = n;
            for (int i = 0; i < n; i++) {
                if (textBuf[i] == '\n' || textBuf[i] == '\r') {
                    end = i;
                    break;
                }
            }
            return new String(textBuf, 0, end, StandardCharsets.US_ASCII);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private String readTextFile(File f) {
        if (f == null || !f.canRead()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            int total = 0;
            while (total < textBuf.length) {
                int n = in.read(textBuf, total, textBuf.length - total);
                if (n <= 0) break;
                total += n;
            }
            if (total <= 0) return null;
            return new String(textBuf, 0, total, StandardCharsets.US_ASCII);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    // ---- pure testable helpers ------------------------------------------------------------------

    /** Classifies a Linux thermal_zone {@code type} string into CPU, GPU, DDR, or OTHER. */
    static ZoneKind classifyZone(String rawType) {
        if (rawType == null) return ZoneKind.OTHER;
        String s = rawType.trim().toLowerCase(Locale.US);
        if (s.isEmpty()) return ZoneKind.OTHER;
        if (s.contains("gpu")) return ZoneKind.GPU;
        if (s.contains("ddr") || s.contains("dram")) return ZoneKind.DDR;
        if (s.contains("cpu") || s.contains("soc") || s.contains("tsens") || s.contains("cluster")) {
            return ZoneKind.CPU;
        }
        return ZoneKind.OTHER;
    }

    private static int zonePriority(String rawType, ZoneKind kind) {
        if (kind == ZoneKind.OTHER || rawType == null) return -1;
        String s = rawType.trim().toLowerCase(Locale.US);
        if (kind == ZoneKind.CPU) {
            if ("cpu_thermal_zone".equals(s) || "cpu-thermal".equals(s)) return 10;
            if (s.contains("cpu")) return 7;
            if (s.contains("soc")) return 5;
            return 2;
        }
        if (kind == ZoneKind.GPU) {
            if ("gpu_thermal_zone".equals(s) || "gpu-thermal".equals(s)) return 10;
            return 5;
        }
        if (kind == ZoneKind.DDR) {
            if ("ddr_thermal_zone".equals(s) || "ddr-thermal".equals(s)) return 10;
            return 5;
        }
        return 0;
    }

    /**
     * Parses a sysfs thermal value into degrees Celsius. Handles millidegrees (e.g. {@code 92554} -> {@code 92.554}),
     * decidegrees (e.g. {@code 745} -> {@code 74.5}), and plain degrees (e.g. {@code 68} or {@code 68.5}).
     * Returns {@link Float#NaN} for missing, unparseable, or implausible values outside {@code [-20, 150]} °C.
     */
    static float parseTempC(String raw) {
        if (raw == null) return Float.NaN;
        String s = raw.trim();
        if (s.isEmpty()) return Float.NaN;
        double v;
        try {
            v = Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return Float.NaN;
        }
        if (Double.isNaN(v) || Double.isInfinite(v)) return Float.NaN;
        double abs = Math.abs(v);
        if (abs >= 1000.0) {
            v /= 1000.0;
        } else if (abs > 200.0) {
            v /= 10.0;
        }
        if (v < -20.0 || v > 150.0) return Float.NaN;
        return (float) v;
    }

    /** Parses a cpufreq kHz string into a positive integer, or {@code 0} if invalid. */
    static int parseFreqKhz(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        if (s.isEmpty()) return 0;
        try {
            long v = Long.parseLong(s);
            if (v <= 0L || v > Integer.MAX_VALUE) return 0;
            return (int) v;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Highest valid finite temperature across CPU, GPU, and DDR (or {@link Float#NaN} if none). */
    static float peakTempC(float cpuC, float gpuC, float ddrC) {
        float peak = Float.NaN;
        if (!Float.isNaN(cpuC)) peak = cpuC;
        if (!Float.isNaN(gpuC) && (Float.isNaN(peak) || gpuC > peak)) peak = gpuC;
        if (!Float.isNaN(ddrC) && (Float.isNaN(peak) || ddrC > peak)) peak = ddrC;
        return peak;
    }

    /**
     * Percentage CPU frequency cap reduction relative to {@code cpuinfo_max_freq}.
     * Returns {@code 0} when unthrottled or when inputs are invalid.
     */
    static int computeThrottlePercent(int scalingMaxKhz, int cpuinfoMaxKhz) {
        if (scalingMaxKhz <= 0 || cpuinfoMaxKhz <= 0 || scalingMaxKhz >= cpuinfoMaxKhz) return 0;
        int pct = Math.round((1f - (float) scalingMaxKhz / (float) cpuinfoMaxKhz) * 100f);
        return Math.max(0, Math.min(100, pct));
    }

    /** Formats a compact clock cap summary such as {@code "1.20 / 1.46 GHz · -18%"}. */
    static String formatClockSummary(int curKhz, int scalingMaxKhz, int cpuinfoMaxKhz) {
        if (cpuinfoMaxKhz <= 0) {
            if (curKhz > 0) return String.format(Locale.US, "%.2f GHz", curKhz / 1_000_000f);
            return "\u2013";
        }
        int throttlePct = computeThrottlePercent(scalingMaxKhz, cpuinfoMaxKhz);
        if (throttlePct > 0) {
            return String.format(Locale.US, "%.2f / %.2f GHz \u00b7 -%d%%",
                    scalingMaxKhz / 1_000_000f, cpuinfoMaxKhz / 1_000_000f, throttlePct);
        }
        if (curKhz > 0) {
            return String.format(Locale.US, "%.2f / %.2f GHz",
                    curKhz / 1_000_000f, cpuinfoMaxKhz / 1_000_000f);
        }
        return String.format(Locale.US, "%.2f GHz", cpuinfoMaxKhz / 1_000_000f);
    }

    /** Formats a compact RAM summary such as {@code "RAM 0.9 / 2.0 GB"}. */
    static String formatRamSummary(int usedMb, int totalMb) {
        if (totalMb <= 0 || usedMb < 0) return "RAM \u2013";
        return String.format(Locale.US, "RAM %.1f / %.1f GB", usedMb / 1024f, totalMb / 1024f);
    }

    /**
     * Parses the aggregate {@code cpu ...} first line of {@code /proc/stat} into
     * {@code outTotalIdle[0] = total} (sum of user..steal) and {@code outTotalIdle[1] = idle + iowait}.
     * Returns {@code false} if missing or malformed.
     */
    static boolean parseProcStat(String raw, long[] outTotalIdle) {
        if (raw == null || outTotalIdle == null || outTotalIdle.length < 2) return false;
        int len = raw.length();
        int lineEnd = raw.indexOf('\n');
        if (lineEnd < 0) lineEnd = len;
        int i = 0;
        while (i < lineEnd && (raw.charAt(i) == ' ' || raw.charAt(i) == '\t')) i++;
        if (i + 3 >= lineEnd
                || raw.charAt(i) != 'c' || raw.charAt(i + 1) != 'p' || raw.charAt(i + 2) != 'u') {
            return false;
        }
        i += 3;
        if (raw.charAt(i) != ' ' && raw.charAt(i) != '\t') return false;

        long total = 0L;
        long idle = 0L;
        int col = 0;
        while (i < lineEnd && col < 10) {
            while (i < lineEnd && (raw.charAt(i) == ' ' || raw.charAt(i) == '\t' || raw.charAt(i) == '\r')) {
                i++;
            }
            if (i >= lineEnd) break;
            int start = i;
            while (i < lineEnd) {
                char ch = raw.charAt(i);
                if (ch == ' ' || ch == '\t' || ch == '\r') break;
                if (ch < '0' || ch > '9') return false;
                i++;
            }
            if (i == start) break;
            long v;
            try {
                v = Long.parseLong(raw.substring(start, i));
            } catch (NumberFormatException e) {
                return false;
            }
            if (col < 8) {
                total += v;
            }
            if (col == 3 || col == 4) {
                idle += v;
            }
            col++;
        }
        if (col < 4 || total <= 0L) return false;
        outTotalIdle[0] = total;
        outTotalIdle[1] = idle;
        return true;
    }

    /**
     * Computes CPU usage percentage {@code [0, 100]} from two consecutive {@code /proc/stat} totals
     * and idle+iowait counts, or {@code -1} if invalid or non-increasing.
     */
    static int computeCpuPercent(long prevTotal, long prevIdle, long curTotal, long curIdle) {
        if (prevTotal <= 0L || curTotal <= prevTotal) return -1;
        long deltaTotal = curTotal - prevTotal;
        long deltaIdle = curIdle - prevIdle;
        if (deltaIdle < 0L) deltaIdle = 0L;
        if (deltaIdle > deltaTotal) deltaIdle = deltaTotal;
        int pct = Math.round(((float) (deltaTotal - deltaIdle) / (float) deltaTotal) * 100f);
        return Math.max(0, Math.min(100, pct));
    }

    /**
     * Parses {@code GPU Utilisation: <N>%} from PowerVR {@code /sys/kernel/debug/pvr/status}.
     * Discards out-of-range values ({@code < 0} or {@code > 100}, such as driver wrap {@code 11609%})
     * by returning {@code -1}.
     */
    static int parsePvrGpuPercent(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        int len = raw.length();
        int lineStart = 0;
        while (lineStart < len) {
            int lineEnd = raw.indexOf('\n', lineStart);
            if (lineEnd < 0) lineEnd = len;
            int colon = raw.indexOf(':', lineStart);
            if (colon > lineStart && colon < lineEnd) {
                String key = raw.substring(lineStart, colon).trim().toLowerCase(Locale.US);
                if ("gpu utilisation".equals(key) || "gpu utilization".equals(key)) {
                    return parseBoundedPercent(raw, colon + 1, lineEnd);
                }
            }
            lineStart = lineEnd + 1;
        }
        return -1;
    }

    private static int parseBoundedPercent(String s, int start, int end) {
        int i = start;
        while (i < end && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        if (i >= end) return -1;
        int numStart = i;
        char first = s.charAt(i);
        if (first == '-' || first == '+') i++;
        int digits = 0;
        boolean seenDot = false;
        while (i < end) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') {
                digits++;
                i++;
            } else if (ch == '.' && !seenDot) {
                seenDot = true;
                i++;
            } else {
                break;
            }
        }
        if (digits == 0) return -1;
        if (i < end) {
            char trailing = s.charAt(i);
            if (trailing != '%' && trailing != ' ' && trailing != '\t' && trailing != '\r') {
                return -1;
            }
        }
        double v;
        try {
            v = Double.parseDouble(s.substring(numStart, i));
        } catch (NumberFormatException e) {
            return -1;
        }
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0.0 || v > 100.0) {
            return -1;
        }
        return (int) Math.round(v);
    }

    /**
     * Parses {@code /proc/meminfo} ({@code MemTotal} and {@code MemAvailable}, falling back to
     * {@code MemFree + Buffers + Cached}) into {@code outUsedTotalPct = {usedMb, totalMb, ramPct}}.
     */
    static boolean parseMemInfo(String raw, int[] outUsedTotalPct) {
        if (raw == null || raw.isEmpty() || outUsedTotalPct == null || outUsedTotalPct.length < 3) {
            return false;
        }
        long totalKb = -1L;
        long availKb = -1L;
        long freeKb = -1L;
        long buffersKb = 0L;
        long cachedKb = 0L;
        int len = raw.length();
        int lineStart = 0;
        while (lineStart < len) {
            int lineEnd = raw.indexOf('\n', lineStart);
            if (lineEnd < 0) lineEnd = len;
            int colon = raw.indexOf(':', lineStart);
            if (colon > lineStart && colon < lineEnd) {
                String key = raw.substring(lineStart, colon).trim();
                if ("MemTotal".equals(key)) {
                    totalKb = parseKbValue(raw, colon + 1, lineEnd);
                } else if ("MemAvailable".equals(key)) {
                    availKb = parseKbValue(raw, colon + 1, lineEnd);
                } else if ("MemFree".equals(key)) {
                    freeKb = parseKbValue(raw, colon + 1, lineEnd);
                } else if ("Buffers".equals(key)) {
                    long v = parseKbValue(raw, colon + 1, lineEnd);
                    if (v >= 0L) buffersKb = v;
                } else if ("Cached".equals(key)) {
                    long v = parseKbValue(raw, colon + 1, lineEnd);
                    if (v >= 0L) cachedKb = v;
                }
                if (totalKb > 0L && availKb >= 0L) break;
            }
            lineStart = lineEnd + 1;
        }
        if (totalKb <= 0L) return false;
        if (availKb < 0L) {
            if (freeKb < 0L) return false;
            availKb = freeKb + buffersKb + cachedKb;
        }
        if (availKb > totalKb) availKb = totalKb;
        return computeRamStats(totalKb * 1024L, availKb * 1024L, outUsedTotalPct);
    }

    private static long parseKbValue(String s, int start, int end) {
        int i = start;
        while (i < end && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        int numStart = i;
        while (i < end) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') break;
            i++;
        }
        if (i == numStart) return -1L;
        try {
            return Long.parseLong(s.substring(numStart, i));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /**
     * Converts total and available RAM in bytes into {@code outUsedTotalPct = {usedMb, totalMb, ramPct}}.
     */
    static boolean computeRamStats(long totalBytes, long availBytes, int[] outUsedTotalPct) {
        if (totalBytes <= 0L || availBytes < 0L || outUsedTotalPct == null || outUsedTotalPct.length < 3) {
            return false;
        }
        long clampedAvail = Math.min(totalBytes, availBytes);
        long usedBytes = totalBytes - clampedAvail;
        int totalMb = (int) Math.round(totalBytes / 1_048_576.0);
        int usedMb = (int) Math.round(usedBytes / 1_048_576.0);
        if (totalMb <= 0) return false;
        if (usedMb > totalMb) usedMb = totalMb;
        int pct = Math.round((float) usedBytes * 100f / (float) totalBytes);
        pct = Math.max(0, Math.min(100, pct));
        outUsedTotalPct[0] = usedMb;
        outUsedTotalPct[1] = totalMb;
        outUsedTotalPct[2] = pct;
        return true;
    }

    /**
     * Re-reads live SoC temperatures (or {@code debugTempC} if finite) and updates the fan sysfs
     * node synchronously on the calling thread (worker thread or unit tests).
     */
    void reapplyFanFromLiveTemp() {
        float dbg = debugTempC;
        final float peak;
        if (!Float.isNaN(dbg) && !Float.isInfinite(dbg)) {
            peak = dbg;
        } else {
            if (!sysfsDiscovered) {
                discoverSysfs();
                sysfsDiscovered = true;
            }
            float cpu = readTempFile(cpuTempFile);
            float gpu = readTempFile(gpuTempFile);
            float ddr = readTempFile(ddrTempFile);
            peak = peakTempC(cpu, gpu, ddr);
        }
        updateFanControl(peak);
    }

    /**
     * Re-clamps the active fan sysfs node to the current {@code fanOn} state if vendor wake
     * services overwrote it mid-wake, without re-reading thermal sensors.
     */
    void reapplyFanIfDrifted() {
        File target = fanOutput == FAN_OUTPUT_AMP ? ampCtrlFile : fanCtrlFile;
        writeSysfsByteIfChanged(target, sysfsByteForFan(fanOn, fanInvert));
    }

    private void updateFanControl(float peakTempC) {
        lastPeakC = peakTempC;
        boolean next = nextFanState(fanMode, fanOn, peakTempC, fanOnTempC);
        fanOn = next;
        int out = fanOutput;
        boolean inv = fanInvert;
        if (lastAppliedOutput != -1 && lastAppliedOutput != out) {
            // Release the previous output cleanly when switching between Fan and AMP-CONT.
            File prevFile = lastAppliedOutput == FAN_OUTPUT_AMP ? ampCtrlFile : fanCtrlFile;
            byte releaseByte = lastAppliedOutput == FAN_OUTPUT_AMP ? (byte) '1' : sysfsByteForFan(false, lastAppliedInvert);
            writeSysfsByteIfChanged(prevFile, releaseByte);
        }
        lastAppliedOutput = out;
        lastAppliedInvert = inv;
        File target = out == FAN_OUTPUT_AMP ? ampCtrlFile : fanCtrlFile;
        writeSysfsByteIfChanged(target, sysfsByteForFan(next, inv));
    }

    private void writeSysfsByteIfChanged(File file, byte desired) {
        if (file == null || !file.canWrite()) return;
        String current = readSmallFile(file);
        if (current != null && !current.isEmpty() && current.charAt(0) == (char) desired) {
            return;
        }
        fanWriteBuf[0] = desired;
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(fanWriteBuf);
        } catch (IOException | SecurityException ignored) {
            // Best-effort sysfs write; fail safe if unavailable.
        }
    }

    static byte sysfsByteForFan(boolean on, boolean invert) {
        boolean high = on ^ invert;
        return (byte) (high ? '1' : '0');
    }

    static boolean nextFanState(boolean currentlyOn, float peakTempC) {
        return nextFanState(FAN_MODE_AUTO, currentlyOn, peakTempC, FAN_TEMP_DEFAULT);
    }

    static boolean nextFanState(int mode, boolean currentlyOn, float peakTempC, int onTempC) {
        if (mode == FAN_MODE_ON) return true;
        if (mode == FAN_MODE_OFF) return false;
        if (Float.isNaN(peakTempC)) return currentlyOn;
        int onThresh = clampFanTemp(onTempC);
        if (currentlyOn) {
            return peakTempC > (onThresh - FAN_HYSTERESIS_C);
        }
        return peakTempC >= onThresh;
    }

    /**
     * Evaluates the next thermal severity {@link Level} with hysteresis so neither the Settings pill
     * nor the Home overheating banner flickers near a threshold boundary.
     */
    static Level nextLevel(Level prev, float peakTempC) {
        if (Float.isNaN(peakTempC)) return Level.COOL;
        Level cur = prev == null ? Level.COOL : prev;
        switch (cur) {
            case COOL:
                if (peakTempC >= THRESH_HOT_UP) return Level.HOT;
                if (peakTempC >= THRESH_THROTTLE_UP) return Level.THROTTLING;
                if (peakTempC >= THRESH_WARM_UP) return Level.WARM;
                return Level.COOL;
            case WARM:
                if (peakTempC >= THRESH_HOT_UP) return Level.HOT;
                if (peakTempC >= THRESH_THROTTLE_UP) return Level.THROTTLING;
                if (peakTempC < THRESH_WARM_DOWN) return Level.COOL;
                return Level.WARM;
            case THROTTLING:
                if (peakTempC >= THRESH_HOT_UP) return Level.HOT;
                if (peakTempC < THRESH_WARM_DOWN) return Level.COOL;
                if (peakTempC < THRESH_THROTTLE_DOWN) return Level.WARM;
                return Level.THROTTLING;
            case HOT:
                if (peakTempC < THRESH_WARM_DOWN) return Level.COOL;
                if (peakTempC < THRESH_THROTTLE_DOWN) return Level.WARM;
                if (peakTempC < THRESH_HOT_DOWN) return Level.THROTTLING;
                return Level.HOT;
            default:
                return Level.COOL;
        }
    }
}
