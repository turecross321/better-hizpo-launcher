package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.google.gson.Gson;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Offline speeding fine dataset, GPS country resolution, and bracket lookup for Driving Mode
 * (docs/speeding-fines-research.md).
 *
 * <p>Pure-Java parsing ({@link #parse(Reader)}), country resolution ({@link #resolveCountry}),
 * and fine lookup ({@link #lookup}) run without Android dependencies for unit testing.
 * Asset loading ({@link #loadAsync}) runs once off the main thread.
 */
final class SpeedingFines {
    static final String ASSET_NAME = "speeding_fines.json";
    static final String PREF_ENABLED = "finesEnabled";
    static final String PREF_COUNTRY = "finesCountry";
    static final String COUNTRY_AUTO = "AUTO";

    private static final String PREFS_NAME = "home";
    private static final double KMH_TO_MPH = 0.621371;
    private static final double ENCLAVE_MAX_AREA_DEG2 = 1.0;

    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "speeding-fines");
        t.setDaemon(true);
        return t;
    });
    private static volatile SpeedingFines shared;
    private static boolean loading;

    /** One speeding fine bracket inside a country schedule. */
    static final class Bracket {
        int overMin;
        int overMax;
        String label;
        boolean severe;
        boolean lowOnly;
        boolean highOnly;
    }

    /** One ISO-3166-1 alpha-2 country fine schedule from {@code speeding_fines.json}. */
    static final class Country {
        String code;
        String name;
        String currency;
        String unit;
        String updated;
        String conf;
        double[] bbox;
        double[][] bboxExtra;
        int lowLimitMax;
        boolean regional;
        boolean generic;
        String overBasis;
        List<Bracket> brackets;
    }

    /** Matched speeding fine result for HUD display (null when none applies). */
    static final class FineResult {
        final String label;
        final boolean severe;
        final int overKmh;
        final String countryCode;
        final String countryName;
        final String updatedDate;

        FineResult(String label, boolean severe, int overKmh,
                   String countryCode, String countryName, String updatedDate) {
            this.label = label != null ? label : "";
            this.severe = severe;
            this.overKmh = overKmh;
            this.countryCode = countryCode != null ? countryCode : "";
            this.countryName = countryName != null ? countryName : "";
            this.updatedDate = updatedDate != null ? updatedDate : "";
        }
    }

    private static final class DatasetJson {
        int schemaVersion;
        String updated;
        String note;
        List<Country> countries;
    }

    private final String updatedDate;
    private final String note;
    private final List<Country> countries;
    private final Map<String, Country> byCode;
    private String lastResolvedCode;

    private SpeedingFines(String updatedDate, String note, List<Country> countries) {
        this.updatedDate = updatedDate != null ? updatedDate : "";
        this.note = note != null ? note : "";
        List<Country> copy = new ArrayList<>(countries);
        copy.sort(Comparator.comparing(c -> c.name != null ? c.name : "", String.CASE_INSENSITIVE_ORDER));
        this.countries = Collections.unmodifiableList(copy);
        Map<String, Country> map = new HashMap<>(copy.size() * 2);
        for (Country c : copy) {
            if (c != null && c.code != null) {
                map.put(c.code.toUpperCase(Locale.US), c);
            }
        }
        this.byCode = Collections.unmodifiableMap(map);
    }

    /** Parses the speeding fines JSON dataset from a {@link Reader}. Pure Java, no Android calls. */
    static SpeedingFines parse(Reader reader) {
        if (reader == null) throw new IllegalArgumentException("reader == null");
        DatasetJson json = new Gson().fromJson(reader, DatasetJson.class);
        if (json == null || json.countries == null) {
            throw new IllegalStateException("Invalid speeding_fines.json dataset");
        }
        return new SpeedingFines(json.updated, json.note, json.countries);
    }

    /** Returns the app-wide loaded dataset, or {@code null} if {@link #loadAsync} has not finished yet. */
    static SpeedingFines shared() {
        return shared;
    }

    /**
     * Loads {@code assets/speeding_fines.json} once off the main thread and invokes {@code onReady}
     * on the main looper when available.
     */
    static void loadAsync(Context context, Runnable onReady) {
        Handler main = new Handler(Looper.getMainLooper());
        if (shared != null) {
            if (onReady != null) main.post(onReady);
            return;
        }
        final Context app = context.getApplicationContext();
        synchronized (SpeedingFines.class) {
            if (shared != null) {
                if (onReady != null) main.post(onReady);
                return;
            }
            if (loading) {
                if (onReady != null) {
                    IO_EXEC.execute(() -> {
                        if (shared != null) main.post(onReady);
                    });
                }
                return;
            }
            loading = true;
        }
        IO_EXEC.execute(() -> {
            try (InputStream in = app.getAssets().open(ASSET_NAME);
                 Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                shared = parse(reader);
            } catch (Exception ignored) {
                // Fail-safe: leave shared null so no misleading fine is ever shown.
            } finally {
                synchronized (SpeedingFines.class) {
                    loading = false;
                }
            }
            if (onReady != null && shared != null) {
                main.post(onReady);
            }
        });
    }

    /** Dataset-level verification date ({@code YYYY-MM-DD}). */
    String datasetUpdatedDate() {
        return updatedDate;
    }

    /** Top-level dataset disclaimer note for Settings metadata display. */
    String datasetNote() {
        return note;
    }

    /** Unmodifiable list of all loaded countries sorted by display name (for Settings picker). */
    List<Country> countries() {
        return countries;
    }

    /** Looks up a country by ISO-3166-1 alpha-2 code (case-insensitive), or returns {@code null}. */
    Country findCountry(String code) {
        if (code == null) return null;
        String norm = code.trim().toUpperCase(Locale.US);
        if (norm.isEmpty() || COUNTRY_AUTO.equals(norm)) return null;
        return byCode.get(norm);
    }

    /**
     * Resolves the active country using deterministic offline bbox rules:
     * manual override -> enclave microstate -> sticky hysteresis -> locale/centroid tie-breaker.
     */
    synchronized Country resolveCountry(double lat, double lon, String overrideCode, String localeCountry) {
        Country manual = findCountry(overrideCode);
        if (manual != null) {
            return manual;
        }

        if (Double.isNaN(lat) || Double.isNaN(lon) || Math.abs(lat) > 90.0 || Math.abs(lon) > 180.0) {
            Country sticky = findCountry(lastResolvedCode);
            return sticky != null ? sticky : findCountry(localeCountry);
        }

        double cosLat = Math.cos(Math.toRadians(lat));
        List<Country> candidates = null;
        Country first = null;
        Country enclaveBest = null;
        double enclaveBestArea = Double.POSITIVE_INFINITY;
        Country centroidBest = null;
        double centroidBestDist2 = Double.POSITIVE_INFINITY;

        for (int i = 0, n = countries.size(); i < n; i++) {
            Country c = countries.get(i);
            double minArea = Double.POSITIVE_INFINITY;
            double minDist2 = Double.POSITIVE_INFINITY;
            boolean matched = false;

            if (contains(c.bbox, lat, lon)) {
                matched = true;
                minArea = areaDeg2(c.bbox);
                minDist2 = centroidDist2(c.bbox, lat, lon, cosLat);
            }
            if (c.bboxExtra != null) {
                for (double[] box : c.bboxExtra) {
                    if (contains(box, lat, lon)) {
                        matched = true;
                        double a = areaDeg2(box);
                        if (a < minArea) minArea = a;
                        double d2 = centroidDist2(box, lat, lon, cosLat);
                        if (d2 < minDist2) minDist2 = d2;
                    }
                }
            }
            if (!matched) continue;

            if (first == null) {
                first = c;
            } else {
                if (candidates == null) {
                    candidates = new ArrayList<>(4);
                    candidates.add(first);
                }
                candidates.add(c);
            }

            if (minArea < ENCLAVE_MAX_AREA_DEG2 && minArea < enclaveBestArea) {
                enclaveBestArea = minArea;
                enclaveBest = c;
            }
            if (minDist2 < centroidBestDist2) {
                centroidBestDist2 = minDist2;
                centroidBest = c;
            }
        }

        if (first == null) {
            Country sticky = findCountry(lastResolvedCode);
            return sticky != null ? sticky : findCountry(localeCountry);
        }

        Country resolved;
        if (candidates == null) {
            resolved = first;
        } else if (enclaveBest != null) {
            resolved = enclaveBest;
        } else {
            Country stickyMatch = matchCode(candidates, lastResolvedCode);
            if (stickyMatch != null) {
                resolved = stickyMatch;
            } else {
                Country localeMatch = matchCode(candidates, localeCountry);
                resolved = localeMatch != null ? localeMatch : centroidBest;
            }
        }

        if (resolved != null) {
            lastResolvedCode = resolved.code;
        }
        return resolved;
    }

    /**
     * Looks up the fine bracket for {@code speedKmh} in a {@code limitKmh} zone for {@code c}.
     * Returns {@code null} when at/below limit, limit unknown, country null/generic, or below
     * statutory grace threshold.
     */
    static FineResult lookup(Country c, int limitKmh, int speedKmh) {
        if (c == null || c.generic || limitKmh <= 0 || speedKmh <= limitKmh || c.brackets == null) {
            return null;
        }
        int overKmh = speedKmh - limitKmh;
        boolean isMph = "mph".equalsIgnoreCase(c.unit);
        double limitInUnit = isMph ? limitKmh * KMH_TO_MPH : limitKmh;
        double speedInUnit = isMph ? speedKmh * KMH_TO_MPH : speedKmh;

        int over;
        if ("pct".equalsIgnoreCase(c.overBasis)) {
            over = (int) Math.floor((speedInUnit - limitInUnit) * 100.0 / limitInUnit);
        } else {
            over = (int) Math.round(speedInUnit - limitInUnit);
        }
        if (over <= 0) {
            return null;
        }

        boolean splitByLimit = c.lowLimitMax > 0;
        boolean lowZone = limitInUnit <= c.lowLimitMax;
        for (int i = 0, n = c.brackets.size(); i < n; i++) {
            Bracket b = c.brackets.get(i);
            if (splitByLimit) {
                if (lowZone && !b.lowOnly) continue;
                if (!lowZone && !b.highOnly) continue;
            }
            if (over >= b.overMin && (b.overMax >= 999 || over <= b.overMax)) {
                return new FineResult(b.label, b.severe, overKmh, c.code, c.name, c.updated);
            }
        }
        return null;
    }

    // ---- Preferences ------------------------------------------------------------------------------

    static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(PREF_ENABLED, true);
    }

    static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(PREF_ENABLED, enabled).apply();
    }

    static String countryOverride(Context context) {
        return normalizeOverride(prefs(context).getString(PREF_COUNTRY, COUNTRY_AUTO));
    }

    static void setCountryOverride(Context context, String code) {
        prefs(context).edit().putString(PREF_COUNTRY, normalizeOverride(code)).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String normalizeOverride(String code) {
        if (code == null) return COUNTRY_AUTO;
        String trimmed = code.trim().toUpperCase(Locale.US);
        return trimmed.isEmpty() ? COUNTRY_AUTO : trimmed;
    }

    // ---- Geometry helpers -------------------------------------------------------------------------

    private static boolean contains(double[] box, double lat, double lon) {
        return box != null && box.length == 4
                && lat >= box[0] && lat <= box[2]
                && lon >= box[1] && lon <= box[3];
    }

    private static double areaDeg2(double[] box) {
        return (box[2] - box[0]) * (box[3] - box[1]);
    }

    private static double centroidDist2(double[] box, double lat, double lon, double cosLat) {
        double dlat = lat - 0.5 * (box[0] + box[2]);
        double dlon = (lon - 0.5 * (box[1] + box[3])) * cosLat;
        return dlat * dlat + dlon * dlon;
    }

    private static Country matchCode(List<Country> candidates, String code) {
        if (code == null) return null;
        String norm = code.trim().toUpperCase(Locale.US);
        if (norm.isEmpty() || COUNTRY_AUTO.equals(norm)) return null;
        for (int i = 0, n = candidates.size(); i < n; i++) {
            Country c = candidates.get(i);
            if (norm.equalsIgnoreCase(c.code)) return c;
        }
        return null;
    }
}
