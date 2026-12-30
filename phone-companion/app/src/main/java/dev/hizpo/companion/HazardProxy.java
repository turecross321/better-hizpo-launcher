package dev.hizpo.companion;

import android.net.Network;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Live road closures & traffic hazards proxy for {@code GET /local/hazards?lat=&lon=&radiusKm=}.
 * Queries Finnish Digitraffic Traffic Messages v1 over the phone's validated internet
 * {@link Network} and caches results per 0.10° spatial grid cell for 5 minutes.
 */
public final class HazardProxy {
    static final long CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final int CACHE_MAX_ENTRIES = 64;
    static final double DEFAULT_RADIUS_KM = 25.0;
    static final double MIN_RADIUS_KM = 1.0;
    static final double MAX_RADIUS_KM = 100.0;
    private static final int MAX_RESULTS = 25;
    private static final String DIGITRAFFIC_URL =
            "https://tie.digitraffic.fi/api/traffic-message/v1/messages"
                    + "?inactiveHours=0&includeAreaGeometry=false"
                    + "&situationType=TRAFFIC_ANNOUNCEMENT"
                    + "&situationType=ROAD_WORK"
                    + "&situationType=WEIGHT_RESTRICTION";
    private static final Gson GSON = new Gson();

    static final class FetchResult {
        final int httpCode;
        final JsonObject body;

        FetchResult(int httpCode, JsonObject body) {
            this.httpCode = httpCode;
            this.body = body;
        }
    }

    private static final class HazardItem {
        final String id;
        final String type;
        final String title;
        final String description;
        final String road;
        final double lat;
        final double lon;
        final double distanceKm;

        HazardItem(String id, String type, String title, String description, String road,
                   double lat, double lon, double distanceKm) {
            this.id = id;
            this.type = type;
            this.title = title;
            this.description = description;
            this.road = road;
            this.lat = lat;
            this.lon = lon;
            this.distanceKm = distanceKm;
        }
    }

    private final PhoneTelemetry telemetry;
    private final HeadUnitProxyServer.TtlCache cache =
            new HeadUnitProxyServer.TtlCache(CACHE_TTL_MS, CACHE_MAX_ENTRIES);
    private final OkHttpClient baseHttp = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build();

    public HazardProxy(PhoneTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    public FetchResult fetch(double lat, double lon, double rawRadiusKm) {
        double radiusKm = clampRadiusKm(rawRadiusKm);
        String cacheKey = hazardCellKey(lat, lon, radiusKm);
        long nowMs = System.currentTimeMillis();

        JsonObject cached = cache.getFresh(cacheKey, nowMs);
        if (cached != null) {
            JsonObject copy = cached.deepCopy();
            copy.addProperty("cached", true);
            return new FetchResult(200, copy);
        }

        Network net = telemetry != null ? telemetry.findInternetNetwork() : null;
        OkHttpClient client = HeadUnitProxyServer.buildInternetClient(baseHttp, net);
        Request req = new Request.Builder()
                .url(DIGITRAFFIC_URL)
                .header("Digitraffic-User", "HizpoBridge/1.0")
                .header("Accept", "application/json")
                .build();

        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                return errorResult(502, "Digitraffic HTTP " + resp.code());
            }
            ResponseBody body = resp.body();
            String raw = body != null ? body.string() : "";
            JsonObject parsed = parseDigitrafficGeoJson(raw, lat, lon, radiusKm, nowMs);
            if (parsed == null) {
                return errorResult(502, "Malformed Digitraffic GeoJSON response");
            }
            cache.put(cacheKey, parsed, nowMs);
            JsonObject out = parsed.deepCopy();
            out.addProperty("cached", false);
            return new FetchResult(200, out);
        } catch (Exception e) {
            return errorResult(502, "Hazard fetch failed: " + e.getMessage());
        }
    }

    // --- Pure-Java helpers (unit-tested in HazardProxyTest) ---

    static double clampRadiusKm(double rawRadiusKm) {
        if (!Double.isFinite(rawRadiusKm) || rawRadiusKm <= 0.0) return DEFAULT_RADIUS_KM;
        return Math.max(MIN_RADIUS_KM, Math.min(MAX_RADIUS_KM, rawRadiusKm));
    }

    static double roundToHazardGrid(double deg) {
        double r = Math.round(deg * 10.0) / 10.0;
        return r == 0.0 ? 0.0 : r;
    }

    static String hazardCellKey(double lat, double lon, double radiusKm) {
        return String.format(Locale.US, "%.1f,%.1f:%.0f",
                roundToHazardGrid(lat), roundToHazardGrid(lon), clampRadiusKm(radiusKm));
    }

    static JsonObject parseDigitrafficGeoJson(String json, double lat, double lon, double radiusKm) {
        return parseDigitrafficGeoJson(json, lat, lon, radiusKm, System.currentTimeMillis());
    }

    static JsonObject parseDigitrafficGeoJson(
            String json, double lat, double lon, double radiusKm, long fetchedAtMs) {
        if (json == null || json.trim().isEmpty()) return null;
        double effectiveRadius = clampRadiusKm(radiusKm);
        try {
            JsonObject root = GSON.fromJson(json, JsonObject.class);
            if (root == null || !root.has("features") || !root.get("features").isJsonArray()) {
                return null;
            }
            JsonArray features = root.getAsJsonArray("features");
            List<HazardItem> items = new ArrayList<>();

            for (JsonElement el : features) {
                if (!el.isJsonObject()) continue;
                JsonObject feat = el.getAsJsonObject();
                if (!feat.has("geometry") || !feat.get("geometry").isJsonObject()) continue;
                if (!feat.has("properties") || !feat.get("properties").isJsonObject()) continue;

                double[] nearestCoord = findNearestGeometryCoord(
                        feat.getAsJsonObject("geometry"), lat, lon);
                if (nearestCoord == null) continue;

                double distKm = haversineKm(lat, lon, nearestCoord[0], nearestCoord[1]);
                if (distKm > effectiveRadius) continue;

                JsonObject props = feat.getAsJsonObject("properties");
                String id = strField(props, "situationId");
                String type = strField(props, "situationType");
                if (type.isEmpty()) type = "TRAFFIC_ANNOUNCEMENT";

                JsonObject ann = selectAnnouncement(props);
                String title = ann != null ? strField(ann, "title") : "";
                String desc = extractDescription(ann);
                String road = extractRoad(ann, title);

                if (title.isEmpty() && desc.isEmpty()) continue;
                if (title.isEmpty()) title = road.isEmpty() ? type : road;

                items.add(new HazardItem(
                        id,
                        type,
                        title,
                        desc,
                        road,
                        nearestCoord[0],
                        nearestCoord[1],
                        Math.round(distKm * 10.0) / 10.0
                ));
            }

            Collections.sort(items, Comparator.comparingDouble(h -> h.distanceKm));

            JsonArray hazardsArr = new JsonArray();
            int count = Math.min(MAX_RESULTS, items.size());
            for (int i = 0; i < count; i++) {
                HazardItem h = items.get(i);
                JsonObject obj = new JsonObject();
                obj.addProperty("id", h.id);
                obj.addProperty("type", h.type);
                obj.addProperty("title", h.title);
                obj.addProperty("description", h.description);
                obj.addProperty("road", h.road);
                obj.addProperty("lat", h.lat);
                obj.addProperty("lon", h.lon);
                obj.addProperty("distanceKm", h.distanceKm);
                hazardsArr.add(obj);
            }

            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("count", count);
            out.addProperty("fetchedAtMs", fetchedAtMs);
            out.addProperty("cached", false);
            out.add("hazards", hazardsArr);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns {@code [lat, lon]} of the geometry coordinate closest to {@code (refLat, refLon)}. */
    static double[] findNearestGeometryCoord(JsonObject geom, double refLat, double refLon) {
        String type = strField(geom, "type");
        if (!geom.has("coordinates") || !geom.get("coordinates").isJsonArray()) return null;
        JsonArray coords = geom.getAsJsonArray("coordinates");

        if ("Point".equals(type)) {
            return extractLonLatPair(coords);
        }

        double[] best = null;
        double bestDist = Double.MAX_VALUE;
        if ("LineString".equals(type)) {
            for (JsonElement pt : coords) {
                double[] latLon = pt.isJsonArray() ? extractLonLatPair(pt.getAsJsonArray()) : null;
                if (latLon == null) continue;
                double d = haversineKm(refLat, refLon, latLon[0], latLon[1]);
                if (d < bestDist) {
                    bestDist = d;
                    best = latLon;
                }
            }
            return best;
        }
        if ("MultiLineString".equals(type)) {
            for (JsonElement lineEl : coords) {
                if (!lineEl.isJsonArray()) continue;
                for (JsonElement pt : lineEl.getAsJsonArray()) {
                    double[] latLon = pt.isJsonArray() ? extractLonLatPair(pt.getAsJsonArray()) : null;
                    if (latLon == null) continue;
                    double d = haversineKm(refLat, refLon, latLon[0], latLon[1]);
                    if (d < bestDist) {
                        bestDist = d;
                        best = latLon;
                    }
                }
            }
            return best;
        }
        return null;
    }

    private static double[] extractLonLatPair(JsonArray arr) {
        if (arr == null || arr.size() < 2) return null;
        try {
            double lon = arr.get(0).getAsDouble();
            double lat = arr.get(1).getAsDouble();
            if (!Double.isFinite(lat) || !Double.isFinite(lon)) return null;
            return new double[]{lat, lon};
        } catch (Exception e) {
            return null;
        }
    }

    private static JsonObject selectAnnouncement(JsonObject props) {
        if (!props.has("announcements") || !props.get("announcements").isJsonArray()) return null;
        JsonArray anns = props.getAsJsonArray("announcements");
        if (anns.size() == 0) return null;
        JsonObject fallback = null;
        for (JsonElement el : anns) {
            if (!el.isJsonObject()) continue;
            JsonObject a = el.getAsJsonObject();
            if (fallback == null) fallback = a;
            String lang = strField(a, "language").toUpperCase(Locale.US);
            if ("FI".equals(lang)) return a;
        }
        return fallback;
    }

    private static String extractDescription(JsonObject ann) {
        if (ann == null) return "";
        StringBuilder sb = new StringBuilder();
        if (ann.has("location") && ann.get("location").isJsonObject()) {
            String locDesc = strField(ann.getAsJsonObject("location"), "description");
            if (!locDesc.isEmpty()) sb.append(locDesc.replace("\n", " ").trim());
        }
        if (ann.has("features") && ann.get("features").isJsonArray()) {
            for (JsonElement fe : ann.getAsJsonArray("features")) {
                if (!fe.isJsonObject()) continue;
                String name = strField(fe.getAsJsonObject(), "name");
                if (!name.isEmpty()) {
                    if (sb.length() > 0) sb.append(" · ");
                    sb.append(name);
                }
            }
        }
        return sb.toString().trim();
    }

    private static String extractRoad(JsonObject ann, String title) {
        if (ann != null && ann.has("locationDetails") && ann.get("locationDetails").isJsonObject()) {
            JsonObject ld = ann.getAsJsonObject("locationDetails");
            if (ld.has("roadAddressLocation") && ld.get("roadAddressLocation").isJsonObject()) {
                JsonObject ral = ld.getAsJsonObject("roadAddressLocation");
                if (ral.has("primaryPoint") && ral.get("primaryPoint").isJsonObject()) {
                    JsonObject pp = ral.getAsJsonObject("primaryPoint");
                    if (pp.has("roadAddress") && pp.get("roadAddress").isJsonObject()) {
                        JsonObject ra = pp.getAsJsonObject("roadAddress");
                        if (ra.has("road") && !ra.get("road").isJsonNull()) {
                            int roadNum = ra.get("road").getAsInt();
                            if (roadNum > 0) return "Tie " + roadNum;
                        }
                    }
                }
            }
        }
        if (title != null && !title.isEmpty()) {
            int comma = title.indexOf(',');
            String first = comma > 0 ? title.substring(0, comma).trim() : title.trim();
            if (first.length() <= 24) return first;
        }
        return "";
    }

    static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        final double R = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return R * c;
    }

    private static String strField(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return "";
        try {
            return obj.get(key).getAsString().trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static FetchResult errorResult(int code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("ok", false);
        err.addProperty("error", message);
        return new FetchResult(code, err);
    }
}
