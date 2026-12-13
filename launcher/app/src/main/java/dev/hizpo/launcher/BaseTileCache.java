package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Two-tier cache (6 MB {@link Bitmap.Config#RGB_565} RAM LRU + 16 MB disk LRU in {@code cacheDir/mapview_cache_v2})
 * for CartoDB Voyager (day) and Dark Matter (night) overview raster tiles ({@code z2..z12}).
 *
 * <p>Strictly isolated from {@code files/maptiles/} so clearing offline navigation tiles never touches overview
 * rasters, and {@link #evictRam()} drops RAM usage to 0 MB when {@link OfflineMapView} closes.
 */
final class BaseTileCache {
    static final int MIN_ZOOM = 2;
    static final int MAX_ZOOM = 12;
    static final long FADE_IN_MS = 160L;

    private static final String[] SUBDOMAINS = {"a", "b", "c", "d"};
    private static final String URL_DAY = "https://%s.basemaps.cartocdn.com/rastertiles/voyager/%d/%d/%d.png";
    private static final String URL_NIGHT = "https://%s.basemaps.cartocdn.com/dark_all/%d/%d/%d.png";
    private static final String USER_AGENT = "206HomeLauncher/0.1 (Peugeot206)";
    private static final String CACHE_DIR_NAME = "mapview_cache_v2";
    private static final int RAM_LIMIT_BYTES = 6 * 1024 * 1024;
    private static final long DISK_LIMIT_BYTES = 16L * 1024 * 1024;
    private static final long DISK_TRIM_TARGET = 13L * 1024 * 1024;
    private static final int MAX_IN_FLIGHT = 32;
    private static final int MAX_CONSECUTIVE_FAILS = 3;
    private static final long BACKOFF_MS = 30_000L;

    private final File dir;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable onTileReady;
    private final Object lock = new Object();

    private final LruCache<Long, Bitmap> ram = new LruCache<Long, Bitmap>(RAM_LIMIT_BYTES) {
        @Override protected int sizeOf(Long key, Bitmap bmp) {
            return Math.max(1, bmp.getByteCount());
        }
    };
    private final Map<Long, Long> fadeStartMs = new HashMap<>();
    private final Set<Long> inFlight = new HashSet<>();
    private final Set<Long> missCache = new HashSet<>();

    private final ExecutorService pool;
    private volatile long netBackoffUntilMs;
    private int consecutiveFails;
    private int writesSinceTrim;
    private boolean lastOnline;

    BaseTileCache(Context context, Runnable onTileReady) {
        this.dir = new File(context.getApplicationContext().getCacheDir(), CACHE_DIR_NAME);
        this.onTileReady = onTileReady;
        AtomicInteger seq = new AtomicInteger(1);
        this.pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                r.run();
            }, "MapOverviewIO-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        pool.execute(this::trimDisk);
    }

    static long packKey(boolean night, int z, int x, int y) {
        return ((night ? 1L : 0L) << 40) | ((long) z << 32) | ((long) x << 16) | (y & 0xFFFFL);
    }

    /** Returns the cached bitmap in RAM without initiating I/O, or {@code null}. Main thread. */
    Bitmap getExactIfPresent(int z, int x, int y, boolean night) {
        return ram.get(packKey(night, z, x, y));
    }

    /** Fade-in alpha {@code 0..255} for an exact tile loaded within {@link #FADE_IN_MS}. Main thread. */
    int fadeAlpha(boolean night, int z, int x, int y, long nowUptimeMs) {
        Long start = fadeStartMs.get(packKey(night, z, x, y));
        if (start == null) return 255;
        long dt = nowUptimeMs - start;
        if (dt >= FADE_IN_MS) {
            fadeStartMs.remove(packKey(night, z, x, y));
            return 255;
        }
        if (dt <= 0L) return 0;
        return Math.max(0, Math.min(255, Math.round(255f * dt / FADE_IN_MS)));
    }

    /**
     * Walks up to 3 parent zoom levels in RAM and populates {@code outSrcRect} with the sub-region covering
     * {@code (z, x, y)}, preventing checkerboard flashing while tiles load. Main thread.
     */
    Bitmap getParentFallback(int z, int x, int y, boolean night, Rect outSrcRect) {
        for (int p = 1; p <= 3; p++) {
            int pz = z - p;
            if (pz < MIN_ZOOM) break;
            int px = x >> p, py = y >> p;
            Bitmap parent = ram.get(packKey(night, pz, px, py));
            if (parent == null) continue;
            int scale = 1 << p;
            int sx = x & (scale - 1);
            int sy = y & (scale - 1);
            int pw = parent.getWidth(), ph = parent.getHeight();
            outSrcRect.set(sx * pw / scale, sy * ph / scale, (sx + 1) * pw / scale, (sy + 1) * ph / scale);
            return parent;
        }
        return null;
    }

    /** Enqueues a background disk/network load if not already in RAM, in flight, or known missing. Main thread. */
    void request(int z, int x, int y, boolean night, boolean online) {
        if (z < MIN_ZOOM || z > MAX_ZOOM) return;
        int n = 1 << z;
        if (x < 0 || y < 0 || x >= n || y >= n) return;
        if (online && !lastOnline) {
            synchronized (lock) { missCache.clear(); }
            netBackoffUntilMs = 0L;
        }
        lastOnline = online;

        long key = packKey(night, z, x, y);
        if (ram.get(key) != null) return;
        synchronized (lock) {
            if (inFlight.contains(key) || missCache.contains(key) || inFlight.size() >= MAX_IN_FLIGHT) return;
            inFlight.add(key);
        }
        pool.execute(() -> loadTile(key, night, z, x, y, online));
    }

    void resetBackoff() {
        netBackoffUntilMs = 0L;
        synchronized (lock) {
            consecutiveFails = 0;
            missCache.clear();
        }
    }

    /** Drops all decoded bitmaps from RAM when the offline map screen closes. */
    void evictRam() {
        ram.evictAll();
        fadeStartMs.clear();
        synchronized (lock) {
            missCache.clear();
        }
    }

    private void loadTile(long key, boolean night, int z, int x, int y, boolean online) {
        Bitmap bmp = null;
        boolean netMiss = false;
        try {
            File f = tileFile(night, z, x, y);
            if (f.isFile()) {
                bmp = decodeRgb565(f);
                if (bmp != null) {
                    long now = System.currentTimeMillis();
                    if (now - f.lastModified() > 3600_000L) f.setLastModified(now);
                } else {
                    f.delete();
                }
            }
            if (bmp == null) {
                if (online && SystemClock.uptimeMillis() >= netBackoffUntilMs) {
                    byte[] png = download(night, z, x, y);
                    if (png != null && png.length > 0) {
                        bmp = decodeRgb565(png);
                        if (bmp != null) {
                            store(f, png);
                            synchronized (lock) { consecutiveFails = 0; }
                        } else {
                            netMiss = true;
                        }
                    } else {
                        netMiss = true;
                        synchronized (lock) {
                            if (++consecutiveFails >= MAX_CONSECUTIVE_FAILS) {
                                netBackoffUntilMs = SystemClock.uptimeMillis() + BACKOFF_MS;
                                consecutiveFails = 0;
                            }
                        }
                    }
                } else {
                    // Offline or in backoff and not on disk: cache miss until online state resets.
                    netMiss = true;
                }
            }
        } catch (RuntimeException ignored) {
            netMiss = true;
        } finally {
            synchronized (lock) {
                inFlight.remove(key);
                if (bmp == null && netMiss) missCache.add(key);
            }
        }

        if (bmp != null) {
            final Bitmap ready = bmp;
            main.post(() -> {
                ram.put(key, ready);
                fadeStartMs.put(key, SystemClock.uptimeMillis());
                if (onTileReady != null) onTileReady.run();
            });
        }
    }

    private File tileFile(boolean night, int z, int x, int y) {
        return new File(dir, (night ? "n_" : "d_") + z + "_" + x + "_" + y + ".png");
    }

    private static Bitmap decodeRgb565(File f) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
    }

    private static Bitmap decodeRgb565(byte[] data) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
    }

    private static byte[] download(boolean night, int z, int x, int y) {
        HttpURLConnection conn = null;
        try {
            String sub = SUBDOMAINS[(x + y) & 3];
            String url = String.format(Locale.US, night ? URL_NIGHT : URL_DAY, sub, z, x, y);
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(6000);
            if (conn.getResponseCode() != 200) return null;
            String ct = conn.getContentType();
            if (ct != null && !ct.startsWith("image/")) return null;
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream(16384)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                return out.toByteArray();
            }
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void store(File dest, byte[] bytes) {
        try {
            if (!dir.exists() && !dir.mkdirs()) return;
            File tmp = new File(dir, dest.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
            }
            if (!tmp.renameTo(dest)) {
                tmp.delete();
                return;
            }
            boolean trim;
            synchronized (lock) {
                trim = ++writesSinceTrim >= 24;
                if (trim) writesSinceTrim = 0;
            }
            if (trim) trimDisk();
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private void trimDisk() {
        File[] files = dir.listFiles();
        if (files == null) return;
        long total = 0L;
        for (File f : files) {
            if (f.getName().endsWith(".tmp")) {
                f.delete();
                continue;
            }
            total += f.length();
        }
        if (total <= DISK_LIMIT_BYTES) return;
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : files) {
            if (total <= DISK_TRIM_TARGET) break;
            long len = f.length();
            if (f.delete()) total -= len;
        }
    }
}
