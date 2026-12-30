package dev.hizpo.launcher;

import java.util.Locale;
import java.util.Objects;

/**
 * Pure-Java immutable road-hazard state published by an optional {@link RoadRiskProvider}.
 * Uses international terminology with zero regional coupling.
 */
final class RoadRiskState {
    enum Severity { NONE, CAUTION, DANGER }

    enum HazardKind { NONE, ICE, WILDLIFE, INCIDENT, WEATHER }

    static final RoadRiskState INACTIVE = new RoadRiskState(
            false, 0, Severity.NONE, HazardKind.NONE,
            false, "", "", -1, null, "", 0L);

    final boolean active;
    final int score;
    final Severity severity;
    final HazardKind hazard;
    final boolean iceConfirmed;
    final String headline;
    final String detail;
    final int distanceM;
    final String spokenAlert;
    final String sourceName;
    final long updatedAtMs;

    RoadRiskState(boolean active, int score, Severity severity, HazardKind hazard,
            boolean iceConfirmed, String headline, String detail, int distanceM,
            String spokenAlert, String sourceName, long updatedAtMs) {
        this.active = active;
        this.score = Math.max(0, Math.min(10, score));
        this.severity = severity != null ? severity : Severity.NONE;
        this.hazard = hazard != null ? hazard : HazardKind.NONE;
        this.iceConfirmed = iceConfirmed;
        this.headline = headline != null ? headline : "";
        this.detail = detail != null ? detail : "";
        this.distanceM = distanceM >= 0 ? distanceM : -1;
        this.spokenAlert = (spokenAlert != null && !spokenAlert.isEmpty()) ? spokenAlert : null;
        this.sourceName = sourceName != null ? sourceName : "";
        this.updatedAtMs = updatedAtMs;
    }

    /** True when the state warrants displaying the non-intrusive top-right hazard pill. */
    boolean isElevated() {
        return active && (score >= 4 || iceConfirmed || hazard == HazardKind.INCIDENT);
    }

    static Severity severityForScore(int score) {
        if (score >= 7) return Severity.DANGER;
        if (score >= 4) return Severity.CAUTION;
        return Severity.NONE;
    }

    /** Parses debug {@code --es risk <spec>} intent extras; returns {@code null} if unknown or empty. */
    static RoadRiskState parseDebug(String spec) {
        if (spec == null) return null;
        String clean = spec.trim().toLowerCase(Locale.US);
        if (clean.isEmpty()) return null;
        switch (clean) {
            case "off":
            case "clear":
            case "none":
                return INACTIVE;
            case "ice":
                return new RoadRiskState(
                        true, 8, Severity.DANGER, HazardKind.ICE,
                        true,
                        "Slippery road \u00b7 400 m",
                        "Ice measured on road\nBridge freezes first",
                        400,
                        "Slippery road ahead in 400 meters",
                        "debug", 0L);
            case "frost":
                return new RoadRiskState(
                        true, 5, Severity.CAUTION, HazardKind.ICE,
                        false,
                        "Frost risk ahead",
                        "Road surface near 0\u00b0C\nWatch bridges and shade",
                        -1,
                        null,
                        "debug", 0L);
            case "wildlife":
                return new RoadRiskState(
                        true, 7, Severity.DANGER, HazardKind.WILDLIFE,
                        false,
                        "Wildlife risk \u00b7 dusk",
                        "High wildlife activity here\nDusk: animals active",
                        1200,
                        null,
                        "debug", 0L);
            case "incident":
                return new RoadRiskState(
                        true, 8, Severity.DANGER, HazardKind.INCIDENT,
                        false,
                        "Accident \u00b7 600 m",
                        "Traffic accident reported ahead",
                        600,
                        null,
                        "debug", 0L);
            case "weather":
                return new RoadRiskState(
                        true, 6, Severity.CAUTION, HazardKind.WEATHER,
                        false,
                        "Weather warning",
                        "Heavy wind and snow alert",
                        -1,
                        null,
                        "debug", 0L);
            default:
                return null;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RoadRiskState)) return false;
        RoadRiskState that = (RoadRiskState) o;
        return active == that.active
                && score == that.score
                && iceConfirmed == that.iceConfirmed
                && distanceM == that.distanceM
                && updatedAtMs == that.updatedAtMs
                && severity == that.severity
                && hazard == that.hazard
                && headline.equals(that.headline)
                && detail.equals(that.detail)
                && Objects.equals(spokenAlert, that.spokenAlert)
                && sourceName.equals(that.sourceName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(active, score, severity, hazard, iceConfirmed,
                headline, detail, distanceM, spokenAlert, sourceName, updatedAtMs);
    }

    @Override
    public String toString() {
        return "RoadRiskState{active=" + active + ", score=" + score + ", severity=" + severity
                + ", hazard=" + hazard + ", iceConfirmed=" + iceConfirmed
                + ", headline='" + headline + "'}";
    }
}
