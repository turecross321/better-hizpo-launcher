package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextPaint;
import android.util.LruCache;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Two-tier radio station thumbnail pipeline:
 * <ul>
 *   <li><b>Tier 1 (synchronous, 100% offline):</b> {@link RadioLogoCatalog} matching + crisp
 *       {@code 96×96} opaque {@code ARGB_8888} brand/monogram/frequency plates.</li>
 *   <li><b>Tier 2 (async on {@code RadioLogoIO}):</b> Persistent {@code 4 MB} disk cache in
 *       {@code filesDir/radio_logos/} + optional enrichment from Sveriges Radio and Radio Browser
 *       strictly gated on validated internet Wi-Fi (never runs over Android Auto hotspot).</li>
 * </ul>
 */
final class RadioLogoStore {
    static final int SIZE_PX = 96; // matches NowPlaying.ART_PX
    static final float CORNER_R = 22f; // pre-baked rounded corners (~22.9%) for shader-free drawBitmap blits
    static final String ART_PREFIX = "radio\u0001";

    private static final int RAM_LIMIT_BYTES = 2 * 1024 * 1024;
    private static final long DISK_LIMIT_BYTES = 4L * 1024 * 1024;
    private static final long DISK_TRIM_TARGET = 3L * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 512 * 1024;
    private static final int MIN_IMAGE_SIDE = 32;
    private static final float MAX_ASPECT_RATIO = 2.5f;
    private static final int MAX_CONSECUTIVE_FAILS = 3;
    private static final long BACKOFF_MS = 30_000L;
    private static final long MISS_TTL_MS = 7L * 24 * 3600 * 1000L;
    private static final long REFRESH_TTL_MS = 90L * 24 * 3600 * 1000L;
    private static final long SR_CATALOG_TTL_MS = 30L * 24 * 3600 * 1000L;
    private static final long SWEEP_FETCH_PACE_MS = 400L;
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 6000;
    private static final int MAX_REDIRECTS = 2;
    private static final String USER_AGENT = "206HomeLauncher/0.1 (Peugeot206)";
    private static final String DIR_NAME = "radio_logos";
    private static final String INDEX_NAME = "index.json";
    private static final String SR_CACHE_NAME = "sr_channels.json";
    private static final String SR_API_URL = "https://api.sr.se/api/v2/channels?format=json&pagination=false";
    private static final String[] RB_MIRRORS = {
            "https://de1.api.radio-browser.info",
            "https://fi1.api.radio-browser.info",
            "https://nl1.api.radio-browser.info"
    };

    private static final Gson GSON = new Gson();
    private static final Type INDEX_TYPE = new TypeToken<Map<String, IndexEntry>>() { }.getType();

    static final class LogoResult {
        final Bitmap bitmap;
        final String cacheKey;
        final int tier;
        final String artKey;

        LogoResult(Bitmap bitmap, String cacheKey, int tier) {
            this.bitmap = bitmap;
            this.cacheKey = cacheKey;
            this.tier = tier;
            this.artKey = ART_PREFIX + cacheKey + "\u0001" + (tier == 2 ? "t2" : "t1");
        }
    }

    static final class IndexEntry {
        String file = "";
        int tier;
        String source = "";
        long fetchedAtMs;
        String status = ""; // "ok" or "miss"
    }

    private static final class SrChannel {
        final int id;
        final String name;
        final String imageUrl;

        SrChannel(int id, String name, String imageUrl) {
            this.id = id;
            this.name = name;
            this.imageUrl = imageUrl;
        }
    }

    private static volatile RadioLogoStore shared;

    static RadioLogoStore shared(Context context) {
        if (shared == null) {
            synchronized (RadioLogoStore.class) {
                if (shared == null) {
                    Context app = context != null ? context.getApplicationContext() : null;
                    if (app == null) app = context;
                    shared = new RadioLogoStore(app);
                }
            }
        }
        return shared;
    }

    /** Looks up a cached bitmap for a {@code "radio\u0001<key>\u0001t1|t2"} key without allocating. */
    static Bitmap getCachedForArtKey(String artKey) {
        if (artKey == null || !artKey.startsWith(ART_PREFIX)) return null;
        int first = ART_PREFIX.length();
        int second = artKey.indexOf('\u0001', first);
        if (second <= first) return null;
        String cacheKey = artKey.substring(first, second);
        RadioLogoStore store = shared;
        return store != null ? store.getRamBitmap(cacheKey) : null;
    }

    /** True only when an active Wi-Fi network has validated internet (never on AA hotspot). */
    static boolean isOnlineWifi(Context context) {
        if (context == null) return false;
        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active != null && hasValidatedWifi(cm.getNetworkCapabilities(active))) {
                return true;
            }
            for (Network net : cm.getAllNetworks()) {
                if (hasValidatedWifi(cm.getNetworkCapabilities(net))) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private static boolean hasValidatedWifi(NetworkCapabilities nc) {
        return nc != null
                && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    private final Context app;
    private final File dir;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    private final Object ramLock = new Object();
    private final LruCache<String, Bitmap> ram = new LruCache<String, Bitmap>(RAM_LIMIT_BYTES) {
        @Override protected int sizeOf(String key, Bitmap bmp) {
            return Math.max(1, bmp.getByteCount());
        }
        // Never recycle() on eviction: views hold BitmapShader refs until their next update.
    };
    private final Map<String, Integer> ramTiers = new HashMap<>();

    private final Object stateLock = new Object();
    private final Set<String> inFlight = new HashSet<>();
    private final Set<String> tier1InFlight = new HashSet<>();
    private final Set<String> diskChecked = new HashSet<>();
    private final Set<String> netAttempted = new HashSet<>();
    private final Object notifyLock = new Object();
    private boolean notifyPending;

    private final Object diskLock = new Object();
    private final Map<String, IndexEntry> index = new HashMap<>();
    private boolean indexLoaded;
    private List<SrChannel> srChannels;
    private long srChannelsLoadedAtMs;

    private final Object netLock = new Object();
    private volatile boolean onlineWifi;
    private volatile long netBackoffUntilMs;
    private int consecutiveFails;
    private int rbMirrorIdx;
    private boolean sweepScheduled;

    private final Object renderLock = new Object();
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint badgePrimaryP = Ui.text(Ui.BOLD, 34f);
    private final TextPaint badgeSubP = Ui.text(Ui.MEDIUM, 13f);

    private volatile double lastLat = Double.NaN, lastLon = Double.NaN;

    private RadioLogoStore(Context appContext) {
        this.app = appContext;
        File files = appContext != null ? appContext.getFilesDir() : null;
        this.dir = files != null ? new File(files, DIR_NAME) : null;
        this.io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                r.run();
            }, "RadioLogoIO");
            t.setDaemon(true);
            return t;
        });

        badgePrimaryP.setTextAlign(Paint.Align.CENTER);
        badgeSubP.setTextAlign(Paint.Align.CENTER);

        io.execute(() -> {
            prewarmFromDisk();
            registerObservers();
        });
    }

    void addListener(Runnable r) {
        if (r != null) listeners.addIfAbsent(r);
    }

    void removeListener(Runnable r) {
        listeners.remove(r);
    }

    /** Cached validated Wi-Fi state (updated on background observers; zero main-thread IPC). */
    boolean isOnlineWifi() {
        return onlineWifi;
    }

    /**
     * True when validated Wi-Fi is unavailable and at least one named FM station still lacks
     * a cached Tier 2 channel icon on disk/RAM. Zero main-thread I/O or IPC.
     */
    boolean needsWifiForIcons(List<RadioStationStore.Station> fmStations) {
        if (onlineWifi || fmStations == null || fmStations.isEmpty()) return false;
        boolean idxReady;
        synchronized (diskLock) {
            idxReady = indexLoaded;
        }
        for (int i = 0; i < fmStations.size(); i++) {
            RadioStationStore.Station s = fmStations.get(i);
            if (s == null || s.am() || !s.named()) continue;
            String key = RadioLogoCatalog.stationKey(false, s.freq, s.name);
            if (key == null || !key.startsWith("n:")) continue;
            LogoResult ramRes = getFromRam(key);
            boolean hasRamTier2 = ramRes != null && ramRes.tier >= 2;
            IndexEntry e = null;
            if (!hasRamTier2 && idxReady) {
                synchronized (diskLock) {
                    e = index.get(key);
                }
            }
            if (isNamedIconUncached(onlineWifi, key, hasRamTier2, idxReady, e)) {
                return true;
            }
        }
        return false;
    }

    static boolean isNamedIconUncached(boolean onlineWifi, String stationKey, boolean hasRamTier2,
                                       boolean indexLoaded, IndexEntry entry) {
        if (onlineWifi || stationKey == null || !stationKey.startsWith("n:")) return false;
        if (hasRamTier2) return false;
        if (indexLoaded && entry != null && ("ok".equals(entry.status) || "miss".equals(entry.status))) {
            return false;
        }
        return true;
    }

    void setLocationHint(double lat, double lon) {
        lastLat = lat;
        lastLon = lon;
    }

    /**
     * Resolves a station thumbnail synchronously on the calling thread (zero I/O):
     * returns a cached Tier 2 logo, a cached Tier 1 badge, or renders a fresh Tier 1 badge.
     * Named FM stations also enqueue a background disk/network check once per session.
     */
    LogoResult resolveNow(boolean am, int freq, String ps) {
        String key = RadioLogoCatalog.stationKey(am, freq, ps);
        if (key == null) return null;

        LogoResult cached = getFromRam(key);
        if (cached != null) {
            if (cached.tier == 1 && key.startsWith("n:")) {
                maybeEnqueueTier2(key, ps);
            }
            return cached;
        }

        Bitmap t1 = renderTier1(am, freq, ps, key);
        if (t1 == null) return null;
        putInRam(key, t1, 1);

        if (key.startsWith("n:")) {
            maybeEnqueueTier2(key, ps);
        }
        return new LogoResult(t1, key, 1);
    }

    /**
     * Non-blocking lookup for UI lists/cards: returns a RAM-cached logo immediately with zero
     * bitmap rendering or lock contention, or enqueues disk/Tier 1 preparation on {@code RadioLogoIO}
     * and notifies listeners when ready.
     */
    LogoResult resolveOrEnqueue(boolean am, int freq, String ps) {
        String key = RadioLogoCatalog.stationKey(am, freq, ps);
        if (key == null) return null;

        LogoResult cached = getFromRam(key);
        if (cached != null) {
            if (cached.tier == 1 && key.startsWith("n:")) {
                maybeEnqueueTier2(key, ps);
            }
            return cached;
        }

        synchronized (stateLock) {
            if (!tier1InFlight.add(key)) return null;
        }
        final String psCopy = ps == null ? "" : ps;
        io.execute(() -> prepareLogoAsync(am, freq, psCopy, key));
        return null;
    }

    private void prepareLogoAsync(boolean am, int freq, String ps, String key) {
        try {
            if (getFromRam(key) == null) {
                if (key.startsWith("n:") && dir != null) {
                    ensureIndexLoaded();
                    Bitmap diskBmp = loadValidDiskPng(key);
                    synchronized (stateLock) {
                        diskChecked.add(key);
                    }
                    if (diskBmp != null) {
                        putInRam(key, diskBmp, 2);
                        notifyListenersMain();
                        return;
                    }
                }
                Bitmap t1 = renderTier1(am, freq, ps, key);
                if (t1 != null && getFromRam(key) == null) {
                    putInRam(key, t1, 1);
                    notifyListenersMain();
                }
            }
            if (key.startsWith("n:")) {
                maybeEnqueueTier2(key, ps);
            }
        } finally {
            synchronized (stateLock) {
                tier1InFlight.remove(key);
            }
        }
    }

    private Bitmap getRamBitmap(String key) {
        synchronized (ramLock) {
            return ram.get(key);
        }
    }

    private LogoResult getFromRam(String key) {
        synchronized (ramLock) {
            Bitmap b = ram.get(key);
            if (b == null) return null;
            Integer t = ramTiers.get(key);
            int tier = t != null ? t : 1;
            return new LogoResult(b, key, tier);
        }
    }

    private void putInRam(String key, Bitmap bmp, int tier) {
        synchronized (ramLock) {
            ramTiers.put(key, tier);
            ram.put(key, bmp);
        }
    }

    private void maybeEnqueueTier2(String key, String ps) {
        if (dir == null) return;
        boolean online = onlineWifi;
        synchronized (stateLock) {
            if (inFlight.contains(key)) return;
            if (diskChecked.contains(key) && (!online || netAttempted.contains(key))) return;
            inFlight.add(key);
        }
        final String psCopy = ps == null ? "" : ps;
        io.execute(() -> loadOrFetchStation(key, psCopy, false));
    }

    private void registerObservers() {
        if (app == null) return;
        try {
            RadioStationStore.shared(app).addListener(() -> {
                if (onlineWifi) scheduleSweep();
            });
        } catch (RuntimeException ignored) {
        }
        try {
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            if (cm != null) {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        .build();
                cm.registerNetworkCallback(req, new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) {
                        boolean changed = !onlineWifi;
                        onlineWifi = true;
                        onValidatedWifiUp();
                        if (changed) notifyListenersMain();
                    }

                    @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
                        boolean valid = hasValidatedWifi(nc);
                        boolean changed = onlineWifi != valid;
                        onlineWifi = valid;
                        if (valid) onValidatedWifiUp();
                        if (changed) notifyListenersMain();
                    }

                    @Override public void onLost(Network network) {
                        boolean valid = isOnlineWifi(app);
                        boolean changed = onlineWifi != valid;
                        onlineWifi = valid;
                        if (changed) notifyListenersMain();
                    }
                });
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void onValidatedWifiUp() {
        synchronized (stateLock) {
            netAttempted.clear();
        }
        synchronized (netLock) {
            netBackoffUntilMs = 0L;
            consecutiveFails = 0;
        }
        scheduleSweep();
    }

    private void scheduleSweep() {
        synchronized (netLock) {
            if (sweepScheduled) return;
            sweepScheduled = true;
        }
        io.execute(this::runEnrichmentSweep);
    }

    private void prewarmFromDisk() {
        if (dir == null || app == null) return;
        ensureIndexLoaded();
        trimDiskIfNeeded();
        List<RadioStationStore.Station> fmStations;
        try {
            fmStations = RadioStationStore.shared(app).list(false, false);
        } catch (RuntimeException e) {
            return;
        }
        boolean online = isOnlineWifi(app);
        onlineWifi = online;
        boolean anyAdded = false;
        for (RadioStationStore.Station s : fmStations) {
            if (s == null || s.am() || !s.named()) continue;
            String key = RadioLogoCatalog.stationKey(false, s.freq, s.name);
            if (key == null || !key.startsWith("n:")) continue;
            if (getFromRam(key) != null) continue;
            Bitmap diskBmp = loadValidDiskPng(key);
            if (diskBmp != null) {
                putInRam(key, diskBmp, 2);
                synchronized (stateLock) {
                    diskChecked.add(key);
                }
                anyAdded = true;
            } else {
                Bitmap t1 = renderTier1(false, s.freq, s.name, key);
                if (t1 != null && getFromRam(key) == null) {
                    putInRam(key, t1, 1);
                    anyAdded = true;
                }
            }
        }
        if (anyAdded || !online) notifyListenersMain();
        if (online) scheduleSweep();
    }

    private void runEnrichmentSweep() {
        try {
            if (dir == null || app == null || !isOnlineWifi(app)) return;
            ensureIndexLoaded();
            List<RadioStationStore.Station> fm = RadioStationStore.deduplicateByQuality(
                    RadioStationStore.shared(app).list(false, false));
            boolean fetchedNet = false;
            for (RadioStationStore.Station s : fm) {
                if (!isOnlineWifi(app)) break;
                if (SystemClock.uptimeMillis() < netBackoffUntilMs) break;
                if (s == null || s.am() || !s.named()) continue;
                String key = RadioLogoCatalog.stationKey(false, s.freq, s.name);
                if (key == null || !key.startsWith("n:")) continue;
                if (fetchedNet) {
                    try { Thread.sleep(SWEEP_FETCH_PACE_MS); } catch (InterruptedException ignored) { break; }
                }
                synchronized (stateLock) {
                    if (inFlight.contains(key) || netAttempted.contains(key)) continue;
                    inFlight.add(key);
                }
                fetchedNet |= loadOrFetchStation(key, s.name, true);
            }
        } finally {
            synchronized (netLock) {
                sweepScheduled = false;
            }
        }
    }

    /** Returns true if a network HTTP call was actually performed. */
    private boolean loadOrFetchStation(String key, String ps, boolean fromSweep) {
        boolean performedNet = false;
        boolean upgraded = false;
        try {
            ensureIndexLoaded();
            long now = System.currentTimeMillis();
            IndexEntry entry;
            synchronized (diskLock) {
                entry = index.get(key);
            }

            // 1. Check persistent disk PNG first (100% offline)
            Bitmap diskBmp = loadValidDiskPng(key);
            synchronized (stateLock) {
                diskChecked.add(key);
            }
            if (diskBmp != null) {
                LogoResult existing = getFromRam(key);
                if (existing == null || existing.tier < 2) {
                    putInRam(key, diskBmp, 2);
                    upgraded = true;
                }
                boolean needsRefresh = entry != null && "ok".equals(entry.status)
                        && (now - entry.fetchedAtMs) >= REFRESH_TTL_MS;
                if (!needsRefresh) {
                    return false;
                }
            }

            // 2. Network enrichment only when validated Wi-Fi is active
            if (!isOnlineWifi(app) || SystemClock.uptimeMillis() < netBackoffUntilMs) {
                return false;
            }
            if (entry != null && "miss".equals(entry.status) && (now - entry.fetchedAtMs) < MISS_TTL_MS) {
                synchronized (stateLock) {
                    netAttempted.add(key);
                }
                return false;
            }

            synchronized (stateLock) {
                netAttempted.add(key);
            }
            performedNet = true;

            String ck = key.substring(2); // strip "n:"
            String effectivePs = (ps != null && !ps.isEmpty()) ? ps : ck;
            RadioLogoCatalog.BrandSpec spec = RadioLogoCatalog.match(effectivePs, lastLat, lastLon);

            FetchOutcome outcome;
            if (spec != null && spec.provider == RadioLogoCatalog.Provider.SR_API) {
                outcome = fetchFromSrApi(spec, effectivePs);
            } else {
                outcome = fetchFromRadioBrowser(spec, effectivePs);
            }

            if (outcome.bitmap != null) {
                String fileName = saveDiskPng(key, outcome.bitmap);
                if (fileName != null) {
                    IndexEntry next = new IndexEntry();
                    next.file = fileName;
                    next.tier = 2;
                    next.source = outcome.source;
                    next.fetchedAtMs = System.currentTimeMillis();
                    next.status = "ok";
                    synchronized (diskLock) {
                        index.put(key, next);
                    }
                    saveIndex();
                    trimDiskIfNeeded();
                }
                Bitmap rounded = Ui.roundCorners(outcome.bitmap, CORNER_R);
                if (rounded != null) {
                    putInRam(key, rounded, 2);
                    upgraded = true;
                }
            } else if (outcome.definitiveMiss && diskBmp == null) {
                IndexEntry miss = new IndexEntry();
                miss.file = "";
                miss.tier = 1;
                miss.source = outcome.source;
                miss.fetchedAtMs = System.currentTimeMillis();
                miss.status = "miss";
                synchronized (diskLock) {
                    index.put(key, miss);
                }
                saveIndex();
            }
        } catch (RuntimeException ignored) {
        } finally {
            synchronized (stateLock) {
                inFlight.remove(key);
            }
            if (upgraded) notifyListenersMain();
        }
        return performedNet;
    }

    private void notifyListenersMain() {
        synchronized (notifyLock) {
            if (notifyPending) return;
            notifyPending = true;
        }
        main.post(() -> {
            synchronized (notifyLock) {
                notifyPending = false;
            }
            for (Runnable r : listeners) {
                r.run();
            }
        });
    }

    // ---------------------------------------------------------------------------------------------
    // Tier 1 Vector Badge Renderer (96x96 ARGB_8888)

    private Bitmap renderTier1(boolean am, int freq, String ps, String key) {
        synchronized (renderLock) {
            Bitmap out = Bitmap.createBitmap(SIZE_PX, SIZE_PX, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            if (am) {
                drawFrequencyPlate(c, RadioLogoCatalog.BRONZE_TOP, RadioLogoCatalog.BRONZE_BOTTOM,
                        RadioLogoCatalog.formatPlateFreq(true, freq), "kHz");
                return Ui.roundCorners(out, CORNER_R);
            }
            if (key.startsWith("f:")) {
                drawFrequencyPlate(c, RadioLogoCatalog.SLATE_TOP, RadioLogoCatalog.SLATE_BOTTOM,
                        RadioLogoCatalog.formatPlateFreq(false, freq), "MHz");
                return Ui.roundCorners(out, CORNER_R);
            }

            String ck = key.startsWith("n:") ? key.substring(2) : RadioStationStore.channelKey(ps);
            RadioLogoCatalog.BrandSpec spec = RadioLogoCatalog.match(ps != null && !ps.isEmpty() ? ps : ck, lastLat, lastLon);
            if (spec != null) {
                drawBrandBadge(c, spec);
            } else {
                int base = RadioLogoCatalog.unknownColor(ck);
                int top = Ui.lerpColor(base, 0xFFFFFFFF, 0.06f);
                int bottom = Ui.lerpColor(base, 0xFF000000, 0.14f);
                String mono = RadioLogoCatalog.unknownMonogram(ps != null && !ps.isEmpty() ? ps : ck);
                if (mono.isEmpty()) mono = "?";
                drawUnknownBadge(c, top, bottom, mono);
            }
            return Ui.roundCorners(out, CORNER_R);
        }
    }

    private void drawBrandBadge(Canvas c, RadioLogoCatalog.BrandSpec spec) {
        drawPlateBackground(c, spec.bgTop, spec.bgBottom, spec.accentStripe);
        float maxW = 84f;
        boolean hasStripe = spec.accentStripe != 0;

        if (spec.subLabel.isEmpty()) {
            float cy = hasStripe ? 45f : 48f;
            float size = fitPrimarySize(spec.primaryLabel, maxW);
            badgePrimaryP.setFontFeatureSettings(null);
            badgePrimaryP.setColor(spec.fgColor);
            badgePrimaryP.setTextSize(size);
            Paint.FontMetrics fm = badgePrimaryP.getFontMetrics();
            c.drawText(spec.primaryLabel, 48f, cy - (fm.ascent + fm.descent) / 2f, badgePrimaryP);
        } else {
            float primaryCy = hasStripe ? 36f : 38f;
            float subCy = hasStripe ? 64f : 67f;
            float pSize = spec.primaryLabel.length() <= 2 ? 36f : spec.primaryLabel.length() <= 4 ? 28f : 22f;
            pSize = fitSizeToWidth(badgePrimaryP, spec.primaryLabel, pSize, maxW);
            badgePrimaryP.setFontFeatureSettings(null);
            badgePrimaryP.setColor(spec.fgColor);
            badgePrimaryP.setTextSize(pSize);
            Paint.FontMetrics pfm = badgePrimaryP.getFontMetrics();
            c.drawText(spec.primaryLabel, 48f, primaryCy - (pfm.ascent + pfm.descent) / 2f, badgePrimaryP);

            float sSize = fitSizeToWidth(badgeSubP, spec.subLabel, 13f, maxW);
            badgeSubP.setColor(Theme.alpha(spec.fgColor, 0.84f));
            badgeSubP.setTextSize(sSize);
            Paint.FontMetrics sfm = badgeSubP.getFontMetrics();
            c.drawText(spec.subLabel, 48f, subCy - (sfm.ascent + sfm.descent) / 2f, badgeSubP);
        }
    }

    private void drawUnknownBadge(Canvas c, int top, int bottom, String mono) {
        drawPlateBackground(c, top, bottom, 0);
        float size = fitPrimarySize(mono, 84f);
        badgePrimaryP.setFontFeatureSettings(null);
        badgePrimaryP.setColor(0xFFFFFFFF);
        badgePrimaryP.setTextSize(size);
        Paint.FontMetrics pfm = badgePrimaryP.getFontMetrics();
        c.drawText(mono, 48f, 40f - (pfm.ascent + pfm.descent) / 2f, badgePrimaryP);

        badgeSubP.setColor(0xB8FFFFFF); // 72% white
        badgeSubP.setTextSize(12f);
        Paint.FontMetrics sfm = badgeSubP.getFontMetrics();
        c.drawText("FM", 48f, 69f - (sfm.ascent + sfm.descent) / 2f, badgeSubP);
    }

    private void drawFrequencyPlate(Canvas c, int top, int bottom, String digits, String unit) {
        drawPlateBackground(c, top, bottom, 0);
        badgePrimaryP.setFontFeatureSettings("tnum");
        badgePrimaryP.setColor(0xFFFFFFFF);
        float size = fitSizeToWidth(badgePrimaryP, digits, 28f, 84f);
        badgePrimaryP.setTextSize(size);
        Paint.FontMetrics pfm = badgePrimaryP.getFontMetrics();
        c.drawText(digits, 48f, 40f - (pfm.ascent + pfm.descent) / 2f, badgePrimaryP);

        badgeSubP.setColor(0xB3FFFFFF); // 70% white
        badgeSubP.setTextSize(13f);
        Paint.FontMetrics sfm = badgeSubP.getFontMetrics();
        c.drawText(unit, 48f, 68f - (sfm.ascent + sfm.descent) / 2f, badgeSubP);
    }

    private void drawPlateBackground(Canvas c, int top, int bottom, int accentStripe) {
        badgePaint.setStyle(Paint.Style.FILL);
        badgePaint.setShader(new LinearGradient(0f, 0f, 0f, SIZE_PX, top, bottom, Shader.TileMode.CLAMP));
        c.drawRect(0f, 0f, SIZE_PX, SIZE_PX, badgePaint);
        badgePaint.setShader(null);
        if (accentStripe != 0) {
            badgePaint.setColor(accentStripe);
            c.drawRect(0f, SIZE_PX - 6f, SIZE_PX, SIZE_PX, badgePaint);
        }
    }

    private float fitPrimarySize(String text, float maxW) {
        int len = text.length();
        float start = len <= 3 ? 34f : len == 4 ? 26f : 20f;
        return fitSizeToWidth(badgePrimaryP, text, start, maxW);
    }

    private static float fitSizeToWidth(TextPaint tp, String text, float startSize, float maxW) {
        float sz = startSize;
        tp.setTextSize(sz);
        float w = tp.measureText(text);
        if (w > maxW && w > 0f) {
            sz = Math.max(10f, sz * (maxW / w));
        }
        return sz;
    }

    // ---------------------------------------------------------------------------------------------
    // Tier 2 Networking & Luminance-Aware Compositing

    private static final class FetchOutcome {
        final Bitmap bitmap;
        final String source;
        final boolean definitiveMiss;

        FetchOutcome(Bitmap bitmap, String source, boolean definitiveMiss) {
            this.bitmap = bitmap;
            this.source = source;
            this.definitiveMiss = definitiveMiss;
        }
    }

    private FetchOutcome fetchFromSrApi(RadioLogoCatalog.BrandSpec spec, String ps) {
        List<SrChannel> channels = loadOrFetchSrChannels();
        if (channels == null || channels.isEmpty()) {
            return new FetchOutcome(null, "sr", false);
        }

        SrChannel matched = null;
        if (spec.srChannelId > 0) {
            for (SrChannel ch : channels) {
                if (ch.id == spec.srChannelId) {
                    matched = ch;
                    break;
                }
            }
        }
        if (matched == null) {
            for (SrChannel ch : channels) {
                if (RadioLogoCatalog.matchSrChannelName(ps, ch.name)) {
                    matched = ch;
                    break;
                }
            }
        }
        if (matched == null) {
            for (SrChannel ch : channels) {
                if ("P4".equalsIgnoreCase(ch.name.trim())) {
                    matched = ch;
                    break;
                }
            }
        }
        if (matched == null) {
            for (SrChannel ch : channels) {
                if (ch.name.toUpperCase(Locale.ROOT).startsWith("P4 ")) {
                    matched = ch;
                    break;
                }
            }
        }
        if (matched == null || matched.imageUrl.isEmpty()) {
            return new FetchOutcome(null, "sr", true);
        }
        Bitmap bmp = downloadAndComposite(matched.imageUrl, spec);
        return new FetchOutcome(bmp, "sr", false);
    }

    private List<SrChannel> loadOrFetchSrChannels() {
        long now = System.currentTimeMillis();
        synchronized (diskLock) {
            if (srChannels != null && (now - srChannelsLoadedAtMs) < SR_CATALOG_TTL_MS) {
                return srChannels;
            }
        }
        File cacheFile = new File(dir, SR_CACHE_NAME);
        if (cacheFile.isFile() && (now - cacheFile.lastModified()) < SR_CATALOG_TTL_MS) {
            String raw = readTextFile(cacheFile);
            List<SrChannel> parsed = parseSrChannels(raw);
            if (!parsed.isEmpty()) {
                synchronized (diskLock) {
                    srChannels = parsed;
                    srChannelsLoadedAtMs = now;
                }
                return parsed;
            }
        }
        HttpResult res = httpGet(SR_API_URL, MAX_IMAGE_BYTES, false);
        if (res.bytes != null) {
            String raw = new String(res.bytes, StandardCharsets.UTF_8);
            List<SrChannel> parsed = parseSrChannels(raw);
            if (!parsed.isEmpty()) {
                writeAtomic(cacheFile, res.bytes);
                synchronized (diskLock) {
                    srChannels = parsed;
                    srChannelsLoadedAtMs = now;
                }
                return parsed;
            }
        }
        // Fallback to stale sr_channels.json if fetch failed
        if (cacheFile.isFile()) {
            List<SrChannel> parsed = parseSrChannels(readTextFile(cacheFile));
            if (!parsed.isEmpty()) return parsed;
        }
        return Collections.emptyList();
    }

    static List<SrChannel> parseSrChannels(String json) {
        if (json == null || json.isEmpty()) return Collections.emptyList();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray arr = root.optJSONArray("channels");
            if (arr == null) return Collections.emptyList();
            List<SrChannel> out = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                int id = o.optInt("id", 0);
                String name = o.optString("name", "").trim();
                String tmpl = o.optString("imagetemplate", "").trim();
                String img = o.optString("image", "").trim();
                String url = !tmpl.isEmpty()
                        ? (tmpl.contains("?") ? tmpl : tmpl + "?preset=api-default-square")
                        : img;
                String httpsUrl = RadioLogoCatalog.toHttpsUrl(url);
                if (httpsUrl != null && !name.isEmpty()) {
                    out.add(new SrChannel(id, name, httpsUrl));
                }
            }
            return out;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private FetchOutcome fetchFromRadioBrowser(RadioLogoCatalog.BrandSpec spec, String ps) {
        boolean isCataloged = spec != null;
        String query = isCataloged ? spec.apiQuery : ps.trim();
        if (query.isEmpty()) return new FetchOutcome(null, "radiobrowser", true);
        String cc = isCataloged ? RadioLogoCatalog.apiCountryFor(spec, ps, lastLat, lastLon) : "";

        String encodedQuery;
        try {
            encodedQuery = URLEncoder.encode(query, "UTF-8");
        } catch (Exception e) {
            return new FetchOutcome(null, "radiobrowser", true);
        }

        String path = "/json/stations/search?name=" + encodedQuery
                + (cc != null && !cc.isEmpty() ? "&countrycode=" + cc : "")
                + "&hidebroken=true&order=votes&reverse=true&limit=8";

        byte[] body = null;
        int startIdx;
        synchronized (netLock) {
            startIdx = rbMirrorIdx;
        }
        for (int attempt = 0; attempt < RB_MIRRORS.length; attempt++) {
            if (SystemClock.uptimeMillis() < netBackoffUntilMs) break;
            int idx = (startIdx + attempt) % RB_MIRRORS.length;
            HttpResult res = httpGet(RB_MIRRORS[idx] + path, MAX_IMAGE_BYTES, false);
            if (res.bytes != null) {
                body = res.bytes;
                synchronized (netLock) {
                    rbMirrorIdx = idx;
                }
                break;
            }
            synchronized (netLock) {
                rbMirrorIdx = (idx + 1) % RB_MIRRORS.length;
            }
        }
        if (body == null) {
            return new FetchOutcome(null, "radiobrowser", false);
        }

        try {
            JSONArray arr = new JSONArray(new String(body, StandardCharsets.UTF_8));
            int limit = Math.min(8, arr.length());
            for (int i = 0; i < limit; i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String name = obj.optString("name", "").trim();
                String favicon = obj.optString("favicon", "").trim();
                int votes = obj.optInt("votes", 0);
                if (RadioLogoCatalog.isUnsupportedImageUrl(favicon)) continue;
                String httpsUrl = RadioLogoCatalog.toHttpsUrl(favicon);
                if (httpsUrl == null) continue;
                if (!RadioLogoCatalog.acceptRadioBrowserCandidate(ps, name, votes, isCataloged)) continue;

                Bitmap bmp = downloadAndComposite(httpsUrl, spec);
                if (bmp != null) {
                    return new FetchOutcome(bmp, "radiobrowser", false);
                }
            }
            return new FetchOutcome(null, "radiobrowser", true);
        } catch (Exception e) {
            return new FetchOutcome(null, "radiobrowser", false);
        }
    }

    private Bitmap downloadAndComposite(String url, RadioLogoCatalog.BrandSpec spec) {
        HttpResult res = httpGet(url, MAX_IMAGE_BYTES, true);
        if (res.bytes == null || res.bytes.length == 0) return null;
        return decodeAndComposite(res.bytes, spec);
    }

    static Bitmap decodeAndComposite(byte[] bytes, RadioLogoCatalog.BrandSpec spec) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        int w = opts.outWidth, h = opts.outHeight;
        if (w <= 0 || h <= 0) return null;
        int minSide = Math.min(w, h);
        int maxSide = Math.max(w, h);
        if (minSide < MIN_IMAGE_SIDE) return null;
        if (maxSide / (float) minSide > MAX_ASPECT_RATIO) return null;

        int sample = 1;
        while ((minSide / (sample * 2)) >= SIZE_PX && (maxSide / sample) > 384) {
            sample *= 2;
        }
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (decoded == null) return null;
        try {
            return compositeToSquare(decoded, spec);
        } finally {
            decoded.recycle();
        }
    }

    static Bitmap compositeToSquare(Bitmap src, RadioLogoCatalog.BrandSpec spec) {
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 0 || h <= 0) return null;

        int transparentCount = 0;
        int opaqueCount = 0;
        float lumaSum = 0f;
        for (int yi = 0; yi < 12; yi++) {
            int y = Math.min(h - 1, Math.max(0, (int) ((yi + 0.5f) * h / 12f)));
            for (int xi = 0; xi < 12; xi++) {
                int x = Math.min(w - 1, Math.max(0, (int) ((xi + 0.5f) * w / 12f)));
                int px = src.getPixel(x, y);
                int a = Color.alpha(px);
                if (a < 200) {
                    transparentCount++;
                } else {
                    opaqueCount++;
                    lumaSum += (0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)) / 255f;
                }
            }
        }
        float transparentFrac = transparentCount / 144f;
        float avgLuma = opaqueCount > 0 ? (lumaSum / opaqueCount) : 0.5f;
        float ratio = Math.max(w, h) / (float) Math.min(w, h);

        Bitmap out = Bitmap.createBitmap(SIZE_PX, SIZE_PX, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

        if (transparentFrac < 0.05f && ratio <= 1.25f) {
            // Opaque square: centerCrop full-bleed
            int side = Math.min(w, h);
            Rect from = new Rect((w - side) / 2, (h - side) / 2, (w + side) / 2, (h + side) / 2);
            Rect to = new Rect(0, 0, SIZE_PX, SIZE_PX);
            c.drawBitmap(src, from, to, p);
        } else if (transparentFrac < 0.05f) {
            // Opaque rectangular (1.25 < ratio <= 2.5): median border color + 6px fitCenter
            c.drawColor(medianBorderColor(src));
            drawFitCenter(c, src, 6f, p);
        } else {
            // Transparent logo: luminance-aware Day/Night legible plate + 10px fitCenter
            int plate = avgLuma < 0.45f ? 0xFFF6F6F9 : (spec != null ? spec.bgTop : 0xFF1B1D22);
            c.drawColor(plate);
            drawFitCenter(c, src, 10f, p);
        }
        return Ui.freezeBitmap(out);
    }

    private static void drawFitCenter(Canvas c, Bitmap src, float pad, Paint p) {
        float box = SIZE_PX - 2f * pad;
        float scale = Math.min(box / src.getWidth(), box / src.getHeight());
        float dw = src.getWidth() * scale;
        float dh = src.getHeight() * scale;
        float left = (SIZE_PX - dw) / 2f;
        float top = (SIZE_PX - dh) / 2f;
        RectF dst = new RectF(left, top, left + dw, top + dh);
        c.drawBitmap(src, null, dst, p);
    }

    private static int medianBorderColor(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int[] samples = new int[32];
        int n = 0;
        for (int i = 0; i < 8; i++) {
            int x = Math.min(w - 1, (i * (w - 1)) / 7);
            int y = Math.min(h - 1, (i * (h - 1)) / 7);
            samples[n++] = src.getPixel(x, 0) | 0xFF000000;
            samples[n++] = src.getPixel(x, h - 1) | 0xFF000000;
            samples[n++] = src.getPixel(0, y) | 0xFF000000;
            samples[n++] = src.getPixel(w - 1, y) | 0xFF000000;
        }
        // Sort by perceived luminance and take median pixel
        Integer[] boxed = new Integer[n];
        for (int i = 0; i < n; i++) boxed[i] = samples[i];
        Arrays.sort(boxed, (a, b) -> Float.compare(luma(a), luma(b)));
        return boxed[n / 2];
    }

    private static float luma(int argb) {
        return 0.299f * Color.red(argb) + 0.587f * Color.green(argb) + 0.114f * Color.blue(argb);
    }

    private static final class HttpResult {
        final byte[] bytes;
        HttpResult(byte[] bytes) { this.bytes = bytes; }
    }

    private HttpResult httpGet(String rawUrl, int maxBytes, boolean requireImageMime) {
        String currentUrl = RadioLogoCatalog.toHttpsUrl(rawUrl);
        if (currentUrl == null) return new HttpResult(null);

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(false);
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) return new HttpResult(null);
                    URL resolved = new URL(new URL(currentUrl), loc);
                    currentUrl = RadioLogoCatalog.toHttpsUrl(resolved.toString());
                    if (currentUrl == null) return new HttpResult(null);
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    recordNetSuccess();
                    return new HttpResult(null);
                }
                if (requireImageMime) {
                    String ct = conn.getContentType();
                    if (!isAllowedImageContentType(ct)) {
                        recordNetSuccess();
                        return new HttpResult(null);
                    }
                }
                int len = conn.getContentLength();
                if (len > maxBytes) {
                    recordNetSuccess();
                    return new HttpResult(null);
                }
                try (InputStream in = conn.getInputStream();
                     ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(16384, maxBytes))) {
                    byte[] buf = new byte[8192];
                    int total = 0;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > maxBytes) {
                            recordNetSuccess();
                            return new HttpResult(null);
                        }
                        out.write(buf, 0, n);
                    }
                    recordNetSuccess();
                    return new HttpResult(out.toByteArray());
                }
            } catch (IOException | RuntimeException e) {
                recordNetFailure();
                return new HttpResult(null);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return new HttpResult(null);
    }

    static boolean isAllowedImageContentType(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("image/png")
                || lower.startsWith("image/jpeg")
                || lower.startsWith("image/webp");
    }

    private void recordNetSuccess() {
        synchronized (netLock) {
            consecutiveFails = 0;
        }
    }

    private void recordNetFailure() {
        synchronized (netLock) {
            if (++consecutiveFails >= MAX_CONSECUTIVE_FAILS) {
                netBackoffUntilMs = SystemClock.uptimeMillis() + BACKOFF_MS;
                consecutiveFails = 0;
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Persistent Disk Cache & Atomic Index

    private Bitmap loadValidDiskPng(String key) {
        if (dir == null) return null;
        File f = pngFileForKey(key);
        if (!f.isFile()) return null;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        if (bmp == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) {
            if (bmp != null) bmp.recycle();
            f.delete();
            synchronized (diskLock) {
                index.remove(key);
            }
            saveIndex();
            return null;
        }
        long now = System.currentTimeMillis();
        if (now - f.lastModified() > 3600_000L) f.setLastModified(now);
        return Ui.roundCorners(bmp, CORNER_R);
    }

    private String saveDiskPng(String key, Bitmap bmp) {
        if (dir == null || bmp == null) return null;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(8192)) {
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) return null;
            File f = pngFileForKey(key);
            if (writeAtomic(f, out.toByteArray())) return f.getName();
        } catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    private File pngFileForKey(String key) {
        return new File(dir, sha256_16(key) + ".png");
    }

    static String sha256_16(String key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest((key == null ? "" : key).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                int b = dig[i] & 0xFF;
                if (b < 16) sb.append('0');
                sb.append(Integer.toHexString(b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(RadioLogoCatalog.fnv1a(key));
        }
    }

    private void ensureIndexLoaded() {
        if (dir == null) return;
        synchronized (diskLock) {
            if (indexLoaded) return;
            indexLoaded = true;
            File f = new File(dir, INDEX_NAME);
            if (!f.isFile()) return;
            String raw = readTextFile(f);
            if (raw.isEmpty()) return;
            try {
                Map<String, IndexEntry> parsed = GSON.fromJson(raw, INDEX_TYPE);
                if (parsed != null) index.putAll(parsed);
            } catch (RuntimeException e) {
                index.clear();
            }
        }
    }

    private void saveIndex() {
        if (dir == null) return;
        String json;
        synchronized (diskLock) {
            json = GSON.toJson(index, INDEX_TYPE);
        }
        writeAtomic(new File(dir, INDEX_NAME), json.getBytes(StandardCharsets.UTF_8));
    }

    private void trimDiskIfNeeded() {
        if (dir == null) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        List<File> pngs = new ArrayList<>(files.length);
        long total = 0L;
        for (File f : files) {
            String name = f.getName();
            if (name.endsWith(".tmp")) {
                f.delete();
                continue;
            }
            if (name.endsWith(".png")) {
                pngs.add(f);
                total += f.length();
            }
        }
        if (total <= DISK_LIMIT_BYTES) return;
        Collections.sort(pngs, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        Set<String> deletedNames = new HashSet<>();
        for (File f : pngs) {
            if (total <= DISK_TRIM_TARGET) break;
            long len = f.length();
            String name = f.getName();
            if (f.delete()) {
                total -= len;
                deletedNames.add(name);
            }
        }
        if (!deletedNames.isEmpty()) {
            boolean dirty = false;
            synchronized (diskLock) {
                Iterator<Map.Entry<String, IndexEntry>> it = index.entrySet().iterator();
                while (it.hasNext()) {
                    IndexEntry e = it.next().getValue();
                    if (e != null && "ok".equals(e.status) && deletedNames.contains(e.file)) {
                        it.remove();
                        dirty = true;
                    }
                }
            }
            if (dirty) saveIndex();
        }
    }

    private static boolean writeAtomic(File dest, byte[] bytes) {
        if (dest == null || bytes == null) return false;
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        File tmp = new File(parent, dest.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        } catch (IOException | RuntimeException e) {
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            return false;
        }
        return true;
    }

    private static String readTextFile(File f) {
        if (f == null || !f.isFile()) return "";
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(65536, f.length() + 64))) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }
}
