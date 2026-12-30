package dev.hizpo.companion;

import android.content.Context;
import android.net.Network;
import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Local HTTP proxy listening on port {@code 8766} on the phone so the Head Unit's 206 Home
 * launcher can call {@code /local/*} (telemetry, status, weather) and {@code /api/*} over the
 * AA SoftAP Wi-Fi while the phone forwards bridge requests to the Pi 5 over Tailscale/4G.
 */
public final class HeadUnitProxyServer {
    private static final String TAG = "206HuProxy";
    public static final int PORT = 8766;
    static final long WEATHER_TTL_MS = 15 * 60 * 1000L;
    private static final int WEATHER_CACHE_MAX_ENTRIES = 64;
    private static final Gson GSON = new Gson();

    private final Prefs prefs;
    private final AdbTunnelClient adbTunnel;
    private final WifiTracker wifiTracker;
    private final PhoneTelemetry telemetry;
    private final WeatherCache weatherCache = new WeatherCache(WEATHER_TTL_MS, WEATHER_CACHE_MAX_ENTRIES);
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.MINUTES)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build();
    private final OkHttpClient weatherHttp = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .build();

    private volatile ServerSocket serverSocket;
    private volatile boolean running;

    public HeadUnitProxyServer(Context ctx, Prefs prefs, AdbTunnelClient adbTunnel, WifiTracker wifiTracker) {
        this.prefs = prefs;
        this.adbTunnel = adbTunnel;
        this.wifiTracker = wifiTracker;
        this.telemetry = new PhoneTelemetry(ctx, wifiTracker, prefs);
    }

    public void start() {
        if (running) return;
        running = true;
        pool.execute(() -> {
            try {
                serverSocket = new ServerSocket(PORT);
                Log.i(TAG, "Listening on :" + PORT);
                while (running) {
                    Socket client = serverSocket.accept();
                    pool.execute(() -> handleClient(client));
                }
            } catch (IOException e) {
                if (running) Log.w(TAG, "Proxy accept loop ended: " + e.getMessage());
            }
        });
    }

    public void stop() {
        running = false;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (Exception ignored) {}
        }
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeJsonError(out, 400, "Malformed request line");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String requestTarget = parts[1];

            int contentLength = 0;
            String contentType = "application/json";
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    String k = line.substring(0, idx).trim().toLowerCase(Locale.US);
                    String v = line.substring(idx + 1).trim();
                    if ("content-length".equals(k)) {
                        try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                    } else if ("content-type".equals(k)) {
                        contentType = v;
                    }
                }
            }

            byte[] reqBody = new byte[0];
            if (contentLength > 0 && contentLength <= 25 * 1024 * 1024) {
                reqBody = readExact(in, contentLength);
            }

            int qIdx = requestTarget.indexOf('?');
            String path = qIdx >= 0 ? requestTarget.substring(0, qIdx) : requestTarget;
            String query = qIdx >= 0 ? requestTarget.substring(qIdx + 1) : "";

            if ("/local/status".equals(path)) {
                handleLocalStatus(out);
                return;
            }
            if ("/local/telemetry".equals(path)) {
                handleLocalTelemetry(out);
                return;
            }
            if ("/local/weather".equals(path)) {
                handleLocalWeather(out, method, query);
                return;
            }
            if (path.startsWith("/local/")) {
                writeJsonError(out, 404, "Unknown local endpoint: " + path);
                return;
            }

            String targetUrl = prefs.getBridgeUrl() + requestTarget;
            Request.Builder rb = prefs.applyAuthHeaders(new Request.Builder().url(targetUrl));

            if ("POST".equals(method) || "PUT".equals(method)) {
                rb.method(method, RequestBody.create(reqBody, MediaType.parse(contentType)));
            } else {
                rb.method(method, null);
            }

            try (Response resp = http.newCall(rb.build()).execute()) {
                ResponseBody body = resp.body();
                byte[] respBytes = body != null ? body.bytes() : new byte[0];
                String respType = resp.header("Content-Type", "application/json");
                writeResponse(out, resp.code(), respType, respBytes);
            }
        } catch (Exception e) {
            Log.w(TAG, "Proxy request failed: " + e.getMessage());
            try {
                writeJsonError(sock.getOutputStream(), 502, String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
    }

    private void handleLocalStatus(OutputStream out) throws IOException {
        PhoneTelemetry.Snapshot snap = telemetry.capture();
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", true);
        obj.addProperty("adbTunnelConnected", adbTunnel.isConnected());
        String huIp = wifiTracker != null ? wifiTracker.resolveHeadUnitIp(prefs) : null;
        if (huIp != null) obj.addProperty("headUnitIp", huIp);
        obj.addProperty("phoneName", snap.phoneName);
        obj.addProperty("bridgeUrl", prefs.getBridgeUrl());
        obj.addProperty("companionVersion", snap.companionVersion);
        obj.add("capabilities", snap.capabilitiesJson());
        obj.add("telemetry", snap.toJson());
        writeJson(out, 200, obj);
    }

    private void handleLocalTelemetry(OutputStream out) throws IOException {
        PhoneTelemetry.Snapshot snap = telemetry.capture();
        JsonObject obj = snap.toJson();
        obj.addProperty("ok", true);
        obj.addProperty("adbTunnelConnected", adbTunnel.isConnected());
        writeJson(out, 200, obj);
    }

    private void handleLocalWeather(OutputStream out, String method, String query) throws IOException {
        if (!"GET".equals(method)) {
            writeJsonError(out, 400, "GET required for /local/weather");
            return;
        }
        Map<String, String> params = parseQueryParams(query);
        Double lat = parseFiniteCoord(params.get("lat"), -90.0, 90.0);
        Double lon = parseFiniteCoord(params.get("lon"), -180.0, 180.0);
        if (lat == null || lon == null) {
            writeJsonError(out, 400, "Missing or invalid lat/lon query parameters");
            return;
        }

        double cellLat = roundToGrid(lat);
        double cellLon = roundToGrid(lon);
        String cellKey = weatherCellKey(cellLat, cellLon);
        long nowMs = System.currentTimeMillis();

        JsonObject cached = weatherCache.getFresh(cellKey, nowMs);
        if (cached != null) {
            JsonObject copy = cached.deepCopy();
            copy.addProperty("cached", true);
            writeJson(out, 200, copy);
            return;
        }

        String url = String.format(
                Locale.US,
                "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f"
                        + "&current=temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,weather_code,is_day"
                        + "&timezone=auto",
                cellLat, cellLon);

        OkHttpClient client = clientForInternet(telemetry.findInternetNetwork());
        Request req = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build();

        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                writeJsonError(out, 502, "Open-Meteo HTTP " + resp.code());
                return;
            }
            ResponseBody body = resp.body();
            String raw = body != null ? body.string() : "";
            JsonObject parsed = parseOpenMeteoResponse(raw, cellLat, cellLon, cellKey, nowMs);
            if (parsed == null) {
                writeJsonError(out, 502, "Malformed Open-Meteo response");
                return;
            }
            weatherCache.put(cellKey, parsed, nowMs);
            JsonObject outJson = parsed.deepCopy();
            outJson.addProperty("cached", false);
            writeJson(out, 200, outJson);
        } catch (Exception e) {
            writeJsonError(out, 502, "Weather fetch failed: " + e.getMessage());
        }
    }

    private OkHttpClient clientForInternet(Network net) {
        if (net == null) return weatherHttp;
        return weatherHttp.newBuilder()
                .socketFactory(net.getSocketFactory())
                .dns(new Dns() {
                    @Override
                    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
                        return Arrays.asList(net.getAllByName(hostname));
                    }
                })
                .build();
    }

    // --- Pure helpers (unit-tested in PhoneTelemetryTest) ---

    static double roundToGrid(double deg) {
        double r = Math.round(deg * 20.0) / 20.0;
        return r == 0.0 ? 0.0 : r;
    }

    static String weatherCellKey(double lat, double lon) {
        return String.format(Locale.US, "%.2f,%.2f", roundToGrid(lat), roundToGrid(lon));
    }

    static Double parseFiniteCoord(String raw, double min, double max) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            double v = Double.parseDouble(raw.trim());
            if (!Double.isFinite(v) || v < min || v > max) return null;
            return v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Map<String, String> parseQueryParams(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String rawK = eq >= 0 ? pair.substring(0, eq) : pair;
            String rawV = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                String k = URLDecoder.decode(rawK, StandardCharsets.UTF_8.name());
                String v = URLDecoder.decode(rawV, StandardCharsets.UTF_8.name());
                map.put(k, v);
            } catch (Exception ignored) {}
        }
        return map;
    }

    static JsonObject parseOpenMeteoResponse(
            String rawJson,
            double cellLat,
            double cellLon,
            String cellKey,
            long fetchedAtMs) {
        if (rawJson == null || rawJson.trim().isEmpty()) return null;
        try {
            JsonObject root = GSON.fromJson(rawJson, JsonObject.class);
            if (root == null || !root.has("current") || !root.get("current").isJsonObject()) {
                return null;
            }
            JsonObject cur = root.getAsJsonObject("current");
            if (!cur.has("temperature_2m")) return null;

            double tempC = cur.get("temperature_2m").getAsDouble();
            double feelsC = cur.has("apparent_temperature")
                    ? cur.get("apparent_temperature").getAsDouble()
                    : tempC;
            int humidity = cur.has("relative_humidity_2m")
                    ? cur.get("relative_humidity_2m").getAsInt()
                    : -1;
            double windKmh = cur.has("wind_speed_10m")
                    ? cur.get("wind_speed_10m").getAsDouble()
                    : 0.0;
            int wmoCode = cur.has("weather_code")
                    ? cur.get("weather_code").getAsInt()
                    : 0;
            boolean isDay = !cur.has("is_day") || cur.get("is_day").getAsInt() == 1;
            String timezone = root.has("timezone") && !root.get("timezone").isJsonNull()
                    ? root.get("timezone").getAsString()
                    : "UTC";

            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("cellKey", cellKey);
            out.addProperty("lat", cellLat);
            out.addProperty("lon", cellLon);
            out.addProperty("fetchedAtMs", fetchedAtMs);
            out.addProperty("temperatureC", tempC);
            out.addProperty("feelsLikeC", feelsC);
            out.addProperty("humidityPct", humidity);
            out.addProperty("windKmh", windKmh);
            out.addProperty("weatherCode", wmoCode);
            out.addProperty("condition", describeWmoCode(wmoCode));
            out.addProperty("isDay", isDay);
            out.addProperty("timezone", timezone);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    static String describeWmoCode(int code) {
        if (code == 0) return "Clear";
        if (code == 1) return "Mainly clear";
        if (code == 2) return "Partly cloudy";
        if (code == 3) return "Overcast";
        if (code == 45 || code == 48) return "Fog";
        if (code == 51 || code == 53 || code == 55) return "Drizzle";
        if (code == 56 || code == 57) return "Freezing drizzle";
        if (code == 61 || code == 63 || code == 65) return "Rain";
        if (code == 66 || code == 67) return "Freezing rain";
        if (code == 71 || code == 73 || code == 75 || code == 77) return "Snow";
        if (code == 80 || code == 81 || code == 82) return "Rain showers";
        if (code == 85 || code == 86) return "Snow showers";
        if (code == 95 || code == 96 || code == 99) return "Thunderstorm";
        return "Cloudy";
    }

    static String reasonPhrase(int code) {
        switch (code) {
            case 200: return "OK";
            case 201: return "Created";
            case 204: return "No Content";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            default: return (code >= 200 && code < 300) ? "OK" : "Error";
        }
    }

    /** Thread-safe TTL cache for rounded 0.05-degree weather grid cells. */
    static final class WeatherCache {
        private static final class Entry {
            final JsonObject payload;
            final long fetchedAtMs;

            Entry(JsonObject payload, long fetchedAtMs) {
                this.payload = payload;
                this.fetchedAtMs = fetchedAtMs;
            }
        }

        private final long ttlMs;
        private final int maxEntries;
        private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

        WeatherCache(long ttlMs, int maxEntries) {
            this.ttlMs = ttlMs;
            this.maxEntries = Math.max(1, maxEntries);
        }

        JsonObject getFresh(String key, long nowMs) {
            Entry e = entries.get(key);
            if (e == null) return null;
            if ((nowMs - e.fetchedAtMs) >= ttlMs) {
                entries.remove(key, e);
                return null;
            }
            return e.payload;
        }

        void put(String key, JsonObject payload, long nowMs) {
            if (entries.size() >= maxEntries) {
                prune(nowMs);
            }
            entries.put(key, new Entry(payload, nowMs));
        }

        int size() {
            return entries.size();
        }

        private void prune(long nowMs) {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Entry> pair = it.next();
                Entry e = pair.getValue();
                if ((nowMs - e.fetchedAtMs) >= ttlMs) {
                    it.remove();
                } else if (e.fetchedAtMs < oldestTs) {
                    oldestTs = e.fetchedAtMs;
                    oldestKey = pair.getKey();
                }
            }
            if (entries.size() >= maxEntries && oldestKey != null) {
                entries.remove(oldestKey);
            }
        }
    }

    // --- Wire helpers ---

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return baos.toString(StandardCharsets.UTF_8.name());
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] out = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(out, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return out;
    }

    private static void writeJson(OutputStream out, int code, JsonObject obj) throws IOException {
        writeResponse(out, code, "application/json; charset=utf-8", obj.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeJsonError(OutputStream out, int code, String message) throws IOException {
        JsonObject err = new JsonObject();
        err.addProperty("ok", false);
        err.addProperty("error", message != null ? message : reasonPhrase(code));
        writeJson(out, code, err);
    }

    private static void writeResponse(OutputStream out, int code, String contentType, byte[] body) throws IOException {
        String header = "HTTP/1.1 " + code + " " + reasonPhrase(code) + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
