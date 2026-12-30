package dev.hizpo.companion;

import android.content.Context;
import android.location.Address;
import android.location.Geocoder;
import android.net.Network;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Live fuel price proxy for {@code GET /local/fuel?lat=&lon=&fuelType=}.
 * Resolves the ISO country code from {@code (lat, lon)} via Android {@link Geocoder} with a
 * border-aware pure-Java fallback, dispatches strictly to that country's live feed over the
 * phone's validated internet {@link Network}, and caches responses for 30 minutes per 0.08° cell.
 */
public final class FuelPriceProxy {
    static final long CACHE_TTL_MS = 30 * 60 * 1000L;
    private static final int CACHE_MAX_ENTRIES = 128;
    private static final int COUNTRY_CACHE_MAX_ENTRIES = 128;
    private static final double GRID_STEP_DEG = 0.08;
    private static final double MAX_CITY_DISTANCE_KM = 45.0;
    private static final Gson GSON = new Gson();
    private static final Charset WIN1252 = Charset.forName("windows-1252");

    private static final Pattern TR_PATTERN = Pattern.compile("<tr[^>]*>(.*?)</tr>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TD_PATTERN = Pattern.compile("<td[^>]*>(.*?)</td>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern PRICE_PATTERN = Pattern.compile("(\\d+[.,]\\d{2,3})");
    private static final Pattern E85_INLINE_PATTERN = Pattern.compile("(?:Re85|E85)\\s+(\\d+[.,]\\d{2,3})", Pattern.CASE_INSENSITIVE);
    private static final Pattern BENSIN_DATE_PATTERN = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}|\\d{1,2}\\.\\d{1,2}\\.|\\d{1,2}\\s+[a-zåäö]+|\\d{1,2}:\\d{2}|idag|igår)", Pattern.CASE_INSENSITIVE);

    private static final class CityTarget {
        final String slug;
        final double lat;
        final double lon;

        CityTarget(String slug, double lat, double lon) {
            this.slug = slug;
            this.lat = lat;
            this.lon = lon;
        }
    }

    private static final CityTarget[] FINNISH_CITIES = {
            new CityTarget("Helsinki", 60.1699, 24.9384),
            new CityTarget("Espoo", 60.2055, 24.6559),
            new CityTarget("Vantaa", 60.2934, 25.0378),
            new CityTarget("Tampere", 61.4978, 23.7610),
            new CityTarget("Turku", 60.4518, 22.2666),
            new CityTarget("Oulu", 65.0121, 25.4651),
            new CityTarget("Jyvaskyla", 62.2426, 25.7473),
            new CityTarget("Lahti", 60.9827, 25.6612),
            new CityTarget("Kuopio", 62.8924, 27.6770),
            new CityTarget("Kouvola", 60.8679, 26.7042),
            new CityTarget("Pori", 61.4851, 21.7974),
            new CityTarget("Joensuu", 62.6010, 29.7636),
            new CityTarget("Lappeenranta", 61.0587, 28.1887),
            new CityTarget("Hameenlinna", 60.9959, 24.4643),
            new CityTarget("Vaasa", 63.0951, 21.6165),
            new CityTarget("Rovaniemi", 66.5039, 25.7294),
            new CityTarget("Seinajoki", 62.7877, 22.8404),
            new CityTarget("Mikkeli", 61.6887, 27.2721),
            new CityTarget("Kotka", 60.4664, 26.9458),
            new CityTarget("Salo", 60.3831, 23.1331),
            new CityTarget("Porvoo", 60.3932, 25.6651),
            new CityTarget("Kokkola", 63.8385, 23.1307),
            new CityTarget("Hyvinkaa", 60.6306, 24.8597),
            new CityTarget("Rauma", 61.1272, 21.5113),
            new CityTarget("Kajaani", 64.2222, 27.7278),
            new CityTarget("Savonlinna", 61.8688, 28.8799)
    };

    static final class StationPrice {
        final String name;
        final double price;
        final String updated;

        StationPrice(String name, double price, String updated) {
            this.name = name;
            this.price = price;
            this.updated = updated;
        }
    }

    static final class ParsedFeed {
        final List<StationPrice> stations;
        final Double explicitAverage;

        ParsedFeed(List<StationPrice> stations, Double explicitAverage) {
            this.stations = stations;
            this.explicitAverage = explicitAverage;
        }
    }

    static final class FetchResult {
        final int httpCode;
        final JsonObject body;

        FetchResult(int httpCode, JsonObject body) {
            this.httpCode = httpCode;
            this.body = body;
        }
    }

    private final Context appCtx;
    private final PhoneTelemetry telemetry;
    private final HeadUnitProxyServer.TtlCache cache =
            new HeadUnitProxyServer.TtlCache(CACHE_TTL_MS, CACHE_MAX_ENTRIES);
    private final ConcurrentHashMap<String, String> countryCache = new ConcurrentHashMap<>();
    private final OkHttpClient baseHttp = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build();

    public FuelPriceProxy(Context ctx, PhoneTelemetry telemetry) {
        this.appCtx = ctx != null ? ctx.getApplicationContext() : null;
        this.telemetry = telemetry;
    }

    public FetchResult fetch(double lat, double lon, String rawFuelType) {
        String fuelType = normalizeFuelType(rawFuelType);
        String cacheKey = fuelCacheKey(lat, lon, fuelType);
        long nowMs = System.currentTimeMillis();

        JsonObject cached = cache.getFresh(cacheKey, nowMs);
        if (cached != null) {
            JsonObject copy = cached.deepCopy();
            copy.addProperty("cached", true);
            return new FetchResult(200, copy);
        }

        String cc = resolveCountryCode(lat, lon);
        String currency = currencyForCountry(cc);

        if (!"FI".equals(cc) && !"SE".equals(cc) && !"FR".equals(cc)) {
            return errorResult(502, cc, currency, "No live fuel feed for " + cc);
        }

        Network net = telemetry != null ? telemetry.findInternetNetwork() : null;
        OkHttpClient client = HeadUnitProxyServer.buildInternetClient(baseHttp, net);

        try {
            JsonObject result;
            if ("FI".equals(cc)) {
                result = fetchFinland(client, lat, lon, fuelType, nowMs);
            } else if ("SE".equals(cc)) {
                result = fetchSweden(client, fuelType, nowMs);
            } else {
                result = fetchFrance(client, lat, lon, fuelType, nowMs);
            }

            if (result == null) {
                return errorResult(502, cc, currency, "Live fuel feed unavailable for " + cc);
            }

            cache.put(cacheKey, result, nowMs);
            JsonObject out = result.deepCopy();
            out.addProperty("cached", false);
            return new FetchResult(200, out);
        } catch (Exception e) {
            return errorResult(502, cc, currency, "Fuel fetch failed: " + e.getMessage());
        }
    }

    private JsonObject fetchFinland(OkHttpClient client, double lat, double lon, String fuelType, long nowMs) throws Exception {
        String cityUrl = selectPolttoaineUrl(lat, lon);
        ParsedFeed feed = null;
        if (!"https://www.polttoaine.net/".equals(cityUrl)) {
            String html = downloadText(client, cityUrl, WIN1252);
            if (html != null) {
                feed = parsePolttoaineHtml(html, fuelType);
            }
        }
        if (feed == null || feed.stations.isEmpty()) {
            String homeHtml = downloadText(client, "https://www.polttoaine.net/", WIN1252);
            if (homeHtml != null) {
                feed = parsePolttoaineHtml(homeHtml, fuelType);
            }
        }
        if (feed == null || feed.stations.isEmpty()) return null;
        return buildSuccessPayload("FI", fuelType, "€", "polttoaine.net", feed, nowMs);
    }

    private JsonObject fetchSweden(OkHttpClient client, String fuelType, long nowMs) throws Exception {
        String html = downloadText(client, "https://bensinpriser.nu/", StandardCharsets.UTF_8);
        if (html == null) return null;
        ParsedFeed feed = parseBensinpriserHtml(html, fuelType);
        if (feed == null || feed.stations.isEmpty()) return null;
        return buildSuccessPayload("SE", fuelType, "kr", "bensinpriser.nu", feed, nowMs);
    }

    private JsonObject fetchFrance(OkHttpClient client, double lat, double lon, String fuelType, long nowMs) throws Exception {
        String url = String.format(
                Locale.US,
                "https://data.economie.gouv.fr/api/explore/v2.1/catalog/datasets/"
                        + "prix-des-carburants-en-france-flux-instantane-v2/records"
                        + "?limit=25&where=within_distance(geom,geom%%27POINT(%.5f%%20%.5f)%%27,20km)",
                lon, lat);
        String json = downloadText(client, url, StandardCharsets.UTF_8);
        if (json == null) return null;
        ParsedFeed feed = parseFrenchGovJson(json, fuelType);
        if (feed == null || feed.stations.isEmpty()) return null;
        return buildSuccessPayload("FR", fuelType, "€", "data.economie.gouv.fr", feed, nowMs);
    }

    private static String downloadText(OkHttpClient client, String url, Charset fallbackCharset) throws Exception {
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", "HizpoBridge/1.0 (Android)")
                .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) return null;
            ResponseBody body = resp.body();
            if (body == null) return null;
            byte[] bytes = body.bytes();
            Charset cs = fallbackCharset;
            String contentType = resp.header("Content-Type", "");
            if (contentType != null && contentType.toLowerCase(Locale.US).contains("utf-8")) {
                cs = StandardCharsets.UTF_8;
            }
            return new String(bytes, cs);
        }
    }

    String resolveCountryCode(double lat, double lon) {
        String cellKey = gridKey(lat, lon);
        String cached = countryCache.get(cellKey);
        if (cached != null) return cached;

        String resolved = null;
        if (appCtx != null) {
            try {
                if (Geocoder.isPresent()) {
                    @SuppressWarnings("deprecation")
                    List<Address> addrs = new Geocoder(appCtx, Locale.US).getFromLocation(lat, lon, 1);
                    if (addrs != null && !addrs.isEmpty()) {
                        String cc = addrs.get(0).getCountryCode();
                        if (cc != null && cc.trim().length() == 2) {
                            resolved = cc.trim().toUpperCase(Locale.US);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (resolved == null || resolved.isEmpty()) {
            resolved = resolveCountryFallback(lat, lon);
        }

        if (countryCache.size() >= COUNTRY_CACHE_MAX_ENTRIES) {
            countryCache.clear();
        }
        countryCache.put(cellKey, resolved);
        return resolved;
    }

    // --- Pure-Java helpers (thoroughly unit-tested) ---

    static double roundToFuelGrid(double deg) {
        double r = Math.round(deg / GRID_STEP_DEG) * GRID_STEP_DEG;
        return r == 0.0 ? 0.0 : r;
    }

    static String gridKey(double lat, double lon) {
        return String.format(Locale.US, "%.2f,%.2f", roundToFuelGrid(lat), roundToFuelGrid(lon));
    }

    static String fuelCacheKey(double lat, double lon, String normalizedFuelType) {
        return gridKey(lat, lon) + ":" + normalizedFuelType;
    }

    static String normalizeFuelType(String raw) {
        if (raw == null) return "95";
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.isEmpty() || "95".equals(s) || "95e10".equals(s) || "e10".equals(s)
                || "sp95".equals(s) || "bensiini".equals(s) || "petrol".equals(s) || "gasoline".equals(s)) {
            return "95";
        }
        if ("98".equals(s) || "98e".equals(s) || "98e5".equals(s) || "sp98".equals(s) || "vpower".equals(s)) {
            return "98";
        }
        if ("diesel".equals(s) || "di".equals(s) || "gazole".equals(s)) {
            return "Diesel";
        }
        if ("e85".equals(s) || "re85".equals(s) || "etanol".equals(s)) {
            return "E85";
        }
        return "95";
    }

    static String currencyForCountry(String countryCode) {
        if (countryCode == null) return "";
        switch (countryCode.toUpperCase(Locale.US)) {
            case "FI":
            case "FR":
            case "DE":
            case "EE":
            case "ES":
            case "IT":
            case "NL":
            case "BE":
            case "AT":
            case "PT":
            case "IE":
            case "LT":
            case "LV":
            case "SK":
            case "SI":
            case "GR":
            case "LU":
                return "€";
            case "SE":
            case "NO":
            case "DK":
                return "kr";
            case "GB":
                return "£";
            case "US":
            case "CA":
            case "AU":
                return "$";
            default:
                return "";
        }
    }

    /**
     * Non-overlapping pure-Java fallback ISO-3166-1 alpha-2 resolver for Nordic & Western Europe
     * (and North America), carefully disambiguating the Finland/Sweden Tornio-Muonio-Bothnia border,
     * Åland, Estonia, Norway, Denmark, France, Germany, and UK.
     */
    static String resolveCountryFallback(double lat, double lon) {
        // Estonia (Gulf of Finland boundary ~59.65N)
        if (lat >= 57.5 && lat <= 59.65 && lon >= 21.7 && lon <= 28.2) {
            return "EE";
        }

        // Åland Islands (FI, east of Stockholm / Sea of Åland)
        if (lat >= 59.7 && lat <= 60.6 && lon >= 19.3 && lon <= 21.1) {
            return "FI";
        }

        // Southern & Central Finland (east of Gulf of Bothnia; Umeå SE is ~20.26E)
        if (lat >= 59.75 && lat <= 65.8 && lon >= 21.0 && lon <= 31.6) {
            return "FI";
        }

        // Lapland / Tornio-Muonio border (FI vs SE vs NO)
        if (lat > 65.8 && lat <= 70.15) {
            // Northernmost Finland (Utsjoki/Inari) vs Finnmark (NO)
            if (lat > 69.1) {
                if (lon >= 25.5 && lon <= 29.0 && lat <= 70.1) return "FI";
                if (lon >= 18.0 && lon <= 31.2) return "NO";
            } else if (lat > 68.4) {
                double konkaBorderLon = 22.5 - (lat - 68.4) * 2.8;
                if (lon >= konkaBorderLon && lon <= 30.2) return "FI";
            } else {
                // Tornio (65.84, 24.14) -> Muonio (68.0, 23.60)
                double tornioBorderLon = 24.14 - (lat - 65.84) * 0.25;
                if (lon >= tornioBorderLon && lon <= 30.2) return "FI";
            }
        }

        // Denmark (Jutland, Zealand, Bornholm; Malmö SE is lon ~13.00)
        if ((lat >= 54.5 && lat <= 57.8 && lon >= 8.0 && lon <= 12.7)
                || (lat >= 54.95 && lat <= 55.35 && lon >= 14.6 && lon <= 15.2)) {
            return "DK";
        }

        // Norway (west of the Scandes / Kjølen border)
        if (lat >= 57.9 && lat <= 65.0 && lon >= 4.5 && lon < (11.8 + (lat - 58.0) * 0.35)) {
            return "NO";
        }
        if (lat > 65.0 && lat <= 71.2 && lon >= 11.0 && lon < (14.2 + (lat - 65.0) * 1.4)) {
            return "NO";
        }

        // Sweden (remaining Scandinavian peninsula between NO and FI/Baltic)
        if (lat >= 55.2 && lat <= 69.1 && lon >= 11.1 && lon <= 24.15) {
            return "SE";
        }

        // United Kingdom
        if (lat >= 51.05 && lat <= 60.9 && lon >= -8.2 && lon <= 1.8) {
            return "GB";
        }

        // Germany (evaluated before France for Aachen/Cologne/Saar vs Alsace/Lorraine)
        if ((lat >= 47.3 && lat <= 55.1 && lon > 7.8 && lon <= 15.1)
                || (lat >= 49.1 && lat <= 52.0 && lon >= 6.0 && lon <= 7.8)) {
            return "DE";
        }

        // France
        if (lat >= 41.3 && lat <= 51.1 && lon >= -5.2 && lon <= 7.8) {
            return "FR";
        }

        // Continental US
        if (lat >= 24.5 && lat <= 49.5 && lon >= -125.0 && lon <= -66.5) {
            return "US";
        }

        return "UNKNOWN";
    }

    static String selectPolttoaineUrl(double lat, double lon) {
        CityTarget nearest = null;
        double bestKm = Double.MAX_VALUE;
        for (CityTarget city : FINNISH_CITIES) {
            double km = HazardProxy.haversineKm(lat, lon, city.lat, city.lon);
            if (km < bestKm) {
                bestKm = km;
                nearest = city;
            }
        }
        if (nearest != null && bestKm <= MAX_CITY_DISTANCE_KM) {
            return "https://www.polttoaine.net/" + nearest.slug;
        }
        return "https://www.polttoaine.net/";
    }

    /**
     * Parses both {@code polttoaine.net} city tables ({@code <table class="e10">}) and the
     * national cheapest/average summary table ({@code <table id="Halvin_Kallein">}).
     */
    static ParsedFeed parsePolttoaineHtml(String html, String rawFuelType) {
        if (html == null || html.trim().isEmpty()) return null;
        String fuelType = normalizeFuelType(rawFuelType);
        Map<String, StationPrice> byName = new LinkedHashMap<>();
        Double explicitAvg = null;

        Matcher trMatcher = TR_PATTERN.matcher(html);
        boolean nextRowIsAverage = false;
        while (trMatcher.find()) {
            String rowHtml = trMatcher.group(1);
            List<String> cells = extractCells(rowHtml);
            if (cells.isEmpty()) continue;

            String firstRaw = cells.get(0);
            String firstClean = stripHtml(firstRaw);
            String firstLower = firstClean.toLowerCase(Locale.US);

            if (firstLower.contains("keskihinnat")) {
                if (cells.size() >= 5) {
                    Double p = extractPolttoaineColPrice(cells, fuelType);
                    if (p != null) explicitAvg = p;
                    nextRowIsAverage = false;
                } else {
                    nextRowIsAverage = true;
                }
                continue;
            }

            if (nextRowIsAverage) {
                nextRowIsAverage = false;
                if (cells.size() >= 5) {
                    Double p = extractPolttoaineColPrice(cells, fuelType);
                    if (p != null) explicitAvg = p;
                }
                continue;
            }

            if (cells.size() < 5) continue;
            if (firstLower.contains("jakeluasema") || firstLower.contains("raakaöljyn")) continue;
            if (firstClean.isEmpty()) continue;

            Double price = null;
            if ("E85".equals(fuelType)) {
                Matcher e85m = E85_INLINE_PATTERN.matcher(firstClean);
                if (e85m.find()) {
                    price = parsePriceValue(e85m.group(1));
                }
            } else {
                price = extractPolttoaineColPrice(cells, fuelType);
            }

            if (price == null || price <= 0.3 || price >= 10.0) continue;

            String stationName = cleanPolttoaineStationName(firstClean);
            String updated = stripHtml(cells.get(1));
            if (!stationName.isEmpty() && !byName.containsKey(stationName)) {
                byName.put(stationName, new StationPrice(stationName, price, updated));
            }
        }

        if (byName.isEmpty()) return null;
        List<StationPrice> stations = new ArrayList<>(byName.values());
        Collections.sort(stations, Comparator.comparingDouble(s -> s.price));
        return new ParsedFeed(stations, explicitAvg);
    }

    /**
     * Parses Swedish station price tables from {@code bensinpriser.nu} HTML.
     */
    static ParsedFeed parseBensinpriserHtml(String html, String rawFuelType) {
        if (html == null || html.trim().isEmpty()) return null;
        String lower = html.toLowerCase(Locale.US);
        if (lower.contains("just a moment...") || lower.contains("_cf_chl_opt")) {
            return null;
        }

        String fuelType = normalizeFuelType(rawFuelType);
        Map<String, StationPrice> byName = new LinkedHashMap<>();

        int col95 = -1;
        int col98 = -1;
        int colDiesel = -1;
        int colE85 = -1;

        Matcher trMatcher = TR_PATTERN.matcher(html);
        while (trMatcher.find()) {
            String rowHtml = trMatcher.group(1);
            String rowLower = rowHtml.toLowerCase(Locale.US);
            List<String> cells = extractCells(rowHtml);
            if (cells.isEmpty() && rowLower.contains("<th")) {
                cells = extractHeaderCells(rowHtml);
                for (int i = 0; i < cells.size(); i++) {
                    String h = stripHtml(cells.get(i)).toLowerCase(Locale.US);
                    if (h.contains("95")) col95 = i;
                    else if (h.contains("98")) col98 = i;
                    else if (h.contains("diesel")) colDiesel = i;
                    else if (h.contains("e85") || h.contains("etanol")) colE85 = i;
                }
                continue;
            }
            if (cells.size() < 2) continue;

            String stationName = stripHtml(cells.get(0));
            String nameLower = stationName.toLowerCase(Locale.US);
            if (stationName.isEmpty() || nameLower.contains("station") || nameLower.contains("medelpris")) {
                continue;
            }

            Double price = null;
            int targetCol = -1;
            if ("95".equals(fuelType)) targetCol = col95;
            else if ("98".equals(fuelType)) targetCol = col98;
            else if ("Diesel".equals(fuelType)) targetCol = colDiesel;
            else if ("E85".equals(fuelType)) targetCol = colE85;

            if (targetCol >= 0 && targetCol < cells.size()) {
                price = parseFirstPrice(stripHtml(cells.get(targetCol)));
            } else {
                // Fallback for 2/3-column station tables (Station | Price | Updated)
                for (int i = 1; i < cells.size(); i++) {
                    Double candidate = parseFirstPrice(stripHtml(cells.get(i)));
                    if (candidate != null && candidate >= 8.0 && candidate <= 40.0) {
                        price = candidate;
                        break;
                    }
                }
            }

            if (price == null || price < 8.0 || price > 40.0) continue;

            String updated = "";
            for (int i = cells.size() - 1; i >= 1; i--) {
                String c = stripHtml(cells.get(i));
                Matcher dm = BENSIN_DATE_PATTERN.matcher(c);
                if (dm.find()) {
                    updated = dm.group(1);
                    break;
                }
            }

            if (!byName.containsKey(stationName)) {
                byName.put(stationName, new StationPrice(stationName, price, updated));
            }
        }

        if (byName.isEmpty()) return null;
        List<StationPrice> stations = new ArrayList<>(byName.values());
        Collections.sort(stations, Comparator.comparingDouble(s -> s.price));
        return new ParsedFeed(stations, null);
    }

    /**
     * Parses records from the official French government open-data fuel API
     * ({@code prix-des-carburants-en-france-flux-instantane-v2}).
     */
    static ParsedFeed parseFrenchGovJson(String json, String rawFuelType) {
        if (json == null || json.trim().isEmpty()) return null;
        String fuelType = normalizeFuelType(rawFuelType);
        try {
            JsonObject root = GSON.fromJson(json, JsonObject.class);
            if (root == null || !root.has("results") || !root.get("results").isJsonArray()) {
                return null;
            }
            JsonArray results = root.getAsJsonArray("results");
            List<StationPrice> stations = new ArrayList<>();

            for (JsonElement el : results) {
                if (!el.isJsonObject()) continue;
                JsonObject rec = el.getAsJsonObject();

                Double price = null;
                String updated = "";
                if ("95".equals(fuelType)) {
                    price = getNullableDouble(rec, "e10_prix");
                    updated = getNullableString(rec, "e10_maj");
                    if (price == null) {
                        price = getNullableDouble(rec, "sp95_prix");
                        updated = getNullableString(rec, "sp95_maj");
                    }
                } else if ("98".equals(fuelType)) {
                    price = getNullableDouble(rec, "sp98_prix");
                    updated = getNullableString(rec, "sp98_maj");
                } else if ("Diesel".equals(fuelType)) {
                    price = getNullableDouble(rec, "gazole_prix");
                    updated = getNullableString(rec, "gazole_maj");
                } else if ("E85".equals(fuelType)) {
                    price = getNullableDouble(rec, "e85_prix");
                    updated = getNullableString(rec, "e85_maj");
                }

                if (price == null || price <= 0.3 || price >= 10.0) continue;

                String adresse = getNullableString(rec, "adresse");
                String ville = getNullableString(rec, "ville");
                String name;
                if (!adresse.isEmpty() && !ville.isEmpty()) {
                    name = adresse + ", " + ville;
                } else if (!adresse.isEmpty()) {
                    name = adresse;
                } else if (!ville.isEmpty()) {
                    name = ville;
                } else {
                    name = "Station " + getNullableString(rec, "id");
                }

                stations.add(new StationPrice(name, price, updated));
            }

            if (stations.isEmpty()) return null;
            Collections.sort(stations, Comparator.comparingDouble(s -> s.price));
            return new ParsedFeed(stations, null);
        } catch (Exception e) {
            return null;
        }
    }

    private static JsonObject buildSuccessPayload(
            String countryCode,
            String fuelType,
            String currency,
            String source,
            ParsedFeed feed,
            long fetchedAtMs) {
        List<StationPrice> stations = feed.stations;
        StationPrice cheapest = stations.get(0);

        double avg;
        if (feed.explicitAverage != null && Double.isFinite(feed.explicitAverage)) {
            avg = feed.explicitAverage;
        } else {
            double sum = 0.0;
            for (StationPrice s : stations) sum += s.price;
            avg = sum / stations.size();
        }

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("countryCode", countryCode);
        out.addProperty("fuelType", fuelType);
        out.addProperty("currency", currency);
        out.addProperty("pricePerLiter", round3(cheapest.price));
        out.addProperty("averagePrice", round3(avg));
        out.addProperty("stationName", cheapest.name);
        out.addProperty("source", source);
        out.addProperty("fetchedAtMs", fetchedAtMs);

        JsonArray arr = new JsonArray();
        int limit = Math.min(25, stations.size());
        for (int i = 0; i < limit; i++) {
            StationPrice s = stations.get(i);
            JsonObject item = new JsonObject();
            item.addProperty("name", s.name);
            item.addProperty("price", round3(s.price));
            item.addProperty("updated", s.updated != null ? s.updated : "");
            arr.add(item);
        }
        out.add("stations", arr);
        return out;
    }

    private static FetchResult errorResult(int code, String countryCode, String currency, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("ok", false);
        err.addProperty("countryCode", countryCode != null ? countryCode : "UNKNOWN");
        err.addProperty("currency", currency != null ? currency : "");
        err.addProperty("error", message);
        return new FetchResult(code, err);
    }

    private static List<String> extractCells(String rowHtml) {
        List<String> cells = new ArrayList<>();
        Matcher m = TD_PATTERN.matcher(rowHtml);
        while (m.find()) {
            cells.add(m.group(1));
        }
        return cells;
    }

    private static List<String> extractHeaderCells(String rowHtml) {
        List<String> cells = new ArrayList<>();
        Matcher m = Pattern.compile("<t[hd][^>]*>(.*?)</t[hd]>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(rowHtml);
        while (m.find()) {
            cells.add(m.group(1));
        }
        return cells;
    }

    private static Double extractPolttoaineColPrice(List<String> cells, String fuelType) {
        int colIdx;
        if ("95".equals(fuelType)) colIdx = 2;
        else if ("98".equals(fuelType)) colIdx = 3;
        else if ("Diesel".equals(fuelType)) colIdx = 4;
        else return null;
        if (colIdx >= cells.size()) return null;
        return parseFirstPrice(stripHtml(cells.get(colIdx)));
    }

    private static String cleanPolttoaineStationName(String raw) {
        String s = raw.replaceAll("\\s*\\((?:Re85|E85)\\s+[\\d.,]+\\)", "")
                .replaceAll("\\s*\\(\\*?Vpower\\)", "")
                .replace("*", "")
                .replaceAll("\\s{2,}", " ")
                .trim();
        return s;
    }

    private static String stripHtml(String html) {
        if (html == null) return "";
        String noTags = TAG_PATTERN.matcher(html).replaceAll(" ");
        return noTags.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replaceAll("\\s+", " ")
                .replaceAll("\\s+,", ",")
                .trim();
    }

    private static Double parseFirstPrice(String text) {
        if (text == null || text.isEmpty()) return null;
        Matcher m = PRICE_PATTERN.matcher(text);
        if (!m.find()) return null;
        return parsePriceValue(m.group(1));
    }

    private static Double parsePriceValue(String num) {
        if (num == null) return null;
        try {
            double v = Double.parseDouble(num.replace(',', '.'));
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double getNullableDouble(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            double v = obj.get(key).getAsDouble();
            return Double.isFinite(v) ? v : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String getNullableString(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return "";
        try {
            return obj.get(key).getAsString().trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
