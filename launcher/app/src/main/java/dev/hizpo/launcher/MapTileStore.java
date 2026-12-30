package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The map behind the driving view: OpenFreeMap vector tiles (OpenStreetMap data, no key), a disk cache, a road
 * graph, and the matching of Android Auto's next maneuver onto that graph. Everything here runs on two background
 * threads, never the render thread: one that reads, downloads and decodes tiles, one that builds snapshots and
 * matches. The render thread receives finished meshes.
 *
 * <p>The head unit has no SIM and, while a wireless Android Auto phone is connected, its Wi-Fi is the hotspot, so
 * <b>there is usually no internet in the car</b>. Tiles are therefore cached on disk for good (an old tile is
 * better than none) and a ring of them around the car is fetched whenever there is a connection. For somewhere
 * further away, {@code tools/map_prefetch.py} loads tiles from the computer.
 *
 * <p>Other layers (search results, closed roads, warnings, a planned route) are meant to come in through the same
 * door: they add geometry to the snapshot's mesh builder or the graph and reach the screen through
 * {@link MapStageLayer}'s extra renderables. See docs/navigation-map.md.
 */
final class MapTileStore {
    private static final String TAG = "MapTileStore";
    private static final String TILE_URL = "https://tiles.openfreemap.org/planet/latest/%d/%d/%d.pbf";
    private static final int Z = MvtDecoder.ZOOM;
    private static final long REFRESH_AFTER_MS = 45L * 24 * 3600 * 1000L;
    private static final float GRAPH_RADIUS_M = 650f;
    private static final float REBUILD_DIST_M = 100f;
    private static final long REBUILD_MIN_GAP_MS = 1500L;
    private static final int PREFETCH_RADIUS = 3;       // tiles each way, about 8 km across at 60 degrees north
    private static final long MATCH_PERIOD_MS = 250L;
    static final long CACHE_LIMIT_BYTES = 4L * 1024 * 1024 * 1024; // 4 GB (~75,000 tiles); the unit has 32 GB

    interface Listener {
        /** A new road mesh (replaces the last). On the map thread. */
        void onRoads(MapMesh roads);

        /** The road graph the new mesh was built from, for placing the car on a road. On the map thread. */
        void onGraph(Snapshot snapshot);

        /** The arrow wall and/or side-road guards to show now (null for none). Flags indicate which layer changed. On the map thread. */
        void onWall(MapMesh wall, boolean updateWall, MapMesh blockers, boolean updateBlockers, NavMatcher.GuidanceWall info);

        /** The low buildings around the car (null for none). On the map thread. */
        void onBuildings(MapMesh buildings);

        /** Road-surface navigation route highlight mesh (null for none). On the map thread. */
        default void onRoute(MapMesh route, NavMatcher.NavRoute info) {}
    }

    /** What the map thread knows about the car and the navigation, set from other threads, immutable. */
    static final class Guidance {
        final double carXm, carYm;
        final float headingDeg, accuracyM, speedMps;
        final long fixMs, headingMs, navMs, navAliveMs;
        final NavFeed.NavInfo nav;

        Guidance(double carXm, double carYm, float headingDeg, float accuracyM, float speedMps,
                 long fixMs, long headingMs, NavFeed.NavInfo nav, long navMs) {
            this(carXm, carYm, headingDeg, accuracyM, speedMps, fixMs, headingMs, nav, navMs, navMs);
        }

        Guidance(double carXm, double carYm, float headingDeg, float accuracyM, float speedMps,
                 long fixMs, long headingMs, NavFeed.NavInfo nav, long navMs, long navAliveMs) {
            this.carXm = carXm;
            this.carYm = carYm;
            this.headingDeg = headingDeg;
            this.accuracyM = accuracyM;
            this.speedMps = speedMps;
            this.fixMs = fixMs;
            this.headingMs = headingMs;
            this.nav = nav;
            this.navMs = navMs;
            this.navAliveMs = navAliveMs;
        }
    }

    /** Roads and graph around one origin. */
    static final class Snapshot {
        final double originXm, originYm, cosLat;
        final RoadGraph graph;

        Snapshot(double originXm, double originYm, double cosLat, RoadGraph graph) {
            this.originXm = originXm;
            this.originYm = originYm;
            this.cosLat = cosLat;
            this.graph = graph;
        }
    }

    private static final int MAX_OPEN_PACKS = 4;
    private static final Set<MapTileStore> LIVE_STORES = Collections.newSetFromMap(new WeakHashMap<>());

    private final File dir;
    private final File packDir;
    private final Listener listener;
    private final HandlerThread bgThread = new HandlerThread("MapMatch", Process.THREAD_PRIORITY_BACKGROUND);
    private final HandlerThread ioThread = new HandlerThread("MapTiles", Process.THREAD_PRIORITY_BACKGROUND);
    private final Handler bg, io;
    private final LruCache<Long, MvtDecoder.DecodedTile> tiles = new LruCache<>(36);
    private final Object packLock = new Object();
    private final LinkedHashMap<String, HmapPack> openPacks = new LinkedHashMap<>(8, 0.75f, true);
    private List<HmapPack.PackInfo> packIndex = new ArrayList<>();
    private final Set<Long> requested = new HashSet<>();     // bg thread only
    private final NavMatcher matcher = new NavMatcher();
    private final NavMatcher.Input matchInput = new NavMatcher.Input();
    private volatile boolean offlineOnly;
    private final Object networkLock = new Object();
    private final java.util.HashMap<Long, Long> bornMs = new java.util.HashMap<>(); // tile -> when a build first used it (bg thread)
    private static final long GROW_IN_MS = 1500L;
    volatile boolean buildingsOn = true;

    // bg thread state
    private double lat = Double.NaN, lon = Double.NaN;
    private volatile Snapshot snapshot;
    private long lastBuildMs, lastPrefetchTile = -1;
    private int builtTilesHash;
    private boolean lastBuildHadCenterTile;
    private boolean lastRoadsEmpty;
    private float lastRoadRadiusM = 320f;
    private long failedCenterKey = -1L;
    private boolean tickScheduled;
    private NavMatcher.GuidanceWall shownWall;
    private String shownWallKey = "";
    private long shownWallFreshMs, shownWallOnMs;
    private NavMatcher.NavRoute shownRoute;
    private double shownRouteSnap = Double.NaN;
    private long shownRouteFreshMs;
    private List<float[]> shownBlockers = new ArrayList<>(0);
    private double shownBlockerSnap = Double.NaN;
    private String lastReason = "";

    private volatile Guidance guidance;
    private volatile boolean stopped;
    private volatile long netBackoffUntilMs;
    private long netBackoffMs = 20_000L;
    private final Runnable retryRebuildTask = () -> {
        if (!stopped && !Double.isNaN(lat) && !Double.isNaN(lon)) onPosition(lat, lon);
    };

    MapTileStore(Context context, Listener listener) {
        this(context, listener, false);
    }

    MapTileStore(Context context, Listener listener, boolean offlineOnly) {
        this.dir = new File(context.getFilesDir(), "maptiles");
        this.packDir = new File(context.getFilesDir(), "mappacks");
        this.listener = listener;
        this.offlineOnly = offlineOnly;
        synchronized (LIVE_STORES) {
            LIVE_STORES.add(this);
        }
        bgThread.start();
        ioThread.start();
        bg = new Handler(bgThread.getLooper());
        io = new Handler(ioThread.getLooper());
        io.post(() -> {
            reloadPacksSync();
            trimCache();
        });
    }

    void setOfflineOnly(boolean offline) {
        synchronized (networkLock) { offlineOnly = offline; }
    }

    /** Count distinct missing tiles crossed by the route's projected segments. */
    int missingRouteTiles(double[][] points) {
        java.util.HashSet<Long> visited = new java.util.HashSet<>();
        int missing = 0;
        double scale = (1 << Z) / MvtDecoder.WORLD_M;
        for (int i = 0; i < points.length; i++) {
            double[] a = points[Math.max(0, i - 1)], b = points[i];
            double x0 = (MvtDecoder.lonToXm(a[1]) + MvtDecoder.WORLD_M / 2) * scale;
            double y0 = (MvtDecoder.WORLD_M / 2 - MvtDecoder.latToYm(a[0])) * scale;
            double x1 = (MvtDecoder.lonToXm(b[1]) + MvtDecoder.WORLD_M / 2) * scale;
            double y1 = (MvtDecoder.WORLD_M / 2 - MvtDecoder.latToYm(b[0])) * scale;
            int x = (int) Math.floor(x0), y = (int) Math.floor(y0);
            int endX = (int) Math.floor(x1), endY = (int) Math.floor(y1);
            double dx = x1 - x0, dy = y1 - y0;
            int sx = Double.compare(dx, 0), sy = Double.compare(dy, 0);
            double tx = sx == 0 ? Double.POSITIVE_INFINITY : ((sx > 0 ? x + 1 : x) - x0) / dx;
            double ty = sy == 0 ? Double.POSITIVE_INFINITY : ((sy > 0 ? y + 1 : y) - y0) / dy;
            double stepX = sx == 0 ? Double.POSITIVE_INFINITY : 1 / Math.abs(dx);
            double stepY = sy == 0 ? Double.POSITIVE_INFINITY : 1 / Math.abs(dy);
            while (true) {
                long key = ((long) x << 32) | (y & 0xffffffffL);
                if (visited.add(key) && !tileFile(x, y).isFile() && !isTileCoveredByPack(x, y)) missing++;
                if (x == endX && y == endY) break;
                if (tx < ty) { x += sx; tx += stepX; }
                else { y += sy; ty += stepY; }
            }
        }
        return missing;
    }

    /** Drops the oldest tiles once the cache is over its limit. Old tiles are kept otherwise: an old map beats none. */
    private void trimCache() {
        File[] files = dir.listFiles();
        if (files == null) return;
        long total = 0;
        for (File f : files) total += f.length();
        if (total <= CACHE_LIMIT_BYTES) return;
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : files) {
            if (total <= CACHE_LIMIT_BYTES * 9 / 10) break;
            total -= f.length();
            f.delete();
        }
    }

    static File tileDir(Context context) {
        return new File(context.getFilesDir(), "maptiles");
    }

    static File packDir(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), "mappacks");
    }

    /** Refreshes mounted {@code .hmap} packs and clears decoded tile RAM cache. */
    void reloadPacks() {
        if (stopped) return;
        io.post(() -> {
            reloadPacksSync();
            bg.post(() -> {
                if (stopped) return;
                tiles.evictAll();
                lastPrefetchTile = -1L;
                failedCenterKey = -1L;
                if (!Double.isNaN(lat) && !Double.isNaN(lon)) onPosition(lat, lon);
            });
        });
    }

    static void reloadAllPacks() {
        List<MapTileStore> copy;
        synchronized (LIVE_STORES) {
            copy = new ArrayList<>(LIVE_STORES);
        }
        for (MapTileStore store : copy) {
            if (store != null) store.reloadPacks();
        }
    }

    private void reloadPacksSync() {
        List<HmapPack.PackInfo> scanned = new ArrayList<>(HmapPack.listPacks(packDir));
        scanned.sort((a, b) -> {
            int cmp = Long.compare(b.buildEpochSec, a.buildEpochSec);
            return cmp != 0 ? cmp : a.regionId.compareTo(b.regionId);
        });
        synchronized (packLock) {
            closeAllPacksLocked();
            packIndex = scanned;
        }
    }

    private void closeAllPacksLocked() {
        for (HmapPack p : openPacks.values()) {
            closeQuietly(p);
        }
        openPacks.clear();
    }

    private static void closeQuietly(HmapPack p) {
        if (p == null) return;
        try {
            p.close();
        } catch (IOException ignored) {
        }
    }

    private HmapPack getOrOpenPackLocked(HmapPack.PackInfo info) {
        HmapPack pack = openPacks.get(info.regionId);
        if (pack != null) return pack;
        try {
            pack = HmapPack.open(info.file);
            if (openPacks.size() >= MAX_OPEN_PACKS) {
                Iterator<Map.Entry<String, HmapPack>> it = openPacks.entrySet().iterator();
                if (it.hasNext()) {
                    Map.Entry<String, HmapPack> eldest = it.next();
                    it.remove();
                    closeQuietly(eldest.getValue());
                }
            }
            openPacks.put(info.regionId, pack);
            return pack;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "open pack " + info.regionId + ": " + e);
            return null;
        }
    }

    private boolean isTileCoveredByPack(int tx, int ty) {
        synchronized (packLock) {
            for (int i = 0; i < packIndex.size(); i++) {
                HmapPack.PackInfo info = packIndex.get(i);
                if (tx < info.minX || tx > info.maxX || ty < info.minY || ty > info.maxY) continue;
                HmapPack pack = getOrOpenPackLocked(info);
                if (pack != null && pack.containsTile(tx, ty)) return true;
            }
            return false;
        }
    }

    private MvtDecoder.DecodedTile lookupInPacks(int tx, int ty) {
        synchronized (packLock) {
            if (packIndex.isEmpty()) return null;
            boolean coveredEmpty = false;
            for (int i = 0; i < packIndex.size(); i++) {
                HmapPack.PackInfo info = packIndex.get(i);
                if (tx < info.minX || tx > info.maxX || ty < info.minY || ty > info.maxY) continue;
                HmapPack pack = getOrOpenPackLocked(info);
                if (pack == null) continue;
                HmapPack.LookupStatus status = pack.statusOf(tx, ty);
                if (status == HmapPack.LookupStatus.HIT) {
                    try {
                        byte[] mvtBytes = pack.readTile(tx, ty);
                        if (mvtBytes != null && mvtBytes.length > 0) {
                            return MvtDecoder.decode(mvtBytes, Z, tx, ty);
                        }
                        coveredEmpty = true;
                    } catch (IOException | RuntimeException e) {
                        Log.w(TAG, "read pack tile " + tx + "/" + ty + " from " + info.regionId + ": " + e);
                    }
                } else if (status == HmapPack.LookupStatus.COVERED_EMPTY) {
                    coveredEmpty = true;
                }
            }
            if (coveredEmpty) {
                return new MvtDecoder.DecodedTile(Z, tx, ty,
                        MvtDecoder.tileCenterXm(Z, tx), MvtDecoder.tileCenterYm(Z, ty),
                        Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
            }
            return null;
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Offline cache controls for Settings (static: they work on the files, not on a running store)

    /** How much map is on disk. */
    static final class CacheInfo {
        final int tileCount;
        final long totalBytes;

        CacheInfo(int tileCount, long totalBytes) {
            this.tileCount = tileCount;
            this.totalBytes = totalBytes;
        }
    }

    interface CacheInfoListener {
        /** On the main thread. */
        void onInfo(CacheInfo info);
    }

    /** Counts the cached tiles and .hmap packs. Reads directories: call off the main thread (or use {@link #cacheInfoAsync}). */
    static CacheInfo cacheInfo(Context context) {
        File[] files = tileDir(context).listFiles();
        int count = 0;
        long bytes = 0;
        if (files != null) {
            for (File f : files) {
                if (f.getName().endsWith(".pbf")) {
                    count++;
                    bytes += f.length();
                }
            }
        }
        List<HmapPack.PackInfo> packs = HmapPack.listPacks(packDir(context));
        for (HmapPack.PackInfo p : packs) {
            count += p.tileCount;
            bytes += p.fileSizeBytes;
        }
        return new CacheInfo(count, bytes);
    }

    /** {@link #cacheInfo} on a background thread, the result delivered on the main thread. */
    static void cacheInfoAsync(Context context, CacheInfoListener listener) {
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            CacheInfo info = cacheInfo(app);
            main.post(() -> listener.onInfo(info));
        }, "MapTilesInfo");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Deletes every cached loose tile on a background thread, then runs {@code onDone} on the main thread. */
    static void clearCache(Context context, Runnable onDone) {
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            File[] files = tileDir(app).listFiles();
            if (files != null) {
                for (File f : files) {
                    String n = f.getName();
                    if (n.endsWith(".pbf") || n.endsWith(".tmp")) f.delete();
                }
            }
            if (onDone != null) main.post(onDone);
        }, "MapTilesClear");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Deletes cached tiles inside {@code [minX..maxX] x [minY..maxY]} on a background thread, then runs {@code onDone}. */
    static void deleteBox(Context context, int minX, int minY, int maxX, int maxY, Runnable onDone) {
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        final int x0 = Math.max(0, minX), y0 = Math.max(0, minY);
        final int x1 = Math.min((1 << Z) - 1, maxX), y1 = Math.min((1 << Z) - 1, maxY);
        Thread t = new Thread(() -> {
            File[] files = tileDir(app).listFiles();
            if (files != null && x0 <= x1 && y0 <= y1) {
                for (File f : files) {
                    long key = TileCoverageIndex.parseFilename(f.getName());
                    if (key >= 0L) {
                        int x = TileCoverageIndex.unpackX(key), y = TileCoverageIndex.unpackY(key);
                        if (x >= x0 && x <= x1 && y >= y0 && y <= y1) f.delete();
                    }
                }
            }
            if (onDone != null) main.post(onDone);
        }, "MapTilesDeleteBox");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Width in km of a square of {@code 2 * radiusTiles + 1} tiles at this latitude. */
    static int areaKm(double lat, int radiusTiles) {
        double tileKm = 40075.017 * Math.cos(Math.toRadians(lat)) / (1 << Z);
        return (int) Math.round((2 * radiusTiles + 1) * tileKm);
    }

    interface ProgressListener {
        /** On the main thread. {@code done} counts tiles tried so far out of the {@code total} that were missing. */
        void onProgress(int done, int total, int downloaded, int failed, boolean finished);
    }

    interface TileProgressListener {
        /** On the main thread. {@code tx}/{@code ty} are -1 on initial/final summary events. */
        void onTileProgress(int done, int total, int downloaded, int failed,
                            int tx, int ty, int bytes, boolean ok, boolean finished);
    }

    /**
     * Fetches the missing tiles of a box or square around a point, one at a time on one background thread (polite to the
     * free tile server, and the unit's CPU), nearest the centre first. Tiles already on disk are skipped; each file is
     * written to a temporary name and renamed, so a cancel or a crash never leaves half a tile. Gives up after a run of
     * failures (no internet) rather than waiting out every timeout.
     */
    static final class RegionDownload {
        static final double DEFAULT_LAT = 60.1699, DEFAULT_LON = 24.9384; // Helsinki, until the GPS has a fix
        private static final int MAX_CONSECUTIVE_FAILS = 5;
        private static volatile RegionDownload activeDownload;

        private final File dir;
        private final int minX, minY, maxX, maxY, cx, cy;
        private final ProgressListener legacyListener;
        private final List<TileProgressListener> tileListeners = new ArrayList<>();
        private final Handler main = new Handler(Looper.getMainLooper());
        private final long startedUptimeMs = SystemClock.uptimeMillis();
        private volatile boolean cancelled;
        private volatile boolean finished;
        private volatile int liveDone, liveTotal, liveDownloaded, liveFailed;
        private volatile long liveBytesSaved;

        private RegionDownload(Context context, int minX, int minY, int maxX, int maxY, int cx, int cy,
                               ProgressListener legacyListener, TileProgressListener tileListener) {
            this.dir = tileDir(context.getApplicationContext());
            int max = (1 << Z) - 1;
            this.minX = Math.max(0, minX);
            this.minY = Math.max(0, minY);
            this.maxX = Math.min(max, maxX);
            this.maxY = Math.min(max, maxY);
            this.cx = Math.max(0, Math.min(max, cx));
            this.cy = Math.max(0, Math.min(max, cy));
            this.legacyListener = legacyListener;
            if (tileListener != null) this.tileListeners.add(tileListener);
        }

        /** Returns the currently running download if any, or {@code null}. */
        static RegionDownload active() {
            RegionDownload d = activeDownload;
            return d != null && !d.finished ? d : null;
        }

        /** Starts at once; progress and the end come to {@code onProgress} on the main thread. */
        static RegionDownload downloadAround(Context context, double lat, double lon, int radiusTiles,
                                             ProgressListener onProgress) {
            if (Double.isNaN(lat) || Double.isNaN(lon)) {
                lat = DEFAULT_LAT;
                lon = DEFAULT_LON;
            }
            int cx = MvtDecoder.lonToTileX(lon, Z);
            int cy = MvtDecoder.latToTileY(lat, Z);
            int r = Math.max(1, radiusTiles);
            return start(new RegionDownload(context, cx - r, cy - r, cx + r, cy + r, cx, cy, onProgress, null));
        }

        /** Starts at once; per-tile progress and the end come to {@code onProgress} on the main thread. */
        static RegionDownload downloadAround(Context context, double lat, double lon, int radiusTiles,
                                             TileProgressListener onProgress) {
            if (Double.isNaN(lat) || Double.isNaN(lon)) {
                lat = DEFAULT_LAT;
                lon = DEFAULT_LON;
            }
            int cx = MvtDecoder.lonToTileX(lon, Z);
            int cy = MvtDecoder.latToTileY(lat, Z);
            int r = Math.max(1, radiusTiles);
            return start(new RegionDownload(context, cx - r, cy - r, cx + r, cy + r, cx, cy, null, onProgress));
        }

        /** Starts downloading missing z14 tiles inside {@code [minX..maxX] x [minY..maxY]}, centre-out. */
        static RegionDownload downloadBox(Context context, int minX, int minY, int maxX, int maxY,
                                          TileProgressListener onProgress) {
            int cx = (minX + maxX) / 2;
            int cy = (minY + maxY) / 2;
            return start(new RegionDownload(context, minX, minY, maxX, maxY, cx, cy, null, onProgress));
        }

        private static RegionDownload start(RegionDownload d) {
            RegionDownload prev = activeDownload;
            if (prev != null && !prev.finished) prev.cancel();
            activeDownload = d;
            Thread t = new Thread(d::run, "MapTilesRegion");
            t.start();
            return d;
        }

        /** Main thread only. */
        void addListener(TileProgressListener l) {
            if (l != null && !tileListeners.contains(l)) tileListeners.add(l);
        }

        /** Main thread only. */
        void removeListener(TileProgressListener l) {
            tileListeners.remove(l);
        }

        void cancel() {
            cancelled = true;
        }

        boolean isCancelled() {
            return cancelled;
        }

        boolean isFinished() {
            return finished;
        }

        int done() { return liveDone; }
        int total() { return liveTotal; }
        int downloaded() { return liveDownloaded; }
        int failed() { return liveFailed; }
        long bytesSaved() { return liveBytesSaved; }
        long startedUptimeMs() { return startedUptimeMs; }
        int minX() { return minX; }
        int minY() { return minY; }
        int maxX() { return maxX; }
        int maxY() { return maxY; }

        private void post(int done, int total, int downloaded, int failed,
                          int tx, int ty, int bytes, boolean ok, boolean fin) {
            liveDone = done;
            liveTotal = total;
            liveDownloaded = downloaded;
            liveFailed = failed;
            if (fin) finished = true;
            main.post(() -> {
                if (fin && activeDownload == this) activeDownload = null;
                if (legacyListener != null && (fin || tx < 0 || done < total)) {
                    legacyListener.onProgress(done, total, downloaded, failed, fin);
                }
                if (!tileListeners.isEmpty()) {
                    List<TileProgressListener> snapshot = new ArrayList<>(tileListeners);
                    for (TileProgressListener l : snapshot) {
                        l.onTileProgress(done, total, downloaded, failed, tx, ty, bytes, ok, fin);
                    }
                }
            });
        }

        private void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            int total = 0, done = 0, downloaded = 0, failed = 0, streak = 0;
            try {
                List<int[]> todo = new ArrayList<>();
                for (int y = minY; y <= maxY; y++) {
                    for (int x = minX; x <= maxX; x++) {
                        if (new File(dir, Z + "_" + x + "_" + y + ".pbf").isFile()) continue;
                        int dx = x - cx, dy = y - cy;
                        todo.add(new int[]{x, y, dx * dx + dy * dy});
                    }
                }
                java.util.Collections.sort(todo, (a, b) -> Integer.compare(a[2], b[2]));
                total = todo.size();
                liveTotal = total;
                post(0, total, 0, 0, -1, -1, 0, true, total == 0);
                if (total == 0) return;
                if (!dir.exists() && !dir.mkdirs()) {
                    post(0, total, 0, total, -1, -1, 0, false, true);
                    return;
                }
                for (int[] t : todo) {
                    if (cancelled) break;
                    int bytes = fetch(t[0], t[1]);
                    boolean ok = bytes > 0;
                    done++;
                    if (ok) {
                        downloaded++;
                        liveBytesSaved += bytes;
                        streak = 0;
                    } else {
                        failed++;
                        streak++;
                    }
                    if (done < total && !(streak >= MAX_CONSECUTIVE_FAILS || cancelled)) {
                        post(done, total, downloaded, failed, t[0], t[1], Math.max(0, bytes), ok, false);
                    } else if (ok) {
                        // Notify the final tile coordinates before the finished summary event.
                        post(done, total, downloaded, failed, t[0], t[1], bytes, true, false);
                    }
                    if (streak >= MAX_CONSECUTIVE_FAILS) break;
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "region download: " + e);
            }
            post(done, total, downloaded, failed, -1, -1, 0, failed == 0, true);
        }

        private int fetch(int tx, int ty) {
            File tmp = new File(dir, Z + "_" + tx + "_" + ty + ".dl.tmp");
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(String.format(Locale.US, TILE_URL, Z, tx, ty)).openConnection();
                conn.setRequestProperty("User-Agent", "hizpo-launcher/1.0");
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(8000);
                if (conn.getResponseCode() != 200) return -1;
                byte[] bytes = readAll(conn.getInputStream());
                if (bytes.length == 0) return -1;
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(bytes);
                }
                File dest = new File(dir, Z + "_" + tx + "_" + ty + ".pbf");
                if (!tmp.renameTo(dest)) {
                    tmp.delete();
                    return -1;
                }
                return bytes.length;
            } catch (IOException | RuntimeException e) {
                tmp.delete();
                return -1;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    /**
     * Background FIFO downloader for compact {@code .hmap} region packs using OpenFreeMap PMTiles v3
     * Range streaming, {@link CompactTile} stripping/compression, and resumable {@link HmapPack.Writer}.
     */
    static final class RegionPackDownloader {
        enum Status {
            QUEUED,
            DOWNLOADING,
            PAUSED,
            DONE,
            ERROR
        }

        static final class Progress {
            final String regionId;
            final String countryCode;
            final boolean includeBuildings;
            final int chunksDone;
            final int chunksTotal;
            final long bytesWritten;
            final long totalWireBytes;
            final long bytesDownloaded;
            final long startedUptimeMs;
            final Status status;
            final String errorMessage;

            Progress(String regionId, String countryCode, boolean includeBuildings,
                     int chunksDone, int chunksTotal, long bytesWritten,
                     long totalWireBytes, long bytesDownloaded, long startedUptimeMs,
                     Status status, String errorMessage) {
                this.regionId = regionId;
                this.countryCode = countryCode;
                this.includeBuildings = includeBuildings;
                this.chunksDone = chunksDone;
                this.chunksTotal = chunksTotal;
                this.bytesWritten = bytesWritten;
                this.totalWireBytes = totalWireBytes;
                this.bytesDownloaded = bytesDownloaded;
                this.startedUptimeMs = startedUptimeMs;
                this.status = status;
                this.errorMessage = errorMessage;
            }

            float fraction() {
                if (status == Status.DONE) return 1f;
                if (chunksTotal <= 0) return 0f;
                return Math.max(0f, Math.min(1f, chunksDone / (float) chunksTotal));
            }

            int percent() {
                return Math.round(fraction() * 100f);
            }
        }

        interface Listener {
            /** Called on the main thread when a region download progresses or changes state. */
            void onPackProgress(Progress progress);

            /** Called on the main thread when installed packs or queue state changes. */
            void onPacksChanged();
        }

        private static final class Job {
            final RegionCatalog.Region region;
            final String countryCode;
            final boolean includeBuildings;
            final boolean forceRedownload;
            volatile boolean pauseRequested;
            volatile boolean cancelRequested;

            Job(RegionCatalog.Region region, String countryCode, boolean includeBuildings, boolean forceRedownload) {
                this.region = region;
                this.countryCode = countryCode;
                this.includeBuildings = includeBuildings;
                this.forceRedownload = forceRedownload;
            }
        }

        private static final String PREFS = "hmap_pack_dl";
        private static final String PREF_URL_PREFIX = "url_";
        private static final String PREF_META_PREFIX = "meta_";
        private static final String PREF_ARCHIVE_URL = "archive_url";
        private static final String PREF_ARCHIVE_TS = "archive_ts";
        private static final long ARCHIVE_CACHE_MS = 6L * 3600L * 1000L;
        private static final long PROGRESS_THROTTLE_MS = 100L;
        private static final int CHECKPOINT_INTERVAL_CHUNKS = 10;
        private static final Pattern URL_DATE_RE = Pattern.compile("/(\\d{4})(\\d{2})(\\d{2})_(\\d{2})(\\d{2})(\\d{2})_pt/");

        private static RegionPackDownloader instance;

        private final Context app;
        private final File packDir;
        private final SharedPreferences prefs;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final ExecutorService executor;
        private final PmTilesClient client = new PmTilesClient();
        private final Object lock = new Object();

        private final ArrayDeque<Job> queue = new ArrayDeque<>();
        private final Map<String, Progress> progressMap = new HashMap<>();
        private final Map<String, HmapPack.PackInfo> installedMap = new HashMap<>();
        private final List<Listener> listeners = new ArrayList<>();

        private Job activeJob;
        private boolean workerRunning;
        private boolean queuePaused;
        private PmTilesClient.ArchiveRoot cachedRoot;
        private long cachedRootTimeMs;
        private long lastEmitUptimeMs;

        private RegionPackDownloader(Context context) {
            this.app = context.getApplicationContext();
            this.packDir = packDir(this.app);
            this.prefs = this.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            this.executor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(() -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                    r.run();
                }, "region-pack-dl");
                t.setDaemon(true);
                return t;
            });
            this.executor.execute(this::scanDiskStateSync);
        }

        static synchronized RegionPackDownloader get(Context context) {
            if (instance == null) {
                instance = new RegionPackDownloader(context);
            }
            return instance;
        }

        void addListener(Listener l) {
            if (l != null && !listeners.contains(l)) listeners.add(l);
        }

        void removeListener(Listener l) {
            listeners.remove(l);
        }

        void refreshInstalledPacks(Runnable onDone) {
            executor.execute(() -> {
                scanDiskStateSync();
                notifyPacksChanged();
                if (onDone != null) main.post(onDone);
            });
        }

        List<HmapPack.PackInfo> installedPacks() {
            synchronized (lock) {
                List<HmapPack.PackInfo> out = new ArrayList<>(installedMap.values());
                out.sort(Comparator.comparing(p -> p.regionId));
                return out;
            }
        }

        HmapPack.PackInfo packInfo(String regionId) {
            if (regionId == null) return null;
            synchronized (lock) {
                return installedMap.get(regionId);
            }
        }

        int installedCount() {
            synchronized (lock) {
                return installedMap.size();
            }
        }

        long totalPackBytes() {
            synchronized (lock) {
                long sum = 0L;
                for (HmapPack.PackInfo p : installedMap.values()) sum += p.fileSizeBytes;
                return sum;
            }
        }

        Progress progressOf(String regionId) {
            if (regionId == null) return null;
            synchronized (lock) {
                return progressMap.get(regionId);
            }
        }

        Progress activeOrPausedProgress() {
            synchronized (lock) {
                if (activeJob != null) {
                    Progress p = progressMap.get(activeJob.region.id);
                    if (p != null) return p;
                }
                for (Progress p : progressMap.values()) {
                    if (p.status == Status.DOWNLOADING) return p;
                }
                for (Progress p : progressMap.values()) {
                    if (p.status == Status.PAUSED) return p;
                }
                for (Progress p : progressMap.values()) {
                    if (p.status == Status.QUEUED) return p;
                }
                return null;
            }
        }

        boolean isBusy() {
            synchronized (lock) {
                return activeJob != null || !queue.isEmpty();
            }
        }

        void enqueueRegion(String regionId, boolean includeBuildings) {
            enqueueRegion(regionId, includeBuildings, false);
        }

        void enqueueRegion(String regionId, boolean includeBuildings, boolean forceRedownload) {
            enqueueRegionInternal(regionId, includeBuildings, forceRedownload, false);
        }

        private void enqueueRegionInternal(String regionId, boolean includeBuildings,
                                           boolean forceRedownload, boolean front) {
            RegionCatalog.Region r = RegionCatalog.region(regionId);
            if (r == null) return;
            Progress emit = null;
            synchronized (lock) {
                queuePaused = false;
                emit = enqueueRegionLocked(r, r.countryCode, includeBuildings, forceRedownload, front);
                if (!workerRunning && !queue.isEmpty()) {
                    workerRunning = true;
                    executor.execute(this::runQueueLoop);
                }
            }
            if (emit != null) {
                notifyProgress(emit);
                notifyPacksChanged();
            }
        }

        void enqueueCountry(String countryCode, boolean includeBuildings) {
            RegionCatalog.Country country = RegionCatalog.country(countryCode);
            if (country == null) return;
            List<Progress> emitted = new ArrayList<>();
            synchronized (lock) {
                queuePaused = false;
                for (RegionCatalog.Region r : country.regions) {
                    if (installedMap.containsKey(r.id)) continue;
                    Progress p = enqueueRegionLocked(r, country.code, includeBuildings, false, false);
                    if (p != null) emitted.add(p);
                }
                if (!workerRunning && !queue.isEmpty()) {
                    workerRunning = true;
                    executor.execute(this::runQueueLoop);
                }
            }
            if (!emitted.isEmpty()) {
                for (Progress p : emitted) notifyProgress(p);
                notifyPacksChanged();
            }
        }

        private Progress enqueueRegionLocked(RegionCatalog.Region r, String countryCode,
                                             boolean includeBuildings, boolean forceRedownload,
                                             boolean front) {
            if (!forceRedownload && installedMap.containsKey(r.id)) return null;
            if (activeJob != null && activeJob.region.id.equals(r.id) && !activeJob.cancelRequested) {
                return null;
            }
            for (Job qj : queue) {
                if (qj.region.id.equals(r.id)) return null;
            }
            Progress existing = progressMap.get(r.id);
            int done = existing != null && existing.status == Status.PAUSED
                    && existing.includeBuildings == includeBuildings ? existing.chunksDone : 0;
            int total = existing != null && existing.status == Status.PAUSED
                    && existing.includeBuildings == includeBuildings ? existing.chunksTotal : 0;
            long written = existing != null && existing.status == Status.PAUSED
                    && existing.includeBuildings == includeBuildings ? existing.bytesWritten : 0L;

            Job job = new Job(r, countryCode, includeBuildings, forceRedownload);
            if (front) queue.addFirst(job);
            else queue.addLast(job);
            Progress p = new Progress(r.id, countryCode, includeBuildings,
                    done, total, written, r.estWireBytes, 0L,
                    SystemClock.uptimeMillis(), Status.QUEUED, null);
            progressMap.put(r.id, p);
            return p;
        }

        void pauseCurrent() {
            synchronized (lock) {
                queuePaused = true;
                if (activeJob != null) {
                    activeJob.pauseRequested = true;
                }
            }
        }

        void resumeRegion(String regionId) {
            RegionCatalog.Region r = RegionCatalog.region(regionId);
            if (r == null) return;
            Progress paused;
            synchronized (lock) {
                paused = progressMap.get(regionId);
            }
            boolean bld = paused == null || paused.includeBuildings;
            enqueueRegionInternal(regionId, bld, true, true);
        }

        void cancelRegion(String regionId) {
            if (regionId == null) return;
            boolean deleteNeeded = false;
            synchronized (lock) {
                if (activeJob != null && activeJob.region.id.equals(regionId)) {
                    activeJob.cancelRequested = true;
                    deleteNeeded = true;
                }
                Iterator<Job> it = queue.iterator();
                while (it.hasNext()) {
                    if (it.next().region.id.equals(regionId)) {
                        it.remove();
                    }
                }
                Progress prev = progressMap.get(regionId);
                if (prev != null && prev.status != Status.DOWNLOADING) {
                    progressMap.remove(regionId);
                    deleteNeeded = true;
                }
                if (activeJob == null && queue.isEmpty()) {
                    queuePaused = false;
                }
            }
            if (deleteNeeded) {
                executor.execute(() -> {
                    deletePartialFiles(regionId);
                    notifyPacksChanged();
                });
            } else {
                notifyPacksChanged();
            }
        }

        void cancelAll() {
            List<String> pausedIds = new ArrayList<>();
            synchronized (lock) {
                queuePaused = false;
                if (activeJob != null) {
                    activeJob.cancelRequested = true;
                }
                for (Job j : queue) {
                    progressMap.remove(j.region.id);
                }
                queue.clear();
                for (Map.Entry<String, Progress> e : new ArrayList<>(progressMap.entrySet())) {
                    if (e.getValue().status != Status.DOWNLOADING) {
                        pausedIds.add(e.getKey());
                        progressMap.remove(e.getKey());
                    }
                }
            }
            executor.execute(() -> {
                for (String id : pausedIds) deletePartialFiles(id);
                notifyPacksChanged();
            });
        }

        void deleteRegion(String regionId, Runnable onDone) {
            if (regionId == null) return;
            synchronized (lock) {
                if (activeJob != null && activeJob.region.id.equals(regionId)) {
                    activeJob.cancelRequested = true;
                }
                Iterator<Job> it = queue.iterator();
                while (it.hasNext()) {
                    if (it.next().region.id.equals(regionId)) it.remove();
                }
                progressMap.remove(regionId);
            }
            executor.execute(() -> {
                File finalFile = new File(packDir, regionId + ".hmap");
                if (finalFile.exists()) finalFile.delete();
                deletePartialFiles(regionId);
                scanDiskStateSync();
                reloadAllPacks();
                notifyPacksChanged();
                if (onDone != null) main.post(onDone);
            });
        }

        void deleteAll(Runnable onDone) {
            cancelAll();
            executor.execute(() -> {
                File[] files = packDir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        String n = f.getName();
                        if (n.endsWith(".hmap") || n.endsWith(".hmap.part")
                                || n.endsWith(".hmap.resume") || n.endsWith(".hmap.resume.tmp")) {
                            f.delete();
                        }
                    }
                }
                prefs.edit().clear().apply();
                scanDiskStateSync();
                reloadAllPacks();
                notifyPacksChanged();
                if (onDone != null) main.post(onDone);
            });
        }

        private void scanDiskStateSync() {
            List<HmapPack.PackInfo> packs = HmapPack.listPacks(packDir);
            Map<String, HmapPack.PackInfo> nextInstalled = new HashMap<>(packs.size() * 2);
            for (HmapPack.PackInfo p : packs) {
                nextInstalled.put(p.regionId, p);
            }

            Map<String, Progress> restoredPaused = new HashMap<>();
            File[] files = packDir.listFiles((d, name) -> name.endsWith(".hmap.resume"));
            if (files != null) {
                for (File rf : files) {
                    String name = rf.getName();
                    String rid = name.substring(0, name.length() - ".hmap.resume".length());
                    RegionCatalog.Region reg = RegionCatalog.region(rid);
                    if (reg == null || nextInstalled.containsKey(rid)) continue;
                    File pf = new File(packDir, rid + ".hmap.part");
                    if (!pf.isFile()) continue;
                    String meta = prefs.getString(PREF_META_PREFIX + rid, null);
                    int done = 0, total = 0;
                    boolean bld = true;
                    if (meta != null) {
                        String[] parts = meta.split(",");
                        if (parts.length >= 3) {
                            try {
                                done = Integer.parseInt(parts[0]);
                                total = Integer.parseInt(parts[1]);
                                bld = Boolean.parseBoolean(parts[2]);
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                    restoredPaused.put(rid, new Progress(rid, reg.countryCode, bld,
                            done, total, pf.length(), reg.estWireBytes, 0L,
                            SystemClock.uptimeMillis(), Status.PAUSED, null));
                }
            }

            synchronized (lock) {
                installedMap.clear();
                installedMap.putAll(nextInstalled);
                for (Map.Entry<String, Progress> e : restoredPaused.entrySet()) {
                    if (!progressMap.containsKey(e.getKey())) {
                        progressMap.put(e.getKey(), e.getValue());
                    }
                }
            }
        }

        private void runQueueLoop() {
            while (true) {
                Job job;
                synchronized (lock) {
                    if (queuePaused || queue.isEmpty()) {
                        activeJob = null;
                        workerRunning = false;
                        return;
                    }
                    job = queue.removeFirst();
                    activeJob = job;
                }
                processJob(job);
                synchronized (lock) {
                    if (activeJob == job) activeJob = null;
                }
            }
        }

        private void processJob(Job job) {
            RegionCatalog.Region region = job.region;
            long startedMs = SystemClock.uptimeMillis();
            if (!packDir.exists() && !packDir.mkdirs()) {
                failJob(job, 0, 0, 0L, region.estWireBytes, 0L, startedMs, "Cannot create pack folder");
                return;
            }
            if (job.cancelRequested) {
                cleanupCancelledJob(job);
                return;
            }

            File finalFile = new File(packDir, region.id + ".hmap");
            HmapPack.Writer writer = null;
            try {
                // Determine PMTiles archive URL (reusing saved URL on resume so chunk offsets match)
                String savedUrl = prefs.getString(PREF_URL_PREFIX + region.id, null);
                PmTilesClient.ArchiveRoot root = resolveArchiveRoot(savedUrl);
                if (job.cancelRequested) {
                    cleanupCancelledJob(job);
                    return;
                }
                if (job.pauseRequested) {
                    emitPaused(job, 0, 0, 0L, region.estWireBytes, 0L, startedMs, null);
                    return;
                }

                long buildEpochSec = parseArchiveEpochSec(root.url);
                writer = HmapPack.Writer.openOrResume(finalFile, region.id, job.includeBuildings, buildEpochSec);
                int startChunk = writer.resumedCompletedChunks();
                if (startChunk == 0) {
                    prefs.edit().putString(PREF_URL_PREFIX + region.id, root.url).apply();
                }

                long[] allKeys = RegionCatalog.enumerateTiles(region);
                PmTilesClient.DownloadPlan plan = client.planRegion(root, RegionCatalog.ZOOM, allKeys);
                int totalChunks = plan.chunks.size();
                long totalWire = plan.totalWireBytes;

                if (job.cancelRequested) {
                    closeQuietly(writer);
                    cleanupCancelledJob(job);
                    return;
                }
                if (job.pauseRequested) {
                    writer.checkpoint(startChunk);
                    long written = writer.partFile().length();
                    closeQuietly(writer);
                    saveResumeMeta(region.id, startChunk, totalChunks, job.includeBuildings);
                    emitPaused(job, startChunk, totalChunks, written, totalWire, 0L, startedMs, null);
                    return;
                }

                // Track which tiles exist in the PMTiles plan so empty ocean/forest tiles become COVERED_EMPTY
                boolean[] presentInPlan = new boolean[allKeys.length];
                for (int ci = 0; ci < totalChunks; ci++) {
                    List<PmTilesClient.TileSpan> spans = plan.chunks.get(ci).tiles;
                    for (int si = 0; si < spans.size(); si++) {
                        PmTilesClient.TileSpan sp = spans.get(si);
                        int idx = Arrays.binarySearch(allKeys, HmapPack.tileKey(sp.tx, sp.ty));
                        if (idx >= 0) presentInPlan[idx] = true;
                    }
                }

                Progress startProg = new Progress(region.id, job.countryCode, job.includeBuildings,
                        startChunk, totalChunks, writer.partFile().length(),
                        totalWire, 0L, startedMs, Status.DOWNLOADING, null);
                updateAndNotify(startProg, true);

                long downloadedWire = 0L;
                int completedChunks = startChunk;
                for (int i = startChunk; i < totalChunks; i++) {
                    if (job.cancelRequested) {
                        closeQuietly(writer);
                        cleanupCancelledJob(job);
                        return;
                    }
                    if (job.pauseRequested) {
                        writer.checkpoint(completedChunks);
                        long written = writer.partFile().length();
                        closeQuietly(writer);
                        saveResumeMeta(region.id, completedChunks, totalChunks, job.includeBuildings);
                        emitPaused(job, completedChunks, totalChunks, written, totalWire, downloadedWire, startedMs, null);
                        return;
                    }

                    PmTilesClient.RangeChunk chunk = plan.chunks.get(i);
                    byte[] chunkBuf;
                    try {
                        chunkBuf = client.fetchRange(root.url, chunk.startOffset, chunk.length);
                    } catch (IOException netErr) {
                        writer.checkpoint(completedChunks);
                        long written = writer.partFile().length();
                        closeQuietly(writer);
                        saveResumeMeta(region.id, completedChunks, totalChunks, job.includeBuildings);
                        synchronized (lock) {
                            queuePaused = true;
                        }
                        emitPaused(job, completedChunks, totalChunks, written, totalWire, downloadedWire, startedMs,
                                "Connection lost · tap Resume");
                        return;
                    }

                    for (int si = 0; si < chunk.tiles.size(); si++) {
                        PmTilesClient.TileSpan sp = chunk.tiles.get(si);
                        int rel = (int) (sp.offset - chunk.startOffset);
                        if (rel < 0 || rel + sp.length > chunkBuf.length) {
                            throw new IOException("Tile span outside fetched chunk for " + region.id);
                        }
                        byte[] rawTile = Arrays.copyOfRange(chunkBuf, rel, rel + sp.length);
                        byte[] compact;
                        try {
                            compact = CompactTile.compactMvt(rawTile, job.includeBuildings);
                        } catch (IOException tileErr) {
                            Log.w(TAG, "compact tile " + sp.tx + "/" + sp.ty + ": " + tileErr);
                            compact = CompactTile.EMPTY_BYTES;
                        }
                        writer.addTile(sp.tx, sp.ty, compact);
                    }

                    completedChunks = i + 1;
                    downloadedWire += chunk.length;
                    if (completedChunks % CHECKPOINT_INTERVAL_CHUNKS == 0 && completedChunks < totalChunks) {
                        writer.checkpoint(completedChunks);
                        saveResumeMeta(region.id, completedChunks, totalChunks, job.includeBuildings);
                    }

                    Progress prog = new Progress(region.id, job.countryCode, job.includeBuildings,
                            completedChunks, totalChunks, writer.partFile().length(),
                            totalWire, downloadedWire, startedMs, Status.DOWNLOADING, null);
                    updateAndNotify(prog, false);
                }

                if (job.cancelRequested) {
                    closeQuietly(writer);
                    cleanupCancelledJob(job);
                    return;
                }

                for (int idx = 0; idx < allKeys.length; idx++) {
                    if (!presentInPlan[idx]) {
                        long k = allKeys[idx];
                        writer.addTile(HmapPack.unpackX(k), HmapPack.unpackY(k), CompactTile.EMPTY_BYTES);
                    }
                }

                writer.finish();
                writer = null;
                clearSavedPrefs(region.id);
                scanDiskStateSync();
                reloadAllPacks();

                long finalBytes = finalFile.length();
                synchronized (lock) {
                    progressMap.remove(region.id);
                }
                Progress doneProg = new Progress(region.id, job.countryCode, job.includeBuildings,
                        totalChunks, totalChunks, finalBytes, totalWire, downloadedWire,
                        startedMs, Status.DONE, null);
                notifyProgress(doneProg);
                notifyPacksChanged();
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "pack download failed for " + region.id + ": " + e);
                long written = 0L;
                if (writer != null) {
                    written = writer.partFile().length();
                    closeQuietly(writer);
                }
                failJob(job, 0, 0, written, region.estWireBytes, 0L, startedMs,
                        e.getMessage() != null ? e.getMessage() : "Download failed");
            }
        }

        private PmTilesClient.ArchiveRoot resolveArchiveRoot(String preferredUrl) throws IOException {
            long now = SystemClock.uptimeMillis();
            if (preferredUrl != null && !preferredUrl.isEmpty()) {
                if (cachedRoot != null && preferredUrl.equals(cachedRoot.url)
                        && now - cachedRootTimeMs < ARCHIVE_CACHE_MS) {
                    return cachedRoot;
                }
                try {
                    PmTilesClient.ArchiveRoot root = client.fetchHeaderAndRoot(preferredUrl);
                    cachedRoot = root;
                    cachedRootTimeMs = now;
                    return root;
                } catch (IOException ignored) {
                    // Fall through to resolve latest archive URL if old archive rolled off R2
                }
            }
            String cachedUrl = prefs.getString(PREF_ARCHIVE_URL, null);
            long cachedTs = prefs.getLong(PREF_ARCHIVE_TS, 0L);
            long wallNow = System.currentTimeMillis();
            if (cachedRoot != null && now - cachedRootTimeMs < ARCHIVE_CACHE_MS) {
                return cachedRoot;
            }
            String url = (cachedUrl != null && wallNow - cachedTs < ARCHIVE_CACHE_MS)
                    ? cachedUrl : client.resolveArchiveUrl();
            PmTilesClient.ArchiveRoot root;
            try {
                root = client.fetchHeaderAndRoot(url);
            } catch (IOException e) {
                url = client.resolveArchiveUrl();
                root = client.fetchHeaderAndRoot(url);
            }
            prefs.edit().putString(PREF_ARCHIVE_URL, url).putLong(PREF_ARCHIVE_TS, wallNow).apply();
            cachedRoot = root;
            cachedRootTimeMs = now;
            return root;
        }

        private static long parseArchiveEpochSec(String url) {
            if (url != null) {
                Matcher m = URL_DATE_RE.matcher(url);
                if (m.find()) {
                    try {
                        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
                        cal.clear();
                        cal.set(Integer.parseInt(m.group(1)),
                                Integer.parseInt(m.group(2)) - 1,
                                Integer.parseInt(m.group(3)),
                                Integer.parseInt(m.group(4)),
                                Integer.parseInt(m.group(5)),
                                Integer.parseInt(m.group(6)));
                        return cal.getTimeInMillis() / 1000L;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            return System.currentTimeMillis() / 1000L;
        }

        private void saveResumeMeta(String regionId, int done, int total, boolean includeBuildings) {
            prefs.edit().putString(PREF_META_PREFIX + regionId, done + "," + total + "," + includeBuildings).apply();
        }

        private void clearSavedPrefs(String regionId) {
            prefs.edit()
                    .remove(PREF_URL_PREFIX + regionId)
                    .remove(PREF_META_PREFIX + regionId)
                    .apply();
        }

        private void deletePartialFiles(String regionId) {
            File part = new File(packDir, regionId + ".hmap.part");
            File resume = new File(packDir, regionId + ".hmap.resume");
            File tmp = new File(packDir, regionId + ".hmap.resume.tmp");
            if (part.exists()) part.delete();
            if (resume.exists()) resume.delete();
            if (tmp.exists()) tmp.delete();
            clearSavedPrefs(regionId);
        }

        private void cleanupCancelledJob(Job job) {
            deletePartialFiles(job.region.id);
            synchronized (lock) {
                progressMap.remove(job.region.id);
            }
            notifyPacksChanged();
        }

        private void emitPaused(Job job, int done, int total, long bytesWritten,
                                long totalWire, long downloadedWire, long startedMs, String err) {
            Progress p = new Progress(job.region.id, job.countryCode, job.includeBuildings,
                    done, total, bytesWritten, totalWire, downloadedWire, startedMs, Status.PAUSED, err);
            updateAndNotify(p, true);
            notifyPacksChanged();
        }

        private void failJob(Job job, int done, int total, long bytesWritten,
                             long totalWire, long downloadedWire, long startedMs, String err) {
            Progress p = new Progress(job.region.id, job.countryCode, job.includeBuildings,
                    done, total, bytesWritten, totalWire, downloadedWire, startedMs, Status.ERROR, err);
            updateAndNotify(p, true);
            notifyPacksChanged();
        }

        private void updateAndNotify(Progress p, boolean force) {
            synchronized (lock) {
                progressMap.put(p.regionId, p);
            }
            long now = SystemClock.uptimeMillis();
            if (force || now - lastEmitUptimeMs >= PROGRESS_THROTTLE_MS) {
                lastEmitUptimeMs = now;
                notifyProgress(p);
            }
        }

        private void notifyProgress(Progress p) {
            main.post(() -> {
                if (listeners.isEmpty()) return;
                List<Listener> snap = new ArrayList<>(listeners);
                for (Listener l : snap) l.onPackProgress(p);
            });
        }

        private void notifyPacksChanged() {
            main.post(() -> {
                if (listeners.isEmpty()) return;
                List<Listener> snap = new ArrayList<>(listeners);
                for (Listener l : snap) l.onPacksChanged();
            });
        }

        private static void closeQuietly(HmapPack.Writer w) {
            if (w == null) return;
            try {
                w.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** GPS fix, for loading tiles. */
    /** The latest roads, or null before the first is built. */
    Snapshot currentSnapshot() {
        return snapshot;
    }

    void updatePosition(double lat, double lon) {
        if (stopped || Double.isNaN(lat) || Double.isNaN(lon)) return;
        bg.post(() -> onPosition(lat, lon));
    }

    /** Everything the matcher needs; call whenever the fix, the heading or the navigation message changes. */
    void setGuidance(Guidance g) {
        if (stopped) return;
        guidance = g;
        bg.post(this::ensureTick);
    }

    void destroy() {
        stopped = true;
        synchronized (LIVE_STORES) {
            LIVE_STORES.remove(this);
        }
        bg.removeCallbacks(retryRebuildTask);
        bg.removeCallbacksAndMessages(null);
        io.removeCallbacksAndMessages(null);
        io.post(() -> {
            synchronized (packLock) {
                closeAllPacksLocked();
            }
        });
        bgThread.quitSafely();
        ioThread.quitSafely();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Tiles

    private static long key(int x, int y) {
        return ((long) x << 32) | (y & 0xFFFFFFFFL);
    }

    private void onPosition(double lat, double lon) {
        if (stopped) return;
        this.lat = lat;
        this.lon = lon;
        double xm = MvtDecoder.lonToXm(lon), ym = MvtDecoder.latToYm(lat);
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(lat)));
        int cx = MvtDecoder.lonToTileX(lon, Z), cy = MvtDecoder.latToTileY(lat, Z);

        // The nine tiles around the car first (they are what is drawn), then a ring further out for later
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) requestTile(cx + dx, cy + dy, false);
        }
        long here = key(cx, cy);
        if (here != lastPrefetchTile) {
            lastPrefetchTile = here;
            for (int r = 2; r <= PREFETCH_RADIUS; r++) {
                for (int dy = -r; dy <= r; dy++) {
                    for (int dx = -r; dx <= r; dx++) {
                        if (Math.max(Math.abs(dx), Math.abs(dy)) == r) requestTile(cx + dx, cy + dy, true);
                    }
                }
            }
        }

        long now = SystemClock.elapsedRealtime();
        int hash = loadedHash(cx, cy);
        boolean hasCenter = tiles.get(here) != null;
        Snapshot prev = snapshot;
        double dist = prev == null ? Double.POSITIVE_INFINITY
                : Math.hypot((xm - prev.originXm) * cosLat, (ym - prev.originYm) * cosLat);
        boolean teleported = prev != null && dist > 200.0;
        double rebuildDist = Math.min(REBUILD_DIST_M, lastRoadRadiusM * 0.45);
        boolean far = prev == null || dist > rebuildDist;
        boolean needBuild = (far || hash != builtTilesHash) && hash != 0;
        boolean waitForCenter = prev != null && !hasCenter && requested.contains(here)
                && here != failedCenterKey && !teleported;
        if (needBuild && !waitForCenter) {
            boolean bypassGap = prev == null || lastRoadsEmpty
                    || (hasCenter && !lastBuildHadCenterTile) || teleported;
            long since = now - lastBuildMs;
            if (bypassGap || since >= REBUILD_MIN_GAP_MS) {
                bg.removeCallbacks(retryRebuildTask);
                build(xm, ym, cosLat, cx, cy, hash);
            } else {
                bg.removeCallbacks(retryRebuildTask);
                bg.postDelayed(retryRebuildTask, REBUILD_MIN_GAP_MS - since);
            }
        }
    }

    private int loadedHash(int cx, int cy) {
        int mask = 0;
        int bit = 1;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (tiles.get(key(cx + dx, cy + dy)) != null) mask |= bit;
                bit <<= 1;
            }
        }
        if (mask == 0) return 0;
        int h = (cx * 73856093) ^ (cy * 19349663) ^ (mask * 83492791);
        return h == 0 ? 1 : h;
    }

    private void requestTile(int tx, int ty, boolean prefetch) {
        if (tx < 0 || ty < 0 || tx >= (1 << Z) || ty >= (1 << Z)) return;
        long k = key(tx, ty);
        if (tiles.get(k) != null || requested.contains(k)) return;
        if (prefetch && tileFile(tx, ty).exists()) return; // already on disk, no need to hold it in memory
        requested.add(k);
        io.post(() -> loadTile(tx, ty, k, prefetch));
    }

    /** IO thread: checks mounted .hmap packs first, then loose disk tiles, then network. Decodes, then tells the map thread. */
    private void loadTile(int tx, int ty, long k, boolean prefetch) {
        MvtDecoder.DecodedTile tile = null;
        boolean fresh = false;
        try {
            if (prefetch) {
                if (isTileCoveredByPack(tx, ty)) {
                    bg.post(() -> requested.remove(k));
                    return;
                }
            } else {
                MvtDecoder.DecodedTile packTile = lookupInPacks(tx, ty);
                if (packTile != null) {
                    bg.post(() -> {
                        requested.remove(k);
                        if (k == failedCenterKey) failedCenterKey = -1L;
                        tiles.put(k, packTile);
                        if (!Double.isNaN(lat)) onPosition(lat, lon);
                    });
                    return;
                }
            }

            File f = tileFile(tx, ty);
            if (f.exists()) {
                if (!prefetch) tile = MvtDecoder.decode(readAll(new FileInputStream(f)), Z, tx, ty);
                fresh = System.currentTimeMillis() - f.lastModified() < REFRESH_AFTER_MS;
                if (prefetch && fresh) { bg.post(() -> requested.remove(k)); return; }
            }
            synchronized (networkLock) {
            if (!fresh && !offlineOnly && SystemClock.elapsedRealtime() >= netBackoffUntilMs) {
                byte[] bytes = download(tx, ty);
                if (bytes != null && bytes.length > 0) {
                    netBackoffMs = 20_000L;
                    store(tx, ty, bytes);
                    if (!prefetch) tile = MvtDecoder.decode(bytes, Z, tx, ty);
                    Log.i(TAG, "tile " + Z + "/" + tx + "/" + ty + " " + bytes.length + " B");
                } else {
                    netBackoffUntilMs = SystemClock.elapsedRealtime() + netBackoffMs; // offline: try again later, not for every tile
                    netBackoffMs = Math.min(netBackoffMs * 2, 600_000L);
                }
            }
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "tile " + tx + "/" + ty + ": " + e);
        }
        final MvtDecoder.DecodedTile done = tile;
        bg.post(() -> {
            requested.remove(k);
            if (done != null) {
                if (k == failedCenterKey) failedCenterKey = -1L;
                tiles.put(k, done);
                if (!Double.isNaN(lat)) onPosition(lat, lon);
            } else if (!prefetch && !Double.isNaN(lat)) {
                long curCenter = key(MvtDecoder.lonToTileX(lon, Z), MvtDecoder.latToTileY(lat, Z));
                if (k == curCenter && failedCenterKey != k) {
                    failedCenterKey = k;
                    onPosition(lat, lon);
                }
            }
        });
    }

    private byte[] download(int tx, int ty) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(String.format(Locale.US, TILE_URL, Z, tx, ty)).openConnection();
            conn.setRequestProperty("User-Agent", "hizpo-launcher/1.0");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(8000);
            if (conn.getResponseCode() != 200) return null;
            try (InputStream in = conn.getInputStream()) {
                return readAll(in);
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void store(int tx, int ty, byte[] bytes) throws IOException {
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File tmp = new File(dir, Z + "_" + tx + "_" + ty + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
        }
        if (!tmp.renameTo(tileFile(tx, ty))) throw new IOException("cannot store tile");
    }

    private File tileFile(int tx, int ty) {
        return new File(dir, Z + "_" + tx + "_" + ty + ".pbf");
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Snapshots

    private void build(double xm, double ym, double cosLat, int cx, int cy, int hash) {
        long t0 = SystemClock.elapsedRealtime();
        Snapshot prevSnapshot = snapshot;
        List<RoadGraph.Line> lines = new ArrayList<>(512);
        List<float[]> water = new ArrayList<>(32);
        List<float[]> borders = new ArrayList<>(8);
        float r2 = GRAPH_RADIUS_M * GRAPH_RADIUS_M;
        List<Float> lineAge = new ArrayList<>(512), waterAge = new ArrayList<>(32),
                borderAge = new ArrayList<>(8), buildingAge = new ArrayList<>(256);
        List<float[]> footprints = new ArrayList<>(256);
        List<Float> heights = new ArrayList<>(256);
        boolean wantBuildings = buildingsOn;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                long tk = key(cx + dx, cy + dy);
                MvtDecoder.DecodedTile t = tiles.get(tk);
                if (t == null) continue;
                // a tile that has just come in grows in on screen; one that was already there is just shown
                long born = bornMs.containsKey(tk) ? bornMs.get(tk) : t0;
                if (prevSnapshot != null && dx == 0 && dy == 0) born = t0 - GROW_IN_MS;
                bornMs.put(tk, born);
                float age = t0 - born < GROW_IN_MS ? (t0 - born) / 1000f : -1f;
                double offX = (t.centerXm - xm) * cosLat, offY = (t.centerYm - ym) * cosLat;
                for (MvtDecoder.RoadWay rw : t.roads) {
                    float[] p = toLocal(rw.xy, offX, offY, cosLat, r2);
                    if (p != null) {
                        lines.add(new RoadGraph.Line(p, rw.roadClass, rw.oneway, rw.ramp, rw.bridge, rw.tunnel, rw.name, rw.ref, rw.layer));
                        lineAge.add(age);
                    }
                }
                for (float[] w : t.waterways) {
                    float[] p = toLocal(w, offX, offY, cosLat, r2);
                    if (p != null) {
                        water.add(p);
                        waterAge.add(age);
                    }
                }
                if (t.borders != null) {
                    for (float[] bd : t.borders) {
                        float[] p = toLocal(bd, offX, offY, cosLat, r2);
                        if (p != null) {
                            borders.add(p);
                            borderAge.add(age);
                        }
                    }
                }
                if (wantBuildings) {
                    float lim = (MapMesh.BUILDING_RADIUS_M + 40f) * (MapMesh.BUILDING_RADIUS_M + 40f);
                    for (MvtDecoder.Building bld : t.buildings) {
                        float[] p = toLocal(bld.xy, offX, offY, cosLat, lim);
                        if (p != null) {
                            footprints.add(p);
                            heights.add(bld.heightM);
                            buildingAge.add(age);
                        }
                    }
                }
            }
        }
        RoadGraph graph = RoadGraph.build(lines);
        MapMesh mesh = MapMesh.buildRoads(xm, ym, cosLat, lines, water, borders,
                toArray(lineAge), toArray(waterAge), toArray(borderAge));
        { boolean any = false; for (Float f : lineAge) if (f >= 0f) { any = true; break; }
          if (!any) for (Float f : waterAge) if (f >= 0f) { any = true; break; }
          if (!any) for (Float f : borderAge) if (f >= 0f) { any = true; break; }
          mesh.fresh = any; }
        MapMesh buildingMesh = null;
        if (wantBuildings && !footprints.isEmpty()) {
            try {
                buildingMesh = MapMesh.buildBuildings(xm, ym, cosLat, footprints, toArray(heights), toArray(buildingAge), lines);
                if (buildingMesh != null) for (Float f : buildingAge) if (f >= 0f) { buildingMesh.fresh = true; break; }
            } catch (RuntimeException e) {
                Log.w(TAG, "buildings: " + e);
            }
        }
        boolean keepPrevRoads = mesh != null && mesh.indexCount == 0 && prevSnapshot != null
                && Math.hypot((xm - prevSnapshot.originXm) * cosLat, (ym - prevSnapshot.originYm) * cosLat) <= 500.0;
        lastBuildHadCenterTile = (tiles.get(key(cx, cy)) != null);
        lastRoadsEmpty = (mesh == null || mesh.indexCount == 0);
        if (mesh != null && mesh.radiusM > 0f) lastRoadRadiusM = mesh.radiusM;
        snapshot = new Snapshot(xm, ym, cosLat, graph);
        builtTilesHash = hash;
        lastBuildMs = SystemClock.elapsedRealtime();
        int rings = 0;
        for (RoadGraph.Edge e : graph.edges) if (e.roundabout) rings++;
        Log.i(TAG, "snapshot " + lines.size() + " lines, " + graph.nodes.size() + " nodes, " + graph.edges.size() + " edges ("
                + rings + " roundabout), mesh " + mesh.vertexCount + " verts, " + (lastBuildMs - t0) + " ms");
        if (buildingMesh != null) Log.i(TAG, "buildings " + footprints.size() + " footprints, mesh " + buildingMesh.vertexCount + " verts, "
                + buildingMesh.indexCount / 3 + " tris");
        listener.onGraph(snapshot);
        if (!keepPrevRoads) listener.onRoads(mesh);
        listener.onBuildings(buildingMesh);
        if (guidance != null) ensureTick();
    }

    private static float[] toArray(List<Float> l) {
        float[] a = new float[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }

    private static float[] toLocal(float[] src, double offX, double offY, double cosLat, float r2) {
        boolean inside = false;
        float[] out = new float[src.length];
        for (int i = 0; i + 1 < src.length; i += 2) {
            float x = (float) (offX + src[i] * cosLat), y = (float) (offY + src[i + 1] * cosLat);
            out[i] = x;
            out[i + 1] = y;
            if (x * x + y * y <= r2) inside = true;
        }
        return inside ? out : null;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Matching

    private void ensureTick() {
        if (stopped) return;
        tick();
        Guidance g = guidance;
        if (!tickScheduled && g != null && g.nav != null && g.nav.active) {
            tickScheduled = true;
            bg.postDelayed(() -> {
                tickScheduled = false;
                ensureTick();
            }, MATCH_PERIOD_MS);
        }
    }

    private void tick() {
        Guidance g = guidance;
        Snapshot s = snapshot;
        NavMatcher.GuidanceWall wall = null;
        NavMatcher.NavRoute route = null;
        List<float[]> blockers = Collections.emptyList();
        if (g != null && s != null && g.nav != null && g.nav.active) {
            NavMatcher.Input in = matchInput;
            in.graph = s.graph;
            in.originXm = s.originXm;
            in.originYm = s.originYm;
            in.cosLat = s.cosLat;
            in.carXm = g.carXm;
            in.carYm = g.carYm;
            in.headingDeg = g.headingDeg;
            in.accuracyM = g.accuracyM;
            in.speedMps = g.speedMps;
            in.nowMs = SystemClock.elapsedRealtime();
            in.fixMs = g.fixMs;
            in.headingMs = g.headingMs;
            in.navMs = g.navMs;
            in.navAliveMs = g.navAliveMs;
            in.nav = g.nav;
            wall = matcher.match(in);
            String navKey = g.nav.turnEvent + ":" + g.nav.turnSide + ":" + g.nav.turnNumber + ":" + g.nav.road;
            boolean held = false;
            if (wall != null) {
                shownWallKey = navKey;
                shownWallFreshMs = in.nowMs;
                if (WallHold.holds(wall, g.carXm, g.carYm, g.headingDeg, g.accuracyM, in.nowMs - g.fixMs)) {
                    shownWallOnMs = in.nowMs;
                }
            }
            if (shownWall != null && !sameWall(wall, shownWall)
                    && in.nowMs - g.headingMs <= NavMatcher.MAX_HEADING_AGE_MS
                    && !NavMatcher.navStale(Math.max(0L, in.nowMs - (g.navAliveMs > 0L ? g.navAliveMs : g.navMs)),
                            g.nav.distanceMeters, Math.max(0f, in.speedMps))) {
                long fixAge = in.nowMs - g.fixMs;
                if (WallHold.holds(shownWall, g.carXm, g.carYm, g.headingDeg, g.accuracyM, fixAge)
                        && (wall == null ? WallHold.reasonAllowsHold(matcher.reason) : wallFarAhead(wall, g))) {
                    wall = shownWall; // still driving along it (the maneuver has flipped to the next one): keep the arrows through the turn
                    shownWallOnMs = in.nowMs;
                    held = true;
                } else if (wall == null && in.nowMs - shownWallOnMs <= 600L
                        && fixAge <= NavMatcher.MAX_FIX_AGE_MS
                        && g.accuracyM > 0f && g.accuracyM <= NavMatcher.KEEP_ACCURACY_M
                        && WallHold.reasonAllowsApproachHold(matcher.reason)
                        && WallHold.distToWall(shownWall, g.carXm, g.carYm) <= 11f) {
                    wall = shownWall; // 2-tick mid-turn grace for a single GPS spike while in the junction
                    held = true;
                } else if (wall == null && sameNavKeySoft(navKey, shownWallKey) && g.nav.distanceMeters >= 0
                        && in.nowMs - shownWallFreshMs <= 2_200L
                        && g.accuracyM > 0f && g.accuracyM <= NavMatcher.KEEP_ACCURACY_M
                        && WallHold.reasonAllowsApproachHold(matcher.reason)
                        && WallHold.holdsApproach(shownWall, g.carXm, g.carYm, g.headingDeg, g.accuracyM, fixAge,
                                Math.min(NavMatcher.MAX_GUIDANCE_DIST_M, Math.max(40f, g.nav.distanceMeters + 25f)))) {
                    wall = shownWall; // bridge brief 1-2 tick matcher/GPS drop while approaching the same locked turn
                    held = true;
                }
            }
            if (held && shownRoute != null && shownRoute.hasManeuver && in.nowMs - shownRouteFreshMs <= 2_200L) {
                route = shownRoute;
            } else {
                route = matcher.route(in, wall);
                if (route != null) shownRouteFreshMs = in.nowMs;
            }
            blockers = matcher.guards(in, wall);
            blockers = holdGuards(blockers, wall, g, in.nowMs, in.originXm, in.originYm, in.cosLat, s);
            String why = wall != null ? (held ? "holding wall (" + matcher.reason + ")" : "wall " + wall.what) : matcher.reason;
            if (!blockers.isEmpty()) why += " +" + blockers.size() + " blockers";
            if (!why.equals(lastReason)) {
                lastReason = why;
                Log.i(TAG, "guidance: " + why + " (road=" + g.nav.road + " " + g.nav.distanceMeters + " m)");
            }
        } else {
            matcher.reset();
            shownWallKey = "";
            shownWallFreshMs = 0L;
            shownWallOnMs = 0L;
            shownRouteFreshMs = 0L;
            heldGuards.clear();
            lastGuardsNavKey = "";
            lastReason = "";
        }
        boolean wallChanged = !sameWall(wall, shownWall);
        boolean blockersChanged = !sameBlockers(blockers, shownBlockers)
                || ((!blockers.isEmpty() || !shownBlockers.isEmpty()) && s != null && shownBlockerSnap != s.originXm);
        if (wallChanged || blockersChanged) {
            MapMesh wallMesh = null;
            if (wallChanged) {
                shownWall = wall;
                wallMesh = wall != null ? MapMesh.buildWall(wall, MapStageLayer.WALL_HEIGHT_M, MapStageLayer.CHEVRON_PERIOD_M) : null;
            }
            MapMesh blockerMesh = null;
            if (blockersChanged) {
                shownBlockers = blockers;
                shownBlockerSnap = s != null ? s.originXm : Double.NaN;
                blockerMesh = !blockers.isEmpty() && s != null
                        ? MapMesh.buildGuards(blockers, MapStageLayer.BLOCKER_HEIGHT_M, MapStageLayer.GUARD_CHEVRON_PERIOD_M, s.originXm, s.originYm, s.cosLat) : null;
            }
            listener.onWall(wallMesh, wallChanged, blockerMesh, blockersChanged, wall);
        }
        if (shouldRebuildRoute(shownRoute, shownRouteSnap, route, s)) {
            shownRoute = route;
            shownRouteSnap = (route != null && s != null) ? s.originXm : Double.NaN;
            MapMesh routeMesh = route != null ? MapMesh.buildRoute(route) : null;
            listener.onRoute(routeMesh, route);
        }
    }

    private static final class HeldGuard {
        final double x0m, y0m, x1m, y1m, jxm, jym, cosLat;
        final long freshMs;

        HeldGuard(double x0m, double y0m, double x1m, double y1m, double jxm, double jym, double cosLat, long freshMs) {
            this.x0m = x0m;
            this.y0m = y0m;
            this.x1m = x1m;
            this.y1m = y1m;
            this.jxm = jxm;
            this.jym = jym;
            this.cosLat = cosLat;
            this.freshMs = freshMs;
        }
    }

    private final List<HeldGuard> heldGuards = new ArrayList<>();
    private String lastGuardsNavKey = "";

    private static boolean sameNavKeySoft(String a, String b) {
        if (a.equals(b)) return true;
        if (a.isEmpty() || b.isEmpty()) return false;
        int ia = a.lastIndexOf(':'), ib = b.lastIndexOf(':');
        if (ia <= 0 || ib <= 0) return false;
        if (!a.substring(0, ia).equals(b.substring(0, ib))) return false;
        return ia == a.length() - 1 || ib == b.length() - 1;
    }

    private static boolean shouldRebuildRoute(NavMatcher.NavRoute prev, double prevSnap,
                                              NavMatcher.NavRoute next, Snapshot s) {
        if (prev == next) return false;
        if (prev == null || next == null) return true;
        if (s == null || prevSnap != s.originXm) return true;
        if (prev.hasManeuver != next.hasManeuver) return true;
        if (prev.xy.length < 4 || next.xy.length < 4) return true;
        double endDist = Math.hypot(
                prev.xy[prev.xy.length - 2] - next.xy[next.xy.length - 2],
                prev.xy[prev.xy.length - 1] - next.xy[next.xy.length - 1]);
        if (endDist > 2.0) return true;
        double startDist = Math.hypot(prev.xy[0] - next.xy[0], prev.xy[1] - next.xy[1]);
        if (startDist > 18.0 && next.carAlongM < 10f) return true;
        int midN = (next.xy.length / 4) * 2;
        if (distToPolyline(prev.xy, next.xy[0], next.xy[1]) > 1.2f) return true;
        if (distToPolyline(prev.xy, next.xy[midN], next.xy[midN + 1]) > 1.2f) return true;
        return distToPolyline(prev.xy, next.xy[next.xy.length - 2], next.xy[next.xy.length - 1]) > 1.2f;
    }

    private static float distToPolyline(float[] xy, float x, float y) {
        float best2 = Float.MAX_VALUE;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay;
            float l2 = vx * vx + vy * vy;
            float t = l2 < 1e-6f ? 0f : Math.max(0f, Math.min(1f, ((x - ax) * vx + (y - ay) * vy) / l2));
            float dx = x - ax - t * vx, dy = y - ay - t * vy;
            float d2 = dx * dx + dy * dy;
            if (d2 < best2) best2 = d2;
        }
        return best2 == Float.MAX_VALUE ? Float.MAX_VALUE : (float) Math.sqrt(best2);
    }

    private static boolean wallFarAhead(NavMatcher.GuidanceWall wall, Guidance g) {
        if (wall == null || wall.xy.length < 2) return false;
        double wx = wall.originXm + wall.xy[0] / wall.cosLat, wy = wall.originYm + wall.xy[1] / wall.cosLat;
        return Math.hypot((wx - g.carXm) * wall.cosLat, (wy - g.carYm) * wall.cosLat) > 35.0;
    }

    /**
     * World-space guard hold across 100 m snapshot rebuilds and brief matcher/sawtooth drops:
     * near guards (2-35 m) are held up to 3.0 s; distant guards (35-180 m) up to 2.0 s while strictly
     * before the upcoming maneuver and clear of {@code wall}.
     */
    private List<float[]> holdGuards(List<float[]> fresh, NavMatcher.GuidanceWall wall, Guidance g, long now,
                                     double originXm, double originYm, double cosLat, Snapshot snap) {
        long fixAge = now - g.fixMs;
        long navAge = Math.max(0L, now - g.navMs);
        long navAliveAge = Math.max(0L, now - (g.navAliveMs > 0L ? g.navAliveMs : g.navMs));
        float v = Math.max(0f, g.speedMps);
        boolean inputsValid = g.accuracyM > 0f && g.accuracyM <= NavMatcher.KEEP_ACCURACY_M
                && fixAge <= NavMatcher.MAX_FIX_AGE_MS
                && !Float.isNaN(g.headingDeg) && now - g.headingMs <= NavMatcher.MAX_HEADING_AGE_MS
                && !NavMatcher.navStale(navAliveAge, g.nav.distanceMeters, v);
        if (!inputsValid) {
            heldGuards.clear();
            lastGuardsNavKey = "";
            return fresh;
        }
        String navKey = g.nav.turnEvent + ":" + g.nav.turnSide + ":" + g.nav.turnNumber + ":" + g.nav.road;
        boolean sameKey = sameNavKeySoft(navKey, lastGuardsNavKey);
        if (!sameKey && g.nav.distanceMeters >= 0 && g.nav.distanceMeters < 45) {
            heldGuards.clear();
        }
        lastGuardsNavKey = navKey;

        float expect = g.nav.distanceMeters >= 0
                ? g.nav.distanceMeters + v * (fixAge - navAge) / 1000f
                : Float.MAX_VALUE;
        List<float[]> out = fresh;
        List<HeldGuard> nextHeld = new ArrayList<>(fresh.size() + heldGuards.size());
        if (!heldGuards.isEmpty()) {
            float cx = (float) ((g.carXm - originXm) * cosLat), cy = (float) ((g.carYm - originYm) * cosLat);
            double hr = Math.toRadians(g.headingDeg), hx = Math.sin(hr), hy = Math.cos(hr);
            for (HeldGuard hg : heldGuards) {
                if (wall != null) {
                    float wjx = (float) ((hg.jxm - wall.originXm) * wall.cosLat);
                    float wjy = (float) ((hg.jym - wall.originYm) * wall.cosLat);
                    float wmx = (float) ((0.5 * (hg.x0m + hg.x1m) - wall.originXm) * wall.cosLat);
                    float wmy = (float) ((0.5 * (hg.y0m + hg.y1m) - wall.originYm) * wall.cosLat);
                    if (NavMatcher.nearWall(wall, wjx, wjy, NavMatcher.BLOCK_WALL_CLEAR_M)
                            || NavMatcher.nearWall(wall, wmx, wmy, NavMatcher.BLOCK_WALL_CLEAR_M)) {
                        continue;
                    }
                }
                float x0 = (float) ((hg.x0m - originXm) * cosLat), y0 = (float) ((hg.y0m - originYm) * cosLat);
                float x1 = (float) ((hg.x1m - originXm) * cosLat), y1 = (float) ((hg.y1m - originYm) * cosLat);
                float jx = (float) ((hg.jxm - originXm) * cosLat), jy = (float) ((hg.jym - originYm) * cosLat);
                float ax = jx - cx, ay = jy - cy, dist = (float) Math.hypot(ax, ay);
                if (dist < 2f || dist > 180f) continue;
                float dot = (float) ((ax * hx + ay * hy) / dist);
                long age = now - hg.freshMs;
                boolean keep = dist <= 35f
                        ? (age <= 3_000L && dot >= 0.7f)
                        : (age <= 2_000L && dot >= 0.25f && (sameKey || g.nav.distanceMeters > 60)
                                && dist < Math.max(25f, expect - 22f));
                if (!keep) continue;
                boolean have = false;
                for (float[] f : fresh) {
                    if (Math.hypot((f[0] + f[2] - x0 - x1) * 0.5, (f[1] + f[3] - y0 - y1) * 0.5) < 4f) {
                        have = true;
                        break;
                    }
                }
                if (!have) {
                    if (out == fresh) out = new ArrayList<>(fresh);
                    out.add(new float[]{x0, y0, x1, y1, jx, jy});
                    nextHeld.add(hg);
                }
            }
        }
        for (float[] f : fresh) {
            if (f.length < 6) continue;
            nextHeld.add(new HeldGuard(
                    originXm + f[0] / cosLat, originYm + f[1] / cosLat,
                    originXm + f[2] / cosLat, originYm + f[3] / cosLat,
                    originXm + f[4] / cosLat, originYm + f[5] / cosLat,
                    cosLat, now));
        }
        heldGuards.clear();
        heldGuards.addAll(nextHeld);
        return out;
    }

    private static boolean sameWall(NavMatcher.GuidanceWall a, NavMatcher.GuidanceWall b) {
        if (a == b) return true;
        if (a == null || b == null || a.xy == null || b.xy == null || a.xy.length != b.xy.length
                || a.extraWalls.size() != b.extraWalls.size()) return false;
        if (a.originXm == b.originXm && a.originYm == b.originYm && Arrays.equals(a.xy, b.xy)) {
            return sameExtraWalls(a.extraWalls, b.extraWalls, 0.0, 0.0);
        }
        if (Math.abs(a.cosLat - b.cosLat) > 1e-4) return false;
        double dxOff = (a.originXm - b.originXm) * a.cosLat;
        double dyOff = (a.originYm - b.originYm) * a.cosLat;
        if (dxOff * dxOff + dyOff * dyOff > 1500.0 * 1500.0) return false;
        if (!samePoly(a.xy, b.xy, dxOff, dyOff, 0.25)) return false;
        return sameExtraWalls(a.extraWalls, b.extraWalls, dxOff, dyOff);
    }

    private static boolean sameExtraWalls(List<float[]> a, List<float[]> b, double dxOff, double dyOff) {
        boolean zeroOff = dxOff == 0.0 && dyOff == 0.0;
        for (int i = 0, n = a.size(); i < n; i++) {
            float[] ea = a.get(i);
            float[] eb = b.get(i);
            if (ea == eb) continue;
            if (ea == null || eb == null || ea.length != eb.length) return false;
            if (zeroOff && Arrays.equals(ea, eb)) continue;
            if (!samePoly(ea, eb, dxOff, dyOff, 4.0)) return false;
        }
        return true;
    }

    private static boolean samePoly(float[] a, float[] b, double dxOff, double dyOff, double maxDistSq) {
        for (int i = 0; i + 1 < a.length; i += 2) {
            double dx = (a[i] + dxOff) - b[i];
            double dy = (a[i + 1] + dyOff) - b[i + 1];
            if (dx * dx + dy * dy > maxDistSq) return false;
        }
        return true;
    }

    private static boolean sameBlockers(List<float[]> a, List<float[]> b) {
        if (a == b) return true;
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!Arrays.equals(a.get(i), b.get(i))) return false;
        return true;
    }
}
