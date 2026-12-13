package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * Fuel price preferences and pure-Java trip/refuel cost helpers for the 206 CC (50 L tank).
 * Persists user settings in the shared {@code "home"} SharedPreferences file.
 */
final class FuelPrefs {
    static final String PREFS_NAME = "home";
    static final String KEY_FUEL_TYPE = "fuel_type";
    static final String KEY_PRICE_PER_LITER = "fuel_price_per_liter";
    static final String KEY_CURRENCY = "fuel_currency";

    static final String DEFAULT_FUEL_TYPE = "95";
    static final String[] FUEL_TYPES = {"95", "98", "Diesel", "E85"};

    static final String CURRENCY_KR = "kr";
    static final String CURRENCY_EUR = "\u20ac";

    static final float TANK_LITERS = 50f;
    static final float MIN_REFUEL_LITERS = 5f;
    static final int LOW_RANGE_KM = 120;

    private FuelPrefs() {}

    private static SharedPreferences prefs(Context c) {
        Context app = c.getApplicationContext();
        return (app != null ? app : c).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static String fuelType(Context c) {
        return normalizeFuelType(prefs(c).getString(KEY_FUEL_TYPE, DEFAULT_FUEL_TYPE));
    }

    static void setFuelType(Context c, String fuelType) {
        prefs(c).edit().putString(KEY_FUEL_TYPE, normalizeFuelType(fuelType)).apply();
    }

    static float pricePerLiter(Context c) {
        float price = prefs(c).getFloat(KEY_PRICE_PER_LITER, 0f);
        if (Float.isNaN(price) || Float.isInfinite(price) || price <= 0f) return 0f;
        return price;
    }

    static void setPricePerLiter(Context c, float pricePerLiter) {
        float clean = Float.isNaN(pricePerLiter) || Float.isInfinite(pricePerLiter) || pricePerLiter <= 0f
                ? 0f : pricePerLiter;
        prefs(c).edit().putFloat(KEY_PRICE_PER_LITER, clean).apply();
    }

    static String currency(Context c) {
        String saved = prefs(c).getString(KEY_CURRENCY, null);
        if (saved == null || saved.trim().isEmpty()) return defaultCurrency();
        return normalizeCurrency(saved);
    }

    static void setCurrency(Context c, String currency) {
        prefs(c).edit().putString(KEY_CURRENCY, normalizeCurrency(currency)).apply();
    }

    static String defaultCurrency() {
        return defaultCurrency(Locale.getDefault());
    }

    static String defaultCurrency(Locale locale) {
        if (locale == null) return CURRENCY_EUR;
        String country = locale.getCountry();
        if ("SE".equalsIgnoreCase(country) || "NO".equalsIgnoreCase(country) || "DK".equalsIgnoreCase(country)) {
            return CURRENCY_KR;
        }
        return CURRENCY_EUR;
    }

    static String normalizeFuelType(String fuelType) {
        if (fuelType == null) return DEFAULT_FUEL_TYPE;
        String trimmed = fuelType.trim();
        for (String t : FUEL_TYPES) {
            if (t.equalsIgnoreCase(trimmed)) return t;
        }
        return DEFAULT_FUEL_TYPE;
    }

    static String normalizeCurrency(String currency) {
        if (currency == null) return defaultCurrency();
        String trimmed = currency.trim();
        if (CURRENCY_KR.equalsIgnoreCase(trimmed) || "SEK".equalsIgnoreCase(trimmed)
                || "NOK".equalsIgnoreCase(trimmed) || "DKK".equalsIgnoreCase(trimmed)) {
            return CURRENCY_KR;
        }
        if (CURRENCY_EUR.equals(trimmed) || "EUR".equalsIgnoreCase(trimmed)) {
            return CURRENCY_EUR;
        }
        return defaultCurrency();
    }

    /**
     * Estimates fuel cost for a trip distance and average consumption, or {@code -1f} if any input
     * is invalid or non-positive.
     */
    static float tripCost(float distanceKm, float avgLPer100, float pricePerL) {
        if (Float.isNaN(distanceKm) || Float.isInfinite(distanceKm) || distanceKm <= 0f) return -1f;
        if (Float.isNaN(avgLPer100) || Float.isInfinite(avgLPer100) || avgLPer100 <= 0f) return -1f;
        if (Float.isNaN(pricePerL) || Float.isInfinite(pricePerL) || pricePerL <= 0f) return -1f;
        return (avgLPer100 / 100f) * distanceKm * pricePerL;
    }

    /**
     * Estimates refuel cost for a 50 L tank when remaining range is at most {@value #LOW_RANGE_KM} km.
     * Remaining fuel is estimated from {@code rangeKm * avgLPer100 / 100f}, so liters to fill is
     * {@code 50f - (rangeKm * avgLPer100 / 100f)} clamped to {@code [5f, 50f]}.
     * Returns {@code -1f} when {@code rangeKm > 120} or any input is invalid.
     */
    static float refuelCost(int rangeKm, float avgLPer100, float pricePerL) {
        if (rangeKm == HomeState.NONE || rangeKm <= 0 || rangeKm > LOW_RANGE_KM) return -1f;
        if (Float.isNaN(avgLPer100) || Float.isInfinite(avgLPer100) || avgLPer100 <= 0f) return -1f;
        if (Float.isNaN(pricePerL) || Float.isInfinite(pricePerL) || pricePerL <= 0f) return -1f;
        float estLiters = TANK_LITERS - (rangeKm * avgLPer100 / 100f);
        if (estLiters < MIN_REFUEL_LITERS) estLiters = MIN_REFUEL_LITERS;
        else if (estLiters > TANK_LITERS) estLiters = TANK_LITERS;
        return estLiters * pricePerL;
    }

    /** Formats a positive fuel cost amount, e.g. {@code "~42 kr"} or {@code "~€4.50"}. */
    static String formatCost(float amount, String currency) {
        if (Float.isNaN(amount) || Float.isInfinite(amount) || amount <= 0f) return "";
        String cur = normalizeCurrency(currency);
        if (CURRENCY_KR.equals(cur)) {
            return "~" + Math.round(amount) + " " + CURRENCY_KR;
        }
        return String.format(Locale.US, "~" + CURRENCY_EUR + "%.2f", amount);
    }
}
