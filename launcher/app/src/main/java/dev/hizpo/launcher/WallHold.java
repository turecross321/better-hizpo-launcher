package dev.hizpo.launcher;

/**
 * Keeps an arrow wall on screen while the car is still driving along it after the matcher has stopped producing one.
 *
 * <p>The matcher lays a wall for "the next maneuver at N metres". Once the car is in the junction the phone's next
 * maneuver flips to the one after it (or the distance runs out), the matcher refuses, and the arrows used to vanish
 * half way through the turn. The wall that was laid is still right for as long as the car is on it, so it is kept
 * until the car reaches its end, but only under strict conditions (the car is on the wall, heading along it, the
 * GPS is good), and never when navigation has ended or the inputs went bad: then it goes at once, as before.
 */
final class WallHold {
    static final float MAX_OFF_M = 8.5f;          // the car this close to the wall's centre line (3.2 m offset + GPS jitter)
    static final float MAX_HEADING_OFF_DEG = 55f; // and heading roughly along it
    static final float MAX_HEADING_CORNER_DEG = 72f; // wider inside the turn where 1 Hz GPS bearing lags
    static final float MIN_REMAINING_M = 1.5f;    // until the car has passed the end of it

    private WallHold() { }

    /** Refusal reasons ({@link NavMatcher#reason}) that only mean "the maneuver is here, behind us, or flipped mid-turn". */
    static boolean reasonAllowsHold(String reason) {
        return reason != null && (reason.startsWith("maneuver already passed")
                || reason.startsWith("no matching junction")
                || reason.startsWith("no wall for event")
                || reason.startsWith("distance")
                || reason.startsWith("maneuver too close")
                || reason.startsWith("no side")
                || reason.startsWith("route ahead ambiguous")
                || reason.startsWith("ambiguous")
                || reason.startsWith("weak match")
                || reason.startsWith("two roads under the car"));
    }

    /** Refusal reasons that can be bridged briefly while still approaching a previously locked turn. */
    static boolean reasonAllowsApproachHold(String reason) {
        return reasonAllowsHold(reason)
                || (reason != null && (reason.startsWith("not on a known road")
                        || reason.startsWith("competing slip-lane")));
    }

    /**
     * @return true if {@code wall} is still ahead on the car's approach so a brief 1-2 tick matcher drop can be bridged
     */
    static boolean holdsApproach(NavMatcher.GuidanceWall wall, double carXm, double carYm, float headingDeg,
                                 float accuracyM, long fixAgeMs, float maxAheadM) {
        if (wall == null || wall.xy.length < 4) return false;
        if (accuracyM <= 0f || accuracyM > NavMatcher.KEEP_ACCURACY_M || fixAgeMs > NavMatcher.MAX_FIX_AGE_MS || Float.isNaN(headingDeg)) return false;
        float[] xy = wall.xy;
        float wx = xy[0], wy = xy[1];
        float tx = xy[2] - wx, ty = xy[3] - wy;
        float segLen = (float) Math.hypot(tx, ty);
        if (segLen < 0.1f) return false;
        float ux = tx / segLen, uy = ty / segLen;
        float wallBearing = RoadGraph.bearing(tx, ty);
        float cx = (float) ((carXm - wall.originXm) * wall.cosLat);
        float cy = (float) ((carYm - wall.originYm) * wall.cosLat);
        float dx = wx - cx, dy = wy - cy;
        float dist = (float) Math.hypot(dx, dy);
        if (dist > maxAheadM) return false;
        if (dist <= 40f) {
            float ahead = dx * ux + dy * uy;
            if (ahead < -2f) return false;
            if (Math.abs(dx * uy - dy * ux) > 8f) return false;
            if (dist >= 2f && Math.abs(RoadGraph.angleDiff(headingDeg, RoadGraph.bearing(dx, dy))) > 55f) return false;
            return Math.abs(RoadGraph.angleDiff(headingDeg, wallBearing)) <= MAX_HEADING_OFF_DEG;
        }
        // Curved approach (> 40 m out): wall tangent can differ > 55 deg from current heading;
        // only require that the wall start is still ahead of the car (not behind it).
        return Math.abs(RoadGraph.angleDiff(headingDeg, RoadGraph.bearing(dx, dy))) <= 85f;
    }

    /** Minimum perpendicular distance in metres from (carXm, carYm) to any segment of {@code wall}. */
    static float distToWall(NavMatcher.GuidanceWall wall, double carXm, double carYm) {
        if (wall == null || wall.xy.length < 4) return Float.MAX_VALUE;
        float x = (float) ((carXm - wall.originXm) * wall.cosLat), y = (float) ((carYm - wall.originYm) * wall.cosLat);
        float best = Float.MAX_VALUE;
        float[] xy = wall.xy;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay, l2 = vx * vx + vy * vy;
            float t = l2 < 1e-6f ? 0f : Math.max(0f, Math.min(1f, ((x - ax) * vx + (y - ay) * vy) / l2));
            float d = (float) Math.hypot(x - ax - t * vx, y - ay - t * vy);
            if (d < best) best = d;
        }
        return best;
    }

    /**
     * @return true if {@code wall} should stay up for a car at (carXm, carYm) heading {@code headingDeg}
     */
    static boolean holds(NavMatcher.GuidanceWall wall, double carXm, double carYm, float headingDeg, float accuracyM, long fixAgeMs) {
        if (wall == null || wall.xy.length < 4) return false;
        if (accuracyM <= 0f || accuracyM > NavMatcher.KEEP_ACCURACY_M || fixAgeMs > NavMatcher.MAX_FIX_AGE_MS || Float.isNaN(headingDeg)) return false;
        float x = (float) ((carXm - wall.originXm) * wall.cosLat), y = (float) ((carYm - wall.originYm) * wall.cosLat);
        float bestD = Float.MAX_VALUE, bestAlong = 0f, bestBearing = 0f, along = 0f, total = 0f;
        float[] xy = wall.xy;
        for (int i = 0; i + 3 < xy.length; i += 2) total += (float) Math.hypot(xy[i + 2] - xy[i], xy[i + 3] - xy[i + 1]);
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay, l2 = vx * vx + vy * vy;
            float len = (float) Math.sqrt(l2);
            float t = l2 < 1e-6f ? 0f : Math.max(0f, Math.min(1f, ((x - ax) * vx + (y - ay) * vy) / l2));
            float d = (float) Math.hypot(x - ax - t * vx, y - ay - t * vy);
            if (d < bestD) {
                bestD = d;
                bestAlong = along + t * len;
                bestBearing = RoadGraph.bearing(vx, vy);
            }
            along += len;
        }
        if (bestD > MAX_OFF_M) return false;
        if (total - bestAlong < MIN_REMAINING_M) return false;
        float maxH = (bestAlong >= 10f && total - bestAlong >= 6f) ? MAX_HEADING_CORNER_DEG : MAX_HEADING_OFF_DEG;
        return Math.abs(RoadGraph.angleDiff(headingDeg, bestBearing)) <= maxH;
    }
}
