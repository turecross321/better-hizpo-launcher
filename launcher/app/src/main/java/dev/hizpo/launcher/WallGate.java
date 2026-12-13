package dev.hizpo.launcher;

/**
 * Decides, every frame, whether the glowing guidance walls may be on screen. The matcher that places a wall works
 * from raw GPS; the car on screen is placed by {@link CarTrack}. When the two disagree about which road the car is on
 * (the car is being re-snapped, or the wall does not start on the road the car is on) the wall could point somewhere
 * the car is not going, so it goes at once and comes back only after everything has agreed for a moment.
 */
final class WallGate {
    static final float MAX_OFF_PATH_M = 7f;  // the wall's start must lie this close to the road the car is following
    static final float HOLD_S = 0.4f;        // and everything must have agreed for this long
    static final float CHAIN_HOLD_S = 0.05f; // shorter re-open hold when a chained turn replaces a recently open wall
    static final float CHAIN_WINDOW_S = 0.6f; // how recently the gate must have been open for fast chained re-entry

    static final float GRACE_S = 0.5f;           // once open, a brief disagreement (jitter, a wall being re-laid) does not close it
    static final float CANDIDATE_GRACE_S = 1.1f; // debounces a single noisy 1 Hz candidate/miss fix when wall stays on path
    static final float CLEAR_OFF_PATH_M = 18f;   // ...unless the wall is clearly not on the car's road
    private static final int HARD_BITS = 1 | 4 | 64;   // off-road, >=2 misses, or >=2 confirming fixes on candidate road
    private static final int SOFT_BITS = 2 | 32 | 128; // 1-fix candidate wobble, render lag, or 1st GPS miss

    /** Correction easing alone is acceptable while the car still follows the locked wall or the wall lies on its path ahead; off-road, candidate-road, misses or lag close the gate. */
    static boolean trackCertainForWall(CarTrack track, NavMatcher.GuidanceWall wall) {
        return trackHardCertainForWall(track, wall) && trackLagOk(track);
    }

    /** Hard track certainty for walls: off-road, >=2 misses, and confirmed candidate-road (bits 1|4|64) fail immediately; transient wobble/lag is checked via {@link #trackLagOk}. */
    static boolean trackHardCertainForWall(CarTrack track, NavMatcher.GuidanceWall wall) {
        if (!track.uncertain()) return true;
        int bits = track.uncertainBits();
        if (wall == null || (bits & HARD_BITS) != 0) return false;
        if ((bits & (8 | 16)) == 0) return true;
        if (WallHold.holds(wall, track.xm(), track.ym(), track.headingDeg(), 5f, 0L)) return true;
        if (wall.xy.length < 2) return false;
        double wx = wall.originXm + wall.xy[0] / wall.cosLat, wy = wall.originYm + wall.xy[1] / wall.cosLat;
        return track.distanceToPathAhead(wx, wy, 450f) <= MAX_OFF_PATH_M;
    }

    /** Correction easing alone is acceptable when the blockers stay on the car's path ahead. */
    static boolean trackCertainForBlockers(CarTrack track, float offPathM) {
        return trackHardCertainForBlockers(track, offPathM) && trackLagOk(track);
    }

    /** Hard track certainty for blockers: bits 1|4|64 fail immediately; transient wobble/lag is checked via {@link #trackLagOk}. */
    static boolean trackHardCertainForBlockers(CarTrack track, float offPathM) {
        if (!track.uncertain()) return true;
        int bits = track.uncertainBits();
        if ((bits & HARD_BITS) != 0) return false;
        if ((bits & (8 | 16)) == 0) return true;
        return offPathM <= MAX_OFF_PATH_M;
    }

    /** False on render lag (bit 32), 1-fix candidate wobble (bit 2), or 1st GPS miss (bit 128): blocks cold opening, debounced once open. */
    static boolean trackLagOk(CarTrack track) {
        return (track.uncertainBits() & SOFT_BITS) == 0;
    }

    private final float holdS;
    private float goodS, badS, sinceOpenS = 1e9f;
    private boolean open;

    WallGate() {
        this(HOLD_S);
    }

    WallGate(float holdS) {
        this.holdS = holdS;
    }

    /**
     * @param trackCertain      {@code !CarTrack.uncertain()}
     * @param wallStartOffPathM distance of the wall's first point from the road ahead of the car
     *                          ({@link CarTrack#distanceToPathAhead}), 999 when unknown
     * @return whether a wall may be shown now
     */
    boolean step(float dtS, boolean trackCertain, float wallStartOffPathM) {
        return step(dtS, trackCertain, trackCertain, wallStartOffPathM);
    }

    /**
     * Variant separating hard track certainty (off-road/candidate/misses -> instant close) from transient
     * render lag (debounced by {@link #GRACE_S} once open, still required to open).
     */
    boolean step(float dtS, boolean hardCertain, boolean lagOk, float wallStartOffPathM) {
        if (!hardCertain) sinceOpenS = 1e9f; // hard certainty lost: require full cold-start hold on recovery
        boolean good = hardCertain && lagOk && wallStartOffPathM <= MAX_OFF_PATH_M;
        if (good) {
            goodS += dtS;
            badS = 0f;
            float hold = sinceOpenS <= CHAIN_WINDOW_S ? Math.min(holdS, CHAIN_HOLD_S) : holdS;
            if (goodS >= hold) open = true;
        } else {
            goodS = 0f;
            badS += dtS;
            float grace = (!lagOk && wallStartOffPathM <= MAX_OFF_PATH_M) ? CANDIDATE_GRACE_S : GRACE_S;
            if (open && (!hardCertain || wallStartOffPathM > CLEAR_OFF_PATH_M || badS > grace)) {
                open = false; // hard uncertainty or clear off-path closes at once; transient wobble/lag closes after grace
                if (!lagOk && badS > grace) sinceOpenS = 1e9f;
            }
        }
        sinceOpenS = open ? 0f : Math.min(1e9f, sinceOpenS + dtS);
        return open;
    }

    void reset() {
        goodS = badS = 0f;
        sinceOpenS = 1e9f;
        open = false;
    }
}
