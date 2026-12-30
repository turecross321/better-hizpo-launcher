package dev.hizpo.launcher;

import android.content.Context;
import android.util.Log;

/**
 * Open-core Service Provider Interface (SPI) for optional regional road-risk engines.
 * Standalone public builds operate cleanly with {@link #NO_OP} (zero UI clutter, zero errors).
 */
interface RoadRiskProvider {
    String PLUGIN_CLASS = "dev.hizpo.launcher.VagvaktRiskBridge";

    interface Listener {
        void onRiskState(RoadRiskState state);
    }

    void start(Context context, Listener listener);

    void onGpsFix(double lat, double lon, float speedMps, float bearingDeg, float accuracyM, long epochMs);

    void setProxyBaseUrl(String baseUrl);

    void stop();

    String engineName();

    boolean isAvailable();

    RoadRiskProvider NO_OP = new RoadRiskProvider() {
        @Override public void start(Context context, Listener listener) { }
        @Override public void onGpsFix(double lat, double lon, float speedMps, float bearingDeg, float accuracyM, long epochMs) { }
        @Override public void setProxyBaseUrl(String baseUrl) { }
        @Override public void stop() { }
        @Override public String engineName() { return ""; }
        @Override public boolean isAvailable() { return false; }
    };

    /** Discovers an optional compiled-in road-risk plugin via reflection, falling back silently to {@link #NO_OP}. */
    static RoadRiskProvider discover() {
        try {
            Class<?> cls = Class.forName(PLUGIN_CLASS);
            Object instance = cls.getDeclaredConstructor().newInstance();
            if (instance instanceof RoadRiskProvider) {
                RoadRiskProvider provider = (RoadRiskProvider) instance;
                if (provider.isAvailable()) {
                    return provider;
                }
            }
        } catch (ClassNotFoundException | LinkageError ignored) {
            Log.d("RoadRiskProvider", "No optional road-risk plugin installed");
        } catch (Throwable t) {
            Log.d("RoadRiskProvider", "Road-risk plugin unavailable: " + t.getClass().getSimpleName());
        }
        return NO_OP;
    }

    /** True only when an optional road-risk engine plugin is compiled in and available. */
    static boolean hasEngine() {
        return discover().isAvailable();
    }
}
