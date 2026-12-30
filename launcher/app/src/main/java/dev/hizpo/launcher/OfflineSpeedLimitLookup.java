package dev.hizpo.launcher;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fail-safe offline speed-limit matcher backed by {@code .hspd} region packs.
 * Pure Java (zero Android imports) so it runs identically on Android and JVM unit tests.
 *
 * <p>Matching rules (zero guessed limits):
 * <ul>
 *   <li>Rejects null queries or GPS fixes with {@code horizAccuracyM <= 0 || horizAccuracyM > MAX_ACCURACY_M}.</li>
 *   <li>Matches against the current z14 tile (plus adjacent tile if near a tile boundary).</li>
 *   <li>When moving ({@code hasHeading && speedMps >= 1.5f}), requires segment bearing alignment within
 *       {@code +-25 deg} (oneway: forward only; bidirectional split: picks forward or reverse limit).</li>
 *   <li>If the best candidate is marked {@code BIT_UNCERTAIN} (conditional/variable/signals), returns {@link Result#UNKNOWN}.</li>
 *   <li>If another candidate within {@code 12 m} and {@code +-25 deg} has a different limit (or {@code BIT_UNCERTAIN})
 *       within {@code bestDist + 5 m} (parallel frontage road / junction), returns {@link Result#UNKNOWN}.</li>
 *   <li>When stopped ({@code speedMps < 1.5f || !hasHeading}), only returns a limit if all segments within
 *       {@code 10 m} agree on the same non-uncertain limit.</li>
 * </ul>
 */
final class OfflineSpeedLimitLookup implements SpeedLimitLookup, Closeable {
    private static final float MATCH_RADIUS_M = 12f;
    private static final float STOPPED_RADIUS_M = 10f;
    private static final float MAX_BEARING_DIFF_DEG = 25f;
    private static final float AMBIGUITY_MARGIN_M = 5f;
    private static final float MIN_HEADING_SPEED_MPS = 1.5f;
    private static final int TILE_CACHE_SIZE = 16;

    private final File packsDir;
    private final List<SpeedLimitPack> packs = new ArrayList<>();
    private final LinkedHashMap<Long, SpeedLimitPack.SpeedTile> tileCache =
            new LinkedHashMap<Long, SpeedLimitPack.SpeedTile>(TILE_CACHE_SIZE + 2, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Long, SpeedLimitPack.SpeedTile> eldest) {
                    return size() > TILE_CACHE_SIZE;
                }
            };
    private boolean packsScanned;

    OfflineSpeedLimitLookup(File packsDir) {
        this.packsDir = packsDir;
    }

    /** Reloads {@code *.hspd} packs from disk on the next lookup (e.g. after downloading/pushing a pack). */
    synchronized void reloadPacks() {
        closePacksLocked();
        tileCache.clear();
        packsScanned = false;
    }

    @Override public synchronized Result lookup(Query query) {
        if (query == null || query.horizAccuracyM <= 0f || query.horizAccuracyM > MAX_ACCURACY_M) {
            return Result.UNKNOWN;
        }
        ensurePacksLocked();
        if (packs.isEmpty()) return Result.UNKNOWN;

        int tx = MvtDecoder.lonToTileX(query.lonDeg, SpeedLimitPack.ZOOM);
        int ty = MvtDecoder.latToTileY(query.latDeg, SpeedLimitPack.ZOOM);
        SpeedLimitPack.SpeedTile tile = getTileLocked(tx, ty);
        if (tile == null || tile.ways.length == 0) return Result.UNKNOWN;

        double cosLat = Math.cos(Math.toRadians(query.latDeg));
        if (cosLat < 0.05) return Result.UNKNOWN;
        double carXm = MvtDecoder.lonToXm(query.lonDeg);
        double carYm = MvtDecoder.latToYm(query.latDeg);
        float lx = (float) ((carXm - tile.centerXm) * cosLat);
        float ly = (float) ((carYm - tile.centerYm) * cosLat);

        boolean moving = query.hasHeading && query.speedMps >= MIN_HEADING_SPEED_MPS;
        float radius = moving ? MATCH_RADIUS_M : STOPPED_RADIUS_M;

        float bestSpeedDist = Float.MAX_VALUE;
        int bestLimit = 0;
        boolean bestUncertain = false;

        float bestPriorityDist = Float.MAX_VALUE;
        boolean bestPriority = false;

        // First pass: find closest qualifying speed-limit candidate and closest priority-road candidate
        for (SpeedLimitPack.SpeedWay w : tile.ways) {
            float[] xy = w.xy;
            if (xy.length < 4) continue;
            for (int i = 0; i + 3 < xy.length; i += 2) {
                float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay;
                float l2 = vx * vx + vy * vy;
                if (l2 < 1e-4f) continue;
                float t = Math.max(0f, Math.min(1f, ((lx - ax) * vx + (ly - ay) * vy) / l2));
                float d = (float) Math.hypot(lx - ax - t * vx, ly - ay - t * vy);
                if (d > radius) continue;

                int dir = matchDirection(w, vx, vy, query.headingDeg, moving);
                if (dir == 0) continue; // heading mismatch or wrong way

                if (d < bestPriorityDist) {
                    bestPriorityDist = d;
                    bestPriority = w.isPriorityRoad();
                }

                int kph = wayLimitForDirection(w, dir, moving);
                boolean waySpeedUncertain = isSpeedUncertain(w, dir, moving);
                if (waySpeedUncertain || kph > 0) {
                    if (d < bestSpeedDist) {
                        bestSpeedDist = d;
                        bestLimit = kph;
                        bestUncertain = waySpeedUncertain || kph == 0;
                    }
                }
            }
        }

        boolean speedValid = bestSpeedDist != Float.MAX_VALUE && !bestUncertain && bestLimit > 0;
        boolean priorityValid = bestPriorityDist != Float.MAX_VALUE && bestPriority;

        if (!speedValid && !priorityValid) {
            return Result.UNKNOWN;
        }

        // Second pass: fail-safe conflict guards (parallel road / junction ambiguity)
        float speedConflictMaxD = moving ? Math.min(radius, bestSpeedDist + AMBIGUITY_MARGIN_M) : radius;
        float prioConflictMaxD = moving ? Math.min(radius, bestPriorityDist + AMBIGUITY_MARGIN_M) : radius;
        for (SpeedLimitPack.SpeedWay w : tile.ways) {
            float[] xy = w.xy;
            if (xy.length < 4) continue;
            for (int i = 0; i + 3 < xy.length; i += 2) {
                float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay;
                float l2 = vx * vx + vy * vy;
                if (l2 < 1e-4f) continue;
                float t = Math.max(0f, Math.min(1f, ((lx - ax) * vx + (ly - ay) * vy) / l2));
                float d = (float) Math.hypot(lx - ax - t * vx, ly - ay - t * vy);
                if (d > radius) continue;

                int dir = matchDirection(w, vx, vy, query.headingDeg, moving);
                if (dir == 0) continue;

                if (priorityValid && d <= prioConflictMaxD && w.isPriorityRoad() != bestPriority) {
                    priorityValid = false;
                }

                if (speedValid && d <= speedConflictMaxD) {
                    int kph = wayLimitForDirection(w, dir, moving);
                    // Priority-only ways (limit=0, !uncertain) carry no speed limit and never break speed lookups.
                    if (isSpeedUncertain(w, dir, moving)) {
                        speedValid = false;
                    } else if (kph > 0 && kph != bestLimit) {
                        speedValid = false;
                    }
                }

                if (!speedValid && !priorityValid) {
                    return Result.UNKNOWN;
                }
            }
        }

        if (!speedValid && !priorityValid) {
            return Result.UNKNOWN;
        }
        return new Result(
                speedValid ? bestLimit : 0,
                speedValid ? Confidence.EXACT : Confidence.NONE,
                "hspd",
                query.fixElapsedMs + HOLD_GRACE_MS,
                priorityValid);
    }

    /**
     * Returns {@code 0} if segment does not match heading/oneway, {@code 1} for forward/stopped,
     * or {@code -1} for reverse when moving opposite a bidirectional segment.
     */
    private static int matchDirection(SpeedLimitPack.SpeedWay w, float vx, float vy, float headingDeg, boolean moving) {
        if (!moving) return 1;
        float segBearing = RoadGraph.bearing(vx, vy);
        float diffFwd = Math.abs(RoadGraph.angleDiff(headingDeg, segBearing));
        if (diffFwd <= MAX_BEARING_DIFF_DEG) return 1;
        if (w.isOneway()) return 0;
        float diffRev = Math.abs(RoadGraph.angleDiff(headingDeg, (segBearing + 180f) % 360f));
        return diffRev <= MAX_BEARING_DIFF_DEG ? -1 : 0;
    }

    private static boolean isSpeedUncertain(SpeedLimitPack.SpeedWay w, int dir, boolean moving) {
        if (w.isUncertain()) return true;
        if (!moving && w.isBidirSplit() && w.limitRevKph > 0 && w.limitRevKph != w.limitFwdKph) return true;
        return dir == -1 && w.isBidirSplit() && w.limitRevKph <= 0;
    }

    private static int wayLimitForDirection(SpeedLimitPack.SpeedWay w, int dir, boolean moving) {
        if (isSpeedUncertain(w, dir, moving)) return 0;
        if (dir == -1 && w.isBidirSplit()) return w.limitRevKph;
        return w.limitFwdKph;
    }

    private void ensurePacksLocked() {
        if (packsScanned) return;
        packsScanned = true;
        if (packsDir == null || !packsDir.isDirectory()) return;
        File[] files = packsDir.listFiles((d, name) -> name.endsWith(".hspd"));
        if (files == null) return;
        for (File f : files) {
            try {
                packs.add(SpeedLimitPack.open(f));
            } catch (IOException ignored) { }
        }
    }

    private SpeedLimitPack.SpeedTile getTileLocked(int tx, int ty) {
        long key = SpeedLimitPack.tileKey(tx, ty);
        SpeedLimitPack.SpeedTile cached = tileCache.get(key);
        if (cached != null) return cached;
        for (SpeedLimitPack p : packs) {
            if (!p.containsBounds(tx, ty)) continue;
            try {
                SpeedLimitPack.SpeedTile t = p.readTile(tx, ty);
                if (t != null) {
                    tileCache.put(key, t);
                    return t;
                }
            } catch (IOException ignored) { }
        }
        return null;
    }

    private void closePacksLocked() {
        for (SpeedLimitPack p : packs) {
            try { p.close(); } catch (IOException ignored) { }
        }
        packs.clear();
    }

    @Override public synchronized void close() {
        closePacksLocked();
        tileCache.clear();
    }
}
