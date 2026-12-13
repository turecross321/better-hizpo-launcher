package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * Global Metric / Imperial unit preference and pure-Java conversion helpers.
 * Persists {@code "units_imperial"} in {@code SharedPreferences("home")} while keeping an
 * in-memory {@code volatile} flag so {@code onDraw} and hot paths do zero disk/pref reads and
 * zero allocations.
 */
final class Units {
    static final String PREFS_NAME = "home";
    static final String KEY_IMPERIAL = "units_imperial";

    private static final float KM_TO_MI = 0.621371f;
    private static final float METERS_TO_FEET = 3.28084f;
    private static final float METERS_PER_MILE = 1609.344f;
    private static final float MPG_NUMERATOR = 235.21458f;

    private static volatile boolean loaded;
    private static volatile boolean imperial;

    private Units() {}

    static void load(Context c) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        SharedPreferences prefs = (app != null ? app : c).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        imperial = prefs.getBoolean(KEY_IMPERIAL, false);
        loaded = true;
    }

    static boolean isImperial(Context c) {
        if (!loaded && c != null) load(c);
        return imperial;
    }

    static boolean isImperial() {
        return imperial;
    }

    static void setImperial(Context c, boolean imp) {
        imperial = imp;
        loaded = true;
        if (c != null) {
            Context app = c.getApplicationContext();
            (app != null ? app : c).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_IMPERIAL, imp).apply();
        }
    }

    static int speed(int kmh, boolean imp) {
        return imp ? Math.round(kmh * KM_TO_MI) : kmh;
    }

    static float speedF(float kmh, boolean imp) {
        return imp ? kmh * KM_TO_MI : kmh;
    }

    static String speedUnit(boolean imp) {
        return imp ? "mph" : "km/h";
    }

    static int distanceKm(int km, boolean imp) {
        return imp ? Math.round(km * KM_TO_MI) : km;
    }

    static float distanceKmF(float km, boolean imp) {
        return imp ? km * KM_TO_MI : km;
    }

    static String distanceKmUnit(boolean imp) {
        return imp ? "mi" : "km";
    }

    static String formatNavDistance(int meters, boolean imp) {
        if (meters < 0) return "";
        if (!imp) {
            if (meters >= 10_000) return Math.round(meters / 1000f) + " km";
            if (meters >= 1000) return String.format(Locale.US, "%.1f km", meters / 1000f);
            return meters + " m";
        }
        float miles = meters / METERS_PER_MILE;
        if (miles < 0.2f) {
            int feet = Math.round((meters * METERS_TO_FEET) / 50f) * 50;
            if (meters > 0 && feet == 0) feet = Math.round(meters * METERS_TO_FEET);
            return feet + " ft";
        }
        if (miles >= 10f) return Math.round(miles) + " mi";
        return String.format(Locale.US, "%.1f mi", miles);
    }

    static int tempC(int c, boolean imp) {
        return imp ? Math.round(c * 9f / 5f + 32f) : c;
    }

    static String tempUnit(boolean imp) {
        return imp ? "\u00b0F" : "\u00b0C";
    }

    static float fuelConsumption(float lPer100Km, boolean imp) {
        if (!imp) return lPer100Km;
        if (Float.isNaN(lPer100Km) || Float.isInfinite(lPer100Km) || lPer100Km <= 0f) return 0f;
        return MPG_NUMERATOR / lPer100Km;
    }

    static String fuelUnit(boolean imp) {
        return imp ? "mpg" : "L/100km";
    }
}
