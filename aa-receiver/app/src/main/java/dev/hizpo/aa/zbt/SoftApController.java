package dev.hizpo.aa.zbt;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.Enumeration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages the Android 10 SoftAP hotspot on wlan0 for wireless Android Auto.
 */
public final class SoftApController {
    private static final String TAG = "206SoftAp";

    public static final class ApInfo {
        public final String ssid;
        public final String password;
        public final String ipAddress;
        public final String bssid;

        ApInfo(String ssid, String password, String ipAddress, String bssid) {
            this.ssid = ssid;
            this.password = password;
            this.ipAddress = ipAddress;
            this.bssid = bssid;
        }
    }

    private final Context app;
    private final WifiManager wifi;
    private final ConnectivityManager cm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String defaultSsid;
    private final String defaultPassword;
    private volatile String activeSsid;
    private volatile String activePassword;
    private volatile WifiManager.LocalOnlyHotspotReservation localOnlyReservation;
    private final Runnable restoreWifiTask = this::restoreWifi;

    private void restoreWifi() {
        try {
            if (wifi != null && !wifi.isWifiEnabled()) wifi.setWifiEnabled(true);
        } catch (RuntimeException ignored) { }
    }

    public SoftApController(Context context) {
        this.app = context.getApplicationContext();
        this.wifi = app.getSystemService(WifiManager.class);
        this.cm = app.getSystemService(ConnectivityManager.class);
        android.content.SharedPreferences prefs = app.getSharedPreferences("aa_prefs", Context.MODE_PRIVATE);
        String savedSsid = prefs.getString("ap_ssid", "");
        String savedPass = prefs.getString("ap_pass", "");
        if (savedSsid.isEmpty() || savedPass.length() < 8) {
            SecureRandom rng = new SecureRandom();
            savedSsid = String.format("206_AA_%04X", rng.nextInt(0x10000));
            String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
            StringBuilder pw = new StringBuilder(12);
            for (int i = 0; i < 12; i++) pw.append(chars.charAt(rng.nextInt(chars.length())));
            savedPass = pw.toString();
            prefs.edit().putString("ap_ssid", savedSsid).putString("ap_pass", savedPass).apply();
        }
        this.defaultSsid = savedSsid;
        this.defaultPassword = savedPass;
    }

    @SuppressWarnings("deprecation")
    public ApInfo startBlocking(long timeoutMs) {
        if (wifi == null || cm == null) return null;
        main.removeCallbacks(restoreWifiTask);
        try {
            if (wifi.isWifiEnabled()) wifi.setWifiEnabled(false);
        } catch (RuntimeException ignored) { }

        boolean haveCreds = configureOrReadAp();
        if (haveCreds && startTetheringDirect()) {
            long deadline = System.currentTimeMillis() + Math.min(timeoutMs, 5000L);
            while (System.currentTimeMillis() < deadline) {
                if (isWifiApEnabled() && !wifi.isWifiEnabled()) {
                    String ip = getWlan0Ipv4();
                    String mac = getWlan0Mac();
                    if (ip != null && mac != null) {
                        Log.i(TAG, "SoftAP ready (tether): ssid=" + activeSsid + " ip=" + ip + " bssid=" + mac);
                        return new ApInfo(activeSsid, activePassword, ip, mac);
                    }
                }
                try { Thread.sleep(150); } catch (InterruptedException e) { break; }
            }
            Log.w(TAG, "Tethering SoftAP did not become active in time, trying LocalOnlyHotspot");
        } else {
            Log.w(TAG, "Tethering path unavailable (haveCreds=" + haveCreds + "), trying LocalOnlyHotspot");
        }

        return startLocalOnlyHotspotBlocking(timeoutMs);
    }

    public void stop(boolean restoreWifi) {
        WifiManager.LocalOnlyHotspotReservation res = localOnlyReservation;
        localOnlyReservation = null;
        if (res != null) {
            try { res.close(); } catch (Exception ignored) { }
        }
        if (cm != null) {
            try {
                ConnectivityManager.class.getMethod("stopTethering", int.class).invoke(cm, 0);
            } catch (Exception e) {
                Log.w(TAG, "stopTethering failed: " + e);
            }
        }
        if (restoreWifi && wifi != null) {
            main.removeCallbacks(restoreWifiTask);
            main.postDelayed(restoreWifiTask, 700L);
        }
    }

    @SuppressWarnings("deprecation")
    private boolean configureOrReadAp() {
        try {
            WifiConfiguration cfg = new WifiConfiguration();
            cfg.SSID = defaultSsid;
            cfg.preSharedKey = defaultPassword;
            cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK);
            // Prefer 5 GHz on AIC8800 (apBand = 1), fallback to 2.4 GHz (0) if rejected
            try {
                WifiConfiguration.class.getField("apBand").setInt(cfg, 1);
            } catch (Throwable ignored) { }
            Method setApCfg = WifiManager.class.getMethod("setWifiApConfiguration", WifiConfiguration.class);
            boolean ok = Boolean.TRUE.equals(setApCfg.invoke(wifi, cfg));
            if (!ok) {
                try { WifiConfiguration.class.getField("apBand").setInt(cfg, 0); } catch (Throwable ignored) { }
                ok = Boolean.TRUE.equals(setApCfg.invoke(wifi, cfg));
            }
            if (ok) {
                activeSsid = defaultSsid;
                activePassword = defaultPassword;
                return true;
            }
        } catch (InvocationTargetException e) {
            Log.w(TAG, "setWifiApConfiguration failed: " + e.getCause());
        } catch (Exception e) {
            Log.w(TAG, "setWifiApConfiguration failed: " + e);
        }

        // Fallback: read existing system SoftAP configuration
        try {
            Method getApCfg = WifiManager.class.getMethod("getWifiApConfiguration");
            WifiConfiguration existing = (WifiConfiguration) getApCfg.invoke(wifi);
            if (existing != null && existing.SSID != null && !existing.SSID.isEmpty()) {
                activeSsid = stripQuotes(existing.SSID);
                activePassword = existing.preSharedKey != null ? existing.preSharedKey : "";
                Log.i(TAG, "Using existing SoftAP config ssid=" + activeSsid);
                return true;
            }
        } catch (InvocationTargetException e) {
            Log.w(TAG, "getWifiApConfiguration failed: " + e.getCause());
        } catch (Exception e) {
            Log.w(TAG, "getWifiApConfiguration failed: " + e);
        }
        return false;
    }

    private boolean startTetheringDirect() {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean started = new AtomicBoolean(false);
        ResultReceiver rr = new ResultReceiver(main) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                Log.i(TAG, "startTethering resultCode=" + resultCode);
                started.set(resultCode == 0);
                latch.countDown();
            }
        };
        try {
            Field f = ConnectivityManager.class.getDeclaredField("mService");
            f.setAccessible(true);
            Object iCm = f.get(cm);
            Method m = iCm.getClass().getMethod(
                    "startTethering", int.class, ResultReceiver.class, boolean.class, String.class);
            m.invoke(iCm, 0, rr, false, app.getOpPackageName());
            latch.await(3000L, TimeUnit.MILLISECONDS);
            return started.get() || isWifiApEnabled();
        } catch (InvocationTargetException e) {
            Log.w(TAG, "IConnectivityManager.startTethering failed: " + e.getCause());
        } catch (Exception e) {
            Log.w(TAG, "IConnectivityManager.startTethering failed: " + e);
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private ApInfo startLocalOnlyHotspotBlocking(long timeoutMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        try {
            wifi.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                    localOnlyReservation = reservation;
                    WifiConfiguration cfg = reservation.getWifiConfiguration();
                    if (cfg != null) {
                        activeSsid = stripQuotes(cfg.SSID);
                        activePassword = cfg.preSharedKey != null ? cfg.preSharedKey : "";
                        ok.set(true);
                    }
                    latch.countDown();
                }

                @Override
                public void onFailed(int reason) {
                    Log.w(TAG, "startLocalOnlyHotspot failed reason=" + reason);
                    latch.countDown();
                }
            }, main);
            latch.await(Math.min(timeoutMs, 5000L), TimeUnit.MILLISECONDS);
        } catch (SecurityException se) {
            Log.w(TAG, "startLocalOnlyHotspot permission denied: " + se);
            return null;
        } catch (Exception e) {
            Log.w(TAG, "startLocalOnlyHotspot failed: " + e);
            return null;
        }
        if (!ok.get()) return null;

        long deadline = System.currentTimeMillis() + Math.min(timeoutMs, 5000L);
        while (System.currentTimeMillis() < deadline) {
            String ip = getWlan0Ipv4();
            String mac = getWlan0Mac();
            if (ip != null && mac != null) {
                Log.i(TAG, "SoftAP ready (localOnly): ssid=" + activeSsid + " ip=" + ip + " bssid=" + mac);
                return new ApInfo(activeSsid, activePassword, ip, mac);
            }
            try { Thread.sleep(150); } catch (InterruptedException e) { break; }
        }
        Log.w(TAG, "LocalOnlyHotspot timed out waiting for wlan0 IPv4");
        return null;
    }

    private boolean isWifiApEnabled() {
        try {
            Method m = WifiManager.class.getMethod("isWifiApEnabled");
            return Boolean.TRUE.equals(m.invoke(wifi));
        } catch (Exception e) {
            return false;
        }
    }

    private static String stripQuotes(String s) {
        if (s != null && s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static String getWlan0Ipv4() {
        try {
            NetworkInterface nif = NetworkInterface.getByName("wlan0");
            if (nif == null || !nif.isUp()) return null;
            Enumeration<InetAddress> addrs = nif.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress a = addrs.nextElement();
                if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static String getWlan0Mac() {
        try {
            NetworkInterface nif = NetworkInterface.getByName("wlan0");
            if (nif == null) return null;
            byte[] hw = nif.getHardwareAddress();
            if (hw == null || hw.length != 6) return null;
            return String.format("%02X:%02X:%02X:%02X:%02X:%02X", hw[0], hw[1], hw[2], hw[3], hw[4], hw[5]);
        } catch (Exception ignored) { }
        return null;
    }
}
