package dev.hizpo.launcher;

/**
 * Pure-Java state tracker for international Vienna Convention priority-road signage
 * ({@link State#PRIORITY} for B3/B4, {@link State#ENDED} for B5).
 *
 * <p>Applies calm distance/fix hysteresis so single noisy GPS fixes never flicker the HUD:
 * enters {@code PRIORITY} after ~15 m (or 2 consecutive matched fixes), transitions to
 * {@code ENDED} after ~25 m off a priority road, holds {@code ENDED} for 5 s (or 80 m),
 * and resets to {@code NONE} on stale (&gt;10 s) or low-accuracy GPS.
 */
final class PriorityRoadTracker {
    enum State { NONE, PRIORITY, ENDED }

    static final float ENTER_DIST_M = 15f;
    static final int ENTER_FIXES = 2;
    static final float EXIT_DIST_M = 25f;
    static final long ENDED_HOLD_MS = 5_000L;
    static final float ENDED_HOLD_DIST_M = 80f;
    static final long STALE_GPS_MS = 10_000L;
    private static final float MAX_STEP_M = 200f;

    private State state = State.NONE;
    private State debugOverride;

    private double lastLat = Double.NaN;
    private double lastLon = Double.NaN;
    private long lastValidFixMs = -1L;

    private int enterFixes;
    private float enterDistM;
    private float offDistM;
    private long endedAtMs;
    private float endedDistM;

    synchronized void setDebugOverride(State override) {
        this.debugOverride = override;
    }

    synchronized State effectiveState() {
        return debugOverride != null ? debugOverride : state;
    }

    synchronized State update(double latDeg, double lonDeg, float horizAccuracyM,
                              boolean priorityMatched, long fixElapsedMs, long nowElapsedMs) {
        boolean fixFresh = (nowElapsedMs - fixElapsedMs) <= STALE_GPS_MS;
        boolean accGood = horizAccuracyM > 0f && horizAccuracyM <= SpeedLimitLookup.MAX_ACCURACY_M;
        boolean coordsValid = !Double.isNaN(latDeg) && !Double.isNaN(lonDeg)
                && !Double.isInfinite(latDeg) && !Double.isInfinite(lonDeg);
        boolean gapStale = lastValidFixMs >= 0L && (nowElapsedMs - lastValidFixMs) > STALE_GPS_MS;

        if (!coordsValid || !accGood || !fixFresh) {
            resetInternal();
            return effectiveState();
        }
        if (gapStale) {
            resetInternal();
        }

        float stepM = 0f;
        boolean jumped = false;
        if (!Double.isNaN(lastLat) && !Double.isNaN(lastLon)) {
            stepM = distanceMeters(lastLat, lastLon, latDeg, lonDeg);
            if (stepM > MAX_STEP_M) {
                jumped = true;
                stepM = 0f;
            }
        }
        lastLat = latDeg;
        lastLon = lonDeg;
        lastValidFixMs = nowElapsedMs;

        if (jumped) {
            enterFixes = 0;
            enterDistM = 0f;
            offDistM = 0f;
            if (state == State.ENDED) {
                state = State.NONE;
                endedAtMs = 0L;
                endedDistM = 0f;
            }
        }

        if (state == State.NONE || state == State.ENDED) {
            if (priorityMatched) {
                offDistM = 0f;
                enterFixes++;
                if (enterFixes > 1) {
                    enterDistM += stepM;
                }
                if (enterFixes >= ENTER_FIXES || enterDistM >= ENTER_DIST_M) {
                    state = State.PRIORITY;
                    endedAtMs = 0L;
                    endedDistM = 0f;
                } else if (state == State.ENDED) {
                    endedDistM += stepM;
                    if ((nowElapsedMs - endedAtMs) >= ENDED_HOLD_MS || endedDistM >= ENDED_HOLD_DIST_M) {
                        state = State.NONE;
                        endedAtMs = 0L;
                        endedDistM = 0f;
                    }
                }
            } else {
                enterFixes = 0;
                enterDistM = 0f;
                if (state == State.ENDED) {
                    endedDistM += stepM;
                    if ((nowElapsedMs - endedAtMs) >= ENDED_HOLD_MS || endedDistM >= ENDED_HOLD_DIST_M) {
                        state = State.NONE;
                        endedAtMs = 0L;
                        endedDistM = 0f;
                    }
                }
            }
        } else { // State.PRIORITY
            if (priorityMatched) {
                offDistM = 0f;
            } else {
                offDistM += stepM;
                if (offDistM >= EXIT_DIST_M) {
                    state = State.ENDED;
                    endedAtMs = nowElapsedMs;
                    endedDistM = 0f;
                    enterFixes = 0;
                    enterDistM = 0f;
                }
            }
        }

        return effectiveState();
    }

    synchronized State checkStaleness(long nowElapsedMs) {
        if (lastValidFixMs >= 0L && (nowElapsedMs - lastValidFixMs) > STALE_GPS_MS) {
            resetInternal();
        } else if (state == State.ENDED && (nowElapsedMs - endedAtMs) >= ENDED_HOLD_MS) {
            state = State.NONE;
            endedAtMs = 0L;
            endedDistM = 0f;
        }
        return effectiveState();
    }

    synchronized void reset() {
        resetInternal();
    }

    private void resetInternal() {
        state = State.NONE;
        lastLat = Double.NaN;
        lastLon = Double.NaN;
        lastValidFixMs = -1L;
        enterFixes = 0;
        enterDistM = 0f;
        offDistM = 0f;
        endedAtMs = 0L;
        endedDistM = 0f;
    }

    static float distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6_371_000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat * 0.5) * Math.sin(dLat * 0.5)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon * 0.5) * Math.sin(dLon * 0.5);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return (float) (r * c);
    }
}
