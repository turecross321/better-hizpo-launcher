package dev.hizpo.launcher;

/**
 * A distance-to-the-turn that counts down smoothly. Android Auto sends the distance about once a second and in coarse
 * steps; shown as it comes it jumps and looks laggy. This runs a continuous estimate: between messages the estimate
 * falls with the car's real speed, and a new message only nudges it:
 * <ul>
 * <li>a value a few metres below the estimate pulls it down, eased over half a second;</li>
 * <li>a value above it is ignored (the message is rounded, and the count never goes up), unless it is far above (a
 * different maneuver, a re-route) or the maneuver itself changed: then it snaps;</li>
 * <li>the message is already a little old when it arrives, so its value is brought forward by the speed times that.</li>
 * </ul>
 * Pure, tested without a screen.
 */
final class DistanceCountdown {
    static final float SNAP_UP_M = 40f;     // a message this far above the estimate is a new situation
    static final float DEAD_BAND_M = 3f;    // closer than this to the estimate: nothing to correct
    static final float EASE_S = 0.5f;       // time constant of a correction
    static final float LATENCY_S = 0.4f;    // how old a message is on arrival

    private float est = Float.NaN, target = Float.NaN;
    private int key = Integer.MIN_VALUE;
    private long lastMs;

    boolean known() { return !Float.isNaN(est); }

    /** Metres, or -1 when nothing is known. */
    float metres() { return known() ? est : -1f; }

    /** A message arrived: {@code key} identifies the maneuver, {@code meters} is its distance (-1 unknown). */
    void update(int key, int meters, float speedMps, long nowMs) {
        if (meters < 0) {
            est = target = Float.NaN;
            this.key = key;
            return;
        }
        float adj = Math.max(0f, meters - Math.max(0f, speedMps) * LATENCY_S);
        if (key != this.key || !known() || adj - est > SNAP_UP_M) {
            this.key = key;
            est = meters;
            target = Float.NaN;
            lastMs = nowMs;
            return;
        }
        float err = adj - est;
        target = err < -DEAD_BAND_M ? adj : Float.NaN;
    }

    /** Advances to {@code nowMs} at {@code speedMps}; returns the estimate (metres, never negative, -1 unknown). */
    float step(long nowMs, float speedMps) {
        if (!known()) {
            lastMs = nowMs;
            return -1f;
        }
        float dt = Math.max(0f, Math.min((nowMs - lastMs) / 1000f, 0.5f));
        lastMs = nowMs;
        est = Math.max(0f, est - Math.max(0f, speedMps) * dt);
        if (!Float.isNaN(target)) {
            if (target >= est) {
                target = Float.NaN;
            } else {
                est += (target - est) * (1f - (float) Math.exp(-dt / EASE_S));
                if (est - target < 0.4f) target = Float.NaN;
            }
        }
        return est;
    }

    /** What to show for {@code m} metres: {number, unit}. "Now" close to the turn; 5 m steps below 100 m, 10 m steps below 1 km. */
    static String[] format(float m) {
        if (m < 0f) return new String[]{"", ""};
        if (m < 12f) return new String[]{"Now", ""};
        if (m < 100f) return new String[]{String.valueOf(Math.round(m / 5f) * 5), "m"};
        if (m < 1000f) return new String[]{String.valueOf(Math.min(1000, Math.round(m / 10f) * 10)), "m"};
        if (m < 10_000f) return new String[]{String.format(java.util.Locale.US, "%.1f", Math.floor(m / 100f) / 10f), "km"};
        return new String[]{String.valueOf(Math.round(m / 1000f)), "km"};
    }

    /** Whether Android Auto's own text is in metric units, so that the estimate can replace it. */
    static boolean metric(String aaText) {
        if (aaText == null) return true;
        String s = aaText.toLowerCase(java.util.Locale.ROOT);
        return !(s.contains("mi") || s.contains("ft") || s.contains("yd"));
    }
}
