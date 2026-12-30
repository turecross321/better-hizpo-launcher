package dev.hizpo.companion;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Thread-safe, {@link SharedPreferences}-persisted queue of navigation destinations shared to
 * "Send to Hizpo Car" (Google Maps, Waze, {@code geo:} URIs, or plain addresses), plus pure-Java
 * link/text parsing and cellular shortlink resolution.
 */
public final class DestinationQueue {
    private static final String PREFS_NAME = "hizpo_destination_queue";
    private static final String KEY_PENDING = "pending_items";
    private static final int MAX_PENDING = 50;
    private static final Gson GSON = new Gson();
    private static final Object LOCK = new Object();

    private static final Pattern URL_PATTERN = Pattern.compile("(https?://\\S+|geo:[^\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern AT_COORDS_PATTERN = Pattern.compile("@(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern BANG_COORDS_PATTERN = Pattern.compile("!3d(-?\\d+(?:\\.\\d+)?)!4d(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern PLACE_PATH_PATTERN = Pattern.compile("/maps/place/([^/@?]+)");
    private static final Pattern LAT_LON_PAIR_PATTERN = Pattern.compile("^\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)(?:\\s*\\(([^)]*)\\))?\\s*$");

    public static final class Destination {
        public final String id;
        public final String name;
        public final String query;
        public final double lat;
        public final double lon;
        public final boolean hasCoords;
        public final String sourceUrl;
        public final long createdAtMs;

        public Destination(String id, String name, String query, double lat, double lon,
                           boolean hasCoords, String sourceUrl, long createdAtMs) {
            this.id = id != null && !id.isEmpty() ? id : UUID.randomUUID().toString();
            this.name = name != null ? name : "";
            this.query = query != null ? query : "";
            this.lat = lat;
            this.lon = lon;
            this.hasCoords = hasCoords;
            this.sourceUrl = sourceUrl != null ? sourceUrl : "";
            this.createdAtMs = createdAtMs > 0 ? createdAtMs : System.currentTimeMillis();
        }

        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", id);
            obj.addProperty("name", name);
            obj.addProperty("query", query);
            obj.addProperty("lat", lat);
            obj.addProperty("lon", lon);
            obj.addProperty("hasCoords", hasCoords);
            obj.addProperty("sourceUrl", sourceUrl);
            obj.addProperty("createdAtMs", createdAtMs);
            return obj;
        }

        static Destination fromJson(JsonObject obj) {
            if (obj == null) return null;
            String id = strField(obj, "id");
            String name = strField(obj, "name");
            String query = strField(obj, "query");
            boolean hasCoords = obj.has("hasCoords") && obj.get("hasCoords").getAsBoolean();
            double lat = obj.has("lat") && !obj.get("lat").isJsonNull() ? obj.get("lat").getAsDouble() : 0.0;
            double lon = obj.has("lon") && !obj.get("lon").isJsonNull() ? obj.get("lon").getAsDouble() : 0.0;
            String sourceUrl = strField(obj, "sourceUrl");
            long createdAtMs = obj.has("createdAtMs") && !obj.get("createdAtMs").isJsonNull()
                    ? obj.get("createdAtMs").getAsLong() : 0L;
            return new Destination(id, name, query, lat, lon, hasCoords, sourceUrl, createdAtMs);
        }
    }

    interface Store {
        String load();
        void save(String json);
    }

    private final Store store;

    public DestinationQueue(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.store = new Store() {
            @Override
            public String load() {
                return sp.getString(KEY_PENDING, "[]");
            }

            @Override
            public void save(String json) {
                sp.edit().putString(KEY_PENDING, json).commit();
            }
        };
    }

    static DestinationQueue inMemory() {
        return new DestinationQueue(new Store() {
            private String data = "[]";

            @Override
            public String load() {
                return data;
            }

            @Override
            public void save(String json) {
                data = json != null ? json : "[]";
            }
        });
    }

    private DestinationQueue(Store store) {
        this.store = store;
    }

    public Destination enqueue(Destination dest) {
        if (dest == null) return null;
        synchronized (LOCK) {
            List<Destination> items = loadListLocked();
            items.add(dest);
            while (items.size() > MAX_PENDING) {
                items.remove(0);
            }
            saveListLocked(items);
            return dest;
        }
    }

    public List<Destination> getPending() {
        synchronized (LOCK) {
            return Collections.unmodifiableList(loadListLocked());
        }
    }

    public boolean ack(String id) {
        if (id == null || id.trim().isEmpty()) return false;
        String target = id.trim();
        synchronized (LOCK) {
            List<Destination> items = loadListLocked();
            boolean removed = false;
            Iterator<Destination> it = items.iterator();
            while (it.hasNext()) {
                if (target.equals(it.next().id)) {
                    it.remove();
                    removed = true;
                }
            }
            if (removed) {
                saveListLocked(items);
            }
            return removed;
        }
    }

    public JsonObject toPendingJson() {
        List<Destination> items = getPending();
        JsonArray arr = new JsonArray();
        for (Destination d : items) {
            arr.add(d.toJson());
        }
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.add("pending", arr);
        return out;
    }

    private List<Destination> loadListLocked() {
        List<Destination> list = new ArrayList<>();
        try {
            String raw = store.load();
            if (raw == null || raw.trim().isEmpty()) return list;
            JsonArray arr = GSON.fromJson(raw, JsonArray.class);
            if (arr == null) return list;
            for (JsonElement el : arr) {
                if (el.isJsonObject()) {
                    Destination d = Destination.fromJson(el.getAsJsonObject());
                    if (d != null) list.add(d);
                }
            }
        } catch (Exception ignored) {}
        return list;
    }

    private void saveListLocked(List<Destination> items) {
        JsonArray arr = new JsonArray();
        for (Destination d : items) {
            arr.add(d.toJson());
        }
        store.save(arr.toString());
    }

    // --- Shortlink & share parsing helpers ---

    public static String extractFirstUrl(String text) {
        if (text == null) return null;
        Matcher m = URL_PATTERN.matcher(text);
        if (!m.find()) return null;
        String found = m.group(1);
        // Strip trailing punctuation often appended in share messages
        while (found.length() > 1 && (found.endsWith(".") || found.endsWith(",") || found.endsWith(")") && !found.contains("("))) {
            found = found.substring(0, found.length() - 1);
        }
        return found;
    }

    public static boolean isShortMapsUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        return lower.startsWith("https://maps.app.goo.gl/")
                || lower.startsWith("http://maps.app.goo.gl/")
                || lower.startsWith("https://goo.gl/maps/")
                || lower.startsWith("http://goo.gl/maps/");
    }

    /**
     * Follows up to 4 HTTP {@code 301/302} redirects without auto-following so {@code maps.app.goo.gl}
     * and {@code goo.gl/maps} shortlinks resolve cleanly over the phone's cellular network.
     */
    public static String resolveShortlink(OkHttpClient baseClient, String url) {
        if (baseClient == null || url == null || !isShortMapsUrl(url)) return url;
        OkHttpClient noRedirect = baseClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        String current = url;
        for (int hop = 0; hop < 4; hop++) {
            if (!isShortMapsUrl(current)) break;
            Request req = new Request.Builder()
                    .url(current)
                    .header("User-Agent", "HizpoBridge/1.0")
                    .build();
            try (Response resp = noRedirect.newCall(req).execute()) {
                int code = resp.code();
                if (code >= 300 && code < 400) {
                    String loc = resp.header("Location");
                    if (loc == null || loc.trim().isEmpty()) break;
                    current = loc.trim();
                } else {
                    break;
                }
            } catch (Exception e) {
                break;
            }
        }
        return current;
    }

    /**
     * Parses {@code geo:} URIs, Google Maps URLs, Waze URLs, or plain address/place text into a
     * structured {@link Destination}.
     */
    public static Destination parseSharedText(String text, String subject) {
        String rawText = text != null ? text.trim() : "";
        String cleanSubject = subject != null ? subject.trim() : "";
        String extractedUrl = extractFirstUrl(rawText);

        String leadingLabel = cleanSubject;
        if (leadingLabel.isEmpty() && extractedUrl != null) {
            String before = rawText.replace(extractedUrl, "").trim();
            before = before.replaceAll("[\\r\\n]+", " ").replaceAll("\\s{2,}", " ").trim();
            if (!before.isEmpty() && !before.startsWith("http")) {
                leadingLabel = before;
            }
        }

        if (extractedUrl != null) {
            String lowerUrl = extractedUrl.toLowerCase(Locale.US);
            if (lowerUrl.startsWith("geo:")) {
                return parseGeoUri(extractedUrl, leadingLabel);
            }
            if (lowerUrl.contains("waze.com")) {
                return parseWazeUrl(extractedUrl, leadingLabel);
            }
            if (lowerUrl.contains("google.") || lowerUrl.contains("goo.gl") || lowerUrl.contains("maps.apple.com")) {
                return parseMapsUrl(extractedUrl, leadingLabel);
            }
        }

        String fallbackQuery = !rawText.isEmpty() ? rawText : cleanSubject;
        String fallbackName = !cleanSubject.isEmpty() ? cleanSubject : fallbackQuery;
        return new Destination(
                UUID.randomUUID().toString(),
                fallbackName,
                fallbackQuery,
                0.0,
                0.0,
                false,
                extractedUrl != null ? extractedUrl : "",
                System.currentTimeMillis()
        );
    }

    private static Destination parseGeoUri(String uri, String fallbackName) {
        String body = uri.substring(4); // strip "geo:"
        int qIdx = body.indexOf('?');
        String coordPart = qIdx >= 0 ? body.substring(0, qIdx) : body;
        String queryPart = qIdx >= 0 ? body.substring(qIdx + 1) : "";
        Map<String, String> params = HeadUnitProxyServer.parseQueryParams(queryPart);

        double[] baseCoords = parseLatLonPair(coordPart);
        String qParam = params.get("q");
        String label = fallbackName;
        double lat = 0.0;
        double lon = 0.0;
        boolean hasCoords = false;
        String queryOut = "";

        if (qParam != null && !qParam.trim().isEmpty()) {
            Matcher m = LAT_LON_PAIR_PATTERN.matcher(qParam);
            if (m.matches()) {
                Double parsedLat = HeadUnitProxyServer.parseFiniteCoord(m.group(1), -90.0, 90.0);
                Double parsedLon = HeadUnitProxyServer.parseFiniteCoord(m.group(2), -180.0, 180.0);
                if (parsedLat != null && parsedLon != null) {
                    lat = parsedLat;
                    lon = parsedLon;
                    hasCoords = true;
                }
                if (m.group(3) != null && !m.group(3).trim().isEmpty()) {
                    label = m.group(3).trim();
                }
                queryOut = label != null && !label.isEmpty() ? label : formatCoordPair(lat, lon);
            } else {
                queryOut = qParam.trim();
                if (label == null || label.isEmpty()) label = queryOut;
            }
        }

        if (!hasCoords && baseCoords != null && !(baseCoords[0] == 0.0 && baseCoords[1] == 0.0)) {
            lat = baseCoords[0];
            lon = baseCoords[1];
            hasCoords = true;
        }

        if (queryOut.isEmpty()) {
            queryOut = hasCoords ? formatCoordPair(lat, lon) : uri;
        }
        if (label == null || label.isEmpty()) {
            label = queryOut;
        }

        return new Destination(UUID.randomUUID().toString(), label, queryOut, lat, lon,
                hasCoords, uri, System.currentTimeMillis());
    }

    private static Destination parseWazeUrl(String url, String fallbackName) {
        int qIdx = url.indexOf('?');
        String queryPart = qIdx >= 0 ? url.substring(qIdx + 1) : "";
        Map<String, String> params = HeadUnitProxyServer.parseQueryParams(queryPart);

        double lat = 0.0;
        double lon = 0.0;
        boolean hasCoords = false;

        double[] ll = parseLatLonPair(params.get("ll"));
        if (ll != null) {
            lat = ll[0];
            lon = ll[1];
            hasCoords = true;
        }

        String q = params.get("q");
        String queryOut = q != null && !q.trim().isEmpty()
                ? q.trim()
                : (hasCoords ? formatCoordPair(lat, lon) : url);
        String name = fallbackName != null && !fallbackName.isEmpty()
                ? fallbackName
                : (q != null && !q.trim().isEmpty() ? q.trim() : queryOut);

        return new Destination(UUID.randomUUID().toString(), name, queryOut, lat, lon,
                hasCoords, url, System.currentTimeMillis());
    }

    private static Destination parseMapsUrl(String url, String fallbackName) {
        int qIdx = url.indexOf('?');
        String pathPart = qIdx >= 0 ? url.substring(0, qIdx) : url;
        String queryPart = qIdx >= 0 ? url.substring(qIdx + 1) : "";
        Map<String, String> params = HeadUnitProxyServer.parseQueryParams(queryPart);

        String placeName = "";
        Matcher placeM = PLACE_PATH_PATTERN.matcher(pathPart);
        if (placeM.find()) {
            placeName = urlDecodePlus(placeM.group(1)).trim();
        }

        double lat = 0.0;
        double lon = 0.0;
        boolean hasCoords = false;

        // 1. Check !3d...!4d... (exact pin coordinates in Google Maps URLs)
        Matcher bangM = BANG_COORDS_PATTERN.matcher(url);
        if (bangM.find()) {
            Double pLat = HeadUnitProxyServer.parseFiniteCoord(bangM.group(1), -90.0, 90.0);
            Double pLon = HeadUnitProxyServer.parseFiniteCoord(bangM.group(2), -180.0, 180.0);
            if (pLat != null && pLon != null) {
                lat = pLat;
                lon = pLon;
                hasCoords = true;
            }
        }

        // 2. Check @lat,lon in path
        if (!hasCoords) {
            Matcher atM = AT_COORDS_PATTERN.matcher(url);
            if (atM.find()) {
                Double pLat = HeadUnitProxyServer.parseFiniteCoord(atM.group(1), -90.0, 90.0);
                Double pLon = HeadUnitProxyServer.parseFiniteCoord(atM.group(2), -180.0, 180.0);
                if (pLat != null && pLon != null) {
                    lat = pLat;
                    lon = pLon;
                    hasCoords = true;
                }
            }
        }

        // 3. Check query params: q, query, ll, destination
        String queryText = "";
        String[] coordParamKeys = {"q", "query", "ll", "destination"};
        for (String k : coordParamKeys) {
            String val = params.get(k);
            if (val == null || val.trim().isEmpty()) continue;
            Matcher pm = LAT_LON_PAIR_PATTERN.matcher(val);
            if (pm.matches()) {
                Double pLat = HeadUnitProxyServer.parseFiniteCoord(pm.group(1), -90.0, 90.0);
                Double pLon = HeadUnitProxyServer.parseFiniteCoord(pm.group(2), -180.0, 180.0);
                if (!hasCoords && pLat != null && pLon != null) {
                    lat = pLat;
                    lon = pLon;
                    hasCoords = true;
                }
                if (pm.group(3) != null && !pm.group(3).trim().isEmpty() && placeName.isEmpty()) {
                    placeName = pm.group(3).trim();
                }
            } else if (queryText.isEmpty() && !"ll".equals(k)) {
                queryText = val.trim();
            }
        }

        String name = !placeName.isEmpty() ? placeName
                : (!queryText.isEmpty() ? queryText
                : (fallbackName != null && !fallbackName.isEmpty() ? fallbackName
                : (hasCoords ? formatCoordPair(lat, lon) : url)));
        String finalQuery = !queryText.isEmpty() ? queryText
                : (!placeName.isEmpty() ? placeName
                : (hasCoords ? formatCoordPair(lat, lon) : url));

        return new Destination(UUID.randomUUID().toString(), name, finalQuery, lat, lon,
                hasCoords, url, System.currentTimeMillis());
    }

    private static double[] parseLatLonPair(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String[] parts = raw.trim().split(",");
        if (parts.length < 2) return null;
        Double lat = HeadUnitProxyServer.parseFiniteCoord(parts[0], -90.0, 90.0);
        Double lon = HeadUnitProxyServer.parseFiniteCoord(parts[1], -180.0, 180.0);
        if (lat == null || lon == null) return null;
        return new double[]{lat, lon};
    }

    private static String formatCoordPair(double lat, double lon) {
        return String.format(Locale.US, "%.5f,%.5f", lat, lon);
    }

    private static String urlDecodePlus(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return raw.replace('+', ' ');
        }
    }

    private static String strField(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return "";
        try {
            return obj.get(key).getAsString().trim();
        } catch (Exception e) {
            return "";
        }
    }
}
