package dev.hizpo.launcher;

/**
 * Fail-safe speed limit provider interface for the Driving Mode HUD (docs/gps-speed-and-limit.md §2).
 * Pure Java (zero Android imports).
 *
 * <p>Production defaults to {@link #NONE} until the offline OSM hazard pack is plugged in, while
 * {@link Debug} allows immediate testing via {@code --es limit <kph|off>}.
 */
interface SpeedLimitLookup {
    float MAX_ACCURACY_M = 15f;
    long MAX_FIX_AGE_MS = 3_000L;
    long HOLD_GRACE_MS = 2_000L;

    enum Confidence { NONE, EXACT, DEBUG }

    final class Query {
        final double latDeg, lonDeg;
        final float headingDeg;
        final boolean hasHeading;
        final float horizAccuracyM;
        final float speedMps;
        final long fixElapsedMs;

        Query(double latDeg, double lonDeg, float headingDeg, boolean hasHeading,
              float horizAccuracyM, float speedMps, long fixElapsedMs) {
            this.latDeg = latDeg;
            this.lonDeg = lonDeg;
            this.headingDeg = headingDeg;
            this.hasHeading = hasHeading;
            this.horizAccuracyM = horizAccuracyM;
            this.speedMps = speedMps;
            this.fixElapsedMs = fixElapsedMs;
        }
    }

    final class Result {
        static final Result UNKNOWN = new Result(0, Confidence.NONE, "", 0L, false);

        /** Speed limit in km/h; {@code <= 0} means unknown (hide sign). */
        final int limitKph;
        final Confidence confidence;
        final String source;
        /** {@code elapsedRealtime} after which the HUD must hide if not refreshed. */
        final long validUntilMs;
        /** True when the matched road carries an international priority-road designation (Vienna B3/B4). */
        final boolean priorityRoad;

        Result(int limitKph, Confidence confidence, String source, long validUntilMs) {
            this(limitKph, confidence, source, validUntilMs, false);
        }

        Result(int limitKph, Confidence confidence, String source, long validUntilMs, boolean priorityRoad) {
            this.limitKph = limitKph;
            this.confidence = confidence != null ? confidence : Confidence.NONE;
            this.source = source != null ? source : "";
            this.validUntilMs = validUntilMs;
            this.priorityRoad = priorityRoad;
        }

        boolean isKnown() {
            return limitKph > 0 && confidence != Confidence.NONE;
        }

        boolean hasRoadInfo() {
            return isKnown() || priorityRoad;
        }
    }

    Result lookup(Query query);

    SpeedLimitLookup NONE = query -> Result.UNKNOWN;

    /** Wrapper supporting {@code --es limit <kph|off>} debug overrides over any delegate. */
    final class Debug implements SpeedLimitLookup {
        private final SpeedLimitLookup delegate;
        private volatile Result overrideResult = Result.UNKNOWN;

        Debug(SpeedLimitLookup delegate) {
            this.delegate = delegate != null ? delegate : NONE;
        }

        void setLimitKph(int limitKph) {
            overrideResult = limitKph > 0
                    ? new Result(limitKph, Confidence.DEBUG, "debug", Long.MAX_VALUE)
                    : Result.UNKNOWN;
        }

        int getOverrideLimitKph() {
            return overrideResult.limitKph;
        }

        @Override public Result lookup(Query query) {
            Result dbg = overrideResult;
            if (dbg.isKnown()) return dbg;
            if (query == null) return Result.UNKNOWN;
            Result r = delegate.lookup(query);
            return r != null ? r : Result.UNKNOWN;
        }
    }
}
