package dev.hizpo.companion;

import android.content.Context;
import android.net.Network;
import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.HttpUrl;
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
    static final int MAX_PROXY_REQUEST_BODY_BYTES = 256 * 1024;
    static final int MAX_PROXY_RESPONSE_BODY_BYTES = 8 * 1024 * 1024;
    private static final Set<String> ALLOWED_PROXY_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "api.trafikinfo.trafikverket.se",
            "opendata-download-warnings.smhi.se",
            "api.krisinformation.se",
            "polisen.se",
            "tie.digitraffic.fi",
            "overpass-api.de",
            "overpass.kumi.systems",
            "maps.mail.ru"
    )));
    private static final Map<String, String> SAFE_PROXY_HEADERS = createSafeProxyHeaders();
    private static final Gson GSON = new Gson();

    private final Prefs prefs;
    private final AdbTunnelClient adbTunnel;
    private final WifiTracker wifiTracker;
    private final PhoneTelemetry telemetry;
    private final WeatherCache weatherCache = new WeatherCache(WEATHER_TTL_MS, WEATHER_CACHE_MAX_ENTRIES);
    private final FuelPriceProxy fuelPriceProxy;
    private final HazardProxy hazardProxy;
    private final DestinationQueue destinationQueue;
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
        this.fuelPriceProxy = new FuelPriceProxy(ctx, telemetry);
        this.hazardProxy = new HazardProxy(telemetry);
        this.destinationQueue = new DestinationQueue(ctx);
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
            if ("/local/fuel".equals(path)) {
                handleLocalFuel(out, method, query);
                return;
            }
            if ("/local/hazards".equals(path)) {
                handleLocalHazards(out, method, query);
                return;
            }
            if ("/local/destination/pending".equals(path)) {
                handleLocalDestinationPending(out, method);
                return;
            }
            if ("/local/destination".equals(path)) {
                handleLocalDestinationEnqueue(out, method, reqBody);
                return;
            }
            if ("/local/destination/ack".equals(path)) {
                handleLocalDestinationAck(out, method, reqBody);
                return;
            }
            if ("/local/proxy".equals(path)) {
                handleLocalProxy(out, method, reqBody);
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

    private void handleLocalFuel(OutputStream out, String method, String query) throws IOException {
        if (!"GET".equals(method)) {
            writeJsonError(out, 405, "GET required for /local/fuel");
            return;
        }
        Map<String, String> params = parseQueryParams(query);
        Double lat = parseFiniteCoord(params.get("lat"), -90.0, 90.0);
        Double lon = parseFiniteCoord(params.get("lon"), -180.0, 180.0);
        if (lat == null || lon == null) {
            writeJsonError(out, 400, "Missing or invalid lat/lon query parameters");
            return;
        }
        FuelPriceProxy.FetchResult res = fuelPriceProxy.fetch(lat, lon, params.get("fuelType"));
        writeJson(out, res.httpCode, res.body);
    }

    private void handleLocalHazards(OutputStream out, String method, String query) throws IOException {
        if (!"GET".equals(method)) {
            writeJsonError(out, 405, "GET required for /local/hazards");
            return;
        }
        Map<String, String> params = parseQueryParams(query);
        Double lat = parseFiniteCoord(params.get("lat"), -90.0, 90.0);
        Double lon = parseFiniteCoord(params.get("lon"), -180.0, 180.0);
        if (lat == null || lon == null) {
            writeJsonError(out, 400, "Missing or invalid lat/lon query parameters");
            return;
        }
        double radiusKm = HazardProxy.DEFAULT_RADIUS_KM;
        String rawRadius = params.get("radiusKm");
        if (rawRadius != null && !rawRadius.trim().isEmpty()) {
            try {
                radiusKm = Double.parseDouble(rawRadius.trim());
            } catch (NumberFormatException e) {
                writeJsonError(out, 400, "Invalid radiusKm query parameter");
                return;
            }
        }
        HazardProxy.FetchResult res = hazardProxy.fetch(lat, lon, radiusKm);
        writeJson(out, res.httpCode, res.body);
    }

    private void handleLocalDestinationPending(OutputStream out, String method) throws IOException {
        if (!"GET".equals(method)) {
            writeJsonError(out, 405, "GET required for /local/destination/pending");
            return;
        }
        writeJson(out, 200, destinationQueue.toPendingJson());
    }

    private void handleLocalDestinationEnqueue(OutputStream out, String method, byte[] reqBody) throws IOException {
        if (!"POST".equals(method)) {
            writeJsonError(out, 405, "POST required for /local/destination");
            return;
        }
        try {
            String raw = new String(reqBody, StandardCharsets.UTF_8);
            JsonObject body = GSON.fromJson(raw, JsonObject.class);
            if (body == null) {
                writeJsonError(out, 400, "JSON body required");
                return;
            }
            String name = body.has("name") && !body.get("name").isJsonNull()
                    ? body.get("name").getAsString().trim() : "";
            String query = body.has("query") && !body.get("query").isJsonNull()
                    ? body.get("query").getAsString().trim() : "";
            Double lat = body.has("lat") && !body.get("lat").isJsonNull()
                    ? parseFiniteCoord(body.get("lat").getAsString(), -90.0, 90.0) : null;
            Double lon = body.has("lon") && !body.get("lon").isJsonNull()
                    ? parseFiniteCoord(body.get("lon").getAsString(), -180.0, 180.0) : null;
            boolean hasCoords = lat != null && lon != null;

            if (name.isEmpty() && query.isEmpty() && !hasCoords) {
                writeJsonError(out, 400, "Destination requires name, query, or lat/lon");
                return;
            }
            if (name.isEmpty()) {
                name = !query.isEmpty() ? query : String.format(Locale.US, "%.5f,%.5f", lat, lon);
            }
            if (query.isEmpty()) {
                query = hasCoords ? String.format(Locale.US, "%.5f,%.5f", lat, lon) : name;
            }

            DestinationQueue.Destination dest = new DestinationQueue.Destination(
                    null, name, query,
                    hasCoords ? lat : 0.0, hasCoords ? lon : 0.0,
                    hasCoords, "", System.currentTimeMillis());
            destinationQueue.enqueue(dest);

            JsonObject resp = new JsonObject();
            resp.addProperty("ok", true);
            resp.add("destination", dest.toJson());
            writeJson(out, 200, resp);
        } catch (Exception e) {
            writeJsonError(out, 400, "Invalid JSON payload: " + e.getMessage());
        }
    }

    private void handleLocalDestinationAck(OutputStream out, String method, byte[] reqBody) throws IOException {
        if (!"POST".equals(method)) {
            writeJsonError(out, 405, "POST required for /local/destination/ack");
            return;
        }
        try {
            String raw = new String(reqBody, StandardCharsets.UTF_8);
            JsonObject body = GSON.fromJson(raw, JsonObject.class);
            String id = body != null && body.has("id") && !body.get("id").isJsonNull()
                    ? body.get("id").getAsString().trim() : "";
            if (id.isEmpty()) {
                writeJsonError(out, 400, "Missing destination id");
                return;
            }
            boolean removed = destinationQueue.ack(id);
            JsonObject resp = new JsonObject();
            resp.addProperty("ok", true);
            resp.addProperty("id", id);
            resp.addProperty("removed", removed);
            writeJson(out, 200, resp);
        } catch (Exception e) {
            writeJsonError(out, 400, "Invalid JSON payload: " + e.getMessage());
        }
    }

    private void handleLocalProxy(OutputStream out, String method, byte[] reqBody) throws IOException {
        if (!"POST".equals(method)) {
            writeJsonError(out, 405, "POST required for /local/proxy");
            return;
        }
        if (reqBody == null || reqBody.length == 0) {
            writeJsonError(out, 400, "JSON body required");
            return;
        }
        if (reqBody.length > (MAX_PROXY_REQUEST_BODY_BYTES * 2) + 16384) {
            writeJsonError(out, 400, "Proxy request payload too large");
            return;
        }

        JsonObject reqJson;
        try {
            String raw = new String(reqBody, StandardCharsets.UTF_8);
            reqJson = GSON.fromJson(raw, JsonObject.class);
        } catch (Exception e) {
            writeJsonError(out, 400, "Invalid JSON payload: " + e.getMessage());
            return;
        }
        if (reqJson == null) {
            writeJsonError(out, 400, "JSON body required");
            return;
        }

        String upstreamMethod = getOptionalString(reqJson, "method");
        if (upstreamMethod == null) {
            writeJsonError(out, 400, "Missing upstream method");
            return;
        }
        upstreamMethod = upstreamMethod.trim().toUpperCase(Locale.US);
        if (!"GET".equals(upstreamMethod) && !"POST".equals(upstreamMethod)) {
            writeJsonError(out, 400, "Only GET and POST upstream methods are allowed");
            return;
        }

        String rawUrl = getOptionalString(reqJson, "url");
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            writeJsonError(out, 400, "Missing url");
            return;
        }
        rawUrl = rawUrl.trim();
        if (!isAllowedProxyUrl(rawUrl)) {
            writeJsonError(out, 403, "URL is not allowlisted");
            return;
        }

        String upstreamBody = getOptionalString(reqJson, "body");
        byte[] upstreamBodyBytes = upstreamBody != null
                ? upstreamBody.getBytes(StandardCharsets.UTF_8)
                : new byte[0];
        if (upstreamBodyBytes.length > MAX_PROXY_REQUEST_BODY_BYTES) {
            writeJsonError(out, 400, "Request body exceeds 256 KB limit");
            return;
        }

        String rawContentType = getOptionalString(reqJson, "contentType");
        MediaType mediaType = null;
        if (rawContentType != null && !rawContentType.trim().isEmpty()) {
            mediaType = MediaType.parse(rawContentType.trim());
            if (mediaType == null) {
                writeJsonError(out, 400, "Invalid contentType");
                return;
            }
        }

        Map<String, String> rawHeaders = new LinkedHashMap<>();
        if (reqJson.has("headers") && !reqJson.get("headers").isJsonNull()) {
            if (!reqJson.get("headers").isJsonObject()) {
                writeJsonError(out, 400, "headers must be a JSON object");
                return;
            }
            JsonObject headersObj = reqJson.getAsJsonObject("headers");
            for (Map.Entry<String, JsonElement> entry : headersObj.entrySet()) {
                JsonElement val = entry.getValue();
                if (val != null && val.isJsonPrimitive()) {
                    rawHeaders.put(entry.getKey(), val.getAsString());
                }
            }
        }
        Map<String, String> safeHeaders = sanitizeProxyHeaders(rawHeaders);

        Request.Builder rb = new Request.Builder().url(rawUrl);
        for (Map.Entry<String, String> h : safeHeaders.entrySet()) {
            rb.header(h.getKey(), h.getValue());
        }
        if ("POST".equals(upstreamMethod)) {
            if (mediaType == null) {
                mediaType = MediaType.parse("text/plain; charset=utf-8");
            }
            rb.post(RequestBody.create(upstreamBodyBytes, mediaType));
        } else {
            rb.get();
        }

        OkHttpClient client = clientForInternet(telemetry.findInternetNetwork())
                .newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .readTimeout(20, TimeUnit.SECONDS)
                .build();

        try (Response resp = client.newCall(rb.build()).execute()) {
            ResponseBody respBody = resp.body();
            byte[] respBytes;
            if (respBody == null) {
                respBytes = new byte[0];
            } else {
                if (respBody.contentLength() > MAX_PROXY_RESPONSE_BODY_BYTES) {
                    writeJsonError(out, 502, "Upstream response exceeds 8 MB limit");
                    return;
                }
                respBytes = readBounded(respBody.byteStream(), MAX_PROXY_RESPONSE_BODY_BYTES);
                if (respBytes == null) {
                    writeJsonError(out, 502, "Upstream response exceeds 8 MB limit");
                    return;
                }
            }

            JsonObject outJson = new JsonObject();
            outJson.addProperty("ok", true);
            outJson.addProperty("code", resp.code());
            outJson.addProperty("contentType", resp.header("Content-Type", ""));
            outJson.addProperty("body", new String(respBytes, StandardCharsets.UTF_8));
            writeJson(out, 200, outJson);
        } catch (Exception e) {
            writeJsonError(out, 502, "Proxy request failed: " + e.getMessage());
        }
    }

    private static String getOptionalString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) return null;
        return el.getAsString();
    }

    private OkHttpClient clientForInternet(Network net) {
        return buildInternetClient(weatherHttp, net);
    }

    static OkHttpClient buildInternetClient(OkHttpClient base, Network net) {
        if (net == null) return base;
        return base.newBuilder()
                .socketFactory(net.getSocketFactory())
                .dns(new Dns() {
                    @Override
                    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
                        return Arrays.asList(net.getAllByName(hostname));
                    }
                })
                .build();
    }

    // --- Pure helpers (unit-tested in PhoneTelemetryTest / TrafficProxyTest) ---

    private static Map<String, String> createSafeProxyHeaders() {
        Map<String, String> safe = new HashMap<>();
        safe.put("accept", "Accept");
        safe.put("accept-language", "Accept-Language");
        safe.put("user-agent", "User-Agent");
        safe.put("digitraffic-user", "Digitraffic-User");
        safe.put("cache-control", "Cache-Control");
        safe.put("if-none-match", "If-None-Match");
        safe.put("if-modified-since", "If-Modified-Since");
        return Collections.unmodifiableMap(safe);
    }

    /**
     * Validates that {@code rawUrl} is an HTTPS URL targeting an exact allowlisted domain
     * (case-insensitive, default port or 443 only, and free of userinfo/SSRF tricks).
     */
    static boolean isAllowedProxyUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return false;
        for (int i = 0; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        int schemeSep = rawUrl.indexOf("://");
        if (schemeSep <= 0) return false;
        String scheme = rawUrl.substring(0, schemeSep);
        if (!"https".equalsIgnoreCase(scheme)) return false;

        int authStart = schemeSep + 3;
        int authEnd = rawUrl.length();
        for (int i = authStart; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                authEnd = i;
                break;
            }
            if (c == '@' || c == '\\' || c == '%' || c <= 0x20) {
                return false;
            }
        }
        String rawAuthority = rawUrl.substring(authStart, authEnd);
        if (rawAuthority.isEmpty()) return false;

        int colonIdx = rawAuthority.indexOf(':');
        String rawHost;
        if (colonIdx >= 0) {
            if (rawAuthority.indexOf(':', colonIdx + 1) >= 0) return false;
            rawHost = rawAuthority.substring(0, colonIdx);
            String rawPort = rawAuthority.substring(colonIdx + 1);
            if (!"443".equals(rawPort)) return false;
        } else {
            rawHost = rawAuthority;
        }
        if (rawHost.isEmpty()) return false;

        HttpUrl parsed = HttpUrl.parse(rawUrl);
        if (parsed == null || !parsed.isHttps()) return false;
        if (!parsed.encodedUsername().isEmpty() || !parsed.encodedPassword().isEmpty()) return false;
        if (parsed.port() != 443) return false;

        String host = parsed.host().toLowerCase(Locale.ROOT);
        if (!host.equalsIgnoreCase(rawHost)) return false;
        return ALLOWED_PROXY_HOSTS.contains(host);
    }

    /**
     * Strips hop-by-hop, credential, and unknown request headers, returning only sanitized
     * safe headers (e.g. {@code Accept}, {@code User-Agent}, {@code Accept-Language}).
     */
    static Map<String, String> sanitizeProxyHeaders(Map<String, String> rawHeaders) {
        Map<String, String> out = new LinkedHashMap<>();
        if (rawHeaders == null || rawHeaders.isEmpty()) return out;
        for (Map.Entry<String, String> entry : rawHeaders.entrySet()) {
            String rawKey = entry.getKey();
            String rawVal = entry.getValue();
            if (rawKey == null || rawVal == null) continue;
            String keyLower = rawKey.trim().toLowerCase(Locale.ROOT);
            if (keyLower.isEmpty() || keyLower.startsWith("proxy-")) continue;
            if ("host".equals(keyLower)
                    || "connection".equals(keyLower)
                    || "content-length".equals(keyLower)
                    || "transfer-encoding".equals(keyLower)
                    || "cookie".equals(keyLower)
                    || "authorization".equals(keyLower)) {
                continue;
            }
            String canonicalName = SAFE_PROXY_HEADERS.get(keyLower);
            if (canonicalName == null) continue;
            if (containsControlChars(rawVal)) continue;
            String cleanVal = rawVal.trim();
            if (!cleanVal.isEmpty()) {
                out.put(canonicalName, cleanVal);
            }
        }
        return out;
    }

    private static boolean containsControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    /**
     * Reads at most {@code maxBytes} from {@code in}; returns {@code null} if the stream exceeds
     * {@code maxBytes}.
     */
    static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null || maxBytes < 0) return null;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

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

    /** Thread-safe TTL cache for spatial proxy payloads. */
    static class TtlCache {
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

        TtlCache(long ttlMs, int maxEntries) {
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

    /** Thread-safe TTL cache for rounded 0.05-degree weather grid cells. */
    static final class WeatherCache extends TtlCache {
        WeatherCache(long ttlMs, int maxEntries) {
            super(ttlMs, maxEntries);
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
