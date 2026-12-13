package dev.hizpo.launcher;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java offline fuel reach evaluator and forward gas-station filter.
 * Keeps all geometry and range math off the UI and GL threads so it can be unit-tested on the JVM.
 */
final class FuelFinder {
    private FuelFinder() {}

    static final float AHEAD_MAX_ANGLE_DEG = 60f;
    static final int OK_MARGIN_KM = 50;
    private static final double METERS_PER_DEG_LAT = 111_320.0;

    enum FuelReach {
        UNKNOWN,
        OK,
        TIGHT,
        SHORT
    }

    static final class Reach {
        final FuelReach status;
        final int marginKm;
        final String label;

        Reach(FuelReach status, int marginKm, String label) {
            this.status = status != null ? status : FuelReach.UNKNOWN;
            this.marginKm = marginKm;
            this.label = label != null ? label : "";
        }
    }

    static final class Station {
        final String name;
        final double lat;
        final double lon;
        final float distanceM;
        final float aheadM;

        Station(String name, double lat, double lon) {
            this(name, lat, lon, 0f, 0f);
        }

        Station(String name, double lat, double lon, float distanceM, float aheadM) {
            this.name = name != null && !name.isEmpty() ? name : "Fuel station";
            this.lat = lat;
            this.lon = lon;
            this.distanceM = distanceM;
            this.aheadM = aheadM;
        }
    }

    /**
     * Evaluates whether live CAN fuel range ({@code rangeKm}) can reach a trip with
     * {@code remainingMeters} left.
     * Handles PSA BSI blanking ({@link HomeState#NONE} or {@code <= 0}) by returning {@link FuelReach#UNKNOWN}.
     */
    static Reach evaluateReach(int rangeKm, int remainingMeters) {
        if (rangeKm == HomeState.NONE || rangeKm <= 0 || remainingMeters < 0) {
            return new Reach(FuelReach.UNKNOWN, 0, "");
        }
        double exactMarginKm = rangeKm - (remainingMeters / 1000.0);
        int marginKm = (int) Math.floor(exactMarginKm);
        if (exactMarginKm >= OK_MARGIN_KM) {
            return new Reach(FuelReach.OK, marginKm, "Fuel OK");
        }
        if (exactMarginKm >= 0.0) {
            return new Reach(FuelReach.TIGHT, marginKm, "Tight fuel");
        }
        return new Reach(FuelReach.SHORT, marginKm, "Refuel \u00b7 " + marginKm + " km");
    }

    /**
     * Filters {@code stations} to those within {@code maxDistM} and within +/-60 degrees ahead of
     * {@code headingDeg} from ({@code carLat}, {@code carLon}), sorted nearest first.
     */
    static List<Station> findAhead(List<Station> stations, double carLat, double carLon,
                                   float headingDeg, float maxDistM) {
        if (stations == null || stations.isEmpty() || maxDistM <= 0f
                || Double.isNaN(carLat) || Double.isNaN(carLon) || Float.isNaN(headingDeg)) {
            return Collections.emptyList();
        }
        double cosLat = Math.cos(Math.toRadians(carLat));
        if (cosLat <= 1e-6) return Collections.emptyList();
        double headRad = Math.toRadians(headingDeg);
        double hx = Math.sin(headRad);
        double hy = Math.cos(headRad);

        List<Station> out = new ArrayList<>();
        for (int i = 0, n = stations.size(); i < n; i++) {
            Station s = stations.get(i);
            if (s == null || Double.isNaN(s.lat) || Double.isNaN(s.lon)) continue;
            double dx = (s.lon - carLon) * METERS_PER_DEG_LAT * cosLat;
            double dy = (s.lat - carLat) * METERS_PER_DEG_LAT;
            double distM = Math.hypot(dx, dy);
            if (distM <= 0.0 || distM > maxDistM) continue;
            double aheadM = dx * hx + dy * hy;
            if (aheadM <= 0.0) continue;
            double bearingDeg = Math.toDegrees(Math.atan2(dx, dy));
            if (Math.abs(angleDiffDeg(bearingDeg, headingDeg)) > AHEAD_MAX_ANGLE_DEG) continue;
            out.add(new Station(s.name, s.lat, s.lon, (float) distM, (float) aheadM));
        }
        Collections.sort(out, NEAREST_FIRST);
        return out;
    }

    /** Formats a short hint like {@code "St1 · 1.2 km"} or {@code "St1 · 350 m"}. */
    static String formatStationHint(Station s) {
        if (s == null) return "";
        String dist = formatMeters(Math.round(s.distanceM));
        return s.name + " \u00b7 " + dist;
    }

    static String formatMeters(int meters) {
        if (meters < 0) return "";
        if (meters >= 10_000) return Math.round(meters / 1000f) + " km";
        if (meters >= 1000) return String.format(Locale.US, "%.1f km", meters / 1000f);
        return meters + " m";
    }

    private static float angleDiffDeg(double a, double b) {
        return (float) (((a - b) % 360.0 + 540.0) % 360.0 - 180.0);
    }

    private static final Comparator<Station> NEAREST_FIRST = (a, b) -> {
        int c = Float.compare(a.distanceM, b.distanceM);
        return c != 0 ? c : Float.compare(a.aheadM, b.aheadM);
    };
}
