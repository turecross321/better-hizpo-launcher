package dev.hizpo.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
    private static final long CONNECTING_GRACE_MS = 4500L;
    private static volatile boolean resetting;
    private static volatile long connectingGraceUntilMs;
    private static final AtomicBoolean reconnecting = new AtomicBoolean(false);
    private static final AtomicBoolean REBOOT_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicInteger snapshotGen = new AtomicInteger(0);

    static final String VENDOR_SETTING_PACKAGE = "com.nwd.setting.service";
    static final String ACTION_REQUEST_MCU_REBOOT = "com.nwd.action.ACTION_REQUEST_MCU_REBOOT";
    // Intentional upstream spelling in NWD MemorySettingService ("extra_aciton_type").
    static final String EXTRA_MCU_REBOOT_TYPE = "extra_aciton_type";
    // Type 1 triggers a factory reset in MemorySettingService and must NEVER be sent.
    static final int MCU_REBOOT_TYPE_NORMAL = 2;
    private static final ExecutorService STATUS_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "device-status");
        t.setDaemon(true);
        return t;
    });

    static final class Snapshot {
        final String wifiStatus;
        final boolean adbEnabled;
        final String adbStatus;

        Snapshot(String wifiStatus, boolean adbEnabled, String adbStatus) {
            this.wifiStatus = wifiStatus;
            this.adbEnabled = adbEnabled;
            this.adbStatus = adbStatus;
        }
    }

    /** Reads live Wi-Fi and ADB status off the main thread, coalescing rapid bursts, and posts back to UI. */
    static void readSnapshotAsync(Context c, Consumer<Snapshot> onResult) {
        if (onResult == null) return;
        if (c == null) {
            MAIN.post(() -> onResult.accept(new Snapshot("Not connected", false, "Off")));
            return;
        }
        final Context app = c.getApplicationContext();
        final int gen = snapshotGen.incrementAndGet();
        STATUS_IO.execute(() -> {
            if (gen != snapshotGen.get()) return;
            String wifi = wifiStatus(app);
            boolean adbOn = isAdbEnabled(app);
            String adbText = resolveAdbStatus(adbOn, adbOn ? AndroidAuto.property("service.adb.tcp.port") : "");
            if (gen != snapshotGen.get()) return;
            Snapshot snap = new Snapshot(wifi, adbOn, adbText);
            MAIN.post(() -> {
                if (gen == snapshotGen.get()) onResult.accept(snap);
            });
        });
    }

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

    private static final class WifiReading {
        static final WifiReading OFFLINE = new WifiReading("Not connected", 0);
        final String status;
        final int strength;

        WifiReading(String status, int strength) {
            this.status = status;
            this.strength = strength;
        }
    }

    static int wifiStrength(Context c) {
        return readWifi(c).strength;
    }

    // Independent of the settings card's snapshot generation. Polling the offline
    // map must not cancel an in-flight settings refresh.
    static void readWifiStatusAsync(Context c, Consumer<String> result) {
        Context app = c.getApplicationContext();
        STATUS_IO.execute(() -> {
            String status = wifiStatus(app);
            MAIN.post(() -> result.accept(status));
        });
    }

    static String wifiStatus(Context c) {
        return readWifi(c).status;
    }

    private static WifiReading readWifi(Context c) {
        if (c == null) return WifiReading.OFFLINE;
        try {
            Context app = c.getApplicationContext();
            WifiManager wifi = app.getSystemService(WifiManager.class);
            if (wifi == null) return WifiReading.OFFLINE;
            int wifiState = wifi.getWifiState();
            boolean wifiEnabled = false;
            try {
                wifiEnabled = wifi.isWifiEnabled();
            } catch (RuntimeException ignored) {}

            boolean cmConnected = false;
            NetworkInfo.DetailedState netDetailed = null;
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            if (cm != null) {
                @SuppressWarnings("deprecation")
                NetworkInfo wifiNet = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
                if (wifiNet != null) {
                    netDetailed = wifiNet.getDetailedState();
                    if (wifiNet.isConnected()) cmConnected = true;
                }
                for (Network net : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        @SuppressWarnings("deprecation")
                        NetworkInfo ni = cm.getNetworkInfo(net);
                        if (ni != null) {
                            if (ni.isConnected()) {
                                cmConnected = true;
                                netDetailed = ni.getDetailedState();
                            } else if (netDetailed == null
                                    || netDetailed == NetworkInfo.DetailedState.IDLE
                                    || netDetailed == NetworkInfo.DetailedState.DISCONNECTED) {
                                netDetailed = ni.getDetailedState();
                            }
                        } else if (net.equals(cm.getActiveNetwork())) {
                            cmConnected = true;
                        }
                    }
                }
            }

            WifiInfo info = wifi.getConnectionInfo();
            SupplicantState st = info == null ? null : info.getSupplicantState();
            String ssid = cleanSsid(info == null ? null : info.getSSID());
            int netId = info == null ? -1 : info.getNetworkId();
            @SuppressWarnings("deprecation")
            int ipAddress = info == null ? 0 : info.getIpAddress();
            boolean connectingAttempt = reconnecting.get() || SystemClock.uptimeMillis() < connectingGraceUntilMs;

            String status = resolveWifiStatus(wifiState, wifiEnabled, cmConnected, netDetailed,
                    st, ssid, netId, ipAddress, connectingAttempt);
            if (status.startsWith("Connected")) {
                connectingGraceUntilMs = 0L;
                if (!ssid.isEmpty() && netId >= 0) {
                    saveLastWifi(app, ssid, netId);
                }
            } else if ("Wi-Fi off".equals(status) || "Turning off…".equals(status)) {
                connectingGraceUntilMs = 0L;
            }
            int strength = status.startsWith("Connected") && info != null
                    ? 1 + WifiManager.calculateSignalLevel(info.getRssi(), 4) : 0;
            return new WifiReading(status, strength);
        } catch (RuntimeException e) {
            Log.w(TAG, "wifiStatus failed: " + e);
            return WifiReading.OFFLINE;
        }
    }

    /** Pure Wi-Fi state resolver used by {@link #wifiStatus(Context)} and unit tests. */
    static String resolveWifiStatus(int wifiState, boolean wifiEnabled, boolean cmConnected,
                                    NetworkInfo.DetailedState netDetailed, SupplicantState supplicantState,
                                    String ssid, int networkId, int ipAddress, boolean connectingAttempt) {
        if (wifiState == WifiManager.WIFI_STATE_DISABLING) return "Turning off\u2026";
        if (wifiState == WifiManager.WIFI_STATE_DISABLED) return "Wi-Fi off";
        if (wifiState == WifiManager.WIFI_STATE_ENABLING) return "Turning on\u2026";
        if (wifiState != WifiManager.WIFI_STATE_ENABLED && !wifiEnabled) return "Wi-Fi off";

        boolean supplicantConnecting = supplicantState == SupplicantState.AUTHENTICATING
                || supplicantState == SupplicantState.ASSOCIATING
                || supplicantState == SupplicantState.ASSOCIATED
                || supplicantState == SupplicantState.FOUR_WAY_HANDSHAKE
                || supplicantState == SupplicantState.GROUP_HANDSHAKE;
        boolean supplicantDisconnected = supplicantState == SupplicantState.DISCONNECTED
                || supplicantState == SupplicantState.INACTIVE
                || supplicantState == SupplicantState.INTERFACE_DISABLED;
        boolean obtainingIp = netDetailed == NetworkInfo.DetailedState.OBTAINING_IPADDR;
        boolean netConnecting = netDetailed == NetworkInfo.DetailedState.CONNECTING
                || netDetailed == NetworkInfo.DetailedState.AUTHENTICATING
                || netDetailed == NetworkInfo.DetailedState.VERIFYING_POOR_LINK
                || netDetailed == NetworkInfo.DetailedState.CAPTIVE_PORTAL_CHECK;
        boolean netDisconnected = netDetailed == NetworkInfo.DetailedState.DISCONNECTED
                || netDetailed == NetworkInfo.DetailedState.DISCONNECTING
                || netDetailed == NetworkInfo.DetailedState.FAILED;

        boolean connected = cmConnected
                && !obtainingIp
                && !netConnecting
                && !netDisconnected
                && !supplicantConnecting
                && !supplicantDisconnected
                && (ipAddress != 0 || netDetailed == NetworkInfo.DetailedState.CONNECTED);
        if (connected) {
            return (ssid == null || ssid.isEmpty()) ? "Connected" : "Connected \u00b7 " + ssid;
        }
        if (obtainingIp) {
            return "Getting IP\u2026";
        }
        if (supplicantConnecting || netConnecting
                || (!netDisconnected && supplicantState == SupplicantState.COMPLETED && networkId >= 0)
                || connectingAttempt) {
            return "Connecting\u2026";
        }
        return "Not connected";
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
        if (resetting || !reconnecting.compareAndSet(false, true)) {
            postResult(onResult, "Wi-Fi busy");
            return;
        }
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            String result = "Reconnecting Wi-Fi…";
            try {
                WifiManager wifi = app.getSystemService(WifiManager.class);
                if (wifi == null) {
                    result = "Wi-Fi unavailable";
                    return;
                }
                int wifiState = WifiManager.WIFI_STATE_UNKNOWN;
                boolean enabled = false;
                try {
                    wifiState = wifi.getWifiState();
                    enabled = wifiState == WifiManager.WIFI_STATE_ENABLED && wifi.isWifiEnabled();
                } catch (RuntimeException e) {
                    Log.w(TAG, "wifi state check failed: " + e);
                }
                boolean justEnabled = false;
                if (!enabled) {
                    if (!enableWifiAndWait(app, wifi, 6000L)) {
                        result = "Couldn\u2019t turn on Wi-Fi";
                        return;
                    }
                    justEnabled = true;
                    // Give wpa_supplicant a short beat to load saved networks after cold enable.
                    sleep(350);
                }

                SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String savedSsid = prefs.getString(PREF_LAST_WIFI_SSID, "");
                int savedNetId = prefs.getInt(PREF_LAST_WIFI_NET_ID, -1);

                List<WifiConfiguration> configured = readConfiguredNetworks(wifi);
                if (justEnabled && (configured == null || configured.isEmpty())) {
                    sleep(450);
                    configured = readConfiguredNetworks(wifi);
                }

                List<android.net.wifi.ScanResult> scans = scanAndReadResults(app, wifi, justEnabled ? 2500L : 800L);

                WifiConfiguration target = findBestAvailableNetwork(configured, scans);
                if (target == null) target = findTargetNetwork(configured, savedSsid, savedNetId);
                if (target != null) {
                    String ssid = cleanSsid(target.SSID);
                    if (ssid.isEmpty()) ssid = savedSsid;
                    connectingGraceUntilMs = SystemClock.uptimeMillis() + CONNECTING_GRACE_MS;
                    try {
                        wifi.disconnect();
                        wifi.enableNetwork(target.networkId, true);
                        wifi.reconnect();
                    } catch (RuntimeException e) {
                        Log.w(TAG, "reconnectBestWifi failed: " + e);
                    }
                    result = ssid.isEmpty() ? "Connecting to best Wi-Fi\u2026" : "Connecting to " + ssid + "\u2026";
                } else {
                    if (configured == null || !configured.isEmpty()) {
                        connectingGraceUntilMs = SystemClock.uptimeMillis() + CONNECTING_GRACE_MS;
                    }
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

    /** Enables Wi-Fi and waits up to {@code timeoutMs} for {@link WifiManager#WIFI_STATE_ENABLED}. */
    private static boolean enableWifiAndWait(Context app, WifiManager wifi, long timeoutMs) {
        final Object lock = new Object();
        final boolean[] sawEnabledBroadcast = {false};
        BroadcastReceiver stateRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                int st = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
                if (st == WifiManager.WIFI_STATE_ENABLED) {
                    synchronized (lock) {
                        sawEnabledBroadcast[0] = true;
                        lock.notifyAll();
                    }
                }
            }
        };
        boolean registered = false;
        try {
            app.registerReceiver(stateRx, new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION));
            registered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "registerReceiver WIFI_STATE_CHANGED failed: " + e);
        }
        try {
            boolean reqOk = false;
            try {
                reqOk = wifi.setWifiEnabled(true);
            } catch (RuntimeException e) {
                Log.w(TAG, "wifi.setWifiEnabled(true) failed: " + e);
            }
            if (!reqOk) {
                root("svc wifi enable", 5);
            }
            long deadline = SystemClock.uptimeMillis() + timeoutMs;
            boolean rootTried = !reqOk;
            long startMs = SystemClock.uptimeMillis();
            while (true) {
                try {
                    if (wifi.getWifiState() == WifiManager.WIFI_STATE_ENABLED) return true;
                } catch (RuntimeException ignored) {}
                synchronized (lock) {
                    if (sawEnabledBroadcast[0]) return true;
                    long remain = deadline - SystemClock.uptimeMillis();
                    if (remain <= 0L) break;
                    if (!rootTried && SystemClock.uptimeMillis() - startMs >= 2500L) {
                        try {
                            if (wifi.getWifiState() == WifiManager.WIFI_STATE_DISABLED) {
                                rootTried = true;
                                root("svc wifi enable", 5);
                            }
                        } catch (RuntimeException ignored) {}
                    }
                    try {
                        lock.wait(Math.min(200L, remain));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            try {
                return wifi.getWifiState() == WifiManager.WIFI_STATE_ENABLED;
            } catch (RuntimeException ignored) {
                return false;
            }
        } finally {
            if (registered) {
                try {
                    app.unregisterReceiver(stateRx);
                } catch (RuntimeException ignored) {}
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static List<WifiConfiguration> readConfiguredNetworks(WifiManager wifi) {
        try {
            return wifi.getConfiguredNetworks();
        } catch (RuntimeException e) {
            Log.w(TAG, "getConfiguredNetworks failed: " + e);
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static List<android.net.wifi.ScanResult> scanAndReadResults(Context app, WifiManager wifi, long scanWaitMs) {
        final Object lock = new Object();
        final boolean[] scanArrived = {false};
        BroadcastReceiver scanRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                synchronized (lock) {
                    scanArrived[0] = true;
                    lock.notifyAll();
                }
            }
        };
        boolean registered = false;
        try {
            app.registerReceiver(scanRx, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION));
            registered = true;
        } catch (RuntimeException ignored) {}
        try {
            boolean started = false;
            try {
                started = wifi.startScan();
            } catch (RuntimeException e) {
                Log.w(TAG, "startScan failed: " + e);
            }
            List<android.net.wifi.ScanResult> scans = null;
            try {
                scans = wifi.getScanResults();
            } catch (RuntimeException e) {
                Log.w(TAG, "getScanResults failed: " + e);
            }
            if ((scans == null || scans.isEmpty()) && started && scanWaitMs > 0L) {
                long deadline = SystemClock.uptimeMillis() + scanWaitMs;
                while (true) {
                    synchronized (lock) {
                        if (scanArrived[0]) break;
                        long remain = deadline - SystemClock.uptimeMillis();
                        if (remain <= 0L) break;
                        try {
                            lock.wait(Math.min(250L, remain));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    try {
                        List<android.net.wifi.ScanResult> fresh = wifi.getScanResults();
                        if (fresh != null && !fresh.isEmpty()) return fresh;
                    } catch (RuntimeException ignored) {}
                }
                try {
                    scans = wifi.getScanResults();
                } catch (RuntimeException e) {
                    Log.w(TAG, "getScanResults retry failed: " + e);
                }
            }
            return scans;
        } finally {
            if (registered) {
                try {
                    app.unregisterReceiver(scanRx);
                } catch (RuntimeException ignored) {}
            }
        }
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
                MAIN.postDelayed(onChange, 80L);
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

    static void cancelWifiRefresh(Runnable onChange) {
        MAIN.removeCallbacks(onChange);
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
                        connectingGraceUntilMs = SystemClock.uptimeMillis() + CONNECTING_GRACE_MS;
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
                    connectingGraceUntilMs = SystemClock.uptimeMillis() + CONNECTING_GRACE_MS;
                } else {
                    root("svc wifi disable; sleep 1; svc wifi enable", 8);
                    connectingGraceUntilMs = SystemClock.uptimeMillis() + CONNECTING_GRACE_MS;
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

    /**
     * True only when USB debugging is genuinely enabled in system settings AND active in the USB
     * configuration (when USB config properties are populated) and adbd is not stopped.
     */
    static boolean isAdbActuallyEnabled(boolean adbSettingOn, String usbConfig,
                                        String persistUsbConfig, String adbdSvc) {
        if (!adbSettingOn) return false;
        // A saved boot configuration can still include adb after live USB has switched to MTP.
        String config = usbConfig == null || usbConfig.trim().isEmpty() ? persistUsbConfig : usbConfig;
        if (config != null && !config.trim().isEmpty() && !containsCommaToken(config, "adb")) return false;
        String svc = adbdSvc == null ? "" : adbdSvc.trim();
        return svc.isEmpty() || "running".equalsIgnoreCase(svc);
    }

    private static boolean containsCommaToken(String csv, String token) {
        if (csv == null || csv.isEmpty()) return false;
        for (String part : csv.split(",")) {
            if (token.equalsIgnoreCase(part.trim())) return true;
        }
        return false;
    }

    /** Pure ADB status string helper: never reports ON unless USB debugging is actually active. */
    static String resolveAdbStatus(boolean adbActuallyEnabled, String tcpPort) {
        if (!adbActuallyEnabled) return "Off";
        String port = tcpPort == null ? "" : tcpPort.trim();
        if (!port.isEmpty()) {
            try {
                int number = Integer.parseInt(port);
                if (number > 0 && number <= 65535) return "On \u00b7 :" + number;
            } catch (NumberFormatException ignored) {}
        }
        return "On (USB)";
    }

    /** True only when live system state confirms USB debugging is enabled. */
    static boolean isAdbEnabled(Context c) {
        if (c == null) return false;
        try {
            boolean setting = Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
            if (!setting) return false;
            String usbCfg = AndroidAuto.property("sys.usb.config");
            String persistUsbCfg = AndroidAuto.property("persist.sys.usb.config");
            String adbdSvc = AndroidAuto.property("init.svc.adbd");
            return isAdbActuallyEnabled(setting, usbCfg, persistUsbCfg, adbdSvc);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Short ADB status for Settings: "On · :5555", "On (USB)" or "Off". */
    static String adbStatus(Context c) {
        if (c == null) return "Off";
        try {
            return resolveAdbStatus(isAdbEnabled(c), AndroidAuto.property("service.adb.tcp.port"));
        } catch (RuntimeException e) {
            return "Off";
        }
    }

    /**
     * Enables USB debugging and wireless ADB on TCP port 5555 via root (updating {@code adb_enabled},
     * {@code persist.sys.usb.config}/{@code sys.usb.config}, and restarting {@code adbd}). Calls
     * {@code onDone} on the main thread with the verified live state.
     */
    static void enableAdb(Context c, Consumer<Boolean> onDone) {
        setAdbEnabled(c, true, onDone);
    }

    /**
     * Enables or disables USB debugging via root (falling back to {@link Settings.Global#putInt} if
     * privileged), then verifies the actual live state before reporting success.
     */
    static void setAdbEnabled(Context c, boolean enable, Consumer<Boolean> onDone) {
        if (c == null) {
            if (onDone != null) MAIN.post(() -> onDone.accept(false));
            return;
        }
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            if (enable) {
                String cmd = "settings put global development_settings_enabled 1; "
                        + "settings put global adb_enabled 1; "
                        + "cfg=$(getprop persist.sys.usb.config); "
                        + "case \",$cfg,\" in *,adb,*) ;; ,,|,none,) setprop persist.sys.usb.config mtp,adb ;; *) setprop persist.sys.usb.config \"$cfg,adb\" ;; esac; "
                        + "ucfg=$(getprop sys.usb.config); "
                        + "case \",$ucfg,\" in *,adb,*) ;; ,,|,none,) setprop sys.usb.config mtp,adb ;; *) setprop sys.usb.config \"$ucfg,adb\" ;; esac; "
                        + "setprop service.adb.tcp.port 5555; "
                        + "stop adbd 2>/dev/null; start adbd 2>/dev/null || setprop ctl.restart adbd 2>/dev/null || setprop ctl.start adbd 2>/dev/null";
                root(cmd, 8);
                try {
                    Settings.Global.putInt(app.getContentResolver(), Settings.Global.ADB_ENABLED, 1);
                } catch (RuntimeException ignored) {}
                sleep(300);
                boolean live = isAdbEnabled(app);
                if (!live) {
                    sleep(250);
                    live = isAdbEnabled(app);
                }
                final boolean result = live;
                if (onDone != null) MAIN.post(() -> onDone.accept(result));
            } else {
                String cmd = "settings put global adb_enabled 0; "
                        + "strip_adb() { out=''; IFS=','; for x in $1; do [ \"$x\" = 'adb' ] || [ -z \"$x\" ] || out=\"${out:+$out,}$x\"; done; echo \"${out:-mtp}\"; }; "
                        + "setprop persist.sys.usb.config \"$(strip_adb \"$(getprop persist.sys.usb.config)\")\"; "
                        + "setprop sys.usb.config \"$(strip_adb \"$(getprop sys.usb.config)\")\"; "
                        + "setprop service.adb.tcp.port -1; "
                        + "stop adbd 2>/dev/null || setprop ctl.stop adbd 2>/dev/null";
                root(cmd, 8);
                try {
                    Settings.Global.putInt(app.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
                } catch (RuntimeException ignored) {}
                sleep(250);
                // A failed read or a transient adbd restart does not confirm the setting was cleared.
                boolean disabled = false;
                try {
                    disabled = Settings.Global.getInt(app.getContentResolver(), Settings.Global.ADB_ENABLED, -1) == 0;
                } catch (RuntimeException ignored) {}
                final boolean result = disabled;
                if (onDone != null) MAIN.post(() -> onDone.accept(result));
            }
        }, "toggle-adb");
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

    /** Builds the vendor MCU normal-reboot broadcast intent (type 2; never 1, which factory-resets). */
    static Intent buildMcuRebootIntent() {
        Intent intent = new Intent(ACTION_REQUEST_MCU_REBOOT);
        intent.putExtra(EXTRA_MCU_REBOOT_TYPE, MCU_REBOOT_TYPE_NORMAL);
        return intent;
    }

    /** True when the NWD vendor setting service package is installed on the unit. */
    static boolean isVendorSettingServiceInstalled(Context c) {
        if (c == null) return false;
        try {
            PackageManager pm = c.getPackageManager();
            return pm != null && pm.getPackageInfo(VENDOR_SETTING_PACKAGE, 0) != null;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Restarts the unit: vendor MCU reboot broadcast (when {@code com.nwd.setting.service} is
     * installed), then root {@code svc power reboot}, root {@code reboot}, and
     * {@link PowerManager#reboot(String)}. If the unit is still running after all attempts,
     * {@code onFailed} runs on the main thread.
     */
    static void rebootHeadUnit(Context c, Runnable onFailed) {
        if (c == null) {
            if (onFailed != null) MAIN.post(onFailed);
            return;
        }
        if (!REBOOT_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        Context app = c.getApplicationContext();
        if (app == null) app = c;
        final Context target = app;
        Thread t = new Thread(() -> {
            try {
                if (isVendorSettingServiceInstalled(target)) {
                    try {
                        target.sendBroadcast(buildMcuRebootIntent());
                        Log.i(TAG, "Sent vendor MCU reboot broadcast");
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Vendor MCU reboot broadcast failed: " + e);
                    }
                    sleep(5000);
                }
                if (root("svc power reboot", 6)) sleep(4000);
                if (root("reboot", 6)) sleep(4000);
                try {
                    PowerManager pm = target.getSystemService(PowerManager.class);
                    if (pm != null) pm.reboot(null);
                    sleep(4000);
                } catch (RuntimeException e) {
                    Log.w(TAG, "PowerManager.reboot failed: " + e);
                }
                // Still here: nothing worked.
                if (onFailed != null) MAIN.post(onFailed);
            } finally {
                REBOOT_IN_FLIGHT.set(false);
            }
        }, "reboot-unit");
        t.setDaemon(true);
        t.start();
    }

    static final class SaveLogResult {
        final boolean ok;
        final String path;
        final int lines;
        final String error;

        SaveLogResult(boolean ok, String path, int lines, String error) {
            this.ok = ok;
            this.path = path == null ? "" : path;
            this.lines = lines;
            this.error = error == null ? "" : error;
        }
    }

    static String formatLogcatSince(long sinceWallMs) {
        return new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(new java.util.Date(sinceWallMs));
    }

    /**
     * Captures logcat for the past {@code minutes} minutes on a background thread and writes it to
     * {@code Download/hizpo-log-<minutes>m-<timestamp>.txt} (falling back to app external files).
     */
    static void saveLogForMinutes(Context c, int minutes, Consumer<SaveLogResult> onDone) {
        if (c == null) {
            if (onDone != null) MAIN.post(() -> onDone.accept(new SaveLogResult(false, "", 0, "No context")));
            return;
        }
        final int clampedMin = Math.max(1, Math.min(240, minutes));
        final Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            long now = System.currentTimeMillis();
            long since = now - clampedMin * 60_000L;
            String sinceArg = formatLogcatSince(since);
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                    .format(new java.util.Date(now));
            String fileName = "hizpo-log-" + clampedMin + "m-" + stamp + ".txt";

            java.io.File dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS);
            if (dir == null || (!dir.exists() && !dir.mkdirs()) || !dir.canWrite()) {
                java.io.File fallback = app.getExternalFilesDir(null);
                if (fallback != null) dir = fallback;
            }
            if (dir == null || (!dir.exists() && !dir.mkdirs())) {
                SaveLogResult res = new SaveLogResult(false, "", 0, "Storage unavailable");
                if (onDone != null) MAIN.post(() -> onDone.accept(res));
                return;
            }
            java.io.File outFile = new java.io.File(dir, fileName);
            SaveLogResult res = writeLogcatWindow(sinceArg, outFile);
            if (onDone != null) MAIN.post(() -> onDone.accept(res));
        }, "save-log");
        t.setDaemon(true);
        t.start();
    }

    private static SaveLogResult writeLogcatWindow(String sinceArg, java.io.File outFile) {
        String[][] cmds = {
                {"logcat", "-d", "-v", "threadtime", "-T", sinceArg},
                {"logcat", "-d", "-v", "threadtime"}
        };
        String lastErr = "logcat failed";
        for (String[] cmd : cmds) {
            Process p = null;
            int lines = 0;
            try {
                p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                try (java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                     java.io.BufferedWriter bw = new java.io.BufferedWriter(
                             new java.io.OutputStreamWriter(new java.io.FileOutputStream(outFile),
                                     java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        bw.write(line);
                        bw.newLine();
                        lines++;
                    }
                }
                boolean exited = p.waitFor(10, TimeUnit.SECONDS);
                if (exited && p.exitValue() == 0 && lines > 0) {
                    return new SaveLogResult(true, outFile.getAbsolutePath(), lines, "");
                }
                lastErr = "logcat exited " + (exited ? p.exitValue() : "timeout") + " (" + lines + " lines)";
            } catch (java.io.IOException | RuntimeException e) {
                lastErr = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new SaveLogResult(false, outFile.getAbsolutePath(), lines, "Interrupted");
            } finally {
                if (p != null) p.destroy();
            }
        }
        return new SaveLogResult(false, outFile.getAbsolutePath(), 0, lastErr);
    }

    /** Runs one command as root; true if su started and exited 0 inside the timeout. Never throws. */
    private static boolean root(String command, int timeoutSeconds) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", command});
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) return false;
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
