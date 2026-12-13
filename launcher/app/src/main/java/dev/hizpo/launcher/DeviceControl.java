package dev.hizpo.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Wi-Fi recovery and restart for the head unit. The unit regularly gets stuck in a Wi-Fi retry loop after the
 * AA hotspot or a wake from sleep; toggling Wi-Fi clears wpa_supplicant's state. Everything that blocks
 * runs off the main thread, and every callback is posted back to it.
 */
final class DeviceControl {
    private static final String TAG = "206Home";
    private static final String PREFS = "home";
    private static final String PREF_LAST_WIFI_SSID = "lastWifiSsid";
    private static final String PREF_LAST_WIFI_NET_ID = "lastWifiNetId";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean resetting;
    private static final AtomicBoolean reconnecting = new AtomicBoolean(false);

    private DeviceControl() {}

    /** True while resetWifi is running, so the UI can ignore a second tap. */
    static boolean isResetting() {
        return resetting;
    }

    /** True while reconnectLastWifi is running, so the UI can ignore concurrent taps. */
    static boolean isReconnecting() {
        return reconnecting.get();
    }

    /** Returns the last connected Wi-Fi SSID remembered in prefs, or "" if none. */
    static String lastWifiSsid(Context c) {
        if (c == null) return "";
        return c.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PREF_LAST_WIFI_SSID, "");
    }

    /** A short line for the Settings card: "Connected · MyHotspot", "Connecting…", "Wi-Fi off" or "Not connected". */
    static String wifiStatus(Context c) {
        if (c == null) return "Not connected";
        try {
            Context app = c.getApplicationContext();
            WifiManager wifi = app.getSystemService(WifiManager.class);
            if (wifi == null) return "Not connected";
            int wifiState = wifi.getWifiState();
            if (wifiState == WifiManager.WIFI_STATE_DISABLING) return "Turning off…";
            if (wifiState == WifiManager.WIFI_STATE_DISABLED) return "Wi-Fi off";
            if (wifiState == WifiManager.WIFI_STATE_ENABLING) return "Turning on…";
            if (wifiState != WifiManager.WIFI_STATE_ENABLED && !wifi.isWifiEnabled()) return "Wi-Fi off";

            boolean connected = false;
            NetworkInfo.DetailedState netDetailed = null;
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        connected = true;
                    }
                }
                @SuppressWarnings("deprecation")
                NetworkInfo wifiNet = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
                if (wifiNet != null) {
                    if (wifiNet.isConnected()) connected = true;
                    netDetailed = wifiNet.getDetailedState();
                }
            }

            WifiInfo info = wifi.getConnectionInfo();
            SupplicantState st = info == null ? null : info.getSupplicantState();
            if (!connected && netDetailed == NetworkInfo.DetailedState.OBTAINING_IPADDR) {
                return "Getting IP…";
            }
            if (connected || (st == SupplicantState.COMPLETED
                    && netDetailed != NetworkInfo.DetailedState.CONNECTING
                    && netDetailed != NetworkInfo.DetailedState.AUTHENTICATING
                    && netDetailed != NetworkInfo.DetailedState.SCANNING
                    && netDetailed != NetworkInfo.DetailedState.DISCONNECTED
                    && netDetailed != NetworkInfo.DetailedState.DISCONNECTING)) {
                String ssid = cleanSsid(info == null ? null : info.getSSID());
                if (!ssid.isEmpty() && info != null && info.getNetworkId() >= 0) {
                    saveLastWifi(app, ssid, info.getNetworkId());
                }
                return ssid.isEmpty() ? "Connected" : "Connected · " + ssid;
            }
            if (st == SupplicantState.AUTHENTICATING || st == SupplicantState.ASSOCIATING
                    || st == SupplicantState.ASSOCIATED || st == SupplicantState.FOUR_WAY_HANDSHAKE
                    || st == SupplicantState.GROUP_HANDSHAKE
                    || netDetailed == NetworkInfo.DetailedState.CONNECTING
                    || netDetailed == NetworkInfo.DetailedState.AUTHENTICATING) {
                return "Connecting…";
            }
            if (st == SupplicantState.SCANNING || netDetailed == NetworkInfo.DetailedState.SCANNING) {
                return "Scanning…";
            }
            return "Not connected";
        } catch (RuntimeException e) {
            Log.w(TAG, "wifiStatus failed: " + e);
            return "Not connected";
        }
    }

    private static void saveLastWifi(Context app, String ssid, int netId) {
        SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String prevSsid = prefs.getString(PREF_LAST_WIFI_SSID, "");
        int prevNetId = prefs.getInt(PREF_LAST_WIFI_NET_ID, -1);
        if (ssid.equals(prevSsid) && netId == prevNetId) return;
        prefs.edit()
                .putString(PREF_LAST_WIFI_SSID, ssid)
                .putInt(PREF_LAST_WIFI_NET_ID, netId)
                .apply();
    }

    /** Strips the quotes and the "<unknown ssid>" placeholder Android returns without location access. */
    private static String cleanSsid(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1);
        if (s.isEmpty() || s.equals("<unknown ssid>") || s.equals("0x")) return "";
        return s;
    }

    /**
     * Reconnects to the last remembered Wi-Fi network (or the first configured network if none matches).
     * Enables Wi-Fi first if it is off, runs off the main thread, and posts a short status message to onResult.
     */
    static void reconnectLastWifi(Context c, Consumer<String> onResult) {
        if (c == null) {
            postResult(onResult, "Wi-Fi unavailable");
            return;
        }
        if (resetting || !reconnecting.compareAndSet(false, true)) return;
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            String result = "Reconnecting Wi-Fi…";
            try {
                WifiManager wifi = app.getSystemService(WifiManager.class);
                if (wifi == null) {
                    result = "Wi-Fi unavailable";
                    return;
                }
                boolean enabled = false;
                try {
                    enabled = wifi.isWifiEnabled();
                    if (!enabled) {
                        wifi.setWifiEnabled(true);
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "wifi enable failed: " + e);
                }
                if (!enabled) {
                    long deadline = SystemClock.uptimeMillis() + 1500L;
                    while (SystemClock.uptimeMillis() < deadline) {
                        try {
                            if (wifi.isWifiEnabled()) break;
                        } catch (RuntimeException ignored) {}
                        sleep(150);
                    }
                }

                SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String savedSsid = prefs.getString(PREF_LAST_WIFI_SSID, "");
                int savedNetId = prefs.getInt(PREF_LAST_WIFI_NET_ID, -1);

                List<WifiConfiguration> configured = null;
                try {
                    @SuppressWarnings("deprecation")
                    List<WifiConfiguration> list = wifi.getConfiguredNetworks();
                    configured = list;
                } catch (RuntimeException e) {
                    Log.w(TAG, "getConfiguredNetworks failed: " + e);
                }

                List<android.net.wifi.ScanResult> scans = null;
                try {
                    @SuppressWarnings("deprecation")
                    boolean started = wifi.startScan();
                    scans = wifi.getScanResults();
                } catch (RuntimeException e) {
                    Log.w(TAG, "getScanResults failed: " + e);
                }

                WifiConfiguration target = findBestAvailableNetwork(configured, scans);
                if (target == null) target = findTargetNetwork(configured, savedSsid, savedNetId);
                if (target != null) {
                    String ssid = cleanSsid(target.SSID);
                    if (ssid.isEmpty()) ssid = savedSsid;
                    try {
                        wifi.disconnect();
                        wifi.enableNetwork(target.networkId, true);
                        wifi.reconnect();
                    } catch (RuntimeException e) {
                        Log.w(TAG, "reconnectBestWifi failed: " + e);
                    }
                    result = ssid.isEmpty() ? "Connecting to best Wi-Fi\u2026" : "Connecting to " + ssid + "\u2026";
                } else {
                    try {
                        wifi.reconnect();
                    } catch (RuntimeException e) {
                        Log.w(TAG, "wifi.reconnect failed: " + e);
                    }
                    result = (configured != null && configured.isEmpty())
                            ? "No saved Wi-Fi networks"
                            : "Reconnecting Wi-Fi…";
                }
            } finally {
                reconnecting.set(false);
                postResult(onResult, result);
            }
        }, "wifi-reconnect");
        t.setDaemon(true);
        t.start();
    }

    private static WifiConfiguration findBestAvailableNetwork(
            List<WifiConfiguration> configured, List<android.net.wifi.ScanResult> scans) {
        if (configured == null || configured.isEmpty() || scans == null || scans.isEmpty()) return null;
        WifiConfiguration best = null;
        int bestRssi = Integer.MIN_VALUE;
        for (WifiConfiguration cfg : configured) {
            if (cfg == null || cfg.networkId < 0) continue;
            String ssid = cleanSsid(cfg.SSID);
            if (ssid.isEmpty()) continue;
            for (android.net.wifi.ScanResult sr : scans) {
                if (sr == null || sr.SSID == null) continue;
                if (ssid.equals(cleanSsid(sr.SSID)) && sr.level > bestRssi) {
                    bestRssi = sr.level;
                    best = cfg;
                }
            }
        }
        return best;
    }

    private static WifiConfiguration findTargetNetwork(
            List<WifiConfiguration> configured, String savedSsid, int savedNetId) {
        if (configured == null || configured.isEmpty()) return null;
        WifiConfiguration ssidMatch = null;
        WifiConfiguration idMatch = null;
        WifiConfiguration firstValid = null;
        for (WifiConfiguration cfg : configured) {
            if (cfg == null || cfg.networkId < 0) continue;
            if (firstValid == null) firstValid = cfg;
            String ssid = cleanSsid(cfg.SSID);
            boolean matchesSsid = !savedSsid.isEmpty() && savedSsid.equals(ssid);
            boolean matchesId = savedNetId >= 0 && cfg.networkId == savedNetId;
            if (matchesSsid && matchesId) return cfg;
            if (matchesSsid && ssidMatch == null) ssidMatch = cfg;
            if (matchesId && idMatch == null) idMatch = cfg;
        }
        if (ssidMatch != null) return ssidMatch;
        if (idMatch != null) return idMatch;
        return firstValid;
    }

    private static void postResult(Consumer<String> onResult, String message) {
        if (onResult != null) MAIN.post(() -> onResult.accept(message));
    }

    /**
     * Registers a live BroadcastReceiver for Wi-Fi and connectivity state changes and posts onChange
     * to the main thread. Caller is responsible for unregistering the returned receiver on detach.
     */
    static BroadcastReceiver registerWifiListener(Context c, Runnable onChange) {
        if (c == null || onChange == null) return null;
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION);
        filter.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                MAIN.removeCallbacks(onChange);
                MAIN.post(onChange);
            }
        };
        try {
            c.getApplicationContext().registerReceiver(receiver, filter);
            return receiver;
        } catch (RuntimeException e) {
            Log.w(TAG, "registerWifiListener failed: " + e);
            return null;
        }
    }

    /**
     * Switches Wi-Fi off and on again to unstick it. onProgress runs on the main thread when it starts, onDone on
     * the main thread when it has finished (whether or not it worked: the status line says what happened).
     */
    static void resetWifi(Context c, Runnable onProgress, Runnable onDone) {
        if (resetting) return;
        resetting = true;
        Context app = c.getApplicationContext();
        if (onProgress != null) MAIN.post(onProgress);
        Thread t = new Thread(() -> {
            try {
                WifiManager wifi = app.getSystemService(WifiManager.class);
                if (wifi != null) {
                    try {
                        wifi.disconnect();
                        wifi.setWifiEnabled(false);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "wifi off failed: " + e);
                    }
                    sleep(1500);
                    try {
                        wifi.setWifiEnabled(true);
                        wifi.reconnect();
                    } catch (RuntimeException e) {
                        Log.w(TAG, "wifi on failed: " + e);
                    }
                    sleep(1200);
                    boolean on = false;
                    try {
                        on = wifi.isWifiEnabled();
                    } catch (RuntimeException ignored) {}
                    if (!on) {
                        root("svc wifi disable; sleep 1; svc wifi enable", 8);
                        sleep(1000);
                    }
                } else {
                    root("svc wifi disable; sleep 1; svc wifi enable", 8);
                }
            } finally {
                resetting = false;
                if (onDone != null) MAIN.post(onDone);
            }
        }, "wifi-reset");
        t.setDaemon(true);
        t.start();
    }

    /** The system Wi-Fi list, in its own task. */
    static void openWifiSettings(Context c) {
        try {
            c.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w(TAG, "wifi settings failed: " + e);
        }
    }

    /** Short ADB status for Settings: "On · :5555", "On (USB)" or "Off". */
    static String adbStatus(Context c) {
        try {
            boolean usb = Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
            String port = AndroidAuto.property("service.adb.tcp.port");
            boolean tcp = port != null && !port.isEmpty() && !"-1".equals(port) && !"0".equals(port);
            if (tcp && usb) return "On \u00b7 :" + port;
            if (tcp) return "TCP :" + port;
            return usb ? "On (USB)" : "Off";
        } catch (RuntimeException e) {
            return "Unknown";
        }
    }

    /**
     * Enables USB debugging and wireless ADB on TCP port 5555 via root (restarting adbd so `adb connect` works
     * immediately). Calls onDone(success) on the main thread.
     */
    static void enableAdb(Context c, java.util.function.Consumer<Boolean> onDone) {
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            boolean ok = root("settings put global adb_enabled 1; setprop service.adb.tcp.port 5555; stop adbd; start adbd", 8);
            if (!ok) {
                try {
                    ok = Settings.Global.putInt(app.getContentResolver(), Settings.Global.ADB_ENABLED, 1);
                } catch (RuntimeException e) {
                    Log.w(TAG, "enableAdb fallback failed: " + e);
                }
            }
            final boolean result = ok;
            if (onDone != null) MAIN.post(() -> onDone.accept(result));
        }, "enable-adb");
        t.setDaemon(true);
        t.start();
    }

    /** Opens Android Developer Options as a manual fallback if root is unavailable. */
    static void openDeveloperOptions(Context c) {
        try {
            c.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            try {
                c.startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException ignored) {}
        }
    }

    /**
     * Restarts the unit: root `svc power reboot`, then root `reboot`, then PowerManager.reboot. If the unit is
     * still running after all three, onFailed runs on the main thread.
     */
    static void rebootHeadUnit(Context c, Runnable onFailed) {
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            if (root("svc power reboot", 6)) sleep(4000);
            if (root("reboot", 6)) sleep(4000);
            try {
                PowerManager pm = app.getSystemService(PowerManager.class);
                if (pm != null) pm.reboot(null);
                sleep(4000);
            } catch (RuntimeException e) {
                Log.w(TAG, "PowerManager.reboot failed: " + e);
            }
            // Still here: nothing worked.
            if (onFailed != null) MAIN.post(onFailed);
        }, "reboot-unit");
        t.setDaemon(true);
        t.start();
    }

    /** Runs one command as root; true if su started and exited 0 inside the timeout. Never throws. */
    private static boolean root(String command, int timeoutSeconds) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", command});
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) return true; // still running: a reboot kills us, a stuck su is not worth waiting for
            return p.exitValue() == 0;
        } catch (java.io.IOException | RuntimeException e) {
            Log.w(TAG, "su '" + command + "' failed: " + e);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
