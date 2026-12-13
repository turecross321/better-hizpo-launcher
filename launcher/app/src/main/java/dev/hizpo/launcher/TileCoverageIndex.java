package dev.hizpo.launcher;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.util.Arrays;
import java.util.function.Consumer;

/**
 * In-memory spatial index of cached z14 OpenFreeMap {@code .pbf} tiles on disk, built off-thread and updated
 * incrementally during live downloads and area deletes. Uses primitive open-addressed tables (no boxed keys/values)
 * so viewport queries and selection-frame counts run in microseconds on the main thread with zero GC pressure.
 */
final class TileCoverageIndex {
    static final int Z = MvtDecoder.ZOOM; // 14
    static final int MAX_COORD = 1 << Z;  // 16384
    static final long PULSE_DURATION_MS = 450L;
    private static final long EMPTY = -1L;

    interface IntEntryConsumer {
        void accept(int x, int y, int count);
    }

    interface PulseConsumer {
        /** {@code progress} runs 0..1 across {@link #PULSE_DURATION_MS}. */
        void accept(int tx, int ty, float progress);
    }

    static final class Bounds {
        final int minX, minY, maxX, maxY;

        Bounds(int minX, int minY, int maxX, int maxY) {
            this.minX = minX;
            this.minY = minY;
            this.maxX = maxX;
            this.maxY = maxY;
        }

        int width() {
            return maxX - minX + 1;
        }

        int height() {
            return maxY - minY + 1;
        }

        double centerU() {
            return (minX + maxX + 1) * 0.5 / MAX_COORD;
        }

        double centerV() {
            return (minY + maxY + 1) * 0.5 / MAX_COORD;
        }
    }

    private final LongHashSet z14 = new LongHashSet(1024);
    private final LongIntMap tileBytes = new LongIntMap(1024);
    private final LongIntMap z11 = new LongIntMap(256); // 8x8 z14 tiles (max 64)
    private final LongIntMap z8 = new LongIntMap(64);   // 64x64 z14 tiles (max 4096)
    private final LongIntMap z5 = new LongIntMap(16);   // 512x512 z14 tiles (max 262144)
    private final LongLongMap pulses = new LongLongMap(64);
    private long[] expiredPulses = new long[64];

    private int tileCount;
    private long totalBytes;
    private int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
    private int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;

    static long pack(int x, int y) {
        return ((long) x << 32) | (y & 0xFFFFFFFFL);
    }

    static int unpackX(long key) {
        return (int) (key >>> 32);
    }

    static int unpackY(long key) {
        return (int) key;
    }

    /**
     * Parses a cached tile filename {@code 14_<x>_<y>.pbf} into a packed key, or {@code -1L} if invalid or out of
     * z14 bounds {@code [0, 16383]}.
     */
    static long parseFilename(String name) {
        if (name == null || !name.startsWith("14_") || !name.endsWith(".pbf")) return -1L;
        int end = name.length() - 4;
        int sep = name.indexOf('_', 3);
        if (sep <= 3 || sep >= end - 1) return -1L;
        int x = parseUint(name, 3, sep);
        int y = parseUint(name, sep + 1, end);
        if (x < 0 || y < 0 || x >= MAX_COORD || y >= MAX_COORD) return -1L;
        return pack(x, y);
    }

    private static int parseUint(String s, int from, int to) {
        if (from >= to || to - from > 6) return -1;
        int v = 0;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            v = v * 10 + (c - '0');
        }
        return v;
    }

    /** Scans {@code dir} synchronously for {@code 14_x_y.pbf} files. Call off the main thread. */
    static TileCoverageIndex scanDir(File dir) {
        TileCoverageIndex idx = new TileCoverageIndex();
        if (dir == null) return idx;
        File[] files = dir.listFiles();
        if (files == null) return idx;
        for (File f : files) {
            if (!f.isFile()) continue;
            long key = parseFilename(f.getName());
            if (key < 0L) continue;
            idx.addTile(unpackX(key), unpackY(key), f.length());
        }
        return idx;
    }

    /** Scans {@link MapTileStore#tileDir(Context)} on a background thread and delivers on the main thread. */
    static void scanAsync(Context context, Consumer<TileCoverageIndex> onDone) {
        if (onDone == null) return;
        final File dir = MapTileStore.tileDir(context.getApplicationContext());
        final Handler main = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            TileCoverageIndex idx = scanDir(dir);
            main.post(() -> onDone.accept(idx));
        }, "MapCoverageScan");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    boolean addTile(int tx, int ty, long bytes) {
        return addTile(tx, ty, bytes, 0L);
    }

    /**
     * Records a z14 tile in the index. If {@code pulseUptimeMs > 0}, also schedules a live emerald pulse animation
     * starting at that timestamp. Returns {@code true} if the tile was newly added.
     */
    boolean addTile(int tx, int ty, long bytes, long pulseUptimeMs) {
        if (tx < 0 || ty < 0 || tx >= MAX_COORD || ty >= MAX_COORD) return false;
        long key = pack(tx, ty);
        if (pulseUptimeMs > 0L) pulses.put(key, pulseUptimeMs);
        int clampedBytes = (int) Math.max(0L, Math.min(Integer.MAX_VALUE, bytes));
        if (!z14.add(key)) {
            int prev = tileBytes.get(key);
            if (prev != clampedBytes && clampedBytes > 0) {
                tileBytes.put(key, clampedBytes);
                totalBytes += clampedBytes - prev;
            }
            return false;
        }
        tileBytes.put(key, clampedBytes);
        tileCount++;
        totalBytes += clampedBytes;
        z11.addDelta(pack(tx >> 3, ty >> 3), 1);
        z8.addDelta(pack(tx >> 6, ty >> 6), 1);
        z5.addDelta(pack(tx >> 9, ty >> 9), 1);
        if (tx < minX) minX = tx;
        if (tx > maxX) maxX = tx;
        if (ty < minY) minY = ty;
        if (ty > maxY) maxY = ty;
        return true;
    }

    /** Removes all indexed tiles inside {@code [boxMinX..boxMaxX] x [boxMinY..boxMaxY]} and returns the count removed. */
    int removeTiles(int boxMinX, int boxMinY, int boxMaxX, int boxMaxY) {
        int x0 = Math.max(0, boxMinX);
        int y0 = Math.max(0, boxMinY);
        int x1 = Math.min(MAX_COORD - 1, boxMaxX);
        int y1 = Math.min(MAX_COORD - 1, boxMaxY);
        if (x0 > x1 || y0 > y1 || tileCount == 0) return 0;

        int removed = 0;
        boolean touchesEdge = false;
        long boxArea = (long) (x1 - x0 + 1) * (y1 - y0 + 1);
        if (boxArea <= z14.size() * 2L) {
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    long key = pack(x, y);
                    if (!z14.remove(key)) continue;
                    removed++;
                    onRemoved(key, x, y);
                    if (x == minX || x == maxX || y == minY || y == maxY) touchesEdge = true;
                }
            }
        } else {
            long[] keys = z14.keys;
            for (int i = 0; i < keys.length; i++) {
                long key = keys[i];
                if (key == EMPTY) continue;
                int x = unpackX(key), y = unpackY(key);
                if (x < x0 || x > x1 || y < y0 || y > y1) continue;
                if (z14.remove(key)) {
                    removed++;
                    onRemoved(key, x, y);
                    if (x == minX || x == maxX || y == minY || y == maxY) touchesEdge = true;
                    // Backward-shift deletion may pull a later key into slot i.
                    if (keys[i] != EMPTY) i--;
                }
            }
        }
        if (tileCount == 0) {
            resetBounds();
        } else if (touchesEdge) {
            recomputeBounds();
        }
        return removed;
    }

    private void onRemoved(long key, int x, int y) {
        int b = tileBytes.remove(key);
        tileCount--;
        totalBytes = Math.max(0L, totalBytes - b);
        z11.addDelta(pack(x >> 3, y >> 3), -1);
        z8.addDelta(pack(x >> 6, y >> 6), -1);
        z5.addDelta(pack(x >> 9, y >> 9), -1);
        pulses.remove(key);
    }

    private void resetBounds() {
        minX = Integer.MAX_VALUE;
        maxX = Integer.MIN_VALUE;
        minY = Integer.MAX_VALUE;
        maxY = Integer.MIN_VALUE;
    }

    private void recomputeBounds() {
        resetBounds();
        long[] keys = z14.keys;
        for (long key : keys) {
            if (key == EMPTY) continue;
            int x = unpackX(key), y = unpackY(key);
            if (x < minX) minX = x;
            if (x > maxX) maxX = x;
            if (y < minY) minY = y;
            if (y > maxY) maxY = y;
        }
    }

    void clear() {
        z14.clear();
        tileBytes.clear();
        z11.clear();
        z8.clear();
        z5.clear();
        pulses.clear();
        tileCount = 0;
        totalBytes = 0L;
        resetBounds();
    }

    boolean contains(int tx, int ty) {
        if (tx < 0 || ty < 0 || tx >= MAX_COORD || ty >= MAX_COORD) return false;
        return z14.contains(pack(tx, ty));
    }

    /** Counts missing z14 tiles inside {@code [boxMinX..boxMaxX] x [boxMinY..boxMaxY]} (clamped to valid grid). */
    int countMissing(int boxMinX, int boxMinY, int boxMaxX, int boxMaxY) {
        int x0 = Math.max(0, boxMinX);
        int y0 = Math.max(0, boxMinY);
        int x1 = Math.min(MAX_COORD - 1, boxMaxX);
        int y1 = Math.min(MAX_COORD - 1, boxMaxY);
        if (x0 > x1 || y0 > y1) return 0;
        int missing = 0;
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                if (!z14.contains(pack(x, y))) missing++;
            }
        }
        return missing;
    }

    /** Counts cached z14 tiles inside {@code [boxMinX..boxMaxX] x [boxMinY..boxMaxY]} (clamped to valid grid). */
    int countCached(int boxMinX, int boxMinY, int boxMaxX, int boxMaxY) {
        int x0 = Math.max(0, boxMinX);
        int y0 = Math.max(0, boxMinY);
        int x1 = Math.min(MAX_COORD - 1, boxMaxX);
        int y1 = Math.min(MAX_COORD - 1, boxMaxY);
        if (x0 > x1 || y0 > y1) return 0;
        int total = (x1 - x0 + 1) * (y1 - y0 + 1);
        return total - countMissing(x0, y0, x1, y1);
    }

    /** Bounding box of all cached z14 tiles, or {@code null} when empty. */
    Bounds bounds() {
        return tileCount == 0 ? null : new Bounds(minX, minY, maxX, maxY);
    }

    int tileCount() {
        return tileCount;
    }

    long totalBytes() {
        return totalBytes;
    }

    long avgTileBytes() {
        if (tileCount < 5) return 55_000L;
        return Math.max(30_000L, Math.min(95_000L, totalBytes / tileCount));
    }

    int z11Count(int x11, int y11) {
        return z11.get(pack(x11, y11));
    }

    int z8Count(int x8, int y8) {
        return z8.get(pack(x8, y8));
    }

    int z5Count(int x5, int y5) {
        return z5.get(pack(x5, y5));
    }

    void forEachZ11(IntEntryConsumer consumer) {
        z11.forEach(consumer);
    }

    void forEachZ8(IntEntryConsumer consumer) {
        z8.forEach(consumer);
    }

    void forEachZ5(IntEntryConsumer consumer) {
        z5.forEach(consumer);
    }

    /** Calls {@code consumer} for every active download pulse and prunes expired pulses. Returns true if any remain. */
    boolean forEachPulse(long nowUptimeMs, PulseConsumer consumer) {
        if (pulses.size == 0) return false;
        long[] keys = pulses.keys;
        long[] vals = pulses.vals;
        boolean any = false;
        int expiredCount = 0;
        for (int i = 0; i < keys.length; i++) {
            long k = keys[i];
            if (k == EMPTY) continue;
            long age = nowUptimeMs - vals[i];
            if (age < 0L) age = 0L;
            if (age >= PULSE_DURATION_MS) {
                if (expiredCount == expiredPulses.length) {
                    expiredPulses = Arrays.copyOf(expiredPulses, expiredPulses.length * 2);
                }
                expiredPulses[expiredCount++] = k;
                continue;
            }
            any = true;
            consumer.accept(unpackX(k), unpackY(k), age / (float) PULSE_DURATION_MS);
        }
        for (int i = 0; i < expiredCount; i++) {
            pulses.remove(expiredPulses[i]);
        }
        return any;
    }

    void addPulse(int tx, int ty) {
        if (tx >= 0 && ty >= 0 && tx < MAX_COORD && ty < MAX_COORD) {
            pulses.put(pack(tx, ty), SystemClock.uptimeMillis());
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Primitive open-addressed collections (zero boxing)

    private static int mix(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return (int) k;
    }

    private static int tableCap(int expected) {
        int cap = 16;
        while (cap < expected * 2) cap <<= 1;
        return cap;
    }

    private static final class LongHashSet {
        long[] keys;
        int mask;
        int size;
        int resizeAt;

        LongHashSet(int expected) {
            int cap = tableCap(expected);
            keys = new long[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            resizeAt = cap * 3 / 5;
        }

        int size() {
            return size;
        }

        boolean contains(long key) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) return true;
                if (k == EMPTY) return false;
                idx = (idx + 1) & mask;
            }
        }

        boolean add(long key) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) return false;
                if (k == EMPTY) {
                    keys[idx] = key;
                    if (++size >= resizeAt) rehash(keys.length << 1);
                    return true;
                }
                idx = (idx + 1) & mask;
            }
        }

        boolean remove(long key) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == EMPTY) return false;
                if (k == key) {
                    removeAt(idx);
                    return true;
                }
                idx = (idx + 1) & mask;
            }
        }

        private void removeAt(int hole) {
            size--;
            int cur = hole;
            while (true) {
                cur = (cur + 1) & mask;
                long k = keys[cur];
                if (k == EMPTY) {
                    keys[hole] = EMPTY;
                    return;
                }
                int slot = mix(k) & mask;
                if ((cur > hole && (slot <= hole || slot > cur))
                        || (cur < hole && (slot <= hole && slot > cur))) {
                    keys[hole] = k;
                    hole = cur;
                }
            }
        }

        void clear() {
            Arrays.fill(keys, EMPTY);
            size = 0;
        }

        private void rehash(int newCap) {
            long[] old = keys;
            keys = new long[newCap];
            Arrays.fill(keys, EMPTY);
            mask = newCap - 1;
            resizeAt = newCap * 3 / 5;
            for (long k : old) {
                if (k == EMPTY) continue;
                int idx = mix(k) & mask;
                while (keys[idx] != EMPTY) idx = (idx + 1) & mask;
                keys[idx] = k;
            }
        }
    }

    private static final class LongIntMap {
        long[] keys;
        int[] vals;
        int mask;
        int size;
        int resizeAt;

        LongIntMap(int expected) {
            int cap = tableCap(expected);
            keys = new long[cap];
            vals = new int[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            resizeAt = cap * 3 / 5;
        }

        int get(long key) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) return vals[idx];
                if (k == EMPTY) return 0;
                idx = (idx + 1) & mask;
            }
        }

        void put(long key, int val) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) {
                    vals[idx] = val;
                    return;
                }
                if (k == EMPTY) {
                    keys[idx] = key;
                    vals[idx] = val;
                    if (++size >= resizeAt) rehash(keys.length << 1);
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        int addDelta(long key, int delta) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) {
                    int next = vals[idx] + delta;
                    if (next <= 0) {
                        removeAt(idx);
                        return 0;
                    }
                    vals[idx] = next;
                    return next;
                }
                if (k == EMPTY) {
                    if (delta <= 0) return 0;
                    keys[idx] = key;
                    vals[idx] = delta;
                    if (++size >= resizeAt) rehash(keys.length << 1);
                    return delta;
                }
                idx = (idx + 1) & mask;
            }
        }

        int remove(long key) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == EMPTY) return 0;
                if (k == key) {
                    int v = vals[idx];
                    removeAt(idx);
                    return v;
                }
                idx = (idx + 1) & mask;
            }
        }

        private void removeAt(int hole) {
            size--;
            int cur = hole;
            while (true) {
                cur = (cur + 1) & mask;
                long k = keys[cur];
                if (k == EMPTY) {
                    keys[hole] = EMPTY;
                    vals[hole] = 0;
                    return;
                }
                int slot = mix(k) & mask;
                if ((cur > hole && (slot <= hole || slot > cur))
                        || (cur < hole && (slot <= hole && slot > cur))) {
                    keys[hole] = k;
                    vals[hole] = vals[cur];
                    hole = cur;
                }
            }
        }

        void forEach(IntEntryConsumer consumer) {
            for (int i = 0; i < keys.length; i++) {
                long k = keys[i];
                if (k != EMPTY) consumer.accept(unpackX(k), unpackY(k), vals[i]);
            }
        }

        void clear() {
            Arrays.fill(keys, EMPTY);
            Arrays.fill(vals, 0);
            size = 0;
        }

        private void rehash(int newCap) {
            long[] ok = keys;
            int[] ov = vals;
            keys = new long[newCap];
            vals = new int[newCap];
            Arrays.fill(keys, EMPTY);
            mask = newCap - 1;
            resizeAt = newCap * 3 / 5;
            for (int i = 0; i < ok.length; i++) {
                long k = ok[i];
                if (k == EMPTY) continue;
                int idx = mix(k) & mask;
                while (keys[idx] != EMPTY) idx = (idx + 1) & mask;
                keys[idx] = k;
                vals[idx] = ov[i];
            }
        }
    }

    private static final class LongLongMap {
        long[] keys;
        long[] vals;
        int mask;
        int size;
        int resizeAt;

        LongLongMap(int expected) {
            int cap = tableCap(expected);
            keys = new long[cap];
            vals = new long[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            resizeAt = cap * 3 / 5;
        }

        void put(long key, long val) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == key) {
                    vals[idx] = val;
                    return;
                }
                if (k == EMPTY) {
                    keys[idx] = key;
                    vals[idx] = val;
                    if (++size >= resizeAt) rehash(keys.length << 1);
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        void remove(long key) {
            int idx = mix(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == EMPTY) return;
                if (k == key) {
                    removeAt(idx);
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        void removeAt(int hole) {
            size--;
            int cur = hole;
            while (true) {
                cur = (cur + 1) & mask;
                long k = keys[cur];
                if (k == EMPTY) {
                    keys[hole] = EMPTY;
                    vals[hole] = 0L;
                    return;
                }
                int slot = mix(k) & mask;
                if ((cur > hole && (slot <= hole || slot > cur))
                        || (cur < hole && (slot <= hole && slot > cur))) {
                    keys[hole] = k;
                    vals[hole] = vals[cur];
                    hole = cur;
                }
            }
        }

        void clear() {
            Arrays.fill(keys, EMPTY);
            Arrays.fill(vals, 0L);
            size = 0;
        }

        private void rehash(int newCap) {
            long[] ok = keys;
            long[] ov = vals;
            keys = new long[newCap];
            vals = new long[newCap];
            Arrays.fill(keys, EMPTY);
            mask = newCap - 1;
            resizeAt = newCap * 3 / 5;
            for (int i = 0; i < ok.length; i++) {
                long k = ok[i];
                if (k == EMPTY) continue;
                int idx = mix(k) & mask;
                while (keys[idx] != EMPTY) idx = (idx + 1) & mask;
                keys[idx] = k;
                vals[idx] = ov[i];
            }
        }
    }
}
