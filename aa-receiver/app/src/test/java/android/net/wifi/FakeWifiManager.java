package android.net.wifi;

import android.os.Handler;

import java.util.BitSet;
import java.util.function.Consumer;

public class FakeWifiManager extends WifiManager {
    public static class FakeReservation extends WifiManager.LocalOnlyHotspotReservation {
        private final WifiConfiguration cfg;
        public int closeCount;

        public FakeReservation(WifiManager wifiManager, String ssid, String password) {
            wifiManager.super();
            WifiConfiguration c = new WifiConfiguration();
            c.SSID = "\"" + ssid + "\"";
            c.preSharedKey = password;
            c.allowedKeyManagement = new BitSet();
            this.cfg = c;
        }

        @Override
        public WifiConfiguration getWifiConfiguration() {
            return cfg;
        }

        @Override
        public void close() {
            closeCount++;
        }
    }

    public boolean wifiEnabled;
    public boolean wifiApEnabled;
    public boolean throwSecurityOnSetApConfig;
    public boolean throwSecurityOnGetApConfig;
    public WifiConfiguration fallbackApConfig;
    public int setApConfigCalls;
    public int getApConfigCalls;
    public int startLocalOnlyCalls;
    public Consumer<LocalOnlyHotspotCallback> localOnlyHandler;

    @Override
    public boolean isWifiEnabled() {
        return wifiEnabled;
    }

    @Override
    public boolean setWifiEnabled(boolean enabled) {
        this.wifiEnabled = enabled;
        return true;
    }

    public boolean isWifiApEnabled() {
        return wifiApEnabled;
    }

    public boolean setWifiApConfiguration(WifiConfiguration config) {
        setApConfigCalls++;
        if (throwSecurityOnSetApConfig) {
            throw new SecurityException("uid not allowed to configure SoftAP");
        }
        return false;
    }

    public WifiConfiguration getWifiApConfiguration() {
        getApConfigCalls++;
        if (throwSecurityOnGetApConfig) {
            throw new SecurityException("uid not allowed to read SoftAP config");
        }
        return fallbackApConfig;
    }

    @Override
    public void startLocalOnlyHotspot(LocalOnlyHotspotCallback callback, Handler handler) {
        startLocalOnlyCalls++;
        if (localOnlyHandler != null) {
            localOnlyHandler.accept(callback);
        }
    }
}
