package dev.hizpo.launcher;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Background SoC thermal and CPU frequency monitor. Samples {@code /sys/class/thermal/thermal_zone*}
 * and {@code /sys/devices/system/cpu/cpu*\/cpufreq/*} on a low-priority background {@link HandlerThread}
 * (zero main-thread I/O), keeps a fixed-capacity ring buffer of recent samples, and notifies UI
 * listeners on the main thread.
 */
final class ThermalMonitor {
    static final int HISTORY_CAPACITY = 90; // 3 minutes at 2 s interval
    static final long SAMPLE_INTERVAL_MS = 2000L;
    static final long STARTUP_DELAY_MS = 350L;

    static final float THRESH_WARM_UP = 65f;
    static final float THRESH_WARM_DOWN = 62f;
    static final float THRESH_THROTTLE_UP = 75f;
    static final float THRESH_THROTTLE_DOWN = 72f;
    static final float THRESH_HOT_UP = 88f;
    static final float THRESH_HOT_DOWN = 85f;

    private static final File DEFAULT_THERMAL_ROOT = new File("/sys/class/thermal");
    private static final File DEFAULT_CPU_ROOT = new File("/sys/devices/system/cpu");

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
        static final Sample EMPTY = new Sample(Float.NaN, Float.NaN, Float.NaN, Float.NaN, 0, 0, 0, 0, 0L);

        final float cpuC;
        final float gpuC;
        final float ddrC;
        final float peakC;
        final int curFreqKhz;
        final int scalingMaxKhz;
        final int cpuinfoMaxKhz;
        final int throttlePct;
        final long uptimeMs;

        Sample(float cpuC, float gpuC, float ddrC, float peakC,
               int curFreqKhz, int scalingMaxKhz, int cpuinfoMaxKhz, int throttlePct, long uptimeMs) {
            this.cpuC = cpuC;
            this.gpuC = gpuC;
            this.ddrC = ddrC;
            this.peakC = peakC;
            this.curFreqKhz = curFreqKhz;
            this.scalingMaxKhz = scalingMaxKhz;
            this.cpuinfoMaxKhz = cpuinfoMaxKhz;
            this.throttlePct = throttlePct;
            this.uptimeMs = uptimeMs;
        }

        boolean hasAnyTemp() {
            return !Float.isNaN(peakC);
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
    private final Handler mainHandler;
    private final Object lock = new Object();
    private final RingBuffer history = new RingBuffer(HISTORY_CAPACITY);
    private final List<Listener> listeners = new ArrayList<>(4);
    private final byte[] readBuf = new byte[64];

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

    private volatile float debugTempC = Float.NaN;
    private Level currentLevel = Level.COOL;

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
        this(DEFAULT_THERMAL_ROOT, DEFAULT_CPU_ROOT, new Handler(Looper.getMainLooper()));
    }

    ThermalMonitor(File thermalRoot, File cpuRoot, Handler mainHandler) {
        this.thermalRoot = thermalRoot;
        this.cpuRoot = cpuRoot;
        this.mainHandler = mainHandler;
    }

    /** Starts the background sampling thread (non-blocking; first sample runs off the main thread). */
    void start() {
        if (started || destroyed) return;
        started = true;
        samplingEnabled = true;
        workerThread = new HandlerThread("ThermalMonitor", Process.THREAD_PRIORITY_BACKGROUND);
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper());
        workerHandler.postDelayed(sampleTask, STARTUP_DELAY_MS);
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
        destroyed = true;
        samplingEnabled = false;
        Handler wh = workerHandler;
        if (wh != null) wh.removeCallbacksAndMessages(null);
        mainHandler.removeCallbacks(dispatchTask);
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
        if (latest.hasAnyTemp()) {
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
            return new Sample(dbg, gpu, ddr, peakTempC(dbg, gpu, ddr), curKhz, capKhz, maxKhz, pct, nowMs);
        }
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
        int pct = computeThrottlePercent(maxScaling, maxInfo);
        return new Sample(cpu, gpu, ddr, peak, maxCur, maxScaling, maxInfo, pct, nowMs);
    }

    /** Single synchronous read from arbitrary sysfs root directories (for unit tests). */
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
        int pct = computeThrottlePercent(maxScaling, maxInfo);
        return new Sample(cpu, gpu, ddr, peak, maxCur, maxScaling, maxInfo, pct, uptimeMs);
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
