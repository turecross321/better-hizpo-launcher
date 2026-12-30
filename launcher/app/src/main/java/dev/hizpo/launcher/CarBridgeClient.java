package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Off-main-thread client for the Car Bridge daemon (reached either via the Phone Companion App's
 * local HTTP proxy on the AA SoftAP at {@code http://<phoneIp>:8766}, or directly on home LAN).
 */
final class CarBridgeClient {
    private static final String TAG = "206CarBridge";
    private static final String PREFS = "car_bridge_hu";
    private static final int PHONE_PROXY_PORT = 8766;

    static final class ModelOption {
        final String label;
        final String provider;
        final String model;
        final boolean available;

        ModelOption(String label, String provider, String model, boolean available) {
            this.label = label;
            this.provider = provider;
            this.model = model;
            this.available = available;
        }
    }

    static final class PromptReply {
        final String threadId;
        final String mode; // ANSWER, PLAN, READY_TO_APPLY
        final String spoken;
        final String fullReply;
        final String buildId;
        final String targetsLabel;

        PromptReply(String threadId, String mode, String spoken, String fullReply, String buildId, String targetsLabel) {
            this.threadId = threadId;
            this.mode = mode;
            this.spoken = spoken;
            this.fullReply = fullReply;
            this.buildId = buildId;
            this.targetsLabel = targetsLabel;
        }
    }

    static final class CompanionTelemetry {
        final long epochMs;
        final String tzId;
        final int utcOffsetMs;
        final int batteryPct;
        final boolean charging;
        final String chargeType;
        final boolean hasInternet;
        final String networkType;
        final int signalLevel;
        final String phoneName;
        final Set<String> capabilities;

        CompanionTelemetry(long epochMs, String tzId, int utcOffsetMs, int batteryPct,
                boolean charging, String chargeType, boolean hasInternet, String networkType,
                int signalLevel, String phoneName, Set<String> capabilities) {
            this.epochMs = epochMs;
            this.tzId = tzId;
            this.utcOffsetMs = utcOffsetMs;
            this.batteryPct = batteryPct;
            this.charging = charging;
            this.chargeType = chargeType;
            this.hasInternet = hasInternet;
            this.networkType = networkType;
            this.signalLevel = signalLevel;
            this.phoneName = phoneName;
            this.capabilities = capabilities;
        }

        boolean supports(String cap) { return capabilities.contains(cap); }
    }

    static final class WeatherSnapshot {
        final double temperatureC, feelsLikeC, windKmh;
        final int humidityPct, weatherCode;
        final String condition;
        final boolean isDay, cached;

        WeatherSnapshot(double temperatureC, double feelsLikeC, double windKmh,
                int humidityPct, int weatherCode, String condition, boolean isDay, boolean cached) {
            this.temperatureC = temperatureC;
            this.feelsLikeC = feelsLikeC;
            this.windKmh = windKmh;
            this.humidityPct = humidityPct;
            this.weatherCode = weatherCode;
            this.condition = condition;
            this.isDay = isDay;
            this.cached = cached;
        }
    }

    static final class FuelPriceSnapshot {
        final double pricePerLiter;
        final String currency;
        final String countryCode;
        final String fuelType;
        final String source;
        final boolean cached;

        FuelPriceSnapshot(double pricePerLiter, String currency, String countryCode,
                String fuelType, String source, boolean cached) {
            this.pricePerLiter = pricePerLiter;
            this.currency = currency != null ? currency : "";
            this.countryCode = countryCode != null ? countryCode : "";
            this.fuelType = fuelType != null ? fuelType : "";
            this.source = source != null ? source : "";
            this.cached = cached;
        }
    }

    interface Callback<T> {
        void onSuccess(T result);
        void onError(String message);
    }

    private final SharedPreferences sp;
    private final Gson gson = new Gson();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "206CarBridgeIo");
        t.setDaemon(true);
        return t;
    });

    private volatile String activeBaseUrl;
    private volatile String activeHealthPath;
    private volatile String activeToken = "";
    private volatile String activeConnectionLabel;

    CarBridgeClient(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    String getSelectedProvider() { return sp.getString("provider", "antigravity"); }
    String getSelectedModel() { return sp.getString("model", "gemini-4-neon"); }
    String getWorkspaceMode() { return sp.getString("workspace_mode", "direct"); }
    String getLastEndpointLabel() { return activeBaseUrl != null ? activeBaseUrl : "Offline"; }
    String getConnectionLabel() { return activeConnectionLabel != null ? activeConnectionLabel : "Offline"; }
    /** Returns the verified Phone Companion proxy base URL when active, else {@code null}. */
    String activeCompanionBaseUrl() { return "/local/status".equals(activeHealthPath) ? activeBaseUrl : null; }
    boolean isTtsEnabled() { return sp.getBoolean("tts_enabled", true); }
    boolean isShowAiButton() { return sp.getBoolean("show_ai_btn", false); }
    String getDirectUrl() { return sp.getString("direct_url", ""); }
    String getDirectToken() { return sp.getString("direct_token", ""); }

    void setTtsEnabled(boolean on) { sp.edit().putBoolean("tts_enabled", on).apply(); }
    void setShowAiButton(boolean on) { sp.edit().putBoolean("show_ai_btn", on).apply(); }

    void setSelectedModel(String provider, String model) {
        sp.edit().putString("provider", provider).putString("model", model).apply();
    }

    void setWorkspaceMode(String mode) {
        sp.edit().putString("workspace_mode", mode).apply();
    }

    void setDirectOverride(String url, String token) {
        sp.edit()
                .putString("direct_url", url == null ? "" : url.trim().replaceAll("/+$", ""))
                .putString("direct_token", token == null ? "" : token.trim())
                .apply();
    }

    void queueOfflinePrompt(String text) {
        if (text == null || text.trim().isEmpty()) return;
        String prev = sp.getString("offline_queue", "");
        String next = prev.isEmpty() ? text.trim() : (prev + "\n" + text.trim());
        sp.edit().putString("offline_queue", next).apply();
    }

    String popQueuedPrompt() {
        String prev = sp.getString("offline_queue", "");
        if (prev == null || prev.trim().isEmpty()) return null;
        String[] lines = prev.split("\n", 2);
        sp.edit().putString("offline_queue", lines.length > 1 ? lines[1] : "").apply();
        return lines[0].trim();
    }

    boolean hasQueuedPrompts() {
        String prev = sp.getString("offline_queue", "");
        return prev != null && !prev.trim().isEmpty();
    }

    /** Optional hook: fetches live phone telemetry & time/TZ if Hizpo Bridge phone app is running. */
    void fetchPhoneTelemetry(Callback<CompanionTelemetry> cb) {
        io.execute(() -> {
            try {
                String base = ensureEndpoint();
                if (base == null || !"/local/status".equals(activeHealthPath)) {
                    postError(cb, "Hizpo Bridge companion unavailable");
                    return;
                }
                JsonObject j = httpJson("GET", base + "/local/telemetry", null, 2500);
                Set<String> caps = new LinkedHashSet<>();
                if (j.has("capabilities") && j.get("capabilities").isJsonArray()) {
                    for (JsonElement el : j.getAsJsonArray("capabilities")) {
                        caps.add(el.getAsString());
                    }
                }
                postOk(cb, new CompanionTelemetry(
                        j.get("epochMs").getAsLong(),
                        j.get("tzId").getAsString(),
                        j.get("utcOffsetMs").getAsInt(),
                        j.get("batteryPct").getAsInt(),
                        j.get("charging").getAsBoolean(),
                        j.get("chargeType").getAsString(),
                        j.get("hasInternet").getAsBoolean(),
                        j.get("networkType").getAsString(),
                        j.get("signalLevel").getAsInt(),
                        j.get("phoneName").getAsString(),
                        caps));
            } catch (Exception e) {
                postError(cb, e.getMessage());
            }
        });
    }

    /** Optional hook: fetches cached Open-Meteo weather via Hizpo Bridge over phone cellular. */
    void fetchWeather(double lat, double lon, Callback<WeatherSnapshot> cb) {
        io.execute(() -> {
            try {
                String base = ensureEndpoint();
                if (base == null || !"/local/status".equals(activeHealthPath)) {
                    postError(cb, "Hizpo Bridge companion unavailable");
                    return;
                }
                String url = String.format(java.util.Locale.US,
                        "%s/local/weather?lat=%.4f&lon=%.4f", base, lat, lon);
                JsonObject j = httpJson("GET", url, null, 8000);
                if (j == null || !j.has("weatherCode")) {
                    postError(cb, "Invalid weather payload");
                    return;
                }
                postOk(cb, new WeatherSnapshot(
                        j.has("temperatureC") && !j.get("temperatureC").isJsonNull() ? j.get("temperatureC").getAsDouble() : Double.NaN,
                        j.has("feelsLikeC") && !j.get("feelsLikeC").isJsonNull() ? j.get("feelsLikeC").getAsDouble() : Double.NaN,
                        j.has("windKmh") && !j.get("windKmh").isJsonNull() ? j.get("windKmh").getAsDouble() : 0.0,
                        j.has("humidityPct") && !j.get("humidityPct").isJsonNull() ? j.get("humidityPct").getAsInt() : 0,
                        j.get("weatherCode").getAsInt(),
                        j.has("condition") && !j.get("condition").isJsonNull() ? j.get("condition").getAsString() : "",
                        !j.has("isDay") || j.get("isDay").isJsonNull() || j.get("isDay").getAsBoolean(),
                        j.has("cached") && !j.get("cached").isJsonNull() && j.get("cached").getAsBoolean()));
            } catch (Exception e) {
                postError(cb, e.getMessage());
            }
        });
    }

    /** Optional hook: fetches regional live fuel price via Hizpo Bridge over phone cellular. */
    void fetchFuelPrice(double lat, double lon, String fuelType, Callback<FuelPriceSnapshot> cb) {
        io.execute(() -> {
            try {
                String base = ensureEndpoint();
                if (base == null || !"/local/status".equals(activeHealthPath)) {
                    postError(cb, "Hizpo Bridge companion unavailable");
                    return;
                }
                String cleanType = FuelPrefs.normalizeFuelType(fuelType);
                String encodedType = URLEncoder.encode(cleanType, "UTF-8");
                String url = String.format(java.util.Locale.US,
                        "%s/local/fuel?lat=%.4f&lon=%.4f&fuelType=%s", base, lat, lon, encodedType);
                JsonObject j = httpJson("GET", url, null, 8000);
                if (j == null || !j.has("pricePerLiter") || j.get("pricePerLiter").isJsonNull()) {
                    postError(cb, "No fuel price available");
                    return;
                }
                double price = j.get("pricePerLiter").getAsDouble();
                if (Double.isNaN(price) || Double.isInfinite(price) || price <= 0.0) {
                    postError(cb, "Invalid fuel price");
                    return;
                }
                String currency = j.has("currency") && !j.get("currency").isJsonNull()
                        ? j.get("currency").getAsString() : "";
                String countryCode = j.has("countryCode") && !j.get("countryCode").isJsonNull()
                        ? j.get("countryCode").getAsString() : "";
                String respFuelType = j.has("fuelType") && !j.get("fuelType").isJsonNull()
                        ? j.get("fuelType").getAsString() : cleanType;
                String source = j.has("source") && !j.get("source").isJsonNull()
                        ? j.get("source").getAsString() : "";
                boolean cached = j.has("cached") && !j.get("cached").isJsonNull()
                        && j.get("cached").getAsBoolean();
                postOk(cb, new FuelPriceSnapshot(price, currency, countryCode, respFuelType, source, cached));
            } catch (Exception e) {
                postError(cb, e.getMessage());
            }
        });
    }

    void discoverAndFetchModels(Callback<List<ModelOption>> cb) {
        io.execute(() -> {
            try {
                String base = ensureEndpoint();
                if (base == null) {
                    postError(cb, "Phone companion not reachable on SoftAP");
                    return;
                }
                JsonObject res = httpJson("GET", base + "/api/models", null, 8000);
                List<ModelOption> list = new ArrayList<>();
                JsonArray arr = res.getAsJsonArray("models");
                if (arr != null) {
                    for (JsonElement el : arr) {
                        JsonObject m = el.getAsJsonObject();
                        list.add(new ModelOption(
                                m.get("label").getAsString(),
                                m.get("provider").getAsString(),
                                m.get("model").getAsString(),
                                m.has("available") && m.get("available").getAsBoolean()));
                    }
                }
                postOk(cb, list);
            } catch (Exception e) {
                postError(cb, e.getMessage());
            }
        });
    }

    void sendPrompt(String text, String audioBase64, String threadId, Callback<PromptReply> cb) {
        io.execute(() -> {
            try {
                String base = ensureEndpoint();
                if (base == null) {
                    if (text != null && !text.trim().isEmpty()) queueOfflinePrompt(text);
                    postError(cb, "Offline — queued for when phone connects");
                    return;
                }
                JsonObject body = new JsonObject();
                if (text != null && !text.isEmpty()) body.addProperty("text", text);
                if (audioBase64 != null && !audioBase64.isEmpty()) {
                    body.addProperty("audioBase64", audioBase64);
                    body.addProperty("mimeType", "audio/mp4");
                }
                if (threadId != null) body.addProperty("threadId", threadId);
                body.addProperty("provider", getSelectedProvider());
                body.addProperty("model", getSelectedModel());
                body.addProperty("workspaceMode", getWorkspaceMode());

                JsonObject resp = httpJson("POST", base + "/api/prompt", body, 15 * 60 * 1000);
                postOk(cb, parseReply(resp));
            } catch (Exception e) {
                postError(cb, e.getMessage());
            }
        });
    }

    void approvePlan(String threadId, String workspaceMode, Callback<PromptReply> cb) {
        io.execute(() -> {
            try {
                String base = ensureEndpoint();
                if (base == null) {
                    postError(cb, "Phone companion not reachable");
                    return;
                }
                JsonObject body = new JsonObject();
                body.addProperty("workspaceMode", workspaceMode);
                body.addProperty("provider", getSelectedProvider());
                body.addProperty("model", getSelectedModel());

                JsonObject resp = httpJson("POST", base + "/api/threads/" + threadId + "/approve", body, 20 * 60 * 1000);
                postOk(cb, parseReply(resp));
            } catch (Exception e) {
                postError(cb, e.getMessage());
            }
        });
    }

    void applyBuild(String buildId, Callback<String> cb) {
        io.execute(() -> {
            try {
                String base = ensureEndpoint();
                if (base == null) {
                    postError(cb, "Phone companion not reachable");
                    return;
                }
                httpJson("POST", base + "/api/builds/" + buildId + "/apply", new JsonObject(), 180000);
                postOk(cb, "Applied " + buildId);
            } catch (Exception e) {
                postError(cb, e.getMessage());
            }
        });
    }

    private PromptReply parseReply(JsonObject resp) {
        String tid = resp.has("threadId") && !resp.get("threadId").isJsonNull()
                ? resp.get("threadId").getAsString() : null;
        String mode = resp.has("mode") ? resp.get("mode").getAsString() : "ANSWER";
        String spoken = resp.has("spoken") ? resp.get("spoken").getAsString() : "";
        String full = resp.has("fullReply") ? resp.get("fullReply").getAsString() : spoken;
        String buildId = null;
        StringBuilder targets = new StringBuilder();
        if (resp.has("build") && resp.get("build").isJsonObject()) {
            JsonObject b = resp.getAsJsonObject("build");
            if (b.has("buildId")) buildId = b.get("buildId").getAsString();
            if (b.has("artifacts") && b.get("artifacts").isJsonArray()) {
                for (JsonElement el : b.getAsJsonArray("artifacts")) {
                    if (targets.length() > 0) targets.append(" + ");
                    targets.append(el.getAsJsonObject().get("target").getAsString());
                }
            }
        }
        return new PromptReply(tid, mode, spoken, full, buildId, targets.toString());
    }

    private String ensureEndpoint() {
        // 1. Try cached endpoint first (with its matching health path + auth token)
        if (activeBaseUrl != null && activeHealthPath != null
                && ping(activeBaseUrl + activeHealthPath, activeToken)) {
            return activeBaseUrl;
        }

        // 2. Scan ARP table peers on SoftAP or LAN (phone companion proxy on :8766)
        Set<String> peers = readArpPeers();
        for (String ip : peers) {
            String candidate = "http://" + ip + ":" + PHONE_PROXY_PORT;
            if (ping(candidate + "/local/status", null)) {
                activeBaseUrl = candidate;
                activeHealthPath = "/local/status";
                activeToken = "";
                activeConnectionLabel = "Phone Proxy";
                Log.i(TAG, "Discovered phone proxy at " + candidate);
                return activeBaseUrl;
            }
        }

        // 3. Fallback to configured direct LAN bridge (e.g. Pi 5 on home Wi-Fi)
        String directUrl = sp.getString("direct_url", "");
        String directToken = sp.getString("direct_token", "");
        if (directUrl != null && !directUrl.isEmpty()
                && ping(directUrl + "/api/health", directToken)) {
            activeBaseUrl = directUrl;
            activeHealthPath = "/api/health";
            activeToken = directToken != null ? directToken : "";
            activeConnectionLabel = "Pi 5 Direct";
            Log.i(TAG, "Connected to direct LAN bridge at " + directUrl);
            return activeBaseUrl;
        }

        Log.w(TAG, "No bridge reachable (arpPeers=" + peers + ", directConfigured=" + (!directUrl.isEmpty()) + ")");
        activeBaseUrl = null;
        activeHealthPath = null;
        activeToken = "";
        activeConnectionLabel = null;
        return null;
    }

    private boolean ping(String urlStr, String bearerToken) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(800);
            conn.setReadTimeout(1200);
            conn.setRequestMethod("GET");
            if (bearerToken != null && !bearerToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }
            int code = conn.getResponseCode();
            return code >= 200 && code < 400;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Set<String> readArpPeers() {
        Set<String> ips = new LinkedHashSet<>();
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/net/arp"))) {
            String line = br.readLine(); // header
            while ((line = br.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 6) {
                    String ip = parts[0];
                    String flags = parts[2];
                    if (!"0x0".equals(flags) && !ip.startsWith("127.")) {
                        ips.add(ip);
                    }
                }
            }
        } catch (Exception ignored) {}
        return ips;
    }

    private JsonObject httpJson(String method, String urlStr, JsonObject body, int readTimeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(readTimeoutMs);
            if (activeToken != null && !activeToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + activeToken);
            }
            if (body != null) {
                byte[] bytes = gson.toJson(body).getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String respText = readAll(is);
            if (code >= 400) {
                throw new IOException("HTTP " + code + ": " + respText);
            }
            return gson.fromJson(respText, JsonObject.class);
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "{}";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    private <T> void postOk(Callback<T> cb, T val) {
        if (cb != null) main.post(() -> cb.onSuccess(val));
    }

    private void postError(Callback<?> cb, String msg) {
        if (cb != null) main.post(() -> cb.onError(msg != null ? msg : "Unknown error"));
    }

    void shutdown() {
        io.shutdownNow();
    }
}
