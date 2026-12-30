package dev.hizpo.launcher;

import java.util.Locale;
import java.util.Objects;

/**
 * Pure-Java immutable snapshot of current weather conditions for both the 3D car stage FX
 * ({@link WeatherStageLayer}) and the top-left rail weather indicator ({@link RailView}).
 */
final class WeatherState {
    enum Kind {
        NONE,
        CLEAR,
        PARTLY_CLOUDY,
        CLOUDY,
        FOG,
        DRIZZLE,
        RAIN,
        HEAVY_RAIN,
        STORM,
        SNOW,
        HEAVY_SNOW
    }

    static final WeatherState INACTIVE = new WeatherState(Kind.NONE, Float.NaN, 0f, true, false);

    final Kind kind;
    final float tempC;
    final float windKmh;
    final boolean isDay;
    final boolean active;

    WeatherState(Kind kind, float tempC, float windKmh, boolean isDay, boolean active) {
        Kind resolved = kind != null ? kind : Kind.NONE;
        this.kind = resolved;
        this.tempC = Float.isInfinite(tempC) ? Float.NaN : tempC;
        this.windKmh = (Float.isNaN(windKmh) || Float.isInfinite(windKmh) || windKmh < 0f) ? 0f : windKmh;
        this.isDay = isDay;
        this.active = active && resolved != Kind.NONE;
    }

    /**
     * Maps Open-Meteo WMO weather interpretation codes ({@code 0..99}) to {@link Kind}.
     * Unknown or negative codes map to {@link Kind#NONE}.
     */
    static Kind fromWmoCode(int wmoCode) {
        if (wmoCode == 0) return Kind.CLEAR;
        if (wmoCode == 1 || wmoCode == 2) return Kind.PARTLY_CLOUDY;
        if (wmoCode == 3) return Kind.CLOUDY;
        if (wmoCode == 45 || wmoCode == 48) return Kind.FOG;
        if (wmoCode >= 51 && wmoCode <= 57) return Kind.DRIZZLE;
        if (wmoCode == 61 || wmoCode == 63 || wmoCode == 80 || wmoCode == 81) return Kind.RAIN;
        if (wmoCode == 65 || wmoCode == 66 || wmoCode == 67 || wmoCode == 82) return Kind.HEAVY_RAIN;
        if (wmoCode == 71 || wmoCode == 73 || wmoCode == 77 || wmoCode == 85) return Kind.SNOW;
        if (wmoCode == 75 || wmoCode == 86) return Kind.HEAVY_SNOW;
        if (wmoCode >= 95 && wmoCode <= 99) return Kind.STORM;
        return Kind.NONE;
    }

    /** Converts a {@link CarBridgeClient.WeatherSnapshot} into an immutable {@link WeatherState}. */
    static WeatherState fromSnapshot(CarBridgeClient.WeatherSnapshot snap) {
        if (snap == null) return INACTIVE;
        Kind kind = fromWmoCode(snap.weatherCode);
        if (kind == Kind.NONE) return INACTIVE;
        return new WeatherState(kind, (float) snap.temperatureC, (float) snap.windKmh, snap.isDay, true);
    }

    /**
     * Parses a debug weather override string from ADB {@code --es weather <spec>}.
     * Supports {@code off}, {@code clear}, {@code partly_cloudy}, {@code cloudy}, {@code fog},
     * {@code drizzle}, {@code rain}, {@code heavy_rain}, {@code storm}, {@code snow},
     * {@code heavy_snow}, and numeric WMO codes. Returns {@code null} if unrecognized.
     */
    static WeatherState parseDebug(String spec) {
        if (spec == null) return null;
        String clean = spec.trim().toLowerCase(Locale.US);
        if (clean.isEmpty()) return null;
        switch (clean) {
            case "off":
            case "none":
                return INACTIVE;
            case "clear":
            case "sun":
            case "sunny":
                return new WeatherState(Kind.CLEAR, 22f, 8f, true, true);
            case "partly_cloudy":
            case "partlycloudy":
            case "partly":
                return new WeatherState(Kind.PARTLY_CLOUDY, 18f, 12f, true, true);
            case "cloudy":
            case "overcast":
                return new WeatherState(Kind.CLOUDY, 14f, 14f, true, true);
            case "fog":
            case "mist":
                return new WeatherState(Kind.FOG, 8f, 4f, true, true);
            case "drizzle":
                return new WeatherState(Kind.DRIZZLE, 11f, 14f, true, true);
            case "rain":
                return new WeatherState(Kind.RAIN, 10f, 22f, true, true);
            case "heavy_rain":
            case "heavyrain":
            case "downpour":
                return new WeatherState(Kind.HEAVY_RAIN, 9f, 34f, true, true);
            case "storm":
            case "thunder":
            case "thunderstorm":
                return new WeatherState(Kind.STORM, 13f, 45f, true, true);
            case "snow":
                return new WeatherState(Kind.SNOW, -2f, 12f, true, true);
            case "heavy_snow":
            case "heavysnow":
            case "blizzard":
                return new WeatherState(Kind.HEAVY_SNOW, -5f, 28f, true, true);
            default:
                try {
                    int wmo = Integer.parseInt(clean);
                    Kind k = fromWmoCode(wmo);
                    if (k == Kind.NONE) return null;
                    float defaultTemp = (k == Kind.SNOW || k == Kind.HEAVY_SNOW) ? -2f : 12f;
                    float defaultWind = (k == Kind.STORM) ? 42f : (k == Kind.HEAVY_RAIN || k == Kind.HEAVY_SNOW ? 30f : 16f);
                    return new WeatherState(k, defaultTemp, defaultWind, true, true);
                } catch (NumberFormatException ignored) {
                    return null;
                }
        }
    }

    /** Normalized precipitation intensity in {@code [0, 1]} ({@code 0} when clear, cloudy, or fog). */
    float precipitationIntensity() {
        if (!active) return 0f;
        switch (kind) {
            case DRIZZLE:
                return 0.42f;
            case RAIN:
                return 0.72f;
            case HEAVY_RAIN:
                return 0.95f;
            case STORM:
                return 1.00f;
            case SNOW:
                return 0.68f;
            case HEAVY_SNOW:
                return 1.00f;
            default:
                return 0f;
        }
    }

    boolean isRainy() {
        return active && (kind == Kind.DRIZZLE || kind == Kind.RAIN
                || kind == Kind.HEAVY_RAIN || kind == Kind.STORM);
    }

    boolean isSnowy() {
        return active && (kind == Kind.SNOW || kind == Kind.HEAVY_SNOW);
    }

    boolean isFoggy() {
        return active && kind == Kind.FOG;
    }

    boolean isStormy() {
        return active && kind == Kind.STORM;
    }

    /** True when this weather state renders active 3D stage effects (rain, snow, storm, or fog). */
    boolean hasStageEffect() {
        return isRainy() || isSnowy() || isFoggy();
    }

    boolean hasTemp() {
        return active && !Float.isNaN(tempC) && !Float.isInfinite(tempC);
    }

    String label() {
        switch (kind) {
            case CLEAR: return "Clear";
            case PARTLY_CLOUDY: return "Partly Cloudy";
            case CLOUDY: return "Cloudy";
            case FOG: return "Fog";
            case DRIZZLE: return "Drizzle";
            case RAIN: return "Rain";
            case HEAVY_RAIN: return "Heavy Rain";
            case STORM: return "Storm";
            case SNOW: return "Snow";
            case HEAVY_SNOW: return "Heavy Snow";
            default: return "";
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof WeatherState)) return false;
        WeatherState that = (WeatherState) o;
        return active == that.active
                && isDay == that.isDay
                && kind == that.kind
                && Float.compare(that.windKmh, windKmh) == 0
                && ((Float.isNaN(tempC) && Float.isNaN(that.tempC))
                    || Float.compare(that.tempC, tempC) == 0);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, Float.isNaN(tempC) ? 0f : tempC, windKmh, isDay, active);
    }

    @Override
    public String toString() {
        return "WeatherState{" + kind + ", tempC=" + tempC + ", windKmh=" + windKmh
                + ", day=" + isDay + ", active=" + active + '}';
    }
}
